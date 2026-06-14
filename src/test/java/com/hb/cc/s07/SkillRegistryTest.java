package com.hb.cc.s07;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Pins behaviour of {@link SkillRegistry}: directory scan, frontmatter
 * parsing, catalog rendering, lookup.
 */
class SkillRegistryTest {

    private static void writeSkill(Path dir, String name, String frontmatter, String body) throws IOException {
        Path sub = dir.resolve(name);
        Files.createDirectories(sub);
        String content;
        if (frontmatter == null || frontmatter.isBlank()) {
            content = body == null ? "" : body;
        } else {
            content = "---\n" + frontmatter + "\n---\n" + (body == null ? "" : body);
        }
        Files.writeString(sub.resolve("SKILL.md"), content);
    }

    // ---- scan -------------------------------------------------------------

    @Test
    void scan_loadsAllSkillsInDirectory(@TempDir Path tmp) throws Exception {
        writeSkill(tmp, "alpha", "name: alpha\ndescription: first skill", "alpha body");
        writeSkill(tmp, "beta",  "name: beta\ndescription: second skill", "beta body");

        SkillRegistry reg = new SkillRegistry(tmp);
        assertEquals(2, reg.size());
        assertEquals(List.of("alpha", "beta"),
                reg.all().stream().map(Skill::name).sorted().toList());
    }

    @Test
    void scan_parsesNameAndDescriptionFromFrontmatter(@TempDir Path tmp) throws Exception {
        writeSkill(tmp, "cr", "name: code-review\ndescription: Use this when reviewing code",
                "step 1: read the code\nstep 2: identify issues");

        SkillRegistry reg = new SkillRegistry(tmp);
        Skill cr = reg.get("code-review");
        assertNotNull(cr);
        assertEquals("code-review", cr.name());
        assertEquals("Use this when reviewing code", cr.description());
        assertTrue(cr.content().contains("step 1"));
    }

    @Test
    void scan_fallsBackToDirectoryNameWhenFrontmatterHasNoName(@TempDir Path tmp) throws Exception {
        writeSkill(tmp, "fallback-name",
                "description: dir-name is the fallback",
                "body");

        SkillRegistry reg = new SkillRegistry(tmp);
        Skill s = reg.get("fallback-name");
        assertNotNull(s);
        assertEquals("fallback-name", s.name(),
                "name should fall back to the directory name when frontmatter omits name");
    }

    @Test
    void scan_ignoresDirectoriesWithoutSkillMd(@TempDir Path tmp) throws Exception {
        writeSkill(tmp, "real", "name: real\ndescription: a real skill", "body");
        Files.createDirectories(tmp.resolve("no-manifest"));
        Files.writeString(tmp.resolve("no-manifest").resolve("README.txt"), "not a skill");

        SkillRegistry reg = new SkillRegistry(tmp);
        assertEquals(1, reg.size());
    }

    // ---- catalog ----------------------------------------------------------

    @Test
    void catalog_rendersOneLinePerSkill(@TempDir Path tmp) throws Exception {
        writeSkill(tmp, "a", "name: a\ndescription: skill A", "body a");
        writeSkill(tmp, "b", "name: b\ndescription: skill B", "body b");

        SkillRegistry reg = new SkillRegistry(tmp);
        String out = reg.catalog();
        assertTrue(out.contains("- **a**: skill A"), "expected - **a**: skill A, was: " + out);
        assertTrue(out.contains("- **b**: skill B"), "expected - **b**: skill B, was: " + out);
    }

    @Test
    void catalog_emptyRegistryReturnsSentinel(@TempDir Path tmp) {
        SkillRegistry reg = new SkillRegistry(tmp);
        assertEquals("(no skills found)", reg.catalog());
    }

    // ---- get / size -------------------------------------------------------

    @Test
    void get_returnsSkillByName(@TempDir Path tmp) throws Exception {
        writeSkill(tmp, "x", "name: x\ndescription: skill X", "body");
        SkillRegistry reg = new SkillRegistry(tmp);
        assertNotNull(reg.get("x"));
    }

    @Test
    void get_missingSkillReturnsNull(@TempDir Path tmp) throws Exception {
        writeSkill(tmp, "x", "name: x\ndescription: skill X", "body");
        SkillRegistry reg = new SkillRegistry(tmp);
        assertNull(reg.get("does-not-exist"));
    }

    @Test
    void size_emptyDirIsZero(@TempDir Path tmp) {
        SkillRegistry reg = new SkillRegistry(tmp);
        assertEquals(0, reg.size());
    }

    // ---- robustness -------------------------------------------------------

    @Test
    void malformedFrontmatter_doesNotCrash(@TempDir Path tmp) throws Exception {
        // Unclosed frontmatter — only one '---', no second
        Files.createDirectories(tmp.resolve("broken"));
        Files.writeString(tmp.resolve("broken").resolve("SKILL.md"),
                "---\nname: broken\ndescription: no closing fence\nbody here\n");

        SkillRegistry reg = new SkillRegistry(tmp);
        // The parser should fall back to a non-crash behaviour: either
        // the skill is loaded with the body as-is, or it's silently skipped.
        // We accept either outcome — the contract is "doesn't crash".
        assertTrue(reg.size() >= 0);
    }
}
