package com.hb.cc.s15;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Pins behaviour of {@link PathSafety#safePath(Path, String)}.
 *
 * <p>These tests are retro-pinning regression tests: the implementation
 * already existed when they were written. Going forward we follow strict
 * TDD (write the failing test first).
 */
class PathSafetyTest {

    @Test
    void resolvesRelativePathInsideWorkdir(@TempDir Path tmp) {
        Path resolved = PathSafety.safePath(tmp, "sub/file.txt");
        assertTrue(resolved.startsWith(tmp.toAbsolutePath()),
                "resolved path should start with workdir, was: " + resolved);
        assertTrue(resolved.endsWith(Path.of("sub", "file.txt")),
                "resolved path should end with sub/file.txt, was: " + resolved);
    }

    @Test
    void rejectsParentTraversal(@TempDir Path tmp) {
        IllegalArgumentException e = assertThrows(IllegalArgumentException.class,
                () -> PathSafety.safePath(tmp, "../escape.txt"));
        assertTrue(e.getMessage().contains("escapes workspace"),
                "message was: " + e.getMessage());
    }

    @Test
    void rejectsAbsolutePathOutsideWorkdir(@TempDir Path tmp) {
        // /etc/passwd is guaranteed to not be a descendant of @TempDir
        assertThrows(IllegalArgumentException.class,
                () -> PathSafety.safePath(tmp, "/etc/passwd"));
    }

    @Test
    void acceptsAbsolutePathInsideWorkdir(@TempDir Path tmp) throws Exception {
        Path inner = tmp.resolve("inside.txt");
        Files.writeString(inner, "");
        Path resolved = PathSafety.safePath(tmp, inner.toString());
        assertEquals(inner.toAbsolutePath().normalize(), resolved);
    }
}
