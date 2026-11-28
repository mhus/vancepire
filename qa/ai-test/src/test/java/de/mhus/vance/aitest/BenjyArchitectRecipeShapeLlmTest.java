package de.mhus.vance.aitest;

import static org.assertj.core.api.Assertions.assertThat;

import com.mongodb.client.model.Filters;
import de.mhus.vance.brain.VanceBrainApplication;
import de.mhus.vance.brain.benjy.BenjyFeatureConfig;
import de.mhus.vance.brain.recipe.RecipeLoader;
import de.mhus.vance.brain.recipe.ResolvedRecipe;
import de.mhus.vance.brain.slartibartfast.SlartibartfastEngine;
import de.mhus.vance.brain.thinkengine.ThinkEngineService;
import de.mhus.vance.shared.document.DocumentService;
import de.mhus.vance.shared.session.SessionService;
import de.mhus.vance.shared.thinkprocess.ThinkProcessDocument;
import de.mhus.vance.shared.thinkprocess.ThinkProcessService;
import de.mhus.vance.shared.user.UserService;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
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
import org.yaml.snakeyaml.Yaml;

/**
 * End-to-end test of Slartibartfast generating a Beny recipe
 * ({@code outputSchemaType=benjy-recipe}). Unlike the Zaphod and
 * Marvin architect tests this needs NO kit fixture: the benjy
 * feature-model knowledge is engine-bundled
 * ({@code manuals/slartibartfast/benjy-architect/SHAPE.md}), which
 * GATHERING ingests as evidence — so this test also proves that the
 * bundled self-knowledge path is sufficient for a well-formed
 * recipe.
 *
 * <p>The goal asks for a project-specific variant: pin a real check
 * command, evaluate + reflect on, escalation to the coding worker.
 * The assertions mirror what {@code BenyArchitect}'s VALIDATING ran
 * (engine contract via {@link BenjyFeatureConfig#fromParams}) plus a
 * LIVE reference resolve through the project {@link RecipeLoader} —
 * including the kind contract (controller profiles internal, doer +
 * escalation spawnable).
 *
 * <p>{@code planOnly=true} — author-only, like the bundled
 * {@code benjy-architect} recipe: the test verifies the generated
 * recipe is valid and persisted, not that a Beny run executes (that
 * is {@code BenjyCodingAiTest}'s scope).
 *
 * <p>Cost: 1 FRAMING + few CLASSIFYING + 1 DECOMPOSING + 1 PROPOSING
 * (+ retries) ≈ $0.01. Latency: 30-90s.
 */
@SpringBootTest(classes = VanceBrainApplication.class, webEnvironment = SpringBootTest.WebEnvironment.DEFINED_PORT)
@ActiveProfiles("aitest")
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@Tag("llm")
class BenjyArchitectRecipeShapeLlmTest {

    private static final String TENANT = "acme";
    private static final String PROJECT = "instant-hole-slart-benjy";
    private static final String USERNAME = "wile.coyote";

    private static final Duration RUN_TIMEOUT = Duration.ofMinutes(5);

    @Autowired
    private MongoTemplate mongo;

    @Autowired
    private SessionService sessionService;

    @Autowired
    private UserService userService;

    @Autowired
    private ThinkProcessService thinkProcessService;

    @Autowired
    private ThinkEngineService thinkEngineService;

    @Autowired
    private de.mhus.vance.shared.project.ProjectService projectService;

    @Autowired
    private DocumentService documentService;

    @Autowired
    private RecipeLoader recipeLoader;

    @DynamicPropertySource
    static void mongoProperties(DynamicPropertyRegistry registry) {
        AbstractAiTest.wipeAiTestArtifacts();
        MongoFixture.start();
        registry.add("spring.mongodb.uri", MongoFixture::uri);
        registry.add("spring.mongodb.database", () -> MongoFixture.DATABASE);
    }

    @BeforeAll
    void setUp() {
        if (projectService.findByTenantAndName(TENANT, PROJECT).isEmpty()) {
            projectService.create(TENANT, PROJECT, "Slartibartfast benjy-recipe test", null, null);
        }
    }

