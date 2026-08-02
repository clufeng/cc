package com.hb.cc.springai;

import org.springframework.ai.anthropic.AnthropicChatModel;
import org.springframework.ai.anthropic.AnthropicChatOptions;
import org.springframework.ai.anthropic.api.AnthropicApi;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.ai.chat.model.ChatModel;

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
import java.util.concurrent.locks.ReentrantLock;

/**
 * Spring AI port of s20: Comprehensive Agent.
 *
 * <p>Wires the same set of tools (27 Lead tools in the s20 port)
 * into a Spring AI {@link ChatModel} driven by an {@link AgentLoop}
 * that includes:
 *
 * <ul>
 *   <li>{@link Compactor} — layered compaction (micro + snip)</li>
 *   <li>{@link Recovery#withRetry} — 3-attempt retry on 429/529,
 *       fallback model swap on 2 consecutive 529s</li>
 *   <li>{@link TodoTracker} — rounds-since-todo nudge every 3 turns</li>
 *   <li>{@link SkillRegistry} — {@code load_skill} tool backed by a
 *       {@code <workdir>/skills/<name>/SKILL.md} directory scan</li>
 *   <li>{@link SubAgent} — one-shot {@code task} tool</li>
 *   <li>{@code compact} tool short-circuit inside the agent loop</li>
 *   <li>{@code edit_file} and {@code glob} tools added in s20</li>
 *   <li>MCP support (s19): {@code connect_mcp}, dynamic MCP tool pool</li>
 *   <li>Cron scheduler (s14): cron jobs wake the agent when queued</li>
 *   <li>Task board (s12): list/claim/complete tasks</li>
 *   <li>Agent teams (s15-s17): spawn teammates, message passing</li>
 *   <li>Worktrees (s18): git worktree management per task</li>
 * </ul>
 *
 * <p>Build/run:
 * <pre>
 * export ANTHROPIC_API_KEY=sk-ant-...
 * export ANTHROPIC_MODEL=claude-sonnet-4-6
 * mvn -q exec:java -Dexec.mainClass=com.hb.cc.springai.Main
 * </pre>
 */
public final class Main {

    private static final String ESC = String.valueOf((char) 27);
    private static final String CYAN = ESC + "[36m";
    private static final String RESET = ESC + "[0m";
    private static final String LEAD_NAME = "lead";

    private Main() {}

