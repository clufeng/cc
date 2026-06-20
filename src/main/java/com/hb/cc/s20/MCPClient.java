package com.hb.cc.s20;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;

/**
 * s19: a Java mock for an MCP server's {@code tools/list} +
 * {@code tools/call} surface.
 *
 * <p>In real Claude Code, an MCP client would spawn a stdio
 * subprocess, speak JSON-RPC, and dispatch tool calls over the
 * subprocess's stdin/stdout. The teaching version inlines the
 * server's tool implementations as Java lambdas — no subprocess,
 * no network, no flakiness.
 *
 * <p>Lifecycle:
 * <ol>
 *   <li>Construct with the server's display name (e.g. {@code "docs"}).
 *   <li>Call {@link #register(List, Map)} with the tool definitions
 *       and handlers — this simulates {@code tools/list} at
 *       connection time.
 *   <li>Call {@link #callTool(String, Map)} to invoke a tool — this
 *       simulates {@code tools/call}. Errors are caught and wrapped
 *       so the caller sees a clean string instead of an exception.
 * </ol>
 */
public final class MCPClient {

    private final String name;
    private List<McpToolDef> tools = Collections.emptyList();
    private Map<String, ToolHandler> handlers = Collections.emptyMap();

    public MCPClient(String name) {
        this.name = name;
    }

    /**
     * Simulates {@code tools/list} — registers the server's tool
     * definitions and their handler implementations.
     */
    public void register(List<McpToolDef> toolDefs,
                         Map<String, ToolHandler> handlers) {
        this.tools = List.copyOf(toolDefs);
        this.handlers = Map.copyOf(handlers);
    }

    /**
     * Simulates {@code tools/call} — dispatches a call to the
     * registered handler for {@code toolName}. Returns a
     * {@code "MCP error: ..."} string for unknown tools or
     * handler exceptions.
     */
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

    public String name() {
        return name;
    }

    public List<McpToolDef> tools() {
        return tools;
    }

    /** Original (non-prefixed) tool names, in registration order. */
    public List<String> registeredNames() {
        List<String> out = new ArrayList<>(tools.size());
        for (McpToolDef t : tools) out.add(t.name());
        return out;
    }
}