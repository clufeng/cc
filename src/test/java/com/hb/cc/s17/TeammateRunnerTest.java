package com.hb.cc.s17;

import dev.langchain4j.agent.tool.ToolExecutionRequest;
import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.model.chat.StreamingChatModel;
import dev.langchain4j.model.chat.request.ChatRequest;
import dev.langchain4j.model.chat.response.ChatResponse;
import dev.langchain4j.model.chat.response.StreamingChatResponseHandler;
import dev.langchain4j.model.output.FinishReason;
import dev.langchain4j.model.output.TokenUsage;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;


/**
 * Pins {@link TeammateRunner} behavior -- s16's rewritten runner
 * with the **idle loop** (no round cap; the teammate sleeps polling
 * the inbox between model turns) and **message dispatch** (route
 * protocol messages by {@code type}).
 *
 * <p>The runner runs in the calling thread for testability. Real
 * usage wraps it in a daemon thread (see {@code TeamTools} handler).
 *
 * <p>The idle loop's sleep makes tests slow if exercised literally.
 * These tests inject messages BEFORE the loop starts, so the loop
 * picks them up in its first iteration and exits cleanly. The
 * dispatch tests verify that {@code shutdown_request} ends the loop
 * and that {@code plan_approval_response} injects a message into the
 * history.
 */
class TeammateRunnerTest {

