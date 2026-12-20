package com.stockpulse.agent.trading.strategy;

import com.stockpulse.agent.trading.TradeExecution;
import com.stockpulse.agent.trading.TradeExecutionRepository;
import com.stockpulse.agent.trading.TradingProperties;
import com.stockpulse.agent.trading.alpaca.AlpacaClient;
import com.stockpulse.agent.trading.alpaca.AlpacaModels.Order;
import com.stockpulse.agent.trading.alpaca.AlpacaModels.OrderRequest;
import com.stockpulse.agent.trading.alpaca.AlpacaModels.Position;
import com.stockpulse.agent.trading.strategy.StrategyPosition.Status;
import com.stockpulse.agent.trading.strategy.StrategyRules.Strategy;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.*;

/**
 * Each paper strategy's own book on top of one shared Alpaca account: cash, positions, orders and P&L.
 *
 * Cash = budget + realized P&L - cost of live positions. Orders are market orders (notional buys so
 * equal weights work with fractional shares, quantity sells); their fills are picked up by
 * {@link #reconcile()} on the next run.
 */
@Service
@RequiredArgsConstructor
@Slf4j
public class StrategyBook {

    static final List<Status> LIVE = List.of(Status.PENDING_ENTRY, Status.OPEN, Status.PENDING_EXIT);
    static final ZoneId NY = ZoneId.of("America/New_York");

    private final TradingProperties props;
    private final AlpacaClient alpaca;
    private final StrategyPositionRepository positions;
    private final StrategyStateRepository states;
    private final TradeExecutionRepository executions;

    public TradingProperties.StrategyConfig config(Strategy s) {
        TradingProperties.Strategies c = props.getStrategies();
        return switch (s) {
            case MOMENTUM -> c.getMomentum();
            case MOMENTUM_LOWVOL -> c.getMomentumLowvol();
            case SWING -> c.getSwing();
            case USER -> c.getUser();
            case CLAUDE -> c.getClaude();
        };
    }

    public StrategyState state(Strategy s) {
        return states.findById(s).orElseGet(() -> states.save(StrategyState.builder()
            .strategy(s).budget(config(s).getBudget()).build()));
    }

    public StrategyState save(StrategyState st) {
        return states.save(st);
    }

    public List<StrategyPosition> live(Strategy s) {
        return positions.findByStrategyAndStatusIn(s, LIVE);
    }

    public boolean hasPending(Strategy s) {
        return live(s).stream().anyMatch(p -> p.getStatus() != Status.OPEN);
    }

    public BigDecimal cash(Strategy s) {
        BigDecimal cash = state(s).getBudget();
        for (StrategyPosition p : positions.findByStrategy(s)) {
            if (p.getStatus() == Status.CLOSED && p.getRealizedPnl() != null) {
                cash = cash.add(p.getRealizedPnl());
            } else if (p.isLive() && p.getEntryNotional() != null) {
                cash = cash.subtract(p.getEntryNotional());
            }
        }
        return cash;
    }

    /** Cash plus live positions marked at {@code prices} (entry price when a price is missing). */
    public BigDecimal value(Strategy s, Map<String, BigDecimal> prices) {
        BigDecimal v = cash(s);
        for (StrategyPosition p : live(s)) {
            v = v.add(marketValue(p, prices));
        }
        return v;
    }

    static BigDecimal marketValue(StrategyPosition p, Map<String, BigDecimal> prices) {
        if (p.getQty() == null || p.getQty().signum() == 0) {
            return p.getEntryNotional() == null ? BigDecimal.ZERO : p.getEntryNotional();
        }
        BigDecimal px = prices.getOrDefault(p.getTicker(), p.getEntryPrice());
        return px == null ? BigDecimal.ZERO : p.getQty().multiply(px).setScale(2, RoundingMode.HALF_UP);
    }

