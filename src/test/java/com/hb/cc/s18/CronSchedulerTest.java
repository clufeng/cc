package com.hb.cc.s18;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.time.LocalDateTime;
import java.util.List;
import java.util.function.Supplier;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;


/**
 * Pins {@link CronScheduler} behavior -- schedule/cancel/list, queue
 * dispatch, one-shot vs recurring semantics, durable persistence, and
 * the date-aware lastFired marker.
 *
 * <p>Tests inject a fixed clock via the constructor's
 * {@code Supplier<LocalDateTime>} parameter so the scheduler's view
 * of "now" is deterministic. The daemon thread is NOT started -- the
 * tests use {@link CronScheduler#tickOnce()} to drive the scheduler
 * body directly.
 */
class CronSchedulerTest {

    /** A fixed clock: 2026-06-19 09:00:00. */
    private static final LocalDateTime FIXED = LocalDateTime.of(2026, 6, 19, 9, 0, 0);

    private static Supplier<LocalDateTime> clock(LocalDateTime t) {
        return () -> t;
    }

    private static CronScheduler newScheduler(Path durable) {
        return new CronScheduler(durable, clock(FIXED));
    }

    private static CronScheduler newScheduler(Path durable, LocalDateTime t) {
        return new CronScheduler(durable, clock(t));
    }

    // -- schedule / cancel / list --

    @Test
    void schedule_validExpression_returnsCronJob() {
        CronScheduler s = newScheduler(null);
        Object result = s.schedule("0 9 * * *", "run tests", true, false);
        assertTrue(result instanceof CronJob);
        CronJob job = (CronJob) result;
        assertEquals("0 9 * * *", job.cron());
        assertEquals("run tests", job.prompt());
        assertTrue(job.recurring());
    }

    @Test
    void schedule_invalidExpression_returnsErrorString() {
        CronScheduler s = newScheduler(null);
        Object result = s.schedule("not a cron", "x", true, false);
        assertTrue(result instanceof String);
        assertTrue(((String) result).contains("Expected 5 fields"));
    }

    @Test
    void schedule_outOfBounds_returnsErrorString() {
        CronScheduler s = newScheduler(null);
        Object result = s.schedule("60 9 * * *", "x", true, false);
        assertTrue(result instanceof String);
    }

    @Test
    void cancel_existingJob_returnsConfirmation() {
        CronScheduler s = newScheduler(null);
        Object scheduled = s.schedule("0 9 * * *", "x", true, false);
        CronJob job = (CronJob) scheduled;
        String result = s.cancel(job.id());
        assertEquals("Cancelled " + job.id(), result);
        assertEquals(0, s.size());
    }

    @Test
    void cancel_nonexistentJob_returnsNotFound() {
        CronScheduler s = newScheduler(null);
        String result = s.cancel("cron_999999");
        assertTrue(result.contains("not found"));
    }

    @Test
    void list_returnsAllJobs() {
        CronScheduler s = newScheduler(null);
        s.schedule("0 9 * * *", "a", true, false);
        s.schedule("*/5 * * * *", "b", true, false);
        List<CronJob> jobs = s.list();
        assertEquals(2, jobs.size());
    }

    // -- tickOnce: dispatch to queue --

    @Test
    void tickOnce_firesMatchingJob_pushesToQueue() {
        CronScheduler s = newScheduler(null, FIXED);
        Object scheduled = s.schedule("0 9 * * *", "run tests", true, false);
        CronJob job = (CronJob) scheduled;

        s.tickOnce();
        assertTrue(s.hasWork());
        List<CronJob> fired = s.drainQueue();
        assertEquals(1, fired.size());
        assertEquals(job.id(), fired.get(0).id());
        assertFalse(s.hasWork());
    }

    @Test
    void tickOnce_doesNotFireNonMatchingJob() {
        CronScheduler s = newScheduler(null, FIXED);
        s.schedule("30 14 * * *", "afternoon", true, false);  // 14:30
        s.tickOnce();
        assertFalse(s.hasWork());
    }

    @Test
    void tickOnce_lastFiredMarker_preventsDoubleFireInSameMinute() {
        CronScheduler s = newScheduler(null, FIXED);
        s.schedule("0 9 * * *", "x", true, false);
        s.tickOnce();
        s.drainQueue();

        // Second tick in the same minute: should NOT re-fire
        s.tickOnce();
        assertFalse(s.hasWork());
    }

    @Test
    void tickOnce_doesFireAfterMinuteChanges() {
        // 09:00 first, 09:01 next
        CronScheduler s = newScheduler(null, FIXED);
        s.schedule("* 9 * * *", "x", true, false);

        s.tickOnce();   // 09:00:00
        assertTrue(s.hasWork());
        s.drainQueue();

        // Move forward 1 minute
        s.setClock(LocalDateTime.of(2026, 6, 19, 9, 1, 0));
        s.tickOnce();   // 09:01:00
        assertTrue(s.hasWork());
    }

