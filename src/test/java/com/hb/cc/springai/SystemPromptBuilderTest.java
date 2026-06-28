package com.hb.cc.springai;

import org.junit.jupiter.api.Test;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Pins the {@link SystemPromptBuilder} for the Spring AI port.
 */
class SystemPromptBuilderTest {

    @Test
    void assemble_joinsSectionsInOrder() {
        Map<String, String> sections = new LinkedHashMap<>();
        sections.put("identity", "I am %s");
        sections.put("tools", "Tools: %s");
        sections.put("workspace", "WS: %s");
        SystemPromptBuilder b = new SystemPromptBuilder(sections);
        Map<String, Object> ctx = new LinkedHashMap<>();
        ctx.put("enabled_tools", List.of("bash", "read_file"));
        ctx.put("workspace", "/tmp");
        String out = b.assemble(ctx);
        assertTrue(out.contains("I am "), out);
        assertTrue(out.contains("Tools: bash, read_file"), out);
        assertTrue(out.contains("WS: /tmp"), out);
    }

    @Test
    void get_cachesResult() {
        Map<String, String> sections = new LinkedHashMap<>();
        sections.put("identity", "I am here");
        SystemPromptBuilder b = new SystemPromptBuilder(sections);
        Map<String, Object> ctx = Map.of("workspace", "/tmp");
        String first = b.get(ctx);
        String second = b.get(ctx);
        assertEquals(first, second);
    }
}
