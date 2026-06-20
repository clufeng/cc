package com.hb.cc.s20;

import dev.langchain4j.agent.tool.ToolSpecification;
import dev.langchain4j.model.chat.request.json.JsonObjectSchema;
import org.junit.jupiter.api.Test;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Pins {@link McpToolAssembler#assemble} behavior — the function
 * that mixes builtin tools with MCP-server-discovered tools under
 * the {@code mcp__<server>__<tool>} prefix.
 */
class McpToolAssemblerTest {

    private static List<ToolSpecification> builtinSpecs() {
        return List.of(
                ToolSpecification.builder()
                        .name("bash")
                        .description("Run a shell command.")
                        .parameters(JsonObjectSchema.builder().build())
                        .build(),
                ToolSpecification.builder()
                        .name("read_file")
                        .description("Read file contents.")
                        .parameters(JsonObjectSchema.builder().build())
                        .build());
    }

    private static Map<String, ToolHandler> builtinHandlers() {
        Map<String, ToolHandler> h = new LinkedHashMap<>();
        h.put("bash", args -> "bash-output");
        h.put("read_file", args -> "read-output");
        return h;
    }

    @Test
    void emptyRegistry_assembledPoolEqualsBuiltins() {
        McpRegistry r = new McpRegistry();
        McpToolAssembler.Pool pool = McpToolAssembler.assemble(
                builtinSpecs(), builtinHandlers(), r);
        assertEquals(2, pool.specs().size());
        assertEquals(2, pool.handlers().size());
        assertEquals("bash", pool.specs().get(0).name());
    }

    @Test
    void connectDocs_assembledPoolContainsPrefixedTools() {
        McpRegistry r = new McpRegistry();
        r.connect("docs");
        McpToolAssembler.Pool pool = McpToolAssembler.assemble(
                builtinSpecs(), builtinHandlers(), r);

        List<String> names = pool.specs().stream()
                .map(ToolSpecification::name).toList();
        assertTrue(names.contains("mcp__docs__search"), names.toString());
        assertTrue(names.contains("mcp__docs__get_version"), names.toString());
    }

    @Test
    void connectBothServers_assembledPoolContainsAllPrefixedTools() {
        McpRegistry r = new McpRegistry();
        r.connect("docs");
        r.connect("deploy");
        McpToolAssembler.Pool pool = McpToolAssembler.assemble(
                builtinSpecs(), builtinHandlers(), r);

        List<String> names = pool.specs().stream()
                .map(ToolSpecification::name).toList();
        assertTrue(names.contains("mcp__docs__search"));
        assertTrue(names.contains("mcp__docs__get_version"));
        assertTrue(names.contains("mcp__deploy__trigger"));
        assertTrue(names.contains("mcp__deploy__status"));
        // 2 builtin + 2 docs + 2 deploy = 6
        assertEquals(6, names.size(), names.toString());
    }

    @Test
    void prefixedToolHandler_dispatchesToMcpClient() {
        McpRegistry r = new McpRegistry();
        r.connect("docs");
        McpToolAssembler.Pool pool = McpToolAssembler.assemble(
                builtinSpecs(), builtinHandlers(), r);

        ToolHandler h = pool.handlers().get("mcp__docs__search");
        assertNotNull(h);
        String out = h.execute(Map.of("query", "auth"));
        assertTrue(out.contains("auth"), out);
    }

    @Test
    void toolNameWithSpaces_normalizesInPrefix() {
        // A server returning a tool with a space in its name should
        // get normalized in the mcp__<server>__<tool> prefix.
        MCPClient custom = new MCPClient("weird server");
        Map<String, ToolHandler> handlers = new LinkedHashMap<>();
        handlers.put("my tool", args -> "ok");
        custom.register(
                List.of(new McpToolDef("my tool", "Tool with space.",
                        Map.of("type", "object",
                                "properties", Map.of(),
                                "required", List.of()))),
                handlers);

        McpRegistry r = new McpRegistry();
        r.register("weird server", custom);
        McpToolAssembler.Pool pool = McpToolAssembler.assemble(
                builtinSpecs(), builtinHandlers(), r);

        List<String> names = pool.specs().stream()
                .map(ToolSpecification::name).toList();
        // The server name has a space too — both halves normalize.
        assertTrue(names.contains("mcp__weird_server__my_tool"),
                names.toString());
    }
}