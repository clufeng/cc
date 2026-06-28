package com.hb.cc.springai;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Lead tool for connecting to MCP servers.
 *
 * <p>Single tool spec ({@code connect_mcp(name)}) and handler
 * that delegates to {@link McpRegistry#connect(String)}.
 */
public final class MCPTools {

    private MCPTools() {}

    public static List<org.springframework.ai.tool.definition.ToolDefinition> specifications() {
        return List.of(Tools.spec("connect_mcp",
                "Connect to an MCP server (docs, deploy) and discover tools. "
                        + "After connecting, mcp__<server>__<tool> tools become available in "
                        + "the next turn.",
                Map.of("type", "object",
                        "properties", Map.of(
                                "name", Map.of("type", "string",
                                        "description", "MCP server name (e.g. 'docs', 'deploy')")),
                        "required", List.of("name"))));
    }

    public static Map<String, ToolHandler> handlers(McpRegistry registry) {
        Map<String, ToolHandler> h = new LinkedHashMap<>();
        h.put("connect_mcp", args -> {
            Object nameObj = args == null ? null : args.get("name");
            String name = nameObj == null ? null : nameObj.toString();
            return registry.connect(name);
        });
        return h;
    }
}
