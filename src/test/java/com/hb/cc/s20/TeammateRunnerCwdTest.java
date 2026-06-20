package com.hb.cc.s20;

import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.model.chat.StreamingChatModel;
import dev.langchain4j.model.chat.request.ChatRequest;
import dev.langchain4j.model.chat.response.ChatResponse;
import dev.langchain4j.model.chat.response.StreamingChatResponseHandler;
import dev.langchain4j.model.output.FinishReason;
import dev.langchain4j.model.output.TokenUsage;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Pins the s18 cwd-switching behavior in {@link TeammateRunner}.
 *
 * <p>When a teammate claims a task with a {@code worktree} field
 * set, its {@code bash}/{@code read_file}/{@code write_file}
 * sub-tools must execute under that worktree directory. When the
 * teammate completes the task, the cwd is cleared.
 */
class TeammateRunnerCwdTest {

    private record ResponseSpec(AiMessage aiMessage, FinishReason finishReason) {}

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

    private MessageBus bus(@TempDir Path tmp) {
        return new MessageBus(tmp.resolve(".mailboxes"));
    }

    private TeammateRunner makeRunner(TaskStore store, Path tmp, String name) {
        return new TeammateRunner(
                new FakeStreamingChatModel(
                        new ResponseSpec(AiMessage.from("stop"), FinishReason.STOP)),
                tmp,
                bus(tmp),
                new TeammateRegistry(),
                name,
                new ProtocolRegistry(), 0, store);
    }

    @Test
    void claimTask_setsWorktreeContextForTeammate(@TempDir Path tmp)
            throws IOException {
        // Pre-condition: a worktree-bound task exists, worktree dir
        // exists on disk. The teammate claims it via the
        // claim_task sub-tool. After claim, bash should target the
        // worktree dir.
        TaskStore store = new TaskStore(tmp);
        Task t = store.create("auth", "do auth", List.of());
        // bind_task_to_worktree (the Lead would do this via
        // create_worktree; we shortcut it here).
        store.bindTaskToWorktree(t.id(), "auth");
        // The worktree dir is created by WorktreeRegistry.create;
        // for the test we create the dir manually so the bash
        // command has somewhere to write.
        Path wtDir = tmp.resolve(".worktrees").resolve("auth");
        Files.createDirectories(wtDir);

        TeammateRunner runner = makeRunner(store, tmp, "alice");
        var subHandlers = runner.subHandlers();

        // claim_task should set the teammate's wtCtx.
        String result = subHandlers.get("claim_task").execute(Map.of("task_id", t.id()));
        assertTrue(result.contains("Claimed"), result);

        // After claim, bash should target the worktree dir.
        // The marker file should appear in the worktree dir,
        // not in the workdir.
        Path marker = wtDir.resolve("alice-marker.txt");
        subHandlers.get("bash").execute(
                Map.of("command", "echo hi > alice-marker.txt"));
        assertTrue(Files.exists(marker),
                "expected marker in worktree dir: " + marker);
    }

    @Test
    void completeTask_clearsWorktreeContext(@TempDir Path tmp)
            throws IOException {
        TaskStore store = new TaskStore(tmp);
        Task t = store.create("auth", "do auth", List.of());
        store.bindTaskToWorktree(t.id(), "auth");
        Path wtDir = tmp.resolve(".worktrees").resolve("auth");
        Files.createDirectories(wtDir);

        TeammateRunner runner = makeRunner(store, tmp, "alice");
        var subHandlers = runner.subHandlers();

        // claim to set cwd to worktree
        subHandlers.get("claim_task").execute(Map.of("task_id", t.id()));
        // complete clears cwd AND clears task.worktree binding
        String out = subHandlers.get("complete_task").execute(Map.of("task_id", t.id()));
        assertTrue(out.contains("Completed"), out);

        // Now bash should run in the workdir, not the worktree.
        Path workdirMarker = tmp.resolve("after-complete-marker.txt");
        subHandlers.get("bash").execute(
                Map.of("command", "echo hi > after-complete-marker.txt"));
        assertTrue(Files.exists(workdirMarker),
                "expected marker in workdir after complete: " + workdirMarker);

        // The task's worktree binding should also be cleared.
        Task reloaded = store.load(t.id());
        assertEquals(null, reloaded.worktree());
    }

    @Test
    void claimTask_noWorktree_runsBashInWorkdir(@TempDir Path tmp)
            throws IOException {
        // Task without worktree binding → teammate uses workdir.
        TaskStore store = new TaskStore(tmp);
        Task t = store.create("solo", "", List.of());

        TeammateRunner runner = makeRunner(store, tmp, "alice");
        var subHandlers = runner.subHandlers();

        subHandlers.get("claim_task").execute(Map.of("task_id", t.id()));

        // Bash should run in workdir (no worktree).
        Path workdirMarker = tmp.resolve("solo-marker.txt");
        subHandlers.get("bash").execute(
                Map.of("command", "echo hi > solo-marker.txt"));
        assertTrue(Files.exists(workdirMarker),
                "expected marker in workdir when no worktree: " + workdirMarker);
    }

    @Test
    void readFile_resolvesPathAgainstWorktreeCwd(@TempDir Path tmp)
            throws IOException {
        TaskStore store = new TaskStore(tmp);
        Task t = store.create("auth", "", List.of());
        Path wtDir = tmp.resolve(".worktrees").resolve("auth");
        Files.createDirectories(wtDir);
        Files.writeString(wtDir.resolve("config.py"), "worktree-content");
        Files.writeString(tmp.resolve("config.py"), "workdir-content");
        store.bindTaskToWorktree(t.id(), "auth");

        TeammateRunner runner = makeRunner(store, tmp, "alice");
        var subHandlers = runner.subHandlers();

        subHandlers.get("claim_task").execute(Map.of("task_id", t.id()));

        String out = subHandlers.get("read_file").execute(
                Map.of("path", "config.py"));
        assertTrue(out.contains("worktree-content"),
                "expected worktree content: " + out);
    }

    @Test
    void writeFile_resolvesPathAgainstWorktreeCwd(@TempDir Path tmp)
            throws IOException {
        TaskStore store = new TaskStore(tmp);
        Task t = store.create("auth", "", List.of());
        Path wtDir = tmp.resolve(".worktrees").resolve("auth");
        Files.createDirectories(wtDir);
        store.bindTaskToWorktree(t.id(), "auth");

        TeammateRunner runner = makeRunner(store, tmp, "alice");
        var subHandlers = runner.subHandlers();

        subHandlers.get("claim_task").execute(Map.of("task_id", t.id()));

        subHandlers.get("write_file").execute(
                Map.of("path", "new.py", "content", "hello"));
        assertTrue(Files.exists(wtDir.resolve("new.py")),
                "expected new.py in worktree dir: " + wtDir);
    }
}
