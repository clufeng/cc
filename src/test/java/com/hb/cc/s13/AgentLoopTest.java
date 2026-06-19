package com.hb.cc.s13;

import dev.langchain4j.agent.tool.ToolExecutionRequest;
import dev.langchain4j.agent.tool.ToolSpecification;
import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.data.message.ChatMessage;
import dev.langchain4j.data.message.ToolExecutionResultMessage;
import dev.langchain4j.data.message.UserMessage;
import dev.langchain4j.model.chat.StreamingChatModel;
import dev.langchain4j.model.chat.request.ChatRequest;
import dev.langchain4j.model.chat.response.ChatResponse;
import dev.langchain4j.model.chat.response.StreamingChatResponseHandler;
import dev.langchain4j.model.output.FinishReason;
import dev.langchain4j.model.output.TokenUsage;
import org.junit.jupiter.api.Test;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;


/**
 * Smoke tests for s13's {@link AgentLoop} + background-dispatch behavior.
 *
 * <p>The s13 loop adds background-task dispatch to the s12 loop:
 * <ul>
 *   <li>happy path: one model call, history grows by 1, return the ai message</li>
 *   <li>tool use: model returns TOOL_EXECUTION, tool result is appended,
 *       second model call returns STOP, history grows by 3</li>
 *   <li>streaming error: loop appends a [Error] ai message and returns</li>
 *   <li>bash with {@code run_in_background=true} → dispatch to worker, placeholder
 *       result, then a {@code <task_notification>} user message on the next turn</li>
 *   <li>bash with slow-keyword command (heuristic) → also dispatch</li>
 *   <li>non-bash tool (read_file) → never backgrounds, even with run_in_background</li>
 * </ul>
 *
 * <p>For tests that assert a notification arrives, the test invokes
 * {@code loop.run} twice: the first call dispatches the bg task and
 * returns; the test then waits for the worker to complete; the second
 * {@code run} call injects the notification before its model call.
 * This is deterministic regardless of worker timing.
 */
class AgentLoopTest {

    private static final Path WORKDIR = Path.of("/tmp");

    private record ResponseSpec(AiMessage aiMessage, FinishReason finishReason, Throwable throwable) {
        static ResponseSpec respond(AiMessage msg, FinishReason reason) {
            return new ResponseSpec(msg, reason, null);
        }
        static ResponseSpec throwOnCall(Throwable t) {
            return new ResponseSpec(null, null, t);
        }
    }

    /** Fake streaming model — pops scripted responses. */
    private static final class FakeStreamingChatModel implements StreamingChatModel {
        final List<ResponseSpec> script;
        final AtomicInteger calls = new AtomicInteger();

        FakeStreamingChatModel(ResponseSpec... script) {
            this.script = new ArrayList<>(List.of(script));
        }

        @Override
        public void chat(ChatRequest request, StreamingChatResponseHandler handler) {
            int i = calls.getAndIncrement();
            ResponseSpec spec = i < script.size() ? script.get(i) : script.get(script.size() - 1);
            if (spec.throwable != null) {
                handler.onError(spec.throwable);
                return;
            }
            ChatResponse response = ChatResponse.builder()
                    .aiMessage(spec.aiMessage)
                    .finishReason(spec.finishReason)
                    .tokenUsage(new TokenUsage(0, 0))
                    .build();
            handler.onCompleteResponse(response);
        }
    }

    private static AgentLoop newLoop(StreamingChatModel model, BackgroundTasks bgTasks) {
        return new AgentLoop(model, null, WORKDIR,
                List.<ToolSpecification>of(), Map.of(), bgTasks);
    }

    private static AgentLoop newLoopWithHandlers(StreamingChatModel model,
                                                  Map<String, ToolHandler> handlers,
                                                  BackgroundTasks bgTasks) {
        return new AgentLoop(model, null, WORKDIR,
                List.<ToolSpecification>of(), handlers, bgTasks);
    }

