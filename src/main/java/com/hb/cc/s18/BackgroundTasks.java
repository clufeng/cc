package com.hb.cc.s18;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Manages in-flight background tasks — slow operations dispatched to
 * daemon threads so the agent loop can keep working while they run.
 *
 * <p>Mirrors the Python teaching example's three pieces of state plus
 * the dispatch + collection functions:
 * <pre>
 * _bg_counter: int
 * background_tasks: dict[str, dict]   # bg_id → {tool_use_id, command, status}
 * background_results: dict[str, str]  # bg_id → output
 *
 * def start_background_task(block) -> str
 * def collect_background_results() -> list[str]
 * def should_run_background(tool_name, tool_input) -> bool
 * def is_slow_operation(tool_name, tool_input) -> bool
 * </pre>
 *
 * <p>Concurrency: the maps are mutated under a single intrinsic lock
 * so the task and its result stay in sync. Worker threads
 * asynchronously transition a {@link BackgroundTask} from
 * {@code RUNNING} to {@code COMPLETED}; the {@code volatile} on
 * {@link BackgroundTask#status} gives the agent-loop thread a
 * happens-before edge for that flag read.
 *
 * <p>Notifications are XML-formatted to match CC's
 * {@code <task_notification>} convention. Output is buffered in
 * memory; real CC streams to a log file. The teaching version
 * captures the full output and includes the first
 * {@link #SUMMARY_MAX_CHARS} characters in the summary.
 */
public final class BackgroundTasks {

    /** Max chars of background output included in the notification summary. */
    public static final int SUMMARY_MAX_CHARS = 200;

    /** Heuristic keyword list — commands containing any of these are likely > 30s. */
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

    /** Lookup a task by bg id. Returns {@code null} if unknown. */
    public BackgroundTask get(String bgId) {
        synchronized (this) {
            return tasks.get(bgId);
        }
    }

    /** Snapshot the current task list (defensive copy). */
    public List<BackgroundTask> snapshot() {
        synchronized (this) {
            return new ArrayList<>(tasks.values());
        }
    }

    /**
     * Dispatch {@code handler.execute(args)} to a daemon thread.
     * Returns the bg id (format {@code bg_<NNNN>}, 4-digit zero-padded).
     *
     * <p>The worker captures any exception and stores
     * {@code "Error: <TypeName>: <message>"} in the results map, so
     * the agent always gets a string back rather than a lost task.
     */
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

    /**
     * Drain completed bg tasks; return their notifications as
     * {@code <task_notification>...</task_notification>} strings.
     * Idempotent: each task is returned at most once.
     */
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

    // ── Heuristic dispatch policy ──

    /**
     * Commands likely to take > 30s. Only matches the {@code bash} tool
     * — non-shell tools (read_file, write_file, task tools) never
     * background.
     */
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

    /**
     * True if the model explicitly asked for background OR the
     * heuristic says yes. Explicit {@code run_in_background: false}
     * overrides the heuristic. Only the {@code bash} tool honours the
     * explicit flag — non-shell tools never background, even if the
     * model hallucinates the parameter.
     */
    public static boolean shouldRunBackground(String toolName, Map<String, Object> args) {
        if ("bash".equals(toolName) && args != null) {
            Object explicit = args.get("run_in_background");
            if (explicit instanceof Boolean b) {
                return b;
            }
        }
        return isSlowOperation(toolName, args);
    }

    /** Read-only view of the slow-keyword list — useful for diagnostics. */
    public static List<String> slowKeywords() {
        return Collections.unmodifiableList(SLOW_KEYWORDS);
    }
}
