package de.mhus.vance.aitest;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import de.mhus.vance.brain.VanceBrainApplication;
import de.mhus.vance.brain.ai.AiChat;
import de.mhus.vance.brain.ai.AiChatConfig;
import de.mhus.vance.brain.ai.AiChatOptions;
import de.mhus.vance.brain.ai.openai.OpenAiProvider;
import dev.langchain4j.data.message.UserMessage;
import dev.langchain4j.model.chat.request.ChatRequest;
import dev.langchain4j.model.chat.response.ChatResponse;
import dev.langchain4j.model.chat.response.StreamingChatResponseHandler;
import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

/**
 * Deterministic guard for the streaming-timeout decoupling fix
 * (2026-07-29 deepseek-v4-pro incident): the streaming model must NOT
 * be bounded by the (short) sync per-call timeout — a healthy streamed
 * generation legitimately runs longer than a single sync response.
 *
 * <p>This is an {@code it} test on purpose. The thing under test is
 * <em>timing</em>, which a real LLM cannot produce on demand — but a
 * local fake OpenAI endpoint can. A stub SSE server here delays its
 * response by ~1.5s; the model is configured with a 1s <b>sync</b>
 * timeout. The fix means streaming uses
 * {@code effectiveStreamTimeoutSeconds} (floored at 300s) instead, so:
 * <ul>
 *   <li>a <b>sync</b> call against the same stub times out at ~1s, but</li>
 *   <li>a <b>streaming</b> call survives the ~1.5s delay and completes.</li>
 * </ul>
 * Pre-fix (streaming shared the 1s sync budget) the streaming call
 * would have timed out too — so this exercises the real
 * {@link OpenAiProvider} wiring, not just the ModelInfo arithmetic
 * (which {@code ModelInfoTest} covers separately).
 */
@SpringBootTest(
        classes = VanceBrainApplication.class,
        webEnvironment = SpringBootTest.WebEnvironment.DEFINED_PORT)
@ActiveProfiles("aitest")
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@Tag("it")
class StreamTimeoutDecouplingITTest {

    private static final String TENANT = "acme";
    private static final String TEST_PROJECT = "_tenant";

    /** How long the stub stalls before/within its response. Must sit
     *  between the sync timeout (1s) and the stream floor (300s). */
    private static final long STUB_DELAY_MS = 1500;

    private static HttpServer stub;
    private static String baseUrl;

    @Autowired private OpenAiProvider openAiProvider;

    @DynamicPropertySource
    static void mongoProperties(DynamicPropertyRegistry registry) {
        AbstractAiTest.wipeAiTestArtifacts();
        MongoFixture.start();
        registry.add("spring.mongodb.uri", MongoFixture::uri);
        registry.add("spring.mongodb.database", () -> MongoFixture.DATABASE);
    }

    @BeforeAll
    static void startStub() throws IOException {
        stub = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        stub.setExecutor(Executors.newCachedThreadPool());
        stub.createContext("/v1/chat/completions", StreamTimeoutDecouplingITTest::handle);
        stub.start();
        baseUrl = "http://127.0.0.1:" + stub.getAddress().getPort() + "/v1";
    }

    @AfterAll
    static void stopStub() {
        if (stub != null) stub.stop(0);
    }

