package de.mhus.vance.aitest;

import static org.assertj.core.api.Assertions.assertThat;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import de.mhus.vance.api.megadodo.MegadodoPhase;
import de.mhus.vance.api.megadodo.MegadodoRefType;
import de.mhus.vance.api.ursahooks.UrsaHookEventName;
import de.mhus.vance.brain.VanceBrainApplication;
import de.mhus.vance.brain.ursahooks.UrsaHookDispatcher;
import de.mhus.vance.brain.ursahooks.UrsaHookFireableEvent;
import de.mhus.vance.brain.ursahooks.UrsaHookService;
import de.mhus.vance.shared.document.DocumentService;
import de.mhus.vance.shared.megadodo.MegadodoEventDocument;
import de.mhus.vance.shared.megadodo.MegadodoService;
import de.mhus.vance.shared.project.ProjectService;
import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Disabled;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.data.mongodb.core.MongoTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

/**
 * End-to-end check that the hook subsystem fires correctly when a
 * domain event reaches the dispatcher.
 *
 * <p>Flow:
 * <ol>
 *   <li>Boot the Brain Spring context (no Foot — hooks live entirely
 *       server-side).</li>
 *   <li>Stand up an in-process {@link HttpServer} that records every
 *       {@code POST} it receives.</li>
 *   <li>Create a project and write a JS hook YAML under
 *       {@code _vance/hooks/process.completed/notify-test.yaml} that
 *       posts the event payload to the test server.</li>
 *   <li>Refresh the hook registry, publish a synthetic
 *       {@link UrsaHookFireableEvent}.</li>
 *   <li>Assert the HTTP server saw the POST and that the
 *       {@code event_log} carries a {@code COMPLETED} row with
 *       {@code source = hook:process.completed:notify-test}.</li>
 * </ol>
 *
 * <p>No real LLM is involved — JS hooks are deterministic.
 */
