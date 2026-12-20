package com.stockpulse.agent.trading.strategy;

import com.stockpulse.agent.signals.Indicators;
import com.stockpulse.agent.signals.Indicators.Series;

import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.stream.Collectors;

/**
 * The paper-trading strategies' decision rules, as pure functions of daily bars.
 * These mirror scripts/backtest/strategy_backtest.py; change both together.
 *
 * Backtest (Oct 2024 - Dec 2026, ~420 current S&P 500 stocks, 5 bp per side) is in
 * docs/PAPER_TRADING.md. Short version: none of these reliably beat buy-and-hold on a
 * risk-adjusted basis; paper trading them side by side is the experiment.
 */
public final class StrategyRules {

    private StrategyRules() {}

    public enum Strategy {
        /** Top N by 12-1 momentum, equal weight, monthly rebalance. */
        MOMENTUM,
        /** From the top 4N by momentum, the N with the lowest 63-day volatility; monthly. */
        MOMENTUM_LOWVOL,
        /** RSI(2) < 10 dip-buying in uptrends (close > SMA200, SPY > SMA200); exit on close > SMA5. */
        SWING,
        /** The user's own trade plans (conditional orders placed through /trading/plans). */
        USER,
        /** Claude's trade plans, placed the same way, so the two can be compared. */
        CLAUDE
    }

    public static final int MOMENTUM_MIN_BARS = 253;
    public static final int SWING_MIN_BARS = 201;
    public static final double SWING_RSI2_MAX = 10;
    public static final double SWING_STOP_ATR = 3.0;
    public static final int SWING_MAX_HOLD_DAYS = 10;
    public static final double MIN_PRICE = 5.0;

    /** Momentum ranking: highest 12-1 momentum first. Tickers without a year of history are dropped. */
    public static List<String> rankByMomentum(Map<String, Series> universe) {
        return universe.entrySet().stream()
            .filter(e -> e.getValue().size() >= MOMENTUM_MIN_BARS)
            .filter(e -> e.getValue().close()[e.getValue().last()] >= MIN_PRICE)
            .map(e -> Map.entry(e.getKey(), Indicators.momentum12_1(e.getValue().close(), e.getValue().last())))
            .filter(e -> !Double.isNaN(e.getValue()))
            .sorted(Map.Entry.<String, Double>comparingByValue().reversed().thenComparing(Map.Entry.comparingByKey()))
            .map(Map.Entry::getKey)
            .collect(Collectors.toList());
    }

    public static List<String> selectMomentum(Map<String, Series> universe, int n) {
        return rankByMomentum(universe).stream().limit(n).collect(Collectors.toList());
    }

    public static List<String> selectMomentumLowVol(Map<String, Series> universe, int n) {
        return rankByMomentum(universe).stream()
            .limit(4L * n)
            .map(t -> Map.entry(t, Indicators.volatility(universe.get(t).close(), universe.get(t).last(), 63)))
            .filter(e -> !Double.isNaN(e.getValue()))
            .sorted(Map.Entry.<String, Double>comparingByValue().thenComparing(Map.Entry.comparingByKey()))
            .limit(n)
            .map(Map.Entry::getKey)
            .collect(Collectors.toList());
    }

    /** Market regime: SPY above its 200-day average. */
    public static boolean bullRegime(Series spy) {
        if (spy == null || spy.size() < 200) return false;
        return spy.close()[spy.last()] > Indicators.sma(spy.close(), spy.last(), 200);
    }

    public record SwingEntry(String ticker, double price, double stop, double rsi2) {}

    /**
     * Swing entry at the last bar: close > SMA200, RSI(2) < 10, price >= $5, and SPY in a bull regime.
     * The stop is 3 ATR(14) below the entry price.
     */
    public static Optional<SwingEntry> swingEntry(String ticker, Series s, boolean bullRegime) {
        if (!bullRegime || s.size() < SWING_MIN_BARS) return Optional.empty();
        int i = s.last();
        double c = s.close()[i];
        if (c < MIN_PRICE) return Optional.empty();
        double sma200 = Indicators.sma(s.close(), i, 200);
        double rsi2 = Indicators.rsi(s.close(), i, 2);
        double atr = Indicators.atr(s, i, 14);
        if (Double.isNaN(sma200) || Double.isNaN(rsi2) || Double.isNaN(atr)) return Optional.empty();
        if (c <= sma200 || rsi2 >= SWING_RSI2_MAX) return Optional.empty();
        return Optional.of(new SwingEntry(ticker, c, c - SWING_STOP_ATR * atr, rsi2));
    }

    /** Most oversold first, so limited slots go to the deepest dips. (The backtest had no slot limit.) */
    public static Comparator<SwingEntry> swingPriority() {
        return Comparator.comparingDouble(SwingEntry::rsi2).thenComparing(SwingEntry::ticker);
    }

    public enum ExitReason { STOP, SIGNAL, TIME }

    /**
     * Swing exit. {@code s} must end with the current price as its last bar (append a provisional
     * bar intraday) so SMA(5) includes it, as in the backtest. {@code tradingDaysHeld} counts
     * sessions since entry.
     */
    public static Optional<ExitReason> swingExit(Series s, double price, double stop, int tradingDaysHeld) {
        if (price <= stop) return Optional.of(ExitReason.STOP);
        double sma5 = Indicators.sma(s.close(), s.last(), 5);
        if (!Double.isNaN(sma5) && price > sma5) return Optional.of(ExitReason.SIGNAL);
        if (tradingDaysHeld >= SWING_MAX_HOLD_DAYS) return Optional.of(ExitReason.TIME);
        return Optional.empty();
    }
}
