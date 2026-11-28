package de.mhus.vance.aitest;

import static org.assertj.core.api.Assertions.assertThat;

import de.mhus.vance.brain.VanceBrainApplication;
import de.mhus.vance.brain.mcpserver.McpProjectAccessService;
import de.mhus.vance.brain.project.ProjectLifecycleService;
import de.mhus.vance.shared.document.DocumentDocument;
import de.mhus.vance.shared.document.DocumentService;
import de.mhus.vance.shared.permission.WriteActor;
import java.io.ByteArrayInputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;

/**
 * End-to-end proof that workflows cannot be used to act with more authority than the caller has
 * ({@code specification/public/workflows.md} §10a, {@code permission-system.md} §3).
 *
 * <ul>
 *   <li>a {@code startedBy} in the start request is ignored — the run belongs to the authenticated
 *       caller,</li>
 *   <li>a plan started through the project door with a <b>project-pinned</b> token cannot read a
 *       document of another project through a {@code tool_task}, while the very same plan started
 *       with the unpinned account of the same user can — so the denial is the pin, not the plan,</li>
 *   <li>under a pin a plan with a {@code shell_task} is refused at start.</li>
 * </ul>
 *
 * <p>No LLM and no foot subprocess. The probe plan calls {@code foreign_doc_read}, a tool that
 * reaches into another project and so is exactly what a pin has to stop.
 */
@SpringBootTest(classes = VanceBrainApplication.class, webEnvironment = SpringBootTest.WebEnvironment.DEFINED_PORT)
@ActiveProfiles("aitest")
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@Tag("it")
class CredentialConfinementE2ETest {

    private static final String TENANT = "acme";
    private static final String USERNAME = "marvin.acme";
    private static final String PASSWORD = "toon-boss";
    private static final String HOME = "giant-slingshot";
    private static final String OTHER = "rocket-powered-skates";

    private static final String PROBE_YAML = """
            description: reads a document of another project (confinement e2e)
            start: peek
            states:
              peek:
                type: tool_task
                tool: foreign_doc_read
                params:
                  projectId: rocket-powered-skates
                  path: secret.md
                on:
                  success: reached
                catch:
                  permission_error: denied
                  technical_error: denied
                  business_error: denied
                  not_found: denied
              reached:
                type: terminal
                outcome: success
              denied:
                type: terminal
                outcome: failure
            """;

    private static final String SHELL_YAML = """
            description: runs a command (confinement e2e)
            start: run
            states:
              run:
                type: shell_task
                command: echo hi
                on:
                  success: done
              done:
                type: terminal
                outcome: success
            """;

    private static final String WALK_YAML = """
            description: one step (confinement e2e)
            start: only
            states:
              only:
                type: condition_task
                transitions:
                  - else: done
              done:
                type: terminal
                outcome: success
            """;

    @Value("${server.port}")
    int serverPort;

    @Autowired
    private DocumentService documentService;

    @Autowired
    private ProjectLifecycleService projectLifecycleService;

    private final ObjectMapper json = JsonMapper.builder().build();
    private final HttpClient http =
            HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();

    private String base;
    private String accountToken;
    private String pinnedToken;

    @DynamicPropertySource
    static void mongoProperties(DynamicPropertyRegistry registry) {
        MongoFixture.start();
        registry.add("spring.mongodb.uri", MongoFixture::uri);
        registry.add("spring.mongodb.database", () -> MongoFixture.DATABASE);
    }

    @BeforeAll
    void setUp() throws Exception {
        base = "http://localhost:" + serverPort;
        accountToken = new BrainAuthClient(base, TENANT, USERNAME, PASSWORD).mint();
        projectLifecycleService.bring(TENANT, HOME);
        projectLifecycleService.bring(TENANT, OTHER);
        documentService.createText(
                TENANT,
                OTHER,
                "secret.md",
                "secret",
                List.of("ai-test"),
                "the other project's secret",
                "ai-test",
                WriteActor.SYSTEM);
        define("conf-probe", PROBE_YAML);
        define("conf-shell", SHELL_YAML);
        define("conf-walk", WALK_YAML);
        writeAccess("""
                default: deny
                access:
                  - name: anyone
                    mode: rw
                    capabilities: [workflow]
                """);
        pinnedToken = mintPinnedToken(HOME);
    }

    // ──────────────────── startedBy ────────────────────

    @Test
    void aStartedByInTheRequestIsIgnored_theRunBelongsToTheAuthenticatedCaller() throws Exception {
        HttpResponse<String> started = rest(
                "POST",
                "/brain/" + TENANT + "/project/" + HOME + "/workflows/conf-walk/start",
                accountToken,
                "{\"params\":{},\"startedBy\":\"road.runner\"}");
        assertThat(started.statusCode()).as(started.body()).isEqualTo(200);
        String runId = (String) json.readValue(started.body(), Map.class).get("workflowRunId");

        HttpResponse<String> run =
                rest("GET", "/brain/" + TENANT + "/project/" + HOME + "/workflows/runs/" + runId, accountToken, null);
        assertThat(run.statusCode()).as(run.body()).isEqualTo(200);
        assertThat(json.readValue(run.body(), Map.class)).containsEntry("startedBy", USERNAME);
    }

    // ──────────────────── the pin ────────────────────

    @Test
    void theSamePlan_reachesAnotherProject_forTheUnpinnedAccount_butNotForThePinnedToken() throws Exception {
        // Control: the plan itself is sound — the unpinned account of the same user reads the other project.
        String openRun = startThroughDoor(accountToken, "conf-probe");
        assertThat(finalStateOf(accountToken, openRun)).isEqualTo("reached");

        // The pinned token starts the very same plan and is stopped at the project border.
        String pinnedRun = startThroughDoor(pinnedToken, "conf-probe");
        assertThat(finalStateOf(pinnedToken, pinnedRun)).isEqualTo("denied");
    }

