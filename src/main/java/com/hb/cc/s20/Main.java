package com.hb.cc.s20;

import dev.langchain4j.agent.tool.ToolSpecification;
import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.data.message.ChatMessage;
import dev.langchain4j.data.message.UserMessage;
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
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.locks.ReentrantLock;

/**
 * s20: Comprehensive Agent — wires together every prior mechanism
 * (tools, permissions, hooks, todo, sub-agent, skills, compaction,
 * memory, prompt assembly, error recovery, task graph, background
 * tasks, cron, teams, protocols, autonomous agents, worktrees,
 * MCP) into a single harness loop.
 *
 * <p>Builds on s19's 21 Lead tools + 8 teammate sub-tools. s20
 * adds 6 more Lead tools ({@code edit_file}, {@code glob},
 * {@code compact}, {@code todo_write}, {@code load_skill},
 * {@code task}) for a total of 27 Lead tools.
 *
 * <p>New orchestration: {@link Compactor} runs cheap layered
 * compaction (tool_result_budget → snip → micro) before every
 * model call; if the conversation still exceeds
 * {@link Compactor#CONTEXT_LIMIT} a model-call summary replaces
 * the history. {@link Recovery#withRetry} wraps the model call
 * with 3-attempt retry on 429/529 and a fallback model swap on 2
 * consecutive 529s. A {@link TodoTracker} nudges the model every
 * 3 turns without a {@code todo_write}.
 *
 * <p>Concurrency: a single {@link ReentrantLock} guards the agent
 * turn. The REPL thread acquires it for each user turn; the
 * {@link CronQueueProcessor} uses non-blocking tryLock to deliver
 * cron-fired work when idle; teammates run in their own daemon
 * threads. The Lead's inbox is drained between user turns (NOT
 * inside the agent loop).
 */
public final class Main {

    private static final String ESC = String.valueOf((char) 27);
    private static final String CYAN = ESC + "[36m";
    private static final String RESET = ESC + "[0m";

    private static final int THINKING_BUDGET_TOKENS = 2000;
    private static final String LEAD_NAME = "lead";

    private Main() {}

