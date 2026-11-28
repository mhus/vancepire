package de.mhus.vance.aitest;

import static org.assertj.core.api.Assertions.assertThat;

import com.mongodb.client.model.Filters;
import com.mongodb.client.model.Sorts;
import de.mhus.vance.api.magrathea.MagratheaProcessDto;
import de.mhus.vance.api.magrathea.MagratheaRunStatus;
import de.mhus.vance.brain.VanceBrainApplication;
import de.mhus.vance.brain.project.ProjectLifecycleService;
import de.mhus.vance.brain.tools.magrathea.WorkflowStartTool;
import de.mhus.vance.shared.magrathea.MagratheaStateProjector;
import de.mhus.vance.toolpack.ToolInvocationContext;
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
 * End-to-end test for the Magrathea workflow subsystem (plan W13).
 * Imports a static kit fixture under {@code qa/kits/workflow-kit/}
 * that contributes one workflow document under
 * {@code documents/_vance/workflows/heartbeat-workflow.yaml}, then
 * starts a run via the {@code workflow_start} agent tool and polls
 * for the projected terminal status.
 *
 * <h2>What this test exercises</h2>
 * <ol>
 *   <li>Kit-install path lands a workflow at the cascade path the
 *       {@code MagratheaWorkflowLoader} reads — no kit-side
 *       special-casing for Magrathea.</li>
 *   <li>{@link WorkflowStartTool} runs through the resolver, parses
 *       and freezes the YAML in {@code StartRecord}, and produces a
 *       runId.</li>
 *   <li>{@code MagratheaTaskClaimer} picks the start task, dispatches
 *       through {@code MagratheaProjectLane} → {@code MagratheaTaskExecutor}
 *       → {@code ConditionTaskExecutor} → {@code TerminalTaskExecutor}.</li>
 *   <li>{@code MagratheaStateProjector} reconstructs the terminal
 *       {@code MagratheaProcessDto} including the {@code result:}
 *       payload from the kit's YAML.</li>
 * </ol>
 */
@SpringBootTest(classes = VanceBrainApplication.class, webEnvironment = SpringBootTest.WebEnvironment.DEFINED_PORT)
@ActiveProfiles("aitest")
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
@Tag("it")
class MagratheaKitImportTest {

    private static final String TENANT = "acme";
    private static final String USERNAME = "wile.coyote";
    private static final String PASSWORD = "acme-rocket";
    private static final String PROJECT_ID = "giant-slingshot";
    private static final String BASE_URL = AitestPorts.HTTP + "";

    private static final String WORKFLOW_NAME = "heartbeat-workflow";

    @Autowired
    private MongoTemplate mongo;

    @Autowired
    private ProjectLifecycleService projectLifecycleService;

    @Autowired
    private MagratheaStateProjector projector;

    @Autowired
    private WorkflowStartTool workflowStartTool;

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
        Path fixture = Path.of("..", "kits", "workflow-kit").toAbsolutePath().normalize();
        assertThat(Files.isDirectory(fixture))
                .as("workflow-kit fixture must exist at %s", fixture)
                .isTrue();

        Path scratchRoot = Path.of("target", "ai-test").toAbsolutePath().normalize();
        kitScratch = scratchRoot.resolve("workflow-kit-source");
        copyTree(fixture, kitScratch);

        auth = new BrainAuthClient(BASE_URL, TENANT, USERNAME, PASSWORD);
        auth.mint();

        mongo.getCollection("magrathea_journal").deleteMany(new Document());
        mongo.getCollection("magrathea_tasks").deleteMany(new Document());
        mongo.getCollection("magrathea_timers").deleteMany(new Document());

