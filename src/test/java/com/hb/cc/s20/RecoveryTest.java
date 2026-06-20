package com.hb.cc.s20;

import org.junit.jupiter.api.Test;

import java.util.concurrent.Callable;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Pins {@link Recovery#withRetry} and {@link Recovery#isPromptTooLongError}.
 */
class RecoveryTest {

    @Test
    void successFirstTry_returnsResult() {
        RecoveryState state = new RecoveryState("primary");
        AtomicInteger calls = new AtomicInteger();
        String result = Recovery.withRetry(() -> {
            calls.incrementAndGet();
            return "ok";
        }, state);
        assertEquals("ok", result);
        assertEquals(1, calls.get());
    }

    @Test
    void retriesOn429_thenSucceeds() {
        RecoveryState state = new RecoveryState("primary");
        AtomicInteger calls = new AtomicInteger();
        String result = Recovery.withRetry(() -> {
            int n = calls.incrementAndGet();
            if (n < 2) {
                throw new RuntimeException("HTTP 429: rate limit");
            }
            return "ok";
        }, state);
        assertEquals("ok", result);
        assertEquals(2, calls.get());
        assertEquals(0, state.consecutive529);
    }

    @Test
    void retriesOn529_twiceConsecutive_swapsToFallback() {
        RecoveryState state = new RecoveryState("primary");
        AtomicInteger calls = new AtomicInteger();
        String result = Recovery.withRetry(() -> {
            int n = calls.incrementAndGet();
            if (n < 3) {
                throw new RuntimeException("HTTP 529: overloaded");
            }
            return "ok";
        }, state, "fallback");
        assertEquals("ok", result);
        assertEquals(3, calls.get());
        // After 2 consecutive 529s, model should swap to fallback.
        assertEquals("fallback", state.currentModel);
    }

    @Test
    void otherExceptions_propagate() {
        RecoveryState state = new RecoveryState("primary");
        Callable<String> fn = () -> {
            throw new RuntimeException("Network timeout");
        };
        assertThrows(RuntimeException.class, () -> Recovery.withRetry(fn, state));
    }

    @Test
    void detectsPromptTooLong() {
        assertTrue(Recovery.isPromptTooLongError(
                new RuntimeException("Prompt is too long for this model")));
        assertTrue(Recovery.isPromptTooLongError(
                new RuntimeException("context_length_exceeded: 50000 tokens")));
        assertTrue(Recovery.isPromptTooLongError(
                new RuntimeException("max_context_window reached")));
        assertFalse(Recovery.isPromptTooLongError(
                new RuntimeException("Network timeout")));
        assertFalse(Recovery.isPromptTooLongError(
                new RuntimeException("HTTP 429")));
    }

    @Test
    void retriesOn429_maxAttempts_throws() {
        RecoveryState state = new RecoveryState("primary");
        AtomicInteger calls = new AtomicInteger();
        Callable<String> fn = () -> {
            calls.incrementAndGet();
            throw new RuntimeException("HTTP 429: rate limit");
        };
        assertThrows(RuntimeException.class, () -> Recovery.withRetry(fn, state));
        assertEquals(3, calls.get());  // 3 attempts (MAX_RETRIES)
    }
}
