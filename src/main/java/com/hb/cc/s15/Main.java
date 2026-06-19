package com.hb.cc.s15;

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
 * s15: Agent Teams -- MessageBus + spawn_teammate_thread + inbox
 * injection.
 *
 * <p>Builds on s14's 11 tools (3 file/shell + 5 task + 3 cron) and
 * adds 3 team tools (spawn_teammate, send_message, check_inbox).
 * The Lead can spawn teammate agents that run in daemon threads,
 * each with their own (simplified) tool set, and communicate
 * asynchronously via a file-based {@link MessageBus}.
 *
 * <p>Concurrency: a single {@link ReentrantLock} guards the agent
 * turn. The REPL thread acquires it for each user turn; the
 * {@link CronQueueProcessor} uses non-blocking tryLock to deliver
 * cron-fired work when idle; teammates run in their own daemon
 * threads and write to the Lead's mailbox asynchronously. The
 * Lead's inbox is drained between user turns (NOT inside the
 * agent loop) so teammate summaries land cleanly, not in the
 * middle of a tool dispatch.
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

        // 3 file/shell + 5 task + 3 cron + 3 team = 14
        List<ToolSpecification> specs = new ArrayList<>();
        specs.addAll(Tools.specifications());
        specs.addAll(TaskTools.specifications());
        specs.addAll(Tools.cronSpecifications());
        specs.addAll(TeamTools.specifications());

        TaskStore taskStore = new TaskStore(workdir);

        Map<String, ToolHandler> handlers = new LinkedHashMap<>();
        handlers.putAll(Tools.handlers(workdir));
        handlers.putAll(TaskTools.handlers(taskStore));
        handlers.putAll(Tools.cronHandlers(scheduler));
        handlers.putAll(TeamTools.handlers(model, workdir, bus, registry, LEAD_NAME));

        BackgroundTasks bgTasks = new BackgroundTasks();
        ReentrantLock agentLock = new ReentrantLock();

        AgentLoop agent = new AgentLoop(model, promptBuilder, workdir,
                specs, handlers, bgTasks, scheduler, agentLock, bus, LEAD_NAME);

        System.out.println("s15: Agent Teams -- MessageBus + spawn_teammate_thread + inbox injection");
        System.out.println("Task directory: " + taskStore.tasksDir());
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
                System.out.print(CYAN + "s15 >> " + RESET);
                String line = in.readLine();
                if (line == null) break;
                String query = line.strip();
                if (query.isEmpty() || query.equalsIgnoreCase("q") || query.equalsIgnoreCase("exit")) {
                    break;
                }

                // Drain Lead's inbox before the new turn -- teammate
                // summaries from the previous turn land here.
                agent.drainInbox(history);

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
