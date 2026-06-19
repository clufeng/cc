package com.hb.cc.s12;

import dev.langchain4j.model.chat.response.ChatResponse;
import dev.langchain4j.model.chat.response.PartialThinking;
import dev.langchain4j.model.chat.response.StreamingChatResponseHandler;

import java.util.concurrent.CompletableFuture;

/**
 * Streaming handler that prints to stdout as tokens arrive:
 * <ul>
 *   <li>Visible response tokens — terminal default color, no wrapping</li>
 *   <li>Thinking tokens — dim + gray ({@code \x1B[2;90m}) so they sit visually
 *       below the final answer</li>
 * </ul>
 *
 * <p>Single-use. Each call to {@link AgentLoop} should create a fresh instance.
 * The completed {@link ChatResponse} is exposed via {@link #future()} so the
 * driving loop can synchronously await it with {@code join()}.
 */
public final class StreamingPrinter implements StreamingChatResponseHandler {

    private static final String ESC = String.valueOf((char) 27);
    /** Dim + bright-black (gray). Combines two SGR codes in one sequence. */
    private static final String THINK_COLOR = ESC + "[2;90m";
    private static final String RESET = ESC + "[0m";

    private final CompletableFuture<ChatResponse> future = new CompletableFuture<>();

    /**
     * Tracks whether the last chunk we printed was thinking, so when the model
     * transitions out of thinking we can close the dim region and break the
     * line before the visible answer starts.
     */
    private boolean inThinking = false;

    public CompletableFuture<ChatResponse> future() {
        return future;
    }

    @Override
    public void onPartialThinking(PartialThinking partialThinking) {
        if (!inThinking) {
            System.out.print(THINK_COLOR);
            inThinking = true;
        }
        System.out.print(partialThinking.text());
        System.out.flush();
    }

    @Override
    public void onPartialResponse(String partialResponse) {
        if (inThinking) {
            // close the dim region and break onto a fresh line for the answer
            System.out.print(RESET);
            System.out.println();
            inThinking = false;
        }
        System.out.print(partialResponse);
        System.out.flush();
    }

    @Override
    public void onCompleteResponse(ChatResponse completeResponse) {
        if (inThinking) {
            System.out.print(RESET);
            inThinking = false;
        }
        // Leave the cursor on a fresh line so subsequent output isn't jammed
        // against the last token.
        System.out.println();
        future.complete(completeResponse);
    }

    @Override
    public void onError(Throwable error) {
        if (inThinking) {
            System.out.print(RESET);
            inThinking = false;
        }
        future.completeExceptionally(error);
    }
}
