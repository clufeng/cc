package com.hb.cc.s15;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Supplier;

/**
 * Cron job registry + scheduler daemon.
 *
 * <p>Four layers, matching the Python teaching example:
 * <ol>
 *   <li><b>Scheduler</b>: a daemon thread checks the time every
 *       {@link #DEFAULT_POLL_MS} ms; matching jobs are pushed to
 *       the in-memory {@code cronQueue}.</li>
 *   <li><b>Queue</b>: a thread-safe {@code LinkedList} decouples
 *       scheduler from agent loop.</li>
 *   <li><b>Queue processor</b>: {@link CronQueueProcessor} wakes the
 *       agent when queued work exists and the agent is idle.</li>
 *   <li><b>Consumer</b>: {@link AgentLoop#drainScheduledJobs} drains
 *       the queue and injects each fired job as a
 *       {@code [Scheduled] {prompt}} user message.</li>
 * </ol>
 *
 * <p>Concurrency: a single {@link ReentrantLock} guards {@code jobs},
 * {@code queue}, and {@code lastFired}. The daemon thread holds the
 * lock briefly during a tick. Test code can drive the body directly
 * via {@link #tickOnce()} without starting the daemon.
 *
 * <p>Durable jobs: jobs with {@code durable=true} are persisted to
 * {@code .scheduled_tasks.json} (JSON list of objects). On startup
 * the file is loaded and any job whose expression fails validation
 * is skipped with a printed warning.
 */
public final class CronScheduler {

    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final TypeReference<List<Map<String, Object>>> DURABLE_TYPE = new TypeReference<>() {};

    /** Default daemon poll interval. */
    public static final long DEFAULT_POLL_MS = 1_000L;

    private static final DateTimeFormatter MINUTE_MARKER =
            DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm");

    private final Path durablePath;
    private final ReentrantLock lock = new ReentrantLock();
    private final Map<String, CronJob> jobs = new LinkedHashMap<>();
    private final List<CronJob> queue = new ArrayList<>();
    private final Map<String, String> lastFired = new LinkedHashMap<>();
    /** Mutable holder so tests can advance the clock between ticks. */
    private volatile Supplier<LocalDateTime> clock;

    private volatile boolean shutdown = false;
    private Thread thread;

    /** Convenience constructor: uses {@link LocalDateTime#now()} as the clock. */
    public CronScheduler(Path durablePath) {
        this(durablePath, LocalDateTime::now);
    }

    public CronScheduler(Path durablePath, Supplier<LocalDateTime> clock) {
        this.durablePath = durablePath;
        this.clock = clock == null ? LocalDateTime::now : clock;
        loadDurable();
    }

    /** Replace the clock with a fixed value (test helper). */
    public void setClock(LocalDateTime fixed) {
        this.clock = () -> fixed;
    }

    /** Replace the clock with a custom supplier (test helper). */
    public void setClock(Supplier<LocalDateTime> newClock) {
        this.clock = newClock == null ? LocalDateTime::now : newClock;
    }

    // ── daemon thread control ────────────────────────────────────────────

    public synchronized void start() {
        if (thread != null && thread.isAlive()) return;
        shutdown = false;
        thread = new Thread(this::run, "cron-scheduler");
        thread.setDaemon(true);
        thread.start();
    }

    public synchronized void shutdown() {
        shutdown = true;
        if (thread != null) {
            thread.interrupt();
        }
    }

    private void run() {
        while (!shutdown && !Thread.currentThread().isInterrupted()) {
            try {
                tickOnce();
                Thread.sleep(DEFAULT_POLL_MS);
            } catch (InterruptedException ie) {
                Thread.currentThread().interrupt();
                return;
            } catch (Throwable t) {
                // Swallow per-tick errors so one bad job doesn't kill the daemon
                System.err.println("[cron error] " + t.getClass().getSimpleName()
                        + ": " + t.getMessage());
            }
        }
    }

    /**
     * One iteration of the scheduler body -- check the clock, push
     * matching jobs to the queue, fire-and-remove one-shots. No sleep.
     * Public for deterministic testing.
     */
    public void tickOnce() {
        LocalDateTime now = clock.get();
        if (now == null) now = LocalDateTime.now();
        String minuteMarker = now.format(MINUTE_MARKER);

        List<String> toRemove = new ArrayList<>();
        List<CronJob> snapshot;
        lock.lock();
        try {
            snapshot = new ArrayList<>(jobs.values());
        } finally {
            lock.unlock();
        }

        for (CronJob job : snapshot) {
            try {
                CronExpr expr = CronExpr.parse(job.cron());
                if (!expr.matches(now)) continue;

                boolean shouldFire;
                lock.lock();
                try {
                    shouldFire = !minuteMarker.equals(lastFired.get(job.id()));
                    if (shouldFire) {
                        queue.add(job);
                        lastFired.put(job.id(), minuteMarker);
                    }
                    if (!job.recurring()) {
                        jobs.remove(job.id());
                        toRemove.add(job.id());
                    }
                } finally {
                    lock.unlock();
                }
            } catch (Throwable t) {
                System.err.println("[cron error] " + job.id() + ": " + t.getMessage());
            }
        }

        if (!toRemove.isEmpty()) {
            saveDurable();
        }
    }

