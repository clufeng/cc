package com.hb.cc.s15;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Drives {@link TaskStore} through create/load/list/canStart/claim/complete.
 * Uses {@link TempDir} so each test gets an isolated {@code .tasks/} directory.
 */
class TaskStoreTest {

    private static TaskStore store(Path workdir) throws IOException {
        return new TaskStore(workdir);
    }

    // -- create / load / list --

    @Test
    void create_writesJsonFileAndReturnsTask(@TempDir Path tmp) throws IOException {
        TaskStore s = store(tmp);
        Task t = s.create("setup schema", "tables for users and orders", List.of());
        assertNotNull(t.id());
        assertTrue(t.id().matches("task_\\d+_\\d{4}"),
                "id format task_<ts>_<4-digit>, was: " + t.id());
        assertEquals("setup schema", t.subject());
        assertEquals("tables for users and orders", t.description());
        assertEquals(Task.Status.PENDING, t.status());
        assertNull(t.owner());
        assertTrue(t.blockedBy().isEmpty());

        // The JSON file exists in the .tasks/ directory
        Path file = tmp.resolve(".tasks").resolve(t.id() + ".json");
        assertTrue(Files.exists(file), "expected file at: " + file);
        String json = Files.readString(file, StandardCharsets.UTF_8);
        assertTrue(json.contains("\"status\""), "JSON should contain status, was: " + json);
    }

    @Test
    void create_createsTasksDirIfMissing(@TempDir Path tmp) throws IOException {
        Path tasks = tmp.resolve(".tasks");
        assertFalse(Files.exists(tasks));
        TaskStore s = store(tmp);
        assertTrue(Files.isDirectory(tasks));
    }

    @Test
    void load_roundTrips(@TempDir Path tmp) throws IOException {
        TaskStore s = store(tmp);
        Task created = s.create("alpha", "first", List.of());
        Task loaded = s.load(created.id());
        assertEquals(created.id(), loaded.id());
        assertEquals(created.subject(), loaded.subject());
        assertEquals(created.description(), loaded.description());
        assertEquals(created.status(), loaded.status());
        assertEquals(created.owner(), loaded.owner());
        assertEquals(created.blockedBy(), loaded.blockedBy());
    }

    @Test
    void load_unknownId_throws(@TempDir Path tmp) throws IOException {
        TaskStore s = store(tmp);
        try {
            s.load("nonexistent_id");
            assertFalse(true, "expected IOException");
        } catch (IOException expected) {
            // ok
        }
    }

    @Test
    void list_returnsSortedById(@TempDir Path tmp) throws IOException, InterruptedException {
        TaskStore s = store(tmp);
        // Insert with controlled IDs via direct save so we can test ordering
        Task a = new Task("task_100_a", "a", "", Task.Status.PENDING, null, List.of());
        Task b = new Task("task_200_b", "b", "", Task.Status.COMPLETED, "x", List.of());
        Task c = new Task("task_300_c", "c", "", Task.Status.IN_PROGRESS, "y", List.of());
        s.save(a); Thread.sleep(2);
        s.save(b); Thread.sleep(2);
        s.save(c);

        List<Task> tasks = s.list();
        assertEquals(3, tasks.size());
        assertEquals("a", tasks.get(0).subject());
        assertEquals("b", tasks.get(1).subject());
        assertEquals("c", tasks.get(2).subject());
    }

    @Test
    void list_emptyDir_returnsEmpty(@TempDir Path tmp) throws IOException {
        TaskStore s = store(tmp);
        assertEquals(0, s.list().size());
    }

    // -- canStart --

    @Test
    void canStart_noDeps_returnsTrue(@TempDir Path tmp) throws IOException {
        TaskStore s = store(tmp);
        Task t = s.create("solo", "", List.of());
        assertTrue(s.canStart(t.id()));
    }

    @Test
    void canStart_completedDeps_returnsTrue(@TempDir Path tmp) throws IOException {
        TaskStore s = store(tmp);
        Task dep = s.create("dep", "", List.of());
        s.save(new Task(dep.id(), dep.subject(), dep.description(), Task.Status.COMPLETED, "x", dep.blockedBy()));
        Task t = s.create("child", "", List.of(dep.id()));
        assertTrue(s.canStart(t.id()));
    }

    @Test
    void canStart_pendingDep_returnsFalse(@TempDir Path tmp) throws IOException {
        TaskStore s = store(tmp);
        Task dep = s.create("dep", "", List.of());
        Task t = s.create("child", "", List.of(dep.id()));
        assertFalse(s.canStart(t.id()));
    }

    @Test
    void canStart_inProgressDep_returnsFalse(@TempDir Path tmp) throws IOException {
        TaskStore s = store(tmp);
        Task dep = s.create("dep", "", List.of());
        s.save(new Task(dep.id(), dep.subject(), dep.description(), Task.Status.IN_PROGRESS, "x", dep.blockedBy()));
        Task t = s.create("child", "", List.of(dep.id()));
        assertFalse(s.canStart(t.id()));
    }

