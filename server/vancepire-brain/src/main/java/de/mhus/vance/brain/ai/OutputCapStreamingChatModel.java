package de.mhus.vance.brain.ai;

import de.mhus.vance.brain.ai.power.LlmPowerOffException;
import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.model.chat.StreamingChatModel;
import dev.langchain4j.model.chat.request.ChatRequest;
import dev.langchain4j.model.chat.response.ChatResponse;
import dev.langchain4j.model.chat.response.CompleteToolCall;
import dev.langchain4j.model.chat.response.PartialResponse;
import dev.langchain4j.model.chat.response.PartialResponseContext;
import dev.langchain4j.model.chat.response.PartialToolCall;
import dev.langchain4j.model.chat.response.PartialToolCallContext;
import dev.langchain4j.model.chat.response.StreamingChatResponseHandler;
import java.util.OptionalInt;
import java.util.function.IntFunction;
import lombok.extern.slf4j.Slf4j;
import org.jspecify.annotations.Nullable;

/**
 * Streaming counterpart of {@link OutputCapChatModel}. A second attempt is only possible while the
 * first one has passed on no text and no tool call, because what was streamed cannot be taken back;
 * a text reply that stays cut off says so at its end.
 */
@Slf4j
public class OutputCapStreamingChatModel implements StreamingChatModel {

    private final StreamingChatModel delegate;
    private final ModelInfo modelInfo;
    private final int cap;
    private final @Nullable IntFunction<StreamingChatModel> withCap;

    /** Parameters as in {@link OutputCapChatModel}. */
    public OutputCapStreamingChatModel(
            StreamingChatModel delegate,
            ModelInfo modelInfo,
            int cap,
            @Nullable IntFunction<StreamingChatModel> withCap) {
        this.delegate = delegate;
        this.modelInfo = modelInfo;
        this.cap = cap;
        this.withCap = withCap;
    }

    @Override
    public void chat(ChatRequest request, StreamingChatResponseHandler handler) {
        delegate.chat(request, new Watching(handler) {
            @Override
            public void onCompleteResponse(ChatResponse response) {
                OptionalInt larger = !OutputCap.isCutOff(response) || emitted || withCap == null
                        ? OptionalInt.empty()
                        : OutputCap.largerCap(modelInfo, cap, response);
                if (larger.isPresent()) {
                    retry(request, handler, response, larger.getAsInt());
                } else {
                    finish(handler, response);
                }
            }
        });
    }

    private void retry(ChatRequest request, StreamingChatResponseHandler handler, ChatResponse cutOff, int larger) {
        log.info(
                "Model '{}/{}': reply cut off at {} output tokens before any output, asking again with {}",
                modelInfo.provider(),
                modelInfo.modelName(),
                cap,
                larger);
        Watching second = new Watching(handler) {
            @Override
            public void onCompleteResponse(ChatResponse response) {
                finish(handler, response);
            }

            @Override
            public void onError(Throwable error) {
                if (emitted || error instanceof LlmPowerOffException) {
                    handler.onError(error);
                    return;
                }
                log.warn("The attempt with a larger cap failed, keeping the cut-off reply: {}", error.toString());
                finish(handler, cutOff);
            }
        };
        try {
            withCap.apply(larger).chat(request, second);
        } catch (RuntimeException e) {
            second.onError(e);
        }
    }

    private void finish(StreamingChatResponseHandler handler, ChatResponse response) {
        if (!OutputCap.isCutOff(response)) {
            handler.onCompleteResponse(response);
            return;
        }
        log.warn(
                "Model '{}/{}': reply stays cut off at the output-token limit",
                modelInfo.provider(),
                modelInfo.modelName());
        AiMessage message = response.aiMessage();
        if (message != null && message.hasToolExecutionRequests()) {
            handler.onCompleteResponse(OutputCap.markCutOffToolCalls(response));
            return;
        }
        // A blank reply is left alone: the engines report it as an empty reply at the cap.
        if (message != null && message.text() != null && !message.text().isBlank()) {
            handler.onPartialResponse(OutputCap.CUT_OFF_NOTICE);
            handler.onCompleteResponse(OutputCap.withMessage(
                    response,
                    message.toBuilder()
                            .text(message.text() + OutputCap.CUT_OFF_NOTICE)
                            .build()));
            return;
        }
        handler.onCompleteResponse(response);
    }

    /** Remembers whether anything a second attempt would repeat has been passed on. */
    private abstract static class Watching extends ForwardingStreamingChatResponseHandler {

        boolean emitted;

        Watching(StreamingChatResponseHandler delegate) {
            super(delegate);
        }

        @Override
        public void onPartialResponse(String partialResponse) {
            emitted |= !partialResponse.isEmpty();
            super.onPartialResponse(partialResponse);
        }

        @Override
        public void onPartialResponse(PartialResponse partialResponse, PartialResponseContext context) {
            emitted = true;
            super.onPartialResponse(partialResponse, context);
        }

        @Override
        public void onPartialToolCall(PartialToolCall partialToolCall) {
            emitted = true;
            super.onPartialToolCall(partialToolCall);
        }

        @Override
        public void onPartialToolCall(PartialToolCall partialToolCall, PartialToolCallContext context) {
            emitted = true;
            super.onPartialToolCall(partialToolCall, context);
        }

        @Override
        public void onCompleteToolCall(CompleteToolCall completeToolCall) {
            emitted = true;
            super.onCompleteToolCall(completeToolCall);
        }
    }
}
