package com.hb.cc.springai;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Manages in-flight background tasks — slow operations dispatched
 * to daemon threads so the agent loop can keep working while they
 * run. This is the Spring AI port of s20's BackgroundTasks; the
 * dispatch and collection API is identical.
 */
public final class BackgroundTasks {

    public static final int SUMMARY_MAX_CHARS = 200;

    private static final List<String> SLOW_KEYWORDS = List.of(
            "install", "build", "test", "deploy", "compile",
            "docker build", "pip install", "npm install",
            "cargo build", "pytest", "make"
    );

    private final AtomicInteger counter = new AtomicInteger(0);
    private final Map<String, BackgroundTask> tasks = new LinkedHashMap<>();
    private final Map<String, String> results = new LinkedHashMap<>();

    public BackgroundTasks() {}

    public boolean isEmpty() {
        synchronized (this) {
            return tasks.isEmpty();
        }
    }

    public int size() {
        synchronized (this) {
            return tasks.size();
        }
    }

    public BackgroundTask get(String bgId) {
        synchronized (this) {
            return tasks.get(bgId);
        }
    }

    public List<BackgroundTask> snapshot() {
        synchronized (this) {
            return new ArrayList<>(tasks.values());
        }
    }

    public String start(String toolUseId, String command, ToolHandler handler, Map<String, Object> args) {
        String bgId = String.format("bg_%04d", counter.incrementAndGet());
        BackgroundTask task = new BackgroundTask(toolUseId, command);
        synchronized (this) {
            tasks.put(bgId, task);
        }
        Thread worker = new Thread(() -> runWorker(bgId, task, handler, args), "bg-" + bgId);
        worker.setDaemon(true);
        worker.start();
        return bgId;
    }

    private void runWorker(String bgId, BackgroundTask task, ToolHandler handler, Map<String, Object> args) {
        String output;
        try {
            output = handler.execute(args);
        } catch (Throwable e) {
            Throwable cause = (e instanceof java.util.concurrent.CompletionException && e.getCause() != null)
                    ? e.getCause() : e;
            output = "Error: " + cause.getClass().getSimpleName() + ": " + cause.getMessage();
        }
        synchronized (this) {
            results.put(bgId, output);
        }
        task.markCompleted();
    }

    public List<String> collectCompleted() {
        List<String> notifications = new ArrayList<>();
        List<String> toRemove = new ArrayList<>();
        synchronized (this) {
            for (Map.Entry<String, BackgroundTask> e : tasks.entrySet()) {
                String bgId = e.getKey();
                BackgroundTask t = e.getValue();
                if (t.status() == BackgroundTask.Status.COMPLETED) {
                    String output = results.remove(bgId);
                    notifications.add(formatNotification(bgId, t.command(), output == null ? "" : output));
                    toRemove.add(bgId);
                }
            }
            for (String bgId : toRemove) {
                tasks.remove(bgId);
                results.remove(bgId);
            }
        }
        return notifications;
    }

    private static String formatNotification(String bgId, String command, String output) {
        String summary = output.length() > SUMMARY_MAX_CHARS
                ? output.substring(0, SUMMARY_MAX_CHARS)
                : output;
        return String.format(
                "<task_notification>%n" +
                "  <task_id>%s</task_id>%n" +
                "  <status>completed</status>%n" +
                "  <command>%s</command>%n" +
                "  <summary>%s</summary>%n" +
                "</task_notification>",
                bgId, command, summary);
    }

    public static boolean isSlowOperation(String toolName, Map<String, Object> args) {
        if (!"bash".equals(toolName)) return false;
        Object cmd = args == null ? null : args.get("command");
        if (!(cmd instanceof String s) || s.isEmpty()) return false;
        String lower = s.toLowerCase();
        for (String kw : SLOW_KEYWORDS) {
            if (lower.contains(kw)) return true;
        }
        return false;
    }

    public static boolean shouldRunBackground(String toolName, Map<String, Object> args) {
        if ("bash".equals(toolName) && args != null) {
            Object explicit = args.get("run_in_background");
            if (explicit instanceof Boolean b) {
                return b;
            }
        }
        return isSlowOperation(toolName, args);
    }

    public static List<String> slowKeywords() {
        return Collections.unmodifiableList(SLOW_KEYWORDS);
    }
}