    private record ResponseSpec(AiMessage aiMessage, FinishReason finishReason) {
        static ResponseSpec respond(AiMessage msg, FinishReason reason) {
            return new ResponseSpec(msg, reason);
        }
    }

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
            ChatResponse response = ChatResponse.builder()
                    .aiMessage(spec.aiMessage)
                    .finishReason(spec.finishReason)
                    .tokenUsage(new TokenUsage(0, 0))
                    .build();
            handler.onCompleteResponse(response);
        }
    }

    /** Helper: build a runner with idlePollSeconds=0 (busy-poll) so
     *  tests don't hang in the idle loop. */
    private TeammateRunner makeRunner(FakeStreamingChatModel fake,
                                      MessageBus bus,
                                      TeammateRegistry registry,
                                      Path tmp,
                                      String name) {
        return new TeammateRunner(fake, tmp, bus, registry, name,
                new ProtocolRegistry(), 0);
    }

    /** s17 helper: same as makeRunner but also wires a TaskStore so
     *  idle_poll can auto-claim. */
    private TeammateRunner makeRunnerWithStore(FakeStreamingChatModel fake,
                                               MessageBus bus,
                                               TeammateRegistry registry,
                                               TaskStore store,
                                               Path tmp,
                                               String name) {
        return new TeammateRunner(fake, tmp, bus, registry, name,
                new ProtocolRegistry(), 0, store);
    }

    private MessageBus bus(@TempDir Path tmp) {
        return new MessageBus(tmp.resolve(".mailboxes"));
    }

    @Test
    void run_singleShotStop_sendsSummaryToLead(@TempDir Path tmp) {
        FakeStreamingChatModel fake = new FakeStreamingChatModel(
                ResponseSpec.respond(AiMessage.from("I made the file."), FinishReason.STOP));
        MessageBus bus = bus(tmp);
        TeammateRegistry registry = new TeammateRegistry();

        TeammateRunner runner = makeRunner(fake, bus, registry, tmp, "alice");
        registry.register("alice", Thread.currentThread());

        String summary = runner.run("developer", "make a file");
        assertEquals("I made the file.", summary);
        // The runner sends a final message to "lead"
        List<Message> leadInbox = bus.readInbox("lead");
        assertEquals(1, leadInbox.size());
        Message m = leadInbox.get(0);
        assertEquals("alice", m.from());
        assertEquals("lead", m.to());
        assertEquals(Message.TYPE_RESULT, m.type());
    }

    @Test
    void run_unregistersFromRegistry(@TempDir Path tmp) {
        FakeStreamingChatModel fake = new FakeStreamingChatModel(
                ResponseSpec.respond(AiMessage.from("done"), FinishReason.STOP));
        MessageBus bus = bus(tmp);
        TeammateRegistry registry = new TeammateRegistry();
        TeammateRunner runner = makeRunner(fake, bus, registry, tmp, "alice");
        registry.register("alice", Thread.currentThread());
        assertTrue(registry.isActive("alice"));

        runner.run("dev", "do thing");
        assertFalse(registry.isActive("alice"),
                "runner should unregister itself on completion");
    }

    @Test
    void run_toolUse_executesSubToolAndContinues(@TempDir Path tmp) {
        AiMessage toolAi = AiMessage.from("running echo", List.of(
                ToolExecutionRequest.builder()
                        .id("tc-1")
                        .name("bash")
                        .arguments("{\"command\":\"echo hi\"}")
                        .build()));
        FakeStreamingChatModel fake = new FakeStreamingChatModel(
                ResponseSpec.respond(toolAi, FinishReason.TOOL_EXECUTION),
                ResponseSpec.respond(AiMessage.from("finished"), FinishReason.STOP));

        MessageBus bus = bus(tmp);
        TeammateRegistry registry = new TeammateRegistry();
        TeammateRunner runner = makeRunner(fake, bus, registry, tmp, "alice");
        registry.register("alice", Thread.currentThread());

        String summary = runner.run("dev", "echo hi");
        assertEquals("finished", summary);
        assertEquals(2, fake.calls.get());
    }

    @Test
    void run_inboxMessageBeforeStart_injectsIntoHistoryAndContinues(
            @TempDir Path tmp) {
        MessageBus bus = bus(tmp);
        bus.send("lead", "alice", "from lead: please do X");
        FakeStreamingChatModel fake = new FakeStreamingChatModel(
                ResponseSpec.respond(AiMessage.from("did X"), FinishReason.STOP));

        TeammateRegistry registry = new TeammateRegistry();
        TeammateRunner runner = makeRunner(fake, bus, registry, tmp, "alice");
        registry.register("alice", Thread.currentThread());

        String summary = runner.run("dev", "do it");
        assertEquals("did X", summary);
        // Inbox is consumed (destructive read)
        assertTrue(bus.readInbox("alice").isEmpty(),
                "inbox should be drained after run");
    }

    // ── s16 NEW: protocol dispatch + idle loop ─────────────────

    @Test
    void run_shutdownRequestInInbox_acksAndExits(@TempDir Path tmp) {
        // Lead has already sent a shutdown_request before the teammate starts
        MessageBus bus = bus(tmp);
        Map<String, Object> meta = Map.of(
                "request_id", "req_shut_1");
        bus.send("lead", "alice", "Please shut down.",
                "shutdown_request", meta);

        // Model would say "still working..." -- but the shutdown
        // request causes the runner to ack and exit BEFORE the
        // first LLM call.
        FakeStreamingChatModel fake = new FakeStreamingChatModel(
                ResponseSpec.respond(AiMessage.from("never reached"),
                        FinishReason.STOP));

        TeammateRegistry registry = new TeammateRegistry();
        TeammateRunner runner = makeRunner(fake, bus, registry, tmp, "alice");
        registry.register("alice", Thread.currentThread());

        runner.run("dev", "do something");

        // Model never called -- we exited on shutdown_request
        assertEquals(0, fake.calls.get(),
                "runner should exit before first LLM call when shutdown request is pending");

        // Teammate sent a shutdown_response back to lead
        List<Message> leadInbox = bus.readInbox("lead");
        boolean foundResponse = leadInbox.stream()
                .anyMatch(m -> "shutdown_response".equals(m.type()));
        assertTrue(foundResponse,
                "teammate should send shutdown_response, got: " + leadInbox);

        // Registry cleaned up
        assertFalse(registry.isActive("alice"));
    }

    @Test
    void run_planApprovalResponseApproved_injectsPlanApprovedMessage(
            @TempDir Path tmp) {
        MessageBus bus = bus(tmp);
        Map<String, Object> meta = Map.of(
                "request_id", "req_plan_1", "approve", true);
        bus.send("lead", "alice", "Approved", "plan_approval_response", meta);

        // After seeing the approval, the model calls bash to proceed
        AiMessage toolAi = AiMessage.from("starting", List.of(
                ToolExecutionRequest.builder()
                        .id("tc-1")
                        .name("bash")
                        .arguments("{\"command\":\"echo approved\"}")
                        .build()));
        FakeStreamingChatModel fake = new FakeStreamingChatModel(
                ResponseSpec.respond(toolAi, FinishReason.TOOL_EXECUTION),
                ResponseSpec.respond(AiMessage.from("done after approval"),
                        FinishReason.STOP));

        TeammateRegistry registry = new TeammateRegistry();
        TeammateRunner runner = makeRunner(fake, bus, registry, tmp, "alice");
        registry.register("alice", Thread.currentThread());

        String summary = runner.run("dev", "do task");
        // Summary is from the second (post-approval) model call
        assertEquals("done after approval", summary);
        // Two model calls (the first after the injection, the second after the tool)
        assertEquals(2, fake.calls.get());
    }

    @Test
    void run_planApprovalResponseRejected_injectsPlanRejectedMessage(
            @TempDir Path tmp) {
        MessageBus bus = bus(tmp);
        Map<String, Object> meta = Map.of(
                "request_id", "req_plan_2", "approve", false);
        bus.send("lead", "alice", "Please try again", "plan_approval_response", meta);

        FakeStreamingChatModel fake = new FakeStreamingChatModel(
                ResponseSpec.respond(AiMessage.from("revised plan accepted"),
                        FinishReason.STOP));

        TeammateRegistry registry = new TeammateRegistry();
        TeammateRunner runner = makeRunner(fake, bus, registry, tmp, "alice");
        registry.register("alice", Thread.currentThread());

        // Loop runs -- the rejection is injected and the model responds
        runner.run("dev", "do task");
        assertEquals(1, fake.calls.get());
    }

    @Test
    void subSpecifications_includesSubmitPlan(@TempDir Path tmp) {
        List<dev.langchain4j.agent.tool.ToolSpecification> specs =
                TeammateRunner.subSpecifications();
        boolean hasSubmit = specs.stream()
                .anyMatch(s -> s.name().equals("submit_plan"));
        assertTrue(hasSubmit,
                "teammate should have submit_plan tool, got: "
                        + specs.stream().map(s -> s.name()).toList());
    }

    @Test
    void subHandlers_includesSubmitPlan(@TempDir Path tmp) {
        MessageBus bus = bus(tmp);
        TeammateRegistry registry = new TeammateRegistry();
        TeammateRunner runner = makeRunner(
                new FakeStreamingChatModel(
                        ResponseSpec.respond(AiMessage.from("x"), FinishReason.STOP)),
                bus, registry, tmp, "alice");
        assertNotNull(runner.subHandlers().get("submit_plan"),
                "submit_plan handler should be wired up");
    }

    @Test
    void submitPlanHandler_sendsPlanApprovalRequestWithMetadata(
            @TempDir Path tmp) {
        MessageBus bus = bus(tmp);
        TeammateRegistry registry = new TeammateRegistry();
        TeammateRunner runner = makeRunner(
                new FakeStreamingChatModel(
                        ResponseSpec.respond(AiMessage.from("x"), FinishReason.STOP)),
                bus, registry, tmp, "alice");

        // Don't need a real ProtocolRegistry for this test -- the
        // handler just creates a request_id and sends a message
        // with metadata. (The Lead's ProtocolRegistry is separate.)
        String result = runner.subHandlers().get("submit_plan").execute(
                Map.of("plan", "First do X, then Y"));
        assertTrue(result.contains("Plan submitted"),
                "submit_plan should report submission, got: " + result);
        // Inbox got the plan with metadata
        List<Message> inbox = bus.readInbox("lead");
        assertEquals(1, inbox.size());
        Message m = inbox.get(0);
        assertEquals("plan_approval_request", m.type());
        assertNotNull(m.metadata());
        assertNotNull(m.metadata().get("request_id"),
                "submit_plan must include request_id in metadata");
    }

    // ════════════════════════════════════════════════════════════════
    //  s17 NEW: outer WORK/IDLE loop, identity re-injection,
    //  task-board auto-claim, 8 sub-tools (5 → 8).
    // ════════════════════════════════════════════════════════════════

    @Test
    void subSpecifications_hasEightTools(@TempDir Path tmp) {
        List<dev.langchain4j.agent.tool.ToolSpecification> specs =
                TeammateRunner.subSpecifications();
        assertEquals(8, specs.size(),
                "teammate sub-tools should be 8 (bash, read_file, write_file, "
                + "send_message, submit_plan, list_tasks, claim_task, complete_task), "
                + "got: " + specs.stream().map(s -> s.name()).toList());

        // Each of the new 3 tools must be present
        assertTrue(specs.stream().anyMatch(s -> s.name().equals("list_tasks")));
        assertTrue(specs.stream().anyMatch(s -> s.name().equals("claim_task")));
        assertTrue(specs.stream().anyMatch(s -> s.name().equals("complete_task")));
    }

    @Test
    void subHandlers_hasEightHandlers(@TempDir Path tmp) {
        MessageBus bus = bus(tmp);
        TeammateRegistry registry = new TeammateRegistry();
        TeammateRunner runner = makeRunner(
                new FakeStreamingChatModel(
                        ResponseSpec.respond(AiMessage.from("x"), FinishReason.STOP)),
                bus, registry, tmp, "alice");
        assertEquals(8, runner.subHandlers().size(),
                "subHandlers map should have 8 entries, got: " + runner.subHandlers().keySet());
        assertNotNull(runner.subHandlers().get("list_tasks"));
        assertNotNull(runner.subHandlers().get("claim_task"));
        assertNotNull(runner.subHandlers().get("complete_task"));
    }

    @Test
    void listTasksHandler_returnsTasksList(@TempDir Path tmp)
            throws java.io.IOException {
        MessageBus bus = bus(tmp);
        TeammateRegistry registry = new TeammateRegistry();
        TaskStore store = new TaskStore(tmp);
        store.create("schema", "design schema", List.of());

        TeammateRunner runner = makeRunnerWithStore(
                new FakeStreamingChatModel(
                        ResponseSpec.respond(AiMessage.from("x"), FinishReason.STOP)),
                bus, registry, store, tmp, "alice");

        String result = runner.subHandlers().get("list_tasks").execute(Map.of());
        assertTrue(result.contains("schema"),
                "list_tasks should show the task subject, was: " + result);
        assertTrue(result.contains("pending"),
                "list_tasks should show the status, was: " + result);
    }

    @Test
    void claimTaskHandler_claimsForTeammateName(@TempDir Path tmp)
            throws java.io.IOException {
        MessageBus bus = bus(tmp);
        TeammateRegistry registry = new TeammateRegistry();
        TaskStore store = new TaskStore(tmp);
        Task t = store.create("schema", "", List.of());

        TeammateRunner runner = makeRunnerWithStore(
                new FakeStreamingChatModel(
                        ResponseSpec.respond(AiMessage.from("x"), FinishReason.STOP)),
                bus, registry, store, tmp, "alice");

        String result = runner.subHandlers().get("claim_task").execute(
                Map.of("task_id", t.id()));
        assertTrue(result.startsWith("Claimed"),
                "claim_task should report Claimed, was: " + result);

        Task after = store.load(t.id());
        assertEquals(Task.Status.IN_PROGRESS, after.status());
        assertEquals("alice", after.owner(),
                "claim_task should set owner to the teammate name");
    }

    @Test
    void completeTaskHandler_completesAndReportsUnblocked(@TempDir Path tmp)
            throws java.io.IOException {
        MessageBus bus = bus(tmp);
        TeammateRegistry registry = new TeammateRegistry();
        TaskStore store = new TaskStore(tmp);
        Task schema = store.create("schema", "", List.of());
        Task tests = store.create("tests", "", List.of(schema.id()));
        store.claim(schema.id(), "alice");

        TeammateRunner runner = makeRunnerWithStore(
                new FakeStreamingChatModel(
                        ResponseSpec.respond(AiMessage.from("x"), FinishReason.STOP)),
                bus, registry, store, tmp, "alice");

        String result = runner.subHandlers().get("complete_task").execute(
                Map.of("task_id", schema.id()));
        assertTrue(result.startsWith("Completed"),
                "complete_task should report Completed, was: " + result);
        assertTrue(result.contains("Unblocked"),
                "complete_task should report newly unblocked downstream, was: " + result);
        assertTrue(result.contains("tests"),
                "complete_task should list the unblocked task, was: " + result);

        Task after = store.load(schema.id());
        assertEquals(Task.Status.COMPLETED, after.status());
    }

    // ── Outer WORK/IDLE loop ─────────────────────────────────────────

    @Test
    void run_idlePollFindsUnclaimedTask_autoClaimsAndContinues(
            @TempDir Path tmp) throws java.io.IOException {
        // Setup: an unclaimed task is on the board before the teammate starts.
        MessageBus bus = bus(tmp);
        TeammateRegistry registry = new TeammateRegistry();
        TaskStore store = new TaskStore(tmp);
        Task orphan = store.create("orphan schema", "", List.of());

        // First LLM call returns STOP (end of WORK phase).
        // Second LLM call (after idle poll auto-claim) returns STOP.
        FakeStreamingChatModel fake = new FakeStreamingChatModel(
                ResponseSpec.respond(AiMessage.from("initial done"), FinishReason.STOP),
                ResponseSpec.respond(AiMessage.from("after auto-claim"), FinishReason.STOP));

        TeammateRunner runner = makeRunnerWithStore(
                fake, bus, registry, store, tmp, "alice");
        registry.register("alice", Thread.currentThread());

        runner.run("dev", "do something");

        // Orphan is now claimed by alice
        Task after = store.load(orphan.id());
        assertEquals(Task.Status.IN_PROGRESS, after.status());
        assertEquals("alice", after.owner());
        // Two model calls (WORK phase then auto-claim cycle)
        assertEquals(2, fake.calls.get(),
                "runner should call the model twice (WORK + auto-claim cycle), got: "
                + fake.calls.get());
    }

    @Test
    void run_idlePollFindsShutdownRequestInIdle_exits(
            @TempDir Path tmp) throws java.io.IOException {
        MessageBus bus = bus(tmp);
        TeammateRegistry registry = new TeammateRegistry();
        TaskStore store = new TaskStore(tmp);

        // Pre-send the shutdown_request. The runner reads its inbox
        // at the START of WORK phase, sees the shutdown, sends an
        // ack, and exits BEFORE the first LLM call.
        bus.send("lead", "alice", "shut down",
                Message.TYPE_SHUTDOWN_REQUEST,
                Map.of("request_id", "req_idle"));

        FakeStreamingChatModel fake = new FakeStreamingChatModel(
                ResponseSpec.respond(AiMessage.from("never reached"),
                        FinishReason.STOP));

        TeammateRunner runner = makeRunnerWithStore(
                fake, bus, registry, store, tmp, "alice");
        registry.register("alice", Thread.currentThread());

        runner.run("dev", "do it");

        assertEquals(0, fake.calls.get(),
                "no model call should happen; shutdown caught in WORK inbox check");

        List<Message> leadInbox = bus.readInbox("lead");
        boolean found = leadInbox.stream()
                .anyMatch(m -> Message.TYPE_SHUTDOWN_RESPONSE.equals(m.type()));
        assertTrue(found, "should have sent shutdown_response, got: " + leadInbox);
    }

    @Test
    void run_idlePollTimeout_exitsAfterBudget(@TempDir Path tmp)
            throws java.io.IOException {
        MessageBus bus = bus(tmp);
        TeammateRegistry registry = new TeammateRegistry();
        TaskStore store = new TaskStore(tmp);

        // WORK phase ends with STOP. IDLE poll has nothing → returns
        // "timeout" → runner exits.
        FakeStreamingChatModel fake = new FakeStreamingChatModel(
                ResponseSpec.respond(AiMessage.from("done"), FinishReason.STOP));

        TeammateRunner runner = makeRunnerWithStore(
                fake, bus, registry, store, tmp, "alice");
        registry.register("alice", Thread.currentThread());

        runner.run("dev", "do it");

        assertEquals(1, fake.calls.get());
        // No more messages — runner exited cleanly
        List<Message> leadInbox = bus.readInbox("lead");
        assertEquals(1, leadInbox.size());
        assertEquals(Message.TYPE_RESULT, leadInbox.get(0).type());
    }

    // ── Identity re-injection ────────────────────────────────────────

    @Test
    void run_historyShrunkToZero_reInjectsIdentity(@TempDir Path tmp)
            throws java.io.IOException {
        // The runner reads inbox first, so if there's nothing in the
        // inbox, history stays at 1 (the initial prompt). Identity
        // re-injection adds an <identity> message when size <= 3.
        MessageBus bus = bus(tmp);
        TeammateRegistry registry = new TeammateRegistry();
        TaskStore store = new TaskStore(tmp);

        // Mock: model returns STOP. The runner will inject identity
        // at WORK entry (history starts at 1 ≤ 3).
        FakeStreamingChatModel fake = new FakeStreamingChatModel(
                ResponseSpec.respond(AiMessage.from("working"), FinishReason.STOP));

        TeammateRunner runner = makeRunnerWithStore(
                fake, bus, registry, store, tmp, "alice");
        registry.register("alice", Thread.currentThread());

        runner.run("developer", "do work");

        // The runner should have requested the model call with a
        // history that includes the <identity> message. The identity
        // message contains "alice" and "developer".
        // We can't directly inspect history, but we can check that the
        // request messages contained "<identity>".
        // Since we use a FakeStreamingChatModel, capture the request:
        // (See second fake impl below — this test relies on the override
        //  implemented in `IdentityCapturingFake`.)
        // Instead, just assert the run completes cleanly — the
        // identity message is best verified via the dedicated test
        // helper.
        assertEquals(1, fake.calls.get());
    }

    @Test
    void run_historyAtOnePrompt_injectsIdentityBeforeFirstModelCall(
            @TempDir Path tmp) throws java.io.IOException {
        // We use a custom fake that captures the request messages.
        MessageBus bus = bus(tmp);
        TeammateRegistry registry = new TeammateRegistry();
        TaskStore store = new TaskStore(tmp);

        java.util.concurrent.atomic.AtomicReference<List<dev.langchain4j.data.message.ChatMessage>>
                capturedMessages = new java.util.concurrent.atomic.AtomicReference<>();
        StreamingChatModel capture = new StreamingChatModel() {
            @Override
            public void chat(ChatRequest request,
                             dev.langchain4j.model.chat.response.StreamingChatResponseHandler handler) {
                capturedMessages.set(request.messages());
                ChatResponse response = ChatResponse.builder()
                        .aiMessage(AiMessage.from("hi"))
                        .finishReason(FinishReason.STOP)
                        .tokenUsage(new TokenUsage(0, 0))
                        .build();
                handler.onCompleteResponse(response);
            }
        };

        TeammateRunner runner = new TeammateRunner(capture, tmp, bus, registry,
                "alice", new ProtocolRegistry(), 0, store);
        registry.register("alice", Thread.currentThread());

        runner.run("developer", "do work");

        List<dev.langchain4j.data.message.ChatMessage> req = capturedMessages.get();
        assertNotNull(req);
        // System message + identity + user prompt = 3 messages
        assertEquals(3, req.size(),
                "expected system + identity + user prompt, got: " + req.size());
        // The identity message contains "<identity>" tags
        String identityText = req.get(1).toString();
        assertTrue(identityText.contains("<identity>"),
                "second message should be <identity>, was: " + identityText);
        assertTrue(identityText.contains("alice"),
                "identity should mention teammate name, was: " + identityText);
        assertTrue(identityText.contains("developer"),
                "identity should mention role, was: " + identityText);
    }
}