package de.mhus.vance.aitest;

import static org.assertj.core.api.Assertions.assertThat;

import com.mongodb.client.model.Filters;
import de.mhus.vance.shared.settings.SettingWriteOrigin;
import de.mhus.vance.api.kit.KitImportMode;
import de.mhus.vance.api.kit.KitImportRequestDto;
import de.mhus.vance.api.kit.KitInheritDto;
import de.mhus.vance.brain.VanceBrainApplication;
import de.mhus.vance.brain.kit.KitService;
import de.mhus.vance.brain.slartibartfast.SlartibartfastEngine;
import de.mhus.vance.brain.thinkengine.ThinkEngineService;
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
import org.yaml.snakeyaml.Yaml;

/**
 * End-to-end test of Slartibartfast generating a
 * {@code marvin-recipe} (instead of a vogon-strategy). Same kit,
 * same goal — just a different output schema. Verifies the
 * generated recipe declares {@code engine: marvin}, has a
 * non-blank {@code promptPrefix} (the PLAN-LLM instruction), and
 * the audit chain is intact.
 *
 * <p>This is the Stufe-3-Rekursion from
 * {@code instructions/engines.md}: Slartibartfast (an engine)
 * produces a Marvin-recipe (configuration for another engine)
 * which Marvin's PLAN-validator could enforce at runtime. The
 * follow-up "actually run the generated recipe through Marvin"
 * test would close the loop entirely — that's a logical M6
 * extension, not yet here.
 *
 * <p>Cost: 1 FRAMING + 3 CLASSIFYING + 1 DECOMPOSING + 1 PROPOSING
 * (+ retries) ≈ $0.01. Latency: 30-90s.
 */
@SpringBootTest(
        classes = VanceBrainApplication.class,
        webEnvironment = SpringBootTest.WebEnvironment.DEFINED_PORT)
@ActiveProfiles("aitest")
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@Tag("llm")
class SlartibartfastMarvinRecipeLlmTest {

    private static final String TENANT = "acme";
    private static final String PROJECT = "instant-hole-slart-marvin";
    private static final String USERNAME = "wile.coyote";

    private static final Path KIT_FIXTURE = Path.of(
                    "..", "kits", "essay-slart")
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

    /** Read a document's content via the DocumentService (content lives
     *  in the storage blob; the raw Mongo row's inlineText is null for
     *  compressed docs). Returns null if the doc is absent. */
    private @org.jspecify.annotations.Nullable String readDocContent(
            String projectId, String path) {
        return documentService.findByPath(TENANT, projectId, path)
                .map(documentService::readContent).orElse(null);
    }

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
                    TENANT, PROJECT, "Slartibartfast marvin-recipe test",
                    null, null);
        }

        Path scratch = Path.of("target", "ai-test", "essay-slart-marvin-kit-source")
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
    void marvinRecipeOutput_isWellFormedMarvinRecipe() throws Exception {
        var user = userService.findByTenantAndName(TENANT, USERNAME).orElseThrow();
        var session = sessionService.create(
                TENANT, user.getId(), PROJECT,
                "slart-marvin-recipe-test", "default", "ai-test", null);

        Map<String, Object> engineParams = new LinkedHashMap<>();
        engineParams.put(SlartibartfastEngine.USER_DESCRIPTION_KEY,
                "Schreib mir ein kurzes Essay im Stil von Douglas Adams "
                        + "über einen depressiven Roboter, der seine "
                        + "Schrauben verloren hat.");
        engineParams.put(SlartibartfastEngine.OUTPUT_SCHEMA_TYPE_KEY,
                "marvin-recipe");
        engineParams.put(SlartibartfastEngine.PLAN_ONLY_KEY, true);

        ThinkProcessDocument process = thinkProcessService.create(
                TENANT, PROJECT, session.getSessionId(),
                "slartibartfast-marvin-recipe",
                SlartibartfastEngine.NAME, SlartibartfastEngine.VERSION,
                "Slartibartfast marvin-recipe test",
                "Generate a marvin-recipe for the Adams essay goal",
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
                .as("marvin-recipe pipeline must reach DONE")
                .isEqualTo("DONE");

        // ─── Recipe document landed. Slart persists generated recipes
        // under the control-plane prefix _vance/recipes/_slart/ (that is
        // where RecipeLoader cascade-resolves them from).
        String recipePath = (String) state.get("persistedRecipePath");
        assertThat(recipePath)
                .startsWith("_vance/recipes/_slart/").endsWith(".yaml");
        Document recipeDoc = findOne("documents",
                Filters.and(
                        Filters.eq("tenantId", TENANT),
                        Filters.eq("projectId", PROJECT),
                        Filters.eq("path", recipePath)));
        assertThat(recipeDoc).isNotNull();

        // Content lives in the storage blob (inlineText is null for
        // compressed docs) — read it through the DocumentService helper.
        String recipeYaml = readDocContent(PROJECT, recipePath);
        assertThat(recipeYaml).isNotBlank();

        // ─── Recipe yaml is a Marvin recipe
        Object loaded = new Yaml().load(recipeYaml);
        assertThat(loaded).isInstanceOf(Map.class);
        @SuppressWarnings("unchecked")
        Map<String, Object> recipeMap = (Map<String, Object>) loaded;
        assertThat(recipeMap.get("engine"))
                .as("marvin-recipe must declare engine: marvin")
                .isEqualTo("marvin");
        assertThat(recipeMap.get("name")).isInstanceOf(String.class);
        assertThat(recipeMap.get("promptPrefix"))
                .as("marvin-recipe must declare a non-blank promptPrefix")
                .isInstanceOf(String.class);
        String promptPrefix = (String) recipeMap.get("promptPrefix");
        assertThat(promptPrefix).isNotBlank();
        assertThat(recipeMap.get("params"))
                .as("marvin-recipe must declare a params map")
                .isInstanceOf(Map.class);

        // ─── Audit chain intact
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
                            .as("phase %s must have at least one PASSED iteration",
                                    phase)
                            .isEqualTo("PASSED"));
        }
    }

    // ──────────────────── helpers ────────────────────

    private Document readProcess(String id) {
        return mongo.getCollection("think_processes")
                .find(Filters.eq("_id", new org.bson.types.ObjectId(id)))
                .first();
    }

    private Document findOne(String coll, org.bson.conversions.Bson filter) {
        return mongo.getCollection(coll).find(filter).first();
    }

    private void printSnapshot(Map<String, Object> state) {
        System.out.println("\n════════════════════════════════════════════════════════════");
        System.out.println("[SlartibartfastMarvinRecipeLlmTest] architectState snapshot");
        System.out.println("════════════════════════════════════════════════════════════");
        System.out.println("status:          " + state.get("status"));
        System.out.println("runId:           " + state.get("runId"));
        System.out.println("recipePath:      " + state.get("persistedRecipePath"));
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
                String preview = yaml.length() > 1500
                        ? yaml.substring(0, 1500) + "\n    ...[truncated]"
                        : yaml;
                for (String line : preview.split("\n")) {
                    System.out.println("    " + line);
                }
            }
        }

        @SuppressWarnings("unchecked")
        List<Map<String, Object>> iterations =
                (List<Map<String, Object>>) state.get("iterations");
        System.out.println("\n── Iterations (" + (iterations == null ? 0 : iterations.size())
                + ") ──");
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