    // ── schedule / cancel / list ─────────────────────────────────────────

    /**
     * Register a new cron job. Returns a {@link CronJob} on success
     * or a {@link String} error message on validation failure.
     */
    public Object schedule(String cron, String prompt, boolean recurring, boolean durable) {
        try {
            CronExpr.parse(cron);  // validate
        } catch (IllegalArgumentException e) {
            return e.getMessage();
        }
        CronJob job = CronJob.of(cron, prompt, recurring, durable);
        lock.lock();
        try {
            jobs.put(job.id(), job);
        } finally {
            lock.unlock();
        }
        if (durable) {
            saveDurable();
        }
        return job;
    }

    /** Cancel a job by id. Returns a status string. */
    public String cancel(String jobId) {
        CronJob removed;
        lock.lock();
        try {
            removed = jobs.remove(jobId);
        } finally {
            lock.unlock();
        }
        if (removed == null) {
            return "Job " + jobId + " not found";
        }
        if (removed.durable()) {
            saveDurable();
        }
        return "Cancelled " + jobId;
    }

    /** Snapshot of all registered jobs. */
    public List<CronJob> list() {
        lock.lock();
        try {
            return new ArrayList<>(jobs.values());
        } finally {
            lock.unlock();
        }
    }

    public int size() {
        lock.lock();
        try {
            return jobs.size();
        } finally {
            lock.unlock();
        }
    }

    // ── queue ────────────────────────────────────────────────────────────

    public boolean hasWork() {
        lock.lock();
        try {
            return !queue.isEmpty();
        } finally {
            lock.unlock();
        }
    }

    /** Drain the queue atomically; returns the fired jobs. */
    public List<CronJob> drainQueue() {
        lock.lock();
        try {
            if (queue.isEmpty()) return Collections.emptyList();
            List<CronJob> fired = new ArrayList<>(queue);
            queue.clear();
            return fired;
        } finally {
            lock.unlock();
        }
    }

    // ── clock injection (tests) ─────────────────────────────────────────

    // ── durable persistence ──────────────────────────────────────────────

    private void saveDurable() {
        if (durablePath == null) return;
        List<Map<String, Object>> durable;
        lock.lock();
        try {
            durable = new ArrayList<>();
            for (CronJob j : jobs.values()) {
                if (!j.durable()) continue;
                Map<String, Object> m = new LinkedHashMap<>();
                m.put("id", j.id());
                m.put("cron", j.cron());
                m.put("prompt", j.prompt());
                m.put("recurring", j.recurring());
                m.put("durable", j.durable());
                durable.add(m);
            }
        } finally {
            lock.unlock();
        }
        try {
            Files.createDirectories(durablePath.getParent());
            String json = MAPPER.writerWithDefaultPrettyPrinter().writeValueAsString(durable);
            Files.writeString(durablePath, json);
        } catch (IOException e) {
            System.err.println("[cron] save failed: " + e.getMessage());
        }
    }

    private void loadDurable() {
        if (durablePath == null || !Files.exists(durablePath)) return;
        try {
            String json = Files.readString(durablePath);
            List<Map<String, Object>> entries = MAPPER.readValue(json, DURABLE_TYPE);
            int loaded = 0;
            for (Map<String, Object> m : entries) {
                try {
                    String id = (String) m.get("id");
                    String cron = (String) m.get("cron");
                    String prompt = (String) m.get("prompt");
                    boolean recurring = Boolean.TRUE.equals(m.get("recurring"));
                    boolean durable = Boolean.TRUE.equals(m.get("durable"));
                    CronExpr.parse(cron);  // validate
                    CronJob job = new CronJob(id, cron, prompt, recurring, durable);
                    lock.lock();
                    try {
                        jobs.put(job.id(), job);
                    } finally {
                        lock.unlock();
                    }
                    loaded++;
                } catch (Exception e) {
                    System.err.println("[cron] skipping invalid job: " + e.getMessage());
                }
            }
            if (loaded > 0) {
                System.out.println("  [cron] loaded " + loaded + " durable job(s)");
            }
        } catch (Exception e) {
            // corrupt file -- skip silently
        }
    }
}