    @Test
    void tickOnce_oneShotJob_removedAfterFire() {
        CronScheduler s = newScheduler(null, FIXED);
        Object scheduled = s.schedule("0 9 * * *", "ping", false, false);
        CronJob job = (CronJob) scheduled;
        s.tickOnce();
        s.drainQueue();

        // After firing, the one-shot job is gone from the registry
        assertEquals(0, s.size());
        // But the queue briefly had it -- drain already returned it
        // Re-tick at the same minute: nothing to fire
        s.tickOnce();
        assertFalse(s.hasWork());
    }

    @Test
    void tickOnce_recurringJob_stillRegisteredAfterFire() {
        CronScheduler s = newScheduler(null, FIXED);
        s.schedule("* 9 * * *", "x", true, false);
        s.tickOnce();
        s.drainQueue();
        assertEquals(1, s.size());
    }

    @Test
    void tickOnce_invalidJob_doesNotKillScheduler() {
        // Build a scheduler that contains a corrupt job (simulate by
        // injecting via loadDurable's skip path -- we test via the
        // schedule path: an invalid job should never be added, so the
        // scheduler stays consistent).
        CronScheduler s = newScheduler(null, FIXED);
        s.schedule("0 9 * * *", "x", true, false);
        // Try scheduling an invalid one (returns error, doesn't get added)
        Object result = s.schedule("garbage", "y", true, false);
        assertTrue(result instanceof String);
        // Original job still in registry
        assertEquals(1, s.size());
        // Ticking still works
        s.tickOnce();
        assertTrue(s.hasWork());
    }

    // -- drainQueue idempotency --

    @Test
    void drainQueue_isIdempotent() {
        CronScheduler s = newScheduler(null, FIXED);
        s.schedule("0 9 * * *", "x", true, false);
        s.tickOnce();

        List<CronJob> first = s.drainQueue();
        assertEquals(1, first.size());
        List<CronJob> second = s.drainQueue();
        assertEquals(0, second.size());
    }

    // -- durable persistence --

    @Test
    void schedule_durable_writesToFile(@TempDir Path tmp) throws Exception {
        CronScheduler s = newScheduler(tmp.resolve(".scheduled_tasks.json"));
        s.schedule("0 9 * * *", "run tests", true, true);

        Path file = tmp.resolve(".scheduled_tasks.json");
        assertTrue(java.nio.file.Files.exists(file));
        String json = java.nio.file.Files.readString(file);
        assertTrue(json.contains("run tests"));
        assertTrue(json.contains("0 9 * * *"));
    }

    @Test
    void schedule_sessionOnly_doesNotWrite(@TempDir Path tmp) {
        Path file = tmp.resolve(".scheduled_tasks.json");
        CronScheduler s = newScheduler(file);
        s.schedule("0 9 * * *", "session", true, false);
        assertFalse(java.nio.file.Files.exists(file));
    }

    @Test
    void loadDurable_restoresJobsOnStartup(@TempDir Path tmp) throws Exception {
        // First scheduler writes durable jobs
        Path file = tmp.resolve(".scheduled_tasks.json");
        CronScheduler s1 = newScheduler(file);
        s1.schedule("0 9 * * *", "durable job", true, true);
        assertTrue(java.nio.file.Files.exists(file));

        // Second scheduler reads them
        CronScheduler s2 = newScheduler(file);
        List<CronJob> jobs = s2.list();
        assertEquals(1, jobs.size());
        assertEquals("durable job", jobs.get(0).prompt());
    }

    @Test
    void loadDurable_skipsInvalidJobs(@TempDir Path tmp) throws Exception {
        Path file = tmp.resolve(".scheduled_tasks.json");
        // Manually write an invalid durable file
        java.nio.file.Files.writeString(file,
                "[{\"id\":\"cron_bad\",\"cron\":\"not a cron\",\"prompt\":\"x\","
                + "\"recurring\":true,\"durable\":true}]");
        CronScheduler s = newScheduler(file);
        assertEquals(0, s.size());
    }

    @Test
    void loadDurable_missingFile_startsEmpty(@TempDir Path tmp) {
        CronScheduler s = newScheduler(tmp.resolve(".scheduled_tasks.json"));
        assertEquals(0, s.size());
    }

    @Test
    void cancel_durableJob_removesFromFile(@TempDir Path tmp) throws Exception {
        Path file = tmp.resolve(".scheduled_tasks.json");
        CronScheduler s = newScheduler(file);
        Object scheduled = s.schedule("0 9 * * *", "x", true, true);
        CronJob job = (CronJob) scheduled;
        s.cancel(job.id());

        String json = java.nio.file.Files.readString(file);
        // Empty array after cancel
        assertFalse(json.contains("0 9 * * *"));
    }
}
