package com.stockpulse.agent.trading.strategy;

import org.junit.jupiter.api.Test;

import java.math.BigDecimal;

import static org.junit.jupiter.api.Assertions.*;

class TradePlanTest {

    static TradePlan plan(TradePlan.Trigger t, String trig, String stop, String target) {
        return TradePlan.builder().symbol("SNDU").triggerSymbol("SNDK").triggerType(t)
            .triggerPrice(trig == null ? null : new BigDecimal(trig))
            .stopPrice(new BigDecimal(stop)).targetPrice(new BigDecimal(target))
            .notional(new BigDecimal("2000")).build();
    }

    static BigDecimal px(String v) {
        return new BigDecimal(v);
    }

    @Test
    void longPlanOnTheUnderlying() {
        TradePlan p = plan(TradePlan.Trigger.ABOVE, "98.40", "88", "106");
        assertTrue(p.bullishOnTrigger());
        assertFalse(p.triggered(px("98.39")));
        assertTrue(p.triggered(px("98.40")));
        assertTrue(p.stopHit(px("88")));
        assertFalse(p.stopHit(px("89")));
        assertTrue(p.targetHit(px("106.5")));
        assertFalse(p.triggered(null));
    }

    @Test
    void inversePlanFlipsStopAndTarget() {
        // Buy SNDQ (2x short) when SNDK breaks below 82; stop if SNDK climbs back to 90, target 72.50.
        TradePlan p = plan(TradePlan.Trigger.BELOW, "82", "90", "72.50");
        assertFalse(p.bullishOnTrigger());
        assertTrue(p.triggered(px("81.90")));
        assertFalse(p.triggered(px("82.10")));
        assertTrue(p.stopHit(px("90.20")));
        assertFalse(p.stopHit(px("85")));
        assertTrue(p.targetHit(px("72")));
    }

    @Test
    void nowAlwaysTriggers() {
        assertTrue(plan(TradePlan.Trigger.NOW, null, "5", "8").triggered(null));
    }
}
