package com.hb.cc.s20;

import com.fasterxml.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.regex.Pattern;

/**
 * s18: per-task git worktree management.
 *
 * <p>Mirrors the Python teaching example's
 * {@code validate_worktree_name}, {@code create_worktree},
 * {@code remove_worktree}, {@code keep_worktree},
 * {@code bind_task_to_worktree}, and {@code log_event} functions.
 *
 * <p>Worktrees live at {@code <workdir>/.worktrees/<name>/} on
 * branch {@code wt/<name>}. Lifecycle events are appended to
 * {@code <workdir>/.worktrees/events.jsonl}.
 *
 * <p>Concurrency: not internally synchronized. Real CC runs worktree
 * operations in parallel; we don't. The Lead's three worktree tools
 * are dispatched from the Lead agent loop under
 * {@code agentLock} so no two worktree operations are concurrent.
 */
public final class WorktreeRegistry {

    /** Matches the Python's {@code VALID_WT_NAME = re.compile(r'^[A-Za-z0-9._-]{1,64}$')}. */
    public static final Pattern VALID_NAME = Pattern.compile("^[A-Za-z0-9._-]{1,64}$");

    /** Cap on git output returned to the Lead. Matches the Python's 5000. */
    public static final int GIT_OUTPUT_MAX = 5000;

    /** 30s timeout, matching the Python's `timeout=30`. */
    public static final int GIT_TIMEOUT_SECONDS = 30;

    private static final ObjectMapper MAPPER = new ObjectMapper();

    private final Path workdir;
    private final Path worktreesDir;

    public WorktreeRegistry(Path workdir) throws IOException {
        this.workdir = workdir;
        this.worktreesDir = workdir.resolve(".worktrees");
        Files.createDirectories(worktreesDir);
    }

    /** The {@code <workdir>/.worktrees} directory. */
    public Path worktreesDir() {
        return worktreesDir;
    }

    /** {@code <workdir>/.worktrees/<name>}. */
    public Path worktreePath(String name) {
        return worktreesDir.resolve(name);
    }

    // ── validate ──

    /**
     * Return an error message if {@code name} is not a valid worktree
     * slug, or {@code null} if it is. Matches the Python's
     * {@code validate_worktree_name}.
     */
    public static String validateName(String name) {
        if (name == null || name.isEmpty()) {
            return "Worktree name cannot be empty";
        }
        if (".".equals(name) || "..".equals(name)) {
            return "'" + name + "' is not a valid worktree name";
        }
        if (!VALID_NAME.matcher(name).matches()) {
            return "Invalid worktree name '" + name + "': only letters, "
                    + "digits, dots, underscores, dashes (1-64 chars)";
        }
        return null;
    }

    // ── create ──

    /**
     * Create a git worktree with branch {@code wt/<name>}. If
     * {@code taskId} is non-blank, also bind the task to this
     * worktree (keeps task status as {@code PENDING}). Appends a
     * {@code create} event to the audit log on success.
     *
     * <p>Returns a user-facing message string. Mirrors the Python's
     * {@code create_worktree}.
     */
    public String create(String name, String taskId) {
        String err = validateName(name);
        if (err != null) {
            return "Error: " + err;
        }
        Path path = worktreePath(name);
        if (Files.exists(path)) {
            return "Worktree '" + name + "' already exists at " + path;
        }
        var result = runGit(workdir, "worktree", "add", path.toString(),
                "-b", "wt/" + name, "HEAD");
        if (!result.ok()) {
            return "Git error: " + result.output();
        }
        if (taskId != null && !taskId.isBlank()) {
            try {
                TaskStore store = new TaskStore(workdir);
                store.bindTaskToWorktree(taskId, name);
            } catch (IOException ioe) {
                // Worktree is already created; surface the bind failure.
                return "Worktree '" + name + "' created, but binding to task "
                        + taskId + " failed: " + ioe.getMessage();
            }
        }
        logEvent("create", name, taskId == null ? "" : taskId);
        System.out.println("[worktree] created: " + name + " at " + path);
        return "Worktree '" + name + "' created at " + path;
    }

    // ── remove ──

    /**
     * Remove a worktree. Refuses to remove if the worktree has
     * uncommitted or unpushed changes unless {@code discardChanges}
     * is true. Appends a {@code remove} event on success.
     */
    public String remove(String name, boolean discardChanges) {
        String err = validateName(name);
        if (err != null) {
            return err;
        }
        Path path = worktreePath(name);
        if (!Files.exists(path)) {
            return "Worktree '" + name + "' not found";
        }
        if (!discardChanges) {
            int[] counts = countWorktreeChanges(path);
            if (counts[0] < 0) {
                return "Cannot verify worktree '" + name + "' status. "
                        + "Use discard_changes=true to force removal.";
            }
            if (counts[0] > 0 || counts[1] > 0) {
                return "Worktree '" + name + "' has " + counts[0]
                        + " uncommitted file(s) and " + counts[1]
                        + " unpushed commit(s). Use discard_changes=true "
                        + "to force removal, or keep_worktree to preserve "
                        + "for review.";
            }
        }
        var rem = runGit(workdir, "worktree", "remove", path.toString(),
                "--force");
        if (!rem.ok()) {
            return "Failed to remove worktree directory for '" + name + "'";
        }
        // Best-effort branch cleanup. May fail if wt/<name> is the
        // current branch in detached HEAD — but git worktree remove
        // already cleaned the worktree, so we ignore branch failure.
        runGit(workdir, "branch", "-D", "wt/" + name);
        logEvent("remove", name, "");
        System.out.println("[worktree] removed: " + name);
        return "Worktree '" + name + "' removed";
    }