    @Test
    void benjyRecipeOutput_isWellFormedBenjyRecipe() throws Exception {
        var user = userService.findByTenantAndName(TENANT, USERNAME).orElseThrow();
        var session = sessionService.create(
                TENANT, user.getId(), PROJECT, "slart-benjy-recipe-test", "default", "ai-test", null);

        Map<String, Object> engineParams = new LinkedHashMap<>();
        engineParams.put(
                SlartibartfastEngine.USER_DESCRIPTION_KEY,
                "Erstelle ein Beny-Recipe für unser Java-Projekt: ein "
                        + "iterativer Coding-Worker für kleine Modelle, der "
                        + "jedes Item an einen fokussierten Doer delegiert, "
                        + "mechanisch via 'mvn -q verify' prüft, das Ergebnis "
                        + "gegen Abnahmekriterien bewertet, vor DONE am Ziel "
                        + "reflektiert und hängende Items an den Coding-Worker "
                        + "(Frankie) eskaliert.");
        engineParams.put(SlartibartfastEngine.OUTPUT_SCHEMA_TYPE_KEY, "benjy-recipe");
        engineParams.put(SlartibartfastEngine.PLAN_ONLY_KEY, true);

        ThinkProcessDocument process = thinkProcessService.create(
                TENANT,
                PROJECT,
                session.getSessionId(),
                "slartibartfast-benjy-recipe",
                SlartibartfastEngine.NAME,
                SlartibartfastEngine.VERSION,
                "Slartibartfast benjy-recipe test",
                "Generate a benjy-recipe for the Java coding-variant goal",
                /*parentProcessId*/ null,
                engineParams, /*recipeName*/
                null,
                /*promptOverride*/ null,
                /*promptOverrideAppend*/ null,
                /*promptMode*/ null, /*dataRelayCorrectionOverride*/
                null,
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
        Map<String, Object> state = (Map<String, Object>) ep.get(SlartibartfastEngine.STATE_KEY);
        printSnapshot(state);

        assertThat(state.get("status"))
                .as("benjy-recipe pipeline must reach DONE")
                .isEqualTo("DONE");

        // ─── Recipe document landed in the _slart bucket. Content
        //     lives in storage, so route the read through the
        //     DocumentService.
        String recipePath = (String) state.get("persistedRecipePath");
        assertThat(recipePath).startsWith("_vance/recipes/_slart/").endsWith(".yaml");
        var recipeDoc = documentService
                .findByPath(TENANT, PROJECT, recipePath)
                .orElseThrow(() -> new AssertionError("Slart did not persist the recipe at " + recipePath));
        String recipeYaml = documentService.readContent(recipeDoc);
        assertThat(recipeYaml).isNotBlank();

        // ─── Raw shape: it IS a benjy recipe.
        Object loaded = new Yaml().load(recipeYaml);
        assertThat(loaded).isInstanceOf(Map.class);
        @SuppressWarnings("unchecked")
        Map<String, Object> recipeMap = (Map<String, Object>) loaded;
        assertThat(recipeMap.get("engine"))
                .as("benjy-recipe must declare engine: benjy")
                .isEqualTo("benjy");

        // ─── Engine contract: the exact fail-fast the Beny engine
        //     runs at first loop entry AND the architect ran in
        //     VALIDATING — parse the generated params through it.
        assertThat(recipeMap.get("params"))
                .as("benjy-recipe must carry a params map")
                .isInstanceOf(Map.class);
        @SuppressWarnings("unchecked")
        Map<String, Object> params = (Map<String, Object>) recipeMap.get("params");
        BenjyFeatureConfig cfg = BenjyFeatureConfig.fromParams(params, "ai-test-benjy-slart");

        // ─── Goal-derived feature set: the ask pinned check +
        //     evaluate + reflect + escalation on a coding doer.
        assertThat(cfg.getDoRecipe()).isNotBlank();
        assertThat(cfg.getCheckCommand())
                .as("goal pins 'mvn -q verify' as the mechanical check")
                .isNotBlank()
                .contains("mvn");
        assertThat(cfg.getEvaluateRecipe()).isNotBlank();
        assertThat(cfg.getReflectRecipe()).isNotBlank();
        assertThat(cfg.getEscalationRecipe()).isNotBlank();
        assertThat(cfg.getTaskTypes()).contains("coding");

        // ─── LIVE reference resolve + kind contract, mirroring the
        //     architect's VALIDATING: every reference must resolve in
        //     this project; controller profiles are internal LightLlm
        //     profiles, doer + escalation are spawnable workers.
        assertResolves(cfg.getInterpretRecipe(), true);
        if (cfg.getRouteRecipe() != null) assertResolves(cfg.getRouteRecipe(), true);
        if (cfg.getEvaluateRecipe() != null) {
            assertResolves(cfg.getEvaluateRecipe(), true);
        }
        if (cfg.getReflectRecipe() != null) {
            assertResolves(cfg.getReflectRecipe(), true);
        }
        assertResolves(cfg.getDoRecipe(), false);
        assertResolves(cfg.getEscalationRecipe(), false);

        // ─── Audit chain intact: every plan-phase has at least one
        //     PASSED iteration, none ended FAILED.
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> iterations = (List<Map<String, Object>>) state.get("iterations");
        assertThat(iterations).extracting(it -> (String) it.get("outcome")).doesNotContain("FAILED");
        for (String phase : List.of(
                "FRAMING",
                "CONFIRMING",
                "GATHERING",
                "CLASSIFYING",
                "DECOMPOSING",
                "BINDING",
                "PROPOSING",
                "VALIDATING",
                "PERSISTING")) {
            assertThat(iterations)
                    .filteredOn(it -> phase.equals(it.get("phase")))
                    .anySatisfy(it -> assertThat(it.get("outcome"))
                            .as("phase %s must have at least one PASSED " + "iteration", phase)
                            .isEqualTo("PASSED"));
        }
    }

    // ──────────────────── helpers ────────────────────

    /** Resolve a referenced recipe through the live project cascade
     *  and assert the reference kind: {@code internalExpected=true}
     *  for controller LightLlm profiles, {@code false} for spawnable
     *  workers (doer / escalation). */
    private void assertResolves(String name, boolean internalExpected) {
        var hit = recipeLoader.load(TENANT, PROJECT, name);
        assertThat(hit)
                .as("referenced recipe '%s' must resolve in the project " + "cascade", name)
                .isPresent();
        ResolvedRecipe resolved = hit.orElseThrow();
        assertThat(resolved.internal())
                .as(
                        "recipe '%s' must %s (expected kind: %s)",
                        name,
                        internalExpected ? "be an internal LightLm profile" : "be a spawnable worker",
                        internalExpected ? "controller profile" : "worker")
                .isEqualTo(internalExpected);
    }

    private Document readProcess(String id) {
        return mongo.getCollection("think_processes")
                .find(Filters.eq("_id", new org.bson.types.ObjectId(id)))
                .first();
    }

    private void printSnapshot(Map<String, Object> state) {
        System.out.println("\n════════════════════════════════════════════════════════════");
        System.out.println("[BenjyArchitectRecipeShapeLlmTest] architectState snapshot");
        System.out.println("════════════════════════════════════════════════════════════");
        System.out.println("status:          " + state.get("status"));
        System.out.println("runId:           " + state.get("runId"));
        System.out.println("recipePath:      " + state.get("persistedRecipePath"));
        System.out.println("recoveryCount:   " + state.get("recoveryCount"));

        @SuppressWarnings("unchecked")
        Map<String, Object> recipe = (Map<String, Object>) state.get("proposedRecipe");
        if (recipe != null) {
            System.out.println("\n── proposedRecipe ──");
            System.out.println("name:        " + recipe.get("name"));
            System.out.println("schemaType:  " + recipe.get("outputSchemaType"));
            System.out.println("confidence:  " + recipe.get("confidence"));
            String yaml = (String) recipe.get("yaml");
            System.out.println("yaml (" + (yaml == null ? 0 : yaml.length()) + " chars):");
            if (yaml != null) {
                String preview = yaml.length() > 1500 ? yaml.substring(0, 1500) + "\n    ...[truncated]" : yaml;
                for (String line : preview.split("\n")) {
                    System.out.println("    " + line);
                }
            }
        }

        @SuppressWarnings("unchecked")
        List<Map<String, Object>> iterations = (List<Map<String, Object>>) state.get("iterations");
        System.out.println("\n── Iterations (" + (iterations == null ? 0 : iterations.size()) + ") ──");
        if (iterations != null) {
            for (Map<String, Object> it : iterations) {
                System.out.println("  " + it.get("phase") + " #"
                        + it.get("iteration") + " (" + it.get("outcome")
                        + ", " + it.get("triggeredBy") + ")");
            }
        }
        System.out.println("════════════════════════════════════════════════════════════\n");
    }

    private static boolean pollUntil(Duration timeout, java.util.function.BooleanSupplier check)
            throws InterruptedException {
        long deadline = System.nanoTime() + timeout.toNanos();
        while (System.nanoTime() < deadline) {
            if (check.getAsBoolean()) return true;
            Thread.sleep(1_000);
        }
        return false;
    }
}
