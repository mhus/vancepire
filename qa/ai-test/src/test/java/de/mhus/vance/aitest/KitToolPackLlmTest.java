package de.mhus.vance.aitest;

import static org.assertj.core.api.Assertions.assertThat;

import com.mongodb.client.model.Filters;
import com.mongodb.client.model.Sorts;
import de.mhus.vance.shared.settings.SettingWriteOrigin;
import de.mhus.vance.api.kit.KitImportMode;
import de.mhus.vance.api.kit.KitImportRequestDto;
import de.mhus.vance.api.kit.KitInheritDto;
import de.mhus.vance.brain.VanceBrainApplication;
import de.mhus.vance.brain.kit.KitService;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.Duration;
import java.util.stream.Stream;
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
 * End-to-end test for the <b>server-side</b> tool-pack pipeline driven
 * by a kit. Installs the {@code qa-local-rest-tools} kit (folder source
 * under {@code qa/kits/local-rest-tools/}) into
 * {@code instant-hole}, lets Arthur (LLM-driven) decide to call the
 * resulting REST tool, and proves the actual remote was hit by checking
 * the mock OpenAPI server's request log for a stable marker.
 *
 * <p>Pipeline under test:
 * <pre>
 *   kit.yaml + documents/server-tools/qa_localrest.yaml
 *      ↓ KitInstaller (writes the YAML as a Document, refreshes the registry)
 *   ServerToolConfig (type=rest_api, parameters.specUrl=http://127.0.0.1:18099/openapi.json)
 *      ↓ ServerToolRegistry.lookup → RestApiToolPackFactory → RestApiPackBuilder
 *   RestEndpointTool "qa_localrest__getCurrentTime"
 *      ↓ Arthur picks tool
 *   PackHttpClient → 127.0.0.1:18099/clock/now
 *      ↓ Mock returns { "time": "...", "marker": "qa-localrest-mock-clock-marker" }
 *   Arthur reply mentions the marker → proves the path is real, not hallucinated.
 * </pre>
 *
 * <p>This is an LLM-driven test (Gemini Flash via the alias resolver).
 * It needs {@code confidential/init-settings.yaml} to carry a working
 * {@code ai.provider.gemini.apiKey}. The mock server is JDK-only — no
 * external HTTP fixture or wiremock dependency.
 */
@SpringBootTest(
        classes = VanceBrainApplication.class,
        webEnvironment = SpringBootTest.WebEnvironment.DEFINED_PORT)
@ActiveProfiles("aitest")
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@Tag("llm")
class KitToolPackLlmTest {

    private static final String TENANT = "acme";
    private static final String PROJECT = "instant-hole";
    private static final String USERNAME = "wile.coyote";

    private static final Path KIT_FIXTURE = Path.of(
            "..", "kits", "local-rest-tools")
            .toAbsolutePath().normalize();

    /**
     * Wallclock cap on the LLM round-trip. Generous because the
     * default Arthur recipe reaches for {@code default:analyze} →
     * {@code gemini-2.5-pro}, which empirically retries 4–5 times on
     * "neither text nor function call" before falling back to flash.
     */
    private static final Duration LLM_TIMEOUT = Duration.ofMinutes(8);

    private final FootProcess foot = new FootProcess();
    private MockOpenApiServer mockServer;

    @Autowired private MongoTemplate mongo;
    @Autowired private de.mhus.vance.shared.document.DocumentService documentService;
    @Autowired private KitService kitService;

    @DynamicPropertySource
    static void mongoProperties(DynamicPropertyRegistry registry) {
        AbstractAiTest.wipeAiTestArtifacts();
        MongoFixture.start();
        registry.add("spring.mongodb.uri", MongoFixture::uri);
        registry.add("spring.mongodb.database", () -> MongoFixture.DATABASE);
    }

    @BeforeAll
    void setUp() throws Exception {
        // 1. Mock OpenAPI server on the port the kit fixture references.
        mockServer = new MockOpenApiServer();
        System.out.println("[KitToolPackLlmTest] mock OpenAPI server up at " + mockServer.baseUrl());

        // 2. Stage the kit fixture into target/ai-test/ (kit installer
        //    can read it directly via file:// URL).
        assertThat(Files.isDirectory(KIT_FIXTURE))
                .as("kit fixture must exist at %s", KIT_FIXTURE).isTrue();
        Path scratch = Path.of("target", "ai-test", "qa-localrest-kit-source")
                .toAbsolutePath().normalize();
        copyTree(KIT_FIXTURE, scratch);

        // 3. Install the kit. KitService.install requires the project
        //    document to exist already — BootstrapBrainService seeds
        //    'instant-hole' under tenant 'acme' on brain start, so
        //    no extra setup is needed.
        KitImportRequestDto req = new KitImportRequestDto();
        req.setProjectId(PROJECT);
        req.setMode(KitImportMode.INSTALL);
        KitInheritDto src = new KitInheritDto();
        src.setUrl(scratch.toUri().toString());
        req.setSource(src);
        kitService.install(TENANT, req, USERNAME, SettingWriteOrigin.USER);

        // 4. Sanity-check: the server-tool config document landed in
        //    the project. If it didn't, the rest of the test is moot —
        //    fail fast with a clear message.
        // Content lives in the storage blob (inlineText is null for
        // blob-backed docs) — read it through the DocumentService.
        String toolYaml = documentService.findByPath(
                        TENANT, PROJECT, "_vance/server-tools/qa_localrest.yaml")
                .map(documentService::readContent)
                .orElse(null);
        assertThat(toolYaml)
                .as("server-tool config 'qa_localrest' must exist (declaring the "
                        + "rest_api type) as a document after kit install")
                .isNotNull()
                .contains("type: rest_api");

        // 5. Foot subprocess.
        foot.start("foot-application-aitest.yaml");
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
    void arthurInvokesRestToolFromKit() throws Exception {
        // 1. Connect + session.
        FootProcess.CommandResult connect = foot.command("/connect");
        assertThat(connect.matched()).isTrue();
        boolean opened = pollUntil(Duration.ofSeconds(30),
                () -> Boolean.TRUE.equals(foot.state().get("connectionOpen")));
        assertThat(opened).as("WebSocket open").isTrue();

        FootProcess.CommandResult create = foot.command("/session-create " + PROJECT);
        assertThat(create.matched()).as("/session-create").isTrue();

        // Wait for Arthur to appear (chat-process spawned by session bootstrap).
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

        // 2. Issue the user prompt. Kit-installed REST tools are NOT in
        //    Arthur's hardcoded 40-name allow-set — Arthur must delegate
        //    to a worker (Ford) which has unrestricted tool access. The
        //    prompt is phrased to hint at delegation ("look it up") and
        //    name the kit explicitly so Ford can pick the right tool by
        //    name. We do NOT assert chat.ok() — the foot-side /debug/chat
        //    call can time out at 150s while the brain is still busy
        //    retrying Gemini; the mock-server poll below is the real
        //    signal.
        String prompt =
                "Look up the current time from the QA mock REST API. The kit "
                        + "'qa-local-rest-tools' is installed in this project — its "
                        + "tool 'qa_localrest__getCurrentTime' returns the current "
                        + "server time and a marker string. Delegate this lookup to "
                        + "a worker (Ford / quick-lookup / analyze) so it can call "
                        + "the tool, then report the marker in your reply.";
        System.out.println("[KitToolPackLlmTest] user prompt: " + prompt);
        try {
            FootProcess.InputResult chat = foot.chat(prompt);
            System.out.println("[KitToolPackLlmTest] /debug/chat returned ok="
                    + chat.ok() + " error=" + chat.error());
        } catch (Exception e) {
            System.out.println("[KitToolPackLlmTest] /debug/chat threw "
                    + e.getClass().getSimpleName() + ": " + e.getMessage()
                    + " — proceeding to poll mock server (chat-fire is best-effort)");
        }

        // 3. Wait until the mock server actually receives a hit on
        //    /clock/now. This is the ground truth — if the count goes
        //    up, the brain reached the kit-installed tool, materialised
        //    it via RestApiPackBuilder, and dispatched a real HTTP call.
        boolean hit = pollUntil(LLM_TIMEOUT,
                () -> mockServer.clockHitCount() >= 1);
        if (!hit) {
            System.err.println("[KitToolPackLlmTest] mock server requests so far:");
            for (MockOpenApiServer.RequestRecord r : mockServer.requests()) {
                System.err.println("  " + r.method() + " " + r.path()
                        + (r.query() == null ? "" : "?" + r.query()));
            }
        }
        assertThat(hit)
                .as("Arthur should call qa_localrest__getCurrentTime within %s — "
                        + "see brain.log + foot.log; mock-server hits above", LLM_TIMEOUT)
                .isTrue();

        // 4. Wait for ANY assistant chat-message in the tenant that
        //    mentions the marker — could be Arthur's synthesis or the
        //    Ford worker's raw tool reply. Either proves the tool
        //    response flowed back through the system rather than
        //    Arthur fabricating an answer.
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
        System.out.println("[KitToolPackLlmTest] reply with marker (process="
                + markerReply.getString("thinkProcessId") + "):\n"
                + markerReply.getString("content"));

        // 5. Defensive: the recorded openapi.json fetch happened too —
        //    cache or no, the brain has to pull the spec to materialise
        //    the pack, so this should be in the request log alongside
        //    the actual operation.
        boolean specFetched = mockServer.requests().stream()
                .anyMatch(r -> r.method().equals("GET") && r.path().equals("/openapi.json"));
        assertThat(specFetched)
                .as("Brain should have fetched the OpenAPI spec at least once")
                .isTrue();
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

    private static void copyTree(Path source, Path target) throws IOException {
        if (Files.exists(target)) {
            try (Stream<Path> walk = Files.walk(target)) {
                walk.sorted((a, b) -> b.compareTo(a))
                        .forEach(p -> {
                            try { Files.delete(p); } catch (IOException ignored) {}
                        });
            }
        }
        Files.createDirectories(target);
        try (Stream<Path> walk = Files.walk(source)) {
            walk.forEach(src -> {
                Path rel = source.relativize(src);
                Path dst = target.resolve(rel);
                try {
                    if (Files.isDirectory(src)) Files.createDirectories(dst);
                    else Files.copy(src, dst, StandardCopyOption.REPLACE_EXISTING);
                } catch (IOException e) {
                    throw new RuntimeException("kit copy failed: " + src, e);
                }
            });
        }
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
