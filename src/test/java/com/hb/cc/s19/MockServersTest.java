package com.hb.cc.s19;

import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Pins the two mock MCP servers in {@link MockServers}. The real
 * version spawns a stdio subprocess; the teaching version inlines
 * the server's tool handlers.
 */
class MockServersTest {

    @Test
    void docs_returnsClientWithSearchAndGetVersion() {
        MCPClient c = MockServers.docs();
        assertEquals("docs", c.name());
        List<String> names = c.registeredNames();
        assertTrue(names.contains("search"), names.toString());
        assertTrue(names.contains("get_version"), names.toString());
        assertEquals(2, names.size());
    }

    @Test
    void deploy_returnsClientWithTriggerAndStatus() {
        MCPClient c = MockServers.deploy();
        assertEquals("deploy", c.name());
        List<String> names = c.registeredNames();
        assertTrue(names.contains("trigger"), names.toString());
        assertTrue(names.contains("status"), names.toString());
        assertEquals(2, names.size());
    }

    @Test
    void docs_search_returnsNonEmptyResult() {
        MCPClient c = MockServers.docs();
        String out = c.callTool("search", java.util.Map.of("query", "auth"));
        assertNotNull(out);
        assertTrue(out.contains("auth"), out);
    }

    @Test
    void deploy_trigger_returnsServiceMessage() {
        MCPClient c = MockServers.deploy();
        String out = c.callTool("trigger", java.util.Map.of("service", "auth-svc"));
        assertNotNull(out);
        assertTrue(out.contains("auth-svc"), out);
    }
}