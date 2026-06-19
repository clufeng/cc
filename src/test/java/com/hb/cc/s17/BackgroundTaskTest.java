package com.hb.cc.s17;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;


/**
 * Pins the {@link BackgroundTask} state machine.
 */
class BackgroundTaskTest {

    @Test
    void initialStatus_running() {
        BackgroundTask t = new BackgroundTask("tu-1", "echo hi");
        assertEquals(BackgroundTask.Status.RUNNING, t.status());
    }

    @Test
    void markCompleted_setsStatusToCompleted() {
        BackgroundTask t = new BackgroundTask("tu-1", "echo hi");
        t.markCompleted();
        assertEquals(BackgroundTask.Status.COMPLETED, t.status());
    }

    @Test
    void accessors_returnConstructorArgs() {
        BackgroundTask t = new BackgroundTask("tu-42", "npm install");
        assertEquals("tu-42", t.toolUseId());
        assertEquals("npm install", t.command());
        assertSame(BackgroundTask.Status.RUNNING, t.status());
    }

    @Test
    void statusEnum_hasTwoValues() {
        assertEquals(2, BackgroundTask.Status.values().length);
        assertSame(BackgroundTask.Status.RUNNING, BackgroundTask.Status.valueOf("RUNNING"));
        assertSame(BackgroundTask.Status.COMPLETED, BackgroundTask.Status.valueOf("COMPLETED"));
    }
}
