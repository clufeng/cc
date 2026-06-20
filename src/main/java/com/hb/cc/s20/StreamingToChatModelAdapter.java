package com.hb.cc.s20;

import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.data.message.ChatMessage;
import dev.langchain4j.model.chat.ChatModel;
import dev.langchain4j.model.chat.StreamingChatModel;
import dev.langchain4j.model.chat.request.ChatRequest;
import dev.langchain4j.model.chat.response.ChatResponse;
import dev.langchain4j.model.chat.response.StreamingChatResponseHandler;
import dev.langchain4j.model.output.FinishReason;
import dev.langchain4j.model.output.TokenUsage;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;

/**
 * s20: bridges a {@link StreamingChatModel} (used by the Lead
 * REPL) to a {@link ChatModel} (used by the {@link SubAgent}). The
 * adapter runs a single streaming call, collects the response,
 * and returns a non-streaming {@link ChatResponse}.
 *
 * <p>The adapter blocks on the streaming future — sub-agent
 * invocations are expected to be one-shot and not interactive.
 */
public final class StreamingToChatModelAdapter implements ChatModel {

    private final StreamingChatModel delegate;

    public StreamingToChatModelAdapter(StreamingChatModel delegate) {
        this.delegate = delegate;
    }

    @Override
    public ChatResponse chat(ChatRequest request) {
        CompletableFuture<ChatResponse> future = new CompletableFuture<>();
        StringBuilder textBuf = new StringBuilder();
        List<dev.langchain4j.agent.tool.ToolExecutionRequest> toolCalls =
                new ArrayList<>();
        TokenUsage[] usageRef = new TokenUsage[1];
        FinishReason[] finishRef = new FinishReason[1];

        delegate.chat(request, new StreamingChatResponseHandler() {
            @Override
            public void onPartialResponse(String partial) {
                textBuf.append(partial);
            }

            @Override
            public void onPartialToolCall(dev.langchain4j.model.chat.response.PartialToolCall partial) {
                // ignore partial — full tool call comes in onCompleteToolCall
            }

            @Override
            public void onCompleteToolCall(dev.langchain4j.model.chat.response.CompleteToolCall complete) {
                toolCalls.add(complete.toolExecutionRequest());
            }

            @Override
            public void onCompleteResponse(ChatResponse complete) {
                usageRef[0] = complete.tokenUsage();
                finishRef[0] = complete.metadata() == null ? null
                        : complete.metadata().finishReason();
                if (textBuf.length() == 0 && complete.aiMessage() != null
                        && complete.aiMessage().text() != null) {
                    textBuf.append(complete.aiMessage().text());
                }
                future.complete(complete);
            }

            @Override
            public void onError(Throwable error) {
                future.completeExceptionally(error);
            }
        });
        try {
            future.join();
        } catch (Exception e) {
            throw new RuntimeException("Sub-agent model call failed", e);
        }
        AiMessage ai;
        if (!toolCalls.isEmpty()) {
            ai = AiMessage.from(toolCalls);
        } else {
            ai = AiMessage.from(textBuf.toString());
        }
        // Wrap the captured usage/finish in our returned ChatResponse.
        return ChatResponse.builder()
                .aiMessage(ai)
                .finishReason(finishRef[0])
                .tokenUsage(usageRef[0])
                .build();
    }
}
