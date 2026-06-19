package com.hb.cc.s11;

import dev.langchain4j.agent.tool.ToolSpecification;
import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.data.message.ChatMessage;
import dev.langchain4j.model.anthropic.AnthropicStreamingChatModel;
import dev.langchain4j.model.chat.StreamingChatModel;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * s11: System Prompt — runtime assembly.
 *
 * <p>The Python teaching example reduces the agent to a minimal 3-tool
 * shell to focus on the prompt-assembly mechanism. The Java port follows
 * the same minimalism.
 */
public final class Main {

    private static final String ESC = String.valueOf((char) 27);
    private static final String CYAN = ESC + "[36m";
    private static final String RESET = ESC + "[0m";

    /** Anthropic extended thinking budget. */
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

        // s11: build the four-section prompt template
        Map<String, String> sections = new LinkedHashMap<>();
        sections.put("identity", "You are a coding agent. Act, don't explain.");
        sections.put("tools", "Available tools: bash, read_file, write_file.");
        sections.put("workspace", "Working directory: " + workdir);
        sections.put("memory", "Relevant memories:\n%s");
        SystemPromptBuilder promptBuilder = new SystemPromptBuilder(sections);

        List<ToolSpecification> specs = Tools.specifications();
        Map<String, ToolHandler> handlers = Tools.handlers(workdir);

        String fallbackModelId = System.getenv("FALLBACK_MODEL_ID");

        AgentLoop agent = new AgentLoop(model, promptBuilder, workdir, specs, handlers,
                fallbackModelId, AgentLoop.DEFAULT_MAX_TOKENS);

        System.out.println("s11: Error Recovery — three recovery paths + exponential backoff");
        if (fallbackModelId != null && !fallbackModelId.isBlank()) {
            System.out.println("Fallback model (after 3x 529): " + fallbackModelId);
        }
        System.out.println("Type a question and hit enter. Type q to quit.\n");

        List<ChatMessage> history = new ArrayList<>();
        try (BufferedReader in = new BufferedReader(new InputStreamReader(System.in, StandardCharsets.UTF_8))) {
            while (true) {
                System.out.print(CYAN + "s11 >> " + RESET);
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
