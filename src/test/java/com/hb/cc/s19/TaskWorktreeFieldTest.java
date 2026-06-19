package com.hb.cc.s19;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Pins the {@link Task#worktree()} field and the
 * {@link TaskStore#bindTaskToWorktree}/{@link TaskStore#clearWorktree}
 * methods.
 *
 * <p>Carried over from s17, but with a new field on the record and
 * two new persistence helpers. {@link TaskStore#create} keeps
 * {@code worktree = null} for backwards compatibility.
 */
class TaskWorktreeFieldTest {

    private TaskStore store(Path tmp) throws IOException {
        return new TaskStore(tmp);
    }

    @Test
    void create_task_worktreeIsNullByDefault(@TempDir Path tmp)
            throws IOException {
        TaskStore s = store(tmp);
        Task t = s.create("solo", "", List.of());
        assertNull(t.worktree(),
                "worktree should be null on freshly created tasks");
    }

    @Test
    void bindTaskToWorktree_setsFieldOnTaskAndPersists(@TempDir Path tmp)
            throws IOException {
        TaskStore s = store(tmp);
        Task t = s.create("auth", "", List.of());
        s.bindTaskToWorktree(t.id(), "auth-wt");
        Task reloaded = s.load(t.id());
        assertEquals("auth-wt", reloaded.worktree());
    }

    @Test
    void bindTaskToWorktree_doesNotChangeStatus(@TempDir Path tmp)
            throws IOException {
        TaskStore s = store(tmp);
        Task t = s.create("auth", "", List.of());
        s.bindTaskToWorktree(t.id(), "auth-wt");
        Task reloaded = s.load(t.id());
        assertEquals(Task.Status.PENDING, reloaded.status(),
                "binding a worktree must NOT advance status to in_progress");
    }

    @Test
    void clearWorktree_setsFieldToNull(@TempDir Path tmp)
            throws IOException {
        TaskStore s = store(tmp);
        Task t = s.create("auth", "", List.of());
        s.bindTaskToWorktree(t.id(), "auth-wt");
        s.clearWorktree(t.id());
        Task reloaded = s.load(t.id());
        assertNull(reloaded.worktree());
    }

    @Test
    void list_includesWorktreeField(@TempDir Path tmp) throws IOException {
        TaskStore s = store(tmp);
        Task t = s.create("auth", "", List.of());
        s.bindTaskToWorktree(t.id(), "auth-wt");
        List<Task> all = s.list();
        Task found = all.stream().filter(x -> x.id().equals(t.id()))
                .findFirst().orElse(null);
        assertNotNull(found);
        assertEquals("auth-wt", found.worktree());
    }

    @Test
    void scanUnclaimed_includesWorktreeBoundTasks(@TempDir Path tmp)
            throws IOException {
        // A worktree-bound PENDING task is still auto-claimable.
        TaskStore s = store(tmp);
        Task t = s.create("auth", "", List.of());
        s.bindTaskToWorktree(t.id(), "auth-wt");
        List<Task> unclaimed = s.scanUnclaimed();
        assertTrue(unclaimed.stream().anyMatch(x -> x.id().equals(t.id())),
                "worktree-bound task should still be auto-claimable");
    }
}
