package com.stockpulse.agent.trading;

import com.stockpulse.agent.marketdata.DailyBarService;
import com.stockpulse.agent.signals.Indicators;
import com.stockpulse.agent.signals.Indicators.Series;
import com.stockpulse.agent.trading.alpaca.AlpacaClient;
import com.stockpulse.agent.trading.alpaca.AlpacaModels.*;
import com.stockpulse.agent.trading.alpaca.AlpacaModels.Clock;
import com.stockpulse.agent.trading.strategy.*;
import com.stockpulse.agent.trading.strategy.StrategyRules.Strategy;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.*;
import java.util.*;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.stream.Collectors;

/**
 * Runs the paper strategies side by side on one Alpaca account, gated by {@link RiskGuard}.
 *
 * Every cycle (default every 5 minutes):
 *   1. Pick up fills of earlier orders.
 *   2. Bail unless trading is allowed (enabled, no kill switch, account usable, market open).
 *   3. SWING stops: close any swing position trading at or below its stop.
 *   4. MOMENTUM / MOMENTUM_LOWVOL: once a month (first eligible run of the month, or the first run
 *      ever), sell names that left the top N and buy the new ones at an equal-weight slot.
 *   5. SWING, once a day shortly before the close: signal/time exits, then new oversold-dip entries.
 * A daily-loss breach blocks new entries but never exits. Every order and skip is logged to
 * trade_executions with its strategy.
 */
@Service
@RequiredArgsConstructor
@Slf4j
public class AutoTraderService {

    static final ZoneId NY = ZoneId.of("America/New_York");

    private final TradingProperties props;
    private final AlpacaClient alpaca;
    private final RiskGuard riskGuard;
    private final StrategyBook book;
    private final TradePlanService plans;
    private final DailyBarService bars;
    private final JdbcTemplate jdbc;

    private final AtomicBoolean running = new AtomicBoolean(false);
    private volatile LocalDateTime lastRunAt;
    private volatile String lastRunSummary = "never run";

    @Scheduled(cron = "${app.trading.cron:0 */5 * * * *}")
    public void scheduledRun() {
        if (!props.isEnabled()) {
            return; // stay silent when disabled; this is the default state
        }
        runOnce();
    }

    /** Runs one full trading cycle. Safe to call manually; overlapping calls are rejected. */
    public RunResult runOnce() {
        if (!running.compareAndSet(false, true)) {
            return new RunResult(false, "A trading run is already in progress", 0, 0, 0);
        }
        try {
            RunResult r = doRun();
            lastRunAt = LocalDateTime.now();
            lastRunSummary = r.message();
            return r;
        } catch (Exception e) {
            log.error("Trading run failed", e);
            book.record(null, TradeExecution.Action.ERROR, "*", null, null, null, null, null, "RUN_FAILED: " + e.getMessage());
            lastRunAt = LocalDateTime.now();
            lastRunSummary = "Run failed: " + e.getMessage();
            return new RunResult(false, lastRunSummary, 0, 0, 0);
        } finally {
            running.set(false);
        }
    }

