package com.hb.cc.springai;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.ai.tool.definition.ToolDefinition;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Assemble the Lead's tool pool from builtin tools + all
 * currently-connected MCP servers' tools.
 *
 * <p>MCP tools are renamed to {@code mcp__<safeServer>__<safeTool>}
 * where {@code safeX = NormalizeMcpName.normalize(x)}.
 */
public final class McpToolAssembler {

    private McpToolAssembler() {}

    public record Pool(
            List<ToolDefinition> specs,
            Map<String, ToolHandler> handlers) {}

    public static Pool assemble(List<ToolDefinition> builtinSpecs,
                                Map<String, ToolHandler> builtinHandlers,
                                McpRegistry registry) {
        List<ToolDefinition> specs = new ArrayList<>(builtinSpecs);
        Map<String, ToolHandler> handlers = new LinkedHashMap<>(builtinHandlers);

        for (String serverName : registry.names()) {
            MCPClient client = registry.get(serverName);
            if (client == null) continue;
            String safeServer = NormalizeMcpName.normalize(serverName);
            for (McpToolDef def : client.tools()) {
                String safeTool = NormalizeMcpName.normalize(def.name());
                String prefixedName = "mcp__" + safeServer + "__" + safeTool;
                String schemaJson = schemaToJson(def.inputSchema());
                ToolDefinition spec = ToolDefinition.builder()
                        .name(prefixedName)
                        .description(def.description() == null ? "" : def.description())
                        .inputSchema(schemaJson)
                        .build();
                specs.add(spec);

                MCPClient finalClient = client;
                String originalName = def.name();
                handlers.put(prefixedName, args -> finalClient.callTool(originalName, args));
            }
        }
        return new Pool(specs, handlers);
    }

    private static String schemaToJson(Map<String, Object> raw) {
        if (raw == null || raw.isEmpty()) {
            return "{\"type\":\"object\",\"properties\":{},\"required\":[]}";
        }
        try {
            return new ObjectMapper().writeValueAsString(raw);
        } catch (Exception e) {
            return "{\"type\":\"object\",\"properties\":{},\"required\":[]}";
        }
    }
}
