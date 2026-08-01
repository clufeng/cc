package com.hb.cc.springai;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.prompt.Prompt;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Spring AI port of s20's persistent, cross-session memory system.
 *
 * <p>Storage uses a {@code .memory/} directory:
 * <ul>
 *   <li>{@code MEMORY.md} — one-line-per-memory index (injected into SYSTEM)</li>
 *   <li>Individual {@code .md} files with YAML frontmatter
 *       ({@code name} / {@code description} / {@code type})</li>
 * </ul>
 *
 * <p>Three subsystems:
 * <ol>
 *   <li><b>Storage</b> — {@link #writeMemory}, {@link #readIndex}, {@link #listAll}</li>
 *   <li><b>Loading</b> — {@link #selectRelevant} (LLM side-query + keyword fallback),
 *       {@link #loadMemories} (build the {@code <relevant_memories>} block)</li>
 *   <li><b>Writing</b> — {@link #extract} (LLM extraction after each turn),
 *       {@link #consolidate} (LLM dedup when count >= threshold)</li>
 * </ol>
 *
 * <p>This port uses Spring AI's {@link ChatModel} for the LLM
 * side-queries (relevance selection, extraction, consolidation).
 */
public final class Memory {

    /** The four memory types. */
    public static final Set<String> MEMORY_TYPES = Set.of(
            "user", "feedback", "project", "reference");

    private static final Pattern FRONTMATTER = Pattern.compile(
            "^---\\s*\\n(.*?)\\n---\\s*\\n(.*)$", Pattern.DOTALL);
    private static final Pattern KEY_VALUE = Pattern.compile("^\\s*([\\w-]+)\\s*:\\s*(.*?)\\s*$");
    private static final Pattern JSON_ARRAY = Pattern.compile("\\[.*?]", Pattern.DOTALL);

    private static final ObjectMapper MAPPER = new ObjectMapper();

    private final MemoryConfig config;
    private final ChatModel model;

    public Memory(MemoryConfig config, ChatModel model) {
        this.config = config;
        this.model = model;
        try {
            Files.createDirectories(config.memoryDir());
        } catch (IOException e) {
            // best-effort
        }
    }

    // ═══════════════════════════════════════════════════════════
    //  Storage
    // ═══════════════════════════════════════════════════════════

    /** A single memory entry — both metadata and content. */
    public record MemoryEntry(
            String filename,
            String name,
            String type,
            String description,
            String body
    ) {}

    /**
     * Write a new memory file with frontmatter. Rebuilds the index.
     */
    public void writeMemory(String name, String type, String description, String body) {
        String slug = slugify(name);
        String filename = slug + ".md";
        Path filepath = config.memoryDir().resolve(filename);
        String frontmatter = "---\n"
                + "name: " + name + "\n"
                + "description: " + description + "\n"
                + "type: " + type + "\n"
                + "---\n\n"
                + body + "\n";
        try {
            Files.writeString(filepath, frontmatter, StandardCharsets.UTF_8);
        } catch (IOException e) {
            throw new RuntimeException("Failed to write memory: " + e.getMessage(), e);
        }
        rebuildIndex();
    }

    /** Read the MEMORY.md index (one-line-per-memory). */
    public String readIndex() {
        Path index = config.memoryDir().resolve("MEMORY.md");
        if (!Files.exists(index)) return "";
        try {
            return Files.readString(index, StandardCharsets.UTF_8).strip();
        } catch (IOException e) {
            return "";
        }
    }

    /** Read a single memory file's full content (frontmatter + body). */
    public String readContent(String filename) {
        Path path = config.memoryDir().resolve(filename);
        if (!Files.exists(path)) return null;
        try {
            return Files.readString(path, StandardCharsets.UTF_8);
        } catch (IOException e) {
            return null;
        }
    }

    /** List all memory files with metadata, sorted by filename. */
    public List<MemoryEntry> listAll() {
        return listAllFromDisk();
    }

    /** Scan the memory dir; rebuilds the in-memory view (and the index). */
    public void scan() {
        rebuildIndex();
    }

    // ═══════════════════════════════════════════════════════════
    //  Loading — selectRelevant + loadMemories
    // ═══════════════════════════════════════════════════════════

    /** Select relevant memory filenames via LLM side-query + keyword fallback. */
    public List<String> selectRelevant(List<org.springframework.ai.chat.messages.Message> history) {
        List<MemoryEntry> all = listAll();
        if (all.isEmpty()) return List.of();
        String recent = extractRecentUserText(history);
        if (recent.isBlank()) return List.of();

        // Build catalog for LLM
        StringBuilder catalog = new StringBuilder();
        for (int i = 0; i < all.size(); i++) {
            catalog.append(i).append(": ")
                   .append(all.get(i).name()).append(" — ")
                   .append(all.get(i).description()).append('\n');
        }
        String prompt = "Given the recent conversation and the memory catalog below, "
                + "select the indices of memories that are clearly relevant. "
                + "Return ONLY a JSON array of integers, e.g. [0, 3]. "
                + "If none are relevant, return [].\n\n"
                + "Recent conversation:\n" + recent + "\n\n"
                + "Memory catalog:\n" + catalog;

        // Try LLM first
        List<String> llmResult = tryLlmSelect(prompt, all);
        if (llmResult != null) return llmResult;

        // Fallback: keyword match on name + description
        List<String> keywords = new ArrayList<>();
        for (String w : recent.split("\\s+")) {
            String clean = w.toLowerCase().replaceAll("[^a-z0-9]", "");
            if (clean.length() > 3) keywords.add(clean);
        }
        List<String> out = new ArrayList<>();
        for (MemoryEntry e : all) {
            String haystack = (e.name() + " " + e.description()).toLowerCase();
            if (keywords.stream().anyMatch(haystack::contains)) {
                out.add(e.filename());
                if (out.size() >= config.maxRelevantItems()) break;
            }
        }
        return out;
    }

    /** Build the {@code <relevant_memories>...</relevant_memories>} block. */
    public String loadMemories(List<org.springframework.ai.chat.messages.Message> history) {
        List<String> selected = selectRelevant(history);
        if (selected.isEmpty()) return "";

        StringBuilder sb = new StringBuilder("<relevant_memories>\n");
        for (String filename : selected) {
            String content = readContent(filename);
            if (content != null && !content.isBlank()) {
                sb.append(content).append("\n\n");
            }
        }
        sb.append("</relevant_memories>");
        return sb.toString();
    }

    // ═══════════════════════════════════════════════════════════
    //  Writing — extract + consolidate
    // ═══════════════════════════════════════════════════════════

    /**
     * Run LLM extraction on the most recent dialogue. Returns the count
     * of new memories written.
     */
    public int extract(List<org.springframework.ai.chat.messages.Message> history) {
        if (history == null || history.isEmpty()) return 0;
        // Take the last 10 messages
        int start = Math.max(0, history.size() - 10);
        StringBuilder dialogue = new StringBuilder();
        for (int i = start; i < history.size(); i++) {
            Object m = history.get(i);
            String role = m instanceof UserMessage ? "user" : "assistant";
            String text = extractText(m);
            if (!text.isBlank()) {
                dialogue.append(role).append(": ").append(text).append('\n');
            }
        }
        if (dialogue.isEmpty()) return 0;

        // Existing memories for dedup
        StringBuilder existing = new StringBuilder();
        for (MemoryEntry e : listAll()) {
            existing.append("- ").append(e.name()).append(": ")
                    .append(e.description()).append('\n');
        }
        if (existing.isEmpty()) existing.append("(none)");

        String prompt = "Extract user preferences, constraints, or project facts from this dialogue.\n"
                + "Return a JSON array. Each item: {name, type, description, body}.\n"
                + "- name: short kebab-case identifier (e.g. 'user-preference-tabs')\n"
                + "- type: one of 'user' (user preference), 'feedback' (guidance), "
                + "'project' (project fact), 'reference' (external pointer)\n"
                + "- description: one-line summary for index lookup\n"
                + "- body: full detail in markdown\n"
                + "If nothing new or already covered by existing memories, return [].\n\n"
                + "Existing memories:\n" + existing + "\n\n"
                + "Dialogue:\n" + (dialogue.length() > 4000 ? dialogue.substring(0, 4000) : dialogue);

        return runJsonArrayExtraction(prompt);
    }

    /**
     * When file count >= threshold, run LLM consolidation. Returns the
     * number of new memories written (0 if below threshold).
     *
     * <p>Mirrors the Python teaching example: delete all existing memory
     * files (keeping MEMORY.md), then write the consolidated list.
     */
    public int consolidate() {
        List<MemoryEntry> files = listAll();
        if (files.size() < config.consolidateThreshold()) return 0;

        StringBuilder catalog = new StringBuilder();
        for (MemoryEntry f : files) {
            catalog.append("## ").append(f.filename()).append('\n')
                   .append("name: ").append(f.name()).append('\n')
                   .append("description: ").append(f.description()).append('\n')
                   .append(f.body()).append("\n\n");
        }
        String prompt = "Consolidate the following memory files. Rules:\n"
                + "1. Merge duplicates into one\n"
                + "2. Remove outdated/contradicted memories\n"
                + "3. Keep the total under 30 memories\n"
                + "4. Preserve important user preferences above all\n"
                + "Return a JSON array. Each item: {name, type, description, body}.\n\n"
                + (catalog.length() > 16000 ? catalog.substring(0, 16000) : catalog);

        // Delete all old memory files (keep MEMORY.md) before writing the new ones
        try (var stream = Files.list(config.memoryDir())) {
            for (Path f : (Iterable<Path>) stream::iterator) {
                if (f.getFileName().toString().equals("MEMORY.md")) continue;
                if (f.getFileName().toString().endsWith(".md")) {
                    Files.deleteIfExists(f);
                }
            }
        } catch (IOException e) {
            // best-effort
        }

        return runJsonArrayExtraction(prompt);
    }

    // ═══════════════════════════════════════════════════════════
    //  Helpers
    // ═══════════════════════════════════════════════════════════

    private void rebuildIndex() {
        Path index = config.memoryDir().resolve("MEMORY.md");
        List<MemoryEntry> all = listAllFromDisk();
        StringBuilder sb = new StringBuilder();
        for (MemoryEntry e : all) {
            sb.append("- [").append(e.name()).append("](")
              .append(e.filename()).append(") — ")
              .append(e.description()).append('\n');
        }
        try {
            Files.writeString(index, sb.toString(), StandardCharsets.UTF_8);
        } catch (IOException e) {
            // best-effort
        }
    }

    private List<MemoryEntry> listAllFromDisk() {
        List<MemoryEntry> out = new ArrayList<>();
        try (var stream = Files.list(config.memoryDir())) {
            for (Path f : (Iterable<Path>) stream.filter(p -> p.toString().endsWith(".md"))::iterator) {
                if (f.getFileName().toString().equals("MEMORY.md")) continue;
                String raw;
                try {
                    raw = Files.readString(f, StandardCharsets.UTF_8);
                } catch (IOException e) {
                    continue;
                }
                Map<String, String> meta = parseFrontmatter(raw);
                String body = stripFrontmatter(raw);
                String filename = f.getFileName().toString();
                out.add(new MemoryEntry(
                        filename,
                        meta.getOrDefault("name", filename.replace(".md", "")),
                        meta.getOrDefault("type", "user"),
                        meta.getOrDefault("description", ""),
                        body));
            }
        } catch (IOException e) {
            // best-effort
        }
        out.sort((a, b) -> a.filename().compareTo(b.filename()));
        return out;
    }

    /** Parse the leading YAML frontmatter, returning a key→value map. */
    static Map<String, String> parseFrontmatter(String text) {
        Map<String, String> out = new LinkedHashMap<>();
        Matcher m = FRONTMATTER.matcher(text);
        if (!m.matches()) return out;
        for (String line : m.group(1).split("\n")) {
            Matcher kv = KEY_VALUE.matcher(line);
            if (kv.matches()) {
                out.put(kv.group(1), kv.group(2).strip().replaceAll("^[\"']|[\"']$", ""));
            }
        }
        return out;
    }

    /** Strip the frontmatter; return the body. */
    static String stripFrontmatter(String text) {
        Matcher m = FRONTMATTER.matcher(text);
        if (m.matches()) return m.group(2).strip();
        return text;
    }

    /** Extract text from a Spring AI message object. */
    private static String extractText(Object m) {
        if (m instanceof UserMessage u) {
            u.getText();
            return u.getText();
        }
        if (m instanceof AssistantMessage a) {
            return a.getText() == null ? "" : a.getText();
        }
        return "";
    }

    /** Slugify a memory name: lowercase, spaces → dashes, strip slashes. */
    private static String slugify(String name) {
        return name.toLowerCase().replace(" ", "-").replace("/", "-");
    }

    /** Extract the most recent user text from a history list, max 2000 chars. */
    private static String extractRecentUserText(List<org.springframework.ai.chat.messages.Message> history) {
        List<String> recent = new ArrayList<>();
        for (int i = history.size() - 1; i >= 0; i--) {
            Object m = history.get(i);
            if (m instanceof UserMessage) {
                recent.add(extractText(m));
                if (recent.size() >= 3) break;
            }
        }
        Collections.reverse(recent);
        String joined = String.join(" ", recent);
        return joined.length() > 2000 ? joined.substring(0, 2000) : joined;
    }

    /** LLM side-query: try to extract a JSON array of integer indices. */
    private List<String> tryLlmSelect(String prompt, List<MemoryEntry> all) {
        try {
            ChatResponse response = model.call(new Prompt(
                    List.of(UserMessage.builder().text(prompt).build())));
            String text = responseText(response);
            Matcher m = JSON_ARRAY.matcher(text);
            if (!m.find()) return null;
            List<Integer> indices = MAPPER.readValue(m.group(),
                    MAPPER.getTypeFactory().constructCollectionType(List.class, Integer.class));
            List<String> out = new ArrayList<>();
            for (Integer idx : indices) {
                if (idx != null && idx >= 0 && idx < all.size()) {
                    out.add(all.get(idx).filename());
                    if (out.size() >= config.maxRelevantItems()) break;
                }
            }
            return out;
        } catch (Exception e) {
            return null;
        }
    }

    /** LLM JSON-array extraction: parse and write each item as a memory. */
    private int runJsonArrayExtraction(String prompt) {
        try {
            ChatResponse response = model.call(new Prompt(
                    List.of(UserMessage.builder().text(prompt).build())));
            String text = responseText(response);
            Matcher m = JSON_ARRAY.matcher(text);
            if (!m.find()) return 0;
            List<Map<String, Object>> items = MAPPER.readValue(
                    m.group(),
                    MAPPER.getTypeFactory().constructCollectionType(
                            List.class, Map.class));
            int count = 0;
            for (Map<String, Object> mem : items) {
                String name = strOrNull(mem.get("name"));
                String type = strOrNull(mem.get("type"));
                String desc = strOrNull(mem.get("description"));
                String body = strOrNull(mem.get("body"));
                if (name != null && type != null && desc != null && body != null
                        && !desc.isBlank() && !body.isBlank()) {
                    if (!MEMORY_TYPES.contains(type)) type = "user";
                    writeMemory(name, type, desc, body);
                    count++;
                }
            }
            return count;
        } catch (Exception e) {
            return 0;
        }
    }

    /** Extract the assistant text from a Spring AI ChatResponse. */
    private static String responseText(ChatResponse response) {
        if (response == null) {
            return "";
        } else {
            response.getResult();
        }
        var output = response.getResult().getOutput();
        if (output.getText() == null) return "";
        return output.getText();
    }

    private static String strOrNull(Object o) {
        if (o == null) return null;
        String s = o.toString().strip();
        return s.isEmpty() ? null : s;
    }
}
