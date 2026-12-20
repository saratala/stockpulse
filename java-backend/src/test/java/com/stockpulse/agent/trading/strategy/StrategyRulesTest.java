package com.stockpulse.agent.trading.strategy;

import com.stockpulse.agent.signals.Indicators.Series;
import org.junit.jupiter.api.Test;

import java.time.LocalDate;
import java.util.*;

import static org.junit.jupiter.api.Assertions.*;

class StrategyRulesTest {

    static Series series(double[] c) {
        int n = c.length;
        LocalDate[] d = new LocalDate[n];
        double[] o = new double[n], h = new double[n], l = new double[n];
        long[] v = new long[n];
        for (int i = 0; i < n; i++) {
            d[i] = LocalDate.of(2024, 1, 1).plusDays(i);
            o[i] = i == 0 ? c[0] : c[i - 1];
            h[i] = Math.max(o[i], c[i]) * 1.01;
            l[i] = Math.min(o[i], c[i]) * 0.99;
            v[i] = 1_000_000;
        }
        return new Series(d, o, h, l, c, v);
    }

    /** {@code n} closes growing {@code dailyPct} per day from 100. */
    static double[] growth(int n, double dailyPct) {
        double[] c = new double[n];
        c[0] = 100;
        for (int i = 1; i < n; i++) c[i] = c[i - 1] * (1 + dailyPct);
        return c;
    }

    @Test
    void momentumRanksStrongestFirstAndNeedsAYear() {
        Map<String, Series> u = new LinkedHashMap<>();
        u.put("SLOW", series(growth(300, 0.0005)));
        u.put("FAST", series(growth(300, 0.002)));
        u.put("DOWN", series(growth(300, -0.001)));
        u.put("YOUNG", series(growth(100, 0.01)));
        assertEquals(List.of("FAST", "SLOW", "DOWN"), StrategyRules.rankByMomentum(u));
        assertEquals(List.of("FAST"), StrategyRules.selectMomentum(u, 1));
    }

    @Test
    void lowVolPicksCalmestAmongTheStrong() {
        Map<String, Series> u = new LinkedHashMap<>();
        double[] choppy = growth(300, 0.002);
        for (int i = 250; i < 300; i++) choppy[i] *= (i % 2 == 0 ? 1.05 : 0.95);
        u.put("CHOPPY", series(choppy));
        u.put("SMOOTH", series(growth(300, 0.0015)));
        assertEquals(List.of("SMOOTH"), StrategyRules.selectMomentumLowVol(u, 1));
    }

    @Test
    void swingEntryNeedsUptrendDipAndBullRegime() {
        double[] c = growth(260, 0.002);
        // three sharp down days at the end: RSI(2) collapses, still above the 200-day average
        c[257] = c[256] * 0.97; c[258] = c[257] * 0.97; c[259] = c[258] * 0.97;
        Series s = series(c);
        Optional<StrategyRules.SwingEntry> e = StrategyRules.swingEntry("X", s, true);
        assertTrue(e.isPresent());
        assertTrue(e.get().rsi2() < 10);
        assertTrue(e.get().stop() < e.get().price());
        assertTrue(StrategyRules.swingEntry("X", s, false).isEmpty(), "no entries in a bear regime");
        assertTrue(StrategyRules.swingEntry("X", series(growth(260, 0.002)), true).isEmpty(), "no dip, no entry");
    }

    @Test
    void swingEntryRejectsDowntrends() {
        double[] c = growth(260, -0.002);
        c[259] = c[258] * 0.95;
        assertTrue(StrategyRules.swingEntry("X", series(c), true).isEmpty());
    }

    @Test
    void swingExitOrder() {
        double[] c = growth(30, 0.0);
        Series flat = series(c); // SMA5 = 100
        assertEquals(Optional.of(StrategyRules.ExitReason.STOP), StrategyRules.swingExit(flat, 90, 95, 1));
        double[] up = c.clone();
        up[29] = 103;
        assertEquals(Optional.of(StrategyRules.ExitReason.SIGNAL), StrategyRules.swingExit(series(up), 103, 95, 1));
        double[] down = c.clone();
        down[29] = 98;
        assertEquals(Optional.empty(), StrategyRules.swingExit(series(down), 98, 95, 3));
        assertEquals(Optional.of(StrategyRules.ExitReason.TIME), StrategyRules.swingExit(series(down), 98, 95, 10));
    }

    @Test
    void bullRegimeNeeds200Days() {
        assertTrue(StrategyRules.bullRegime(series(growth(220, 0.001))));
        assertFalse(StrategyRules.bullRegime(series(growth(220, -0.001))));
        assertFalse(StrategyRules.bullRegime(series(growth(100, 0.01))));
    }
}
