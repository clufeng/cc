package com.hb.cc.s18;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ThreadLocalRandom;

/**
 * File-persisted task graph stored under {@code <workdir>/.tasks/}.
 *
 * <p>Mirrors the Python teaching example's module-level functions
 * ({@code create_task}, {@code save_task}, {@code load_task},
 * {@code list_tasks}, {@code can_start}, {@code claim_task},
 * {@code complete_task}) as a single class so the {@link TaskStore}
 * is the unit of persistence and the {@link TaskTools} can be wired
 * against it.
 *
 * <p>Each task is a JSON file at {@code <tasksDir>/<id>.json}. Task IDs
 * follow the Python format {@code task_<unix-ts>_<4-digit random>}.
 *
 * <p>Concurrency: this teaching version does NOT implement file-level
 * locking. Real CC uses {@code proper-lockfile} (see
 * {@code utils/tasks.ts}). Multi-process access is out of scope.
 */
public final class TaskStore {

    private static final ObjectMapper MAPPER = new ObjectMapper()
            .enable(SerializationFeature.INDENT_OUTPUT);

    private final Path tasksDir;

    public TaskStore(Path workdir) throws IOException {
        this.tasksDir = workdir.resolve(".tasks");
        Files.createDirectories(tasksDir);
    }

    /** Where tasks live on disk. */
    public Path tasksDir() {
        return tasksDir;
    }

    // ── CRUD ──

    /**
     * Create a new task and persist it. The new task starts as
     * {@code PENDING} with no owner and no worktree binding.
     */
    public Task create(String subject, String description, List<String> blockedBy) throws IOException {
        String id = generateId();
        Task task = new Task(id, subject, description, Task.Status.PENDING,
                null, blockedBy, null);
        save(task);
        return task;
    }

    /** Persist a task to disk as pretty-printed JSON. */
    public void save(Task task) throws IOException {
        Path file = taskFile(task.id());
        MAPPER.writerWithDefaultPrettyPrinter().writeValue(file.toFile(), task);
    }

    /** Read a single task by id. Throws {@link IOException} if the file is missing. */
    public Task load(String taskId) throws IOException {
        Path file = taskFile(taskId);
        return MAPPER.readValue(file.toFile(), Task.class);
    }

    /**
     * Return all tasks sorted by id (lexical order = creation order, since
     * IDs begin with the unix timestamp).
     */
    public List<Task> list() throws IOException {
        List<Task> out = new ArrayList<>();
        try (var stream = Files.list(tasksDir)) {
            var paths = stream
                    .filter(p -> p.getFileName().toString().startsWith("task_"))
                    .filter(p -> p.getFileName().toString().endsWith(".json"))
                    .sorted()
                    .toList();
            for (Path p : paths) {
                String id = p.getFileName().toString().replace(".json", "");
                out.add(load(id));
            }
        }
        return out;
    }

    // ── Dependency check ──

    /**
     * A task can start when every {@code blockedBy} dependency is
     * {@code COMPLETED}. Missing dependency files are treated as
     * "blocked" (we don't crash on a typo'd dep id).
     */
    public boolean canStart(String taskId) throws IOException {
        Task task = load(taskId);
        for (String depId : task.blockedBy()) {
            Path depFile = taskFile(depId);
            if (!Files.exists(depFile)) return false;
            if (load(depId).status() != Task.Status.COMPLETED) return false;
        }
        return true;
    }

    // ── claim ──

    /**
     * Claim a pending task: set owner and move to {@code IN_PROGRESS}.
     *
     * <p>Returns a user-facing message string (claim succeeded, blocked,
     * or already taken). Mirrors the Python teaching example's
     * {@code claim_task}.
     */
    public String claim(String taskId, String owner) throws IOException {
        Task task = load(taskId);
        if (task.status() != Task.Status.PENDING) {
            return "Task " + taskId + " is " + lower(task.status()) + ", cannot claim";
        }
        if (task.owner() != null && !task.owner().isBlank()
                && !task.owner().equals(owner)) {
            // s17: explicit owner check. Without this, a status race
            // could overwrite the existing owner during auto-claim.
            return "Task " + taskId + " already owned by " + task.owner();
        }
        if (!canStart(taskId)) {
            List<String> blocking = new ArrayList<>();
            for (String depId : task.blockedBy()) {
                Path depFile = taskFile(depId);
                if (!Files.exists(depFile)) {
                    blocking.add(depId);
                } else if (load(depId).status() != Task.Status.COMPLETED) {
                    blocking.add(depId);
                }
            }
            return "Blocked by: " + blocking;
        }
        Task updated = new Task(
                task.id(), task.subject(), task.description(),
                Task.Status.IN_PROGRESS, owner, task.blockedBy(),
                task.worktree());
        save(updated);
        return "Claimed " + taskId + " (" + task.subject() + ")";
    }

