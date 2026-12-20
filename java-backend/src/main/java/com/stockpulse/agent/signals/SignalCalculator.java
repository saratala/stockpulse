package com.stockpulse.agent.signals;

import com.stockpulse.agent.signals.Indicators.Series;

import java.util.ArrayList;
import java.util.List;

/**
 * Deterministic signal and screening scores from daily bars plus recent news sentiment.
 * Replaces the old random-number placeholders: identical inputs always give identical outputs.
 *
 * Signal: a trend score from three votes (close vs 50-day average, 50- vs 200-day average,
 * 12-1 momentum), each +1 or -1. BULLISH at +2 or more unless RSI(14) >= 70; BEARISH at -2 or
 * less unless RSI(14) <= 30; otherwise NEUTRAL. Confidence starts at 50 + 10 per vote and is
 * nudged up to 15 points by news sentiment that agrees (or down when it disagrees).
 *
 * These are descriptive, not predictive: the backtest in docs/PAPER_TRADING.md found no
 * short-term edge in rules like this. Predicted prices are directional targets sized at a quarter
 * of the stock's typical move over the horizon, so prediction validation measures direction.
 */
public final class SignalCalculator {

    private SignalCalculator() {}

    public enum Direction { BULLISH, BEARISH, NEUTRAL }

    /** Average LLM sentiment over the last 48 hours; {@code avgScore} is null when there is no news. */
    public record Sentiment(Double avgScore, Double avgConfidence, int articles) {
        public static final Sentiment NONE = new Sentiment(null, null, 0);
    }

    public record Result(
        Direction direction, double confidence, double screeningScore, int trendScore,
        double rsi14, double macd, double bollingerPosition, double adx, double stochK,
        double volumeRatio, boolean emaStackAligned, double support, double resistance,
        double predicted1h, double predicted1d, double predicted1w, List<String> reasons) {}

    public static final int MIN_BARS = 60;

    /** @param s daily bars ending with the current price as the last bar */
    public static Result calculate(Series s, Sentiment sentiment) {
        if (s == null || s.size() < MIN_BARS) return null;
        int i = s.last();
        double[] c = s.close();
        double price = c[i];
        List<String> reasons = new ArrayList<>();

        int trend = 0;
        double sma50 = Indicators.sma(c, i, 50);
        trend += price > sma50 ? 1 : -1;
        reasons.add(String.format("Price %s 50-day average (%.2f)", price > sma50 ? "above" : "below", sma50));
        double sma200 = Indicators.sma(c, i, 200);
        if (!Double.isNaN(sma200)) {
            trend += sma50 > sma200 ? 1 : -1;
            reasons.add(String.format("50-day average %s 200-day (%.2f)", sma50 > sma200 ? "above" : "below", sma200));
        }
        double mom = Indicators.momentum12_1(c, i);
        if (!Double.isNaN(mom)) {
            trend += mom > 0 ? 1 : -1;
            reasons.add(String.format("12-month momentum %+.1f%%", mom * 100));
        }

        double rsi = Indicators.rsi(c, i, 14);
        Direction dir = Direction.NEUTRAL;
        if (trend >= 2 && rsi < 70) dir = Direction.BULLISH;
        else if (trend <= -2 && rsi > 30) dir = Direction.BEARISH;
        if (trend >= 2 && rsi >= 70) reasons.add(String.format("RSI %.0f overbought: no buy signal", rsi));
        if (trend <= -2 && rsi <= 30) reasons.add(String.format("RSI %.0f oversold: no sell signal", rsi));

        Double sent = sentiment == null ? null : sentiment.avgScore();
        double confidence = 50;
        if (dir != Direction.NEUTRAL) {
            confidence = 50 + 10 * Math.abs(trend);
            if (sent != null) {
                double nudge = Math.min(15, Math.abs(sent) * 30);
                boolean agrees = (dir == Direction.BULLISH) == (sent > 0);
                confidence += agrees ? nudge : -nudge;
            }
            confidence = Math.max(50, Math.min(95, confidence));
        }
        if (sent != null) {
            reasons.add(String.format("News sentiment %+.2f over %d articles (48h)", sent, sentiment.articles()));
        }

        double adx = Indicators.adx(s, i, 14);
        double vr = Indicators.volumeRatio(s.volume(), i, 20);
        double score = 50 + 8 * trend;
        if (rsi >= 40 && rsi <= 65) score += 5;
        if (!Double.isNaN(adx) && adx > 25) score += 5;
        if (!Double.isNaN(vr) && vr > 1.5) score += 5;
        if (sent != null) score += 10 * sent;
        score = Math.max(0, Math.min(100, score));

        double ema8 = Indicators.ema(c, i, 8), ema21 = Indicators.ema(c, i, 21), ema50 = Indicators.ema(c, i, 50);
        double vol20 = Indicators.volatility(c, i, 20);
        int d = dir == Direction.BULLISH ? 1 : dir == Direction.BEARISH ? -1 : 0;
        double lo = Double.POSITIVE_INFINITY, hi = Double.NEGATIVE_INFINITY;
        for (int k = Math.max(0, i - 19); k <= i; k++) {
            lo = Math.min(lo, s.low()[k]);
            hi = Math.max(hi, s.high()[k]);
        }

        return new Result(dir, confidence, score, trend, rsi, Indicators.macd(c, i),
            Indicators.bollingerPosition(c, i, 20), adx, Indicators.stochasticK(s, i, 14), vr,
            ema8 > ema21 && ema21 > ema50, lo, hi,
            target(price, d, vol20, 1.0 / 6.5), target(price, d, vol20, 1), target(price, d, vol20, 5), reasons);
    }

    private static double target(double price, int dir, double dailyVol, double days) {
        if (Double.isNaN(dailyVol)) return price;
        return price * (1 + dir * 0.25 * dailyVol * Math.sqrt(days));
    }

    /** "immediate" / "short-term" / "negligible" from how much and how strong the recent news is. */
    public static String sentimentImpact(Sentiment s) {
        if (s == null || s.avgScore() == null) return "negligible";
        double a = Math.abs(s.avgScore());
        if (s.articles() >= 5 && a > 0.3) return "immediate";
        if (a > 0.15) return "short-term";
        return "negligible";
    }
}
