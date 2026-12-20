package com.stockpulse.agent.signals;

import java.time.LocalDate;
import java.util.Arrays;

/**
 * Pure technical-indicator math over daily bars. No I/O, no randomness: the same bars always give
 * the same numbers, which is what makes signals reproducible and backtestable.
 *
 * Conventions: arrays are oldest-first; {@code end} is the index of the bar being evaluated
 * (inclusive). Methods return {@link Double#NaN} when there is not enough history.
 * Formulas match scripts/backtest/strategy_backtest.py so live signals equal backtested ones.
 */
public final class Indicators {

    private Indicators() {}

    /** Daily bars, oldest first. Prices should be split/dividend adjusted. */
    public record Series(LocalDate[] dates, double[] open, double[] high, double[] low, double[] close, long[] volume) {
        public int size() {
            return close.length;
        }

        public int last() {
            return close.length - 1;
        }

        /** A copy with one more bar appended (e.g. today's live price as a provisional bar). */
        public Series append(LocalDate date, double open, double high, double low, double close, long volume) {
            int n = size();
            LocalDate[] d = Arrays.copyOf(dates, n + 1);
            double[] o = Arrays.copyOf(this.open, n + 1), h = Arrays.copyOf(this.high, n + 1),
                l = Arrays.copyOf(this.low, n + 1), c = Arrays.copyOf(this.close, n + 1);
            long[] v = Arrays.copyOf(this.volume, n + 1);
            d[n] = date; o[n] = open; h[n] = high; l[n] = low; c[n] = close; v[n] = volume;
            return new Series(d, o, h, l, c, v);
        }
    }

    public static double sma(double[] x, int end, int n) {
        if (end - n + 1 < 0 || end >= x.length) return Double.NaN;
        double s = 0;
        for (int i = end - n + 1; i <= end; i++) s += x[i];
        return s / n;
    }

    /** Cutler's RSI: simple averages of gains and losses over {@code n} bars. */
    public static double rsi(double[] c, int end, int n) {
        if (end - n < 0 || end >= c.length) return Double.NaN;
        double gain = 0, loss = 0;
        for (int i = end - n + 1; i <= end; i++) {
            double d = c[i] - c[i - 1];
            if (d > 0) gain += d; else loss -= d;
        }
        if (loss == 0) return gain == 0 ? 50 : 100;
        return 100 - 100 / (1 + gain / loss);
    }

    /** Average true range: simple mean of the last {@code n} true ranges. */
    public static double atr(Series s, int end, int n) {
        if (end - n < 0 || end >= s.size()) return Double.NaN;
        double sum = 0;
        for (int i = end - n + 1; i <= end; i++) sum += trueRange(s, i);
        return sum / n;
    }

    private static double trueRange(Series s, int i) {
        double pc = s.close()[i - 1];
        return Math.max(s.high()[i] - s.low()[i], Math.max(Math.abs(s.high()[i] - pc), Math.abs(s.low()[i] - pc)));
    }

    /** 12-1 momentum: return from 252 to 21 trading days ago (skips the most recent month). */
    public static double momentum12_1(double[] c, int end) {
        if (end - 252 < 0 || end >= c.length || c[end - 252] <= 0) return Double.NaN;
        return c[end - 21] / c[end - 252] - 1;
    }

    /** Population standard deviation of daily returns over the last {@code n} bars. */
    public static double volatility(double[] c, int end, int n) {
        if (end - n < 0 || end >= c.length) return Double.NaN;
        double[] r = new double[n];
        double mean = 0;
        for (int k = 0; k < n; k++) {
            int i = end - n + 1 + k;
            r[k] = c[i] / c[i - 1] - 1;
            mean += r[k];
        }
        mean /= n;
        double var = 0;
        for (double x : r) var += (x - mean) * (x - mean);
        return Math.sqrt(var / n);
    }

