package com.hb.cc.s20;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

/**
 * s19: backing store for connected MCP servers plus the
 * {@code connect(name)} entry point used by the {@code connect_mcp}
 * Lead tool.
 *
 * <p>Idempotent: a second {@code connect("docs")} returns
 * "already connected" and does NOT re-register the client.
 * Unknown server names return a friendly error listing the
 * available ones.
 *
 * <p>Threading: the Lead's tool dispatch runs under
 * {@code agentLock}, so no two {@code connect} calls are concurrent.
 */
public final class McpRegistry {

    private final Map<String, MCPClient> clients = new TreeMap<>();

    /**
     * Connect to a mock MCP server by name. Returns a human-readable
     * status string suitable for surfacing to the model.
     */
    public String connect(String name) {
        if (name == null || name.isBlank()) {
            return "Error: MCP server name is required";
        }
        if (clients.containsKey(name)) {
            return "MCP server '" + name + "' already connected";
        }
        MCPClient factory = MockServers.factory(name);
        if (factory == null) {
            String available = String.join(", ", knownServerNames());
            return "Unknown server '" + name + "'. Available: " + available;
        }
        clients.put(name, factory);
        List<String> names = factory.registeredNames();
        return "Connected to MCP server '" + name + "'. "
                + "Discovered " + names.size() + " tools: "
                + String.join(", ", names);
    }

    /**
     * Register a pre-built client (used by tests and by
     * extensions). Mirrors {@link #connect(String)} but skips the
     * factory lookup.
     */
    public void register(String name, MCPClient client) {
        clients.put(name, client);
    }

    public MCPClient get(String name) {
        return clients.get(name);
    }

    /** Sorted list of connected server names. */
    public List<String> names() {
        return Collections.unmodifiableList(new ArrayList<>(clients.keySet()));
    }

    /** Servers for which {@link MockServers#factory} has a builder. */
    private static List<String> knownServerNames() {
        return List.of("docs", "deploy");
    }
}