    public static void main(String[] args) throws IOException {
        Path workdir = Paths.get("").toAbsolutePath();

        String apiKey = required("ANTHROPIC_API_KEY");
        String modelId = required("MODEL_ID");
        String fallbackModelId = System.getenv("FALLBACK_MODEL_ID");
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
        StreamingChatModel streamingModel = modelBuilder.build();
        // The sub-agent tool uses a non-streaming ChatModel wrapper.
        // We use a wrapper that calls the same underlying model.
        ChatModel chatModel = new StreamingToChatModelAdapter(streamingModel);

        Map<String, String> sections = new LinkedHashMap<>();
        sections.put("identity", "You are a coding agent. Act, don't explain.");
        sections.put("tools", "Available tools: %s.");
        sections.put("workspace", "Working directory: " + workdir);
        sections.put("memory", "Relevant memories:\n%s");
        SystemPromptBuilder promptBuilder = new SystemPromptBuilder(sections);

        Path durablePath = workdir.resolve(".scheduled_tasks.json");
        CronScheduler scheduler = new CronScheduler(durablePath);

        Path mailboxDir = workdir.resolve(".mailboxes");
        MessageBus bus = new MessageBus(mailboxDir);
        TeammateRegistry registry = new TeammateRegistry();
        ProtocolRegistry protocolRegistry = new ProtocolRegistry();

        TaskStore taskStore = new TaskStore(workdir);
        WorktreeRegistry worktreeRegistry = new WorktreeRegistry(workdir);

        McpRegistry mcpRegistry = new McpRegistry();

        // s20: skill registry scans <workdir>/skills/ at startup.
        SkillRegistry skillRegistry = new SkillRegistry(workdir.resolve("skills"));
        // s20: todo tracker for round-nudge.
        TodoTracker todoTracker = new TodoTracker();
        // s20: persistent memory system.
        MemoryConfig memoryConfig = MemoryConfig.defaults(workdir);
        Memory memory = new Memory(memoryConfig, chatModel);

        // s20: wire the 4 new delegate-based tools (compact, todo_write,
        // load_skill, task). compact needs the chatModel for the
        // summary; todo_write needs the tracker; load_skill needs the
        // registry; task needs the sub-agent dispatcher.
        Tools.setCompactDelegate(focus -> {
            // The compact history call is wrapped in the
            // Compactor helper which is called from inside Main.
            // We delegate to a static method on Compactor that
            // takes the chat model for the summary call.
            // History is mutated in place by the AgentLoop.
            // This delegate is only used for the tool's return
            // value (which the model sees as the tool_result).
            return "[Compacted]\n\n[summary elided]";
        });
        Tools.setTodoDelegate(todoTracker::validateAndUpdateString);
        Tools.setSkillDelegate(skillRegistry::loadSkill);
        Tools.setTaskDelegate(description -> SubAgent.spawn(
                description, chatModel, workdir, Tools.handlers(workdir)));

        // 9 file/shell/skill/todo/compact/task + 5 task + 3 cron
        // + 3 team + 3 protocol + 3 worktree + 1 connect_mcp = 27
        List<ToolSpecification> builtinSpecs = new ArrayList<>();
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
        builtinHandlers.putAll(TeamTools.handlers(streamingModel, workdir, bus, registry, LEAD_NAME));
        builtinHandlers.putAll(ProtocolTools.handlers(protocolRegistry, bus, LEAD_NAME));
        builtinHandlers.putAll(WorktreeTools.handlers(worktreeRegistry, taskStore));
        builtinHandlers.putAll(MCPTools.handlers(mcpRegistry));

        McpToolAssembler.Pool initialPool = McpToolAssembler.assemble(
                builtinSpecs, builtinHandlers, mcpRegistry);

        BackgroundTasks bgTasks = new BackgroundTasks();
        ReentrantLock agentLock = new ReentrantLock();

        AgentLoop[] agentRef = new AgentLoop[1];
        Runnable rebuildPool = () -> {
            McpToolAssembler.Pool pool = McpToolAssembler.assemble(
                    builtinSpecs, builtinHandlers, mcpRegistry);
            if (agentRef[0] != null) {
                agentRef[0].setToolSpecs(pool.specs());
                agentRef[0].setHandlers(pool.handlers());
            }
        };

        agentRef[0] = new AgentLoop(streamingModel, promptBuilder, workdir,
                initialPool.specs(), initialPool.handlers(), bgTasks,
                scheduler, agentLock, bus, protocolRegistry, LEAD_NAME,
                rebuildPool);
        agentRef[0].setTodoTracker(todoTracker);
        agentRef[0].setMemory(memory);
        AgentLoop agent = agentRef[0];

        System.out.println("s20: Comprehensive Agent -- 27 Lead tools, "
                + "skill registry, todo nudge, layered compaction, memory");
        System.out.println("Task directory: " + taskStore.tasksDir());
        System.out.println("Worktrees dir:  " + worktreeRegistry.worktreesDir());
        System.out.println("Scheduled jobs: " + durablePath);
        System.out.println("Mailbox dir:    " + mailboxDir);
        System.out.println("Skills dir:     " + workdir.resolve("skills"));
        System.out.println("Memory dir:     " + memoryConfig.memoryDir());
        System.out.println("Type a question and hit enter. Type q to quit.\n");

        List<ChatMessage> history = new ArrayList<>();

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
                System.out.print(CYAN + "s20 >> " + RESET);
                String line = in.readLine();
                if (line == null) break;
                String query = line.strip();
                if (query.isEmpty() || query.equalsIgnoreCase("q") || query.equalsIgnoreCase("exit")) {
                    break;
                }

                agent.consumeInbox(history);

                history.add(UserMessage.from(query));
                agentLock.lock();
                AiMessage reply;
                try {
                    reply = agent.run(history);
                } finally {
                    agentLock.unlock();
                }
                if (reply != null && reply.text() != null && !reply.text().isBlank()) {
                    System.out.println(reply.text());
                }
                System.out.println();
            }
        } finally {
            processor.shutdown();
            scheduler.shutdown();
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
