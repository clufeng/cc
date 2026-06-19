package com.hb.cc.s11;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Pins behaviour of {@link RetryPolicy}.
 *
 * <p>Two concerns: (1) exponential backoff with jitter, capped at
 * MAX_DELAY_MS, and (2) error classification by class name + message
 * substring matching.
 */
class RetryPolicyTest {

    // ── retryDelay formula ──

    @Test
    void retryDelay_attempt0_base500ms_withUpTo25PercentJitter() {
        for (int i = 0; i < 50; i++) {
            double d = RetryPolicy.retryDelay(0);
            assertTrue(d >= 0.5 && d <= 0.5 * 1.25,
                    "attempt 0 must be 0.5..0.625s, was " + d);
        }
    }

    @Test
    void retryDelay_attempt1_base1000ms() {
        for (int i = 0; i < 50; i++) {
            double d = RetryPolicy.retryDelay(1);
            assertTrue(d >= 1.0 && d <= 1.0 * 1.25,
                    "attempt 1 must be 1.0..1.25s, was " + d);
        }
    }

    @Test
    void retryDelay_attempt3_base4000ms() {
        for (int i = 0; i < 50; i++) {
            double d = RetryPolicy.retryDelay(3);
            assertTrue(d >= 4.0 && d <= 4.0 * 1.25,
                    "attempt 3 must be 4.0..5.0s, was " + d);
        }
    }

    @Test
    void retryDelay_attempt10_cappedAt32Seconds() {
        for (int i = 0; i < 50; i++) {
            double d = RetryPolicy.retryDelay(10);
            // base = min(500 * 2^10, 32000) = 32000, plus up to 25% jitter
            assertTrue(d >= 32.0 && d <= 32.0 * 1.25,
                    "attempt 10 must be capped at 32s + jitter, was " + d);
        }
    }

    @Test
    void retryDelay_negativeAttempt_returnsBase() {
        // Should not blow up on negative input; treat as attempt 0.
        double d = RetryPolicy.retryDelay(-1);
        assertTrue(d >= 0.5 && d <= 0.5 * 1.25);
    }

    // ── isRateLimit ──

    @Test
    void isRateLimit_classNameMatch() {
        assertTrue(RetryPolicy.isRateLimit(new RateLimitException("boom")));
    }

    @Test
    void isRateLimit_messageContains429() {
        assertTrue(RetryPolicy.isRateLimit(new RuntimeException("HTTP 429 too many requests")));
    }

    @Test
    void isRateLimit_negativeCases() {
        assertFalse(RetryPolicy.isRateLimit(new RuntimeException("generic")));
        assertFalse(RetryPolicy.isRateLimit(new RuntimeException("overloaded")));
    }

    // ── isOverloaded ──

    @Test
    void isOverloaded_classNameMatch() {
        assertTrue(RetryPolicy.isOverloaded(new OverloadedException("x")));
    }

    @Test
    void isOverloaded_messageContains529() {
        assertTrue(RetryPolicy.isOverloaded(new RuntimeException("529 overloaded")));
    }

    @Test
    void isOverloaded_negativeCases() {
        assertFalse(RetryPolicy.isOverloaded(new RuntimeException("rate limit")));
        assertFalse(RetryPolicy.isOverloaded(new RuntimeException("")));
    }

    // ── isPromptTooLong ──

    @Test
    void isPromptTooLong_substringMatch() {
        assertTrue(RetryPolicy.isPromptTooLong(new RuntimeException("prompt is too long for model")));
        assertTrue(RetryPolicy.isPromptTooLong(new RuntimeException("prompt_too_long")));
        assertTrue(RetryPolicy.isPromptTooLong(new RuntimeException("context_length_exceeded")));
        assertTrue(RetryPolicy.isPromptTooLong(new RuntimeException("max_context_window reached")));
    }

    @Test
    void isPromptTooLong_negativeCases() {
        assertFalse(RetryPolicy.isPromptTooLong(new RuntimeException("rate limit")));
        assertFalse(RetryPolicy.isPromptTooLong(new RuntimeException("overloaded")));
        assertFalse(RetryPolicy.isPromptTooLong(new RuntimeException("")));
    }

    // ── isTransient ──

    @Test
    void isTransient_trueForRateLimitOrOverloaded() {
        assertTrue(RetryPolicy.isTransient(new RuntimeException("429 rate limit")));
        assertTrue(RetryPolicy.isTransient(new RuntimeException("529 overloaded")));
    }

    @Test
    void isTransient_falseForPromptTooLong() {
        // prompt_too_long is NOT transient — it needs compaction, not retry.
        assertFalse(RetryPolicy.isTransient(new RuntimeException("prompt is too long")));
    }

    @Test
    void isTransient_falseForUnknown() {
        assertFalse(RetryPolicy.isTransient(new RuntimeException("something else")));
    }

    // ── constants ──

    @Test
    void constants_matchSpec() {
        assertEquals(10, RetryPolicy.MAX_RETRIES);
        assertEquals(500, RetryPolicy.BASE_DELAY_MS);
        assertEquals(32000, RetryPolicy.MAX_DELAY_MS);
    }

    // ── fakes for class-name matching ──

    static final class RateLimitException extends RuntimeException {
        RateLimitException(String msg) { super(msg); }
    }

    static final class OverloadedException extends RuntimeException {
        OverloadedException(String msg) { super(msg); }
    }
}