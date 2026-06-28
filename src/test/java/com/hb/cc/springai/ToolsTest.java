package com.hb.cc.springai;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Pins the {@link Tools} for the Spring AI port.
 */
class ToolsTest {

    @Test
    void runBash_echo(@TempDir Path tmp) {
        String out = Tools.runBash(tmp, "echo hi");
        assertEquals("hi", out);
    }

    @Test
    void runRead_missingFile_returnsError(@TempDir Path tmp) {
        String out = Tools.runRead(tmp, "does-not-exist.txt", null);
        assertTrue(out.startsWith("Error:"), out);
    }

    @Test
    void runWrite_thenRead(@TempDir Path tmp) throws Exception {
        String file = "note.txt";
        Tools.runWrite(tmp, file, "hello world");
        String out = Tools.runRead(tmp, file, null);
        assertEquals("hello world", out);
    }

    @Test
    void runEdit_replacesText(@TempDir Path tmp) throws Exception {
        String file = "edit.txt";
        Tools.runWrite(tmp, file, "alpha beta gamma");
        Tools.runEdit(tmp, file, "beta", "BETA");
        String out = Tools.runRead(tmp, file, null);
        assertEquals("alpha BETA gamma", out);
    }

    @Test
    void runEdit_textNotFound_returnsError(@TempDir Path tmp) throws Exception {
        String file = "edit.txt";
        Tools.runWrite(tmp, file, "alpha beta");
        String out = Tools.runEdit(tmp, file, "gamma", "x");
        assertTrue(out.contains("text not found"), out);
    }

    @Test
    void runGlob_findsFiles(@TempDir Path tmp) throws Exception {
        Tools.runWrite(tmp, "a.txt", "x");
        Tools.runWrite(tmp, "sub/b.txt", "y");
        String out = Tools.runGlob(tmp, "*.txt");
        assertTrue(out.contains("a.txt"), out);
    }

    @Test
    void runGlob_noMatches(@TempDir Path tmp) {
        String out = Tools.runGlob(tmp, "**/*.nope");
        assertEquals("(no matches)", out);
    }

    @Test
    void specifications_returnsAllS20Tools() {
        List<org.springframework.ai.tool.definition.ToolDefinition> specs = Tools.specifications();
        assertEquals(9, specs.size());
        Map<String, org.springframework.ai.tool.definition.ToolDefinition> byName = new java.util.HashMap<>();
        for (var s : specs) byName.put(s.name(), s);
        assertNotNull(byName.get("bash"));
        assertNotNull(byName.get("read_file"));
        assertNotNull(byName.get("write_file"));
        assertNotNull(byName.get("edit_file"));
        assertNotNull(byName.get("glob"));
        assertNotNull(byName.get("compact"));
        assertNotNull(byName.get("todo_write"));
        assertNotNull(byName.get("load_skill"));
        assertNotNull(byName.get("task"));
    }
}
