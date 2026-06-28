package com.hb.cc.springai;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * Runtime prompt assembler. Splits the hardcoded system prompt into
 * independent sections. The {@link #assemble(Map)} method selects
 * and joins sections based on real state (which tools are enabled,
 * whether the memory index has content). The {@link #get(Map)}
 * method adds a deterministic cache: if the context map hasn't
 * changed since the last call, return the cached result.
 */
public final class SystemPromptBuilder {

    private static final ObjectMapper MAPPER = new ObjectMapper()
            .configure(SerializationFeature.ORDER_MAP_ENTRIES_BY_KEYS, true);

    private final Map<String, String> sections;
    private String lastKey;
    private String lastPrompt;

    public SystemPromptBuilder(Map<String, String> sections) {
        this.sections = new LinkedHashMap<>(sections);
    }

    /**
     * Select and join prompt sections based on the current context.
     */
    public String assemble(Map<String, Object> context) {
        List<String> loaded = new ArrayList<>();
        if (sections.containsKey("identity")) {
            loaded.add(safeFormat(sections.get("identity"), context));
        }
        if (sections.containsKey("tools")) {
            String toolsValue = joinTools(context.get("enabled_tools"));
            loaded.add(safeFormat(sections.get("tools"), context, toolsValue));
        }
        if (sections.containsKey("workspace")) {
            String wsValue = Objects.toString(context.get("workspace"), "");
            loaded.add(safeFormat(sections.get("workspace"), context, wsValue));
        }
        String memories = Objects.toString(context.get("memories"), "");
        if (sections.containsKey("memory") && !memories.isBlank()) {
            loaded.add(safeFormat(sections.get("memory"), context, memories));
        }
        return String.join("\n\n", loaded);
    }

    /**
     * Cache wrapper: re-assemble only when context changes.
     */
    public String get(Map<String, Object> context) {
        String key = serialize(context);
        if (key.equals(lastKey) && lastPrompt != null) {
            return lastPrompt;
        }
        lastKey = key;
        lastPrompt = assemble(context);
        return lastPrompt;
    }

    private static String safeFormat(String template, Map<String, Object> context, String... args) {
        if (args.length > 0 && template.contains("%s")) {
            try {
                return String.format(template, (Object[]) args);
            } catch (Exception e) {
                return template;
            }
        }
        return template;
    }

    private static String joinTools(Object enabledTools) {
        if (enabledTools instanceof List<?> list) {
            return String.join(", ", list.stream().map(Object::toString).toList());
        }
        return enabledTools == null ? "" : enabledTools.toString();
    }

    private static String serialize(Map<String, Object> context) {
        try {
            return MAPPER.writeValueAsString(context);
        } catch (JsonProcessingException e) {
            return Integer.toString(Objects.hash(context));
        }
    }

    /**
     * Derive context from real state.
     */
    public static Map<String, Object> buildContext(
            Path workdir, List<String> enabledTools, Path memoryIndex) {
        Map<String, Object> ctx = new LinkedHashMap<>();
        ctx.put("enabled_tools", List.copyOf(enabledTools));
        ctx.put("workspace", workdir.toString());
        String memories = readMemoriesIfPresent(memoryIndex);
        ctx.put("memories", memories);
        return Collections.unmodifiableMap(ctx);
    }

    private static String readMemoriesIfPresent(Path memoryIndex) {
        if (memoryIndex == null || !Files.exists(memoryIndex)) {
            return "";
        }
        try {
            String content = Files.readString(memoryIndex);
            return content == null ? "" : content.strip();
        } catch (IOException e) {
            return "";
        }
    }
}
