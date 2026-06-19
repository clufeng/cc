package com.hb.cc.s11;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Pins behaviour of {@link RecoveryState}.
 *
 * <p>Tracks per-loop recovery counters: hasEscalated, recoveryCount,
 * consecutive529, hasAttemptedReactiveCompact, currentModel.
 */
class RecoveryStateTest {

    @Test
    void newState_hasAllCountersAtZero() {
        RecoveryState s = new RecoveryState("primary");
        assertFalse(s.hasEscalated);
        assertEquals(0, s.recoveryCount);
        assertEquals(0, s.consecutive529);
        assertFalse(s.hasAttemptedReactiveCompact);
        assertEquals("primary", s.currentModel);
    }

    @Test
    void switchToFallback_returnsFalse_whenFallbackNull() {
        RecoveryState s = new RecoveryState("primary");
        // Bump to threshold
        s.consecutive529 = 3;
        assertFalse(s.switchToFallback(null, 3));
        assertEquals("primary", s.currentModel);
        assertEquals(3, s.consecutive529);
    }

    @Test
    void switchToFallback_returnsFalse_belowThreshold() {
        RecoveryState s = new RecoveryState("primary");
        s.consecutive529 = 2;
        assertFalse(s.switchToFallback("fallback", 3));
        assertEquals("primary", s.currentModel);
    }

    @Test
    void switchToFallback_returnsTrue_atOrAboveThreshold_resetsCounter() {
        RecoveryState s = new RecoveryState("primary");
        s.consecutive529 = 3;
        assertTrue(s.switchToFallback("fallback", 3));
        assertEquals("fallback", s.currentModel);
        assertEquals(0, s.consecutive529);
    }

    @Test
    void switchToFallback_aboveThreshold_stillSwitches() {
        RecoveryState s = new RecoveryState("primary");
        s.consecutive529 = 7;
        assertTrue(s.switchToFallback("backup", 3));
        assertEquals("backup", s.currentModel);
        assertEquals(0, s.consecutive529);
    }
}