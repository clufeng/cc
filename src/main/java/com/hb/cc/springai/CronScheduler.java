package com.hb.cc.springai;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;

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
 * <p>Four layers:
 * <ol>
 *   <li>Daemon thread checks time every {@link #DEFAULT_POLL_MS} ms;
 *       matching jobs pushed to the in-memory {@code queue}.</li>
 *   <li>Thread-safe {@code LinkedList} decouples scheduler from agent.</li>
 *   <li>{@link CronQueueProcessor} wakes the agent when work is queued
 *       and the agent is idle.</li>
 *   <li>Consumer: {@code drainQueue()} injects each fired job as a
 *       {@code [Scheduled] {prompt}} user message.</li>
 * </ol>
 *
 * <p>Durable jobs are persisted to {@code .scheduled_tasks.json}.
 */
public final class CronScheduler {

    private static final ObjectMapper MAPPER = new ObjectMapper()
            .enable(SerializationFeature.INDENT_OUTPUT);
    private static final TypeReference<List<Map<String, Object>>> DURABLE_TYPE = new TypeReference<>() {};

    public static final long DEFAULT_POLL_MS = 1_000L;
    private static final DateTimeFormatter MINUTE_MARKER =
            DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm");

    private final Path durablePath;
    private final ReentrantLock lock = new ReentrantLock();
    private final Map<String, CronJob> jobs = new LinkedHashMap<>();
    private final List<CronJob> queue = new ArrayList<>();
    private final Map<String, String> lastFired = new LinkedHashMap<>();
    private volatile Supplier<LocalDateTime> clock;
    private volatile boolean shutdown = false;
    private Thread thread;

    public CronScheduler(Path durablePath) {
        this(durablePath, LocalDateTime::now);
    }

    public CronScheduler(Path durablePath, Supplier<LocalDateTime> clock) {
        this.durablePath = durablePath;
        this.clock = clock == null ? LocalDateTime::now : clock;
        loadDurable();
    }

    public void setClock(LocalDateTime fixed) {
        this.clock = () -> fixed;
    }

    public synchronized void start() {
        if (thread != null && thread.isAlive()) return;
        shutdown = false;
        thread = new Thread(this::run, "cron-scheduler");
        thread.setDaemon(true);
        thread.start();
    }

    public synchronized void shutdown() {
        shutdown = true;
        if (thread != null) thread.interrupt();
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
                System.err.println("[cron error] " + t.getClass().getSimpleName()
                        + ": " + t.getMessage());
            }
        }
    }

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
                System.err.println("[cron] " + job.id() + ": " + t.getMessage());
            }
        }

        if (!toRemove.isEmpty()) saveDurable();
    }

    public Object schedule(String cron, String prompt, boolean recurring, boolean durable) {
        try {
            CronExpr.parse(cron);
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
        if (durable) saveDurable();
        return job;
    }

    public String cancel(String jobId) {
        CronJob removed;
        lock.lock();
        try {
            removed = jobs.remove(jobId);
        } finally {
            lock.unlock();
        }
        if (removed == null) return "Job " + jobId + " not found";
        if (removed.durable()) saveDurable();
        return "Cancelled " + jobId;
    }

    public List<CronJob> list() {
        lock.lock();
        try {
            return new ArrayList<>(jobs.values());
        } finally {
            lock.unlock();
        }
    }

    public boolean hasWork() {
        lock.lock();
        try {
            return !queue.isEmpty();
        } finally {
            lock.unlock();
        }
    }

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
                    CronExpr.parse(cron);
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
            if (loaded > 0) System.out.println("  [cron] loaded " + loaded + " durable job(s)");
        } catch (Exception e) {
            // corrupt file — skip silently
        }
    }
}
