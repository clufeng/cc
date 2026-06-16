package com.hb.cc.s08;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Pins behaviour of every {@link Tools} run* method.
 *
 * <p>These are retro-pinning regression tests against existing code.
 * They will pass on first run; surefire's pass-count is the GREEN signal.
 */
class ToolsTest {

    // ---- runRead ----------------------------------------------------------

    @Test
    void readsFullFile(@TempDir Path tmp) throws Exception {
        Files.writeString(tmp.resolve("a.txt"), "line1\nline2\nline3");
        String out = Tools.runRead(tmp, "a.txt", null);
        assertEquals("line1\nline2\nline3", out);
    }

    @Test
    void readsWithLineLimitAppendsCount(@TempDir Path tmp) throws Exception {
        Files.writeString(tmp.resolve("a.txt"), "1\n2\n3\n4\n5");
        String out = Tools.runRead(tmp, "a.txt", 2);
        assertEquals("1\n2\n... (3 more lines)", out);
    }

    @Test
    void readMissingFileReturnsErrorString(@TempDir Path tmp) {
        String out = Tools.runRead(tmp, "nope.txt", null);
        assertTrue(out.startsWith("Error:"), "expected Error: prefix, was: " + out);
    }

    // ---- runWrite ---------------------------------------------------------

    @Test
    void writeCreatesParentDirsAndReportsBytes(@TempDir Path tmp) throws Exception {
        String result = Tools.runWrite(tmp, "deep/path/x.txt", "héllo");
        byte[] expected = "héllo".getBytes(StandardCharsets.UTF_8);
        assertEquals("Wrote " + expected.length + " bytes to deep/path/x.txt", result);
        assertArrayEquals(expected, Files.readAllBytes(tmp.resolve("deep/path/x.txt")));
    }

    @Test
    void writeRejectsEscapingPath(@TempDir Path tmp) {
        String result = Tools.runWrite(tmp, "../escape.txt", "data");
        assertTrue(result.startsWith("Error:"), "expected Error: prefix, was: " + result);
    }

    // ---- runEdit ----------------------------------------------------------

    @Test
    void editReplacesFirstOccurrenceOnly(@TempDir Path tmp) throws Exception {
        Path f = tmp.resolve("a.txt");
        Files.writeString(f, "foo bar foo");
        String result = Tools.runEdit(tmp, "a.txt", "foo", "baz");
        assertEquals("Edited a.txt", result);
        assertEquals("baz bar foo", Files.readString(f));
    }

    @Test
    void editMissingTextReturnsError(@TempDir Path tmp) throws Exception {
        Files.writeString(tmp.resolve("a.txt"), "hello");
        String result = Tools.runEdit(tmp, "a.txt", "world", "x");
        assertTrue(result.startsWith("Error: text not found"),
                "expected 'Error: text not found' prefix, was: " + result);
    }

    // ---- runGlob ----------------------------------------------------------

    @Test
    void globFindsTopLevelMatches(@TempDir Path tmp) throws Exception {
        Files.writeString(tmp.resolve("a.java"), "");
        Files.writeString(tmp.resolve("b.java"), "");
        Files.writeString(tmp.resolve("c.md"), "");
        String out = Tools.runGlob(tmp, "*.java");
        assertEquals("a.java\nb.java", out);
    }

    @Test
    void globRecursiveDoubleStar(@TempDir Path tmp) throws Exception {
        Files.createDirectories(tmp.resolve("src/main"));
        Files.writeString(tmp.resolve("src/main/A.java"), "");
        Files.writeString(tmp.resolve("src/main/B.kt"), "");
        String out = Tools.runGlob(tmp, "**/*.java");
        assertTrue(out.contains("src/main/A.java"), "expected match for src/main/A.java, was: " + out);
    }

    @Test
    void globNoMatchesReturnsSentinel(@TempDir Path tmp) {
        assertEquals("(no matches)", Tools.runGlob(tmp, "*.nope"));
    }

    // ---- runBash ----------------------------------------------------------

    @Test
    void bashEchoReturnsTrimmedOutput(@TempDir Path tmp) {
        String out = Tools.runBash(tmp, "echo hi");
        assertEquals("hi", out);
    }

    @Test
    void bashEmptyOutputReturnsSentinel(@TempDir Path tmp) {
        assertEquals("(no output)", Tools.runBash(tmp, "true"));
    }

    @Test
    void bashBlocksDangerousCommand(@TempDir Path tmp) {
        assertEquals("Error: Dangerous command blocked",
                Tools.runBash(tmp, "rm -rf /"));
    }

    @Test
    void bashRunsInsideWorkdir(@TempDir Path tmp) throws Exception {
        Files.writeString(tmp.resolve("hello.txt"), "x");
        String out = Tools.runBash(tmp, "ls");
        assertTrue(out.contains("hello.txt"), "expected ls to show hello.txt, was: " + out);
    }

    // ---- runTodoWrite -----------------------------------------------------

    @Test
    void runTodoWrite_updatesStateAndReportsCount() {
        TodoState state = new TodoState();
        Object raw = List.of(
                Map.of("content", "first", "status", "in_progress"),
                Map.of("content", "second", "status", "pending"));
        String out = Tools.runTodoWrite(state, raw);
        assertEquals("Updated 2 tasks", out);
        assertEquals(2, state.current().size());
        assertEquals("first", state.current().get(0).content());
    }

    @Test
    void runTodoWrite_invalidTodosReturnsError() {
        TodoState state = new TodoState();
        // Not a list
        String out1 = Tools.runTodoWrite(state, "not a list");
        assertTrue(out1.startsWith("Error:"), "expected Error: prefix, was: " + out1);
        // State must NOT have been mutated
        assertTrue(state.current().isEmpty());

        // List of non-maps
        String out2 = Tools.runTodoWrite(state, List.of("a", "b"));
        assertTrue(out2.startsWith("Error:"), "expected Error: prefix, was: " + out2);
    }

    // ---- runLoadSkill -----------------------------------------------------

    @Test
    void runLoadSkill_returnsContentForExistingSkill(@TempDir Path tmp) throws Exception {
        // Build a real skills/ dir on the fly
        Path skills = tmp.resolve("skills");
        Files.createDirectories(skills.resolve("test-skill"));
        Files.writeString(skills.resolve("test-skill/SKILL.md"),
                "---\nname: test-skill\ndescription: a test\n---\nthe body");
        SkillRegistry registry = new SkillRegistry(skills);

        String out = Tools.runLoadSkill(registry, "test-skill");
        assertTrue(out.contains("the body"), "expected to find 'the body' in content, was: " + out);
        assertTrue(out.contains("name: test-skill"), "expected frontmatter in content, was: " + out);
    }

    @Test
    void runLoadSkill_missingSkillReturnsSentinel(@TempDir Path tmp) {
        SkillRegistry registry = new SkillRegistry(tmp);
        assertEquals("Skill not found: ghost", Tools.runLoadSkill(registry, "ghost"));
    }
}
