package de.mhus.vance.aitest;

import static org.assertj.core.api.Assertions.assertThat;

import de.mhus.vance.brain.VanceBrainApplication;
import de.mhus.vance.brain.mcpserver.McpProjectAccessService;
import de.mhus.vance.brain.project.ProjectLifecycleService;
import de.mhus.vance.brain.tools.runner.RunnerWork;
import de.mhus.vance.shared.document.DocumentDocument;
import de.mhus.vance.shared.document.DocumentService;
import de.mhus.vance.shared.keystore.KeyService;
import de.mhus.vance.shared.permission.WriteActor;
import de.mhus.vance.toolpack.ToolInvocationContext;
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
 * End-to-end test for the capabilities of the project-scoped MCP door
 * ({@code POST /brain/{tenant}/mcp/{project}}, {@code specification/public/mcp-project-access.md}).
 *
 * <p>What it proves that the unit tests cannot: that an {@code mcp-access.yaml} written as a
 * document is what actually gates the tools of a booted Brain, and that an external agent can debug
 * a workflow end to end through the door — start halted, look, step, resume, simulate, restart —
 * with the real {@code workflow_*} tools behind it.
 *
 * <ul>
 *   <li>an entry without {@code capabilities} offers nothing — no legacy reading,</li>
 *   <li>{@code capabilities: [workflow]} offers the workflow family and not the document tools,</li>
 *   <li>a tool of a family the entry does not grant is refused even though it exists,</li>
 *   <li>{@code workflow_start} refuses a {@code path} on this door,</li>
 *   <li>a debug run is stepped, resumed, simulated and restarted through the door.</li>
 * </ul>
 *
 * <p>No LLM and no foot subprocess: the plans consist of conditions and a tool that is never run
 * (it is simulated).
 */
@SpringBootTest(classes = VanceBrainApplication.class, webEnvironment = SpringBootTest.WebEnvironment.DEFINED_PORT)
@ActiveProfiles("aitest")
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@Tag("it")
class McpProjectDoorE2ETest {

    private static final String TENANT = "acme";
    private static final String USERNAME = "marvin.acme";
    private static final String PASSWORD = "toon-boss";
    private static final String PROJECT = "giant-slingshot";

    private static final String WALK_YAML = """
            description: two steps to a terminal (mcp door e2e)
            start: first
            states:
              first:
                type: condition_task
                transitions:
                  - else: second
              second:
                type: condition_task
                transitions:
                  - else: done
              done:
                type: terminal
                outcome: success
            """;

    private static final String SIM_YAML = """
            description: a tool that is never run (mcp door e2e)
            start: call
            states:
              call:
                type: tool_task
                tool: no_such_tool_is_ever_run
                params: {}
                storeAs: res
                on:
                  success: done
                catch:
                  technical_error: failed
              done:
                type: terminal
                outcome: success
              failed:
                type: terminal
                outcome: failure
            """;

    @Value("${server.port}")
    int serverPort;

    @Autowired
    private DocumentService documentService;

    @Autowired
    private ProjectLifecycleService projectLifecycleService;

    @Autowired
    private RunnerWork runner;

    @Autowired
    private KeyService keyService;

    private final ObjectMapper json = JsonMapper.builder().build();
    private final HttpClient http =
            HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();

    private String mcpUrl;
    private String token;

    /** A real named RootDir of the project on the runner — the one directory the file/exec entries list. */
    private String buildDir;

    @DynamicPropertySource
    static void mongoProperties(DynamicPropertyRegistry registry) {
        MongoFixture.start();
        registry.add("spring.mongodb.uri", MongoFixture::uri);
        registry.add("spring.mongodb.database", () -> MongoFixture.DATABASE);
        InProcessRunner.configure(registry);
    }

    @BeforeAll
    void setUp() throws Exception {
        InProcessRunner.trust(keyService);
        String base = "http://localhost:" + serverPort;
        mcpUrl = base + "/brain/" + TENANT + "/mcp/" + PROJECT;
        token = new BrainAuthClient(base, TENANT, USERNAME, PASSWORD).mint();
        projectLifecycleService.bring(TENANT, PROJECT);
        define("door-walk", WALK_YAML);
        define("door-sim", SIM_YAML);
        buildDir = (String) runner.call(
                        new ToolInvocationContext(TENANT, PROJECT, null, null, USERNAME),
                        "root.create",
                        Map.of("type", "temp", "creatorProcessId", "p-mcp-door", "label", "door-build"))
                .get("dirName");
    }

