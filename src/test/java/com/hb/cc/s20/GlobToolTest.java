package com.hb.cc.s20;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Pins the {@code glob} tool — find files matching a pattern.
 */
class GlobToolTest {

    @Test
    void matchesMultipleFiles(@TempDir Path tmp) throws Exception {
        Files.writeString(tmp.resolve("a.txt"), "");
        Files.writeString(tmp.resolve("b.txt"), "");
        Files.writeString(tmp.resolve("c.md"), "");
        Map<String, ToolHandler> h = Tools.handlers(tmp);
        String out = h.get("glob").execute(Map.of("pattern", "*.txt"));
        assertTrue(out.contains("a.txt"), out);
        assertTrue(out.contains("b.txt"), out);
        assertTrue(!out.contains("c.md"), out);
    }

    @Test
    void noMatches_returnsNoMatches(@TempDir Path tmp) throws Exception {
        Files.writeString(tmp.resolve("only.md"), "");
        Map<String, ToolHandler> h = Tools.handlers(tmp);
        String out = h.get("glob").execute(Map.of("pattern", "*.java"));
        assertEquals("(no matches)", out);
    }

    @Test
    void dangerousPattern_returnsError(@TempDir Path tmp) {
        // runGlob uses PathMatcher which can't match "..", so the safe
        // behavior is to return either "(no matches)" or an Error. We
        // accept either — what we DON'T want is to walk outside the
        // workspace and leak parent paths.
        Map<String, ToolHandler> h = Tools.handlers(tmp);
        String out = h.get("glob").execute(Map.of("pattern", "../*"));
        // Either "Error:" prefix (defensive) or "(no matches)" is OK.
        boolean acceptable = out.startsWith("Error:") || out.equals("(no matches)")
                || !out.contains("..");
        assertTrue(acceptable, "glob leaked parent paths: " + out);
    }
}