    /** Wait for a bg task to fully complete (status flips to COMPLETED). */
    private static void waitForCompletion(BackgroundTasks tasks, String bgId) throws InterruptedException {
        long deadline = System.currentTimeMillis() + 2_000;
        while (System.currentTimeMillis() < deadline) {
            BackgroundTask t = tasks.get(bgId);
            if (t == null || t.status() == BackgroundTask.Status.COMPLETED) {
                return;
            }
            Thread.sleep(5);
        }
        throw new AssertionError("background task " + bgId + " did not complete in 2s");
    }

    // ═══════════════════════════════════════════════════════════
    //  Smoke tests (carried from s12)
    // ═══════════════════════════════════════════════════════════

    @Test
    void happyPath_singleCall_returnsAiMessageAndAppendsToHistory() {
        FakeStreamingChatModel fake = new FakeStreamingChatModel(
                ResponseSpec.respond(AiMessage.from("hello back"), FinishReason.STOP));
        AgentLoop loop = newLoop(fake, new BackgroundTasks());
        List<ChatMessage> history = new ArrayList<>(List.of(UserMessage.from("hi")));
        AiMessage reply = loop.run(history);

        assertEquals(2, history.size());
        assertEquals("hello back", reply.text());
        assertEquals("hello back", ((AiMessage) history.get(1)).text());
        assertEquals(1, fake.calls.get());
    }

    @Test
    void toolUse_callsHandlerAppendsResultAndContinues() {
        AiMessage toolAi = AiMessage.from(
                "I'll run that tool",
                List.of(ToolExecutionRequest.builder()
                        .id("tc-1")
                        .name("echo_tool")
                        .arguments("{}")
                        .build()));
        FakeStreamingChatModel fake = new FakeStreamingChatModel(
                ResponseSpec.respond(toolAi, FinishReason.TOOL_EXECUTION),
                ResponseSpec.respond(AiMessage.from("done"), FinishReason.STOP));

        Map<String, ToolHandler> handlers = Map.of("echo_tool", args -> "echo: ok");
        AgentLoop loop = newLoopWithHandlers(fake, handlers, new BackgroundTasks());

        List<ChatMessage> history = new ArrayList<>(List.of(UserMessage.from("do thing")));
        AiMessage reply = loop.run(history);

        // history: user, ai(tool), tool_result, ai(done)
        assertEquals(4, history.size());
        assertTrue(history.get(2) instanceof ToolExecutionResultMessage,
                "expected tool result, was: " + history.get(2).getClass().getSimpleName());
        assertEquals("done", reply.text());
        assertEquals(2, fake.calls.get());
    }

    @Test
    void streamingError_appendsErrorMessageAndReturns() {
        FakeStreamingChatModel fake = new FakeStreamingChatModel(
                ResponseSpec.throwOnCall(new RuntimeException("network down")));
        AgentLoop loop = newLoop(fake, new BackgroundTasks());
        List<ChatMessage> history = new ArrayList<>(List.of(UserMessage.from("hi")));
        AiMessage reply = loop.run(history);

        assertEquals(2, history.size());
        assertNotNull(reply);
        assertTrue(reply.text().startsWith("[Error]"),
                "expected [Error] message, was: " + reply.text());
        assertTrue(reply.text().contains("network down"),
                "expected error message, was: " + reply.text());
    }

    @Test
    void unknownTool_appendsErrorResultAndContinues() {
        AiMessage toolAi = AiMessage.from(
                "trying it",
                List.of(ToolExecutionRequest.builder()
                        .id("tc-1")
                        .name("nonexistent_tool")
                        .arguments("{}")
                        .build()));
        FakeStreamingChatModel fake = new FakeStreamingChatModel(
                ResponseSpec.respond(toolAi, FinishReason.TOOL_EXECUTION),
                ResponseSpec.respond(AiMessage.from("ok then"), FinishReason.STOP));

        AgentLoop loop = newLoop(fake, new BackgroundTasks());
        List<ChatMessage> history = new ArrayList<>(List.of(UserMessage.from("hi")));
        AiMessage reply = loop.run(history);

        assertEquals(4, history.size());
        ToolExecutionResultMessage result = (ToolExecutionResultMessage) history.get(2);
        assertTrue(result.text().contains("Unknown tool"),
                "expected 'Unknown tool' result, was: " + result.text());
        assertEquals("ok then", reply.text());
    }

