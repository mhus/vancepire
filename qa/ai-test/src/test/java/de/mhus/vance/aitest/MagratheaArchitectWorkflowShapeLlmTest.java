package de.mhus.vance.aitest;

import static org.assertj.core.api.Assertions.assertThat;

import com.mongodb.client.model.Filters;
import de.mhus.vance.shared.settings.SettingWriteOrigin;
import de.mhus.vance.api.kit.KitImportMode;
import de.mhus.vance.api.kit.KitImportRequestDto;
import de.mhus.vance.api.kit.KitInheritDto;
import de.mhus.vance.api.magrathea.MagratheaTaskType;
import de.mhus.vance.brain.VanceBrainApplication;
import de.mhus.vance.brain.kit.KitService;
import de.mhus.vance.brain.slartibartfast.SlartibartfastEngine;
import de.mhus.vance.brain.thinkengine.ThinkEngineService;
import de.mhus.vance.shared.magrathea.MagratheaStateSpec;
import de.mhus.vance.shared.magrathea.MagratheaWorkflowLoader;
import de.mhus.vance.shared.magrathea.ResolvedMagratheaWorkflow;
import de.mhus.vance.shared.session.SessionService;
import de.mhus.vance.shared.thinkprocess.ThinkProcessDocument;
import de.mhus.vance.shared.thinkprocess.ThinkProcessService;
import de.mhus.vance.shared.user.UserService;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;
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

/**
 * End-to-end test of Slartibartfast generating a Magrathea workflow
 * ({@code outputSchemaType=magrathea-workflow}). The kit fixture
 * ships only domain manuals describing our article review-and-publish
 * process; Slart must derive the workflow shape (an agent draft step,
 * a human approval gate, a bounded revise loop, a terminal) from
 * those manuals plus the engine-bundled structural self-knowledge
 * (manuals/slartibartfast/magrathea-architect/SHAPE.md) at runtime.
 *
 * <p>The Magrathea-architect path is <b>author-only</b>: the run
 * persists the workflow directly at {@code _vance/workflows/<name>.yaml}
 * (the path {@link MagratheaWorkflowLoader} resolves — directly
 * startable via {@code workflow_start}) and stops at DONE via
 * {@code planOnly=true}. The test verifies the generated workflow
 * parses cleanly through the very same {@link MagratheaWorkflowLoader}
 * the runtime freezes at start — it does NOT run the workflow itself
 * (that is the scope of the {@code Magrathea*E2ETest} suite).
 *
 * <p>{@code vance.services.magrathea=true} is set in the aitest
 * profile, so the {@code MagratheaArchitect} + loader beans are
 * present.
 *
 * <p>Cost: 1 FRAMING + N CLASSIFYING + 1 DECOMPOSING + 1 PROPOSING
 * (+ retries) ≈ $0.01. Latency: 30-90s.
 */
@SpringBootTest(
        classes = VanceBrainApplication.class,
        webEnvironment = SpringBootTest.WebEnvironment.DEFINED_PORT)
@ActiveProfiles("aitest")
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@Tag("llm")
class MagratheaArchitectWorkflowShapeLlmTest {

    private static final String TENANT = "acme";
    private static final String PROJECT = "review-publish-magrathea-slart";
    private static final String USERNAME = "wile.coyote";

    private static final Path KIT_FIXTURE = Path.of(
                    "..", "kits",
                    "magrathea-workflow-slart")
            .toAbsolutePath().normalize();

    private static final Duration RUN_TIMEOUT = Duration.ofMinutes(5);

    @Autowired private MongoTemplate mongo;
    @Autowired private KitService kitService;
    @Autowired private SessionService sessionService;
    @Autowired private UserService userService;
    @Autowired private ThinkProcessService thinkProcessService;
    @Autowired private ThinkEngineService thinkEngineService;
    @Autowired private de.mhus.vance.shared.project.ProjectService projectService;
    @Autowired private de.mhus.vance.shared.document.DocumentService documentService;
    @Autowired private MagratheaWorkflowLoader workflowLoader;

    @DynamicPropertySource
    static void mongoProperties(DynamicPropertyRegistry registry) {
        AbstractAiTest.wipeAiTestArtifacts();
        MongoFixture.start();
        registry.add("spring.mongodb.uri", MongoFixture::uri);
        registry.add("spring.mongodb.database", () -> MongoFixture.DATABASE);
    }

    @BeforeAll
    void setUp() throws Exception {
        if (projectService.findByTenantAndName(TENANT, PROJECT).isEmpty()) {
            projectService.create(
                    TENANT, PROJECT,
                    "Slartibartfast magrathea-workflow test", null, null);
        }

        Path scratch = Path.of("target", "ai-test",
                        "magrathea-workflow-slart-kit-source")
                .toAbsolutePath().normalize();
        copyTree(KIT_FIXTURE, scratch);

        KitImportRequestDto req = new KitImportRequestDto();
        req.setProjectId(PROJECT);
        req.setMode(KitImportMode.INSTALL);
        KitInheritDto src = new KitInheritDto();
        src.setUrl(scratch.toUri().toString());
        req.setSource(src);
        kitService.install(TENANT, req, USERNAME, SettingWriteOrigin.USER);
    }