    /** Per-strategy scoreboard: value, return, the SPY benchmark over the same period, and holdings. */
    public Map<String, Object> summary(Strategy s, Map<String, BigDecimal> prices) {
        StrategyState st = state(s);
        BigDecimal value = value(s, prices);
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("strategy", s.name());
        m.put("enabled", config(s).isEnabled());
        m.put("budget", st.getBudget());
        m.put("cash", cash(s).setScale(2, RoundingMode.HALF_UP));
        m.put("value", value.setScale(2, RoundingMode.HALF_UP));
        m.put("returnPct", pct(value, st.getBudget()));
        BigDecimal spy = prices.get("SPY");
        m.put("startedAt", st.getStartedAt());
        m.put("spyReturnPct", st.getSpyStartPrice() == null || spy == null ? null : pct(spy, st.getSpyStartPrice()));
        m.put("lastRebalanceDate", st.getLastRebalanceDate());
        m.put("lastSwingDate", st.getLastSwingDate());
        List<StrategyPosition> all = positions.findByStrategy(s);
        List<StrategyPosition> closed = all.stream().filter(p -> p.getStatus() == Status.CLOSED).toList();
        m.put("closedTrades", closed.size());
        m.put("realizedPnl", closed.stream().map(p -> p.getRealizedPnl() == null ? BigDecimal.ZERO : p.getRealizedPnl())
            .reduce(BigDecimal.ZERO, BigDecimal::add));
        m.put("winRatePct", closed.isEmpty() ? null : BigDecimal.valueOf(100.0 * closed.stream()
            .filter(p -> p.getRealizedPnl() != null && p.getRealizedPnl().signum() > 0).count() / closed.size())
            .setScale(1, RoundingMode.HALF_UP));
        List<Map<String, Object>> open = new ArrayList<>();
        for (StrategyPosition p : live(s)) {
            Map<String, Object> pm = new LinkedHashMap<>();
            BigDecimal px = prices.get(p.getTicker());
            BigDecimal mv = marketValue(p, prices);
            pm.put("ticker", p.getTicker());
            pm.put("status", p.getStatus());
            pm.put("qty", p.getQty());
            pm.put("entryPrice", p.getEntryPrice());
            pm.put("price", px);
            pm.put("marketValue", mv);
            pm.put("unrealizedPnl", p.getEntryNotional() == null ? null : mv.subtract(p.getEntryNotional()));
            pm.put("stopPrice", p.getStopPrice());
            pm.put("entryDate", p.getEntryDate());
            open.add(pm);
        }
        m.put("positions", open);
        return m;
    }

    private static BigDecimal pct(BigDecimal now, BigDecimal base) {
        if (now == null || base == null || base.signum() == 0) return null;
        return now.divide(base, 8, RoundingMode.HALF_UP).subtract(BigDecimal.ONE)
            .multiply(BigDecimal.valueOf(100)).setScale(2, RoundingMode.HALF_UP);
    }

    // ---- orders ---------------------------------------------------------------------------------

    /** Market buy of {@code notional} dollars. Falls back to whole shares if the asset isn't fractionable. */
    public Optional<StrategyPosition> buy(Strategy s, String ticker, BigDecimal notional, BigDecimal refPrice,
                                          BigDecimal stop, String reason) {
        notional = notional.setScale(2, RoundingMode.DOWN);
        String clientId = clientId(s, ticker);
        Order o;
        try {
            o = alpaca.submitOrder(new OrderRequest(ticker, null, notional.toPlainString(), "buy", "market", "day",
                null, clientId, null, null));
        } catch (AlpacaClient.AlpacaException e) {
            // Alpaca says "not fractionable" / "fractional orders are not supported": retry in whole shares.
            if (e.getMessage() == null || !e.getMessage().toLowerCase().contains("fraction")) {
                record(s, TradeExecution.Action.ERROR, ticker, "buy", notional, refPrice, stop, null, "ENTRY_FAILED: " + e.getMessage());
                return Optional.empty();
            }
            BigDecimal qty = refPrice == null ? BigDecimal.ZERO : notional.divide(refPrice, 0, RoundingMode.DOWN);
            if (qty.signum() <= 0) {
                record(s, TradeExecution.Action.SKIPPED, ticker, "buy", notional, refPrice, stop, null,
                    "NOT_FRACTIONABLE and one share costs more than " + notional);
                return Optional.empty();
            }
            try {
                o = alpaca.submitOrder(new OrderRequest(ticker, qty.toPlainString(), null, "buy", "market", "day",
                    null, clientId, null, null));
                notional = qty.multiply(refPrice).setScale(2, RoundingMode.HALF_UP);
            } catch (Exception e2) {
                record(s, TradeExecution.Action.ERROR, ticker, "buy", notional, refPrice, stop, null, "ENTRY_FAILED: " + e2.getMessage());
                return Optional.empty();
            }
        }
        StrategyPosition p = positions.save(StrategyPosition.builder()
            .strategy(s).ticker(ticker).status(Status.PENDING_ENTRY)
            .entryNotional(notional).stopPrice(stop).entryOrderId(o.id())
            .entryAt(LocalDateTime.now()).entryDate(LocalDate.now(NY))
            .build());
        record(s, TradeExecution.Action.ENTRY, ticker, "buy", notional, refPrice, stop, o, reason);
        applyEntryFill(p, waitBriefly(o));
        return Optional.of(p);
    }

