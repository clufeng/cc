package com.hb.cc.s14;

import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;


/**
 * Pins {@link BackgroundTasks} behavior: counter, daemon-thread dispatch,
 * notification formatting, idempotent collection.
 */
class BackgroundTasksTest {

    /** Wait for a bg task to finish (worker thread). */
    private static void waitUntilCompleted(BackgroundTasks tasks, String bgId) throws InterruptedException {
        long deadline = System.currentTimeMillis() + 2_000;
        while (System.currentTimeMillis() < deadline) {
            BackgroundTask t = tasks.get(bgId);
            if (t != null && t.status() == BackgroundTask.Status.COMPLETED) {
                return;
            }
            Thread.sleep(10);
        }
        throw new AssertionError("background task " + bgId + " did not complete in 2s");
    }

    @Test
    void newInstance_isEmpty() {
        BackgroundTasks tasks = new BackgroundTasks();
        assertTrue(tasks.isEmpty());
        assertEquals(0, tasks.size());
        assertEquals(List.of(), tasks.collectCompleted());
    }

    @Test
    void start_returnsFormattedId_bg_0001() {
        BackgroundTasks tasks = new BackgroundTasks();
        String bgId = tasks.start("tu-1", "echo hi", args -> "hi", Map.of());
        assertEquals("bg_0001", bgId);
    }

    @Test
    void start_incrementsCounter() {
        BackgroundTasks tasks = new BackgroundTasks();
        String a = tasks.start("tu-1", "a", args -> "a-out", Map.of());
        String b = tasks.start("tu-2", "b", args -> "b-out", Map.of());
        String c = tasks.start("tu-3", "c", args -> "c-out", Map.of());
        assertEquals("bg_0001", a);
        assertEquals("bg_0002", b);
        assertEquals("bg_0003", c);
    }

    @Test
    void start_recordsCommandAndToolUseId() {
        BackgroundTasks tasks = new BackgroundTasks();
        String bgId = tasks.start("tu-42", "npm install", args -> "ok", Map.of());
        BackgroundTask t = tasks.get(bgId);
        assertNotNull(t);
        assertEquals("tu-42", t.toolUseId());
        assertEquals("npm install", t.command());
    }

    @Test
    void start_setsStatusToRunningThenCompletesAfterWorker() throws InterruptedException {
        BackgroundTasks tasks = new BackgroundTasks();
        CountDownLatch finished = new CountDownLatch(1);
        String bgId = tasks.start("tu-1", "echo hi", args -> {
            try {
                Thread.sleep(50);
            } catch (InterruptedException ie) {
                Thread.currentThread().interrupt();
            }
            finished.countDown();
            return "hi";
        }, Map.of());
        // The task is registered before the worker returns
        BackgroundTask t = tasks.get(bgId);
        assertNotNull(t);
        assertEquals(BackgroundTask.Status.RUNNING, t.status());
        assertTrue(finished.await(2, TimeUnit.SECONDS));
        waitUntilCompleted(tasks, bgId);
        assertEquals(BackgroundTask.Status.COMPLETED, tasks.get(bgId).status());
    }

    @Test
    void start_workerException_recordedAsErrorMessage() throws InterruptedException {
        BackgroundTasks tasks = new BackgroundTasks();
        String bgId = tasks.start("tu-1", "boom", args -> {
            throw new IllegalStateException("kaboom");
        }, Map.of());
        waitUntilCompleted(tasks, bgId);
        List<String> notifications = tasks.collectCompleted();
        assertEquals(1, notifications.size());
        assertTrue(notifications.get(0).contains("Error"),
                "expected Error in notification, was: " + notifications.get(0));
        assertTrue(notifications.get(0).contains("kaboom"),
                "expected 'kaboom' in notification, was: " + notifications.get(0));
    }

    @Test
    void start_multipleTasksHaveUniqueIds() {
        BackgroundTasks tasks = new BackgroundTasks();
        String a = tasks.start("tu-1", "a", args -> "x", Map.of());
        String b = tasks.start("tu-2", "b", args -> "y", Map.of());
        String c = tasks.start("tu-3", "c", args -> "z", Map.of());
        assertEquals(3, tasks.size());
        assertTrue(!a.equals(b) && !b.equals(c) && !a.equals(c));
    }

    @Test
    void collectCompleted_emptyListWhenNoneDone() {
        BackgroundTasks tasks = new BackgroundTasks();
        // start one task that doesn't complete immediately
        AtomicBoolean started = new AtomicBoolean();
        tasks.start("tu-1", "slow", args -> {
            try { Thread.sleep(200); } catch (InterruptedException ie) { Thread.currentThread().interrupt(); }
            started.set(true);
            return "ok";
        }, Map.of());
        List<String> first = tasks.collectCompleted();
        assertEquals(0, first.size());
        assertTrue(!started.get() || tasks.size() >= 1);
    }

