package de.mhus.vance.aitest;

import static org.assertj.core.api.Assertions.assertThat;

import com.mongodb.client.model.Filters;
import com.mongodb.client.model.Sorts;
import de.mhus.vance.brain.VanceBrainApplication;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import org.bson.Document;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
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
 * End-to-end test for the <b>foot-side</b> tool-pack pipeline. Drops a
 * JSON pack file into the foot subprocess's
 * {@code vance.foot.tools.dir} before start, lets
 * {@link de.mhus.vance.foot.tools.pack.FootToolPackRegistry}
 * materialise it via the same builder server-side packs use, and proves
 * Arthur (LLM-driven) reaches the resulting <i>client</i>-side REST
 * tool through the WebSocket dispatch pipe by checking the mock OpenAPI
 * server's request log.
 *
 * <p>Pipeline under test:
 * <pre>
 *   target/ai-test/foot-tool-packs/qa-localrest.json
 *      ↓ FootToolPackLoader (boot, background thread)
 *   FootToolPackConfig (type=rest_api, parameters.specUrl=http://127.0.0.1:18099/openapi.json)
 *      ↓ FootToolPackRegistry → RestApiPackBuilder
 *   RestEndpointTool "qa_localrest__getCurrentTime"
 *      ↓ ClientToolService.setPackTools → client-tool-register WS frame to brain
 *   Brain advertises tool to Arthur
 *      ↓ Arthur picks tool → ContextToolsApi → ClientToolBridge (WS) → foot
 *   Foot's ClientToolService.dispatch → tool.invoke → PackHttpClient → mock
 *      ↓ Mock returns marker
 *   Arthur reply mentions the marker → proves the round-trip happened.
 * </pre>
 *
 * <p>Companion to {@link KitToolPackLlmTest} which covers the
 * server-side (kit-installed server-tool config document) variant of the same
 * RestEndpointTool. Both tests use the same {@link MockOpenApiServer}
 * fixture and the same Arthur-prompted tool name; the only thing
 * changing is which side of the brain/foot split owns the
 * {@code RestEndpointTool} instance.
 */
@SpringBootTest(
        classes = VanceBrainApplication.class,
        webEnvironment = SpringBootTest.WebEnvironment.DEFINED_PORT)
@ActiveProfiles("aitest")
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@Tag("llm")
class FootToolPackLlmTest {

    private static final String TENANT = "acme";
    private static final String PROJECT = "instant-hole";

    /** See {@link KitToolPackLlmTest}'s LLM_TIMEOUT for the reasoning. */
    private static final Duration LLM_TIMEOUT = Duration.ofMinutes(8);

    private final FootProcess foot = new FootProcess();
    private MockOpenApiServer mockServer;

    @Autowired private MongoTemplate mongo;

    @DynamicPropertySource
    static void mongoProperties(DynamicPropertyRegistry registry) {
        AbstractAiTest.wipeAiTestArtifacts();
        MongoFixture.start();
        registry.add("spring.mongodb.uri", MongoFixture::uri);
        registry.add("spring.mongodb.database", () -> MongoFixture.DATABASE);
    }

    @BeforeAll
    void setUp() throws Exception {
        // 1. Mock OpenAPI server.
        mockServer = new MockOpenApiServer();
        System.out.println("[FootToolPackLlmTest] mock OpenAPI server up at " + mockServer.baseUrl());

        // 2. Pack JSON file dropped into the foot subprocess's
        //    vance.foot.tools.dir BEFORE start. The yaml resource
        //    points the property at 'foot-tool-packs' — relative to
        //    the foot subprocess working directory (target/ai-test/).
        Path workdir = Path.of("target", "ai-test").toAbsolutePath();
        Path packDir = workdir.resolve("foot-tool-packs");
        Files.createDirectories(packDir);
        // Wipe any leftover from a prior run so the loader sees a
        // clean directory containing only this test's pack.
        try (var stream = Files.newDirectoryStream(packDir)) {
            for (Path p : stream) Files.delete(p);
        }
        String packJson = """
                {
                  "name": "qa_localrest",
                  "type": "rest_api",
                  "description": "Foot-side QA fixture: REST-API pack against the localhost mock OpenAPI server.",
                  "enabled": true,
                  "primary": false,
                  "defaultDeferred": false,
                  "labels": ["qa", "external", "rest:qa_localrest"],
                  "parameters": {
                    "specUrl": "%s/openapi.json",
                    "include": ["*"],
                    "methodLabels": {
                      "GET": ["read-only"]
                    }
                  }
                }
                """.formatted(mockServer.baseUrl());
        Files.writeString(packDir.resolve("qa-localrest.json"), packJson, StandardCharsets.UTF_8);

        // 3. Foot subprocess with the toolpack-aware config.
        foot.start("foot-application-toolpack-aitest.yaml");
        boolean up = foot.waitForHealth(Duration.ofSeconds(60));
        assertThat(up)
                .as("foot should expose /debug/health within 60s — see %s",
                        foot.workdir().resolve("foot.log"))
                .isTrue();
    }

    @AfterAll
    void tearDown() {
        foot.stop();
        if (mockServer != null) mockServer.close();
    }

    @Test
    void arthurInvokesFootRestPackTool() throws Exception {
        // 1. Connect + session — also triggers ClientToolService's
        //    register-on-connect, so the foot's pack tool list (loaded
        //    asynchronously at boot) reaches the brain.
        FootProcess.CommandResult connect = foot.command("/connect");
        assertThat(connect.matched()).isTrue();
        boolean opened = pollUntil(Duration.ofSeconds(30),
                () -> Boolean.TRUE.equals(foot.state().get("connectionOpen")));
        assertThat(opened).as("WebSocket open").isTrue();

        FootProcess.CommandResult create = foot.command("/session-create " + PROJECT);
        assertThat(create.matched()).as("/session-create").isTrue();

        // 2. The pack-loader runs in a daemon thread on @PostConstruct;
        //    the OpenAPI fetch + materialise can take a moment. Give it
        //    up to 30s and detect completion via the mock server's
        //    /openapi.json hit count — the fetch is the only network
        //    side-effect of materialise, so a hit there proves the pack
        //    is loaded.
        boolean specFetched = pollUntil(Duration.ofSeconds(30),
                () -> mockServer.requests().stream()
                        .anyMatch(r -> r.method().equals("GET")
                                && r.path().equals("/openapi.json")));
        assertThat(specFetched)
                .as("Foot's FootToolPackRegistry should fetch the OpenAPI spec "
                        + "within 30s of boot — see foot.log for the load thread")
                .isTrue();

        // 3. Wait for Arthur.
        boolean arthurUp = pollUntil(Duration.ofSeconds(30),
                () -> mongo.getCollection("think_processes")
                        .countDocuments(Filters.and(
                                Filters.eq("tenantId", TENANT),
                                Filters.eq("thinkEngine", "arthur"))) > 0);
        assertThat(arthurUp).as("Arthur process spawned within 30s").isTrue();
        Document arthur = mongo.getCollection("think_processes")
                .find(Filters.and(
                        Filters.eq("tenantId", TENANT),
                        Filters.eq("thinkEngine", "arthur")))
                .sort(Sorts.descending("_id"))
                .first();
        String arthurId = arthur.getObjectId("_id").toHexString();

        // 4. Issue the user prompt. Foot-side pack tools are pushed to
        //    the brain via client-tool-register; like the kit-installed
        //    server-side ones, they're not in Arthur's hardcoded allow-
        //    set. Arthur must delegate to a worker (Ford) which has
        //    unrestricted tool access. See KitToolPackLlmTest for the
        //    rationale on prompt phrasing.
        String prompt =
                "Look up the current time from the QA mock REST API. The foot "
                        + "client has the 'qa_localrest__getCurrentTime' tool "
                        + "loaded — it returns the current server time and a marker "
                        + "string. Delegate this lookup to a worker (Ford / "
                        + "quick-lookup / analyze) so it can call the tool, then "
                        + "report the marker in your reply.";
        System.out.println("[FootToolPackLlmTest] user prompt: " + prompt);
        try {
            FootProcess.InputResult chat = foot.chat(prompt);
            System.out.println("[FootToolPackLlmTest] /debug/chat returned ok="
                    + chat.ok() + " error=" + chat.error());
        } catch (Exception e) {
            System.out.println("[FootToolPackLlmTest] /debug/chat threw "
                    + e.getClass().getSimpleName() + ": " + e.getMessage()
                    + " — proceeding to poll mock server (chat-fire is best-effort)");
        }

        // 5. Wait for /clock/now hit. With the foot side hosting the
        //    tool, this is dispatched FROM the foot subprocess
        //    (ClientToolService.dispatch → RestEndpointTool.invoke →
        //    PackHttpClient → mock). Same assertion as
        //    KitToolPackLlmTest — only the source IP changes.
        boolean hit = pollUntil(LLM_TIMEOUT,
                () -> mockServer.clockHitCount() >= 1);
        if (!hit) {
            System.err.println("[FootToolPackLlmTest] mock server requests so far:");
            for (MockOpenApiServer.RequestRecord r : mockServer.requests()) {
                System.err.println("  " + r.method() + " " + r.path()
                        + (r.query() == null ? "" : "?" + r.query()));
            }
        }
        assertThat(hit)
                .as("Arthur should call qa_localrest__getCurrentTime within %s — "
                        + "see brain.log + foot.log; mock-server hits above", LLM_TIMEOUT)
                .isTrue();

        // 6. Wait for ANY assistant message in the tenant that mentions
        //    the marker — Arthur's synthesis or the Ford worker's raw
        //    reply both qualify.
        Document markerReply = waitForMarkerReply(LLM_TIMEOUT);
        if (markerReply == null) {
            Document latest = mongo.getCollection("chat_messages")
                    .find(Filters.eq("role", "ASSISTANT"))
                    .sort(Sorts.descending("createdAt", "_id"))
                    .first();
            String latestContent = latest == null
                    ? "(no assistant reply at all)"
                    : latest.getString("content");
            throw new AssertionError(
                    "No assistant reply surfaced the mock marker '"
                            + MockOpenApiServer.CLOCK_MARKER + "' within "
                            + LLM_TIMEOUT + ". Latest reply:\n" + latestContent);
        }
        System.out.println("[FootToolPackLlmTest] reply with marker (process="
                + markerReply.getString("thinkProcessId") + "):\n"
                + markerReply.getString("content"));
    }

    private Document waitForMarkerReply(Duration timeout) throws InterruptedException {
        long deadline = System.nanoTime() + timeout.toNanos();
        while (System.nanoTime() < deadline) {
            for (Document msg : mongo.getCollection("chat_messages")
                    .find(Filters.eq("role", "ASSISTANT"))) {
                String content = msg.getString("content");
                if (content != null && content.contains(MockOpenApiServer.CLOCK_MARKER)) {
                    return msg;
                }
            }
            Thread.sleep(2_000);
        }
        return null;
    }

    private static boolean pollUntil(Duration timeout, BoolCheck check) throws Exception {
        long deadline = System.nanoTime() + timeout.toNanos();
        while (System.nanoTime() < deadline) {
            if (check.test()) return true;
            Thread.sleep(500);
        }
        return false;
    }

    @FunctionalInterface
    private interface BoolCheck { boolean test() throws Exception; }
}
