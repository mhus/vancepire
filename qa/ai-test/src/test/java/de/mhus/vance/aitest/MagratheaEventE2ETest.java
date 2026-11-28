package de.mhus.vance.aitest;

import static org.assertj.core.api.Assertions.assertThat;

import com.mongodb.client.model.Filters;
import de.mhus.vance.api.magrathea.MagratheaProcessDto;
import de.mhus.vance.api.magrathea.MagratheaRunStatus;
import de.mhus.vance.brain.VanceBrainApplication;
import de.mhus.vance.brain.project.ProjectLifecycleService;
import de.mhus.vance.shared.magrathea.MagratheaStateProjector;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.stream.Stream;
import org.bson.Document;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.MethodOrderer;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.junit.jupiter.api.TestMethodOrder;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.data.mongodb.core.MongoTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;

/**
 * End-to-end test for the events subsystem (see
 * {@code specification/public/events.md}). Imports a static kit fixture under
 * {@code qa/kits/event-kit/} that contributes one event YAML plus the
 * trivial workflow it spawns, then exercises the {@code /brain/{tenant}/event/{project}/{event}}
 * endpoint along the full flow:
 *
 * <ol>
 *   <li>POST with the correct bearer token spawns a workflow run,
 *       returns 200 with {@code workflowRunId} in the body, and the
 *       projector reaches {@code DONE} with the POST payload
 *       reachable in {@code params.payload}.</li>
 *   <li>POST without the bearer header is rejected with 401.</li>
 *   <li>POST with the wrong bearer token is rejected with 401.</li>
 *   <li>GET is rejected with 405 (the event allows {@code POST} only).</li>
 *   <li>An unknown event name returns 404.</li>
 * </ol>
 *
 * <p>No real LLM is involved — the workflow is purely deterministic
 * (condition_task → terminal_task).
 */
@SpringBootTest(classes = VanceBrainApplication.class, webEnvironment = SpringBootTest.WebEnvironment.DEFINED_PORT)
@ActiveProfiles("aitest")
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
@Tag("it")
class MagratheaEventE2ETest {

    private static final String TENANT = "acme";
    private static final String USERNAME = "wile.coyote";
    private static final String PASSWORD = "acme-rocket";
    /** Seeded by {@code BootstrapBrainService.ensureProject} at boot. */
    private static final String PROJECT_ID = "giant-slingshot";

    private static final String BASE_URL = AitestPorts.HTTP + "";

    private static final String EVENT_NAME = "ping";
    private static final String WORKFLOW_NAME = "ping-workflow";
    private static final String CORRECT_TOKEN = "event-kit-secret";
    private static final String WRONG_TOKEN = "not-the-token";

    @Autowired
    private MongoTemplate mongo;

    @Autowired
    private ProjectLifecycleService projectLifecycleService;

    @Autowired
    private MagratheaStateProjector projector;

    private final ObjectMapper json = JsonMapper.builder().build();
    private final HttpClient http =
            HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();

    private Path kitScratch;
    private BrainAuthClient auth;

    @DynamicPropertySource
    static void mongoProperties(DynamicPropertyRegistry registry) {
        AbstractAiTest.wipeAiTestArtifacts();
        MongoFixture.start();
        registry.add("spring.mongodb.uri", MongoFixture::uri);
        registry.add("spring.mongodb.database", () -> MongoFixture.DATABASE);
    }

