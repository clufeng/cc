package com.hb.cc.s16;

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
import java.util.concurrent.locks.ReentrantLock;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;


/**
 * Smoke tests for s15's {@link AgentLoop} + cron-drain + inbox-drain behavior.
 *
 * <p>s15's loop is s14's loop plus a public {@code drainInbox(history)}
 * method called by Main between user turns (NOT inside the loop).
 *
 * <p>Carried from s14:
 * <ul>
 *   <li>happy path: one model call, history grows by 1, return the ai message</li>
 *   <li>tool use: model returns TOOL_EXECUTION, tool result is appended,
 *       second model call returns STOP, history grows by 3</li>
 *   <li>streaming error: loop appends a [Error] ai message and returns</li>
 *   <li>unknown tool: error result is appended, loop continues</li>
 *   <li>scheduled job in queue -> drained at iter start, [Scheduled] prompt appended as user message</li>
 *   <li>multiple scheduled jobs -> multiple [Scheduled] messages, in queue order</li>
 *   <li>no scheduled jobs -> no extra messages added</li>
 *   <li>scheduled jobs + tool use: drain then tool dispatch in same turn</li>
 *   <li>second run drains fresh work (no double-drain across calls)</li>
 * </ul>
 *
 * <p>New for s15:
 * <ul>
 *   <li>drainInbox: messages in Lead's inbox -> [Inbox] user message appended</li>
 *   <li>drainInbox: no inbox -> no extra message</li>
 *   <li>drainInbox + tool use: drain then tool dispatch in same call</li>
 * </ul>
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

    /** Fake streaming model -- pops scripted responses. */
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

    private static AgentLoop newLoop(StreamingChatModel model,
                                     BackgroundTasks bgTasks,
                                     CronScheduler scheduler,
                                     ReentrantLock agentLock) {
        return new AgentLoop(model, null, WORKDIR,
                List.<ToolSpecification>of(), Map.of(),
                bgTasks, scheduler, agentLock, null, "lead");
    }

    private static AgentLoop newLoopWithHandlers(StreamingChatModel model,
                                                  Map<String, ToolHandler> handlers,
                                                  BackgroundTasks bgTasks,
                                                  CronScheduler scheduler,
                                                  ReentrantLock agentLock) {
        return new AgentLoop(model, null, WORKDIR,
                List.<ToolSpecification>of(), handlers,
                bgTasks, scheduler, agentLock, null, "lead");
    }

    private static AgentLoop newLoopWithBus(StreamingChatModel model,
                                            MessageBus bus,
                                            String leadName,
                                            BackgroundTasks bgTasks,
                                            CronScheduler scheduler,
                                            ReentrantLock agentLock) {
        return new AgentLoop(model, null, WORKDIR,
                List.<ToolSpecification>of(), Map.of(),
                bgTasks, scheduler, agentLock, bus, leadName);
    }

    // ═══════════════════════════════════════════════════════════
    //  Smoke tests (carried from s13)
    // ═══════════════════════════════════════════════════════════

    @Test
    void happyPath_singleCall_returnsAiMessageAndAppendsToHistory() {
        FakeStreamingChatModel fake = new FakeStreamingChatModel(
                ResponseSpec.respond(AiMessage.from("hello back"), FinishReason.STOP));
        CronScheduler scheduler = new CronScheduler(null, () -> null);
        ReentrantLock agentLock = new ReentrantLock();
        AgentLoop loop = newLoop(fake, new BackgroundTasks(), scheduler, agentLock);
        List<ChatMessage> history = new ArrayList<>(List.of(UserMessage.from("hi")));

        agentLock.lock();
        try {
            AiMessage reply = loop.run(history);
            assertEquals(2, history.size());
            assertEquals("hello back", reply.text());
            assertEquals("hello back", ((AiMessage) history.get(1)).text());
        } finally {
            agentLock.unlock();
        }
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
        CronScheduler scheduler = new CronScheduler(null, () -> null);
        ReentrantLock agentLock = new ReentrantLock();
        AgentLoop loop = newLoopWithHandlers(fake, handlers, new BackgroundTasks(),
                scheduler, agentLock);

        List<ChatMessage> history = new ArrayList<>(List.of(UserMessage.from("do thing")));

        agentLock.lock();
        try {
            AiMessage reply = loop.run(history);
            assertEquals(4, history.size());
            assertTrue(history.get(2) instanceof ToolExecutionResultMessage);
            assertEquals("done", reply.text());
        } finally {
            agentLock.unlock();
        }
        assertEquals(2, fake.calls.get());
    }

    @Test
    void streamingError_appendsErrorMessageAndReturns() {
        FakeStreamingChatModel fake = new FakeStreamingChatModel(
                ResponseSpec.throwOnCall(new RuntimeException("network down")));
        CronScheduler scheduler = new CronScheduler(null, () -> null);
        ReentrantLock agentLock = new ReentrantLock();
        AgentLoop loop = newLoop(fake, new BackgroundTasks(), scheduler, agentLock);
        List<ChatMessage> history = new ArrayList<>(List.of(UserMessage.from("hi")));

        agentLock.lock();
        AiMessage reply;
        try {
            reply = loop.run(history);
        } finally {
            agentLock.unlock();
        }
        assertEquals(2, history.size());
        assertNotNull(reply);
        assertTrue(reply.text().startsWith("[Error]"),
                "expected [Error] message, was: " + reply.text());
        assertTrue(reply.text().contains("network down"));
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

        CronScheduler scheduler = new CronScheduler(null, () -> null);
        ReentrantLock agentLock = new ReentrantLock();
        AgentLoop loop = newLoop(fake, new BackgroundTasks(), scheduler, agentLock);
        List<ChatMessage> history = new ArrayList<>(List.of(UserMessage.from("hi")));

        agentLock.lock();
        AiMessage reply;
        try {
            reply = loop.run(history);
        } finally {
            agentLock.unlock();
        }
        assertEquals(4, history.size());
        ToolExecutionResultMessage result = (ToolExecutionResultMessage) history.get(2);
        assertTrue(result.text().contains("Unknown tool"));
        assertEquals("ok then", reply.text());
    }

    // ═══════════════════════════════════════════════════════════
    //  Cron-drain tests (s14 new)
    // ═══════════════════════════════════════════════════════════

    @Test
    void scheduledJobsInQueue_drainedAtIterStart() {
        // Pre-populate the queue by ticking the scheduler
        CronScheduler scheduler = new CronScheduler(null, () -> null);
        scheduler.schedule("0 9 * * *", "run daily report", true, false);
        // Force a tick -- but clock returns null, so the tick should still fire
        // because "* * * * *" with no time constraint. Wait -- we scheduled
        // "0 9 * * *" not "* * * * *". Use a wildcard to be sure.
        scheduler.cancel("cron_000000"); // placeholder -- no, schedule returned a job; we'll
                                          // re-do this with a wildcard

        // Restart with a wildcard so the tick fires
        scheduler = new CronScheduler(null, () -> null);
        scheduler.schedule("* * * * *", "run daily report", true, false);
        scheduler.tickOnce();
        assertTrue(scheduler.hasWork(), "precondition: queue should have work");

        FakeStreamingChatModel fake = new FakeStreamingChatModel(
                ResponseSpec.respond(AiMessage.from("got it"), FinishReason.STOP));
        ReentrantLock agentLock = new ReentrantLock();
        AgentLoop loop = newLoop(fake, new BackgroundTasks(), scheduler, agentLock);
        List<ChatMessage> history = new ArrayList<>(List.of(UserMessage.from("hi")));

        agentLock.lock();
        try {
            loop.run(history);
        } finally {
            agentLock.unlock();
        }

        // history: user, user([Scheduled] run daily report), ai(got it) = 3
        assertEquals(3, history.size());
        UserMessage scheduled = (UserMessage) history.get(1);
        assertTrue(scheduled.hasSingleText());
        assertEquals("[Scheduled] run daily report", scheduled.singleText());
        assertFalse(scheduler.hasWork(),
                "queue should be drained after loop.run");
    }

    @Test
    void noScheduledJobs_noExtraMessagesInjected() {
        CronScheduler scheduler = new CronScheduler(null, () -> null);
        assertFalse(scheduler.hasWork());

        FakeStreamingChatModel fake = new FakeStreamingChatModel(
                ResponseSpec.respond(AiMessage.from("ok"), FinishReason.STOP));
        ReentrantLock agentLock = new ReentrantLock();
        AgentLoop loop = newLoop(fake, new BackgroundTasks(), scheduler, agentLock);
        List<ChatMessage> history = new ArrayList<>(List.of(UserMessage.from("hi")));

        agentLock.lock();
        try {
            loop.run(history);
        } finally {
            agentLock.unlock();
        }

        // history: user, ai(ok) = 2 -- no extra user message
        assertEquals(2, history.size());
    }

    @Test
    void multipleScheduledJobs_eachAppendedAsUserMessage() {
        CronScheduler scheduler = new CronScheduler(null, () -> null);
        scheduler.schedule("* * * * *", "first job", true, false);
        scheduler.schedule("* * * * *", "second job", true, false);
        scheduler.tickOnce();
        scheduler.tickOnce();
        assertTrue(scheduler.hasWork());

        FakeStreamingChatModel fake = new FakeStreamingChatModel(
                ResponseSpec.respond(AiMessage.from("got both"), FinishReason.STOP));
        ReentrantLock agentLock = new ReentrantLock();
        AgentLoop loop = newLoop(fake, new BackgroundTasks(), scheduler, agentLock);
        List<ChatMessage> history = new ArrayList<>(List.of(UserMessage.from("hi")));

        agentLock.lock();
        try {
            loop.run(history);
        } finally {
            agentLock.unlock();
        }

        // history: user, user([Scheduled] first job), user([Scheduled] second job), ai
        assertEquals(4, history.size());
        String first = ((UserMessage) history.get(1)).singleText();
        String second = ((UserMessage) history.get(2)).singleText();
        assertTrue(first.contains("first job"),
                "expected first job, was: " + first);
        assertTrue(second.contains("second job"),
                "expected second job, was: " + second);
    }

    @Test
    void scheduledJobAndToolUse_drainThenToolDispatch() {
        // Queue has a scheduled job AND model returns a tool call
        CronScheduler scheduler = new CronScheduler(null, () -> null);
        scheduler.schedule("* * * * *", "morning check", true, false);
        scheduler.tickOnce();

        AiMessage toolAi = AiMessage.from(
                "running echo",
                List.of(ToolExecutionRequest.builder()
                        .id("tc-1")
                        .name("echo_tool")
                        .arguments("{}")
                        .build()));
        FakeStreamingChatModel fake = new FakeStreamingChatModel(
                ResponseSpec.respond(toolAi, FinishReason.TOOL_EXECUTION),
                ResponseSpec.respond(AiMessage.from("done"), FinishReason.STOP));

        Map<String, ToolHandler> handlers = Map.of("echo_tool", args -> "echo: ok");
        ReentrantLock agentLock = new ReentrantLock();
        AgentLoop loop = newLoopWithHandlers(fake, handlers, new BackgroundTasks(),
                scheduler, agentLock);
        List<ChatMessage> history = new ArrayList<>(List.of(UserMessage.from("hi")));

        agentLock.lock();
        try {
            loop.run(history);
        } finally {
            agentLock.unlock();
        }

        // history: user, user([Scheduled]), ai(tool), tool_result, ai(done) = 5
        assertEquals(5, history.size());
        UserMessage scheduled = (UserMessage) history.get(1);
        assertTrue(scheduled.singleText().contains("morning check"));
        assertTrue(history.get(2) instanceof AiMessage);
        assertTrue(history.get(3) instanceof ToolExecutionResultMessage);
        assertTrue(history.get(4) instanceof AiMessage);
    }

    @Test
    void secondRun_drainsFreshWork_noDoubleDrain() {
        CronScheduler scheduler = new CronScheduler(null, () -> null);
        scheduler.schedule("* * * * *", "x", true, false);

        FakeStreamingChatModel fake = new FakeStreamingChatModel(
                ResponseSpec.respond(AiMessage.from("first"), FinishReason.STOP),
                ResponseSpec.respond(AiMessage.from("second"), FinishReason.STOP));
        ReentrantLock agentLock = new ReentrantLock();
        AgentLoop loop = newLoop(fake, new BackgroundTasks(), scheduler, agentLock);
        List<ChatMessage> history = new ArrayList<>(List.of(UserMessage.from("hi")));

        // First run: tickOnce before, then run drains
        scheduler.tickOnce();
        agentLock.lock();
        try {
            loop.run(history);
        } finally {
            agentLock.unlock();
        }
        // history: user, user([Scheduled] x), ai(first) = 3
        assertEquals(3, history.size());
        assertFalse(scheduler.hasWork());

        // Second run: queue is empty, so no extra message
        agentLock.lock();
        try {
            loop.run(history);
        } finally {
            agentLock.unlock();
        }
        // history: 3 + ai(second) = 4
        assertEquals(4, history.size());
        assertEquals("second", ((AiMessage) history.get(3)).text());
    }

    // ═══════════════════════════════════════════════════════════
    //  Inbox-drain tests (s15 new)
    // ═══════════════════════════════════════════════════════════

    @Test
    void drainInbox_messagesInInbox_appendsInboxUserMessage(@org.junit.jupiter.api.io.TempDir Path tmp) {
        MessageBus bus = new MessageBus(tmp);
        bus.send("alice", "lead", "I made the file");
        bus.send("bob", "lead", "I wrote the test");

        CronScheduler scheduler = new CronScheduler(null, () -> null);
        ReentrantLock agentLock = new ReentrantLock();
        AgentLoop loop = newLoopWithBus(new dev.langchain4j.model.chat.StreamingChatModel() {
            @Override
            public void chat(ChatRequest request, StreamingChatResponseHandler handler) {
                ChatResponse response = ChatResponse.builder()
                        .aiMessage(AiMessage.from("ok"))
                        .finishReason(FinishReason.STOP)
                        .tokenUsage(new TokenUsage(0, 0))
                        .build();
                handler.onCompleteResponse(response);
            }
        }, bus, "lead", new BackgroundTasks(), scheduler, agentLock);

        List<ChatMessage> history = new ArrayList<>(List.of(UserMessage.from("hi")));
        agentLock.lock();
        try {
            loop.drainInbox(history);
        } finally {
            agentLock.unlock();
        }

        // Inbox drained, one [Inbox] user message appended
        assertEquals(2, history.size());
        UserMessage inbox = (UserMessage) history.get(1);
        assertTrue(inbox.hasSingleText());
        assertTrue(inbox.singleText().startsWith("[Inbox]"),
                "expected [Inbox] prefix, got: " + inbox.singleText());
        assertTrue(inbox.singleText().contains("alice"));
        assertTrue(inbox.singleText().contains("bob"));
        assertTrue(inbox.singleText().contains("I made the file"));
        assertTrue(inbox.singleText().contains("I wrote the test"));
        // Mailbox file is gone (destructive read)
        assertFalse(bus.hasMailbox("lead"));
    }

    @Test
    void drainInbox_emptyInbox_addsNoMessage() {
        CronScheduler scheduler = new CronScheduler(null, () -> null);
        ReentrantLock agentLock = new ReentrantLock();
        MessageBus bus = new MessageBus(Path.of("/tmp"));
        AgentLoop loop = newLoopWithBus(new dev.langchain4j.model.chat.StreamingChatModel() {
            @Override
            public void chat(ChatRequest request, StreamingChatResponseHandler handler) {
                ChatResponse response = ChatResponse.builder()
                        .aiMessage(AiMessage.from(""))
                        .finishReason(FinishReason.STOP)
                        .tokenUsage(new TokenUsage(0, 0))
                        .build();
                handler.onCompleteResponse(response);
            }
        }, bus, "lead", new BackgroundTasks(), scheduler, agentLock);

        List<ChatMessage> history = new ArrayList<>(List.of(UserMessage.from("hi")));
        agentLock.lock();
        try {
            loop.drainInbox(history);
        } finally {
            agentLock.unlock();
        }
        // No message added (only the original user message remains)
        assertEquals(1, history.size());
    }

    @Test
    void drainInbox_calledRepeatedly_secondCallIsNoop(@org.junit.jupiter.api.io.TempDir Path tmp) {
        MessageBus bus = new MessageBus(tmp);
        bus.send("alice", "lead", "first");

        CronScheduler scheduler = new CronScheduler(null, () -> null);
        ReentrantLock agentLock = new ReentrantLock();
        AgentLoop loop = newLoopWithBus(new dev.langchain4j.model.chat.StreamingChatModel() {
            @Override
            public void chat(ChatRequest request, StreamingChatResponseHandler handler) {
                ChatResponse response = ChatResponse.builder()
                        .aiMessage(AiMessage.from(""))
                        .finishReason(FinishReason.STOP)
                        .tokenUsage(new TokenUsage(0, 0))
                        .build();
                handler.onCompleteResponse(response);
            }
        }, bus, "lead", new BackgroundTasks(), scheduler, agentLock);

        List<ChatMessage> history = new ArrayList<>(List.of(UserMessage.from("hi")));
        agentLock.lock();
        try {
            loop.drainInbox(history);
            loop.drainInbox(history);  // second call -- nothing left
        } finally {
            agentLock.unlock();
        }
        // Only one [Inbox] user message -- the second drain is a no-op
        assertEquals(2, history.size());
    }

    // ═══════════════════════════════════════════════════════════
    //  Protocol routing tests (s16 new)
    // ═══════════════════════════════════════════════════════════

    private static AgentLoop newLoopWithProtocol(
            StreamingChatModel model,
            MessageBus bus,
            ProtocolRegistry protocolReg,
            String leadName,
            BackgroundTasks bgTasks,
            CronScheduler scheduler,
            ReentrantLock agentLock) {
        return new AgentLoop(model, null, WORKDIR,
                List.<ToolSpecification>of(), Map.of(),
                bgTasks, scheduler, agentLock, bus, protocolReg, leadName);
    }

    @Test
    void consumeInbox_protocolShutdownResponse_routesAndUpdatesRegistry(
            @org.junit.jupiter.api.io.TempDir Path tmp) {
        MessageBus bus = new MessageBus(tmp);
        ProtocolRegistry reg = new ProtocolRegistry();
        reg.put(new ProtocolState("req_1", "shutdown", "lead", "alice",
                "pending", "", 0.0));
        // Teammate ack is in the LEAD's inbox (consumeInbox reads
        // leadName's mailbox).
        bus.send("alice", "lead", "Shutting down",
                "shutdown_response",
                Map.of("request_id", "req_1", "approve", true));

        CronScheduler scheduler = new CronScheduler(null, () -> null);
        ReentrantLock agentLock = new ReentrantLock();
        AgentLoop loop = newLoopWithProtocol(
                new dev.langchain4j.model.chat.StreamingChatModel() {
                    @Override
                    public void chat(ChatRequest request, StreamingChatResponseHandler handler) {
                        ChatResponse r = ChatResponse.builder()
                                .aiMessage(AiMessage.from("ok"))
                                .finishReason(FinishReason.STOP)
                                .tokenUsage(new TokenUsage(0, 0))
                                .build();
                        handler.onCompleteResponse(r);
                    }
                },
                bus, reg, "lead",
                new BackgroundTasks(), scheduler, agentLock);

        List<ChatMessage> history = new ArrayList<>(List.of(UserMessage.from("hi")));
        agentLock.lock();
        try {
            loop.consumeInbox(history);
        } finally {
            agentLock.unlock();
        }

        // Registry state resolved by matchResponse
        assertEquals("approved", reg.get("req_1").status());
        // History got one [Inbox] message (protocol responses are
        // still surfaced to the model so it can see teammate acks)
        assertEquals(2, history.size());
        UserMessage inbox = (UserMessage) history.get(1);
        assertTrue(inbox.hasSingleText());
        assertTrue(inbox.singleText().startsWith("[Inbox]"));
    }

    @Test
    void consumeInbox_protocolPlanApprovalResponse_routesAndUpdatesRegistry(
            @org.junit.jupiter.api.io.TempDir Path tmp) {
        MessageBus bus = new MessageBus(tmp);
        ProtocolRegistry reg = new ProtocolRegistry();
        reg.put(new ProtocolState("req_p1", "plan_approval", "alice", "lead",
                "pending", "do X", 0.0));
        // The response goes to the LEAD's inbox (consumeInbox reads
        // leadName's mailbox).
        bus.send("alice", "lead", "Rejected: try again", "plan_approval_response",
                Map.of("request_id", "req_p1", "approve", false));

        CronScheduler scheduler = new CronScheduler(null, () -> null);
        ReentrantLock agentLock = new ReentrantLock();
        AgentLoop loop = newLoopWithProtocol(
                new dev.langchain4j.model.chat.StreamingChatModel() {
                    @Override
                    public void chat(ChatRequest request, StreamingChatResponseHandler handler) {
                        ChatResponse r = ChatResponse.builder()
                                .aiMessage(AiMessage.from(""))
                                .finishReason(FinishReason.STOP)
                                .tokenUsage(new TokenUsage(0, 0))
                                .build();
                        handler.onCompleteResponse(r);
                    }
                },
                bus, reg, "lead",
                new BackgroundTasks(), scheduler, agentLock);

        List<ChatMessage> history = new ArrayList<>(List.of(UserMessage.from("hi")));
        agentLock.lock();
        try {
            loop.consumeInbox(history);
        } finally {
            agentLock.unlock();
        }
        assertEquals("rejected", reg.get("req_p1").status());
    }

    @Test
    void consumeInbox_protocolResponseWithUnknownId_doesNotThrow(
            @org.junit.jupiter.api.io.TempDir Path tmp) {
        MessageBus bus = new MessageBus(tmp);
        ProtocolRegistry reg = new ProtocolRegistry();
        // Response with unknown request_id
        bus.send("alice", "lead", "Ack", "shutdown_response",
                Map.of("request_id", "req_unknown", "approve", true));

        CronScheduler scheduler = new CronScheduler(null, () -> null);
        ReentrantLock agentLock = new ReentrantLock();
        AgentLoop loop = newLoopWithProtocol(
                new dev.langchain4j.model.chat.StreamingChatModel() {
                    @Override
                    public void chat(ChatRequest request, StreamingChatResponseHandler handler) {
                        ChatResponse r = ChatResponse.builder()
                                .aiMessage(AiMessage.from(""))
                                .finishReason(FinishReason.STOP)
                                .tokenUsage(new TokenUsage(0, 0))
                                .build();
                        handler.onCompleteResponse(r);
                    }
                },
                bus, reg, "lead",
                new BackgroundTasks(), scheduler, agentLock);

        List<ChatMessage> history = new ArrayList<>(List.of(UserMessage.from("hi")));
        agentLock.lock();
        try {
            loop.consumeInbox(history);  // should not throw
        } finally {
            agentLock.unlock();
        }
        assertEquals(0, reg.size());
    }
}