        projectLifecycleService.bring(TENANT, PROJECT_ID);
    }

    @Test
    @Order(1)
    void workflow_runs_to_terminal_after_kit_install() throws Exception {
        // 1. Install the kit. Writes documents/_vance/workflows/heartbeat-workflow.yaml
        //    into the document layer — no Magrathea-side refresh needed
        //    because the resolver reads from Mongo on every start.
        Map<String, Object> installBody = new LinkedHashMap<>();
        installBody.put("projectId", PROJECT_ID);
        installBody.put("source", Map.of("url", kitScratch.toUri().toString()));
        installBody.put("mode", "INSTALL");
        installBody.put("prune", false);
        installBody.put("keepPasswords", false);
        Map<String, Object> installResult =
                postJson(BASE_URL + "/brain/" + TENANT + "/admin/kits/" + PROJECT_ID + "/install", installBody);
        assertThat(installResult.get("kitName")).isEqualTo("workflow-kit");
        assertThat(asList(installResult.get("documentsAdded")))
                .anyMatch(p -> String.valueOf(p).endsWith("workflows/heartbeat-workflow.yaml"));

        // Document lands at the cascade path the resolver expects.
        Document workflowDoc = mongo.getCollection("documents")
                .find(Filters.and(
                        Filters.eq("tenantId", TENANT),
                        Filters.eq("projectId", PROJECT_ID),
                        Filters.eq("path", "_vance/workflows/heartbeat-workflow.yaml")))
                .first();
        assertThat(workflowDoc)
                .as("heartbeat-workflow.yaml should land at the workflow cascade path")
                .isNotNull();

        // 2. Start the workflow via the agent tool — proves the
        //    in-process surface works against a freshly kit-installed
        //    document with no special refresh.
        Map<String, Object> toolResult = workflowStartTool.invoke(
                Map.of("name", WORKFLOW_NAME, "params", Map.of("tier", "pro")),
                new ToolInvocationContext(TENANT, PROJECT_ID, null, null, USERNAME));
        String runId = (String) toolResult.get("workflowRunId");
        assertThat(runId)
                .as("workflow_start should return a runId")
                .isNotBlank()
                .hasSize(32);
        assertThat(toolResult.get("workflowName")).isEqualTo(WORKFLOW_NAME);

        // 3. Poll the projection until terminal. The TaskClaimer scans
        //    every 2s; the run has two tasks (route + paid terminal)
        //    so 30s is more than enough.
        boolean terminal = pollUntil(Duration.ofSeconds(30), () -> {
            Optional<MagratheaProcessDto> snap = projector.project(TENANT, PROJECT_ID, runId);
            return snap.isPresent() && snap.get().getStatus() == MagratheaRunStatus.DONE;
        });
        assertThat(terminal)
                .as("kit-installed workflow run should reach terminal within 30s — see brain.log")
                .isTrue();

        MagratheaProcessDto dto = projector.project(TENANT, PROJECT_ID, runId).orElseThrow();
        assertThat(dto.getWorkflowName()).isEqualTo(WORKFLOW_NAME);
        assertThat(dto.getCurrentState()).isEqualTo("paid");
        assertThat(dto.getResult()).containsEntry("branch", "paid");
        assertThat(dto.getStartedBy()).isEqualTo(USERNAME);
        assertThat(dto.getParams()).containsEntry("tier", "pro");

        // 4. Journal sanity — StartRecord carries the frozen YAML,
        //    StatusRecord(DONE) closes the run.
        long statusEntries = mongo.getCollection("magrathea_journal")
                .countDocuments(Filters.and(
                        Filters.eq("workflowRunId", runId),
                        Filters.eq("type", "de.mhus.vance.shared.magrathea.journal.StatusRecord")));
        assertThat(statusEntries).isGreaterThanOrEqualTo(1);

        Document startEntry = mongo.getCollection("magrathea_journal")
                .find(Filters.and(
                        Filters.eq("workflowRunId", runId),
                        Filters.eq("type", "de.mhus.vance.shared.magrathea.journal.StartRecord")))
                .sort(Sorts.descending("createdAt"))
                .first();
        assertThat(startEntry).isNotNull();
        assertThat(startEntry.getString("data"))
                .as("StartRecord should freeze the kit-installed YAML")
                .contains("heartbeat-workflow")
                .contains("condition_task");
    }

    @Test
    @Order(2)
    void rest_get_run_returns_projection() throws Exception {
        // Start a second run via REST and read it back via GET /runs/{id}
        // — proves the read-side endpoint W12 added is wired up
        // alongside the kit-installed workflow.
        Map<String, Object> startBody = new LinkedHashMap<>();
        startBody.put("params", Map.of("tier", "free"));
        startBody.put("startedBy", USERNAME);
        Map<String, Object> startResp = postJson(
                BASE_URL + "/brain/" + TENANT + "/project/" + PROJECT_ID + "/workflows/" + WORKFLOW_NAME + "/start",
                startBody);
        String runId = (String) startResp.get("workflowRunId");
        assertThat(runId).isNotBlank();

        boolean terminal = pollUntil(Duration.ofSeconds(30), () -> {
            Optional<MagratheaProcessDto> snap = projector.project(TENANT, PROJECT_ID, runId);
            return snap.isPresent() && snap.get().getStatus() == MagratheaRunStatus.DONE;
        });
        assertThat(terminal).isTrue();

        Map<String, Object> getResp =
                getJson(BASE_URL + "/brain/" + TENANT + "/project/" + PROJECT_ID + "/workflows/runs/" + runId);
        assertThat(getResp.get("workflowRunId")).isEqualTo(runId);
        assertThat(getResp.get("workflowName")).isEqualTo(WORKFLOW_NAME);
        assertThat(getResp.get("status")).isEqualTo("DONE");
        assertThat(getResp.get("currentState")).isEqualTo("free");
        @SuppressWarnings("unchecked")
        Map<String, Object> result = (Map<String, Object>) getResp.get("result");
        assertThat(result).containsEntry("branch", "free");
    }

    // ──────────────────── helpers ────────────────────

    private Map<String, Object> postJson(String url, Map<String, Object> body) throws Exception {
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

    private Map<String, Object> getJson(String url) throws Exception {
        HttpResponse<String> response = http.send(
                HttpRequest.newBuilder(URI.create(url))
                        .timeout(Duration.ofSeconds(30))
                        .header("Authorization", "Bearer " + auth.token())
                        .GET()
                        .build(),
                HttpResponse.BodyHandlers.ofString());
        assertThat(response.statusCode())
                .as("GET %s should return 200 — body: %s", url, response.body())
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
            if (check.getAsBoolean()) return true;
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
                    throw new RuntimeException("failed to copy workflow-kit fixture entry " + src, e);
                }
            });
        }
    }
}
