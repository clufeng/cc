package com.hb.cc.s04;

import dev.langchain4j.agent.tool.ToolExecutionRequest;
import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.data.message.ChatMessage;
import dev.langchain4j.data.message.SystemMessage;
import dev.langchain4j.data.message.ToolExecutionResultMessage;
import dev.langchain4j.data.message.UserMessage;
import dev.langchain4j.model.chat.StreamingChatModel;
import dev.langchain4j.model.chat.request.ChatRequest;
import dev.langchain4j.model.chat.response.ChatResponse;
import dev.langchain4j.model.chat.response.PartialThinking;
import dev.langchain4j.model.chat.response.StreamingChatResponseHandler;
import dev.langchain4j.model.output.FinishReason;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Drives {@link AgentLoop} against a scripted {@link StreamingChatModel} stub,
 * with a {@link HookRegistry} that can be configured per test.
 */
class AgentLoopTest {

    /**
     * Build a registry that mimics the production default: Permission runs as
     * a PreToolUse hook. Tests that want to deny everything register a
     * second PreToolUse hook that fires first.
     */
    private static HookRegistry defaultHooks(Path workdir) {
        HookRegistry hooks = new HookRegistry();
        hooks.register(Hooks.Event.PreToolUse, new Permission(
                workdir,
                new ByteArrayInputStream(new byte[0]),
                new PrintStream(new ByteArrayOutputStream())));
        return hooks;
    }

    @Test
    void dispatchesToolThenTerminates(@TempDir Path tmp) throws Exception {
        Files.writeString(tmp.resolve("hello.txt"), "hi");

        Deque<ChatResponse> scripted = new ArrayDeque<>();
        scripted.add(ChatResponse.builder()
                .aiMessage(AiMessage.from(List.of(
                        ToolExecutionRequest.builder()
                                .id("call-1")
                                .name("read_file")
                                .arguments("{\"path\":\"hello.txt\"}")
                                .build())))
                .finishReason(FinishReason.TOOL_EXECUTION)
                .build());
        scripted.add(ChatResponse.builder()
                .aiMessage(AiMessage.from("The file contains: hi"))
                .finishReason(FinishReason.STOP)
                .build());

        List<ChatRequest> seen = new ArrayList<>();
        StreamingChatModel stub = new StreamingChatModel() {
            @Override
            public void chat(ChatRequest req, StreamingChatResponseHandler handler) {
                seen.add(req);
                ChatResponse next = scripted.poll();
                if (next == null) {
                    handler.onError(new IllegalStateException(
                            "loop asked for more responses than scripted"));
                    return;
                }
                handler.onPartialThinking(new PartialThinking("Let me think..."));
                if (next.aiMessage().text() != null) {
                    handler.onPartialResponse(next.aiMessage().text());
                }
                handler.onCompleteResponse(next);
            }
        };

        AgentLoop loop = new AgentLoop(
                stub,
                SystemMessage.from("test"),
                Tools.specifications(),
                Tools.handlers(tmp),
                defaultHooks(tmp));

        List<ChatMessage> history = new ArrayList<>();
        history.add(UserMessage.from("Read hello.txt"));
        AiMessage last = loop.run(history);

        assertNotNull(last);
        assertEquals("The file contains: hi", last.text());
        assertTrue(scripted.isEmpty(), "loop should have consumed both scripted responses");
        assertEquals(2, seen.size(), "loop should have made exactly two model calls");

        ChatMessage tail = history.get(history.size() - 1);
        assertTrue(tail instanceof AiMessage, "final history message should be assistant text");

        boolean sawToolResult = history.stream().anyMatch(m -> m instanceof ToolExecutionResultMessage);
        assertTrue(sawToolResult, "history should contain a ToolExecutionResultMessage");
    }

    @Test
    void deniesToolWhenPreToolUseHookBlocks(@TempDir Path tmp) throws Exception {
        Deque<ChatResponse> scripted = new ArrayDeque<>();
        scripted.add(ChatResponse.builder()
                .aiMessage(AiMessage.from(List.of(
                        ToolExecutionRequest.builder()
                                .id("call-deny")
                                .name("write_file")
                                .arguments("{\"path\":\"/etc/never.txt\",\"content\":\"x\"}")
                                .build())))
                .finishReason(FinishReason.TOOL_EXECUTION)
                .build());
        scripted.add(ChatResponse.builder()
                .aiMessage(AiMessage.from("Understood, will not write there."))
                .finishReason(FinishReason.STOP)
                .build());

        StreamingChatModel stub = new StreamingChatModel() {
            @Override
            public void chat(ChatRequest req, StreamingChatResponseHandler handler) {
                ChatResponse next = scripted.poll();
                if (next == null) {
                    handler.onError(new IllegalStateException("scripted empty"));
                    return;
                }
                handler.onPartialResponse(next.aiMessage().text());
                handler.onCompleteResponse(next);
            }
        };

        // Register a hook that always denies — runs FIRST so it short-circuits
        // the default Permission hook.
        HookRegistry hooks = new HookRegistry();
        hooks.register(Hooks.Event.PreToolUse, (Hooks.PreToolUseHook)
                (n, a) -> "blocked by test hook");

        AgentLoop loop = new AgentLoop(
                stub,
                SystemMessage.from("test"),
                Tools.specifications(),
                Tools.handlers(tmp),
                hooks);

        List<ChatMessage> history = new ArrayList<>();
        history.add(UserMessage.from("write to /etc/never.txt"));
        AiMessage last = loop.run(history);

        assertEquals("Understood, will not write there.", last.text());

        List<ToolExecutionResultMessage> toolResults = history.stream()
                .filter(m -> m instanceof ToolExecutionResultMessage)
                .map(m -> (ToolExecutionResultMessage) m)
                .toList();
        assertEquals(1, toolResults.size(), "expected exactly one tool result message");
        assertEquals("blocked by test hook", toolResults.get(0).text());
    }

