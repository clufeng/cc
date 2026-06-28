package com.hb.cc.springai;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;

/**
 * A mock for an MCP server's {@code tools/list} + {@code tools/call} surface.
 *
 * <p>Lifecycle:
 * <ol>
 *   <li>Construct with the server's display name (e.g. {@code "docs"}).</li>
 *   <li>Call {@link #register(List, Map)} with the tool definitions
 *       and handlers.</li>
 *   <li>Call {@link #callTool(String, Map)} to invoke a tool.</li>
 * </ol>
 */
public final class MCPClient {

    private final String name;
    private List<McpToolDef> tools = Collections.emptyList();
    private Map<String, ToolHandler> handlers = Collections.emptyMap();

    public MCPClient(String name) {
        this.name = name;
    }

    public void register(List<McpToolDef> toolDefs, Map<String, ToolHandler> handlers) {
        this.tools = List.copyOf(toolDefs);
        this.handlers = Map.copyOf(handlers);
    }

    public String callTool(String toolName, Map<String, Object> args) {
        ToolHandler h = handlers.get(toolName);
        if (h == null) {
            return "MCP error: unknown tool '" + toolName + "'";
        }
        try {
            return h.execute(args == null ? Map.of() : args);
        } catch (Exception e) {
            return "MCP error: " + e.getMessage();
        }
    }

    public String name() { return name; }
    public List<McpToolDef> tools() { return tools; }

    public List<String> registeredNames() {
        List<String> out = new ArrayList<>(tools.size());
        for (McpToolDef t : tools) out.add(t.name());
        return out;
    }
}
