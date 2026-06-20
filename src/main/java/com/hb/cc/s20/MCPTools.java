package com.hb.cc.s20;

import dev.langchain4j.agent.tool.ToolSpecification;
import dev.langchain4j.model.chat.request.json.JsonObjectSchema;
import dev.langchain4j.model.chat.request.json.JsonStringSchema;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * s19: Lead tool for connecting to MCP servers.
 *
 * <p>Single tool spec ({@code connect_mcp(name)}) + handler that
 * delegates to {@link McpRegistry#connect(String)}. After a
 * successful connection, the Lead's {@code AgentLoop.assembleHook}
 * fires to rebuild the tool pool with the newly-discovered
 * {@code mcp__<server>__<tool>} entries.
 */
public final class MCPTools {

    private MCPTools() {}

    public static List<ToolSpecification> specifications() {
        ToolSpecification spec = ToolSpecification.builder()
                .name("connect_mcp")
                .description("Connect to an MCP server (docs, deploy) and "
                        + "discover tools. After connecting, "
                        + "mcp__<server>__<tool> tools become available in "
                        + "the next turn. Calling connect_mcp twice for the "
                        + "same server is a no-op.")
                .parameters(JsonObjectSchema.builder()
                        .addProperty("name", JsonStringSchema.builder()
                                .description("MCP server name (e.g. 'docs', 'deploy')")
                                .build())
                        .required("name")
                        .build())
                .build();
        return List.of(spec);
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