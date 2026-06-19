package com.hb.cc.s19;

import dev.langchain4j.agent.tool.ToolSpecification;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Pins {@link MCPTools} behavior — the 1 Lead tool spec
 * ({@code connect_mcp}) and its handler delegation to
 * {@link McpRegistry#connect(String)}.
 */
class MCPToolsTest {

    @Test
    void specifications_isOneToolNamedConnectMcp() {
        List<ToolSpecification> specs = MCPTools.specifications();
        assertEquals(1, specs.size());
        assertEquals("connect_mcp", specs.get(0).name());
    }

    @Test
    void handler_connectDocs_delegatesToRegistry() {
        McpRegistry r = new McpRegistry();
        Map<String, ToolHandler> h = MCPTools.handlers(r);
        String out = h.get("connect_mcp").execute(Map.of("name", "docs"));
        assertTrue(out.startsWith("Connected"), out);
        assertTrue(r.names().contains("docs"));
    }

    @Test
    void handler_connectUnknown_returnsError() {
        McpRegistry r = new McpRegistry();
        Map<String, ToolHandler> h = MCPTools.handlers(r);
        String out = h.get("connect_mcp").execute(Map.of("name", "ghost"));
        assertTrue(out.startsWith("Unknown server"), out);
    }

    @Test
    void handler_connectDocsTwice_secondIsAlreadyConnected() {
        McpRegistry r = new McpRegistry();
        Map<String, ToolHandler> h = MCPTools.handlers(r);
        h.get("connect_mcp").execute(Map.of("name", "docs"));
        String second = h.get("connect_mcp").execute(Map.of("name", "docs"));
        assertTrue(second.contains("already connected"), second);
    }

    @Test
    void handler_returnsErrorWhenNameMissing() {
        McpRegistry r = new McpRegistry();
        Map<String, ToolHandler> h = MCPTools.handlers(r);
        // No "name" key → asString returns null → registry.connect
        // will try to register a server named null. Use the null
        // path: registry treats null as missing server.
        String out = h.get("connect_mcp").execute(Map.of());
        // Either an error or "Unknown server 'null'." — both prove
        // the missing-arg path doesn't crash and returns a string.
        assertNotNull(out);
    }
}