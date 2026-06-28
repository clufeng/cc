package com.hb.cc.springai;

import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Pins the {@link BackgroundTasks} for the Spring AI port.
 */
class BackgroundTasksTest {

    @Test
    void start_runsHandler_collectsResult() throws Exception {
        BackgroundTasks bg = new BackgroundTasks();
        AtomicInteger ran = new AtomicInteger();
        ToolHandler h = args -> {
            ran.incrementAndGet();
            return "ok";
        };
        String bgId = bg.start("tool_1", "echo hi", h, Map.of());
        // wait for the worker to finish
        long deadline = System.currentTimeMillis() + 5_000;
        while (System.currentTimeMillis() < deadline) {
            List<String> n = bg.collectCompleted();
            if (!n.isEmpty()) {
                assertEquals(1, n.size());
                assertTrue(n.get(0).contains("completed"));
                assertEquals(1, ran.get());
                return;
            }
            Thread.sleep(20);
        }
        throw new AssertionError("Background task did not complete in time");
    }

    @Test
    void shouldRunBackground_explicitFlagTrueOnBash() {
        assertTrue(BackgroundTasks.shouldRunBackground("bash",
                Map.of("command", "ls", "run_in_background", Boolean.TRUE)));
    }

    @Test
    void shouldRunBackground_explicitFlagFalseOverridesHeuristic() {
        // "npm install" would normally match the slow heuristic, but the
        // explicit run_in_background=false overrides.
        assertEquals(false, BackgroundTasks.shouldRunBackground("bash",
                Map.of("command", "npm install", "run_in_background", Boolean.FALSE)));
    }

    @Test
    void shouldRunBackground_heuristicMatchesSlowCommands() {
        assertTrue(BackgroundTasks.shouldRunBackground("bash",
                Map.of("command", "npm install foo")));
        assertTrue(BackgroundTasks.shouldRunBackground("bash",
                Map.of("command", "make build")));
    }

    @Test
    void shouldRunBackground_nonBashTool_neverBackground() {
        assertEquals(false, BackgroundTasks.shouldRunBackground("read_file",
                Map.of("path", "x")));
    }
}