    /**
     * Fake {@code /v1/chat/completions}. Streaming requests
     * ({@code "stream":true}) get an SSE response with a mid-stream
     * stall; sync requests get a stalled JSON response. Both stall
     * {@link #STUB_DELAY_MS} so the client's timeout — not the stub —
     * decides the outcome.
     */
    private static void handle(HttpExchange ex) {
        try {
            String body = new String(ex.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
            boolean streaming = body.replaceAll("\\s", "").contains("\"stream\":true");
            if (streaming) {
                ex.getResponseHeaders().set("Content-Type", "text/event-stream");
                ex.sendResponseHeaders(200, 0);
                try (OutputStream os = ex.getResponseBody()) {
                    os.write(sse("{\"id\":\"c\",\"object\":\"chat.completion.chunk\","
                            + "\"model\":\"stub\",\"choices\":[{\"index\":0,"
                            + "\"delta\":{\"role\":\"assistant\",\"content\":\"Hi\"}}]}"));
                    os.flush();
                    sleep(STUB_DELAY_MS);
                    os.write(sse("{\"id\":\"c\",\"object\":\"chat.completion.chunk\","
                            + "\"model\":\"stub\",\"choices\":[{\"index\":0,"
                            + "\"delta\":{\"content\":\" there\"},\"finish_reason\":\"stop\"}]}"));
                    os.write(sse("[DONE]"));
                    os.flush();
                }
            } else {
                sleep(STUB_DELAY_MS);
                byte[] json = ("{\"id\":\"c\",\"object\":\"chat.completion\",\"model\":\"stub\","
                        + "\"choices\":[{\"index\":0,\"message\":{\"role\":\"assistant\","
                        + "\"content\":\"Hi\"},\"finish_reason\":\"stop\"}],"
                        + "\"usage\":{\"prompt_tokens\":1,\"completion_tokens\":1,"
                        + "\"total_tokens\":2}}").getBytes(StandardCharsets.UTF_8);
                ex.getResponseHeaders().set("Content-Type", "application/json");
                ex.sendResponseHeaders(200, json.length);
                try (OutputStream os = ex.getResponseBody()) {
                    os.write(json);
                }
            }
        } catch (IOException ignored) {
            // Client aborted on its timeout while we were stalling — the
            // whole point of the sync branch. Nothing to do.
        } finally {
            ex.close();
        }
    }

    private static byte[] sse(String data) {
        return ("data: " + data + "\n\n").getBytes(StandardCharsets.UTF_8);
    }

    private static void sleep(long ms) {
        try {
            Thread.sleep(ms);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    private AiChat buildChat() {
        AiChatConfig config = new AiChatConfig(
                "openai", "stub-model", "test-key", baseUrl);
        // 1s SYNC budget. effectiveStreamTimeoutSeconds floors streaming
        // at 300s regardless — that is exactly the decoupling under test.
        AiChatOptions options = AiChatOptions.builder()
                .tenantId(TENANT)
                .projectId(TEST_PROJECT)
                .timeoutSeconds(1)
                .build();
        return openAiProvider.createChat(config, options,
                de.mhus.vance.shared.llmusage.CallAttribution.ofService(
                        TENANT, TEST_PROJECT, "_qa"));
    }

    @Test
    void syncCall_timesOutAtSyncBudget() {
        AiChat chat = buildChat();
        ChatRequest req = ChatRequest.builder()
                .messages(UserMessage.from("hi"))
                .build();
        // Stub stalls 1.5s; the 1s sync budget must abort before that.
        assertThatThrownBy(() -> chat.chatModel().chat(req))
                .as("sync call must time out at its 1s budget, not wait for the "
                        + "1.5s stub response");
    }

    @Test
    void streamingCall_survivesPastSyncBudget_andCompletes() throws Exception {
        AiChat chat = buildChat();
        ChatRequest req = ChatRequest.builder()
                .messages(UserMessage.from("hi"))
                .build();

        CountDownLatch done = new CountDownLatch(1);
        AtomicBoolean completed = new AtomicBoolean(false);
        AtomicReference<Throwable> error = new AtomicReference<>();
        long start = System.currentTimeMillis();

        chat.streamingChatModel().chat(req, new StreamingChatResponseHandler() {
            @Override
            public void onPartialResponse(String partialResponse) {
                // tokens stream in; nothing to assert per-token
            }

            @Override
            public void onCompleteResponse(ChatResponse response) {
                completed.set(true);
                done.countDown();
            }

            @Override
            public void onError(Throwable t) {
                error.set(t);
                done.countDown();
            }
        });

        boolean finished = done.await(30, TimeUnit.SECONDS);
        long elapsed = System.currentTimeMillis() - start;

        assertThat(finished)
                .as("streaming handler must terminate within 30s")
                .isTrue();
        assertThat(error.get())
                .as("streaming must NOT error — especially not time out at the "
                        + "1s sync budget the way it did before the fix")
                .isNull();
        assertThat(completed.get())
                .as("streaming must complete normally")
                .isTrue();
        assertThat(elapsed)
                .as("stream ran past the 1s sync budget (proves the streaming "
                        + "timeout is decoupled from the sync timeout)")
                .isGreaterThanOrEqualTo(1000L);
    }
}
