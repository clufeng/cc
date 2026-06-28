package com.hb.cc.springai;

import java.util.Map;

/**
 * Functional interface for tool handlers. The Spring AI port keeps
 * the same dispatch model as the langchain4j s20 port: each tool is
 * a function from a {@code Map<String, Object>} of arguments (parsed
 * from the model's JSON tool-call arguments) to a string result that
 * is fed back to the model.
 *
 * <p>Mirrors {@code s20.ToolHandler} but does not depend on any
 * langchain4j types.
 */
@FunctionalInterface
public interface ToolHandler {
    String execute(Map<String, Object> args);
}