@SpringBootTest(
        classes = VanceBrainApplication.class,
        webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@ActiveProfiles("aitest")
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@Disabled("Stale hook schema: this test saves an inline 'type: js' hook, which "
        + "UrsaHookYamlParser no longer accepts — hooks are now TriggerAction "
        + "documents (recipe:/script:/workflow:), and a JS hook must reference a "
        + "script document via 'script: { source: document, path: ... }'. Migrating "
        + "this E2E needs a script doc plus a rewrite from the old http/context/event "
        + "bindings to the new args + vance.* API (event->args mapping + vance HTTP "
        + "API TBD). The schema migration itself is covered by UrsaHookYamlParserTest "
        + "(new-format cases) and the fire path by HookTriggerPipelineE2ETest. "
        + "Re-enable after migrating the hook body. See specification/public/ursahooks.md + "
        + "specification/public/trigger-actions.md.")
@Tag("llm")
class HookEndToEndTest {

    private static final String TENANT = "acme";
    private static final String PROJECT = "hook-e2e";

    private static HttpServer httpServer;
    private static final List<String> received = new CopyOnWriteArrayList<>();

    @Autowired private UrsaHookService ursaHookService;
    @Autowired private UrsaHookDispatcher dispatcher;
    @Autowired private MegadodoService megadodoService;
    @Autowired private ProjectService projectService;
    @Autowired private DocumentService documentService;
    @Autowired private MongoTemplate mongoTemplate;

    @DynamicPropertySource
    static void mongoProperties(DynamicPropertyRegistry registry) {
        MongoFixture.start();
        registry.add("spring.mongodb.uri", MongoFixture::uri);
        registry.add("spring.mongodb.database", () -> MongoFixture.DATABASE);
        // Allow private-network targets so the in-process recorder
        // (loopback) is reachable from the hook script.
        registry.add("vance.hooks.http.allowPrivateNetworks", () -> "true");
    }

    @BeforeAll
    void startRecorder() throws IOException {
        httpServer = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        httpServer.createContext("/record", HookEndToEndTest::recordHandler);
        httpServer.start();
    }

    @AfterAll
    void stopRecorder() {
        if (httpServer != null) {
            httpServer.stop(0);
        }
    }

    @Test
    void jsHook_postsEventToHttpRecorder_andLogsCompleted() {
        // Wipe state from previous runs.
        mongoTemplate.dropCollection(MegadodoEventDocument.class);
        mongoTemplate.remove(new org.springframework.data.mongodb.core.query.Query(
                org.springframework.data.mongodb.core.query.Criteria
                        .where("tenantId").is(TENANT)
                        .and("name").is(PROJECT)),
                "projects");

        projectService.create(TENANT, PROJECT, "Hook E2E", null, null);

        int port = httpServer.getAddress().getPort();
        String recorderUrl = "http://127.0.0.1:" + port + "/record";
        String yaml = """
                type: js
                description: "send process payload to the recorder"
                timeout: 5s
                script: |
                  http.post("%s", {
                    correlationId: context.correlationId,
                    processName: event.process.name,
                    closeReason: event.process.closeReason
                  });
                """.formatted(recorderUrl);

        ursaHookService.save(
                TENANT, PROJECT, UrsaHookEventName.PROCESS_COMPLETED,
                "notify-test", yaml, "tester",
                de.mhus.vance.shared.permission.WriteActor.SYSTEM);

        Map<String, Object> processPayload = new LinkedHashMap<>();
        processPayload.put("id", "p-123");
        processPayload.put("name", "ai-test-run");
        processPayload.put("closeReason", "DONE");
        processPayload.put("status", "CLOSED");
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("process", processPayload);
        dispatcher.dispatch(UrsaHookFireableEvent.of(
                TENANT, PROJECT, UrsaHookEventName.PROCESS_COMPLETED, payload));

        // ── Wait for the side-effect to land. ──
        pollUntil(Duration.ofSeconds(10), () -> !received.isEmpty(),
                "HTTP recorder did not receive the hook POST within 10s");
        String body = received.get(0);
        assertThat(body).contains("ai-test-run");
        assertThat(body).contains("DONE");

        // ── The activity feed must carry the closing row. ──
        pollUntil(Duration.ofSeconds(10),
                () -> megadodoService
                        .latestForRef(TENANT, PROJECT, MegadodoRefType.HOOK, "notify-test")
                        .filter(e -> e.getPhase() == MegadodoPhase.END)
                        .isPresent(),
                "the activity feed did not carry an END row within 10s");

        List<MegadodoEventDocument> rows = megadodoService.listForRef(
                TENANT, PROJECT, MegadodoRefType.HOOK, "notify-test", 50);
        assertThat(rows)
                .as("the feed should carry both the START and the END of the hook run")
                .extracting(MegadodoEventDocument::getPhase)
                .contains(MegadodoPhase.START, MegadodoPhase.END);
        assertThat(rows)
                .filteredOn(e -> e.getPhase() == MegadodoPhase.END)
                .allSatisfy(e -> assertThat(e.getOutcome()).isEqualTo("success"));
    }

    private static void pollUntil(
            Duration timeout, java.util.function.BooleanSupplier check, String message) {
        long deadline = System.nanoTime() + timeout.toNanos();
        while (System.nanoTime() < deadline) {
            if (check.getAsBoolean()) return;
            try {
                Thread.sleep(100L);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new AssertionError("Interrupted while polling: " + message, e);
            }
        }
        throw new AssertionError(message);
    }

    private static void recordHandler(HttpExchange ex) throws IOException {
        byte[] body = ex.getRequestBody().readAllBytes();
        received.add(new String(body, StandardCharsets.UTF_8));
        ex.sendResponseHeaders(200, 0);
        try (OutputStream out = ex.getResponseBody()) {
            out.write("{}".getBytes(StandardCharsets.UTF_8));
        }
    }
}
