package com.hb.cc.s19;

import dev.langchain4j.agent.tool.ToolSpecification;
import dev.langchain4j.model.chat.request.json.JsonBooleanSchema;
import dev.langchain4j.model.chat.request.json.JsonIntegerSchema;
import dev.langchain4j.model.chat.request.json.JsonNumberSchema;
import dev.langchain4j.model.chat.request.json.JsonObjectSchema;
import dev.langchain4j.model.chat.request.json.JsonSchemaElement;
import dev.langchain4j.model.chat.request.json.JsonStringSchema;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * s19: assemble the Lead's tool pool from builtin tools + all
 * currently-connected MCP servers' tools.
 *
 * <p>MCP tools are renamed to {@code mcp__<safeServer>__<safeTool>}
 * where {@code safeX = NormalizeMcpName.normalize(x)}. Both server
 * and tool names pass through normalization to defend against
 * injection (e.g. a server named {@code "evil__server"} trying to
 * impersonate another server's namespace).
 *
 * <p>The returned handler for each MCP tool captures
 * {@code (client, originalName)} so the lookup at call time goes
 * back to the underlying {@link MCPClient#callTool} — never to the
 * prefixed name.
 *
 * <p>Callers should re-invoke this every turn (or specifically after
 * a {@code connect_mcp} dispatch) so newly-connected servers' tools
 * appear in the Lead's next model call.
 */
public final class McpToolAssembler {

    private McpToolAssembler() {}

    /**
     * Immutable bundle of the assembled tool pool — the spec list
     * for the model and the handler map for dispatch.
     */
    public record Pool(
            List<ToolSpecification> specs,
            Map<String, ToolHandler> handlers) {}

    /**
     * Build the combined pool. The {@code builtinSpecs} and
     * {@code builtinHandlers} are copied (so the originals are not
     * mutated by future assemble calls).
     */
    public static Pool assemble(List<ToolSpecification> builtinSpecs,
                                Map<String, ToolHandler> builtinHandlers,
                                McpRegistry registry) {
        List<ToolSpecification> specs = new ArrayList<>(builtinSpecs);
        Map<String, ToolHandler> handlers = new LinkedHashMap<>(builtinHandlers);

        for (String serverName : registry.names()) {
            MCPClient client = registry.get(serverName);
            if (client == null) continue;
            String safeServer = NormalizeMcpName.normalize(serverName);
            for (McpToolDef def : client.tools()) {
                String safeTool = NormalizeMcpName.normalize(def.name());
                String prefixedName = "mcp__" + safeServer + "__" + safeTool;

                JsonObjectSchema params = convertSchema(def.inputSchema());
                ToolSpecification spec = ToolSpecification.builder()
                        .name(prefixedName)
                        .description(def.description() == null ? "" : def.description())
                        .parameters(params)
                        .build();
                specs.add(spec);

                final MCPClient finalClient = client;
                final String originalName = def.name();
                handlers.put(prefixedName,
                        args -> finalClient.callTool(originalName, args));
            }
        }
        return new Pool(specs, handlers);
    }

    /**
     * Convert a plain JSON Schema Map (as returned by MCP servers)
     * into a langchain4j {@link JsonObjectSchema}. Falls back to
     * {@code JsonStringSchema} for unknown property types — defensive
     * for servers that don't match the basic shape we expect.
     */
    @SuppressWarnings("unchecked")
    private static JsonObjectSchema convertSchema(Map<String, Object> raw) {
        if (raw == null || raw.isEmpty()) {
            return JsonObjectSchema.builder().build();
        }
        JsonObjectSchema.Builder b = JsonObjectSchema.builder();
        Object propsObj = raw.get("properties");
        if (propsObj instanceof Map<?, ?> props) {
            for (Map.Entry<?, ?> e : props.entrySet()) {
                String key = e.getKey().toString();
                JsonSchemaElement schema = convertProperty(e.getValue());
                b.addProperty(key, schema);
            }
        }
        Object reqObj = raw.get("required");
        if (reqObj instanceof List<?> req) {
            List<String> reqList = new ArrayList<>();
            for (Object r : req) {
                if (r != null) reqList.add(r.toString());
            }
            if (!reqList.isEmpty()) {
                b.required(reqList.toArray(new String[0]));
            }
        }
        return b.build();
    }

    private static JsonSchemaElement convertProperty(Object propSchema) {
        if (!(propSchema instanceof Map<?, ?> m)) {
            return JsonStringSchema.builder().build();
        }
        Object typeObj = m.get("type");
        if (typeObj == null) {
            return JsonStringSchema.builder().build();
        }
        String type = typeObj.toString();
        return switch (type) {
            case "boolean" -> JsonBooleanSchema.builder().build();
            case "integer" -> JsonIntegerSchema.builder().build();
            case "number" -> JsonNumberSchema.builder().build();
            default -> JsonStringSchema.builder().build();
        };
    }
}