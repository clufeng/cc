package com.hb.cc.s18;

import java.util.Objects;
import java.util.concurrent.atomic.AtomicLong;

/**
 * A registered cron job -- five fields, all final.
 *
 * <p>Mirrors the Python's {@code @dataclass CronJob} (id, cron, prompt,
 * recurring, durable). The Java port uses a record for immutability
 * (per the project's coding-style rule). The {@code id} is generated
 * via a process-wide atomic counter to avoid collisions.
 */
public record CronJob(String id, String cron, String prompt,
                      boolean recurring, boolean durable) {

    /** Process-wide counter for unique cron job ids. */
    private static final AtomicLong COUNTER = new AtomicLong(0);

    /** Build a new CronJob with a generated id like {@code cron_000001}. */
    public static CronJob of(String cron, String prompt, boolean recurring, boolean durable) {
        long n = COUNTER.incrementAndGet();
        return new CronJob(String.format("cron_%06d", n), cron, prompt, recurring, durable);
    }

    /** Compact constructor: validate non-null fields. */
    public CronJob {
        Objects.requireNonNull(id, "id");
        Objects.requireNonNull(cron, "cron");
        Objects.requireNonNull(prompt, "prompt");
    }
}