    @Test
    void magratheaWorkflowOutput_isWellFormedRunnableWorkflow() throws Exception {
        var user = userService.findByTenantAndName(TENANT, USERNAME).orElseThrow();
        var session = sessionService.create(
                TENANT, user.getId(), PROJECT,
                "slart-magrathea-workflow-test", "default", "ai-test", null);

        Map<String, Object> engineParams = new LinkedHashMap<>();
        engineParams.put(SlartibartfastEngine.USER_DESCRIPTION_KEY,
                "Baue einen wiederverwendbaren Workflow für unseren "
                        + "Artikel-Freigabeprozess: Ein Autor erstellt einen "
                        + "Entwurf, danach entscheidet ein Redakteur an einem "
                        + "Freigabe-Gate über Freigeben oder Änderungen "
                        + "anfordern; bei Änderungswunsch überarbeitet der "
                        + "Autor und es geht zurück zum Redakteur (begrenzt "
                        + "auf drei Runden), bei Freigabe wird veröffentlicht "
                        + "und der Prozess endet. Der Workflow soll später "
                        + "wiederholt startbar sein.");
        engineParams.put(SlartibartfastEngine.OUTPUT_SCHEMA_TYPE_KEY,
                "magrathea-workflow");
        engineParams.put(SlartibartfastEngine.PLAN_ONLY_KEY, true);

        ThinkProcessDocument process = thinkProcessService.create(
                TENANT, PROJECT, session.getSessionId(),
                "slartibartfast-magrathea-workflow",
                SlartibartfastEngine.NAME, SlartibartfastEngine.VERSION,
                "Slartibartfast magrathea-workflow test",
                "Generate a Magrathea workflow for the review-publish goal",
                /*parentProcessId*/ null,
                engineParams, /*recipeName*/ null,
                /*promptOverride*/ null,
                /*promptOverrideAppend*/ null,
                /*promptMode*/ null, /*dataRelayCorrectionOverride*/ null,
                /*allowedToolsOverride*/ null,
                /*connectionProfile*/ null,
                /*defaultActiveSkills*/ List.of(),
                /*allowedSkillsOverride*/ null);

        thinkEngineService.start(process);

        boolean done = pollUntil(RUN_TIMEOUT, () -> {
            Document fresh = readProcess(process.getId());
            if (fresh == null) return false;
            return "CLOSED".equals(fresh.getString("status"));
        });
        assertThat(done)
                .as("Slartibartfast must reach CLOSED within %s", RUN_TIMEOUT)
                .isTrue();

        Document fresh = readProcess(process.getId());
        @SuppressWarnings("unchecked")
        Map<String, Object> ep = (Map<String, Object>) fresh.get("engineParams");
        @SuppressWarnings("unchecked")
        Map<String, Object> state = (Map<String, Object>) ep.get(
                SlartibartfastEngine.STATE_KEY);
        printSnapshot(state);

        assertThat(state.get("status"))
                .as("magrathea-workflow pipeline must reach DONE")
                .isEqualTo("DONE");

        // ─── Workflow document landed at the FLAT, directly-usable
        //     path (not the _slart sandbox) — that is the whole point
        //     of persistsAtFlatPath() for the Magrathea architect.
        String workflowPath = (String) state.get("persistedRecipePath");
        assertThat(workflowPath)
                .as("Magrathea workflow must persist at the flat "
                        + "_vance/workflows/<name>.yaml path")
                .startsWith("_vance/workflows/")
                .endsWith(".yaml")
                .doesNotContain("_slart/");
        var workflowDoc = documentService.findByPath(TENANT, PROJECT, workflowPath)
                .orElseThrow(() -> new AssertionError(
                        "Slart did not persist the workflow at " + workflowPath));
        String workflowYaml = documentService.readContent(workflowDoc);
        assertThat(workflowYaml).isNotBlank();

        // ─── Full parser-pass — the exact same validator Slart's
        //     VALIDATING phase ran and the runtime freezes at start.
        ResolvedMagratheaWorkflow wf =
                workflowLoader.validateYaml("generated", workflowYaml);

        assertThat(wf.startState())
                .as("workflow must declare a start state").isNotBlank();
        assertThat(wf.states())
                .as("workflow needs at least two states to be a process")
                .hasSizeGreaterThanOrEqualTo(2);
        assertThat(wf.states()).containsKey(wf.startState());

        // At least one terminal end state.
        assertThat(wf.states().values())
                .as("workflow must have a reachable terminal state")
                .anySatisfy(s -> assertThat(s.type())
                        .isEqualTo(MagratheaTaskType.TERMINAL));

        // The domain (approval process) implies an agent draft step
        // and/or a human approval gate — assert the LLM modelled at
        // least one of those work-producing task types rather than a
        // trivial all-condition graph.
        assertThat(wf.states().values())
                .as("workflow must contain an agent_task or gate_task")
                .anySatisfy(s -> assertThat(s.type()).isIn(
                        MagratheaTaskType.AGENT_TASK,
                        MagratheaTaskType.GATE_TASK));

        // ─── Audit chain intact: every plan-phase has at least one
        //     PASSED iteration, none ended FAILED. No EXECUTING phase
        //     here — author-only (planOnly).
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> iterations =
                (List<Map<String, Object>>) state.get("iterations");
        assertThat(iterations)
                .extracting(it -> (String) it.get("outcome"))
                .doesNotContain("FAILED");
        for (String phase : List.of(
                "FRAMING", "CONFIRMING", "GATHERING", "CLASSIFYING",
                "DECOMPOSING", "BINDING", "PROPOSING", "VALIDATING",
                "PERSISTING")) {
            assertThat(iterations)
                    .filteredOn(it -> phase.equals(it.get("phase")))
                    .anySatisfy(it -> assertThat(it.get("outcome"))
                            .as("phase %s must have at least one PASSED "
                                    + "iteration", phase)
                            .isEqualTo("PASSED"));
        }
    }

