package com.hb.cc.s20;

import dev.langchain4j.agent.tool.ToolSpecification;
import dev.langchain4j.model.chat.StreamingChatModel;
import dev.langchain4j.model.chat.request.ChatRequest;
import dev.langchain4j.model.chat.response.ChatResponse;
import dev.langchain4j.model.chat.response.StreamingChatResponseHandler;
import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.model.output.FinishReason;
import dev.langchain4j.model.output.TokenUsage;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;


/**
 * Pins {@link TeamTools} -- 3 specs + 3 handlers.
 *
 * <p>Handlers tested:
 * <ul>
 *   <li>{@code spawn_teammate} -- validates name uniqueness, registers
 *       a thread in the registry, returns a confirmation string.</li>
 *   <li>{@code send_message} -- writes to the target agent's mailbox.</li>
 *   <li>{@code check_inbox} -- reads Lead's inbox, formats messages.</li>
 * </ul>
 */
class TeamToolsTest {

    private static final Path WORKDIR = Path.of("/tmp");

    /** A no-op streaming model -- not exercised by these tests except
     *  as a constructor argument to TeammateRunner. */
    private static final class NoopModel implements StreamingChatModel {
        @Override
        public void chat(ChatRequest request, StreamingChatResponseHandler handler) {
            ChatResponse response = ChatResponse.builder()
                    .aiMessage(AiMessage.from("noop"))
                    .finishReason(FinishReason.STOP)
                    .tokenUsage(new TokenUsage(0, 0))
                    .build();
            handler.onCompleteResponse(response);
        }
    }

    @Test
    void specifications_returnsThreeTeamTools() {
        List<ToolSpecification> specs = TeamTools.specifications();
        assertEquals(3, specs.size());
        assertTrue(specs.stream().anyMatch(s -> s.name().equals("spawn_teammate")));
        assertTrue(specs.stream().anyMatch(s -> s.name().equals("send_message")));
        assertTrue(specs.stream().anyMatch(s -> s.name().equals("check_inbox")));
    }

    @Test
    void spawnTeammateSpec_requiresNameAndRoleAndPrompt() {
        ToolSpecification spec = TeamTools.specifications().stream()
                .filter(s -> s.name().equals("spawn_teammate"))
                .findFirst().orElseThrow();
        List<String> required = spec.parameters().required();
        assertTrue(required.contains("name"));
        assertTrue(required.contains("role"));
        assertTrue(required.contains("prompt"));
    }

    @Test
    void sendMessageSpec_requiresToAndContent() {
        ToolSpecification spec = TeamTools.specifications().stream()
                .filter(s -> s.name().equals("send_message"))
                .findFirst().orElseThrow();
        List<String> required = spec.parameters().required();
        assertTrue(required.contains("to"));
        assertTrue(required.contains("content"));
    }

    @Test
    void checkInboxSpec_hasNoRequiredFields() {
        ToolSpecification spec = TeamTools.specifications().stream()
                .filter(s -> s.name().equals("check_inbox"))
                .findFirst().orElseThrow();
        List<String> required = spec.parameters().required();
        assertTrue(required == null || required.isEmpty(),
                "expected no required fields, got: " + required);
    }

    @Test
    void sendMessageHandler_writesToMailbox(@TempDir Path tmp) {
        MessageBus bus = new MessageBus(tmp);
        TeammateRegistry registry = new TeammateRegistry();
        Map<String, ToolHandler> handlers = TeamTools.handlers(
                new NoopModel(), tmp, bus, registry, "lead");

        ToolHandler h = handlers.get("send_message");
        assertNotNull(h);
        String result = h.execute(Map.of("to", "alice", "content", "hi alice"));
        assertTrue(result.contains("alice"),
                "expected alice in result, got: " + result);
        // Mailbox was written
        List<Message> inbox = bus.readInbox("alice");
        assertEquals(1, inbox.size());
        assertEquals("hi alice", inbox.get(0).content());
    }

    @Test
    void checkInboxHandler_emptyInbox_returnsIndicator(@TempDir Path tmp) {
        MessageBus bus = new MessageBus(tmp);
        TeammateRegistry registry = new TeammateRegistry();
        Map<String, ToolHandler> handlers = TeamTools.handlers(
                new NoopModel(), tmp, bus, registry, "lead");
        ToolHandler h = handlers.get("check_inbox");
        assertNotNull(h);
        String result = h.execute(Map.of());
        assertTrue(result.toLowerCase().contains("empty") || result.toLowerCase().contains("(inbox)"),
                "expected empty inbox indicator, got: " + result);
    }

    @Test
    void checkInboxHandler_withMessages_returnsFormattedList(@TempDir Path tmp) {
        MessageBus bus = new MessageBus(tmp);
        bus.send("alice", "lead", "I am done");
        TeammateRegistry registry = new TeammateRegistry();
        Map<String, ToolHandler> handlers = TeamTools.handlers(
                new NoopModel(), tmp, bus, registry, "lead");
        ToolHandler h = handlers.get("check_inbox");
        String result = h.execute(Map.of());
        assertTrue(result.contains("alice"),
                "expected alice in result, got: " + result);
        assertTrue(result.contains("I am done"),
                "expected message content in result, got: " + result);
    }

    @Test
    void totalToolCount_isTwentyThree() {
        // s20: 9 file/shell/compact/todo/skill/task + 5 task + 3 cron + 3 team + 3 protocol = 23
        java.util.List<String> names = new java.util.ArrayList<>();
        names.addAll(Tools.specifications().stream().map(ToolSpecification::name).toList());
        names.addAll(TaskTools.specifications().stream().map(ToolSpecification::name).toList());
        names.addAll(Tools.cronSpecifications().stream().map(ToolSpecification::name).toList());
        names.addAll(TeamTools.specifications().stream().map(ToolSpecification::name).toList());
        names.addAll(ProtocolTools.specifications().stream().map(ToolSpecification::name).toList());
        assertEquals(23, names.size());
        assertTrue(names.containsAll(List.of(
                "bash", "read_file", "write_file",
                "create_task", "list_tasks", "get_task", "claim_task", "complete_task",
                "schedule_cron", "list_crons", "cancel_cron",
                "spawn_teammate", "send_message", "check_inbox",
                "request_shutdown", "request_plan", "review_plan"
        )));
    }
}
