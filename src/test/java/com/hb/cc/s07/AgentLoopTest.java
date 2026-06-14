package com.hb.cc.s07;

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
import static org.junit.jupiter.api.Assertions.assertFalse;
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

    @Test
    void injectsReminderAfter3RoundsWithoutTodoWrite(@TempDir Path tmp) throws Exception {
        // Script: 3 read_file tool_uses (each increments the nag counter
        // from 0 to 1 to 2 to 3), then a 4th model call that returns STOP.
        // On turn 4 the counter hits 3 BEFORE the model call, so the loop
        // injects the <reminder> into the history first.
        Files.writeString(tmp.resolve("a.txt"), "a");
        Files.writeString(tmp.resolve("b.txt"), "b");
        Files.writeString(tmp.resolve("c.txt"), "c");

        Deque<ChatResponse> scripted = new ArrayDeque<>();
        for (String path : new String[]{"a.txt", "b.txt", "c.txt"}) {
            scripted.add(ChatResponse.builder()
                    .aiMessage(AiMessage.from(List.of(
                            ToolExecutionRequest.builder().id("r-" + path).name("read_file")
                                    .arguments("{\"path\":\"" + path + "\"}").build())))
                    .finishReason(FinishReason.TOOL_EXECUTION).build());
        }
        scripted.add(ChatResponse.builder()
                .aiMessage(AiMessage.from("done"))
                .finishReason(FinishReason.STOP).build());

        int[] callCount = {0};
        List<List<ChatMessage>> seenRequests = new ArrayList<>();
        StreamingChatModel stub = new StreamingChatModel() {
            @Override
            public void chat(ChatRequest req, StreamingChatResponseHandler handler) {
                callCount[0]++;
                seenRequests.add(new ArrayList<>(req.messages()));
                ChatResponse next = scripted.poll();
                if (next == null) {
                    handler.onError(new IllegalStateException("scripted empty"));
                    return;
                }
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
                Tools.handlers(tmp, new TodoState()),
                defaultHooks(tmp));

        List<ChatMessage> history = new ArrayList<>();
        history.add(UserMessage.from("read three files"));
        loop.run(history);

        assertEquals(4, callCount[0], "loop should have made four model calls (3 read_file + 1 stop)");

        // The 4th model call should have seen the reminder in its message list.
        // (The first 3 calls should NOT have seen the reminder.)
        List<ChatMessage> fourthRequest = seenRequests.get(3);
        boolean sawReminder = fourthRequest.stream()
                .anyMatch(m -> m instanceof UserMessage
                        && ((UserMessage) m).singleText().contains("<reminder>Update your todos.</reminder>"));
        assertTrue(sawReminder, "4th model call should have received the reminder in its message list");

        for (int i = 0; i < 3; i++) {
            List<ChatMessage> earlier = seenRequests.get(i);
            boolean leakedReminder = earlier.stream()
                    .anyMatch(m -> m instanceof UserMessage
                            && ((UserMessage) m).singleText().contains("<reminder>Update your todos.</reminder>"));
            assertFalse(leakedReminder, "model call " + (i + 1) + " should NOT have seen the reminder yet");
        }
    }

    @Test
    void todoWriteResetsNagCounter(@TempDir Path tmp) throws Exception {
        // Script: read_file, read_file, todo_write, read_file, final text.
        // The todo_write on turn 3 resets the counter; the 4th read_file
        // brings it to 1; final text ends the loop. No reminder should be
        // injected.
        Deque<ChatResponse> scripted = new ArrayDeque<>();
        scripted.add(ChatResponse.builder()
                .aiMessage(AiMessage.from(List.of(
                        ToolExecutionRequest.builder().id("c1").name("read_file")
                                .arguments("{\"path\":\"x.txt\"}").build())))
                .finishReason(FinishReason.TOOL_EXECUTION).build());
        scripted.add(ChatResponse.builder()
                .aiMessage(AiMessage.from(List.of(
                        ToolExecutionRequest.builder().id("c2").name("read_file")
                                .arguments("{\"path\":\"y.txt\"}").build())))
                .finishReason(FinishReason.TOOL_EXECUTION).build());
        scripted.add(ChatResponse.builder()
                .aiMessage(AiMessage.from(List.of(
                        ToolExecutionRequest.builder().id("c3").name("todo_write")
                                .arguments("{\"todos\":[{\"content\":\"x\",\"status\":\"completed\"}]}")
                                .build())))
                .finishReason(FinishReason.TOOL_EXECUTION).build());
        scripted.add(ChatResponse.builder()
                .aiMessage(AiMessage.from(List.of(
                        ToolExecutionRequest.builder().id("c4").name("read_file")
                                .arguments("{\"path\":\"z.txt\"}").build())))
                .finishReason(FinishReason.TOOL_EXECUTION).build());
        scripted.add(ChatResponse.builder()
                .aiMessage(AiMessage.from("done"))
                .finishReason(FinishReason.STOP).build());

        Files.writeString(tmp.resolve("x.txt"), "x");
        Files.writeString(tmp.resolve("y.txt"), "y");
        Files.writeString(tmp.resolve("z.txt"), "z");

        int[] callCount = {0};
        List<List<ChatMessage>> seenRequests = new ArrayList<>();
        StreamingChatModel stub = new StreamingChatModel() {
            @Override
            public void chat(ChatRequest req, StreamingChatResponseHandler handler) {
                callCount[0]++;
                seenRequests.add(new ArrayList<>(req.messages()));
                ChatResponse next = scripted.poll();
                if (next == null) {
                    handler.onError(new IllegalStateException("scripted empty"));
                    return;
                }
                handler.onPartialResponse(next.aiMessage().text());
                handler.onCompleteResponse(next);
            }
        };

        AgentLoop loop = new AgentLoop(
                stub,
                SystemMessage.from("test"),
                Tools.specifications(),
                Tools.handlers(tmp, new TodoState()),
                defaultHooks(tmp));

        List<ChatMessage> history = new ArrayList<>();
        history.add(UserMessage.from("read three files"));
        loop.run(history);

        assertEquals(5, callCount[0], "loop should have made five model calls");

        // No model call should have seen the reminder.
        for (int i = 0; i < callCount[0]; i++) {
            List<ChatMessage> msgs = seenRequests.get(i);
            boolean leaked = msgs.stream()
                    .anyMatch(m -> m instanceof UserMessage
                            && ((UserMessage) m).singleText().contains("<reminder>Update your todos.</reminder>"));
            assertFalse(leaked, "model call " + (i + 1) + " should NOT have seen the reminder");
        }
    }

    @Test
    void parentTaskCallReceivesSubagentSummary(@TempDir Path tmp) throws Exception {
        // Parent loop scripts: task tool_use -> STOP with final text.
        // The sub-agent's loop scripts: tool_use (read_file) -> STOP with summary.
        // The parent should see ONLY the sub-agent's summary as the tool result.
        Files.writeString(tmp.resolve("a.txt"), "x");

        Deque<ChatResponse> parentScripted = new ArrayDeque<>();
        parentScripted.add(ChatResponse.builder()
                .aiMessage(AiMessage.from(List.of(
                        ToolExecutionRequest.builder().id("parent-task").name("task")
                                .arguments("{\"description\":\"summarise a.txt\"}").build())))
                .finishReason(FinishReason.TOOL_EXECUTION).build());
        parentScripted.add(ChatResponse.builder()
                .aiMessage(AiMessage.from("got the sub-agent summary, thanks"))
                .finishReason(FinishReason.STOP).build());

        Deque<ChatResponse> subScripted = new ArrayDeque<>();
        subScripted.add(ChatResponse.builder()
                .aiMessage(AiMessage.from(List.of(
                        ToolExecutionRequest.builder().id("sub-r").name("read_file")
                                .arguments("{\"path\":\"a.txt\"}").build())))
                .finishReason(FinishReason.TOOL_EXECUTION).build());
        subScripted.add(ChatResponse.builder()
                .aiMessage(AiMessage.from("a.txt is one line: 'x'"))
                .finishReason(FinishReason.STOP).build());

        int[] parentCalls = {0};
        int[] subCalls = {0};
        StreamingChatModel parentStub = new StreamingChatModel() {
            @Override
            public void chat(ChatRequest req, StreamingChatResponseHandler handler) {
                parentCalls[0]++;
                ChatResponse next = parentScripted.poll();
                if (next == null) {
                    handler.onError(new IllegalStateException("parent scripted empty"));
                    return;
                }
                if (next.aiMessage().text() != null) {
                    handler.onPartialResponse(next.aiMessage().text());
                }
                handler.onCompleteResponse(next);
            }
        };
        StreamingChatModel subStub = new StreamingChatModel() {
            @Override
            public void chat(ChatRequest req, StreamingChatResponseHandler handler) {
                subCalls[0]++;
                ChatResponse next = subScripted.poll();
                if (next == null) {
                    handler.onError(new IllegalStateException("sub scripted empty"));
                    return;
                }
                if (next.aiMessage().text() != null) {
                    handler.onPartialResponse(next.aiMessage().text());
                }
                handler.onCompleteResponse(next);
            }
        };

        Subagent sub = new Subagent(
                subStub,
                SystemMessage.from("sub"),
                Tools.subSpecifications(),
                Tools.handlers(tmp, new TodoState()),
                new HookRegistry());

        AgentLoop loop = new AgentLoop(
                parentStub,
                SystemMessage.from("test"),
                Tools.specifications(),
                Tools.handlers(tmp, new TodoState(), sub),
                defaultHooks(tmp));

        List<ChatMessage> history = new ArrayList<>();
        history.add(UserMessage.from("use a subtask to summarise a.txt"));
        AiMessage last = loop.run(history);

        assertEquals("got the sub-agent summary, thanks", last.text());
        assertEquals(2, parentCalls[0], "parent loop should have made two model calls");
        assertEquals(2, subCalls[0], "sub-agent should have made two model calls (1 read_file + 1 stop)");

        // The parent history should contain a ToolExecutionResultMessage whose
        // text is the sub-agent's summary.
        boolean sawSummary = history.stream()
                .filter(m -> m instanceof ToolExecutionResultMessage)
                .map(m -> (ToolExecutionResultMessage) m)
                .anyMatch(t -> "a.txt is one line: 'x'".equals(t.text()));
        assertTrue(sawSummary, "parent history should contain the sub-agent's summary as a tool result");
    }

    @Test
    void systemPromptIncludesSkillCatalog(@TempDir Path tmp) throws Exception {
        // Build a skills/ dir with one SKILL.md
        Path skillsDir = tmp.resolve("skills");
        Files.createDirectories(skillsDir.resolve("test-skill"));
        Files.writeString(skillsDir.resolve("test-skill/SKILL.md"),
                "---\nname: test-skill\ndescription: a test skill\n---\nbody");
        SkillRegistry registry = new SkillRegistry(skillsDir);

        // Build the system prompt the way Main does
        String catalog = registry.catalog();
        assertTrue(catalog.contains("- **test-skill**: a test skill"),
                "catalog should contain the test skill, was: " + catalog);

        // Now wire the same registry into the dispatch and drive a single
        // scripted model call to confirm the catalog makes it into the
        // SYSTEM message the model actually sees.
        Deque<ChatResponse> scripted = new ArrayDeque<>();
        scripted.add(ChatResponse.builder()
                .aiMessage(AiMessage.from("ok"))
                .finishReason(FinishReason.STOP).build());
        List<ChatRequest> seen = new ArrayList<>();
        StreamingChatModel stub = new StreamingChatModel() {
            @Override
            public void chat(ChatRequest req, StreamingChatResponseHandler handler) {
                seen.add(req);
                ChatResponse next = scripted.poll();
                handler.onPartialResponse(next.aiMessage().text());
                handler.onCompleteResponse(next);
            }
        };

        SystemMessage system = SystemMessage.from(
                "You are a coding agent.\nSkills available:\n" + catalog
                        + "\nUse load_skill to get full details when needed.");

        Subagent subStub = new Subagent(
                stub, SystemMessage.from("sub"),
                Tools.subSpecifications(), Tools.handlers(tmp, new TodoState()),
                new HookRegistry());

        AgentLoop loop = new AgentLoop(
                stub,
                system,
                Tools.specifications(),
                Tools.handlers(tmp, new TodoState(), subStub, registry),
                new HookRegistry());

        List<ChatMessage> history = new ArrayList<>();
        history.add(UserMessage.from("what skills are available?"));
        loop.run(history);

        ChatRequest first = seen.get(0);
        ChatMessage sysMsg = first.messages().get(0);
        assertTrue(sysMsg instanceof SystemMessage, "first message should be the system message");
        assertTrue(((SystemMessage) sysMsg).text().contains("- **test-skill**: a test skill"),
                "system message should include the catalog line; was: " + ((SystemMessage) sysMsg).text());
    }
}