    // ── keep ──

    /** Mark a worktree as kept-for-review. Appends a {@code keep} event. */
    public String keep(String name) {
        String err = validateName(name);
        if (err != null) {
            return "Error: " + err;
        }
        logEvent("keep", name, "");
        System.out.println("[worktree] kept: " + name);
        return "Worktree '" + name + "' kept for review (branch: wt/" + name + ")";
    }

    // ── list ──

    /**
     * Return the worktree names registered under
     * {@link #worktreesDir()}. Excludes {@code events.jsonl}.
     * Order is filesystem order (alphabetical on most filesystems).
     */
    public List<String> list() throws IOException {
        List<String> out = new ArrayList<>();
        try (var stream = Files.list(worktreesDir)) {
            for (Path p : (Iterable<Path>) stream::iterator) {
                String name = p.getFileName().toString();
                if (!"events.jsonl".equals(name)) {
                    out.add(name);
                }
            }
        }
        java.util.Collections.sort(out);
        return out;
    }

    // ── internals ──

    /** Append a single event to the events.jsonl audit log. */
    private void logEvent(String type, String worktree, String taskId) {
        WorktreeEvent event = new WorktreeEvent(
                type, worktree,
                taskId == null ? "" : taskId,
                System.currentTimeMillis() / 1000.0);
        Path eventsFile = worktreesDir.resolve("events.jsonl");
        try {
            Files.writeString(eventsFile,
                    MAPPER.writeValueAsString(event) + "\n",
                    StandardCharsets.UTF_8,
                    java.nio.file.StandardOpenOption.CREATE,
                    java.nio.file.StandardOpenOption.APPEND);
        } catch (IOException ioe) {
            // Audit log is best-effort: don't fail the operation if
            // the log can't be written. Surface to stderr.
            System.err.println("[worktree] failed to write events.jsonl: "
                    + ioe.getMessage());
        }
    }

    /**
     * Count uncommitted files and unpushed commits in a worktree.
     * Returns {@code {-1, -1}} on git failure (the Lead should then
     * pass {@code discard_changes=true}).
     */
    private int[] countWorktreeChanges(Path worktreePath) {
        int files;
        int commits;
        var status = runGit(worktreePath, "status", "--porcelain");
        if (!status.ok()) {
            return new int[]{-1, -1};
        }
        String out = status.output();
        if (out.isBlank() || "(no output)".equals(out)) {
            files = 0;
        } else {
            files = out.split("\\R", -1).length;
            if (files == 1 && out.isEmpty()) files = 0;
        }
        var log = runGit(worktreePath, "log", "@{push}..HEAD", "--oneline");
        if (!log.ok()) {
            // @{push} may not exist (no upstream). Treat as 0 commits.
            commits = 0;
        } else {
            String l = log.output();
            if (l.isBlank() || "(no output)".equals(l)) {
                commits = 0;
            } else {
                commits = l.split("\\R", -1).length;
                if (commits == 1 && l.isEmpty()) commits = 0;
            }
        }
        return new int[]{files, commits};
    }

    /** Result of running a git command: ok flag + capped output string. */
    public record GitResult(boolean ok, String output) {}

    /**
     * Run a git command in {@code cwd}, returning
     * {@code (ok, output)} where {@code output} combines stdout and
     * stderr, capped at {@link #GIT_OUTPUT_MAX} chars. Mirrors the
     * Python's {@code run_git(args)}.
     */
    public static GitResult runGit(Path cwd, String... args) {
        try {
            List<String> cmd = new ArrayList<>();
            cmd.add("git");
            java.util.Collections.addAll(cmd, args);
            ProcessBuilder pb = new ProcessBuilder(cmd)
                    .directory(cwd.toFile())
                    .redirectErrorStream(true);
            Process p = pb.start();
            String output;
            try (InputStream in = p.getInputStream()) {
                byte[] all = in.readAllBytes();
                output = new String(all, StandardCharsets.UTF_8).strip();
            }
            boolean finished = p.waitFor(GIT_TIMEOUT_SECONDS, TimeUnit.SECONDS);
            if (!finished) {
                p.destroyForcibly();
                return new GitResult(false, "Error: git timeout");
            }
            int rc = p.exitValue();
            if (output.length() > GIT_OUTPUT_MAX) {
                output = output.substring(0, GIT_OUTPUT_MAX);
            }
            if (output.isEmpty()) {
                output = "(no output)";
            }
            return new GitResult(rc == 0, output);
        } catch (IOException | InterruptedException e) {
            if (e instanceof InterruptedException) {
                Thread.currentThread().interrupt();
            }
            return new GitResult(false, "Error: " + e.getMessage());
        }
    }
}
