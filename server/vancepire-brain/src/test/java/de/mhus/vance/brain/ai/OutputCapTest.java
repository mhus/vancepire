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
import dev.langchain4j.model.output.FinishReason;
import dev.langchain4j.model.output.TokenUsage;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.function.Consumer;
import java.util.function.IntFunction;
import org.junit.jupiter.api.Test;

class OutputCapTest {

    private static final ChatRequest REQUEST =
            ChatRequest.builder().messages(UserMessage.from("go")).build();

    private final List<Integer> caps = new ArrayList<>();

    private static ModelInfo model(int contextWindow, int maximum) {
        return new ModelInfo(
                "p",
                "m",
                contextWindow,
                4096,
                ModelSize.LARGE,
                Set.of(),
                60,
                0,
                false,
                null,
                null,
                OutputTokenParam.MAX_TOKENS,
                Set.of(),
                null,
                null,
                false,
                null,
                null,
                maximum);
    }

    private static ChatResponse reply(AiMessage message, FinishReason reason) {
        return ChatResponse.builder()
                .aiMessage(message)
                .finishReason(reason)
                .tokenUsage(new TokenUsage(1_000, 4096))
                .build();
    }

    private IntFunction<ChatModel> answering(ChatResponse response) {
        return cap -> {
            caps.add(cap);
            return new ChatModel() {
                @Override
                public ChatResponse chat(ChatRequest request) {
                    return response;
                }
            };
        };
    }

    private static ChatModel fixed(ChatResponse response) {
        return new ChatModel() {
            @Override
            public ChatResponse chat(ChatRequest request) {
                return response;
            }
        };
    }

    @Test
    void aCutOffReplyIsAskedAgainWithTheModelMaximum() {
        ChatResponse cut = reply(AiMessage.from("half"), FinishReason.LENGTH);
        ChatResponse full = reply(AiMessage.from("whole"), FinishReason.STOP);

        ChatResponse result =
                new OutputCapChatModel(fixed(cut), model(1_000_000, 32_768), 4096, answering(full)).chat(REQUEST);

        assertThat(result.aiMessage().text()).isEqualTo("whole");
        assertThat(caps).containsExactly(32_768);
    }

    @Test
    void theSecondCapFitsTheContextWindowAndTheCeiling() {
        ChatResponse cut = reply(AiMessage.from("half"), FinishReason.LENGTH);

        assertThat(OutputCap.largerCap(model(10_000, 32_768), 4096, cut)).hasValue(10_000 - 1_000 - 1_024);
        assertThat(OutputCap.largerCap(model(2_000_000, 900_000), 4096, cut)).hasValue(OutputCap.ESCALATION_CEILING);
        assertThat(OutputCap.largerCap(model(1_000_000, 4096), 4096, cut)).isEmpty();
        assertThat(OutputCap.largerCap(model(1_000_000, 0), 4096, cut)).isEmpty();
    }

    @Test
    void aCutOffToolCallIsMarkedInsteadOfLosingItsArgumentsSilently() {
        ToolExecutionRequest complete = ToolExecutionRequest.builder()
                .id("1")
                .name("a")
                .arguments("{\"x\":1}")
                .build();
        ToolExecutionRequest broken = ToolExecutionRequest.builder()
                .id("2")
                .name("doc_write")
                .arguments("{\"text\":\"abc")
                .build();
        ChatResponse cut = reply(AiMessage.from(List.of(complete, broken)), FinishReason.LENGTH);

        ChatResponse result = new OutputCapChatModel(fixed(cut), model(1_000_000, 0), 4096, null).chat(REQUEST);

        assertThat(result.aiMessage().toolExecutionRequests())
                .extracting(ToolExecutionRequest::arguments)
                .containsExactly("{\"x\":1}", "{\"" + OutputCap.CUT_OFF_ARGUMENT + "\":true}");
    }

    @Test
    void aStreamedTextThatStaysCutOffSaysSoAndIsNotRepeated() {
        ChatResponse cut = reply(AiMessage.from("half"), FinishReason.LENGTH);
        StreamingChatModel first = streaming(handler -> {
            handler.onPartialResponse("half");
            handler.onCompleteResponse(cut);
        });
        List<String> streamed = new ArrayList<>();
        List<ChatResponse> completed = new ArrayList<>();

        new OutputCapStreamingChatModel(first, model(1_000_000, 32_768), 4096, cap -> {
                    throw new AssertionError("text was already streamed");
                })
                .chat(REQUEST, collecting(streamed, completed));

        assertThat(streamed).containsExactly("half", OutputCap.CUT_OFF_NOTICE);
        assertThat(completed.get(0).aiMessage().text()).isEqualTo("half" + OutputCap.CUT_OFF_NOTICE);
    }

    @Test
    void aStreamThatProducedNothingIsAskedAgain() {
        ChatResponse cut = reply(AiMessage.from(""), FinishReason.LENGTH);
        ChatResponse full = reply(AiMessage.from("whole"), FinishReason.STOP);
        StreamingChatModel first = streaming(handler -> handler.onCompleteResponse(cut));
        List<ChatResponse> completed = new ArrayList<>();

        new OutputCapStreamingChatModel(
                        first,
                        model(1_000_000, 32_768),
                        4096,
                        cap -> streaming(handler -> {
                            handler.onPartialResponse("whole");
                            handler.onCompleteResponse(full);
                        }))
                .chat(REQUEST, collecting(new ArrayList<>(), completed));

        assertThat(completed).extracting(r -> r.aiMessage().text()).containsExactly("whole");
    }

    private static StreamingChatModel streaming(Consumer<StreamingChatResponseHandler> answer) {
        return new StreamingChatModel() {
            @Override
            public void chat(ChatRequest request, StreamingChatResponseHandler handler) {
                answer.accept(handler);
            }
        };
    }

    private static StreamingChatResponseHandler collecting(List<String> streamed, List<ChatResponse> completed) {
        return new StreamingChatResponseHandler() {
            @Override
            public void onPartialResponse(String partial) {
                streamed.add(partial);
            }

            @Override
            public void onCompleteResponse(ChatResponse response) {
                completed.add(response);
            }

            @Override
            public void onError(Throwable error) {
                throw new AssertionError(error);
            }
        };
    }
}