    // ═══════════════════════════════════════════════════════════
    //  Background-dispatch tests (s13 new)
    // ═══════════════════════════════════════════════════════════

    @Test
    void bashWithRunInBackgroundTrue_dispatchesAndInjectsNotification() throws InterruptedException {
        CountDownLatch workerStarted = new CountDownLatch(1);
        CountDownLatch workerDone = new CountDownLatch(1);

        AiMessage toolAi = AiMessage.from(
                "kicking off slow command",
                List.of(ToolExecutionRequest.builder()
                        .id("tc-bg-1")
                        .name("bash")
                        .arguments("{\"command\":\"sleep 0.1\",\"run_in_background\":true}")
                        .build()));
        FakeStreamingChatModel fake = new FakeStreamingChatModel(
                ResponseSpec.respond(toolAi, FinishReason.TOOL_EXECUTION),
                ResponseSpec.respond(AiMessage.from("first done"), FinishReason.STOP),
                ResponseSpec.respond(AiMessage.from("second done"), FinishReason.STOP));

        BackgroundTasks bgTasks = new BackgroundTasks();
        ToolHandler slowBash = args -> {
            workerStarted.countDown();
            try { Thread.sleep(100); } catch (InterruptedException ie) { Thread.currentThread().interrupt(); }
            workerDone.countDown();
            return "ok after sleep";
        };
        Map<String, ToolHandler> handlers = Map.of("bash", slowBash);
        AgentLoop loop = newLoopWithHandlers(fake, handlers, bgTasks);

        List<ChatMessage> history = new ArrayList<>(List.of(UserMessage.from("do slow thing")));

        // First run: model calls bg bash, gets placeholder, returns STOP.
        // Worker is still running, so no notification is injected yet.
        loop.run(history);
        assertEquals(4, history.size(),
                "first run: user, ai(tool), tool_result, ai(stop) = 4");
        assertTrue(((ToolExecutionResultMessage) history.get(2)).text().contains("[Background task bg_0001 started]"),
                "expected placeholder result, was: " + history.get(2));
        assertTrue(((ToolExecutionResultMessage) history.get(2)).text().contains("sleep 0.1"));

        // Wait for the worker to finish
        assertTrue(workerStarted.await(1, TimeUnit.SECONDS));
        assertTrue(workerDone.await(2, TimeUnit.SECONDS));
        waitForCompletion(bgTasks, "bg_0001");

        // Second run: loop injects the notification, then model says done.
        // history: 4 + user(notification) + ai(done) = 6
        loop.run(history);
        assertEquals(6, history.size(),
                "second run should add user(notification) + ai(done) = 2 entries");

        UserMessage notif = (UserMessage) history.get(4);
        String notifText = notif.singleText();
        assertNotNull(notifText);
        assertTrue(notifText.contains("<task_notification>"),
                "expected <task_notification>, was: " + notifText);
        assertTrue(notifText.contains("<task_id>bg_0001</task_id>"),
                "expected task_id, was: " + notifText);
        assertTrue(notifText.contains("ok after sleep"),
                "expected worker output, was: " + notifText);
        assertEquals("second done", ((AiMessage) history.get(5)).text());
    }