    // ──────────────────── the gate ────────────────────

    @Test
    void entryWithoutCapabilities_offersNothing_andRefusesEveryCall() throws Exception {
        writeAccess("""
                default: deny
                access:
                  - name: bare
                    mode: rw
                """);

        assertThat(toolNames()).isEmpty();
        Map<String, Object> call = call("doc_read", Map.of("path", "x.md"));
        assertThat(call).containsEntry("isError", true);
        assertThat(textOf(call)).contains("grants no capabilities");
    }

    @Test
    void workflowCapability_offersTheWorkflowFamily_andNotTheDocumentTools() throws Exception {
        writeAccess("""
                default: deny
                access:
                  - name: debugger
                    mode: rw
                    capabilities: [workflow]
                """);

        List<String> names = toolNames();

        assertThat(names)
                .contains(
                        "workflow_list",
                        "workflow_runs",
                        "workflow_run_get",
                        "workflow_start",
                        "workflow_control",
                        "workflow_breakpoints",
                        "workflow_simulate",
                        "workflow_restart");
        assertThat(names).noneMatch(n -> n.startsWith("doc_"));

        Map<String, Object> refused = call("doc_read", Map.of("path", "x.md"));
        assertThat(refused).containsEntry("isError", true);
        assertThat(textOf(refused)).contains("needs the capability 'doc'");
    }

    @Test
    void roEntry_seesTheInspectionTools_butCannotSteer() throws Exception {
        writeAccess("""
                default: deny
                access:
                  - name: looker
                    mode: ro
                    capabilities: [workflow]
                """);

        assertThat(toolNames()).containsExactly("workflow_list", "workflow_get", "workflow_runs", "workflow_run_get");
        Map<String, Object> refused = call("workflow_control", Map.of("runId", "r", "action", "stop"));
        assertThat(refused).containsEntry("isError", true);
        assertThat(textOf(refused)).contains("not available in access mode 'ro'");
    }

    @Test
    void workflowStart_refusesAPath_onThisDoor() throws Exception {
        writeAccess("""
                default: deny
                access:
                  - name: debugger
                    mode: rw
                    capabilities: [workflow]
                """);

        Map<String, Object> refused = call("workflow_start", Map.of("path", "docs/plan.yaml"));

        assertThat(refused).containsEntry("isError", true);
        assertThat(textOf(refused)).contains("'path' is not accepted").contains("by 'name'");
    }

    // ──────────────────── debugging through the door ────────────────────

    @Test
    void anExternalAgent_debugsARun_start_step_resume_restart() throws Exception {
        writeAccess("""
                default: deny
                access:
                  - name: debugger
                    mode: rw
                    capabilities: [workflow]
                """);

        // Started halted: nothing runs until the agent says so.
        Map<String, Object> started = data(call("workflow_start", Map.of("name", "door-walk", "debug", true)));
        String runId = (String) started.get("workflowRunId");
        assertThat(started).containsEntry("debug", true);

        Map<String, Object> halted = data(call("workflow_run_get", Map.of("runId", runId, "waitSeconds", 15)));
        assertThat(halted).containsEntry("status", "PAUSED").containsEntry("state", "first");
        assertThat(stringList(halted.get("allowedActions"))).contains("step", "resume");

        // One step: exactly the first state runs, the run halts before the second.
        Map<String, Object> stepped =
                data(call("workflow_control", Map.of("runId", runId, "action", "step", "waitSeconds", 15)));
        assertThat(stepped).containsEntry("applied", true).containsEntry("state", "second");

        // Resume: runs to the end.
        Map<String, Object> done =
                data(call("workflow_control", Map.of("runId", runId, "action", "resume", "waitSeconds", 15)));
        assertThat(done).containsEntry("status", "DONE");

        // The finished run can be replayed from a state, halted again.
        Map<String, Object> full = data(call("workflow_run_get", Map.of("runId", runId)));
        assertThat(stringList(full.get("restartableStates"))).contains("first", "second");
        Map<String, Object> restarted =
                data(call("workflow_restart", Map.of("runId", runId, "fromState", "second", "debug", true)));
        String again = (String) restarted.get("workflowRunId");
        assertThat(again).isNotEqualTo(runId);
        Map<String, Object> replay = data(call("workflow_run_get", Map.of("runId", again, "waitSeconds", 15)));
        assertThat(replay).containsEntry("status", "PAUSED").containsEntry("state", "second");

        data(call("workflow_control", Map.of("runId", again, "action", "stop")));
    }

