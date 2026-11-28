package de.mhus.vance.aitest;

import static org.assertj.core.api.Assertions.assertThat;

import de.mhus.vance.api.ws.HandshakeHeaders;
import de.mhus.vance.api.ws.LiveChannels;
import de.mhus.vance.api.ws.LiveEnvelope;
import de.mhus.vance.api.ws.MessageType;
import de.mhus.vance.api.ws.RemoteAttachRequest;
import de.mhus.vance.api.ws.RemoteClientInfo;
import de.mhus.vance.api.ws.RemoteClientRoster;
import de.mhus.vance.api.ws.RemoteInputRequest;
import de.mhus.vance.api.ws.RemoteOutputBatch;
import de.mhus.vance.api.ws.RemoteOutputLine;
import de.mhus.vance.api.ws.WebSocketEnvelope;
import de.mhus.vance.brain.VanceBrainApplication;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.WebSocket;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;

/**
 * Deterministic (no-LLM) end-to-end probe of the {@code clients} channel
 * ({@code planning/archive/foot-remote-control.md}): a running foot announces itself,
 * a second connection of the same user lists it, attaches, and submits a line
 * that actually executes at the CLI.
 *
 * <p>Everything here is session- and project-independent on purpose — the foot
 * never binds a session. That is the property the whole design rests on: a
 * client is reachable from the moment its WebSocket is up, not from the moment
 * it is doing something nameable.
 *
 * <p>The watcher is a raw JDK WebSocket rather than another foot: it is what
 * the web UI does, and it keeps the test honest about the wire format instead
 * of routing through the same client code on both ends.
 */
@SpringBootTest(classes = VanceBrainApplication.class, webEnvironment = SpringBootTest.WebEnvironment.DEFINED_PORT)
@ActiveProfiles("aitest")
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@Tag("it")
class FootRemoteControlE2ETest {

    private static final String BASE_URL = AitestPorts.HTTP + "";
    private static final String WS_URL = "ws://localhost:" + AitestPorts.PORT + "/brain/acme/ws";
    private static final String TENANT = "acme";
    private static final String USERNAME = "wile.coyote";
    private static final String PASSWORD = "acme-rocket";

    private final FootProcess foot = new FootProcess();
    private Watcher watcher;

    @DynamicPropertySource
    static void mongoProperties(DynamicPropertyRegistry registry) {
        AbstractAiTest.wipeAiTestArtifacts();
        MongoFixture.start();
        registry.add("spring.mongodb.uri", MongoFixture::uri);
        registry.add("spring.mongodb.database", () -> MongoFixture.DATABASE);
    }

    @BeforeAll
    void startFootAndWatcher() throws Exception {
        foot.start("foot-application-aitest.yaml");
        assertThat(foot.waitForHealth(Duration.ofSeconds(60)))
                .as("foot should expose /debug/health within 60s")
                .isTrue();
        assertThat(foot.command("/connect").matched()).isTrue();
        assertThat(pollUntil(
                        Duration.ofSeconds(30),
                        () -> Boolean.TRUE.equals(foot.state().get("connectionOpen"))))
                .as("foot should reach the brain")
                .isTrue();

        // Default mode is "ask": the client announces and streams, but refuses
        // input until somebody at the terminal permits it. Doing that here also
        // exercises the local half of the gate.
        assertThat(foot.command("/remote allow").matched()).isTrue();

        String jwt = new BrainAuthClient(BASE_URL, TENANT, USERNAME, PASSWORD).mint();
        watcher = new Watcher(jwt);
        watcher.open();
    }

    @AfterAll
    void tearDown() {
        if (watcher != null) watcher.close();
        foot.stop();
    }

    @Test
    void remoteControl_listAttachAndSubmitALine() throws Exception {
        // ── 1. The foot appears in its owner's roster, without a session ──
        watcher.send(MessageType.CLIENT_LIST, Map.of());
        RemoteClientRoster roster =
                watcher.await(MessageType.CLIENT_ROSTER, RemoteClientRoster.class, Duration.ofSeconds(20));
        assertThat(roster.getClients())
                .as("the running foot must be listed for its own user")
                .isNotEmpty();

        RemoteClientInfo client = roster.getClients().get(0);
        assertThat(client.getClientId()).isNotBlank();
        assertThat(client.getLabel()).as("label carries host + cwd + pid").isNotBlank();
        assertThat(client.getSessionId())
                .as("remote control is session-independent — this foot bound none")
                .isNull();

        String clientId = client.getClientId();

        // ── 2. Attaching turns on output streaming at the foot end ──
        watcher.clear();
        watcher.send(
                MessageType.CLIENT_ATTACH,
                RemoteAttachRequest.builder().clientId(clientId).sinceSeq(0).build());
        RemoteOutputBatch backlog =
                watcher.await(MessageType.CLIENT_OUTPUT, RemoteOutputBatch.class, Duration.ofSeconds(20));
        assertThat(backlog.getClientId()).isEqualTo(clientId);
        assertThat(backlog.getLines())
                .as("attaching replays the retained line ring")
                .isNotEmpty();
        assertThat(backlog.getLines()).extracting(RemoteOutputLine::getSeq).allMatch(seq -> seq > 0);

        // ── 3. A submitted line really runs at the CLI ──
        watcher.clear();
        watcher.send(
                MessageType.CLIENT_INPUT,
                RemoteInputRequest.builder()
                        .clientId(clientId)
                        .line("/remote status")
                        .build());

        // Two proofs, one from each end: the line is echoed to the watcher's
        // stream, and the command's own output shows up in foot's local buffer.
        assertThat(pollUntil(
                        Duration.ofSeconds(20),
                        () -> watcher.outputTexts().stream()
                                .anyMatch(text -> text.contains("[remote] /remote status"))))
                .as("remote input must be echoed locally with a marker, never silently")
                .isTrue();
        assertThat(pollUntil(
                        Duration.ofSeconds(20),
                        () -> foot.tailOutput(80).stream().anyMatch(line -> line.contains("Remote control: mode="))))
                .as("the line must have been executed by the CLI, not just relayed")
                .isTrue();
    }

