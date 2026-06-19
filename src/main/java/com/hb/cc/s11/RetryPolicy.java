package com.hb.cc.s11;

/**
 * Pure functions for the transient-error retry path:
 * exponential backoff with jitter, and exception classification by
 * class name + message substring matching.
 *
 * <p>Mirrors the Python {@code with_retry}/{@code retry_delay}/
 * {@code is_prompt_too_long_error} trio. The teaching example matches
 * by exception class name and message substring (not by HTTP status
 * code) because langchain4j exceptions don't expose status codes
 * uniformly.
 */
public final class RetryPolicy {

    public static final int MAX_RETRIES = 10;
    public static final int BASE_DELAY_MS = 500;
    public static final int MAX_DELAY_MS = 32_000;
    public static final double JITTER_RATIO = 0.25;

    private RetryPolicy() {}

    /**
     * Exponential backoff: {@code min(500 × 2^attempt, 32_000) ms} plus
     * up to 25% random jitter. Result in seconds (matches Python's
     * {@code time.sleep} units).
     */
    public static double retryDelay(int attempt) {
        int safeAttempt = Math.max(0, attempt);
        long base = (long) BASE_DELAY_MS << safeAttempt;     // 500 * 2^attempt
        if (base < 0 || base > MAX_DELAY_MS) {                // overflow guard + cap
            base = MAX_DELAY_MS;
        }
        double baseSec = base / 1000.0;
        double jitter = Math.random() * baseSec * JITTER_RATIO;
        return baseSec + jitter;
    }

    /** Detect 429 / rate-limit errors by class name or message text. */
    public static boolean isRateLimit(Throwable e) {
        if (e == null) return false;
        String cls = e.getClass().getSimpleName().toLowerCase();
        String msg = String.valueOf(e.getMessage()).toLowerCase();
        return cls.contains("ratelimit")
                || cls.contains("rate_limit")
                || msg.contains("429")
                || msg.contains("rate limit")
                || msg.contains("too many requests");
    }

    /** Detect 529 / overloaded errors by class name or message text. */
    public static boolean isOverloaded(Throwable e) {
        if (e == null) return false;
        String cls = e.getClass().getSimpleName().toLowerCase();
        String msg = String.valueOf(e.getMessage()).toLowerCase();
        return cls.contains("overloaded")
                || cls.contains("overload")
                || msg.contains("529")
                || msg.contains("overloaded");
    }

    /** Detect prompt-too-long errors. NOT transient — needs compaction. */
    public static boolean isPromptTooLong(Throwable e) {
        if (e == null) return false;
        String msg = String.valueOf(e.getMessage()).toLowerCase();
        return (msg.contains("prompt") && msg.contains("long"))
                || msg.contains("prompt_too_long")
                || msg.contains("prompt is too long")
                || msg.contains("context_length_exceeded")
                || msg.contains("max_context_window");
    }

    /** Transient = retryable with backoff (rate-limit or overloaded). */
    public static boolean isTransient(Throwable e) {
        return isRateLimit(e) || isOverloaded(e);
    }
}