    /**
     * Market sell of the strategy's quantity. Never sells more than the account actually holds, so a
     * book/broker mismatch can't open a short; a position the broker no longer has is closed in the book.
     */
    public boolean sell(StrategyPosition p, String reason, BigDecimal refPrice, Map<String, Position> brokerPositions) {
        if (p.getStatus() != Status.OPEN || p.getQty() == null) return false;
        Position bp = brokerPositions.get(p.getTicker());
        BigDecimal held = bp == null || bp.qty() == null ? BigDecimal.ZERO : bp.qty();
        BigDecimal qty = p.getQty().min(held);
        if (qty.signum() <= 0) {
            closeInBook(p, refPrice, "MISSING_AT_BROKER");
            record(p.getStrategy(), TradeExecution.Action.ERROR, p.getTicker(), "sell", null, refPrice, null, null,
                "Position not found at broker; closed in book at last price (" + reason + ")");
            return false;
        }
        try {
            Order o = alpaca.submitOrder(new OrderRequest(p.getTicker(), qty.stripTrailingZeros().toPlainString(), null,
                "sell", "market", "day", null, clientId(p.getStrategy(), p.getTicker()), null, null));
            p.setQty(qty);
            p.setStatus(Status.PENDING_EXIT);
            p.setExitOrderId(o.id());
            p.setExitReason(reason.length() > 32 ? reason.substring(0, 32) : reason);
            positions.save(p);
            record(p.getStrategy(), TradeExecution.Action.EXIT, p.getTicker(), "sell",
                refPrice == null ? null : qty.multiply(refPrice).setScale(2, RoundingMode.HALF_UP), refPrice, null, o, reason);
            // The account-level position shrinks now, for any later sell in this run.
            brokerPositions.put(p.getTicker(), new Position(p.getTicker(), held.subtract(qty), "long",
                bp.avgEntryPrice(), bp.currentPrice(), bp.marketValue(), bp.unrealizedPl(), bp.unrealizedPlPct()));
            applyExitFill(p, waitBriefly(o));
            return true;
        } catch (Exception e) {
            record(p.getStrategy(), TradeExecution.Action.ERROR, p.getTicker(), "sell", null, refPrice, null, null,
                "EXIT_FAILED: " + e.getMessage());
            return false;
        }
    }

    /** Picks up fills (or failures) of orders sent on earlier runs. */
    public void reconcile() {
        for (StrategyPosition p : positions.findByStatusIn(List.of(Status.PENDING_ENTRY, Status.PENDING_EXIT))) {
            String id = p.getStatus() == Status.PENDING_ENTRY ? p.getEntryOrderId() : p.getExitOrderId();
            if (id == null) continue;
            try {
                Order o = alpaca.getOrder(id);
                if (p.getStatus() == Status.PENDING_ENTRY) applyEntryFill(p, o); else applyExitFill(p, o);
            } catch (Exception e) {
                log.warn("Could not reconcile order {} for {} {}: {}", id, p.getStrategy(), p.getTicker(), e.getMessage());
            }
        }
    }

    private static final Set<String> DEAD = Set.of("canceled", "expired", "rejected", "done_for_day", "replaced", "stopped", "suspended");

    void applyEntryFill(StrategyPosition p, Order o) {
        if (o == null || p.getStatus() != Status.PENDING_ENTRY) return;
        BigDecimal filled = o.filledQty() == null ? BigDecimal.ZERO : o.filledQty();
        boolean done = "filled".equals(o.status()) || DEAD.contains(o.status());
        if (!done) return;
        if (filled.signum() > 0 && o.filledAvgPrice() != null) {
            p.setQty(filled);
            p.setEntryPrice(o.filledAvgPrice());
            p.setEntryNotional(filled.multiply(o.filledAvgPrice()).setScale(2, RoundingMode.HALF_UP));
            p.setStatus(Status.OPEN);
            if (o.filledAt() != null) p.setEntryAt(o.filledAt().toLocalDateTime());
        } else {
            p.setStatus(Status.FAILED);
            p.setExitReason("ORDER_" + o.status().toUpperCase());
        }
        positions.save(p);
    }