    @BeforeAll
    void setUp() throws Exception {
        Path fixture = Path.of("..", "kits", "event-kit").toAbsolutePath().normalize();
        assertThat(Files.isDirectory(fixture))
                .as("event-kit fixture must exist at %s", fixture)
                .isTrue();

        Path scratchRoot = Path.of("target", "ai-test").toAbsolutePath().normalize();
        kitScratch = scratchRoot.resolve("event-kit-source");
        copyTree(fixture, kitScratch);

        // BrainAuthClient mints a JWT for the kit-install REST call. The
        // event endpoint itself is JWT-free — but the kit install isn't.
        auth = new BrainAuthClient(BASE_URL, TENANT, USERNAME, PASSWORD);
        auth.mint();

        mongo.getCollection("magrathea_journal").deleteMany(new Document());
        mongo.getCollection("magrathea_tasks").deleteMany(new Document());

        projectLifecycleService.bring(TENANT, PROJECT_ID);

        // Install the kit once — both event YAML and workflow YAML land
        // in the document layer. No refresh needed: events are resolved
        // on every request, workflows on every start.
        Map<String, Object> installBody = new LinkedHashMap<>();
        installBody.put("projectId", PROJECT_ID);
        installBody.put("source", Map.of("url", kitScratch.toUri().toString()));
        installBody.put("mode", "INSTALL");
        installBody.put("prune", false);
        installBody.put("keepPasswords", false);
        Map<String, Object> installResult =
                postJsonAuthed(BASE_URL + "/brain/" + TENANT + "/admin/kits/" + PROJECT_ID + "/install", installBody);
        assertThat(installResult.get("kitName")).isEqualTo("event-kit");
        List<Object> docsAdded = asList(installResult.get("documentsAdded"));
        assertThat(docsAdded)
                .anyMatch(p -> String.valueOf(p).endsWith("events/ping.yaml"))
                .anyMatch(p -> String.valueOf(p).endsWith("workflows/ping-workflow.yaml"));
    }

    // ──────────────────────────────────────────────────────────────────────

    @Test
    @Order(1)
    void post_with_correct_bearer_spawns_workflow_and_returns_runId() throws Exception {
        Map<String, Object> body = Map.of("action", "go", "ref", "abc123");
        HttpResponse<String> response = http.send(
                HttpRequest.newBuilder(URI.create(eventUrl()))
                        .timeout(Duration.ofSeconds(30))
                        .header("Authorization", "Bearer " + CORRECT_TOKEN)
                        .header("Content-Type", "application/json")
                        .POST(HttpRequest.BodyPublishers.ofString(json.writeValueAsString(body)))
                        .build(),
                HttpResponse.BodyHandlers.ofString());

        assertThat(response.statusCode())
                .as("POST with correct bearer should return 200 — body: %s", response.body())
                .isEqualTo(200);

        @SuppressWarnings("unchecked")
        Map<String, Object> parsed = json.readValue(response.body(), Map.class);
        assertThat(parsed.get("event")).isEqualTo(EVENT_NAME);
        assertThat(parsed.get("workflowName")).isEqualTo(WORKFLOW_NAME);
        String runId = (String) parsed.get("workflowRunId");
        assertThat(runId)
                .as("response must carry the workflowRunId")
                .isNotBlank()
                .hasSize(32);

        // The workflow has a condition_task + terminal — terminal within 30s.
        boolean terminal = pollUntil(Duration.ofSeconds(30), () -> {
            Optional<MagratheaProcessDto> snap = projector.project(TENANT, PROJECT_ID, runId);
            return snap.isPresent() && snap.get().getStatus() == MagratheaRunStatus.DONE;
        });
        assertThat(terminal)
                .as("event-spawned workflow should reach DONE within 30s — see brain.log")
                .isTrue();

        MagratheaProcessDto dto = projector.project(TENANT, PROJECT_ID, runId).orElseThrow();
        assertThat(dto.getWorkflowName()).isEqualTo(WORKFLOW_NAME);
        // payload.action == "go" → takes the `else` branch → "accepted".
        assertThat(dto.getCurrentState()).isEqualTo("accepted");
        assertThat(dto.getResult()).containsEntry("branch", "accepted");

        // Params must carry both the static event-yaml params (source)
        // AND the POST body under the payload key — that's the contract
        // from specification/public/events.md §4.
        assertThat(dto.getParams())
                .as("event's static params must reach the workflow run")
                .containsEntry("source", "event-kit");
        @SuppressWarnings("unchecked")
        Map<String, Object> payload = (Map<String, Object>) dto.getParams().get("payload");
        assertThat(payload)
                .as("POST body must be exposed under params.payload")
                .containsEntry("action", "go")
                .containsEntry("ref", "abc123");

        // Sanity: the workflow YAML was actually frozen into the StartRecord.
        Document startEntry = mongo.getCollection("magrathea_journal")
                .find(Filters.and(
                        Filters.eq("workflowRunId", runId),
                        Filters.eq("type", "de.mhus.vance.shared.magrathea.journal.StartRecord")))
                .first();
        assertThat(startEntry)
                .as("StartRecord should be present for the event-spawned run")
                .isNotNull();
    }