    public static void main(String[] args) throws IOException {
        Path workdir = Paths.get("").toAbsolutePath();

        // ── OpenTelemetry bootstrap ────────────────────────────────────────
        Telemetry.init();
        Runtime.getRuntime().addShutdownHook(new Thread(Telemetry::shutdown));

        String apiKey = required("ANTHROPIC_API_KEY");
        String modelId = System.getenv().getOrDefault(
                "ANTHROPIC_MODEL", "claude-sonnet-4-6");
        String fallbackModelId = System.getenv("FALLBACK_MODEL_ID");
        String baseUrl = System.getenv("ANTHROPIC_BASE_URL");

        AnthropicChatOptions defaultOptions = AnthropicChatOptions.builder()
                .model(modelId)
                .maxTokens(16000)
                .thinking(AnthropicApi.ThinkingType.ENABLED, 10000)
                .build();
        org.springframework.ai.anthropic.api.AnthropicApi.Builder apiBuilder =
                org.springframework.ai.anthropic.api.AnthropicApi.builder().apiKey(apiKey);
        if (baseUrl != null && !baseUrl.isBlank()) {
            apiBuilder.baseUrl(baseUrl);
        }
        ChatModel chatModel = AnthropicChatModel.builder()
                .anthropicApi(apiBuilder.build())
                .defaultOptions(defaultOptions)
                .build();

        Map<String, String> sections = new LinkedHashMap<>();
        sections.put("identity", "You are a coding agent. Act, don't explain.");
        sections.put("tools", "Available tools: %s.");
        sections.put("workspace", "Working directory: " + workdir);
        sections.put("memory", "Relevant memories:\n%s");
        SystemPromptBuilder promptBuilder = new SystemPromptBuilder(sections);

        // s14: cron scheduler with durable persistence
        Path durablePath = workdir.resolve(".scheduled_tasks.json");
        CronScheduler scheduler = new CronScheduler(durablePath);

        // s15-s17: message bus, teammate registry, protocol registry
        Path mailboxDir = workdir.resolve(".mailboxes");
        MessageBus bus = new MessageBus(mailboxDir);
        TeammateRegistry teammateRegistry = new TeammateRegistry();
        ProtocolRegistry protocolRegistry = new ProtocolRegistry();

        // s12: task store
        TaskStore taskStore = new TaskStore(workdir);

        // s18: worktree registry
        WorktreeRegistry worktreeRegistry = new WorktreeRegistry(workdir);

        // s19: MCP registry
        McpRegistry mcpRegistry = new McpRegistry();

        // s20: skill registry scans <workdir>/skills/ at startup
        SkillRegistry skillRegistry = new SkillRegistry(workdir.resolve("skills"));
        // s20: todo tracker for round-nudge
        TodoTracker todoTracker = new TodoTracker();
        // Memory: persistent cross-session memory system
        MemoryConfig memoryConfig = MemoryConfig.defaults(workdir);
        Memory memory = new Memory(memoryConfig, chatModel);

        // Wire the 4 delegate-based tools
        Tools.setCompactDelegate(focus -> "[Compacted]\n\n[summary elided]");
        Tools.setTodoDelegate(todoTracker::validateAndUpdateString);
        Tools.setSkillDelegate(skillRegistry::loadSkill);
        Tools.setTaskDelegate(description -> SubAgent.spawn(
                description, chatModel, workdir, Tools.handlers(workdir)));

        // 9 file/shell/skill/todo/compact/task + 5 task + 3 cron
        // + 3 team + 3 protocol + 3 worktree + 1 connect_mcp = 27
        List<org.springframework.ai.tool.definition.ToolDefinition> builtinSpecs = new ArrayList<>();
        builtinSpecs.addAll(Tools.specifications());
        builtinSpecs.addAll(TaskTools.specifications());
        builtinSpecs.addAll(Tools.cronSpecifications());
        builtinSpecs.addAll(TeamTools.specifications());
        builtinSpecs.addAll(ProtocolTools.specifications());
        builtinSpecs.addAll(WorktreeTools.specifications());
        builtinSpecs.addAll(MCPTools.specifications());

        Map<String, ToolHandler> builtinHandlers = new LinkedHashMap<>();
        builtinHandlers.putAll(Tools.handlers(workdir));
        builtinHandlers.putAll(TaskTools.handlers(taskStore));
        builtinHandlers.putAll(Tools.cronHandlers(scheduler));
        builtinHandlers.putAll(TeamTools.handlers(chatModel, workdir, bus, teammateRegistry, LEAD_NAME));
        builtinHandlers.putAll(ProtocolTools.handlers(protocolRegistry, bus, LEAD_NAME));
        builtinHandlers.putAll(WorktreeTools.handlers(worktreeRegistry, taskStore));
        builtinHandlers.putAll(MCPTools.handlers(mcpRegistry));

        McpToolAssembler.Pool initialPool = McpToolAssembler.assemble(
                builtinSpecs, builtinHandlers, mcpRegistry);

        BackgroundTasks bgTasks = new BackgroundTasks();
        ReentrantLock agentLock = new ReentrantLock();

        // rebuild pool when MCP tools are connected
        AgentLoop[] agentRef = new AgentLoop[1];
        Runnable rebuildPool = () -> {
            McpToolAssembler.Pool pool = McpToolAssembler.assemble(
                    builtinSpecs, builtinHandlers, mcpRegistry);
            if (agentRef[0] != null) {
                agentRef[0].setToolSpecs(pool.specs());
                agentRef[0].setHandlers(pool.handlers());
            }
        };

        agentRef[0] = new AgentLoop(chatModel, promptBuilder, workdir,
                initialPool.specs(), initialPool.handlers());
        agentRef[0].setTodoTracker(todoTracker);
        agentRef[0].setMemory(memory);
        AgentLoop agent = agentRef[0];

        System.out.println("springai: s20 port using Spring AI 1.1.8 — "
                + "27 Lead tools, skill registry, todo nudge, layered compaction, memory");
        System.out.println("Task directory: " + taskStore.tasksDir());
        System.out.println("Worktrees dir:  " + worktreeRegistry.worktreesDir());
        System.out.println("Scheduled jobs: " + durablePath);
        System.out.println("Mailbox dir:    " + mailboxDir);
        System.out.println("Skills dir:     " + workdir.resolve("skills"));
        System.out.println("Memory dir:     " + memoryConfig.memoryDir());
        System.out.println("Type a question and hit enter. Type q to quit.\n");

        List<org.springframework.ai.chat.messages.Message> history = new ArrayList<>();

        scheduler.start();
        CronQueueProcessor processor = new CronQueueProcessor(
                scheduler, agentLock,
                () -> history,
                hist -> {
                    if (hist == null) return;
                    agent.run(hist);
                });
        processor.start();

        try (BufferedReader in = new BufferedReader(new InputStreamReader(System.in, StandardCharsets.UTF_8))) {
            while (true) {
                System.out.print(CYAN + "springai >> " + RESET);
                String line = in.readLine();
                if (line == null) break;
                String query = line.strip();
                if (query.isEmpty() || query.equalsIgnoreCase("q") || query.equalsIgnoreCase("exit")) {
                    break;
                }
                history.add(UserMessage.builder().text(query).build());
                AssistantMessage reply = agent.run(history);
                // streaming already printed the response; just add a blank line
                System.out.println();
            }
        }

        processor.shutdown();
        scheduler.shutdown();
        Telemetry.shutdown();
    }

    private static String required(String name) {
        String v = System.getenv(name);
        if (v == null || v.isBlank()) {
            throw new IllegalStateException("Missing required environment variable: " + name);
        }
        return v;
    }
}