    private RunResult doRun() {
        if (!alpaca.isConfigured()) {
            return new RunResult(false, "Alpaca not configured", 0, 0, 0);
        }
        RiskGuard.Snapshot snap = snapshot();
        book.reconcile();

        RiskGuard.Decision can = riskGuard.checkCanTrade(snap);
        if (!can.allowed()) {
            return new RunResult(true, "Skipped: " + can.reason(), 0, 0, 0);
        }
        RiskGuard.Decision global = riskGuard.checkGlobal(snap);
        boolean entriesOk = global.allowed();
        ZonedDateTime now = ZonedDateTime.now(NY);
        ZonedDateTime close = snap.clock().nextClose() == null ? now.with(LocalTime.of(16, 0))
            : snap.clock().nextClose().atZoneSameInstant(NY);
        Map<String, Position> broker = brokerPositions(snap);
        Counts n = new Counts();
        List<String> notes = new ArrayList<>();
        if (!entriesOk) notes.add("entries blocked: " + global.reason());

        if (book.config(Strategy.SWING).isEnabled()) {
            swingStops(broker, n);
        }
        int[] planCounts = plans.process(broker, entriesOk);
        n.entries += planCounts[0];
        n.exits += planCounts[1];
        TradingProperties.Strategies cfg = props.getStrategies();
        LocalTime after = LocalTime.parse(cfg.getRebalanceAfter());
        boolean rebalanceWindow = !now.toLocalTime().isBefore(after)
            && now.isBefore(close.minusMinutes(cfg.getRebalanceStopMinutesBeforeClose()));
        for (Strategy s : List.of(Strategy.MOMENTUM, Strategy.MOMENTUM_LOWVOL)) {
            if (!book.config(s).isEnabled() || !rebalanceWindow || !entriesOk) continue;
            StrategyState st = book.state(s);
            LocalDate last = st.getLastRebalanceDate();
            boolean due = last == null || YearMonth.from(last).isBefore(YearMonth.from(now.toLocalDate()));
            if (!due) continue;
            if (book.hasPending(s)) {
                notes.add(s + " waiting for pending orders");
                continue;
            }
            rebalance(s, broker, n);
            notes.add(s + " rebalanced");
        }
        if (book.config(Strategy.SWING).isEnabled()) {
            boolean inWindow = !now.isBefore(close.minusMinutes(cfg.getSwingWindowStartMinutesBeforeClose()))
                && now.isBefore(close.minusMinutes(cfg.getSwingWindowEndMinutesBeforeClose()));
            StrategyState st = book.state(Strategy.SWING);
            if (inWindow && !now.toLocalDate().equals(st.getLastSwingDate())) {
                swingDaily(broker, entriesOk, n);
                notes.add("SWING evaluated");
            }
        }
        String msg = String.format("exits=%d entries=%d skipped=%d%s", n.exits, n.entries, n.skipped,
            notes.isEmpty() ? "" : " (" + String.join("; ", notes) + ")");
        log.info("Auto-trader run complete: {}", msg);
        return new RunResult(true, msg, n.exits, n.entries, n.skipped);
    }

    private static final class Counts {
        int exits, entries, skipped;
    }

    // ---- strategies -----------------------------------------------------------------------------

    private void swingStops(Map<String, Position> broker, Counts n) {
        for (StrategyPosition p : book.live(Strategy.SWING)) {
            if (p.getStatus() != StrategyPosition.Status.OPEN || p.getStopPrice() == null) continue;
            Position bp = broker.get(p.getTicker());
            BigDecimal px = bp == null ? null : bp.currentPrice();
            if (px != null && px.compareTo(p.getStopPrice()) <= 0
                && book.sell(p, "STOP " + px + " <= " + p.getStopPrice(), px, broker)) {
                n.exits++;
            }
        }
    }