    // ──────────────────── helpers ────────────────────

    private Document readProcess(String id) {
        return mongo.getCollection("think_processes")
                .find(Filters.eq("_id", new org.bson.types.ObjectId(id)))
                .first();
    }

    private void printSnapshot(Map<String, Object> state) {
        System.out.println("\n════════════════════════════════════════════════════════════");
        System.out.println("[MagratheaArchitectWorkflowShapeLlmTest] architectState snapshot");
        System.out.println("════════════════════════════════════════════════════════════");
        System.out.println("status:          " + state.get("status"));
        System.out.println("runId:           " + state.get("runId"));
        System.out.println("workflowPath:    " + state.get("persistedRecipePath"));
        System.out.println("recoveryCount:   " + state.get("recoveryCount"));

        @SuppressWarnings("unchecked")
        Map<String, Object> recipe =
                (Map<String, Object>) state.get("proposedRecipe");
        if (recipe != null) {
            System.out.println("\n── proposedRecipe ──");
            System.out.println("name:        " + recipe.get("name"));
            System.out.println("schemaType:  " + recipe.get("outputSchemaType"));
            System.out.println("confidence:  " + recipe.get("confidence"));
            String yaml = (String) recipe.get("yaml");
            System.out.println("yaml ("
                    + (yaml == null ? 0 : yaml.length()) + " chars):");
            if (yaml != null) {
                String preview = yaml.length() > 1800
                        ? yaml.substring(0, 1800) + "\n    ...[truncated]"
                        : yaml;
                for (String line : preview.split("\n")) {
                    System.out.println("    " + line);
                }
            }
        }

        @SuppressWarnings("unchecked")
        List<Map<String, Object>> iterations =
                (List<Map<String, Object>>) state.get("iterations");
        System.out.println("\n── Iterations ("
                + (iterations == null ? 0 : iterations.size()) + ") ──");
        if (iterations != null) {
            for (Map<String, Object> it : iterations) {
                System.out.println("  " + it.get("phase") + " #"
                        + it.get("iteration") + " (" + it.get("outcome")
                        + ", " + it.get("triggeredBy") + ")");
            }
        }
        System.out.println("════════════════════════════════════════════════════════════\n");
    }

    private static boolean pollUntil(
            Duration timeout, java.util.function.BooleanSupplier check)
            throws InterruptedException {
        long deadline = System.nanoTime() + timeout.toNanos();
        while (System.nanoTime() < deadline) {
            if (check.getAsBoolean()) return true;
            Thread.sleep(1_000);
        }
        return false;
    }

    private static void copyTree(Path src, Path dst) throws IOException {
        if (Files.exists(dst)) {
            try (Stream<Path> walk = Files.walk(dst)) {
                walk.sorted(java.util.Comparator.reverseOrder())
                        .forEach(p -> {
                            try { Files.delete(p); }
                            catch (IOException e) { throw new RuntimeException(e); }
                        });
            }
        }
        Files.createDirectories(dst);
        try (Stream<Path> walk = Files.walk(src)) {
            walk.forEach(p -> {
                try {
                    Path rel = src.relativize(p);
                    Path target = dst.resolve(rel);
                    if (Files.isDirectory(p)) {
                        Files.createDirectories(target);
                    } else {
                        Files.createDirectories(target.getParent());
                        Files.copy(p, target, StandardCopyOption.REPLACE_EXISTING);
                    }
                } catch (IOException e) {
                    throw new RuntimeException(e);
                }
            });
        }
    }
}