    @Test
    void bashWithHeuristicInstallKeyword_dispatches() throws InterruptedException {
        CountDownLatch workerStarted = new CountDownLatch(1);
        CountDownLatch workerDone = new CountDownLatch(1);

        // No explicit run_in_background, but "npm install" is a slow keyword.
        AiMessage toolAi = AiMessage.from(
                "starting install",
                List.of(ToolExecutionRequest.builder()
                        .id("tc-bg-1")
                        .name("bash")
                        .arguments("{\"command\":\"npm install\"}")
                        .build()));
        FakeStreamingChatModel fake = new FakeStreamingChatModel(
                ResponseSpec.respond(toolAi, FinishReason.TOOL_EXECUTION),
                ResponseSpec.respond(AiMessage.from("first done"), FinishReason.STOP),
                ResponseSpec.respond(AiMessage.from("second done"), FinishReason.STOP));

        BackgroundTasks bgTasks = new BackgroundTasks();
        ToolHandler bash = args -> {
            workerStarted.countDown();
            try { Thread.sleep(100); } catch (InterruptedException ie) { Thread.currentThread().interrupt(); }
            workerDone.countDown();
            return "added 42 packages";
        };
        AgentLoop loop = newLoopWithHandlers(fake, Map.of("bash", bash), bgTasks);

        List<ChatMessage> history = new ArrayList<>(List.of(UserMessage.from("install deps")));

        // First run: dispatch via heuristic, no notification yet
        loop.run(history);
        assertEquals(4, history.size());
        assertTrue(((ToolExecutionResultMessage) history.get(2)).text().contains("[Background task"),
                "expected bg dispatch via heuristic, was: " + history.get(2));

        // Wait for worker
        assertTrue(workerStarted.await(1, TimeUnit.SECONDS));
        assertTrue(workerDone.await(2, TimeUnit.SECONDS));
        waitForCompletion(bgTasks, "bg_0001");

        // Second run: inject notification
        loop.run(history);
        assertEquals(6, history.size());
        UserMessage notif = (UserMessage) history.get(4);
        String notifText = notif.singleText();
        assertTrue(notifText.contains("added 42 packages"),
                "expected worker output, was: " + notifText);
    }

    @Test
    void readFile_remainsSync_evenWithRunInBackgroundTrue() {
        // read_file is non-bash → never background, even with run_in_background=true.
        AiMessage toolAi = AiMessage.from(
                "reading file",
                List.of(ToolExecutionRequest.builder()
                        .id("tc-rf-1")
                        .name("read_file")
                        .arguments("{\"path\":\"x.txt\",\"run_in_background\":true}")
                        .build()));
        FakeStreamingChatModel fake = new FakeStreamingChatModel(
                ResponseSpec.respond(toolAi, FinishReason.TOOL_EXECUTION),
                ResponseSpec.respond(AiMessage.from("ok"), FinishReason.STOP));

        BackgroundTasks bgTasks = new BackgroundTasks();
        ToolHandler readFile = args -> "file contents";
        AgentLoop loop = newLoopWithHandlers(fake, Map.of("read_file", readFile), bgTasks);

        List<ChatMessage> history = new ArrayList<>(List.of(UserMessage.from("read x.txt")));
        AiMessage reply = loop.run(history);

        // No background dispatch — only 4 messages (no notification user message)
        assertEquals(4, history.size());
        assertEquals("file contents", ((ToolExecutionResultMessage) history.get(2)).text());
        // No notification should have been injected
        for (ChatMessage m : history) {
            if (m instanceof UserMessage um && um.hasSingleText()) {
                assertFalse(um.singleText().contains("<task_notification>"),
                        "expected no notification in history, found one: " + um.singleText());
            }
        }
        assertEquals("ok", reply.text());
        assertTrue(bgTasks.isEmpty());
    }

    @Test
    void bashWithoutSlowKeywordAndNoRunInBackground_runsSync() {
        // Plain "echo hi" — no slow keyword, no run_in_background → sync.
        AiMessage toolAi = AiMessage.from(
                "echoing",
                List.of(ToolExecutionRequest.builder()
                        .id("tc-sync-1")
                        .name("bash")
                        .arguments("{\"command\":\"echo hi\"}")
                        .build()));
        FakeStreamingChatModel fake = new FakeStreamingChatModel(
                ResponseSpec.respond(toolAi, FinishReason.TOOL_EXECUTION),
                ResponseSpec.respond(AiMessage.from("done"), FinishReason.STOP));

        BackgroundTasks bgTasks = new BackgroundTasks();
        ToolHandler bash = args -> "hi";
        AgentLoop loop = newLoopWithHandlers(fake, Map.of("bash", bash), bgTasks);

        List<ChatMessage> history = new ArrayList<>(List.of(UserMessage.from("echo")));
        AiMessage reply = loop.run(history);

        // Sync path — no notification
        assertEquals(4, history.size());
        assertEquals("hi", ((ToolExecutionResultMessage) history.get(2)).text());
        assertTrue(bgTasks.isEmpty());
    }

