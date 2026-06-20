package com.hb.cc.s20;

import dev.langchain4j.agent.tool.ToolSpecification;
import dev.langchain4j.model.chat.request.json.JsonObjectSchema;
import org.junit.jupiter.api.Test;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Pins {@link MCPClient} behavior — the mock for an external MCP
 * server's {@code tools/list} + {@code tools/call}. The teaching
 * version inlines handlers as Java lambdas.
 */
class MCPClientTest {

    private static List<McpToolDef> docTools() {
        JsonObjectSchema searchSchema = JsonObjectSchema.builder()
                .addStringProperty("query")
                .required("query")
                .build();
        ToolSpecification searchSpec = ToolSpecification.builder()
                .name("search")
                .description("Search docs.")
                .parameters(searchSchema)
                .build();
        JsonObjectSchema versionSchema = JsonObjectSchema.builder().build();
        ToolSpecification versionSpec = ToolSpecification.builder()
                .name("get_version")
                .description("Get API version.")
                .parameters(versionSchema)
                .build();
        return List.of(
                new McpToolDef("search", "Search docs. (readOnly)",
                        Map.of("type", "object",
                                "properties", Map.of("query", Map.of("type", "string")),
                                "required", List.of("query"))),
                new McpToolDef("get_version", "Get API version. (readOnly)",
                        Map.of("type", "object",
                                "properties", Map.of(),
                                "required", List.of())));
    }

    private static Map<String, ToolHandler> docHandlers() {
        Map<String, ToolHandler> h = new LinkedHashMap<>();
        h.put("search", args -> "[docs] 3 results for " + args.get("query"));
        h.put("get_version", args -> "[docs] v2.1.0");
        return h;
    }

    @Test
    void register_populatesToolsAndCallTool_returnsHandlerOutput() {
        MCPClient c = new MCPClient("docs");
        c.register(docTools(), docHandlers());

        assertEquals(2, c.tools().size());
        assertEquals("[docs] 3 results for auth",
                c.callTool("search", Map.of("query", "auth")));
        assertEquals("[docs] v2.1.0",
                c.callTool("get_version", Map.of()));
    }

    @Test
    void callTool_unknown_returnsMcpError() {
        MCPClient c = new MCPClient("docs");
        c.register(docTools(), docHandlers());

        String out = c.callTool("not_a_tool", Map.of());
        assertTrue(out.startsWith("MCP error:"), out);
        assertTrue(out.contains("not_a_tool"), out);
    }

    @Test
    void callTool_throwingHandler_returnsMcpErrorWithMessage() {
        MCPClient c = new MCPClient("docs");
        Map<String, ToolHandler> handlers = new LinkedHashMap<>();
        handlers.put("boom", args -> {
            throw new IllegalStateException("kaboom");
        });
        c.register(List.of(new McpToolDef("boom", "Boom tool.",
                        Map.of("type", "object",
                                "properties", Map.of(),
                                "required", List.of()))),
                handlers);

        String out = c.callTool("boom", Map.of());
        assertTrue(out.startsWith("MCP error:"), out);
        assertTrue(out.contains("kaboom"), out);
    }

    @Test
    void registeredNames_returnsAllRegisteredToolNames() {
        MCPClient c = new MCPClient("docs");
        c.register(docTools(), docHandlers());

        List<String> names = c.registeredNames();
        assertTrue(names.contains("search"), names.toString());
        assertTrue(names.contains("get_version"), names.toString());
        assertEquals(2, names.size());
    }

    @Test
    void name_returnsTheConstructorName() {
        assertEquals("docs", new MCPClient("docs").name());
        assertEquals("deploy", new MCPClient("deploy").name());
    }
}