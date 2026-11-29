package de.mhus.vance.brain.ai;

import dev.langchain4j.model.chat.ChatModel;
import dev.langchain4j.model.chat.request.ChatRequest;
import dev.langchain4j.model.chat.response.ChatResponse;

/** Sync side of {@link RepeatedToolCalls}. */
final class RepeatedToolCallChatModel implements ChatModel {

    private final ChatModel delegate;
    private final String label;

    RepeatedToolCallChatModel(ChatModel delegate, String label) {
        this.delegate = delegate;
        this.label = label;
    }

    @Override
    public ChatResponse chat(ChatRequest request) {
        return RepeatedToolCalls.trim(label, delegate.chat(request));
    }
}
