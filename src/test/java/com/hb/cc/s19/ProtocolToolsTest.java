package com.hb.cc.s19;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Unit tests for {@link ProtocolTools}.
 *
 * <p>The 3 Lead protocol tools:
 * <ul>
 *   <li>{@code request_shutdown} -- send a {@code shutdown_request}
 *       to a teammate; record a pending ProtocolState in the
 *       registry.</li>
 *   <li>{@code request_plan} -- send a normal message asking the
 *       teammate to submit a plan.</li>
 *   <li>{@code review_plan} -- resolve a pending plan request;
 *       send {@code plan_approval_response} to the teammate.</li>
 * </ul>
 */
class ProtocolToolsTest {

    @TempDir
    Path tmp;

    private MessageBus makeBus() {
        return new MessageBus(tmp.resolve(".mailboxes"));
    }

    @Test
    void specifications_returnsThreeProtocolTools(@TempDir Path tmp) {
        List<dev.langchain4j.agent.tool.ToolSpecification> specs =
                ProtocolTools.specifications();
        assertEquals(3, specs.size());
        Set<String> names = new HashSet<>();
        for (var s : specs) names.add(s.name());
        assertTrue(names.contains("request_shutdown"));
        assertTrue(names.contains("request_plan"));
        assertTrue(names.contains("review_plan"));
    }

    @Test
    void requestShutdownSpec_requiresTeammate(@TempDir Path tmp) {
        var spec = ProtocolTools.specifications();
        var shutdown = spec.stream()
                .filter(s -> s.name().equals("request_shutdown"))
                .findFirst().orElseThrow();
        assertTrue(shutdown.parameters().required().contains("teammate"));
    }

    @Test
    void requestPlanSpec_requiresTeammateAndTask(@TempDir Path tmp) {
        var spec = ProtocolTools.specifications();
        var plan = spec.stream()
                .filter(s -> s.name().equals("request_plan"))
                .findFirst().orElseThrow();
        assertTrue(plan.parameters().required().contains("teammate"));
        assertTrue(plan.parameters().required().contains("task"));
    }

    @Test
    void reviewPlanSpec_requiresRequestIdAndApprove(@TempDir Path tmp) {
        var spec = ProtocolTools.specifications();
        var review = spec.stream()
                .filter(s -> s.name().equals("review_plan"))
                .findFirst().orElseThrow();
        assertTrue(review.parameters().required().contains("request_id"));
        assertTrue(review.parameters().required().contains("approve"));
    }

    @Test
    void requestShutdownHandler_sendsShutdownRequestAndAddsPending(
            @TempDir Path tmp) {
        MessageBus bus = makeBus();
        ProtocolRegistry reg = new ProtocolRegistry();
        var handlers = ProtocolTools.handlers(reg, bus, "lead");

        String result = handlers.get("request_shutdown").execute(
                Map.of("teammate", "alice"));
        assertTrue(result.contains("alice"));

        // Pending request in the registry
        assertEquals(1, reg.size());
        ProtocolState state = reg.pending().iterator().next();
        assertEquals("alice", state.target());
        assertEquals("shutdown", state.type());

        // Mailbox file written
        assertTrue(bus.hasMailbox("alice"));
        List<Message> inbox = bus.readInbox("alice");
        assertEquals(1, inbox.size());
        Message m = inbox.get(0);
        assertEquals("shutdown_request", m.type());
        assertNotNull(m.metadata());
        assertEquals(state.requestId(), m.metadata().get("request_id"));
    }

    @Test
    void requestShutdownHandler_duplicateTeammate_sendsAnyway() {
        // The Python allows multiple shutdown requests; we don't
        // gate on duplicate name. Just verify both succeed.
        MessageBus bus = makeBus();
        ProtocolRegistry reg = new ProtocolRegistry();
        var handlers = ProtocolTools.handlers(reg, bus, "lead");

        handlers.get("request_shutdown").execute(
                Map.of("teammate", "alice"));
        handlers.get("request_shutdown").execute(
                Map.of("teammate", "alice"));
        assertEquals(2, reg.size());
    }

    @Test
    void requestPlanHandler_sendsMessage(@TempDir Path tmp) {
        MessageBus bus = makeBus();
        ProtocolRegistry reg = new ProtocolRegistry();
        var handlers = ProtocolTools.handlers(reg, bus, "lead");

        String result = handlers.get("request_plan").execute(
                Map.of("teammate", "bob",
                       "task", "design the API"));
        assertTrue(result.contains("bob"));

        // Mailbox message with type=message
        List<Message> inbox = bus.readInbox("bob");
        assertEquals(1, inbox.size());
        Message m = inbox.get(0);
        assertEquals("message", m.type());
        assertTrue(m.content().contains("design the API"));
    }

    @Test
    void reviewPlanHandler_approve_sendsPlanApprovalResponse() {
        MessageBus bus = makeBus();
        ProtocolRegistry reg = new ProtocolRegistry();
        var handlers = ProtocolTools.handlers(reg, bus, "lead");

        // Teammate submitted a plan first
        String reqId = "req_test_1";
        reg.put(new ProtocolState(reqId, "plan_approval",
                "alice", "lead", "pending", "do X", 0.0));

        String result = handlers.get("review_plan").execute(
                Map.of("request_id", reqId,
                       "approve", true,
                       "feedback", "looks good"));
        assertTrue(result.contains("approved"));

        // State updated
        assertEquals("approved", reg.get(reqId).status());

        // Message sent to alice
        List<Message> inbox = bus.readInbox("alice");
        assertEquals(1, inbox.size());
        Message m = inbox.get(0);
        assertEquals("plan_approval_response", m.type());
        Map<String, Object> meta = m.metadata();
        assertNotNull(meta);
        assertEquals(reqId, meta.get("request_id"));
        assertEquals(true, meta.get("approve"));
    }

    @Test
    void reviewPlanHandler_reject_sendsPlanApprovalResponseWithApproveFalse() {
        MessageBus bus = makeBus();
        ProtocolRegistry reg = new ProtocolRegistry();
        var handlers = ProtocolTools.handlers(reg, bus, "lead");

        String reqId = "req_test_2";
        reg.put(new ProtocolState(reqId, "plan_approval",
                "alice", "lead", "pending", "do X", 0.0));

        handlers.get("review_plan").execute(
                Map.of("request_id", reqId,
                       "approve", false,
                       "feedback", "try again"));

        assertEquals("rejected", reg.get(reqId).status());
        Message m = bus.readInbox("alice").get(0);
        assertEquals(false, m.metadata().get("approve"));
    }

    @Test
    void reviewPlanHandler_unknownRequest_returnsError() {
        MessageBus bus = makeBus();
        ProtocolRegistry reg = new ProtocolRegistry();
        var handlers = ProtocolTools.handlers(reg, bus, "lead");

        String result = handlers.get("review_plan").execute(
                Map.of("request_id", "req_nope",
                       "approve", true));
        assertTrue(result.toLowerCase().contains("not found"));
    }

    @Test
    void reviewPlanHandler_alreadyResolved_returnsAlreadyMessage() {
        MessageBus bus = makeBus();
        ProtocolRegistry reg = new ProtocolRegistry();
        var handlers = ProtocolTools.handlers(reg, bus, "lead");

        String reqId = "req_test_3";
        reg.put(new ProtocolState(reqId, "plan_approval",
                "alice", "lead", "approved", "do X", 0.0));

        String result = handlers.get("review_plan").execute(
                Map.of("request_id", reqId,
                       "approve", false));
        assertTrue(result.toLowerCase().contains("already"));
    }
}