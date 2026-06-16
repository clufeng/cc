package com.hb.cc.s08;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

/**
 * s07's two-level skill loader.
 *
 * <p>At construction time, scans {@code skillsDir} for sub-directories
 * containing a {@code SKILL.md} file, parses the YAML frontmatter
 * (the {@code ---}-delimited block at the top) for {@code name} and
 * {@code description}, and stores the full content for later retrieval.
 *
 * <p>{@link #catalog()} renders a one-line-per-skill summary intended for
 * the SYSTEM prompt (cheap — names + descriptions only). {@link #get(String)}
 * is the runtime lookup for the {@code load_skill} tool — returns the
 * full content the agent needs to read.
 *
 * <p>The frontmatter parser is intentionally minimal: only {@code key: value}
 * lines are recognised. Multi-line values, YAML lists, and other YAML
 * features are out of scope.
 */
public final class SkillRegistry {

    private final Map<String, Skill> skills;

    /** Build a registry by scanning a directory. Missing dir = empty registry. */
    public SkillRegistry(Path skillsDir) {
        Map<String, Skill> map = new TreeMap<>();
        if (skillsDir != null && Files.isDirectory(skillsDir)) {
            try (DirectoryStream<Path> stream = Files.newDirectoryStream(skillsDir)) {
                for (Path entry : stream) {
                    if (!Files.isDirectory(entry)) continue;
                    Path manifest = entry.resolve("SKILL.md");
                    if (!Files.isRegularFile(manifest)) continue;
                    String raw = readString(manifest);
                    if (raw == null) continue;
                    Skill skill = parse(entry.getFileName().toString(), raw);
                    if (skill != null) {
                        map.put(skill.name(), skill);
                    }
                }
            } catch (IOException e) {
                // Fall through — leave the registry empty.
            }
        }
        this.skills = Collections.unmodifiableMap(map);
    }

    /** Render a one-line-per-skill catalog for the SYSTEM prompt. */
    public String catalog() {
        if (skills.isEmpty()) return "(no skills found)";
        StringBuilder sb = new StringBuilder();
        for (Skill s : skills.values()) {
            sb.append("- **").append(s.name()).append("**: ").append(s.description()).append('\n');
        }
        return sb.toString();
    }

    /** Look up a skill by name; null if absent. */
    public Skill get(String name) {
        if (name == null) return null;
        return skills.get(name);
    }

    /** Read-only list of all loaded skills (sorted by name). */
    public List<Skill> all() {
        return List.copyOf(skills.values());
    }

    public int size() {
        return skills.size();
    }

    // ═══════════════════════════════════════════════════════════
    //  Frontmatter parser — minimal YAML
    // ═══════════════════════════════════════════════════════════

    /**
     * Parse a SKILL.md file. The expected shape is:
     * <pre>
     * ---
     * name: foo
     * description: bar
     * ---
     * body content here
     * </pre>
     * If the frontmatter is missing, unclosed, or unparseable, the body
     * is used as the description (first heading) and the directory name
     * as the skill name.
     */
    static Skill parse(String dirName, String raw) {
        String name = dirName;
        String description = extractFirstHeading(raw);
        if (raw.startsWith("---")) {
            // Find the closing '---' (must be on its own line)
            int bodyStart = findClosingFence(raw, 3);
            if (bodyStart > 0) {
                String frontmatter = raw.substring(3, bodyStart).strip();
                Map<String, String> meta = parseFrontmatter(frontmatter);
                if (meta.containsKey("name")) name = meta.get("name").strip();
                if (meta.containsKey("description")) description = meta.get("description").strip();
            }
        }
        return new Skill(name, description, raw);
    }

    /** Read a file's content as UTF-8; return null on error. */
    private static String readString(Path file) {
        try {
            return Files.readString(file, StandardCharsets.UTF_8);
        } catch (IOException e) {
            return null;
        }
    }

    /**
     * Find the index of the closing {@code ---} fence, starting the search
     * at {@code fromIndex}. Returns -1 if no closing fence is found.
     */
    private static int findClosingFence(String text, int fromIndex) {
        // Look for "\n---" or "---\n" starting from fromIndex, allowing
        // optional trailing whitespace.
        int idx = fromIndex;
        while (idx < text.length()) {
            int next = text.indexOf("---", idx);
            if (next < 0) return -1;
            // Must be on its own line: preceded by '\n' or start of string,
            // followed by '\n' or end of string, with only whitespace around.
            boolean lineStart = (next == 0) || text.charAt(next - 1) == '\n';
            int after = next + 3;
            boolean lineEnd = (after == text.length()) || text.charAt(after) == '\n';
            if (lineStart && lineEnd) return next;
            idx = next + 1;
        }
        return -1;
    }

    /**
     * Parse a frontmatter block into a map. Only {@code key: value} lines
     * are recognised; blank lines and comments (#) are skipped; values
     * may be wrapped in single or double quotes.
     */
    static Map<String, String> parseFrontmatter(String text) {
        Map<String, String> out = new LinkedHashMap<>();
        for (String line : text.split("\n")) {
            String trimmed = line.strip();
            if (trimmed.isEmpty() || trimmed.startsWith("#")) continue;
            int colon = trimmed.indexOf(':');
            if (colon < 0) continue;
            String key = trimmed.substring(0, colon).strip();
            String value = trimmed.substring(colon + 1).strip();
            if (value.length() >= 2
                    && ((value.startsWith("\"") && value.endsWith("\""))
                    || (value.startsWith("'") && value.endsWith("'")))) {
                value = value.substring(1, value.length() - 1);
            }
            out.put(key, value);
        }
        return out;
    }

    /**
     * Fallback description — first markdown heading line in the body.
     * Returns an empty string if no heading is found.
     */
    static String extractFirstHeading(String text) {
        for (String line : text.split("\n")) {
            String t = line.strip();
            if (t.startsWith("# ")) return t.substring(2).strip();
        }
        return "";
    }
}