    void applyExitFill(StrategyPosition p, Order o) {
        if (o == null || p.getStatus() != Status.PENDING_EXIT) return;
        boolean done = "filled".equals(o.status()) || DEAD.contains(o.status());
        if (!done) return;
        BigDecimal filled = o.filledQty() == null ? BigDecimal.ZERO : o.filledQty();
        if (filled.signum() > 0 && o.filledAvgPrice() != null && filled.compareTo(p.getQty()) >= 0) {
            p.setExitPrice(o.filledAvgPrice());
            p.setExitAt(o.filledAt() == null ? LocalDateTime.now() : o.filledAt().toLocalDateTime());
            p.setRealizedPnl(o.filledAvgPrice().subtract(p.getEntryPrice()).multiply(p.getQty()).setScale(2, RoundingMode.HALF_UP));
            p.setStatus(Status.CLOSED);
        } else if (filled.signum() > 0 && o.filledAvgPrice() != null) {
            // Partly sold: book the sold part as a closed lot and keep the rest open.
            BigDecimal rest = p.getQty().subtract(filled);
            positions.save(StrategyPosition.builder()
                .strategy(p.getStrategy()).ticker(p.getTicker()).status(Status.CLOSED)
                .qty(filled).entryPrice(p.getEntryPrice())
                .entryNotional(filled.multiply(p.getEntryPrice()).setScale(2, RoundingMode.HALF_UP))
                .entryOrderId(p.getEntryOrderId()).entryAt(p.getEntryAt()).entryDate(p.getEntryDate())
                .exitOrderId(o.id()).exitPrice(o.filledAvgPrice()).exitAt(LocalDateTime.now()).exitReason(p.getExitReason())
                .realizedPnl(o.filledAvgPrice().subtract(p.getEntryPrice()).multiply(filled).setScale(2, RoundingMode.HALF_UP))
                .build());
            p.setQty(rest);
            p.setEntryNotional(rest.multiply(p.getEntryPrice()).setScale(2, RoundingMode.HALF_UP));
            p.setStatus(Status.OPEN);
            p.setExitOrderId(null);
        } else {
            p.setStatus(Status.OPEN); // nothing sold; a later run retries the exit
            p.setExitOrderId(null);
        }
        positions.save(p);
    }

    /** Book-only close at {@code price}, for positions liquidated outside the strategy (kill switch, manual close). */
    public void closeInBook(StrategyPosition p, BigDecimal price, String reason) {
        BigDecimal px = price != null ? price : p.getEntryPrice();
        p.setStatus(Status.CLOSED);
        p.setExitPrice(px);
        p.setExitAt(LocalDateTime.now());
        p.setExitReason(reason);
        if (p.getQty() != null && px != null && p.getEntryPrice() != null) {
            p.setRealizedPnl(px.subtract(p.getEntryPrice()).multiply(p.getQty()).setScale(2, RoundingMode.HALF_UP));
        } else {
            p.setRealizedPnl(BigDecimal.ZERO);
        }
        positions.save(p);
    }

    /** After a manual close or liquidation at the broker, close the matching book positions. */
    public int closeExternally(Optional<String> ticker, Map<String, BigDecimal> prices, String reason) {
        List<StrategyPosition> ps = ticker
            .map(t -> positions.findByTickerAndStatusIn(t, LIVE))
            .orElseGet(() -> positions.findByStatusIn(LIVE));
        for (StrategyPosition p : ps) {
            if (p.getStatus() == Status.PENDING_ENTRY) {
                p.setStatus(Status.FAILED);
                p.setExitReason(reason);
                positions.save(p);
            } else {
                closeInBook(p, prices.get(p.getTicker()), reason);
            }
        }
        return ps.size();
    }

    private Order waitBriefly(Order o) {
        for (int i = 0; i < 3 && o != null && !"filled".equals(o.status()) && !DEAD.contains(o.status()); i++) {
            try {
                Thread.sleep(700);
                o = alpaca.getOrder(o.id());
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                break;
            } catch (Exception e) {
                break; // reconcile() will pick it up
            }
        }
        return o;
    }

    private static String clientId(Strategy s, String ticker) {
        String code = switch (s) { case MOMENTUM -> "MOM"; case MOMENTUM_LOWVOL -> "MLV"; case SWING -> "SWG"; case USER -> "USR"; case CLAUDE -> "CLD"; };
        return code + "-" + ticker + "-" + Long.toString(System.currentTimeMillis(), 36);
    }

    public void record(Strategy s, TradeExecution.Action action, String ticker, String side, BigDecimal notional,
                       BigDecimal refPrice, BigDecimal stop, Order o, String reason) {
        try {
            executions.save(TradeExecution.builder()
                .strategy(s == null ? null : s.name())
                .ticker(ticker).action(action).side(side)
                .notional(notional).referencePrice(refPrice).stopLossPrice(stop)
                .brokerOrderId(o == null ? null : o.id())
                .clientOrderId(o == null ? null : o.clientOrderId())
                .reason(s == null ? reason : "[" + s.name() + "] " + reason)
                .mode(props.getAlpaca().getBaseUrl().contains("paper") ? "paper" : "live")
                .build());
        } catch (Exception e) {
            log.error("Failed to record {} {} for {}: {}", s, action, ticker, reason, e);
        }
    }
}
