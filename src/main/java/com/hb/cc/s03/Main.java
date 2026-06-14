package com.hb.cc.s03;

import dev.langchain4j.agent.tool.ToolSpecification;
import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.data.message.ChatMessage;
import dev.langchain4j.data.message.SystemMessage;
import dev.langchain4j.model.anthropic.AnthropicStreamingChatModel;
import dev.langchain4j.model.chat.StreamingChatModel;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * s02: Tool Use — REPL entry point (streaming).
 *
 * <p>Run with: {@code mvn -q exec:java -Dexec.mainClass=com.hb.cc.s02.Main}
 *
 * <p>Required environment variables:
 * <ul>
 *   <li>{@code ANTHROPIC_API_KEY} — your Anthropic key</li>
 *   <li>{@code MODEL_ID} — e.g. {@code claude-sonnet-4-6}</li>
 *   <li>{@code ANTHROPIC_BASE_URL} — optional, defaults to the public endpoint</li>
 * </ul>
 *
 * <p>Functional parity with the Python s02 teaching example: same five tools,
 * same dispatch map, same {@code while(true)} loop. This Java variant streams
 * tokens to stdout as they arrive and renders the model's thinking dimmed.
 */
public final class Main {

    private static final String ESC = String.valueOf((char) 27);
    private static final String CYAN = ESC + "[36m";
    private static final String RESET = ESC + "[0m";

    /** Anthropic extended thinking budget. ~2k tokens is plenty for s02-shaped tasks. */
    private static final int THINKING_BUDGET_TOKENS = 2000;

    private Main() {}

    public static void main(String[] args) throws IOException {
        Path workdir = Paths.get("").toAbsolutePath();

        String apiKey = required("ANTHROPIC_API_KEY");
        String modelId = required("MODEL_ID");
        String baseUrl = System.getenv("ANTHROPIC_BASE_URL");

        AnthropicStreamingChatModel.AnthropicStreamingChatModelBuilder modelBuilder =
                AnthropicStreamingChatModel.builder()
                        .apiKey(apiKey)
                        .modelName(modelId)
                        .maxTokens(8000)
                        .thinkingType("enabled")
                        .thinkingBudgetTokens(THINKING_BUDGET_TOKENS)
                        .returnThinking(true)
                        .sendThinking(true);
        if (baseUrl != null && !baseUrl.isBlank()) {
            modelBuilder.baseUrl(baseUrl);
        }
        StreamingChatModel model = modelBuilder.build();

        SystemMessage system = SystemMessage.from(
                "You are a coding agent at " + workdir +
                ". All destructive operations require user approval. Use tools to solve tasks. Act, don't explain.");

        List<ToolSpecification> specs = Tools.specifications();
        Map<String, ToolHandler> handlers = Tools.handlers(workdir);

        // s03: build the permission pipeline
        Permission permission = new Permission(workdir);

        AgentLoop agent = new AgentLoop(model, system, specs, handlers, permission);

        System.out.println("s03: Permission — tool dispatch gated by a three-stage safety check");
        System.out.println("Type a question and hit enter. Type q to quit.\n");

        List<ChatMessage> history = new ArrayList<>();
        try (BufferedReader in = new BufferedReader(new InputStreamReader(System.in, StandardCharsets.UTF_8))) {
            while (true) {
                System.out.print(CYAN + "s03 >> " + RESET);
                String line = in.readLine();
                if (line == null) break;
                String query = line.strip();
                if (query.isEmpty() || query.equalsIgnoreCase("q") || query.equalsIgnoreCase("exit")) {
                    break;
                }

                // Streaming already printed the model's output as it arrived,
                // so we don't print reply.text() again here — that would duplicate.
                AiMessage reply = agent.ask(history, query);
                if (reply == null) {
                    System.out.println("(no reply)");
                }
                System.out.println();
            }
        }
    }

    private static String required(String name) {
        String v = System.getenv(name);
        if (v == null || v.isBlank()) {
            throw new IllegalStateException("Missing required environment variable: " + name);
        }
        return v;
    }
}

