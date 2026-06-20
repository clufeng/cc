package com.hb.cc.s20;

/**
 * Functional interface for tool handlers.
 *
 * Each tool is a function that takes a map of arguments (parsed from the
 * model's JSON tool_use arguments) and returns a string result that is fed
 * back to the model.
 *
 * Mirrors the Python {@code TOOL_HANDLERS} dispatch dict in s02:
 * <pre>
 * TOOL_HANDLERS = {"bash": run_bash, "read_file": run_read, ...}
 * </pre>
 */
@FunctionalInterface
public interface ToolHandler {
    String execute(java.util.Map<String, Object> args);
}
