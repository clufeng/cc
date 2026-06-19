package com.hb.cc.s19;

import java.util.Map;

/**
 * s19: one tool definition as returned by an MCP server's
 * {@code tools/list} response.
 *
 * <p>Mirrors the Python's wire-format dict:
 * <pre>
 * {"name": "search", "description": "...", "inputSchema": {...}}
 * </pre>
 * We keep the schema as a plain Map here; the assembler converts
 * it to langchain4j's {@code JsonObjectSchema} at pool-build time.
 *
 * @param name        tool name (will be normalized before use)
 * @param description human-readable description; may include
 *                    {@code (readOnly)} / {@code (destructive)}
 *                    annotations as plain text
 * @param inputSchema JSON Schema describing the tool's arguments;
 *                    keys are {@code "type"}, {@code "properties"},
 *                    {@code "required"}
 */
public record McpToolDef(
        String name,
        String description,
        Map<String, Object> inputSchema) {
}