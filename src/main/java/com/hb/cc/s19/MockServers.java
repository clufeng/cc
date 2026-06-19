package com.hb.cc.s19;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * s19: in-process mock factories for the two demo MCP servers
 * ({@code docs} and {@code deploy}).
 *
 * <p>Each factory returns a fully-initialized {@link MCPClient}
 * ready to be plugged into {@link McpRegistry#register(String, MCPClient)}.
 *
 * <p>Tool descriptions include {@code (readOnly)} or
 * {@code (destructive)} annotations as plain text — the teaching
 * version uses these for human readability. Real CC exposes these
 * as structured tool annotations so the permission system can act
 * on them.
 */
public final class MockServers {

    private MockServers() {}

    /** Documentation server: search + version lookup. Both read-only. */
    public static MCPClient docs() {
        MCPClient c = new MCPClient("docs");
        Map<String, ToolHandler> h = new LinkedHashMap<>();
        h.put("search", args -> {
            Object q = args.get("query");
            return "[docs] Found 3 results for '" + q + "'";
        });
        h.put("get_version", args -> "[docs] API v2.1.0");

        c.register(List.of(
                new McpToolDef("search", "Search documentation. (readOnly)",
                        searchSchema()),
                new McpToolDef("get_version", "Get API version. (readOnly)",
                        emptySchema())),
                h);
        return c;
    }

    /** Deployment server: trigger (destructive) + status (read-only). */
    public static MCPClient deploy() {
        MCPClient c = new MCPClient("deploy");
        Map<String, ToolHandler> h = new LinkedHashMap<>();
        h.put("trigger", args -> {
            Object s = args.get("service");
            return "[deploy] Triggered: " + s;
        });
        h.put("status", args -> {
            Object s = args.get("service");
            return "[deploy] " + s + ": running (v1.4.2)";
        });

        c.register(List.of(
                new McpToolDef("trigger",
                        "Trigger a deployment. (destructive — requires approval in real CC)",
                        serviceSchema()),
                new McpToolDef("status",
                        "Check deployment status. (readOnly)",
                        serviceSchema())),
                h);
        return c;
    }

    /**
     * Look up a factory by server name. Returns {@code null} if the
     * server is unknown — used by {@link McpRegistry#connect} to
     * distinguish "already connected" from "unknown server".
     */
    public static MCPClient factory(String name) {
        if (name == null) return null;
        return switch (name) {
            case "docs" -> docs();
            case "deploy" -> deploy();
            default -> null;
        };
    }

    // ----- schema helpers (Map<String, Object> explicit type) -------------

    private static Map<String, Object> searchSchema() {
        Map<String, Object> root = new LinkedHashMap<>();
        root.put("type", "object");
        Map<String, Object> props = new LinkedHashMap<>();
        Map<String, Object> query = new LinkedHashMap<>();
        query.put("type", "string");
        props.put("query", query);
        root.put("properties", props);
        root.put("required", List.of("query"));
        return root;
    }

    private static Map<String, Object> serviceSchema() {
        Map<String, Object> root = new LinkedHashMap<>();
        root.put("type", "object");
        Map<String, Object> props = new LinkedHashMap<>();
        Map<String, Object> service = new LinkedHashMap<>();
        service.put("type", "string");
        props.put("service", service);
        root.put("properties", props);
        root.put("required", List.of("service"));
        return root;
    }

    private static Map<String, Object> emptySchema() {
        Map<String, Object> root = new LinkedHashMap<>();
        root.put("type", "object");
        root.put("properties", Map.of());
        root.put("required", List.of());
        return root;
    }
}