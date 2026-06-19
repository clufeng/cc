package com.hb.cc.s19;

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
import java.util.concurrent.locks.ReentrantLock;

/**
 * s18: Worktree Isolation -- per-task git worktrees with task
 * binding, lifecycle audit log, and per-teammate cwd switching.
 *
 * <p>Builds on s17's 17 Lead tools + 8 teammate sub-tools and adds
 * 3 new Lead tools ({@code create_worktree}, {@code remove_worktree},
 * {@code keep_worktree}) for a total of 20 Lead tools. Each
 * worktree is a git worktree at {@code <workdir>/.worktrees/<name>}
 * on its own branch {@code wt/<name>}, optionally bound to a task
 * via the new {@link Task#worktree()} field.
 *
 * <p>Teammate sub-tools: still 8. {@code bash}, {@code read_file},
 * {@code write_file} now resolve cwd to the bound worktree
 * directory (set by {@code claim_task}, cleared by
 * {@code complete_task}); the other 5 sub-tools are unchanged.
 *
 * <p>Lead tools: 17 → 20 (3 new worktree tools).
 *
 * <p>Concurrency: a single {@link ReentrantLock} guards the agent
 * turn. The REPL thread acquires it for each user turn; the
 * {@link CronQueueProcessor} uses non-blocking tryLock to deliver
 * cron-fired work when idle; teammates run in their own daemon
 * threads and write to the Lead's mailbox asynchronously. The
 * Lead's inbox is drained between user turns (NOT inside the
 * agent loop) so teammate summaries and protocol acks land
 * cleanly, not in the middle of a tool dispatch. Worktree
 * create/remove/keep calls are issued from the Lead's tool
 * dispatch under {@code agentLock} so no two are concurrent.
 */
public final class Main {

    private static final String ESC = String.valueOf((char) 27);
    private static final String CYAN = ESC + "[36m";
    private static final String RESET = ESC + "[0m";

    /** Anthropic extended thinking budget. */
    private static final int THINKING_BUDGET_TOKENS = 2000;

    /** Lead agent name (used as mailbox id and from field). */
    private static final String LEAD_NAME = "lead";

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

        // Build the four-section prompt template (tools list now 14)
        Map<String, String> sections = new LinkedHashMap<>();
        sections.put("identity", "You are a coding agent. Act, don't explain.");
        sections.put("tools", "Available tools: %s.");
        sections.put("workspace", "Working directory: " + workdir);
        sections.put("memory", "Relevant memories:\n%s");
        SystemPromptBuilder promptBuilder = new SystemPromptBuilder(sections);

        // Cron scheduler: persistent jobs in <workdir>/.scheduled_tasks.json
        Path durablePath = workdir.resolve(".scheduled_tasks.json");
        CronScheduler scheduler = new CronScheduler(durablePath);

        // Team message bus: <workdir>/.mailboxes/
        Path mailboxDir = workdir.resolve(".mailboxes");
        MessageBus bus = new MessageBus(mailboxDir);
        TeammateRegistry registry = new TeammateRegistry();
        ProtocolRegistry protocolRegistry = new ProtocolRegistry();

        TaskStore taskStore = new TaskStore(workdir);
        WorktreeRegistry worktreeRegistry = new WorktreeRegistry(workdir);

        // s19: MCP registry + dynamic pool. The Lead's tool pool is
        // builtin + MCP-discovered tools, mixed by McpToolAssembler
        // under the mcp__<server>__<tool> prefix. The pool grows
        // each time the Lead calls connect_mcp — the assembleHook
        // rebuilds it before the next model call.
        McpRegistry mcpRegistry = new McpRegistry();

        // 3 file/shell + 5 task + 3 cron + 3 team + 3 protocol
        // + 3 worktree + 1 connect_mcp = 21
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
        builtinHandlers.putAll(TeamTools.handlers(model, workdir, bus, registry, LEAD_NAME));
        builtinHandlers.putAll(ProtocolTools.handlers(protocolRegistry, bus, LEAD_NAME));
        builtinHandlers.putAll(WorktreeTools.handlers(worktreeRegistry, taskStore));
        builtinHandlers.putAll(MCPTools.handlers(mcpRegistry));

        // s19: assemble the initial pool (no MCP servers yet — same
        // shape as builtin alone). The assembleHook rebuilds and
        // pushes the new specs/handlers into the AgentLoop after a
        // connect_mcp dispatch.
        McpToolAssembler.Pool initialPool = McpToolAssembler.assemble(
                builtinSpecs, builtinHandlers, mcpRegistry);

        BackgroundTasks bgTasks = new BackgroundTasks();
        ReentrantLock agentLock = new ReentrantLock();

        // Set up the AgentLoop with the initial pool, then later
        // mutate its toolSpecs/handlers via the assembleHook. We
        // need a final reference to the AgentLoop for the hook to
        // call setToolSpecs/setHandlers.
        AgentLoop[] agentRef = new AgentLoop[1];
        Runnable rebuildPool = () -> {
            McpToolAssembler.Pool pool = McpToolAssembler.assemble(
                    builtinSpecs, builtinHandlers, mcpRegistry);
            if (agentRef[0] != null) {
                agentRef[0].setToolSpecs(pool.specs());
                agentRef[0].setHandlers(pool.handlers());
            }
        };

        agentRef[0] = new AgentLoop(model, promptBuilder, workdir,
                initialPool.specs(), initialPool.handlers(), bgTasks,
                scheduler, agentLock, bus, protocolRegistry, LEAD_NAME,
                rebuildPool);
        AgentLoop agent = agentRef[0];

        System.out.println("s19: MCP Plugin -- dynamic tool pool, connect_mcp Lead tool, 2 mock servers");
        System.out.println("Task directory: " + taskStore.tasksDir());
        System.out.println("Worktrees dir:  " + worktreeRegistry.worktreesDir());
        System.out.println("Scheduled jobs: " + durablePath);
        System.out.println("Mailbox dir:    " + mailboxDir);
        System.out.println("Type a question and hit enter. Type q to quit.\n");

        List<ChatMessage> history = new ArrayList<>();

        // Start the scheduler thread + queue processor
        scheduler.start();
        CronQueueProcessor processor = new CronQueueProcessor(
                scheduler, agentLock,
                () -> history,
                hist -> {
                    if (hist == null) return;
                    // Drain the scheduler queue first, then run a turn.
                    // The agent loop's drainScheduledJobs will re-drain
                    // what's left (idempotent: drainQueue returns empty).
                    agent.run(hist);
                });
        processor.start();

        try (BufferedReader in = new BufferedReader(new InputStreamReader(System.in, StandardCharsets.UTF_8))) {
            while (true) {
                System.out.print(CYAN + "s19 >> " + RESET);
                String line = in.readLine();
                if (line == null) break;
                String query = line.strip();
                if (query.isEmpty() || query.equalsIgnoreCase("q") || query.equalsIgnoreCase("exit")) {
                    break;
                }

                // Drain Lead's inbox before the new turn -- teammate
                // summaries AND protocol acks from the previous turn
                // land here. consumeInbox routes protocol responses
                // through the registry and formats the remainder.
                agent.consumeInbox(history);

                history.add(dev.langchain4j.data.message.UserMessage.from(query));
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