    // ── complete ──

    /**
     * Mark an in-progress task as completed. Returns a user-facing
     * message that includes the (possibly empty) list of newly
     * unblocked downstream tasks.
     */
    public String complete(String taskId) throws IOException {
        Task task = load(taskId);
        if (task.status() != Task.Status.IN_PROGRESS) {
            return "Task " + taskId + " is " + lower(task.status()) + ", cannot complete";
        }
        Task updated = new Task(
                task.id(), task.subject(), task.description(),
                Task.Status.COMPLETED, task.owner(), task.blockedBy(),
                task.worktree());
        save(updated);

        // Find newly unblocked downstream tasks
        List<String> unblocked = new ArrayList<>();
        for (Task t : list()) {
            if (t.status() == Task.Status.PENDING
                    && !t.blockedBy().isEmpty()
                    && canStart(t.id())) {
                unblocked.add(t.subject());
            }
        }
        String msg = "Completed " + taskId + " (" + task.subject() + ")";
        if (!unblocked.isEmpty()) {
            msg += "\nUnblocked: " + String.join(", ", unblocked);
        }
        return msg;
    }

    // ── worktree binding (s18) ──

    /**
     * Bind a task to a worktree by name. The task's status is
     * <b>not</b> changed — it stays {@code PENDING} so a teammate
     * can later auto-claim it (and pick up the worktree binding via
     * the {@code claim_task} sub-tool).
     *
     * <p>Mirrors the Python's {@code bind_task_to_worktree}. Throws
     * {@link IOException} if the task file is missing.
     */
    public void bindTaskToWorktree(String taskId, String worktreeName) throws IOException {
        Task task = load(taskId);
        Task updated = new Task(
                task.id(), task.subject(), task.description(),
                task.status(), task.owner(), task.blockedBy(),
                worktreeName);
        save(updated);
    }

    /**
     * Clear the worktree binding on a task. Status and owner are
     * preserved. Mirrors the Python's
     * {@code task.worktree = None; save_task(task)}.
     */
    public void clearWorktree(String taskId) throws IOException {
        Task task = load(taskId);
        Task updated = new Task(
                task.id(), task.subject(), task.description(),
                task.status(), task.owner(), task.blockedBy(),
                null);
        save(updated);
    }

    // ── scan unclaimed (s17) ──

    /**
     * Find tasks that are ready to be auto-claimed: status PENDING,
     * no owner, all dependencies COMPLETED. Returns tasks in file-name
     * order (matches the Python's {@code sorted(TASKS_DIR.glob(...))}).
     *
     * <p>Used by {@link AutonomousAgent#idlePoll} so idle teammates
     * can self-claim work without the Lead assigning.
     */
    public List<Task> scanUnclaimed() throws IOException {
        List<Task> out = new ArrayList<>();
        for (Task t : list()) {
            if (t.status() != Task.Status.PENDING) continue;
            if (t.owner() != null && !t.owner().isBlank()) continue;
            if (!canStart(t.id())) continue;
            out.add(t);
        }
        return out;
    }

    // ── helpers ──

    private Path taskFile(String taskId) {
        return tasksDir.resolve(taskId + ".json");
    }

    private static String generateId() {
        long ts = System.currentTimeMillis();
        int rand = ThreadLocalRandom.current().nextInt(10_000);
        return String.format("task_%d_%04d", ts, rand);
    }

    private static String lower(Task.Status status) {
        String s = status.name().toLowerCase();
        // "IN_PROGRESS" → "in_progress" (already lower); identity otherwise.
        return s;
    }
}