    private void rebalance(Strategy s, Map<String, Position> broker, Counts n) {
        int slots = book.config(s).getPositions();
        Map<String, Series> universe = universeSeries();
        List<String> target = s == Strategy.MOMENTUM
            ? StrategyRules.selectMomentum(universe, slots)
            : StrategyRules.selectMomentumLowVol(universe, slots);
        if (target.size() < slots / 2) {
            book.record(s, TradeExecution.Action.SKIPPED, "*", null, null, null, null, null,
                "REBALANCE_SKIPPED: only " + target.size() + " eligible names (daily bars missing? run a 2y backfill)");
            return;
        }
        List<StrategyPosition> held = book.live(s);
        Set<String> heldTickers = held.stream().map(StrategyPosition::getTicker).collect(Collectors.toSet());
        Set<String> symbols = new HashSet<>(target);
        symbols.addAll(heldTickers);
        symbols.add("SPY");
        Map<String, BigDecimal> prices = prices(symbols);

        BigDecimal value = book.value(s, prices);
        BigDecimal slot = value.divide(BigDecimal.valueOf(slots), 2, RoundingMode.DOWN);
        BigDecimal cash = book.cash(s);
        for (StrategyPosition p : held) {
            if (!target.contains(p.getTicker()) && book.sell(p, "REBALANCE: left top " + slots, prices.get(p.getTicker()), broker)) {
                cash = cash.add(StrategyBookHelper.mv(p, prices));
                n.exits++;
            }
        }
        List<String> buys = target.stream().filter(t -> !heldTickers.contains(t)).collect(Collectors.toList());
        for (int i = 0; i < buys.size(); i++) {
            String t = buys.get(i);
            BigDecimal px = prices.get(t);
            if (px == null) {
                book.record(s, TradeExecution.Action.SKIPPED, t, "buy", null, null, null, null, "NO_PRICE");
                n.skipped++;
                continue;
            }
            BigDecimal notional = slot.min(cash.divide(BigDecimal.valueOf(buys.size() - i), 2, RoundingMode.DOWN));
            if (notional.compareTo(BigDecimal.ONE) < 0) {
                book.record(s, TradeExecution.Action.SKIPPED, t, "buy", notional, px, null, null, "NO_CASH");
                n.skipped++;
                continue;
            }
            Series ser = universe.get(t);
            double mom = Indicators.momentum12_1(ser.close(), ser.last());
            String why = String.format("REBALANCE: rank %d of top %d, 12-1 momentum %+.1f%%", target.indexOf(t) + 1, slots, mom * 100);
            if (book.buy(s, t, notional, px, null, why).isPresent()) {
                cash = cash.subtract(notional);
                n.entries++;
            }
        }
        StrategyState st = book.state(s);
        st.setLastRebalanceDate(LocalDate.now(NY));
        startBenchmark(st, prices.get("SPY"));
        book.save(st);
    }

    private void swingDaily(Map<String, Position> broker, boolean entriesOk, Counts n) {
        Strategy s = Strategy.SWING;
        Map<String, Series> universe = universeSeries();
        Set<String> symbols = new HashSet<>(universe.keySet());
        symbols.add("SPY");
        Map<String, Snapshot> snaps = alpaca.getSnapshots(symbols);
        Map<String, BigDecimal> prices = new HashMap<>();
        snaps.forEach((k, v) -> { if (v.price() != null) prices.put(k, v.price()); });

        // Exits first.
        for (StrategyPosition p : book.live(s)) {
            if (p.getStatus() != StrategyPosition.Status.OPEN) continue;
            BigDecimal px = prices.get(p.getTicker());
            if (px == null) continue;
            Series ser = live(p.getTicker(), px, snaps.get(p.getTicker()));
            int held = (int) Arrays.stream(ser.dates()).filter(d -> p.getEntryDate() != null && d.isAfter(p.getEntryDate())).count();
            double stop = p.getStopPrice() == null ? 0 : p.getStopPrice().doubleValue();
            Optional<StrategyRules.ExitReason> exit = StrategyRules.swingExit(ser, px.doubleValue(), stop, held);
            if (exit.isPresent() && book.sell(p, "SWING_" + exit.get() + " after " + held + "d", px, broker)) {
                n.exits++;
            }
        }

        StrategyState st = book.state(s);
        if (entriesOk) {
            BigDecimal spyPx = prices.get("SPY");
            boolean regime = spyPx != null && StrategyRules.bullRegime(live("SPY", spyPx, snaps.get("SPY")));
            Set<String> held = book.live(s).stream().map(StrategyPosition::getTicker).collect(Collectors.toSet());
            int slots = book.config(s).getPositions();
            int free = slots - held.size();
            if (!regime) {
                book.record(s, TradeExecution.Action.SKIPPED, "*", null, null, spyPx, null, null,
                    "NO_ENTRIES: SPY below its 200-day average");
            } else if (free > 0) {
                List<StrategyRules.SwingEntry> cands = new ArrayList<>();
                for (Map.Entry<String, Series> e : universe.entrySet()) {
                    BigDecimal px = prices.get(e.getKey());
                    if (px == null || held.contains(e.getKey())) continue;
                    StrategyRules.swingEntry(e.getKey(), live(e.getKey(), px, snaps.get(e.getKey())), true).ifPresent(cands::add);
                }
                cands.sort(StrategyRules.swingPriority());
                BigDecimal cash = book.cash(s);
                BigDecimal slot = book.value(s, prices).divide(BigDecimal.valueOf(slots), 2, RoundingMode.DOWN);
                for (StrategyRules.SwingEntry c : cands.subList(0, Math.min(free, cands.size()))) {
                    BigDecimal notional = slot.min(cash);
                    if (notional.compareTo(BigDecimal.ONE) < 0) break;
                    String why = String.format("SWING_ENTRY: RSI(2) %.1f, above 200-day average, stop %.2f (3 ATR)", c.rsi2(), c.stop());
                    if (book.buy(s, c.ticker(), notional, BigDecimal.valueOf(c.price()),
                        BigDecimal.valueOf(c.stop()).setScale(4, RoundingMode.HALF_UP), why).isPresent()) {
                        cash = cash.subtract(notional);
                        n.entries++;
                    }
                }
                if (cands.size() > free) {
                    n.skipped += cands.size() - free;
                }
            }
            startBenchmark(st, spyPx);
        }
        st.setLastSwingDate(LocalDate.now(NY));
        book.save(st);
    }