    @Test
    @Order(2)
    void post_with_payload_action_cancel_routes_to_cancelled_terminal() throws Exception {
        Map<String, Object> body = Map.of("action", "cancel");
        HttpResponse<String> response = postEventJson(body, CORRECT_TOKEN);
        assertThat(response.statusCode()).isEqualTo(200);

        @SuppressWarnings("unchecked")
        Map<String, Object> parsed = json.readValue(response.body(), Map.class);
        String runId = (String) parsed.get("workflowRunId");

        boolean terminal = pollUntil(Duration.ofSeconds(30), () -> {
            Optional<MagratheaProcessDto> snap = projector.project(TENANT, PROJECT_ID, runId);
            return snap.isPresent() && snap.get().getStatus() == MagratheaRunStatus.DONE;
        });
        assertThat(terminal).isTrue();

        MagratheaProcessDto dto = projector.project(TENANT, PROJECT_ID, runId).orElseThrow();
        assertThat(dto.getCurrentState()).isEqualTo("cancelled");
        assertThat(dto.getResult()).containsEntry("branch", "cancelled");
    }

    @Test
    @Order(3)
    void post_without_bearer_returns_401() throws Exception {
        HttpResponse<String> response = http.send(
                HttpRequest.newBuilder(URI.create(eventUrl()))
                        .timeout(Duration.ofSeconds(10))
                        .header("Content-Type", "application/json")
                        .POST(HttpRequest.BodyPublishers.ofString("{}"))
                        .build(),
                HttpResponse.BodyHandlers.ofString());

        assertThat(response.statusCode())
                .as("POST without bearer should return 401 — body: %s", response.body())
                .isEqualTo(401);
    }

    @Test
    @Order(4)
    void post_with_wrong_bearer_returns_401() throws Exception {
        HttpResponse<String> response = http.send(
                HttpRequest.newBuilder(URI.create(eventUrl()))
                        .timeout(Duration.ofSeconds(10))
                        .header("Authorization", "Bearer " + WRONG_TOKEN)
                        .header("Content-Type", "application/json")
                        .POST(HttpRequest.BodyPublishers.ofString("{}"))
                        .build(),
                HttpResponse.BodyHandlers.ofString());

        assertThat(response.statusCode()).isEqualTo(401);
    }

    @Test
    @Order(5)
    void get_on_post_only_event_returns_405() throws Exception {
        HttpResponse<String> response = http.send(
                HttpRequest.newBuilder(URI.create(eventUrl()))
                        .timeout(Duration.ofSeconds(10))
                        .header("Authorization", "Bearer " + CORRECT_TOKEN)
                        .GET()
                        .build(),
                HttpResponse.BodyHandlers.ofString());

        assertThat(response.statusCode())
                .as("GET on POST-only event should return 405 — body: %s", response.body())
                .isEqualTo(405);
    }

    @Test
    @Order(6)
    void unknown_event_returns_404() throws Exception {
        String url = BASE_URL + "/brain/" + TENANT + "/event/" + PROJECT_ID + "/no-such-event";
        HttpResponse<String> response = http.send(
                HttpRequest.newBuilder(URI.create(url))
                        .timeout(Duration.ofSeconds(10))
                        .header("Content-Type", "application/json")
                        .POST(HttpRequest.BodyPublishers.ofString("{}"))
                        .build(),
                HttpResponse.BodyHandlers.ofString());

        assertThat(response.statusCode()).isEqualTo(404);
    }

