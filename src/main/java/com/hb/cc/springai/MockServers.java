package com.hb.cc.springai;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * In-process mock factories for two demo MCP servers:
 * {@code docs} and {@code deploy}.
 */
public final class MockServers {

    private MockServers() {}

    public static MCPClient docs() {
        MCPClient c = new MCPClient("docs");
        Map<String, ToolHandler> h = new LinkedHashMap<>();
        h.put("search", args -> {
            Object q = args.get("query");
            return "[docs] Found 3 results for '" + q + "'";
        });
        h.put("get_version", args -> "[docs] API v2.1.0");

        c.register(List.of(
                new McpToolDef("search", "Search documentation. (readOnly)", searchSchema()),
                new McpToolDef("get_version", "Get API version. (readOnly)", emptySchema())),
                h);
        return c;
    }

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

    public static MCPClient factory(String name) {
        if (name == null) return null;
        return switch (name) {
            case "docs" -> docs();
            case "deploy" -> deploy();
            default -> null;
        };
    }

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