    private Series live(String ticker, BigDecimal price, Snapshot snap) {
        long vol = snap != null && snap.dailyBar() != null && snap.dailyBar().volume() != null ? snap.dailyBar().volume() : 0;
        return bars.seriesWithLivePrice(ticker, price.doubleValue(), vol);
    }

    private void startBenchmark(StrategyState st, BigDecimal spy) {
        if (st.getStartedAt() == null) {
            st.setStartedAt(LocalDateTime.now());
            st.setSpyStartPrice(spy);
        }
    }

    /** Stocks only (ETFs, including the leveraged ones, are excluded), with their completed daily bars. */
    Map<String, Series> universeSeries() {
        List<String> tickers = jdbc.queryForList(
            "SELECT ticker FROM stocks WHERE COALESCE(sector, '') <> 'ETF' AND ticker <> 'SPY' ORDER BY ticker", String.class);
        Map<String, Series> m = new LinkedHashMap<>();
        for (String t : tickers) {
            Series s = bars.completedSeries(t);
            if (s.size() > 0) m.put(t, s);
        }
        return m;
    }

    private Map<String, BigDecimal> prices(Collection<String> symbols) {
        Map<String, BigDecimal> out = new HashMap<>();
        alpaca.getSnapshots(symbols).forEach((k, v) -> { if (v.price() != null) out.put(k, v.price()); });
        return out;
    }

    private static Map<String, Position> brokerPositions(RiskGuard.Snapshot snap) {
        Map<String, Position> m = new HashMap<>();
        if (snap.positions() != null) snap.positions().forEach(p -> m.put(p.symbol().toUpperCase(), p));
        return m;
    }

    private RiskGuard.Snapshot snapshot() {
        Account a = alpaca.getAccount();
        Clock c = alpaca.getClock();
        List<Position> p = alpaca.getPositions();
        return new RiskGuard.Snapshot(a, c, p, OffsetDateTime.now());
    }

    public String mode() {
        return props.getAlpaca().getBaseUrl().contains("paper") ? "paper" : "live";
    }

    public LocalDateTime getLastRunAt() {
        return lastRunAt;
    }

    public String getLastRunSummary() {
        return lastRunSummary;
    }

    public boolean isRunning() {
        return running.get();
    }

    public record RunResult(boolean ok, String message, int exits, int entries, int skipped) {}

    /** Small helper so the rebalance can add expected sale proceeds back to cash. */
    static final class StrategyBookHelper {
        static BigDecimal mv(StrategyPosition p, Map<String, BigDecimal> prices) {
            BigDecimal px = prices.getOrDefault(p.getTicker(), p.getEntryPrice());
            return p.getQty() == null || px == null ? BigDecimal.ZERO : p.getQty().multiply(px);
        }
    }
}
