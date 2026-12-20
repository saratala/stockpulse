package com.stockpulse.agent.signals;

import com.stockpulse.agent.signals.Indicators.Series;
import org.junit.jupiter.api.Test;

import java.time.LocalDate;

import static org.junit.jupiter.api.Assertions.*;

class IndicatorsTest {

    static Series series(double... closes) {
        int n = closes.length;
        LocalDate[] d = new LocalDate[n];
        double[] o = new double[n], h = new double[n], l = new double[n];
        long[] v = new long[n];
        for (int i = 0; i < n; i++) {
            d[i] = LocalDate.of(2025, 1, 1).plusDays(i);
            o[i] = i == 0 ? closes[0] : closes[i - 1];
            h[i] = Math.max(o[i], closes[i]) + 1;
            l[i] = Math.min(o[i], closes[i]) - 1;
            v[i] = 1000;
        }
        return new Series(d, o, h, l, closes.clone(), v);
    }

    static double[] ramp(int n, double start, double step) {
        double[] c = new double[n];
        for (int i = 0; i < n; i++) c[i] = start + i * step;
        return c;
    }

    @Test
    void smaAveragesTheWindow() {
        assertEquals(4.0, Indicators.sma(new double[]{1, 2, 3, 4, 5, 6}, 4, 3), 1e-12); // 3,4,5
        assertTrue(Double.isNaN(Indicators.sma(new double[]{1, 2}, 1, 3)));
    }

    @Test
    void rsiExtremesAndMidpoint() {
        assertEquals(100, Indicators.rsi(ramp(20, 10, 1), 19, 14), 1e-9);
        assertEquals(0, Indicators.rsi(ramp(20, 50, -1), 19, 14), 1e-9);
        // equal gains and losses -> 50
        assertEquals(50, Indicators.rsi(new double[]{10, 11, 10, 11, 10}, 4, 4), 1e-9);
    }

    @Test
    void atrOfConstantRangeBars() {
        // each bar: high = max(open, close) + 1, low = min - 1; with step 1 the true range is 3
        Series s = series(ramp(30, 100, 1));
        assertEquals(3.0, Indicators.atr(s, 29, 14), 1e-9);
    }

    @Test
    void momentumSkipsTheLastMonth() {
        double[] c = ramp(300, 100, 1);
        int end = 299;
        assertEquals(c[end - 21] / c[end - 252] - 1, Indicators.momentum12_1(c, end), 1e-12);
        assertTrue(Double.isNaN(Indicators.momentum12_1(c, 200)));
    }

    @Test
    void volatilityOfConstantGrowthIsZero() {
        double[] c = new double[40];
        c[0] = 100;
        for (int i = 1; i < 40; i++) c[i] = c[i - 1] * 1.01;
        assertEquals(0, Indicators.volatility(c, 39, 20), 1e-12);
    }

    @Test
    void bollingerAndStochasticAreBounded() {
        Series s = series(ramp(40, 100, 1));
        // straight line up: (9.5 + 2*5.77) / (4*5.77) = 0.912 of the band
        assertEquals(0.912, Indicators.bollingerPosition(s.close(), 39, 20), 1e-3);
        double[] spike = ramp(40, 100, 0);
        spike[39] = 150;
        assertEquals(1.0, Indicators.bollingerPosition(spike, 39, 20), 1e-12); // clamped
        double k = Indicators.stochasticK(s, 39, 14);
        assertTrue(k > 90 && k <= 100);
    }

    @Test
    void adxIsHighInAStraightTrend() {
        Series s = series(ramp(60, 100, 2));
        double adx = Indicators.adx(s, 59, 14);
        assertTrue(adx > 90, "adx=" + adx);
        assertTrue(Double.isNaN(Indicators.adx(s, 20, 14)));
    }

    @Test
    void volumeRatioAgainstPriorAverage() {
        long[] v = {100, 100, 100, 100, 300};
        assertEquals(3.0, Indicators.volumeRatio(v, 4, 4), 1e-12);
    }

    @Test
    void appendAddsAProvisionalBar() {
        Series s = series(1, 2, 3);
        Series t = s.append(LocalDate.of(2025, 2, 1), 3, 5, 2, 4, 10);
        assertEquals(3, s.size());
        assertEquals(4, t.size());
        assertEquals(4, t.close()[3]);
    }
}