    @Test
    void aRiskyStep_isSimulated_notExecuted() throws Exception {
        writeAccess("""
                default: deny
                access:
                  - name: debugger
                    mode: rw
                    capabilities: [workflow]
                """);

        // The only state calls a tool that does not exist — running it would fail the run.
        Map<String, Object> started = data(call("workflow_start", Map.of("name", "door-sim", "debug", true)));
        String runId = (String) started.get("workflowRunId");

        Map<String, Object> halted = data(call("workflow_run_get", Map.of("runId", runId, "waitSeconds", 15)));
        assertThat(halted).containsEntry("status", "PAUSED").containsEntry("state", "call");
        @SuppressWarnings("unchecked")
        Map<String, Object> simulation = (Map<String, Object>) halted.get("simulation");
        assertThat(simulation).as("a halted tool_task offers a simulation").isNotNull();
        assertThat(stringList(simulation.get("outcomes"))).contains("success");

        // An outcome the plan has no way on for is refused, not guessed at.
        Map<String, Object> wrong = call("workflow_simulate", Map.of("runId", runId, "outcome", "maybe"));
        assertThat(wrong).containsEntry("isError", true);

        data(call("workflow_simulate", Map.of("runId", runId, "outcome", "success", "output", "fine")));
        Map<String, Object> done =
                data(call("workflow_control", Map.of("runId", runId, "action", "resume", "waitSeconds", 15)));
        assertThat(done).containsEntry("status", "DONE");

        Map<String, Object> full = data(call("workflow_run_get", Map.of("runId", runId)));
        assertThat(json.writeValueAsString(full.get("steps"))).contains("\"simulated\":true");
    }

    // ──────────────────── file and exec ────────────────────

    @Test
    void fileAndExec_workInTheListedDirectory_andNowhereElse() throws Exception {
        writeAccess("""
                default: deny
                access:
                  - name: builder
                    mode: rw
                    users: [marvin.acme]
                    capabilities: [file, exec]
                    dirs: ["%s"]
                """.formatted(buildDir));

        assertThat(toolNames()).contains("runner_file_write", "runner_file_read", "runner_exec_run", "exec_stat");
        assertThat(toolNames()).noneMatch(n -> n.startsWith("doc_") || n.startsWith("workflow_"));

        // Write a script into the directory, run it, read it back.
        data(call("runner_file_write", Map.of("dirName", buildDir, "path", "hello.sh", "content", "echo from-door\n")));
        // A command that ends inside waitMs answers inline and is not entered into the registry;
        // one that outlives it is, and exec_stat then finds it through the door.
        Map<String, Object> run = data(
                call("runner_exec_run", Map.of("dirName", buildDir, "command", "sleep 2; sh hello.sh", "waitMs", 300)));
        assertThat(run).containsEntry("status", "RUNNING");
        String jobId = (String) run.get("id");
        Map<String, Object> stat = data(call("exec_stat", Map.of("id", jobId)));
        assertThat(stat.get("status")).isIn("RUNNING", "COMPLETED");
        Map<String, Object> inline =
                data(call("runner_exec_run", Map.of("dirName", buildDir, "command", "sh hello.sh", "waitMs", 15000)));
        assertThat(inline).containsEntry("status", "COMPLETED");
        assertThat((String) inline.get("stdout")).contains("from-door");
        assertThat(textOf(call("runner_file_read", Map.of("dirName", buildDir, "path", "hello.sh"))))
                .contains("echo from-door");
    }

    @Test
    void fileAndExec_refuseAnyDirectoryTheEntryDoesNotList_andAnUnnamedOne() throws Exception {
        writeAccess("""
                default: deny
                access:
                  - name: builder
                    mode: rw
                    users: [marvin.acme]
                    capabilities: [file, exec]
                    dirs: ["%s"]
                """.formatted(buildDir));

        Map<String, Object> elsewhere = call("runner_file_read", Map.of("dirName", "somebody-elses-dir", "path", "x"));
        assertThat(elsewhere).containsEntry("isError", true);
        assertThat(textOf(elsewhere)).contains("is not one of the directories");

        // No default directory: the normal path would fall back to a per-process temp dir.
        Map<String, Object> unnamed = call("runner_exec_run", Map.of("command", "echo no"));
        assertThat(unnamed).containsEntry("isError", true);
        assertThat(textOf(unnamed)).contains("'dirName' is required");

        // A job id nobody started here is unknown, not "forbidden".
        Map<String, Object> job = call("runner_exec_kill", Map.of("id", "no-such-job"));
        assertThat(job).containsEntry("isError", true);
        assertThat(textOf(job)).contains("Unknown exec job");
    }

