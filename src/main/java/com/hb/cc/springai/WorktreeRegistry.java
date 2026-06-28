package com.hb.cc.springai;

import com.fasterxml.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.regex.Pattern;

/**
 * Per-task git worktree management.
 *
 * <p>Worktrees live at {@code <workdir>/.worktrees/<name>/} on
 * branch {@code wt/<name>}. Lifecycle events appended to
 * {@code events.jsonl}.
 */
public final class WorktreeRegistry {

    public static final Pattern VALID_NAME = Pattern.compile("^[A-Za-z0-9._-]{1,64}$");
    public static final int GIT_OUTPUT_MAX = 5000;
    public static final int GIT_TIMEOUT_SECONDS = 30;

    private static final ObjectMapper MAPPER = new ObjectMapper();

    private final Path workdir;
    private final Path worktreesDir;

    public WorktreeRegistry(Path workdir) throws IOException {
        this.workdir = workdir;
        this.worktreesDir = workdir.resolve(".worktrees");
        Files.createDirectories(worktreesDir);
    }

    public Path worktreesDir() { return worktreesDir; }
    public Path worktreePath(String name) { return worktreesDir.resolve(name); }

    public static String validateName(String name) {
        if (name == null || name.isEmpty()) return "Worktree name cannot be empty";
        if (".".equals(name) || "..".equals(name)) return "'" + name + "' is not a valid worktree name";
        if (!VALID_NAME.matcher(name).matches()) {
            return "Invalid worktree name '" + name + "': only letters, "
                    + "digits, dots, underscores, dashes (1-64 chars)";
        }
        return null;
    }

    public String create(String name, String taskId) {
        String err = validateName(name);
        if (err != null) return "Error: " + err;
        Path path = worktreePath(name);
        if (Files.exists(path)) return "Worktree '" + name + "' already exists at " + path;

        var result = runGit(workdir, "worktree", "add", path.toString(), "-b", "wt/" + name, "HEAD");
        if (!result.ok()) return "Git error: " + result.output();

        if (taskId != null && !taskId.isBlank()) {
            try {
                TaskStore store = new TaskStore(workdir);
                store.bindTaskToWorktree(taskId, name);
            } catch (IOException ioe) {
                return "Worktree '" + name + "' created, but binding to task "
                        + taskId + " failed: " + ioe.getMessage();
            }
        }
        logEvent("create", name, taskId == null ? "" : taskId);
        System.out.println("[worktree] created: " + name + " at " + path);
        return "Worktree '" + name + "' created at " + path;
    }

    public String remove(String name, boolean discardChanges) {
        String err = validateName(name);
        if (err != null) return err;
        Path path = worktreePath(name);
        if (!Files.exists(path)) return "Worktree '" + name + "' not found";

        if (!discardChanges) {
            int[] counts = countChanges(path);
            if (counts[0] < 0) {
                return "Cannot verify worktree '" + name + "' status. Use discard_changes=true to force removal.";
            }
            if (counts[0] > 0 || counts[1] > 0) {
                return "Worktree '" + name + "' has " + counts[0]
                        + " uncommitted file(s) and " + counts[1]
                        + " unpushed commit(s). Use discard_changes=true to force removal, or keep_worktree to preserve for review.";
            }
        }
        var rem = runGit(workdir, "worktree", "remove", path.toString(), "--force");
        if (!rem.ok()) return "Failed to remove worktree directory for '" + name + "'";
        runGit(workdir, "branch", "-D", "wt/" + name);
        logEvent("remove", name, "");
        System.out.println("[worktree] removed: " + name);
        return "Worktree '" + name + "' removed";
    }

    public String keep(String name) {
        String err = validateName(name);
        if (err != null) return "Error: " + err;
        logEvent("keep", name, "");
        System.out.println("[worktree] kept: " + name);
        return "Worktree '" + name + "' kept for review (branch: wt/" + name + ")";
    }

    public List<String> list() throws IOException {
        List<String> out = new ArrayList<>();
        try (var stream = Files.list(worktreesDir)) {
            for (Path p : (Iterable<Path>) stream::iterator) {
                String n = p.getFileName().toString();
                if (!"events.jsonl".equals(n)) out.add(n);
            }
        }
        Collections.sort(out);
        return out;
    }

    private void logEvent(String type, String worktree, String taskId) {
        WorktreeEvent event = new WorktreeEvent(type, worktree,
                taskId == null ? "" : taskId, System.currentTimeMillis() / 1000.0);
        Path eventsFile = worktreesDir.resolve("events.jsonl");
        try {
            Files.writeString(eventsFile,
                    MAPPER.writeValueAsString(event) + "\n",
                    StandardCharsets.UTF_8,
                    java.nio.file.StandardOpenOption.CREATE,
                    java.nio.file.StandardOpenOption.APPEND);
        } catch (IOException ioe) {
            System.err.println("[worktree] failed to write events.jsonl: " + ioe.getMessage());
        }
    }

    private int[] countChanges(Path worktreePath) {
        var status = runGit(worktreePath, "status", "--porcelain");
        if (!status.ok()) return new int[]{-1, -1};
        String out = status.output();
        int files = (out.isBlank() || "(no output)".equals(out)) ? 0
                : out.split("\\R", -1).length;

        var log = runGit(worktreePath, "log", "@{u}..HEAD", "--oneline");
        int commits = (!log.ok() || out.isBlank() || "(no output)".equals(log.output())) ? 0
                : log.output().split("\\R", -1).length;
        return new int[]{files, commits};
    }

    public record GitResult(boolean ok, String output) {}

    public static GitResult runGit(Path cwd, String... args) {
        try {
            List<String> cmd = new ArrayList<>();
            cmd.add("git");
            Collections.addAll(cmd, args);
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
            if (output.isEmpty()) output = "(no output)";
            return new GitResult(rc == 0, output);
        } catch (IOException | InterruptedException e) {
            if (e instanceof InterruptedException) {
                Thread.currentThread().interrupt();
            }
            return new GitResult(false, "Error: " + e.getMessage());
        }
    }
}
