package com.stockpulse.agent.trading.strategy;

import com.stockpulse.agent.trading.TradeExecution;
import com.stockpulse.agent.trading.alpaca.AlpacaClient;
import com.stockpulse.agent.trading.alpaca.AlpacaModels.Position;
import com.stockpulse.agent.trading.alpaca.AlpacaModels.Snapshot;
import com.stockpulse.agent.trading.strategy.StrategyRules.Strategy;
import com.stockpulse.agent.trading.strategy.TradePlan.Status;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.*;

/** Creates and runs trade plans: trigger checks, entries, stop/target exits, expiry and OCO cancels. */
@Service
@RequiredArgsConstructor
@Slf4j
public class TradePlanService {

    private final TradePlanRepository plans;
    private final StrategyPositionRepository positions;
    private final StrategyBook book;
    private final AlpacaClient alpaca;

    public record PlanRequest(String strategy, String symbol, String triggerSymbol, String trigger,
                              BigDecimal triggerPrice, BigDecimal stopPrice, BigDecimal targetPrice,
                              BigDecimal notional, String ocoGroup, java.time.OffsetDateTime expiresAt, String note) {}

    public TradePlan create(PlanRequest r) {
        Strategy s = Strategy.valueOf(r.strategy() == null ? "USER" : r.strategy().toUpperCase());
        if (s != Strategy.USER && s != Strategy.CLAUDE) {
            throw new IllegalArgumentException("strategy must be USER or CLAUDE");
        }
        if (r.symbol() == null || r.symbol().isBlank()) throw new IllegalArgumentException("symbol is required");
        TradePlan.Trigger trig = TradePlan.Trigger.valueOf(r.trigger() == null ? "NOW" : r.trigger().toUpperCase());
        if (trig != TradePlan.Trigger.NOW && (r.triggerPrice() == null || r.triggerPrice().signum() <= 0)) {
            throw new IllegalArgumentException("triggerPrice is required for ABOVE/BELOW");
        }
        if (r.stopPrice() == null || r.targetPrice() == null || r.stopPrice().compareTo(r.targetPrice()) == 0) {
            throw new IllegalArgumentException("stopPrice and targetPrice are required and must differ");
        }
        if (r.notional() == null || r.notional().compareTo(BigDecimal.ONE) < 0) {
            throw new IllegalArgumentException("notional must be at least $1");
        }
        BigDecimal committed = plans.findByStatusIn(List.of(Status.WAITING)).stream()
            .filter(p -> p.getStrategy() == s && (p.getOcoGroup() == null || !p.getOcoGroup().equals(r.ocoGroup())))
            .map(TradePlan::getNotional).reduce(BigDecimal.ZERO, BigDecimal::add);
        BigDecimal cash = book.cash(s);
        if (r.notional().compareTo(cash.subtract(committed)) > 0) {
            throw new IllegalArgumentException("notional " + r.notional() + " exceeds " + s + " cash " + cash
                + " minus " + committed + " reserved by waiting plans");
        }
        String sym = r.symbol().trim().toUpperCase();
        TradePlan p = plans.save(TradePlan.builder()
            .strategy(s).symbol(sym)
            .triggerSymbol(r.triggerSymbol() == null || r.triggerSymbol().isBlank() ? sym : r.triggerSymbol().trim().toUpperCase())
            .triggerType(trig).triggerPrice(r.triggerPrice())
            .stopPrice(r.stopPrice()).targetPrice(r.targetPrice()).notional(r.notional())
            .ocoGroup(r.ocoGroup())
            .expiresAt(r.expiresAt() == null ? null : r.expiresAt().atZoneSameInstant(java.time.ZoneOffset.UTC).toLocalDateTime())
            .note(r.note())
            .status(Status.WAITING).build());
        book.record(s, TradeExecution.Action.SKIPPED, sym, null, r.notional(), r.triggerPrice(), null, null,
            "PLAN_CREATED #" + p.getId() + ": " + describe(p));
        return p;
    }

    public List<TradePlan> list() {
        return plans.findAllByOrderByCreatedAtDesc();
    }

    /** Cancels a waiting plan, or closes an active plan's position at market on the next run. */
    public TradePlan cancel(long id) {
        TradePlan p = plans.findById(id).orElseThrow(() -> new NoSuchElementException("plan " + id));
        if (p.getStatus() == Status.WAITING) {
            finish(p, Status.CANCELLED, "cancelled by request");
        } else if (p.getStatus() == Status.ACTIVE) {
            p.setStatusReason("CLOSE_REQUESTED");
            plans.save(p);
        }
        return p;
    }