    @Test
    @Order(7)
    void script_event_returns_its_result_synchronously() throws Exception {
        // The load-bearing half of the synchronous-response change: a
        // script's return value has always been computed and mapped into
        // ActionResult.output — this asserts it now reaches the HTTP caller
        // instead of being dropped in UrsaEventService.
        String url = BASE_URL + "/brain/" + TENANT + "/event/" + PROJECT_ID + "/echo";
        HttpResponse<String> response = http.send(
                HttpRequest.newBuilder(URI.create(url))
                        .timeout(Duration.ofSeconds(30))
                        .header("Authorization", "Bearer " + CORRECT_TOKEN)
                        .header("Content-Type", "application/json")
                        .POST(HttpRequest.BodyPublishers.ofString(json.writeValueAsString(Map.of("text", "hallo"))))
                        .build(),
                HttpResponse.BodyHandlers.ofString());

        assertThat(response.statusCode())
                .as("script event should answer 200 — body: %s", response.body())
                .isEqualTo(200);

        @SuppressWarnings("unchecked")
        Map<String, Object> parsed = json.readValue(response.body(), Map.class);
        assertThat(parsed.get("event")).isEqualTo("echo");
        // `workflowName` is the historical name of the target field; it
        // carries the script sentinel for script events.
        assertThat(parsed.get("workflowName")).isEqualTo("script:_vance/scripts/echo.js");
        assertThat(parsed.get("workflowRunId"))
                .as("a script run has no spawned id")
                .isNull();

        @SuppressWarnings("unchecked")
        Map<String, Object> output = (Map<String, Object>) parsed.get("output");
        assertThat(output)
                .as("the script's return value must reach the caller — body: %s", response.body())
                .isNotNull()
                // Scalar returns arrive under `value`, per ScriptOutcomeMapper.
                .containsEntry("value", "echo:hallo");
    }

    // ──────────────────── helpers ────────────────────

    private String eventUrl() {
        return BASE_URL + "/brain/" + TENANT + "/event/" + PROJECT_ID + "/" + EVENT_NAME;
    }

    private HttpResponse<String> postEventJson(Object body, String bearer) throws Exception {
        return http.send(
                HttpRequest.newBuilder(URI.create(eventUrl()))
                        .timeout(Duration.ofSeconds(30))
                        .header("Authorization", "Bearer " + bearer)
                        .header("Content-Type", "application/json")
                        .POST(HttpRequest.BodyPublishers.ofString(json.writeValueAsString(body)))
                        .build(),
                HttpResponse.BodyHandlers.ofString());
    }

    private Map<String, Object> postJsonAuthed(String url, Map<String, Object> body) throws Exception {
        HttpResponse<String> response = http.send(
                HttpRequest.newBuilder(URI.create(url))
                        .timeout(Duration.ofSeconds(30))
                        .header("Content-Type", "application/json")
                        .header("Authorization", "Bearer " + auth.token())
                        .POST(HttpRequest.BodyPublishers.ofString(json.writeValueAsString(body)))
                        .build(),
                HttpResponse.BodyHandlers.ofString());
        assertThat(response.statusCode())
                .as("POST %s should return 200 — body: %s", url, response.body())
                .isEqualTo(200);
        @SuppressWarnings("unchecked")
        Map<String, Object> parsed = json.readValue(response.body(), Map.class);
        return parsed;
    }

    @SuppressWarnings("unchecked")
    private static List<Object> asList(Object o) {
        return (o instanceof List<?> l) ? (List<Object>) l : List.of();
    }

    private static boolean pollUntil(Duration timeout, BoolSupplier check) throws Exception {
        long deadline = System.nanoTime() + timeout.toNanos();
        while (System.nanoTime() < deadline) {
            if (check.getAsBoolean()) {
                return true;
            }
            Thread.sleep(500);
        }
        return false;
    }

    private interface BoolSupplier {
        boolean getAsBoolean() throws Exception;
    }

    private static void copyTree(Path source, Path target) throws IOException {
        if (Files.exists(target)) {
            try (Stream<Path> walk = Files.walk(target)) {
                walk.sorted((a, b) -> b.compareTo(a)).forEach(p -> {
                    try {
                        Files.delete(p);
                    } catch (IOException ignored) {
                    }
                });
            }
        }
        Files.createDirectories(target);
        try (Stream<Path> walk = Files.walk(source)) {
            walk.forEach(src -> {
                Path rel = source.relativize(src);
                Path dst = target.resolve(rel);
                try {
                    if (Files.isDirectory(src)) {
                        Files.createDirectories(dst);
                    } else {
                        Files.copy(src, dst, StandardCopyOption.REPLACE_EXISTING);
                    }
                } catch (IOException e) {
                    throw new RuntimeException("failed to copy event-kit fixture entry " + src, e);
                }
            });
        }
    }
}
