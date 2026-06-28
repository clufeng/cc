package com.hb.cc.springai;

import java.util.concurrent.Callable;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ThreadLocalRandom;

/**
 * Error-recovery wrapper for the model call. Retries on 429
 * (rate limit) and 529 (overloaded); swaps to a fallback model
 * after {@link #MAX_CONSECUTIVE_529} consecutive 529s.
 *
 * <p>Mirrors the Python teaching example's {@code with_retry(fn, state)}
 * with one twist: the fallback model is passed as an optional 3rd
 * argument (env var {@code FALLBACK_MODEL_ID} may be unset, in which
 * case we just retry without swapping).
 */
public final class Recovery {

    /** Max attempts including the first try. */
    public static final int MAX_RETRIES = 3;

    /** Two consecutive 529s → swap to fallback model. */
    public static final int MAX_CONSECUTIVE_529 = 2;

    private Recovery() {}

    public static <T> T withRetry(Callable<T> fn, RecoveryState state) {
        return withRetry(fn, state, null);
    }

    public static <T> T withRetry(Callable<T> fn, RecoveryState state, String fallbackModel) {
        if (fn == null) throw new NullPointerException("fn is null");
        for (int attempt = 0; attempt < MAX_RETRIES; attempt++) {
            try {
                T result = fn.call();
                state.consecutive529 = 0;
                return result;
            } catch (Exception e) {
                Throwable cause = (e instanceof CompletionException && e.getCause() != null)
                        ? e.getCause() : e;
                String msg = String.valueOf(cause.getMessage()).toLowerCase();
                if (msg.contains("429") || msg.contains("rate limit") || msg.contains("ratelimit")) {
                    sleep(retryDelay(attempt));
                    continue;
                }
                if (msg.contains("529") || msg.contains("overloaded")) {
                    state.consecutive529++;
                    if (state.consecutive529 >= MAX_CONSECUTIVE_529 && fallbackModel != null
                            && !fallbackModel.isBlank()) {
                        state.currentModel = fallbackModel;
                        state.consecutive529 = 0;
                    }
                    sleep(retryDelay(attempt));
                    continue;
                }
                // Not a retryable error: propagate.
                if (cause instanceof RuntimeException re) throw re;
                throw new RuntimeException(cause);
            }
        }
        throw new RuntimeException("Max retries (" + MAX_RETRIES + ") exceeded");
    }

    /**
     * Exponential backoff with jitter: base * 2^attempt + uniform[0, 0.25*base),
     * capped at 32s.
     */
    public static double retryDelay(int attempt) {
        long base = Math.min(500L * (1L << attempt), 32_000L);
        double jitter = ThreadLocalRandom.current().nextDouble(0, base * 0.25);
        return (base + jitter) / 1000.0;
    }

    private static void sleep(double seconds) {
        try {
            Thread.sleep((long) (seconds * 1000));
        } catch (InterruptedException ie) {
            Thread.currentThread().interrupt();
        }
    }

    /**
     * Detect prompt-too-long error variants. We match on message text
     * because Spring AI wraps upstream exceptions in its own classes.
     */
    public static boolean isPromptTooLongError(Throwable e) {
        if (e == null) return false;
        String msg = String.valueOf(e.getMessage()).toLowerCase();
        if (msg.isEmpty()) return false;
        if (msg.contains("context_length_exceeded")) return true;
        if (msg.contains("max_context_window")) return true;
        return msg.contains("prompt") && msg.contains("long");
    }
}
