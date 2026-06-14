package com.hb.cc.s02;

import dev.langchain4j.agent.tool.ToolSpecification;
import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.data.message.ChatMessage;
import dev.langchain4j.data.message.SystemMessage;
import dev.langchain4j.model.anthropic.AnthropicChatModel;
import dev.langchain4j.model.chat.ChatModel;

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
 * s02: Tool Use — REPL entry point.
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
 * same dispatch map, same {@code while(true)} loop.
 */
public final class Main {

    private static final String ESC = String.valueOf((char) 27);
    private static final String CYAN = ESC + "[36m";
    private static final String RESET = ESC + "[0m";


    private Main() {}

    public static void main(String[] args) throws IOException {
        Path workdir = Paths.get("").toAbsolutePath();

        String apiKey = required("ANTHROPIC_API_KEY");
        String modelId = required("MODEL_ID");
        String baseUrl = System.getenv("ANTHROPIC_BASE_URL");

        AnthropicChatModel.AnthropicChatModelBuilder modelBuilder = AnthropicChatModel.builder()
                .apiKey(apiKey)
                .modelName(modelId)
                .maxTokens(8000);
        if (baseUrl != null && !baseUrl.isBlank()) {
            modelBuilder.baseUrl(baseUrl);
        }
        ChatModel model = modelBuilder.build();

        SystemMessage system = SystemMessage.from(
                "You are a coding agent at " + workdir + ". Use tools to solve tasks. Act, don't explain.");

        List<ToolSpecification> specs = Tools.specifications();
        Map<String, ToolHandler> handlers = Tools.handlers(workdir);

        AgentLoop agent = new AgentLoop(model, system, specs, handlers);

        System.out.println("s02: Tool Use — s01 + 4 more tools");
        System.out.println("Type a question and hit enter. Type q to quit.\n");

        List<ChatMessage> history = new ArrayList<>();
        try (BufferedReader in = new BufferedReader(new InputStreamReader(System.in, StandardCharsets.UTF_8))) {
            while (true) {
                System.out.print(CYAN + "s02 >> " + RESET);
                String line = in.readLine();
                if (line == null) break;
                String query = line.strip();
                if (query.isEmpty() || query.equalsIgnoreCase("q") || query.equalsIgnoreCase("exit")) {
                    break;
                }

                AiMessage reply = agent.ask(history, query);
                if (reply != null && reply.text() != null && !reply.text().isBlank()) {
                    System.out.println(reply.text());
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
