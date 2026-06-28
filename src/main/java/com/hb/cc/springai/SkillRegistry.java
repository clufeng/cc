package com.hb.cc.springai;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.TreeMap;

/**
 * Skill catalog — scans {@code <skillsDir>/<name>/SKILL.md} at
 * construction time and exposes {@link #listSkills()} /
 * {@link #loadSkill(String)}.
 *
 * <p>Mirrors the Python teaching example's
 * {@code SKILL_REGISTRY} + {@code scan_skills()} + {@code list_skills()}
 * + {@code load_skill()}. Front-matter YAML is parsed minimally
 * (we only need {@code name} and {@code description}).
 */
public final class SkillRegistry {

    private final Map<String, Skill> skills = new TreeMap<>();

    public SkillRegistry(Path skillsDir) {
        scan(skillsDir);
    }

    private void scan(Path skillsDir) {
        if (skillsDir == null || !Files.isDirectory(skillsDir)) return;
        try (var stream = Files.list(skillsDir)) {
            stream.filter(Files::isDirectory).forEach(dir -> {
                Path manifest = dir.resolve("SKILL.md");
                if (!Files.isRegularFile(manifest)) return;
                try {
                    String text = Files.readString(manifest, StandardCharsets.UTF_8);
                    Map<String, String> meta = parseFrontmatter(text);
                    String name = meta.getOrDefault("name", dir.getFileName().toString());
                    String desc = meta.getOrDefault("description", firstLine(text));
                    String content = stripFrontmatter(text);
                    skills.put(name, new Skill(name, desc, content));
                } catch (IOException e) {
                    // skip unreadable skills
                }
            });
        } catch (IOException e) {
            // skills dir unreadable; leave registry empty
        }
    }

    /** Format: "- name: description\n" per line. */
    public String listSkills() {
        if (skills.isEmpty()) return "(no skills found)";
        StringBuilder sb = new StringBuilder();
        for (Skill s : skills.values()) {
            sb.append("- ").append(s.name()).append(": ").append(s.description()).append("\n");
        }
        return sb.toString().stripTrailing();
    }

    public String loadSkill(String name) {
        Skill s = skills.get(name);
        if (s == null) {
            String available = String.join(", ", skills.keySet());
            if (available.isEmpty()) available = "(none)";
            return "Skill not found: " + name + ". Available: " + available;
        }
        return s.content();
    }

    public boolean isEmpty() { return skills.isEmpty(); }

    /** Minimal front-matter parser — only reads "key: value" lines between {@code ---} markers. */
    private static Map<String, String> parseFrontmatter(String text) {
        Map<String, String> meta = new LinkedHashMap<>();
        if (!text.startsWith("---")) return meta;
        int end = text.indexOf("\n---", 3);
        if (end < 0) return meta;
        String block = text.substring(3, end);
        for (String line : block.split("\n")) {
            int colon = line.indexOf(':');
            if (colon > 0) {
                String key = line.substring(0, colon).trim();
                String value = line.substring(colon + 1).trim()
                        .replaceAll("^\"|\"$", "");
                meta.put(key, value);
            }
        }
        return meta;
    }

    private static String stripFrontmatter(String text) {
        if (!text.startsWith("---")) return text.strip();
        int end = text.indexOf("\n---", 3);
        if (end < 0) return text.strip();
        int after = end + 4;
        if (after < text.length() && text.charAt(after) == '\n') after++;
        return text.substring(after).strip();
    }

    private static String firstLine(String text) {
        int nl = text.indexOf('\n');
        String first = nl < 0 ? text : text.substring(0, nl);
        return first.replaceFirst("^#\\s*", "").strip();
    }

    /** Internal record for a discovered skill. */
    public record Skill(String name, String description, String content) {}
}
