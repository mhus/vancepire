package de.mhus.vance.brain.ai;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.sun.net.httpserver.HttpServer;
import de.mhus.vance.brain.ai.openai.OpenAiProvider;
import de.mhus.vance.shared.llmusage.CallAttribution;
import dev.langchain4j.data.message.UserMessage;
import dev.langchain4j.model.chat.request.ChatRequest;
import dev.langchain4j.model.chat.response.ChatResponse;
import dev.langchain4j.model.chat.response.StreamingChatResponseHandler;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * The output-cap handling end to end: the real OpenAI provider with its whole decorator chain
 * against an HTTP endpoint that cuts a reply off whenever {@code max_tokens} is below what the
 * reply needs. Asserts what actually goes over the wire.
 */
class OutputCapOpenAiWireTest {

    private static final int REPLY_NEEDS = 10_000;

    private static final Pattern MAX_TOKENS = Pattern.compile("\"max_tokens\"\\s*:\\s*(\\d+)");

    private final List<Integer> requestedCaps = new CopyOnWriteArrayList<>();
    private HttpServer server;

    @BeforeEach
    void startServer() throws Exception {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/v1/chat/completions", exchange -> {
            String request = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
            boolean stream = request.replaceAll("\\s", "").contains("\"stream\":true");
            Matcher matcher = MAX_TOKENS.matcher(request);
            int cap = matcher.find() ? Integer.parseInt(matcher.group(1)) : 0;
            requestedCaps.add(cap);
            boolean fits = cap >= REPLY_NEEDS;
            // A reasoning model at its limit: the budget is gone before any visible text.
            String content = fits ? "whole" : "";
            String finish = fits ? "stop" : "length";
            String head = "{\"id\":\"g\",\"created\":1,\"model\":\"m\",";
            String usage = "\"usage\":{\"prompt_tokens\":10,\"completion_tokens\":5,\"total_tokens\":15}";
            String body = stream
                    ? "data: " + head + "\"object\":\"chat.completion.chunk\",\"choices\":[{\"index\":0,"
                            + "\"delta\":{\"role\":\"assistant\",\"content\":\"" + content + "\"}}]}\n\n"
                            + "data: " + head + "\"object\":\"chat.completion.chunk\",\"choices\":[{\"index\":0,"
                            + "\"delta\":{},\"finish_reason\":\"" + finish + "\"}]," + usage + "}\n\n"
                            + "data: [DONE]\n\n"
                    : head + "\"object\":\"chat.completion\",\"choices\":[{\"index\":0,\"message\":{"
                            + "\"role\":\"assistant\",\"content\":\"" + content + "\"},\"finish_reason\":\""
                            + finish + "\"}]," + usage + "}";
            byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", stream ? "text/event-stream" : "application/json");
            exchange.sendResponseHeaders(200, bytes.length);
            exchange.getResponseBody().write(bytes);
            exchange.close();
        });
        server.start();
    }

    @AfterEach
    void stopServer() {
        server.stop(0);
    }

    private AiChat chat(AiChatOptions options) {
        ModelInfo model = new ModelInfo(
                "openai",
                "m",
                1_000_000,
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
                32_768);
        ModelCatalog catalog = mock(ModelCatalog.class);
        when(catalog.lookupOrDefault(any(), any(), any(), any(), any())).thenReturn(model);
        OpenAiProvider provider = new OpenAiProvider(
                catalog,
                new LlmResponseSanitizer(),
                mock(de.mhus.vance.brain.ai.parser.MessageParserRegistry.class),
                UsageSink.NOOP,
                mock(UsageGate.class),
                mock(EmptyResponseEvidenceStore.class),
                "",
                true);
        String baseUrl = "http://127.0.0.1:" + server.getAddress().getPort() + "/v1";
        return provider.createChat(
                new AiChatConfig("openai", "m", "k", baseUrl),
                options,
                new CallAttribution("t", "p", null, null, "test", null));
    }

    private static ChatRequest request() {
        return ChatRequest.builder().messages(UserMessage.from("go")).build();
    }

    private static ChatResponse stream(AiChat chat) throws Exception {
        CompletableFuture<ChatResponse> done = new CompletableFuture<>();
        chat.streamingChatModel().chat(request(), new StreamingChatResponseHandler() {
            @Override
            public void onPartialResponse(String partial) {}

            @Override
            public void onCompleteResponse(ChatResponse response) {
                done.complete(response);
            }

            @Override
            public void onError(Throwable error) {
                done.completeExceptionally(error);
            }
        });
        return done.get(20, TimeUnit.SECONDS);
    }

    @Test
    void aCutOffReplyIsRequestedAgainWithTheModelMaximum() {
        ChatResponse response =
                chat(AiChatOptions.builder().build()).chatModel().chat(request());

        assertThat(requestedCaps).containsExactly(4096, 32_768);
        assertThat(response.aiMessage().text()).isEqualTo("whole");
    }

    @Test
    void theSameOnTheStreamingPath() throws Exception {
        ChatResponse response = stream(chat(AiChatOptions.builder().build()));

        assertThat(requestedCaps).containsExactly(4096, 32_768);
        assertThat(response.aiMessage().text()).isEqualTo("whole");
    }

    @Test
    void aCapTheCallerChoseIsNotRaised() throws Exception {
        stream(chat(AiChatOptions.builder().maxTokens(2048).build()));

        assertThat(requestedCaps).containsOnly(2048);
    }
}