    @Test
    void underAPin_aPlanWithAShellTask_isRefusedAtStart() throws Exception {
        Map<String, Object> refused = call(pinnedToken, "workflow_start", Map.of("name", "conf-shell"));

        assertThat(refused).containsEntry("isError", true);
        assertThat(textOf(refused)).contains("project-pinned").contains("shell_task");
    }

    @Test
    void theUnpinnedAccount_isNotAffectedByThePinRule() throws Exception {
        Map<String, Object> started = call(accountToken, "workflow_start", Map.of("name", "conf-walk"));

        assertThat(started).containsEntry("isError", false);
    }

    // ──────────────────── helpers ────────────────────

    /** Starts a plan by name through the project door and returns its run id. */
    private String startThroughDoor(String token, String plan) throws Exception {
        Map<String, Object> started = call(token, "workflow_start", Map.of("name", plan));
        assertThat(started).as("workflow_start failed: %s", started).containsEntry("isError", false);
        return (String) json.readValue(textOf(started), Map.class).get("workflowRunId");
    }

    /** Waits for the run to end and returns the state it ended in. */
    private String finalStateOf(String token, String runId) throws Exception {
        Map<String, Object> run = Map.of();
        for (int i = 0; i < 6; i++) {
            Map<String, Object> got = call(token, "workflow_run_get", Map.of("runId", runId, "waitSeconds", 10));
            assertThat(got).as("workflow_run_get failed: %s", got).containsEntry("isError", false);
            run = json.readValue(textOf(got), Map.class);
            String status = String.valueOf(run.get("status"));
            if (status.equals("DONE") || status.equals("FAILED")) {
                break;
            }
        }
        assertThat(String.valueOf(run.get("status")))
                .as("run did not end: %s", run)
                .isIn("DONE", "FAILED");
        return String.valueOf(run.get("state"));
    }

    private String mintPinnedToken(String projectId) throws Exception {
        String body = json.writeValueAsString(Map.of(
                "scopeProfiles",
                List.of("mcp-project"),
                "projectId",
                projectId,
                "label",
                "confinement-e2e",
                "expiresInDays",
                1));
        HttpResponse<String> response = rest("POST", "/brain/" + TENANT + "/integration-tokens", accountToken, body);
        assertThat(response.statusCode()).as(response.body()).isIn(200, 201);
        Object token = json.readValue(response.body(), Map.class).get("token");
        assertThat(token).as("the mint response carries the token once").isNotNull();
        return token.toString();
    }

    private void writeAccess(String yaml) {
        String path = McpProjectAccessService.CONFIG_PATH;
        DocumentDocument existing =
                documentService.findByPath(TENANT, HOME, path).orElse(null);
        if (existing == null) {
            documentService.createText(TENANT, HOME, path, null, null, yaml, USERNAME, WriteActor.SYSTEM);
        } else {
            documentService.replaceContent(
                    existing.getId(),
                    new ByteArrayInputStream(yaml.getBytes(StandardCharsets.UTF_8)),
                    null,
                    DocumentService.TOOL_IDENTITY,
                    WriteActor.SYSTEM);
        }
    }

    private void define(String name, String yaml) {
        documentService.createText(
                TENANT,
                HOME,
                "_vance/workflows/" + name + ".yaml",
                name,
                List.of("ai-test"),
                yaml,
                "ai-test",
                WriteActor.SYSTEM);
    }

    private Map<String, Object> call(String token, String tool, Map<String, Object> arguments) throws Exception {
        String body = "{\"jsonrpc\":\"2.0\",\"id\":2,\"method\":\"tools/call\",\"params\":{\"name\":\"" + tool
                + "\",\"arguments\":" + json.writeValueAsString(arguments) + "}}";
        HttpRequest request = HttpRequest.newBuilder(URI.create(base + "/brain/" + TENANT + "/mcp/" + HOME))
                .timeout(Duration.ofSeconds(40))
                .header("Content-Type", "application/json")
                .header("Accept", "application/json, text/event-stream")
                .header("Authorization", "Bearer " + token)
                .POST(HttpRequest.BodyPublishers.ofString(body))
                .build();
        HttpResponse<String> response = http.send(request, HttpResponse.BodyHandlers.ofString());
        assertThat(response.statusCode()).as("body=%s", response.body()).isEqualTo(200);
        Map<String, Object> parsed = json.readValue(response.body(), Map.class);
        assertThat(parsed).as("expected a result: %s", response.body()).doesNotContainKey("error");
        @SuppressWarnings("unchecked")
        Map<String, Object> result = (Map<String, Object>) parsed.get("result");
        return result;
    }

    private HttpResponse<String> rest(String method, String path, String token, String body) throws Exception {
        HttpRequest.Builder request = HttpRequest.newBuilder(URI.create(base + path))
                .timeout(Duration.ofSeconds(30))
                .header("Content-Type", "application/json")
                .header("Authorization", "Bearer " + token);
        request.method(
                method, body == null ? HttpRequest.BodyPublishers.noBody() : HttpRequest.BodyPublishers.ofString(body));
        return http.send(request.build(), HttpResponse.BodyHandlers.ofString());
    }

    @SuppressWarnings("unchecked")
    private static String textOf(Map<String, Object> call) {
        List<Map<String, Object>> content = (List<Map<String, Object>>) call.get("content");
        return (String) content.get(0).get("text");
    }
}