    /** One pass over live plans. Called by the auto-trader every run while the market is open. */
    public int[] process(Map<String, Position> broker, boolean entriesOk) {
        List<TradePlan> live = plans.findByStatusIn(List.of(Status.WAITING, Status.ACTIVE));
        if (live.isEmpty()) return new int[]{0, 0};
        Set<String> symbols = new HashSet<>();
        live.forEach(p -> { symbols.add(p.getSymbol()); symbols.add(p.getTriggerSymbol()); });
        Map<String, BigDecimal> px = new HashMap<>();
        Map<String, Snapshot> snaps = alpaca.getSnapshots(symbols);
        snaps.forEach((k, v) -> { if (v.price() != null) px.put(k, v.price()); });
        int entries = 0, exits = 0;
        LocalDateTime now = LocalDateTime.now();

        for (TradePlan p : live) {
            BigDecimal trig = px.get(p.getTriggerSymbol());
            if (p.getStatus() == Status.WAITING) {
                if (p.getExpiresAt() != null && now.isAfter(p.getExpiresAt())) {
                    finish(p, Status.EXPIRED, "not triggered before " + p.getExpiresAt());
                    continue;
                }
                if (!p.triggered(trig) || !entriesOk) continue;
                if (p.stopHit(trig)) {
                    // Already through the stop (e.g. a gap): entering would exit immediately.
                    finish(p, Status.CANCELLED, "trigger symbol at " + trig + " is already past the stop " + p.getStopPrice());
                    continue;
                }
                BigDecimal tradePx = px.get(p.getSymbol());
                Optional<StrategyPosition> pos = book.buy(p.getStrategy(), p.getSymbol(), p.getNotional(), tradePx, null,
                    "PLAN #" + p.getId() + " triggered: " + p.getTriggerSymbol() + " " + trig + " (" + describe(p) + ")");
                if (pos.isEmpty()) {
                    finish(p, Status.FAILED, "order failed; see executions");
                    continue;
                }
                p.setStatus(Status.ACTIVE);
                p.setPositionId(pos.get().getId());
                p.setTriggeredAt(now);
                plans.save(p);
                entries++;
                if (p.getOcoGroup() != null) {
                    for (TradePlan other : live) {
                        if (other != p && other.getStatus() == Status.WAITING && p.getOcoGroup().equals(other.getOcoGroup())) {
                            finish(other, Status.CANCELLED, "OCO: plan #" + p.getId() + " triggered");
                        }
                    }
                }
            } else {
                StrategyPosition pos = p.getPositionId() == null ? null : positions.findById(p.getPositionId()).orElse(null);
                if (pos == null || pos.getStatus() == StrategyPosition.Status.FAILED) {
                    finish(p, Status.FAILED, "entry order did not fill");
                } else if (pos.getStatus() == StrategyPosition.Status.CLOSED) {
                    finish(p, Status.DONE, "closed: " + pos.getExitReason() + " pnl " + pos.getRealizedPnl());
                } else if (pos.getStatus() == StrategyPosition.Status.OPEN) {
                    String why = "CLOSE_REQUESTED".equals(p.getStatusReason()) ? "PLAN_CLOSE_REQUESTED"
                        : p.stopHit(trig) ? "PLAN_STOP" : p.targetHit(trig) ? "PLAN_TARGET" : null;
                    if (why != null && book.sell(pos, why + " " + p.getTriggerSymbol() + " " + trig, px.get(p.getSymbol()), broker)) {
                        exits++;
                    }
                }
            }
        }
        return new int[]{entries, exits};
    }

    private void finish(TradePlan p, Status s, String reason) {
        p.setStatus(s);
        p.setStatusReason(reason);
        p.setClosedAt(LocalDateTime.now());
        plans.save(p);
        book.record(p.getStrategy(), s == Status.FAILED ? TradeExecution.Action.ERROR : TradeExecution.Action.SKIPPED,
            p.getSymbol(), null, null, null, null, null, "PLAN #" + p.getId() + " " + s + ": " + reason);
    }

    static String describe(TradePlan p) {
        String when = p.getTriggerType() == TradePlan.Trigger.NOW ? "now"
            : "when " + p.getTriggerSymbol() + (p.getTriggerType() == TradePlan.Trigger.ABOVE ? " >= " : " <= ") + p.getTriggerPrice();
        return String.format("buy $%s %s %s; stop %s %s, target %s %s", p.getNotional(), p.getSymbol(), when,
            p.getTriggerSymbol(), p.getStopPrice(), p.getTriggerSymbol(), p.getTargetPrice());
    }
}