    @Test
    void canStart_missingDep_returnsFalse(@TempDir Path tmp) throws IOException {
        TaskStore s = store(tmp);
        Task t = s.create("child", "", List.of("task_9999_does_not_exist"));
        assertFalse(s.canStart(t.id()), "missing dep should be treated as blocked");
    }

    // -- claim --

    @Test
    void claim_pending_canStart_succeeds(@TempDir Path tmp) throws IOException {
        TaskStore s = store(tmp);
        Task t = s.create("solo", "", List.of());
        String msg = s.claim(t.id(), "alice");
        assertTrue(msg.startsWith("Claimed"), "msg should start with 'Claimed', was: " + msg);
        Task after = s.load(t.id());
        assertEquals(Task.Status.IN_PROGRESS, after.status());
        assertEquals("alice", after.owner());
    }

    @Test
    void claim_alreadyInProgress_returnsRejectionMessage(@TempDir Path tmp) throws IOException {
        TaskStore s = store(tmp);
        Task t = s.create("solo", "", List.of());
        s.claim(t.id(), "alice");
        String msg = s.claim(t.id(), "bob");
        assertTrue(msg.contains("in_progress"), "msg should mention in_progress, was: " + msg);
        assertTrue(msg.contains("cannot claim"), "msg should reject, was: " + msg);
        Task after = s.load(t.id());
        assertEquals("alice", after.owner(), "owner should NOT change on rejected claim");
    }

    @Test
    void claim_blocked_returnsMessageWithDeps(@TempDir Path tmp) throws IOException {
        TaskStore s = store(tmp);
        Task dep = s.create("dep", "", List.of());
        Task t = s.create("child", "", List.of(dep.id()));
        String msg = s.claim(t.id(), "alice");
        assertTrue(msg.contains("Blocked by"), "msg should mention Blocked, was: " + msg);
        assertTrue(msg.contains(dep.id()), "msg should list blocking dep id, was: " + msg);
        // Status should NOT have changed
        Task after = s.load(t.id());
        assertEquals(Task.Status.PENDING, after.status());
    }

    @Test
    void claim_completedTask_returnsRejectionMessage(@TempDir Path tmp) throws IOException {
        TaskStore s = store(tmp);
        Task t = s.create("solo", "", List.of());
        s.claim(t.id(), "alice");
        s.complete(t.id());
        String msg = s.claim(t.id(), "bob");
        assertTrue(msg.contains("completed"), "msg should mention completed, was: " + msg);
    }

    // -- complete --

    @Test
    void complete_inProgress_succeedsAndReportsUnblocked(@TempDir Path tmp) throws IOException {
        TaskStore s = store(tmp);
        Task schema = s.create("schema", "", List.of());
        Task tests = s.create("tests", "", List.of(schema.id()));
        s.claim(schema.id(), "alice");
        String msg = s.complete(schema.id());
        assertTrue(msg.startsWith("Completed"), "msg should start with 'Completed', was: " + msg);
        assertTrue(msg.contains("Unblocked"), "msg should report unblocked downstream, was: " + msg);
        assertTrue(msg.contains("tests"), "msg should list unblocked task subject, was: " + msg);

        Task after = s.load(schema.id());
        assertEquals(Task.Status.COMPLETED, after.status());
    }

    @Test
    void complete_pendingTask_returnsRejectionMessage(@TempDir Path tmp) throws IOException {
        TaskStore s = store(tmp);
        Task t = s.create("solo", "", List.of());
        String msg = s.complete(t.id());
        assertTrue(msg.contains("pending"), "msg should mention pending, was: " + msg);
        assertTrue(msg.contains("cannot complete"), "msg should reject, was: " + msg);
    }

    @Test
    void complete_completedTask_returnsRejectionMessage(@TempDir Path tmp) throws IOException {
        TaskStore s = store(tmp);
        Task t = s.create("solo", "", List.of());
        s.claim(t.id(), "alice");
        s.complete(t.id());
        String msg = s.complete(t.id());
        assertTrue(msg.contains("completed"), "msg should mention completed, was: " + msg);
    }

    @Test
    void complete_unblocksChainAfterMultipleDepsComplete(@TempDir Path tmp) throws IOException {
        TaskStore s = store(tmp);
        Task a = s.create("a", "", List.of());
        Task b = s.create("b", "", List.of(a.id()));
        Task c = s.create("c", "", List.of(b.id()));
        // After completing a -> b is unblocked
        s.claim(a.id(), "x");
        String msg1 = s.complete(a.id());
        assertTrue(msg1.contains("Unblocked"), "after a: should report b unblocked, was: " + msg1);
        assertTrue(msg1.contains("b"), "after a: should mention b, was: " + msg1);
        // After completing b -> c is unblocked
        s.claim(b.id(), "x");
        String msg2 = s.complete(b.id());
        assertTrue(msg2.contains("Unblocked"), "after b: should report c unblocked, was: " + msg2);
        assertTrue(msg2.contains("c"), "after b: should mention c, was: " + msg2);
        // c is still pending and locked until claimed
        Task cAfter = s.load(c.id());
        assertEquals(Task.Status.PENDING, cAfter.status());
    }
}
