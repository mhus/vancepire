package de.mhus.vance.brain.ai;

import static org.assertj.core.api.Assertions.assertThat;

import dev.langchain4j.agent.tool.ToolExecutionRequest;
import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.data.message.UserMessage;
import dev.langchain4j.model.chat.ChatModel;
import dev.langchain4j.model.chat.StreamingChatModel;
import dev.langchain4j.model.chat.request.ChatRequest;
import dev.langchain4j.model.chat.response.ChatResponse;
import dev.langchain4j.model.chat.response.StreamingChatResponseHandler;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;

class RepeatedToolCallsTest {

    @Test
    void aRunawayOfAlternatingCalls_keepsOnlyTheFirstCopiesOfEach() {
        List<ToolExecutionRequest> calls = new ArrayList<>();
        for (int i = 0; i < 180; i++) {
            calls.add(call("id" + i, "events_range", "{\"variant\":" + (i % 4) + "}"));
        }

        ChatResponse trimmed = RepeatedToolCalls.trim("model", response(calls));

        assertThat(trimmed.aiMessage().toolExecutionRequests())
                .hasSize(4 * RepeatedToolCalls.MAX_IDENTICAL)
                .startsWith(calls.get(0), calls.get(1), calls.get(2), calls.get(3));
        assertThat(trimmed.aiMessage().text()).contains("160 further copies");
    }

    @Test
    void manyDifferentCalls_areNotLimited() {
        List<ToolExecutionRequest> calls = new ArrayList<>();
        for (int i = 0; i < 100; i++) {
            calls.add(call("id" + i, "doc_read", "{\"path\":\"" + i + ".md\"}"));
        }
        ChatResponse response = response(calls);

        assertThat(RepeatedToolCalls.trim("model", response)).isSameAs(response);
    }

    @Test
    void bothModelWrappers_handOnTheTrimmedResponse() {
        List<ToolExecutionRequest> calls = new ArrayList<>();
        for (int i = 0; i < 9; i++) calls.add(call("id" + i, "events_range", "{}"));
        ChatModel sync = new RepeatedToolCallChatModel(
                new ChatModel() {
                    @Override
                    public ChatResponse chat(ChatRequest request) {
                        return response(calls);
                    }
                },
                "model");
        StreamingChatModel streaming = new RepeatedToolCallStreamingChatModel(
                new StreamingChatModel() {
                    @Override
                    public void chat(ChatRequest request, StreamingChatResponseHandler handler) {
                        handler.onCompleteResponse(response(calls));
                    }
                },
                "model");
        ChatRequest request =
                ChatRequest.builder().messages(UserMessage.from("hi")).build();
        AtomicReference<ChatResponse> completed = new AtomicReference<>();

        streaming.chat(request, new StreamingChatResponseHandler() {
            @Override
            public void onCompleteResponse(ChatResponse complete) {
                completed.set(complete);
            }

            @Override
            public void onError(Throwable error) {
                throw new AssertionError(error);
            }
        });

        assertThat(sync.chat(request).aiMessage().toolExecutionRequests()).hasSize(RepeatedToolCalls.MAX_IDENTICAL);
        assertThat(completed.get().aiMessage().toolExecutionRequests()).hasSize(RepeatedToolCalls.MAX_IDENTICAL);
    }

    private static ToolExecutionRequest call(String id, String name, String arguments) {
        return ToolExecutionRequest.builder()
                .id(id)
                .name(name)
                .arguments(arguments)
                .build();
    }

    private static ChatResponse response(List<ToolExecutionRequest> calls) {
        return ChatResponse.builder()
                .aiMessage(AiMessage.builder().toolExecutionRequests(calls).build())
                .build();
    }
}
