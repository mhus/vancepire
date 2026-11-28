package de.mhus.vance.aitest;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.mongodb.client.model.Filters;
import de.mhus.vance.brain.VanceBrainApplication;
import de.mhus.vance.brain.tools.ContextToolsApi;
import de.mhus.vance.brain.tools.ToolDispatcher;
import de.mhus.vance.toolpack.ToolException;
import de.mhus.vance.toolpack.ToolInvocationContext;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.bson.Document;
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
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;

/**
 * End-to-end test for the {@code scripted}-type server tool. Installs
 * the {@code qa/kits/scripted-tool-test/} fixture
 * into the bootstrapped {@code instant-hole} project, then invokes
 * each of its three tools directly through the {@link ToolDispatcher}
 * — no LLM in the loop, the test exercises the persistence ↔ factory
 * ↔ executor pipeline only.
 *
 * <p>Three tools cover the three validation paths of
 * {@link de.mhus.vance.brain.tools.types.ScriptedToolFactory}:
 * <ul>
 *   <li>{@code qa_add_numbers} — inline {@code source}, two number inputs.</li>
 *   <li>{@code qa_double_via_path} — {@code scriptPath} reads
 *       {@code documents/scripts/doubler.js} via the document cascade.</li>
 *   <li>{@code qa_no_inputs} — empty {@code inputs[]}, fixed marker output.</li>
 * </ul>
 *
 * <p>Spec: {@code specification/public/server-tools.md} §3.1. Companion
 * factory unit tests:
 * {@code de.mhus.vance.brain.tools.types.ScriptedToolFactoryTest}.
 */
@SpringBootTest(classes = VanceBrainApplication.class, webEnvironment = SpringBootTest.WebEnvironment.DEFINED_PORT)
@ActiveProfiles("aitest")
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@Tag("it")
class ScriptedToolKitTest {

    private static final String TENANT = "acme";
    private static final String USERNAME = "wile.coyote";
    private static final String PASSWORD = "acme-rocket";
    /** Bootstrapped by {@code BootstrapBrainService} on aitest profile. */
    private static final String PROJECT_ID = "instant-hole";

    private static final String BASE_URL = AitestPorts.HTTP + "";

    private static final String NO_INPUTS_MARKER = "QA-MARKER-NO-INPUTS-7Z9X";

    @Autowired
    private MongoTemplate mongo;

    @Autowired
    private ToolDispatcher toolDispatcher;

    private final ObjectMapper json = JsonMapper.builder().build();
    private final HttpClient http =
            HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();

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
        auth = new BrainAuthClient(BASE_URL, TENANT, USERNAME, PASSWORD);
        auth.mint();
    }

    @Test
    void installKit_thenInvokeAllThreeTools() throws Exception {
        // ── 1. Install the fixture kit.
        // CWD during surefire is qa/ai-test/, so two ../ jumps reach
        // the workbench root, then into the public vance-kits checkout.
        Path kitDir = Path.of("..", "kits", "scripted-tool-test")
                .toAbsolutePath()
                .normalize();
        assertThat(Files.isDirectory(kitDir))
                .as(
                        "scripted-tool-test kit fixture must exist at %s — "
                                + "check that qa/kits is checked out",
                        kitDir)
                .isTrue();

        Map<String, Object> installBody = new LinkedHashMap<>();
        installBody.put("projectId", PROJECT_ID);
        installBody.put("source", Map.of("url", kitDir.toUri().toString()));
        installBody.put("mode", "INSTALL");
        installBody.put("prune", false);
        installBody.put("keepPasswords", false);

        HttpResponse<String> response = http.send(
                HttpRequest.newBuilder(
                                URI.create(BASE_URL + "/brain/" + TENANT + "/admin/kits/" + PROJECT_ID + "/install"))
                        .timeout(Duration.ofMinutes(2))
                        .header("Content-Type", "application/json")
                        .header("Authorization", "Bearer " + auth.token())
                        .POST(HttpRequest.BodyPublishers.ofString(json.writeValueAsString(installBody)))
                        .build(),
                HttpResponse.BodyHandlers.ofString());
        assertThat(response.statusCode())
                .as("kit /install should return 200 — body: %s", response.body())
                .isEqualTo(200);

        @SuppressWarnings("unchecked")
        Map<String, Object> result = json.readValue(response.body(), Map.class);
        // Tool configs are documents under server-tools/<name>.yaml.
        // The toolsAdded result-field stays in the API but is always
        // empty since tools are no longer a kit-level concept.
        assertThat(asStringList(result.get("documentsAdded")))
                .as("install must write all three scripted-tool configs under _vance/server-tools/")
                .contains(
                        "_vance/server-tools/qa_add_numbers.yaml",
                        "_vance/server-tools/qa_double_via_path.yaml",
                        "_vance/server-tools/qa_no_inputs.yaml");

        // ── 2. Sanity: the doubler script document landed in the project,
        // so scriptPath cascade-lookup will hit the project layer.
        Document scriptDoc = mongo.getCollection("documents")
                .find(Filters.and(
                        Filters.eq("tenantId", TENANT),
                        Filters.eq("projectId", PROJECT_ID),
                        Filters.eq("path", "scripts/doubler.js")))
                .first();
        assertThat(scriptDoc)
                .as("doubler.js should be installed as a project document")
                .isNotNull();

        // ── 3. Invoke each tool through the dispatcher and assert the
        // result. Two-input tool first.
        ToolInvocationContext ctx = new ToolInvocationContext(
                TENANT, PROJECT_ID, "scripted-tool-test-session", "scripted-tool-test-process", USERNAME);
        ContextToolsApi tools = new ContextToolsApi(toolDispatcher, ctx, Set.of());

        Map<String, Object> addResult = toolDispatcher.invoke("qa_add_numbers", Map.of("a", 5, "b", 7), ctx, tools);
        assertThat(addResult)
                .as("qa_add_numbers(5, 7) should return value=12")
                .containsEntry("value", 12L)
                .containsKey("durationMs");

        // ── 4. scriptPath variant — the executor reads doubler.js from
        // the project layer at invocation time.
        Map<String, Object> doubleResult = toolDispatcher.invoke("qa_double_via_path", Map.of("x", 21), ctx, tools);
        assertThat(doubleResult)
                .as("qa_double_via_path(21) should return value=42 via scripts/doubler.js")
                .containsEntry("value", 42L);

        // ── 5. No-input tool — exercises the empty-required path of the
        // generated paramsSchema.
        Map<String, Object> markerResult = toolDispatcher.invoke("qa_no_inputs", Map.of(), ctx, tools);
        assertThat(markerResult)
                .as("qa_no_inputs() should return the fixture marker")
                .containsEntry("value", NO_INPUTS_MARKER);

        // ── 6. Required-input enforcement — call qa_add_numbers without
        // 'b' and expect a ToolException (wrapped by the dispatcher).
        // Proves the factory's required-flag is honoured at invoke time,
        // independent of any LLM-side schema validation.
        assertThatThrownBy(() -> toolDispatcher.invoke("qa_add_numbers", Map.of("a", 1), ctx, tools))
                .isInstanceOf(ToolException.class)
                .hasMessageContaining("required input 'b'");
    }

    private static List<String> asStringList(Object o) {
        if (!(o instanceof List<?> l)) return List.of();
        return l.stream().map(String::valueOf).toList();
    }
}
