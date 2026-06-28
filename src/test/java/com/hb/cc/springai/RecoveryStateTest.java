package com.hb.cc.springai;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Pins the {@link RecoveryState} default state — all flags false,
 * counter zero, current model = primary.
 */
class RecoveryStateTest {

    @Test
    void defaultsAreFalse() {
        RecoveryState s = new RecoveryState("primary-model");
        assertFalse(s.hasEscalated);
        assertEquals(0, s.recoveryCount);
        assertEquals(0, s.consecutive529);
        assertFalse(s.hasAttemptedReactiveCompact);
        assertEquals("primary-model", s.currentModel);
    }

    @Test
    void fieldsAreMutable() {
        RecoveryState s = new RecoveryState("primary");
        s.hasEscalated = true;
        s.recoveryCount = 2;
        s.consecutive529 = 2;
        s.hasAttemptedReactiveCompact = true;
        s.currentModel = "fallback";
        assertTrue(s.hasEscalated);
        assertEquals(2, s.recoveryCount);
        assertEquals(2, s.consecutive529);
        assertTrue(s.hasAttemptedReactiveCompact);
        assertEquals("fallback", s.currentModel);
    }
}
