package com.hb.cc.s18;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Pins {@link WorktreeRegistry} behavior — name validation,
 * create/remove/keep lifecycle, and the {@code events.jsonl}
 * audit log.
 *
 * <p>Tests use a {@code @TempDir} as the workdir. The host machine
 * must have {@code git} installed (CI and dev machines do).
 *
 * <p>Cleanup: each test that creates a worktree calls
 * {@code remove(name, discardChanges=true)} in a try/finally so
 * leftover worktrees don't accumulate on the host machine.
 */
class WorktreeRegistryTest {

    private WorktreeRegistry reg(Path tmp) throws IOException {
        gitInit(tmp);
        return new WorktreeRegistry(tmp);
    }

    /**
     * Initialise a fresh git repo in {@code tmp} with a committed
     * README so {@code git worktree add} has a valid HEAD to branch
     * from.
     */
    private static void gitInit(Path tmp) throws IOException {
        WorktreeRegistry.GitResult r1 = WorktreeRegistry.runGit(tmp, "init");
        if (!r1.ok()) {
            throw new IOException("git init failed: " + r1.output());
        }
        // Need a user identity for the initial commit.
        WorktreeRegistry.runGit(tmp, "config", "user.email", "test@example.com");
        WorktreeRegistry.runGit(tmp, "config", "user.name", "Test");
        Files.writeString(tmp.resolve("README.md"), "# test\n");
        WorktreeRegistry.runGit(tmp, "add", "README.md");
        WorktreeRegistry.runGit(tmp, "commit", "-m", "init");
    }

    // ── validateName ──

    @Test
    void validateName_empty_returnsError() {
        String err = WorktreeRegistry.validateName("");
        assertNotNull(err);
        assertTrue(err.toLowerCase().contains("empty"));
    }

    @Test
    void validateName_dot_returnsError() {
        String err = WorktreeRegistry.validateName(".");
        assertNotNull(err);
        assertTrue(err.contains("."));
    }

    @Test
    void validateName_doubleDot_returnsError() {
        String err = WorktreeRegistry.validateName("..");
        assertNotNull(err);
    }

    @Test
    void validateName_withSlash_returnsError() {
        String err = WorktreeRegistry.validateName("foo/bar");
        assertNotNull(err);
    }

    @Test
    void validateName_withSpace_returnsError() {
        String err = WorktreeRegistry.validateName("foo bar");
        assertNotNull(err);
    }

    @Test
    void validateName_valid_returnsNull() {
        assertNull(WorktreeRegistry.validateName("auth-refactor"));
        assertNull(WorktreeRegistry.validateName("feature_x.1"));
        assertNull(WorktreeRegistry.validateName("a"));
    }

    // ── create ──

    @Test
    void create_validName_createsWorktreeDirAndBranch(@TempDir Path tmp)
            throws IOException {
        WorktreeRegistry r = reg(tmp);
        String result = r.create("auth", "");
        try {
            assertTrue(result.contains("created"), result);
            assertTrue(Files.isDirectory(r.worktreePath("auth")));
        } finally {
            r.remove("auth", true);
        }
    }

    @Test
    void create_invalidName_returnsErrorMessage(@TempDir Path tmp)
            throws IOException {
        WorktreeRegistry r = reg(tmp);
        String result = r.create("../escape", "");
        assertTrue(result.startsWith("Error:"), result);
        assertFalse(Files.exists(r.worktreesDir().resolve("../escape")));
    }

    @Test
    void create_alreadyExists_returnsAlreadyExistsMessage(@TempDir Path tmp)
            throws IOException {
        WorktreeRegistry r = reg(tmp);
        String r1 = r.create("dup", "");
        try {
            String r2 = r.create("dup", "");
            assertTrue(r2.contains("already exists"), r2);
        } finally {
            r.remove("dup", true);
        }
    }

    // ── remove ──

    @Test
    void remove_existingWorktree_removesDir(@TempDir Path tmp)
            throws IOException {
        WorktreeRegistry r = reg(tmp);
        r.create("rm-me", "");
        String result = r.remove("rm-me", true);
        assertTrue(result.contains("removed"), result);
        assertFalse(Files.isDirectory(r.worktreePath("rm-me")));
    }

    @Test
    void remove_nonExistent_returnsNotFound(@TempDir Path tmp)
            throws IOException {
        WorktreeRegistry r = reg(tmp);
        String result = r.remove("never-was", true);
        assertTrue(result.contains("not found"), result);
    }

    // ── keep ──

    @Test
    void keep_existingWorktree_returnsKeptMessage(@TempDir Path tmp)
            throws IOException {
        WorktreeRegistry r = reg(tmp);
        r.create("keep-me", "");
        try {
            String result = r.keep("keep-me");
            assertTrue(result.contains("kept"), result);
            assertTrue(result.contains("wt/keep-me"), result);
        } finally {
            r.remove("keep-me", true);
        }
    }

    // ── list ──

    @Test
    void list_multipleWorktrees_returnsAllNames(@TempDir Path tmp)
            throws IOException {
        WorktreeRegistry r = reg(tmp);
        r.create("a", "");
        r.create("b", "");
        try {
            List<String> names = r.list();
            assertTrue(names.contains("a"), names.toString());
            assertTrue(names.contains("b"), names.toString());
            assertEquals(2, names.size(), names.toString());
        } finally {
            r.remove("a", true);
            r.remove("b", true);
        }
    }

    @Test
    void list_emptyRegistry_returnsEmptyList(@TempDir Path tmp)
            throws IOException {
        WorktreeRegistry r = reg(tmp);
        assertEquals(0, r.list().size());
    }

    // ── events.jsonl audit log ──

    @Test
    void create_appendsCreateEventToEventsJsonl(@TempDir Path tmp)
            throws IOException {
        WorktreeRegistry r = reg(tmp);
        r.create("auth", "");
        try {
            Path eventsFile = r.worktreesDir().resolve("events.jsonl");
            assertTrue(Files.exists(eventsFile));
            List<String> lines = Files.readAllLines(eventsFile);
            assertEquals(1, lines.size());
            String line = lines.get(0);
            assertTrue(line.contains("\"type\":\"create\""), line);
            assertTrue(line.contains("\"worktree\":\"auth\""), line);
        } finally {
            r.remove("auth", true);
        }
    }

    @Test
    void remove_appendsRemoveEvent(@TempDir Path tmp)
            throws IOException {
        WorktreeRegistry r = reg(tmp);
        r.create("rm", "");
        r.remove("rm", true);
        Path eventsFile = r.worktreesDir().resolve("events.jsonl");
        List<String> lines = Files.readAllLines(eventsFile);
        boolean hasRemove = lines.stream().anyMatch(l -> l.contains("\"type\":\"remove\""));
        assertTrue(hasRemove, "expected a remove event in: " + lines);
    }

    @Test
    void keep_appendsKeepEvent(@TempDir Path tmp)
            throws IOException {
        WorktreeRegistry r = reg(tmp);
        r.create("k", "");
        try {
            r.keep("k");
            Path eventsFile = r.worktreesDir().resolve("events.jsonl");
            List<String> lines = Files.readAllLines(eventsFile);
            boolean hasKeep = lines.stream().anyMatch(l -> l.contains("\"type\":\"keep\""));
            assertTrue(hasKeep, "expected a keep event in: " + lines);
        } finally {
            r.remove("k", true);
        }
    }
}
