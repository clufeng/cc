package com.hb.cc.s09;

import dev.langchain4j.agent.tool.ToolSpecification;
import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.data.message.ChatMessage;
import dev.langchain4j.data.message.SystemMessage;
import dev.langchain4j.data.message.ToolExecutionResultMessage;
import dev.langchain4j.model.anthropic.AnthropicChatModel;
import dev.langchain4j.model.anthropic.AnthropicStreamingChatModel;
import dev.langchain4j.model.chat.ChatModel;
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

        // s07: scan skills/ at startup and inject the catalog into SYSTEM
        SkillRegistry skills = new SkillRegistry(workdir.resolve("skills"));
        String catalog = skills.catalog();

        SystemMessage system = SystemMessage.from(
                "You are a coding agent at " + workdir +
                ". For complex sub-problems, use the task tool to spawn a subagent. " +
                "Before starting any multi-step task, use todo_write to plan your steps. " +
                "Update status as you go. All destructive operations require user approval. " +
                "Use tools to solve tasks. Act, don't explain.\n\n" +
                "Skills available:\n" + catalog + "\n" +
                "Use load_skill to get full details when needed.");

        // s05: shared todo state
        TodoState todoState = new TodoState();

        // s04: build the hook registry with the four default hooks
        HookRegistry hooks = buildDefaultHooks(workdir);

        // s06: build the sub-agent (uses the same hooks for PreToolUse)
        SystemMessage subSystem = SystemMessage.from(
                "You are a sub-agent at " + workdir +
                ". Complete the task you were given, then return a concise summary. " +
                "Do not delegate further.");
        Subagent subagent = new Subagent(
                model,
                subSystem,
                Tools.subSpecifications(),
                Tools.handlers(workdir, todoState),
                hooks);

        List<ToolSpecification> specs = Tools.specifications();
        Map<String, ToolHandler> handlers = Tools.handlers(workdir, todoState, subagent, skills);

        AgentLoop agent = new AgentLoop(model, system, specs, handlers, hooks);

        // s08: build the Compactor. The L4 summary is a single non-streaming
        // call, so we use a separate non-streaming AnthropicChatModel for it.
        // The streaming model is reserved for the main agent loop's
        // incremental output.
        AnthropicChatModel.AnthropicChatModelBuilder nonStreamingBuilder =
                AnthropicChatModel.builder()
                        .apiKey(apiKey)
                        .modelName(modelId)
                        .maxTokens(2000);
        if (baseUrl != null && !baseUrl.isBlank()) {
            nonStreamingBuilder.baseUrl(baseUrl);
        }
        ChatModel nonStreamingModel = nonStreamingBuilder.build();

        Compactor compactor = new Compactor(
                CompactorConfig.defaults(workdir),
                nonStreamingModel);
        agent.setCompactor(compactor);

        // s09: build the Memory store. Uses a non-streaming model for
        // extraction and consolidation (these are single LLM calls).
        Memory memory = new Memory(MemoryConfig.defaults(workdir), nonStreamingModel);
        agent.setMemory(memory);

        // s09: build the system message once with the current memory
        // index. The Python teaching example does this once per user
        // turn so the index can be updated between turns.
        agent.rebuildSystemWithMemory(
                "You are a coding agent at " + workdir + ".");

        System.out.println("s09: Memory — persistent cross-session knowledge");
        System.out.println("Type a question and hit enter. Type q to quit.\n");

        List<ChatMessage> history = new ArrayList<>();
        try (BufferedReader in = new BufferedReader(new InputStreamReader(System.in, StandardCharsets.UTF_8))) {
            while (true) {
                System.out.print(CYAN + "s09 >> " + RESET);
                String line = in.readLine();
                if (line == null) break;
                String query = line.strip();
                if (query.isEmpty() || query.equalsIgnoreCase("q") || query.equalsIgnoreCase("exit")) {
                    break;
                }

                // s04: trigger UserPromptSubmit before the LLM round
                hooks.triggerUserPromptSubmit(query);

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

    /**
     * Wire the four default hooks matching the Python s04 teaching example:
     *   PreToolUse:  log_hook (echo the call), Permission pipeline
     *   PostToolUse: large_output_hook (warn when > 100k chars)
     *   Stop:        summary_hook (count tool results)
     *   UserPromptSubmit: context_inject_hook (echo the query is on the way)
     */
    private static HookRegistry buildDefaultHooks(Path workdir) {
        HookRegistry hooks = new HookRegistry();

        // s03 permission logic, now a hook
        Permission permission = new Permission(workdir);
        hooks.register(Hooks.Event.PreToolUse, permission);

        // log every tool call (pre-execution)
        hooks.register(Hooks.Event.PreToolUse, (Hooks.PreToolUseHook) (name, args) -> {
            System.out.println(ESC + "[90m[HOOK] " + name + "(" + args + ")" + RESET);
            return null;
        });

        // warn on large outputs (post-execution)
        hooks.register(Hooks.Event.PostToolUse, (Hooks.PostToolUseHook) (name, args, output) -> {
            if (output != null && output.length() > 100_000) {
                System.out.println(ESC + "[33m[HOOK] ⚠ Large output from " + name
                        + ": " + output.length() + " chars" + RESET);
            }
        });

        // summarize on stop
        hooks.register(Hooks.Event.Stop, (Hooks.StopHook) history -> {
            long toolCount = history.stream()
                    .filter(m -> m instanceof ToolExecutionResultMessage)
                    .count();
            System.out.println(ESC + "[90m[HOOK] Stop: session used "
                    + toolCount + " tool calls" + RESET);
            return null;
        });

        // log on every user prompt
        hooks.register(Hooks.Event.UserPromptSubmit,
                (Hooks.UserPromptSubmitHook) q ->
                        System.out.println(ESC + "[90m[HOOK] UserPromptSubmit: \"" + q + "\"" + RESET));

        return hooks;
    }
}

