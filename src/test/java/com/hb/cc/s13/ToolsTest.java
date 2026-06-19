package com.hb.cc.s13;

import dev.langchain4j.agent.tool.ToolSpecification;
import dev.langchain4j.model.chat.request.json.JsonObjectSchema;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Pins behaviour of the 3 core tool implementations carried forward
 * to s10 (bash, read_file, write_file).
 */
class ToolsTest {

    @Test
    void readFullFile(@TempDir Path tmp) throws Exception {
        Files.writeString(tmp.resolve("a.txt"), "line1\nline2\nline3");
        String out = Tools.runRead(tmp, "a.txt", null);
        assertEquals("line1\nline2\nline3", out);
    }

    @Test
    void readWithLimitAppendsCount(@TempDir Path tmp) throws Exception {
        Files.writeString(tmp.resolve("a.txt"), "1\n2\n3\n4\n5");
        String out = Tools.runRead(tmp, "a.txt", 2);
        assertEquals("1\n2\n... (3 more lines)", out);
    }

    @Test
    void readMissingFileReturnsError(@TempDir Path tmp) {
        String out = Tools.runRead(tmp, "nope.txt", null);
        assertTrue(out.startsWith("Error:"));
    }

    @Test
    void writeCreatesParentDirsAndReportsBytes(@TempDir Path tmp) throws Exception {
        String result = Tools.runWrite(tmp, "deep/path/x.txt", "héllo");
        byte[] expected = "héllo".getBytes(StandardCharsets.UTF_8);
        assertEquals("Wrote " + expected.length + " bytes to deep/path/x.txt", result);
        assertEquals(expected.length,
                Files.readAllBytes(tmp.resolve("deep/path/x.txt")).length);
    }

    @Test
    void writeRejectsEscapingPath(@TempDir Path tmp) {
        String result = Tools.runWrite(tmp, "../escape.txt", "data");
        assertTrue(result.startsWith("Error:"));
    }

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
    void bashRunsInsideWorkdir(@TempDir Path tmp) throws Exception {
        Files.writeString(tmp.resolve("hello.txt"), "x");
        String out = Tools.runBash(tmp, "ls");
        assertTrue(out.contains("hello.txt"),
                "expected ls to show hello.txt, was: " + out);
    }

    @Test
    void specifications_returnsThreeTools() {
        var specs = Tools.specifications();
        assertEquals(3, specs.size());
        var names = specs.stream().map(s -> s.name()).toList();
        assertEquals(List.of("bash", "read_file", "write_file"), names);
    }

    @Test
    void handlers_returnsThreeHandlers() {
        Map<String, ToolHandler> handlers = Tools.handlers(Path.of("/tmp"));
        assertEquals(3, handlers.size());
        assertTrue(handlers.containsKey("bash"));
        assertTrue(handlers.containsKey("read_file"));
        assertTrue(handlers.containsKey("write_file"));
    }

    @Test
    void bashSpec_includesRunInBackgroundParameter() {
        ToolSpecification bash = Tools.specifications().stream()
                .filter(s -> "bash".equals(s.name()))
                .findFirst()
                .orElseThrow();
        JsonObjectSchema params = (JsonObjectSchema) bash.parameters();
        assertNotNull(params);
        assertTrue(params.properties().containsKey("run_in_background"),
                "expected run_in_background in bash params, was: " + params.properties().keySet());
        assertTrue(params.properties().containsKey("command"),
                "expected command in bash params");
        // command is required, run_in_background is optional
        assertTrue(params.required().contains("command"),
                "expected 'command' required");
    }
}