    /** Highest close over the last {@code n} bars, including {@code end}. */
    public static double highestClose(double[] c, int end, int n) {
        if (end - n + 1 < 0 || end >= c.length) return Double.NaN;
        double m = Double.NEGATIVE_INFINITY;
        for (int i = end - n + 1; i <= end; i++) m = Math.max(m, c[i]);
        return m;
    }

    /** Stochastic %K (0-100): where the close sits in the {@code n}-bar high/low range. */
    public static double stochasticK(Series s, int end, int n) {
        if (end - n + 1 < 0 || end >= s.size()) return Double.NaN;
        double hi = Double.NEGATIVE_INFINITY, lo = Double.POSITIVE_INFINITY;
        for (int i = end - n + 1; i <= end; i++) {
            hi = Math.max(hi, s.high()[i]);
            lo = Math.min(lo, s.low()[i]);
        }
        return hi == lo ? 50 : (s.close()[end] - lo) / (hi - lo) * 100;
    }

    /** Exponential moving average seeded with the first value, evaluated at {@code end}. */
    public static double ema(double[] x, int end, int n) {
        if (end < n - 1 || end >= x.length) return Double.NaN;
        double k = 2.0 / (n + 1);
        double e = x[0];
        for (int i = 1; i <= end; i++) e = x[i] * k + e * (1 - k);
        return e;
    }

    /** MACD line: EMA(12) - EMA(26). */
    public static double macd(double[] c, int end) {
        if (end < 26) return Double.NaN;
        return ema(c, end, 12) - ema(c, end, 26);
    }

    /** Position inside the 20-bar, 2-sigma Bollinger band: 0 = lower band, 1 = upper band (clamped). */
    public static double bollingerPosition(double[] c, int end, int n) {
        double m = sma(c, end, n);
        if (Double.isNaN(m)) return Double.NaN;
        double var = 0;
        for (int i = end - n + 1; i <= end; i++) var += (c[i] - m) * (c[i] - m);
        double sd = Math.sqrt(var / n);
        if (sd == 0) return 0.5;
        return Math.max(0, Math.min(1, (c[end] - (m - 2 * sd)) / (4 * sd)));
    }

    /** Volume on {@code end} divided by the average of the previous {@code n} bars. */
    public static double volumeRatio(long[] v, int end, int n) {
        if (end - n < 0 || end >= v.length) return Double.NaN;
        double s = 0;
        for (int i = end - n; i < end; i++) s += v[i];
        return s == 0 ? Double.NaN : v[end] / (s / n);
    }

    /** Wilder's ADX (trend strength, 0-100). Needs about 2n+1 bars. */
    public static double adx(Series s, int end, int n) {
        if (end - 2 * n < 0 || end >= s.size()) return Double.NaN;
        int start = end - 2 * n + 1; // first bar whose TR/DM we use
        double trS = 0, pS = 0, mS = 0;
        for (int i = start; i < start + n; i++) {
            trS += trueRange(s, i);
            double[] dm = directionalMove(s, i);
            pS += dm[0];
            mS += dm[1];
        }
        double dxSum = dx(pS, mS);
        double adx = Double.NaN;
        int count = 1;
        for (int i = start + n; i <= end; i++) {
            double[] dm = directionalMove(s, i);
            trS = trS - trS / n + trueRange(s, i);
            pS = pS - pS / n + dm[0];
            mS = mS - mS / n + dm[1];
            double d = dx(pS, mS);
            if (count < n) {
                dxSum += d;
                count++;
                if (count == n) adx = dxSum / n;
            } else {
                adx = (adx * (n - 1) + d) / n;
            }
        }
        return adx;
    }

    private static double[] directionalMove(Series s, int i) {
        double up = s.high()[i] - s.high()[i - 1];
        double down = s.low()[i - 1] - s.low()[i];
        return new double[]{up > down && up > 0 ? up : 0, down > up && down > 0 ? down : 0};
    }

    private static double dx(double plus, double minus) {
        double sum = plus + minus;
        return sum == 0 ? 0 : Math.abs(plus - minus) / sum * 100;
    }
}
