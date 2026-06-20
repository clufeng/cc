package com.hb.cc.s20;

import org.junit.jupiter.api.Test;

import java.util.HashMap;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;


/**
 * Pins {@link BackgroundTasks#shouldRunBackground(String, Map)} and
 * {@link BackgroundTasks#isSlowOperation(String, Map)} behavior.
 */
class ShouldRunBackgroundTest {

    private static Map<String, Object> args(Object... kv) {
        Map<String, Object> m = new HashMap<>();
        for (int i = 0; i + 1 < kv.length; i += 2) {
            m.put((String) kv[i], kv[i + 1]);
        }
        return m;
    }

    // -- shouldRunBackground: explicit request wins --

    @Test
    void explicitRunInBackgroundTrue_returnsTrue() {
        assertTrue(BackgroundTasks.shouldRunBackground("bash",
                args("command", "echo hi", "run_in_background", true)));
    }

    @Test
    void explicitRunInBackgroundFalse_evaluatesHeuristic() {
        // run_in_background=false means "don't background even if heuristic matches"
        assertFalse(BackgroundTasks.shouldRunBackground("bash",
                args("command", "npm install", "run_in_background", false)));
    }

    @Test
    void explicitRunInBackgroundNull_evaluatesHeuristic() {
        assertTrue(BackgroundTasks.shouldRunBackground("bash",
                args("command", "npm install")));
    }

    // -- shouldRunBackground: non-bash never backgrounds --

    @Test
    void nonBashTool_neverBackground() {
        assertFalse(BackgroundTasks.shouldRunBackground("read_file", args()));
        assertFalse(BackgroundTasks.shouldRunBackground("write_file", args()));
        assertFalse(BackgroundTasks.shouldRunBackground("create_task", args()));
        assertFalse(BackgroundTasks.shouldRunBackground("claim_task", args()));
    }

    @Test
    void nonBashTool_evenWithSlowKeywords_neverBackground() {
        // even with "install" in command, read_file is never background
        assertFalse(BackgroundTasks.shouldRunBackground("read_file",
                args("path", "install.txt")));
    }

    @Test
    void nonBashTool_evenWithExplicitRunInBackgroundTrue_neverBackground() {
        // The bash tool is the only one with a run_in_background param.
        // If a model hallucinates the param on a non-bash tool, ignore it.
        assertFalse(BackgroundTasks.shouldRunBackground("read_file",
                args("path", "x.txt", "run_in_background", true)));
        assertFalse(BackgroundTasks.shouldRunBackground("write_file",
                args("path", "x.txt", "content", "y", "run_in_background", true)));
        assertFalse(BackgroundTasks.shouldRunBackground("create_task",
                args("subject", "x", "run_in_background", true)));
    }

    // -- shouldRunBackground: bash + slow keyword -> background --

    @Test
    void bashWithInstallKeyword_returnsTrue() {
        assertTrue(BackgroundTasks.shouldRunBackground("bash", args("command", "pip install requests")));
        assertTrue(BackgroundTasks.shouldRunBackground("bash", args("command", "npm install")));
    }

    @Test
    void bashWithBuildKeyword_returnsTrue() {
        assertTrue(BackgroundTasks.shouldRunBackground("bash", args("command", "cargo build")));
        assertTrue(BackgroundTasks.shouldRunBackground("bash", args("command", "docker build .")));
    }

    @Test
    void bashWithTestKeyword_returnsTrue() {
        assertTrue(BackgroundTasks.shouldRunBackground("bash", args("command", "pytest")));
        assertTrue(BackgroundTasks.shouldRunBackground("bash", args("command", "make test")));
    }

    @Test
    void bashWithDeployKeyword_returnsTrue() {
        assertTrue(BackgroundTasks.shouldRunBackground("bash", args("command", "deploy.sh prod")));
    }

    @Test
    void bashWithCompileKeyword_returnsTrue() {
        assertTrue(BackgroundTasks.shouldRunBackground("bash", args("command", "mvn compile")));
    }

    // -- shouldRunBackground: bash without slow keyword -> sync --

    @Test
    void bashWithNoSlowKeyword_returnsFalse() {
        assertFalse(BackgroundTasks.shouldRunBackground("bash", args("command", "ls -la")));
        assertFalse(BackgroundTasks.shouldRunBackground("bash", args("command", "cat README.md")));
        assertFalse(BackgroundTasks.shouldRunBackground("bash", args("command", "echo hi")));
        assertFalse(BackgroundTasks.shouldRunBackground("bash", args("command", "git status")));
    }

    @Test
    void bashCaseInsensitive() {
        assertTrue(BackgroundTasks.shouldRunBackground("bash", args("command", "PIP INSTALL")));
        assertTrue(BackgroundTasks.shouldRunBackground("bash", args("command", "NPM Install")));
    }

    @Test
    void bashEmptyCommand_returnsFalse() {
        assertFalse(BackgroundTasks.shouldRunBackground("bash", args("command", "")));
        assertFalse(BackgroundTasks.shouldRunBackground("bash", args()));
    }

    // -- isSlowOperation: matches the heuristic half of shouldRunBackground --

    @Test
    void isSlowOperation_matchesHeuristic() {
        assertTrue(BackgroundTasks.isSlowOperation("bash", args("command", "npm install")));
        assertFalse(BackgroundTasks.isSlowOperation("bash", args("command", "ls")));
        assertFalse(BackgroundTasks.isSlowOperation("read_file", args()));
    }

    @Test
    void isSlowOperation_doesNotConsiderExplicitFlag() {
        // isSlowOperation is just the heuristic, not the policy
        assertFalse(BackgroundTasks.isSlowOperation("bash",
                args("command", "ls", "run_in_background", true)));
    }
}
