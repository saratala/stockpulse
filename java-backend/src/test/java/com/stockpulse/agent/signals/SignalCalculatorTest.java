package com.stockpulse.agent.signals;

import com.stockpulse.agent.signals.Indicators.Series;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class SignalCalculatorTest {

    static double[] wave(int n, double drift) {
        double[] c = new double[n];
        for (int i = 0; i < n; i++) c[i] = 100 * Math.pow(1 + drift, i) * (1 + 0.03 * Math.sin(i / 3.0));
        return c;
    }

    @Test
    void sameInputsGiveSameOutputs() {
        Series s = IndicatorsTest.series(wave(300, 0.002));
        SignalCalculator.Result a = SignalCalculator.calculate(s, SignalCalculator.Sentiment.NONE);
        SignalCalculator.Result b = SignalCalculator.calculate(s, SignalCalculator.Sentiment.NONE);
        assertEquals(a, b);
    }

    @Test
    void uptrendIsBullishAndAgreeingNewsRaisesConfidence() {
        Series s = IndicatorsTest.series(wave(300, 0.002));
        SignalCalculator.Result plain = SignalCalculator.calculate(s, SignalCalculator.Sentiment.NONE);
        assertEquals(SignalCalculator.Direction.BULLISH, plain.direction());
        assertEquals(3, plain.trendScore());
        SignalCalculator.Result good = SignalCalculator.calculate(s, new SignalCalculator.Sentiment(0.5, 0.8, 6));
        SignalCalculator.Result bad = SignalCalculator.calculate(s, new SignalCalculator.Sentiment(-0.5, 0.8, 6));
        assertTrue(good.confidence() > plain.confidence());
        assertTrue(bad.confidence() < plain.confidence());
        assertTrue(plain.predicted1w() > s.close()[s.last()]);
    }

    @Test
    void downtrendIsBearish() {
        for (int n = 280; n < 300; n++) {
            SignalCalculator.Result r = SignalCalculator.calculate(IndicatorsTest.series(wave(n, -0.002)), SignalCalculator.Sentiment.NONE);
            assertEquals(-3, r.trendScore());
            // Oversold (RSI <= 30) holds back the sell signal; otherwise a full downtrend is BEARISH.
            assertEquals(r.rsi14() > 30 ? SignalCalculator.Direction.BEARISH : SignalCalculator.Direction.NEUTRAL, r.direction());
        }
    }

    @Test
    void notEnoughHistoryGivesNoSignal() {
        assertNull(SignalCalculator.calculate(IndicatorsTest.series(wave(30, 0.0)), SignalCalculator.Sentiment.NONE));
    }

    @Test
    void impactLabels() {
        assertEquals("negligible", SignalCalculator.sentimentImpact(SignalCalculator.Sentiment.NONE));
        assertEquals("immediate", SignalCalculator.sentimentImpact(new SignalCalculator.Sentiment(0.4, 0.9, 8)));
        assertEquals("short-term", SignalCalculator.sentimentImpact(new SignalCalculator.Sentiment(-0.2, 0.9, 2)));
    }
}
