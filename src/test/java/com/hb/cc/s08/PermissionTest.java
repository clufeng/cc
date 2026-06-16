package com.hb.cc.s08;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Pins behaviour of {@link Permission}'s three-gate pipeline.
 *
 * <p>Written first (RED). Production code is added only after these tests are
 * confirmed to fail to compile.
 */
class PermissionTest {

    private static Permission newPermission(Path workdir, String stdin) {
        return new Permission(
                workdir,
                new ByteArrayInputStream(stdin.getBytes()),
                new PrintStream(new ByteArrayOutputStream()));
    }

    // ---- Gate 1: Deny list -----------------------------------------------

    @Test
    void checkDenyList_blocks_rm_rf_root(@TempDir Path tmp) {
        Permission p = newPermission(tmp, "");
        Optional<String> reason = p.checkDenyList("rm -rf /");
        assertTrue(reason.isPresent(), "expected 'rm -rf /' to be denied");
        assertTrue(reason.get().contains("rm -rf /"));
    }

    @Test
    void checkDenyList_blocks_sudo(@TempDir Path tmp) {
        Permission p = newPermission(tmp, "");
        assertTrue(p.checkDenyList("sudo reboot").isPresent());
    }

    @Test
    void checkDenyList_allows_safe_command(@TempDir Path tmp) {
        Permission p = newPermission(tmp, "");
        assertTrue(p.checkDenyList("ls -la").isEmpty());
    }

    // ---- Gate 2: Rule match ----------------------------------------------

    @Test
    void checkRules_writingOutsideWorkspace_fires(@TempDir Path tmp) {
        Permission p = newPermission(tmp, "");
        Optional<String> reason = p.checkRules("write_file", Map.of("path", "/etc/passwd"));
        assertTrue(reason.isPresent(), "expected outside-workspace write to fire a rule");
        assertTrue(reason.get().toLowerCase().contains("workspace"));
    }

    @Test
    void checkRules_destructiveBashCommand_fires(@TempDir Path tmp) {
        Permission p = newPermission(tmp, "");
        assertTrue(p.checkRules("bash", Map.of("command", "rm -i foo.txt")).isPresent());
    }

    @Test
    void checkRules_safeWrite_doesNotFire(@TempDir Path tmp) {
        Permission p = newPermission(tmp, "");
        assertTrue(p.checkRules("write_file", Map.of("path", "inside/here.txt")).isEmpty());
    }

    // ---- Gate 3: User approval -------------------------------------------

    @Test
    void askUser_yesInput_returnsTrue(@TempDir Path tmp) {
        Permission p = newPermission(tmp, "y\n");
        assertTrue(p.askUser("bash", Map.of("command", "rm foo"), "destructive"));
    }

    @Test
    void askUser_noInput_returnsFalse(@TempDir Path tmp) {
        Permission p = newPermission(tmp, "n\n");
        assertFalse(p.askUser("bash", Map.of("command", "rm foo"), "destructive"));
    }

    // ---- Full pipeline ---------------------------------------------------

    @Test
    void fullPipeline_allowWhenAllGatesPass(@TempDir Path tmp) {
        Permission p = newPermission(tmp, "");
        assertEquals(Permission.Decision.ALLOW,
                p.check("read_file", Map.of("path", "hello.txt")));
    }

    @Test
    void fullPipeline_denyOnDenyList(@TempDir Path tmp) {
        Permission p = newPermission(tmp, "");
        assertEquals(Permission.Decision.DENY,
                p.check("bash", Map.of("command", "sudo apt update")));
    }

    @Test
    void fullPipeline_denyOnUserRejection(@TempDir Path tmp) {
        // Rule fires (rm in command), user says no → DENY
        Permission p = newPermission(tmp, "n\n");
        assertEquals(Permission.Decision.DENY,
                p.check("bash", Map.of("command", "rm -i foo.txt")));
    }

    // ---- Constructor default args (no stdin/stdout override) -------------

    @Test
    void defaultConstructor_succeeds(@TempDir Path tmp) {
        // Sanity: the no-arg stdin/stdout constructor is callable
        Permission p = new Permission(tmp);
        assertEquals(Permission.Decision.ALLOW,
                p.check("read_file", Map.of("path", "x.txt")));
    }

    @Test
    void rulesList_isExposed(@TempDir Path tmp) {
        Permission p = new Permission(tmp);
        // Public surface check — the class exposes its rules for inspection.
        List<?> rules = p.rules();
        assertEquals(2, rules.size());
    }
}