    @Test
    void postToolUseHookObservesOutput(@TempDir Path tmp) throws Exception {
        Files.writeString(tmp.resolve("greet.txt"), "hello world");

        Deque<ChatResponse> scripted = new ArrayDeque<>();
        scripted.add(ChatResponse.builder()
                .aiMessage(AiMessage.from(List.of(
                        ToolExecutionRequest.builder()
                                .id("call-read")
                                .name("read_file")
                                .arguments("{\"path\":\"greet.txt\"}")
                                .build())))
                .finishReason(FinishReason.TOOL_EXECUTION)
                .build());
        scripted.add(ChatResponse.builder()
                .aiMessage(AiMessage.from("done"))
                .finishReason(FinishReason.STOP)
                .build());

        StreamingChatModel stub = new StreamingChatModel() {
            @Override
            public void chat(ChatRequest req, StreamingChatResponseHandler handler) {
                ChatResponse next = scripted.poll();
                if (next == null) {
                    handler.onError(new IllegalStateException("scripted empty"));
                    return;
                }
                handler.onPartialResponse(next.aiMessage().text());
                handler.onCompleteResponse(next);
            }
        };

        // Spy PostToolUse hook
        List<String> observed = new ArrayList<>();
        HookRegistry hooks = defaultHooks(tmp);
        hooks.register(Hooks.Event.PostToolUse, (Hooks.PostToolUseHook)
                (n, a, out) -> observed.add(n + ":" + out));

        AgentLoop loop = new AgentLoop(
                stub,
                SystemMessage.from("test"),
                Tools.specifications(),
                Tools.handlers(tmp),
                hooks);

        List<ChatMessage> history = new ArrayList<>();
        history.add(UserMessage.from("read greet.txt"));
        loop.run(history);

        assertEquals(List.of("read_file:hello world"), observed,
                "PostToolUse hook should observe the tool's output");
    }

    @Test
    void stopHookForcesContinuation(@TempDir Path tmp) throws Exception {
        // Script: tool_use -> final text. The Stop hook fires on the final
        // text, returns a continuation message the first time, and null the
        // second time so the loop terminates.
        Deque<ChatResponse> scripted = new ArrayDeque<>();
        scripted.add(ChatResponse.builder()
                .aiMessage(AiMessage.from(List.of(
                        ToolExecutionRequest.builder()
                                .id("call-r")
                                .name("read_file")
                                .arguments("{\"path\":\"a.txt\"}")
                                .build())))
                .finishReason(FinishReason.TOOL_EXECUTION)
                .build());
        scripted.add(ChatResponse.builder()
                .aiMessage(AiMessage.from("dummy final text after forced continuation"))
                .finishReason(FinishReason.STOP)
                .build());
        scripted.add(ChatResponse.builder()
                .aiMessage(AiMessage.from("the real final text"))
                .finishReason(FinishReason.STOP)
                .build());

        int[] callCount = {0};
        StreamingChatModel stub = new StreamingChatModel() {
            @Override
            public void chat(ChatRequest req, StreamingChatResponseHandler handler) {
                callCount[0]++;
                ChatResponse next = scripted.poll();
                if (next == null) {
                    handler.onError(new IllegalStateException("scripted empty"));
                    return;
                }
                handler.onPartialResponse(next.aiMessage().text());
                handler.onCompleteResponse(next);
            }
        };

        Files.writeString(tmp.resolve("a.txt"), "x");

        // One-shot stop hook: fires once, returns continuation; second fire
        // returns null so the loop can terminate.
        boolean[] fired = {false};
        HookRegistry hooks = defaultHooks(tmp);
        hooks.register(Hooks.Event.Stop, (Hooks.StopHook) history -> {
            if (fired[0]) return null;
            fired[0] = true;
            return "keep going please";
        });

        AgentLoop loop = new AgentLoop(
                stub,
                SystemMessage.from("test"),
                Tools.specifications(),
                Tools.handlers(tmp),
                hooks);

        List<ChatMessage> history = new ArrayList<>();
        history.add(UserMessage.from("read a.txt"));
        AiMessage last = loop.run(history);

        assertEquals("the real final text", last.text());
        assertEquals(3, callCount[0],
                "loop should have made three model calls: 1 tool + 2 stop (one forced, one terminating)");
    }
}
