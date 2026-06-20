package com.hb.cc.s20;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Pins the {@link SkillRegistry} — scans {@code skills/<name>/SKILL.md}
 * and returns their content.
 */
class SkillRegistryTest {

    @Test
    void listSkills_emptyDir_returnsNoSkillsFound(@TempDir Path tmp) {
        SkillRegistry r = new SkillRegistry(tmp.resolve("skills"));
        assertEquals("(no skills found)", r.listSkills());
    }

    @Test
    void listSkills_findsSkillFiles(@TempDir Path tmp) throws Exception {
        Path skillsDir = tmp.resolve("skills");
        Files.createDirectories(skillsDir.resolve("alpha"));
        Files.writeString(skillsDir.resolve("alpha").resolve("SKILL.md"),
                "---\nname: alpha\ndescription: First skill\n---\n# alpha body\n");
        Files.createDirectories(skillsDir.resolve("beta"));
        Files.writeString(skillsDir.resolve("beta").resolve("SKILL.md"),
                "---\nname: beta\ndescription: Second skill\n---\n# beta body\n");
        SkillRegistry r = new SkillRegistry(skillsDir);
        String out = r.listSkills();
        assertTrue(out.contains("alpha: First skill"), out);
        assertTrue(out.contains("beta: Second skill"), out);
    }

    @Test
    void loadSkill_returnsContent(@TempDir Path tmp) throws Exception {
        Path skillsDir = tmp.resolve("skills");
        Files.createDirectories(skillsDir.resolve("alpha"));
        Files.writeString(skillsDir.resolve("alpha").resolve("SKILL.md"),
                "---\nname: alpha\ndescription: x\n---\n# body\nfoo bar");
        SkillRegistry r = new SkillRegistry(skillsDir);
        String out = r.loadSkill("alpha");
        assertTrue(out.contains("# body"), out);
        assertTrue(out.contains("foo bar"), out);
    }

    @Test
    void loadSkill_notFound_returnsError(@TempDir Path tmp) {
        SkillRegistry r = new SkillRegistry(tmp.resolve("skills"));
        String out = r.loadSkill("nope");
        assertTrue(out.contains("Skill not found: nope"), out);
    }
}