    @Test
    void remoteControl_rejectsAnUnknownClientId() throws Exception {
        watcher.clear();
        watcher.send(
                MessageType.CLIENT_INPUT,
                RemoteInputRequest.builder()
                        .clientId("fc_not_mine")
                        .line("rm -rf /")
                        .build());

        // 404 rather than 403: the existence of a machine that is not yours is
        // not something this channel confirms.
        assertThat(pollUntil(Duration.ofSeconds(10), () -> watcher.received(MessageType.ERROR)))
                .as("input against a foreign/unknown client must be refused")
                .isTrue();
    }

    // ─── helpers ────────────────────────────────────────────────────────

    private static boolean pollUntil(Duration timeout, ThrowingSupplier condition) throws Exception {
        long deadline = System.nanoTime() + timeout.toNanos();
        while (System.nanoTime() < deadline) {
            if (condition.get()) return true;
            TimeUnit.MILLISECONDS.sleep(200);
        }
        return condition.get();
    }

    private interface ThrowingSupplier {
        boolean get() throws Exception;
    }

    /**
     * Minimal {@code clients}-channel client: what the web UI does, expressed
     * with the JDK WebSocket so the test asserts against the actual wire format.
     */
    private static final class Watcher implements WebSocket.Listener {

        private final ObjectMapper json = JsonMapper.builder().build();
        private final String jwt;
        private final List<WebSocketEnvelope> inbox = new ArrayList<>();
        private final StringBuilder fragments = new StringBuilder();
        private WebSocket ws;

        Watcher(String jwt) {
            this.jwt = jwt;
        }

        void open() throws Exception {
            ws = HttpClient.newHttpClient()
                    .newWebSocketBuilder()
                    .connectTimeout(Duration.ofSeconds(10))
                    .header(HandshakeHeaders.AUTHORIZATION, HandshakeHeaders.BEARER_PREFIX + jwt)
                    .header(HandshakeHeaders.PROFILE, "web")
                    .header(HandshakeHeaders.CLIENT_VERSION, "aitest")
                    .buildAsync(URI.create(WS_URL), this)
                    .get(20, TimeUnit.SECONDS);
        }

        void send(String type, Object payload) {
            LiveEnvelope frame =
                    new LiveEnvelope(LiveChannels.CLIENTS, null, WebSocketEnvelope.notification(type, payload));
            ws.sendText(json.writeValueAsString(frame), true).join();
        }

        synchronized void clear() {
            inbox.clear();
        }

        synchronized boolean received(String type) {
            return inbox.stream().anyMatch(e -> type.equals(e.getType()));
        }

        synchronized List<String> outputTexts() {
            List<String> out = new ArrayList<>();
            for (WebSocketEnvelope envelope : List.copyOf(inbox)) {
                if (!MessageType.CLIENT_OUTPUT.equals(envelope.getType())) continue;
                RemoteOutputBatch batch = json.convertValue(envelope.getData(), RemoteOutputBatch.class);
                if (batch.getLines() == null) continue;
                batch.getLines().forEach(line -> out.add(line.getText()));
            }
            return out;
        }

        <T> T await(String type, Class<T> payloadType, Duration timeout) throws Exception {
            Supplier<WebSocketEnvelope> find = () -> {
                synchronized (this) {
                    return inbox.stream()
                            .filter(e -> type.equals(e.getType()))
                            .findFirst()
                            .orElse(null);
                }
            };
            long deadline = System.nanoTime() + timeout.toNanos();
            while (System.nanoTime() < deadline) {
                WebSocketEnvelope hit = find.get();
                if (hit != null) return json.convertValue(hit.getData(), payloadType);
                TimeUnit.MILLISECONDS.sleep(100);
            }
            throw new AssertionError("No '" + type + "' frame within " + timeout);
        }

        void close() {
            if (ws != null) {
                try {
                    ws.sendClose(WebSocket.NORMAL_CLOSURE, "done").join();
                } catch (RuntimeException ignored) {
                    // Test teardown — a stuck close must not mask the result.
                }
            }
        }

        @Override
        public void onOpen(WebSocket webSocket) {
            webSocket.request(1);
        }

        @Override
        public CompletionStage<?> onText(WebSocket webSocket, CharSequence data, boolean last) {
            fragments.append(data);
            if (last) {
                String full = fragments.toString();
                fragments.setLength(0);
                try {
                    LiveEnvelope outer = json.readValue(full, LiveEnvelope.class);
                    if (LiveChannels.CLIENTS.equals(outer.getChannel()) && outer.getPayload() != null) {
                        WebSocketEnvelope inner = json.convertValue(outer.getPayload(), WebSocketEnvelope.class);
                        synchronized (this) {
                            inbox.add(inner);
                        }
                    }
                } catch (RuntimeException ignored) {
                    // Frames of other channels (welcome, keep-alive) are not
                    // this test's business.
                }
            }
            webSocket.request(1);
            return null;
        }
    }
}
