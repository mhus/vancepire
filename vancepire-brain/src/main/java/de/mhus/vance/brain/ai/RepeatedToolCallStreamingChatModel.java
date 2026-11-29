package de.mhus.vance.brain.ai;

import dev.langchain4j.model.chat.StreamingChatModel;
import dev.langchain4j.model.chat.request.ChatRequest;
import dev.langchain4j.model.chat.response.ChatResponse;
import dev.langchain4j.model.chat.response.StreamingChatResponseHandler;

/**
 * Streaming side of {@link RepeatedToolCalls}: the deltas pass through unchanged, the completed response — what
 * the engines act on — is trimmed.
 */
final class RepeatedToolCallStreamingChatModel implements StreamingChatModel {

    private final StreamingChatModel delegate;
    private final String label;

    RepeatedToolCallStreamingChatModel(StreamingChatModel delegate, String label) {
        this.delegate = delegate;
        this.label = label;
    }

    @Override
    public void chat(ChatRequest request, StreamingChatResponseHandler handler) {
        delegate.chat(request, new ForwardingStreamingChatResponseHandler(handler) {
            @Override
            public void onCompleteResponse(ChatResponse complete) {
                super.onCompleteResponse(RepeatedToolCalls.trim(label, complete));
            }
        });
    }
}
