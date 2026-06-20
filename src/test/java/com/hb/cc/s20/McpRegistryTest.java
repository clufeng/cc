package com.hb.cc.s20;

import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Pins {@link McpRegistry} behavior — the backing store for
 * connected MCP servers, plus the idempotent
 * {@code connect(name)} flow used by the {@code connect_mcp} Lead
 * tool.
 */
class McpRegistryTest {

    @Test
    void connect_unknownServer_returnsError() {
        McpRegistry r = new McpRegistry();
        String result = r.connect("nonexistent");
        assertTrue(result.startsWith("Unknown server"), result);
        assertTrue(result.contains("docs"), result);
        assertTrue(result.contains("deploy"), result);
    }

    @Test
    void connect_docs_returnsSuccessAndAddsClient() {
        McpRegistry r = new McpRegistry();
        String result = r.connect("docs");
        assertTrue(result.startsWith("Connected"), result);
        assertTrue(result.contains("search"), result);
        assertTrue(result.contains("get_version"), result);

        List<String> names = r.names();
        assertTrue(names.contains("docs"), names.toString());
        assertEquals(1, names.size());
    }

    @Test
    void connect_sameServerTwice_returnsAlreadyConnected() {
        McpRegistry r = new McpRegistry();
        String first = r.connect("docs");
        String second = r.connect("docs");
        assertTrue(first.startsWith("Connected"), first);
        assertTrue(second.contains("already connected"), second);
        assertEquals(1, r.names().size());
    }

    @Test
    void connect_bothServers_reflectsInNames() {
        McpRegistry r = new McpRegistry();
        r.connect("docs");
        r.connect("deploy");
        List<String> names = r.names();
        assertEquals(2, names.size());
        assertTrue(names.contains("docs"));
        assertTrue(names.contains("deploy"));
    }

    @Test
    void get_returnsRegisteredClient() {
        McpRegistry r = new McpRegistry();
        r.connect("docs");
        MCPClient c = r.get("docs");
        assertNotNull(c);
        assertEquals("docs", c.name());
    }

    @Test
    void get_returnsNullForUnknown() {
        McpRegistry r = new McpRegistry();
        assertEquals(null, r.get("nonexistent"));
    }

    @Test
    void connect_returnsSameClientInstanceAcrossCalls() {
        // McpRegistry.connect() must reuse the existing client on
        // the second call — handlers shouldn't be re-registered
        // and lambdas shouldn't be reset.
        McpRegistry r = new McpRegistry();
        r.connect("docs");
        MCPClient first = r.get("docs");
        r.connect("docs");  // already connected
        MCPClient second = r.get("docs");
        assertSame(first, second);
    }
}