package com.hb.cc.s15;

import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;


/**
 * Pins the {@link Task} record's compact-constructor invariants.
 */
class TaskTest {

    @Test
    void id_required() {
        assertThrows(IllegalArgumentException.class,
                () -> new Task(null, "subj", "", Task.Status.PENDING, null, List.of()));
        assertThrows(IllegalArgumentException.class,
                () -> new Task("", "subj", "", Task.Status.PENDING, null, List.of()));
        assertThrows(IllegalArgumentException.class,
                () -> new Task("   ", "subj", "", Task.Status.PENDING, null, List.of()));
    }

    @Test
    void subject_required() {
        assertThrows(IllegalArgumentException.class,
                () -> new Task("task_1", null, "", Task.Status.PENDING, null, List.of()));
    }

    @Test
    void defaults_nullStatusToPending() {
        Task t = new Task("task_1", "subj", "desc", null, null, List.of());
        assertEquals(Task.Status.PENDING, t.status());
    }

    @Test
    void defaults_nullBlockedByToEmpty() {
        Task t = new Task("task_1", "subj", "desc", Task.Status.PENDING, null, null);
        assertEquals(List.of(), t.blockedBy());
    }

    @Test
    void blankOwner_normalizedToNull() {
        Task t = new Task("task_1", "subj", "desc", Task.Status.PENDING, "  ", List.of());
        assertNull(t.owner());
    }

    @Test
    void blockedBy_isImmutableCopy() {
        List<String> input = new ArrayList<>();
        input.add("dep_a");
        Task t = new Task("task_1", "subj", "desc", Task.Status.PENDING, null, input);
        // Mutating the input list should NOT affect the Task
        input.add("dep_b");
        assertEquals(List.of("dep_a"), t.blockedBy());
        // The Task's list should be unmodifiable
        assertThrows(UnsupportedOperationException.class, () -> t.blockedBy().add("dep_c"));
    }

    @Test
    void statusEnum_hasThreeValues() {
        assertEquals(3, Task.Status.values().length);
        assertSame(Task.Status.PENDING, Task.Status.valueOf("PENDING"));
        assertSame(Task.Status.IN_PROGRESS, Task.Status.valueOf("IN_PROGRESS"));
        assertSame(Task.Status.COMPLETED, Task.Status.valueOf("COMPLETED"));
    }

    @Test
    void recordAccessors() {
        List<String> input = List.of("dep_a", "dep_b");
        Task t = new Task("task_1", "subj", "desc", Task.Status.IN_PROGRESS, "alice", input);
        assertEquals("task_1", t.id());
        assertEquals("subj", t.subject());
        assertEquals("desc", t.description());
        assertEquals(Task.Status.IN_PROGRESS, t.status());
        assertEquals("alice", t.owner());
        assertEquals(List.of("dep_a", "dep_b"), t.blockedBy());
        assertTrue(t.toString().contains("task_1"));
    }
}
