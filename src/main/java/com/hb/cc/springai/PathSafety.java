package com.hb.cc.springai;

import java.nio.file.Path;

/**
 * Path safety helper — equivalent to the Python {@code safe_path}.
 *
 * <p>Resolves a user-supplied relative path against the working directory and
 * refuses anything that escapes the workspace (e.g. {@code ../../etc/passwd}).
 */
public final class PathSafety {

    private PathSafety() {}

    public static Path safePath(Path workdir, String input) {
        Path resolved = workdir.resolve(input).normalize().toAbsolutePath();
        if (!resolved.startsWith(workdir.toAbsolutePath())) {
            throw new IllegalArgumentException("Path escapes workspace: " + input);
        }
        return resolved;
    }
}