    @Test
    void collectCompleted_skipsStillRunning() throws InterruptedException {
        BackgroundTasks tasks = new BackgroundTasks();
        CountDownLatch slowEntered = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        tasks.start("tu-slow", "sleep", args -> {
            slowEntered.countDown();
            try { release.await(2, TimeUnit.SECONDS); } catch (InterruptedException ie) { Thread.currentThread().interrupt(); }
            return "slow-done";
        }, Map.of());
        tasks.start("tu-fast", "echo", args -> "fast", Map.of());
        assertTrue(slowEntered.await(2, TimeUnit.SECONDS));
        // Give the fast task time to finish
        Thread.sleep(100);
        List<String> first = tasks.collectCompleted();
        // Only the fast one should be collected
        assertEquals(1, first.size());
        assertTrue(first.get(0).contains("tu-fast") || first.get(0).contains("fast"),
                "expected fast task notification, was: " + first.get(0));
        release.countDown();
    }

    @Test
    void collectCompleted_isIdempotent_secondCallEmpty() {
        BackgroundTasks tasks = new BackgroundTasks();
        tasks.start("tu-1", "echo", args -> "done", Map.of());
        // wait briefly for the daemon thread
        try { Thread.sleep(50); } catch (InterruptedException ie) { Thread.currentThread().interrupt(); }
        List<String> first = tasks.collectCompleted();
        assertEquals(1, first.size());
        List<String> second = tasks.collectCompleted();
        assertEquals(0, second.size());
    }

    @Test
    void collectCompleted_formatsAsTaskNotification() {
        BackgroundTasks tasks = new BackgroundTasks();
        tasks.start("tu-1", "echo hi", args -> "hi", Map.of());
        try { Thread.sleep(80); } catch (InterruptedException ie) { Thread.currentThread().interrupt(); }
        List<String> notifications = tasks.collectCompleted();
        assertEquals(1, notifications.size());
        String n = notifications.get(0);
        assertTrue(n.contains("<task_notification>"), "missing <task_notification> in: " + n);
        assertTrue(n.contains("</task_notification>"), "missing </task_notification> in: " + n);
        assertTrue(n.contains("<task_id>bg_0001</task_id>"), "missing task_id in: " + n);
        assertTrue(n.contains("<status>completed</status>"), "missing status in: " + n);
        assertTrue(n.contains("<command>echo hi</command>"), "missing command in: " + n);
        assertTrue(n.contains("<summary>hi</summary>"), "missing summary in: " + n);
    }

    @Test
    void collectCompleted_truncatesLongOutput() {
        BackgroundTasks tasks = new BackgroundTasks();
        String longOutput = "x".repeat(500);
        tasks.start("tu-1", "noisy", args -> longOutput, Map.of());
        try { Thread.sleep(80); } catch (InterruptedException ie) { Thread.currentThread().interrupt(); }
        List<String> notifications = tasks.collectCompleted();
        assertEquals(1, notifications.size());
        String n = notifications.get(0);
        // The summary should be at most 200 chars
        int summaryStart = n.indexOf("<summary>") + "<summary>".length();
        int summaryEnd = n.indexOf("</summary>");
        String summary = n.substring(summaryStart, summaryEnd);
        assertTrue(summary.length() <= BackgroundTasks.SUMMARY_MAX_CHARS,
                "summary length " + summary.length() + " > max " + BackgroundTasks.SUMMARY_MAX_CHARS);
        assertEquals(BackgroundTasks.SUMMARY_MAX_CHARS, summary.length());
    }

    @Test
    void collectCompleted_afterAllTasksDone_isEmpty() {
        BackgroundTasks tasks = new BackgroundTasks();
        tasks.start("tu-1", "a", args -> "a", Map.of());
        try { Thread.sleep(80); } catch (InterruptedException ie) { Thread.currentThread().interrupt(); }
        tasks.collectCompleted();
        assertTrue(tasks.isEmpty());
        assertEquals(List.of(), tasks.collectCompleted());
    }

    @Test
    void collectCompleted_doesNotLoseStillRunningTasks() throws InterruptedException {
        BackgroundTasks tasks = new BackgroundTasks();
        CountDownLatch slowEntered = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        tasks.start("tu-slow", "sleep", args -> {
            slowEntered.countDown();
            try { release.await(2, TimeUnit.SECONDS); } catch (InterruptedException ie) { Thread.currentThread().interrupt(); }
            return "slow-done";
        }, Map.of());
        assertTrue(slowEntered.await(2, TimeUnit.SECONDS));
        // First collection: nothing completed
        assertEquals(0, tasks.collectCompleted().size());
        // Slow task is still there
        assertEquals(1, tasks.size());
        // Release the worker
        release.countDown();
        waitUntilCompleted(tasks, "bg_0001");
        // Now it's collectable
        assertEquals(1, tasks.collectCompleted().size());
    }
}
