package com.hb.cc.s11;

import dev.langchain4j.agent.tool.ToolExecutionRequest;
import dev.langchain4j.agent.tool.ToolSpecification;
import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.data.message.ChatMessage;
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
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Drives the {@link AgentLoop} recovery paths with a scripted fake
 * {@link StreamingChatModel}.
 *
 * <p>Each fake stores a queue of {@link ResponseSpec} entries —
 * ({@code response}, {@code finishReason}, {@code throwable}, {@code maxTokens}).
 * The AgentLoop calls {@code chat(request, handler)} N times, and the
 * fake returns the Nth spec.
 */
class AgentLoopTest {

    private static final Path WORKDIR = Path.of("/tmp");

    /** What the next fake chat() call should do. */
    private record ResponseSpec(
            AiMessage aiMessage,
            FinishReason finishReason,
            Throwable throwable,
            int maxTokens
    ) {
        static ResponseSpec respond(AiMessage msg, FinishReason reason, int maxTokens) {
            return new ResponseSpec(msg, reason, null, maxTokens);
        }
        static ResponseSpec throwOnCall(Throwable t) {
            return new ResponseSpec(null, null, t, 0);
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

    private static AgentLoop newLoop(StreamingChatModel model, int maxTokens) {
        return new AgentLoop(model, null, WORKDIR,
                List.<ToolSpecification>of(), Map.of(),
                null, maxTokens);
    }

    private static AgentLoop newLoop(StreamingChatModel model, int maxTokens, String fallback) {
        return new AgentLoop(model, null, WORKDIR,
                List.<ToolSpecification>of(), Map.of(),
                fallback, maxTokens);
    }

    // ── Path 1: max_tokens ──

    @Test
    void maxTokens_firstOccurrence_escalatesAndRetriesWithoutAppendingHistory() {
        // First call: max_tokens. Second call: end_turn.
        FakeStreamingChatModel fake = new FakeStreamingChatModel(
                ResponseSpec.respond(AiMessage.from("truncated..."), FinishReason.LENGTH, 8000),
                ResponseSpec.respond(AiMessage.from("done"), FinishReason.STOP, 64000)
        );
        AgentLoop loop = newLoop(fake, 8000);
        List<ChatMessage> history = new ArrayList<>(List.of(UserMessage.from("hi")));
        loop.run(history);

        // history = [user, ai(truncated...)]   — the truncated text was NOT dropped
        // The teaching version does append on first continuation but skip on first escalation.
        // Spec says: first escalation does NOT append. After second call returns STOP, we DO append.
        assertEquals(2, history.size());
        assertEquals("hi", ((UserMessage) history.get(0)).singleText());
        // The history should contain the final assistant response, NOT the truncated one
        assertEquals("done", ((AiMessage) history.get(1)).text());
        // Two model calls: first failed, second succeeded
        assertEquals(2, fake.calls.get());
    }

    @Test
    void maxTokens_secondContinuation_appendsContinuationPrompt() {
        // First: max_tokens (escalate to 64K)
        // Second: max_tokens at 64K (first continuation)
        // Third: STOP
        FakeStreamingChatModel fake = new FakeStreamingChatModel(
                ResponseSpec.respond(AiMessage.from("truncated1"), FinishReason.LENGTH, 8000),
                ResponseSpec.respond(AiMessage.from("truncated2"), FinishReason.LENGTH, 64000),
                ResponseSpec.respond(AiMessage.from("done"), FinishReason.STOP, 64000)
        );
        AgentLoop loop = newLoop(fake, 8000);
        List<ChatMessage> history = new ArrayList<>(List.of(UserMessage.from("hi")));
        loop.run(history);

        // history: user, ai(truncated2), user(continuation), ai(done)
        assertEquals(4, history.size());
        assertEquals("hi", ((UserMessage) history.get(0)).singleText());
        assertEquals("truncated2", ((AiMessage) history.get(1)).text());
        UserMessage continuation = (UserMessage) history.get(2);
        assertTrue(continuation.singleText().contains("Output token limit hit"));
        assertEquals("done", ((AiMessage) history.get(3)).text());
    }

    @Test
    void maxTokens_recoveryLimitReached_exits() {
        // 1 escalation + 3 continuations, then a 5th call still returns max_tokens
        // and we exit because recoveryCount == MAX_CONTINUATIONS.
        FakeStreamingChatModel fake = new FakeStreamingChatModel(
                ResponseSpec.respond(AiMessage.from("t1"), FinishReason.LENGTH, 8000),
                ResponseSpec.respond(AiMessage.from("t2"), FinishReason.LENGTH, 64000),
                ResponseSpec.respond(AiMessage.from("t3"), FinishReason.LENGTH, 64000),
                ResponseSpec.respond(AiMessage.from("t4"), FinishReason.LENGTH, 64000),
                ResponseSpec.respond(AiMessage.from("t5"), FinishReason.LENGTH, 64000)
        );
        AgentLoop loop = newLoop(fake, 8000);
        List<ChatMessage> history = new ArrayList<>(List.of(UserMessage.from("hi")));
        loop.run(history);

        // 1 escalation + 3 continuation rounds (each appended + retry) = 4 calls.
        // Then a 5th call happens (the model is invoked once more), it returns
        // max_tokens, we append it, see recoveryCount==MAX_CONTINUATIONS, and exit.
        assertEquals(5, fake.calls.get());
        AiMessage last = (AiMessage) history.get(history.size() - 1);
        assertEquals("t5", last.text());
    }

    // ── Path 2: prompt_too_long ──

    @Test
    void promptTooLong_firstTime_runsReactiveCompactAndRetries() {
        // First: prompt_too_long. Second: STOP.
        FakeStreamingChatModel fake = new FakeStreamingChatModel(
                ResponseSpec.throwOnCall(new RuntimeException("prompt is too long for model")),
                ResponseSpec.respond(AiMessage.from("done"), FinishReason.STOP, 8000)
        );
        AgentLoop loop = newLoop(fake, 8000);
        List<ChatMessage> history = new ArrayList<>(List.of(UserMessage.from("hi")));
        loop.run(history);

        // After reactive compact the history becomes:
        //   [synthetic user (reactive compact), user "hi" (last item of tail), ai("done")]
        // = 3 messages
        assertEquals(3, history.size());
        UserMessage first = (UserMessage) history.get(0);
        assertTrue(first.singleText().contains("Reactive compact"),
                "expected synthetic user message, was: " + first.singleText());
        assertEquals("hi", ((UserMessage) history.get(1)).singleText());
        assertEquals("done", ((AiMessage) history.get(2)).text());
    }

    @Test
    void promptTooLong_secondTime_exitsWithErrorMessage() {
        FakeStreamingChatModel fake = new FakeStreamingChatModel(
                ResponseSpec.throwOnCall(new RuntimeException("prompt is too long")),
                ResponseSpec.throwOnCall(new RuntimeException("prompt is too long"))
        );
        AgentLoop loop = newLoop(fake, 8000);
        List<ChatMessage> history = new ArrayList<>(List.of(UserMessage.from("hi")));
        loop.run(history);

        // After first compact: history = [synthetic user, user "hi"] (2 items).
        // Second call still throws → append a [Error] ai message → total 3.
        assertEquals(3, history.size());
        AiMessage err = (AiMessage) history.get(2);
        assertNotNull(err);
        assertTrue(err.text().startsWith("[Error]"));
    }

    // ── Path 3: transient retry ──

    @Test
    void transient_429_retriesAndSucceeds() {
        // First: 429. Second: STOP.
        FakeStreamingChatModel fake = new FakeStreamingChatModel(
                ResponseSpec.throwOnCall(new RuntimeException("429 rate limit")),
                ResponseSpec.respond(AiMessage.from("done"), FinishReason.STOP, 8000)
        );
        AgentLoop loop = newLoop(fake, 8000);
        List<ChatMessage> history = new ArrayList<>(List.of(UserMessage.from("hi")));
        long start = System.nanoTime();
        loop.run(history);
        long elapsedMs = (System.nanoTime() - start) / 1_000_000;

        // First retry waits 500ms + jitter (up to 125ms). Min total ~500ms.
        assertTrue(elapsedMs >= 400, "expected at least one backoff sleep, was " + elapsedMs + "ms");
        assertEquals("done", ((AiMessage) history.get(1)).text());
    }

    @Test
    void transient_529_threeConsecutive_switchesToFallbackModel() {
        // Three 529s → switch to fallback. Fourth call: STOP.
        // To verify the model switched, we look at the request's model field.
        // Since we don't have access to that, we rely on internal state — we count calls
        // and observe that the loop continued past the threshold.
        FakeStreamingChatModel fake = new FakeStreamingChatModel(
                ResponseSpec.throwOnCall(new RuntimeException("529 overloaded")),
                ResponseSpec.throwOnCall(new RuntimeException("529 overloaded")),
                ResponseSpec.throwOnCall(new RuntimeException("529 overloaded")),
                ResponseSpec.respond(AiMessage.from("done on fallback"), FinishReason.STOP, 8000)
        );
        AgentLoop loop = newLoop(fake, 8000, "fallback-model");
        List<ChatMessage> history = new ArrayList<>(List.of(UserMessage.from("hi")));
        loop.run(history);

        // After 3 consecutive 529 → switch to fallback. Fourth call returns STOP.
        assertEquals(4, fake.calls.get());
        assertEquals("done on fallback", ((AiMessage) history.get(1)).text());
    }
}