    @Test
    void collectCompleted_isIdempotent_acrossAgentLoopCalls() throws InterruptedException {
        // Two bg tasks, dispatched across two turns. Each notification arrives
        // exactly once. Workers use latches so we can wait deterministically.
        CountDownLatch worker1Started = new CountDownLatch(1);
        CountDownLatch worker1Done = new CountDownLatch(1);
        CountDownLatch worker2Started = new CountDownLatch(1);
        CountDownLatch worker2Done = new CountDownLatch(1);

        AiMessage toolAi1 = AiMessage.from(
                "starting",
                List.of(ToolExecutionRequest.builder()
                        .id("tc-bg-1")
                        .name("bash")
                        .arguments("{\"command\":\"slow\",\"run_in_background\":true}")
                        .build()));
        AiMessage toolAi2 = AiMessage.from(
                "checking again",
                List.of(ToolExecutionRequest.builder()
                        .id("tc-bg-2")
                        .name("bash")
                        .arguments("{\"command\":\"fast\",\"run_in_background\":true}")
                        .build()));
        FakeStreamingChatModel fake = new FakeStreamingChatModel(
                ResponseSpec.respond(toolAi1, FinishReason.TOOL_EXECUTION),
                ResponseSpec.respond(AiMessage.from("first done"), FinishReason.STOP),
                ResponseSpec.respond(toolAi2, FinishReason.TOOL_EXECUTION),
                ResponseSpec.respond(AiMessage.from("second done"), FinishReason.STOP));

        BackgroundTasks bgTasks = new BackgroundTasks();
        ToolHandler bash = args -> {
            String cmd = (String) args.get("command");
            if ("slow".equals(cmd)) worker1Started.countDown();
            if ("fast".equals(cmd)) worker2Started.countDown();
            try { Thread.sleep(80); } catch (InterruptedException ie) { Thread.currentThread().interrupt(); }
            if ("slow".equals(cmd)) worker1Done.countDown();
            if ("fast".equals(cmd)) worker2Done.countDown();
            return "out:" + cmd;
        };
        AgentLoop loop = newLoopWithHandlers(fake, Map.of("bash", bash), bgTasks);

        List<ChatMessage> history = new ArrayList<>();
        history.add(UserMessage.from("first"));

        // First run: dispatch bg_0001, return STOP
        loop.run(history);
        // history: user, ai(tool), tool_result(placeholder), ai(stop) = 4
        assertEquals(4, history.size());

        // Wait for worker 1
        assertTrue(worker1Started.await(1, TimeUnit.SECONDS));
        assertTrue(worker1Done.await(2, TimeUnit.SECONDS));
        waitForCompletion(bgTasks, "bg_0001");

        // Second run: inject bg_0001 notification, dispatch bg_0002, return STOP
        loop.run(history);
        // history: 4 + user(notif) + ai(tool) + tool_result(placeholder) + ai(stop) = 8
        assertEquals(8, history.size());
        UserMessage firstNotif = (UserMessage) history.get(4);
        assertTrue(firstNotif.singleText().contains("<task_id>bg_0001</task_id>"),
                "expected bg_0001 notification, was: " + firstNotif.singleText());

        // Wait for worker 2
        assertTrue(worker2Started.await(1, TimeUnit.SECONDS));
        assertTrue(worker2Done.await(2, TimeUnit.SECONDS));
        waitForCompletion(bgTasks, "bg_0002");

        // Third run: inject bg_0002 notification, return STOP
        loop.run(history);
        // history: 8 + user(notif) + ai(stop) = 10
        assertEquals(10, history.size());
        UserMessage secondNotif = (UserMessage) history.get(8);
        assertTrue(secondNotif.singleText().contains("<task_id>bg_0002</task_id>"),
                "expected bg_0002 notification, was: " + secondNotif.singleText());

        // Total notifications: 2 (one per bg task, no duplicates)
        long notifCount = history.stream()
                .filter(m -> m instanceof UserMessage um
                        && um.hasSingleText()
                        && um.singleText().contains("<task_notification>"))
                .count();
        assertEquals(2, notifCount,
                "expected exactly 2 notifications total, found: " + notifCount);
    }
}
