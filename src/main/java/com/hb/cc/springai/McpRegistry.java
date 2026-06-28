package com.hb.cc.springai;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

/**
 * Backing store for connected MCP servers plus the
 * {@code connect(name)} entry point used by the {@code connect_mcp}
 * Lead tool.
 */
public final class McpRegistry {

    private final Map<String, MCPClient> clients = new TreeMap<>();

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

    public void register(String name, MCPClient client) {
        clients.put(name, client);
    }

    public MCPClient get(String name) {
        return clients.get(name);
    }

    public List<String> names() {
        return Collections.unmodifiableList(new ArrayList<>(clients.keySet()));
    }

    private static List<String> knownServerNames() {
        return List.of("docs", "deploy");
    }
}
