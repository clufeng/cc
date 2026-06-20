package com.hb.cc.s20;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Pins {@link TaskStore#scanUnclaimed()} — the helper that
 * {@link AutonomousAgent#idlePoll} uses to find tasks for auto-claim.
 *
 * <p>A task is "unclaimed" iff:
 * <ol>
 *   <li>{@code status == PENDING}</li>
 *   <li>{@code owner == null}</li>
 *   <li>all {@code blockedBy} deps are {@code COMPLETED}</li>
 * </ol>
 *
 * <p>Returns tasks in file-name order (matches Python's
 * {@code sorted(TASKS_DIR.glob(...))}).
 */
class TaskStoreScanUnclaimedTest {

    private TaskStore store(Path tmp) throws IOException {
        return new TaskStore(tmp);
    }

    @Test
    void scanUnclaimed_emptyStore_returnsEmpty(@TempDir Path tmp)
            throws IOException {
        TaskStore s = store(tmp);
        assertEquals(0, s.scanUnclaimed().size());
    }

    @Test
    void scanUnclaimed_pendingUnownedNoDeps_returnsTask(@TempDir Path tmp)
            throws IOException {
        TaskStore s = store(tmp);
        Task t = s.create("solo", "", List.of());
        List<Task> result = s.scanUnclaimed();
        assertEquals(1, result.size());
        assertEquals(t.id(), result.get(0).id());
    }

    @Test
    void scanUnclaimed_inProgressTask_returnsEmpty(@TempDir Path tmp)
            throws IOException {
        TaskStore s = store(tmp);
        Task t = s.create("solo", "", List.of());
        s.claim(t.id(), "alice");
        assertEquals(0, s.scanUnclaimed().size(),
                "claimed tasks (status=in_progress) should NOT be returned");
    }

    @Test
    void scanUnclaimed_completedTask_returnsEmpty(@TempDir Path tmp)
            throws IOException {
        TaskStore s = store(tmp);
        Task t = s.create("solo", "", List.of());
        s.claim(t.id(), "alice");
        s.complete(t.id());
        assertEquals(0, s.scanUnclaimed().size(),
                "completed tasks should NOT be returned");
    }

    @Test
    void scanUnclaimed_taskOwnedButPending_returnsEmpty(@TempDir Path tmp)
            throws IOException, InterruptedException {
        // Edge case: owner set but status still PENDING (race window).
        TaskStore s = store(tmp);
        Task t = s.create("race", "", List.of());
        // Manually save with owner set but status still PENDING.
        s.save(new Task(t.id(), t.subject(), t.description(),
                Task.Status.PENDING, "alice", t.blockedBy()));
        assertEquals(0, s.scanUnclaimed().size(),
                "a task with owner set (even if PENDING) should NOT be auto-claimed");
    }

    @Test
    void scanUnclaimed_taskWithIncompleteDep_returnsEmpty(@TempDir Path tmp)
            throws IOException {
        TaskStore s = store(tmp);
        Task dep = s.create("dep", "", List.of());
        // Claim dep with another owner so it's not auto-claimable;
        // only the blocked child remains.
        s.claim(dep.id(), "bob");
        s.create("child", "blocked", List.of(dep.id()));
        assertEquals(0, s.scanUnclaimed().size(),
                "child should be blocked until dep completes");
    }

    @Test
    void scanUnclaimed_taskWithCompletedDep_returnsTask(@TempDir Path tmp)
            throws IOException {
        TaskStore s = store(tmp);
        Task dep = s.create("dep", "", List.of());
        s.claim(dep.id(), "alice");
        s.complete(dep.id());
        Task child = s.create("child", "", List.of(dep.id()));
        List<Task> result = s.scanUnclaimed();
        assertEquals(1, result.size());
        assertEquals(child.id(), result.get(0).id());
    }

    @Test
    void scanUnclaimed_multiple_returnsInFileNameOrder(@TempDir Path tmp)
            throws IOException, InterruptedException {
        TaskStore s = store(tmp);
        Task a = s.create("a", "", List.of());
        Thread.sleep(2);
        Task b = s.create("b", "", List.of());
        Thread.sleep(2);
        Task c = s.create("c", "", List.of());

        List<Task> result = s.scanUnclaimed();
        assertEquals(3, result.size());
        // Lexical order matches creation order (task_<ts>_<rand>)
        assertTrue(result.get(0).id().compareTo(result.get(1).id()) < 0);
        assertTrue(result.get(1).id().compareTo(result.get(2).id()) < 0);
        assertEquals(a.id(), result.get(0).id());
        assertEquals(b.id(), result.get(1).id());
        assertEquals(c.id(), result.get(2).id());
    }

    @Test
    void scanUnclaimed_mixedStatusesAndDeps_returnsOnlyAvailable(
            @TempDir Path tmp) throws IOException {
        TaskStore s = store(tmp);

        // 1) pending + unowned + no deps → available
        Task solo = s.create("solo", "", List.of());

        // 2) pending + unowned + dep pending → blocked
        Task dep = s.create("dep", "", List.of());
        // Claim dep with another owner so it doesn't pollute the result.
        s.claim(dep.id(), "x");
        s.create("child-blocked", "", List.of(dep.id()));

        // 3) pending + dep completed → available
        Task completed = s.create("completed", "", List.of());
        s.claim(completed.id(), "x");
        s.complete(completed.id());
        Task after = s.create("after", "", List.of(completed.id()));

        // 4) in_progress + dep completed → not available (already claimed)
        Task claimed = s.create("claimed", "", List.of(completed.id()));
        s.claim(claimed.id(), "y");

        List<Task> result = s.scanUnclaimed();
        // Should be exactly {solo, after}
        assertEquals(2, result.size());
        assertTrue(result.stream().anyMatch(t -> t.id().equals(solo.id())));
        assertTrue(result.stream().anyMatch(t -> t.id().equals(after.id())));
    }
}
