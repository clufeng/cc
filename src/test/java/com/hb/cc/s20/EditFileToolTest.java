package com.hb.cc.s20;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Pins the {@code edit_file} tool — replace exact text in a file once.
 * Matches the Python teaching example.
 */
class EditFileToolTest {

    @Test
    void replacesExactTextOnce(@TempDir Path tmp) throws Exception {
        Path f = tmp.resolve("hello.txt");
        Files.writeString(f, "hello world\nhello world\n");
        Map<String, ToolHandler> h = Tools.handlers(tmp);
        String out = h.get("edit_file").execute(Map.of(
                "path", "hello.txt",
                "old_text", "hello world",
                "new_text", "hi there"));
        assertTrue(out.startsWith("Edited "), out);
        String content = Files.readString(f);
        assertEquals("hi there\nhello world\n", content);
    }

    @Test
    void textNotFound_returnsError(@TempDir Path tmp) throws Exception {
        Path f = tmp.resolve("a.txt");
        Files.writeString(f, "abc");
        Map<String, ToolHandler> h = Tools.handlers(tmp);
        String out = h.get("edit_file").execute(Map.of(
                "path", "a.txt",
                "old_text", "missing",
                "new_text", "X"));
        assertTrue(out.startsWith("Error:"), out);
        assertTrue(out.contains("text not found"), out);
    }

    @Test
    void pathOutsideWorkdir_returnsError(@TempDir Path tmp) {
        Map<String, ToolHandler> h = Tools.handlers(tmp);
        String out = h.get("edit_file").execute(Map.of(
                "path", "../escape.txt",
                "old_text", "x",
                "new_text", "y"));
        assertTrue(out.startsWith("Error:"), out);
    }
}