    @Test
    void fileTools_stayInsideTheDirectory_atTheDoorToo() throws Exception {
        writeAccess("""
                default: deny
                access:
                  - name: builder
                    mode: ro
                    capabilities: [file]
                    dirs: ["%s"]
                """.formatted(buildDir));

        Map<String, Object> escape =
                call("runner_file_read", Map.of("dirName", buildDir, "path", "../../../etc/passwd"));
        assertThat(escape).containsEntry("isError", true);
    }

    @Test
    void anExecEntryForEveryCaller_isALoadError_soTheDoorStaysClosed() throws Exception {
        // Fail-closed: the file does not load, so nothing is offered — not even to the account that
        // would have matched. (Per McpProjectAccessConfigTest this is the rule: exec names its caller.)
        writeAccess("""
                default: deny
                access:
                  - name: everybody
                    mode: rw
                    capabilities: [exec]
                    dirs: ["%s"]
                """.formatted(buildDir));

        assertThat(toolNames()).isEmpty();
    }

    // ──────────────────── helpers ────────────────────

    private void writeAccess(String yaml) {
        String path = McpProjectAccessService.CONFIG_PATH;
        DocumentDocument existing =
                documentService.findByPath(TENANT, PROJECT, path).orElse(null);
        if (existing == null) {
            documentService.createText(TENANT, PROJECT, path, null, null, yaml, USERNAME, WriteActor.SYSTEM);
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
                PROJECT,
                "_vance/workflows/" + name + ".yaml",
                name,
                List.of("ai-test"),
                yaml,
                "ai-test",
                WriteActor.SYSTEM);
    }

    private List<String> toolNames() throws Exception {
        Map<String, Object> result = resultOf(rpc("{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"tools/list\"}"));
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> tools = (List<Map<String, Object>>) result.get("tools");
        return tools.stream().map(t -> (String) t.get("name")).toList();
    }

    private Map<String, Object> call(String tool, Map<String, Object> arguments) throws Exception {
        String body = "{\"jsonrpc\":\"2.0\",\"id\":2,\"method\":\"tools/call\",\"params\":{\"name\":\"" + tool
                + "\",\"arguments\":" + json.writeValueAsString(arguments) + "}}";
        return resultOf(rpc(body));
    }

    /** The JSON a successful tool call returns as its text content. */
    @SuppressWarnings("unchecked")
    private Map<String, Object> data(Map<String, Object> call) {
        assertThat(call).as("tool call failed: %s", call).containsEntry("isError", false);
        return json.readValue(textOf(call), Map.class);
    }

    @SuppressWarnings("unchecked")
    private static String textOf(Map<String, Object> call) {
        List<Map<String, Object>> content = (List<Map<String, Object>>) call.get("content");
        return (String) content.get(0).get("text");
    }

    @SuppressWarnings("unchecked")
    private static List<String> stringList(Object value) {
        return (List<String>) value;
    }

    private HttpResponse<String> rpc(String body) throws Exception {
        HttpRequest request = HttpRequest.newBuilder(URI.create(mcpUrl))
                .timeout(Duration.ofSeconds(40))
                .header("Content-Type", "application/json")
                .header("Accept", "application/json, text/event-stream")
                .header("Authorization", "Bearer " + token)
                .POST(HttpRequest.BodyPublishers.ofString(body))
                .build();
        return http.send(request, HttpResponse.BodyHandlers.ofString());
    }

    @SuppressWarnings("unchecked")
    private Map<String, Object> resultOf(HttpResponse<String> response) {
        assertThat(response.statusCode()).as("body=%s", response.body()).isEqualTo(200);
        Map<String, Object> body = json.readValue(response.body(), Map.class);
        assertThat(body).as("expected a result: %s", response.body()).doesNotContainKey("error");
        return (Map<String, Object>) body.get("result");
    }
}
