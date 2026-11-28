package de.mhus.vance.aitest;

import static org.assertj.core.api.Assertions.assertThat;

import com.mongodb.client.model.Filters;
import de.mhus.vance.shared.settings.SettingWriteOrigin;
import de.mhus.vance.api.kit.KitImportMode;
import de.mhus.vance.api.kit.KitImportRequestDto;
import de.mhus.vance.api.kit.KitInheritDto;
import de.mhus.vance.api.zaphod.ZaphodPattern;
import de.mhus.vance.brain.VanceBrainApplication;
import de.mhus.vance.brain.kit.KitService;
import de.mhus.vance.brain.slartibartfast.SlartibartfastEngine;
import de.mhus.vance.brain.thinkengine.ThinkEngineService;
import de.mhus.vance.brain.zaphod.ZaphodEngine;
import de.mhus.vance.brain.zaphod.ZaphodHeadsParser;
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
 * End-to-end test of Slartibartfast generating a Zaphod
 * {@code DEBATE} recipe ({@code outputSchemaType=zaphod-recipe}).
 * The kit fixture ships only manuals describing what a debate is,
 * which positions matter for a ship-now-vs-wait decision, and the
 * persona-shape rule that debate personae must be positional. Slart
 * must derive the debate shape (pattern, maxRounds, heads,
 * positional personae, synthesisPrompt) from those manuals at
 * runtime — no recipe is provided.
 *
 * <p>This test is the DEBATE counterpart to
 * {@link ZaphodArchitectRecipeShapeLlmTest} (which covers
 * {@code pattern: COUNCIL}). The two fixtures are kept separate so
 * a regression that silently collapses one pattern into the other
 * fails here visibly instead of being hidden by COUNCIL-only
 * coverage.
 *
 * <p>{@code planOnly=true} — the test only verifies that the
 * generated recipe parses cleanly through
 * {@link ZaphodHeadsParser#parseRecipe} and asserts the
 * debate-specific fields (pattern=DEBATE, maxRounds in [1..10],
 * ≥2 heads with non-blank personae). End-to-end execution is the
 * scope of {@code ArthurZaphodDebateRecipeTest} (which spawns the
 * bundled {@code debate-pro-contra} recipe; this test verifies
 * that Slart can author an equivalent recipe FROM MANUALS at
 * runtime).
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
class ZaphodArchitectDebateShapeLlmTest {

    private static final String TENANT = "acme";
    private static final String PROJECT = "instant-hole-zaphod-debate-slart";
    private static final String USERNAME = "wile.coyote";

    private static final Path KIT_FIXTURE = Path.of(
                    "..", "kits",
                    "zaphod-debate-slart")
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
                    "Slartibartfast zaphod-debate-recipe test", null, null);
        }

        Path scratch = Path.of("target", "ai-test",
                        "zaphod-debate-slart-kit-source")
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
    void zaphodRecipeOutput_isWellFormedDebateRecipe() throws Exception {
        var user = userService.findByTenantAndName(TENANT, USERNAME).orElseThrow();
        var session = sessionService.create(
                TENANT, user.getId(), PROJECT,
                "slart-zaphod-debate-recipe-test",
                "default", "ai-test", null);

        Map<String, Object> engineParams = new LinkedHashMap<>();
        engineParams.put(SlartibartfastEngine.USER_DESCRIPTION_KEY,
                "Wir haben einen Backend-Release fertig und wollen ihn "
                        + "heute ausliefern — der externe Security-Audit "
                        + "läuft aber noch (Ergebnis erst in zwei Wochen). "
                        + "Lass zwei Köpfe argumentieren: einer FÜR sofort "
                        + "shippen, einer DAGEGEN. Sie sollen aufeinander "
                        + "reagieren und ihre Positionen unter Druck "
                        + "verteidigen oder revidieren — nicht nur "
                        + "Perspektiven nebeneinander sammeln. Gib mir "
                        + "die finale Empfehlung mit klarer Begründung, "
                        + "auch wenn die Köpfe sich am Ende nicht einig "
                        + "werden.");
        engineParams.put(SlartibartfastEngine.OUTPUT_SCHEMA_TYPE_KEY,
                "zaphod-recipe");
        engineParams.put(SlartibartfastEngine.PLAN_ONLY_KEY, true);

        ThinkProcessDocument process = thinkProcessService.create(
                TENANT, PROJECT, session.getSessionId(),
                "slartibartfast-zaphod-debate-recipe",
                SlartibartfastEngine.NAME, SlartibartfastEngine.VERSION,
                "Slartibartfast zaphod-debate-recipe test",
                "Generate a zaphod-recipe (DEBATE) for the "
                        + "ship-now-vs-wait goal",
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
                .as("zaphod-recipe pipeline must reach DONE")
                .isEqualTo("DONE");

        // ─── Recipe document landed in the _slart bucket. The body
        //     lives in storage (not as an inlineText field on the
        //     Mongo doc), so route the lookup through DocumentService
        //     instead of reading the raw collection.
        String recipePath = (String) state.get("persistedRecipePath");
        assertThat(recipePath)
                .startsWith("_vance/recipes/_slart/").endsWith(".yaml");
        var recipeDoc = documentService.findByPath(TENANT, PROJECT, recipePath)
                .orElseThrow(() -> new AssertionError(
                        "Slart did not persist the recipe at " + recipePath));
        String recipeYaml = documentService.readContent(recipeDoc);
        assertThat(recipeYaml).isNotBlank();

        // ─── Recipe yaml is a Zaphod recipe.
        Object loaded = new Yaml().load(recipeYaml);
        assertThat(loaded).isInstanceOf(Map.class);
        @SuppressWarnings("unchecked")
        Map<String, Object> recipeMap = (Map<String, Object>) loaded;
        assertThat(recipeMap.get("engine"))
                .as("zaphod-recipe must declare engine: zaphod")
                .isEqualTo("zaphod");
        assertThat(recipeMap.get("name")).isInstanceOf(String.class);

        // ─── Full parser-pass — exact same validator Slart's
        //     VALIDATING phase ran. Catches shape regressions that
        //     might slip through the raw-YAML inspection above.
        ZaphodHeadsParser.Spec parsed =
                ZaphodHeadsParser.parseRecipe(recipeYaml, recipePath);

        // ─── DEBATE-specific assertions. These are the regression
        //     gate — if Slart's prompt drifts back to council-only,
        //     it fails here, not in some downstream integration.
        assertThat(parsed.pattern())
                .as("Slart must emit pattern: DEBATE for an adversarial "
                        + "ship-now-vs-wait question — got %s. Recipe yaml:\n%s",
                        parsed.pattern(), recipeYaml)
                .isEqualTo(ZaphodPattern.DEBATE);
        assertThat(parsed.maxRounds())
                .as("DEBATE recipe must set maxRounds in [1.."
                        + ZaphodHeadsParser.MAX_ROUNDS_HARD_CAP
                        + "] — got %d", parsed.maxRounds())
                .isBetween(1, ZaphodHeadsParser.MAX_ROUNDS_HARD_CAP);

        assertThat(parsed.heads())
                .as("Zaphod debate needs >= "
                        + ZaphodHeadsParser.MIN_DEBATE_HEADS
                        + " heads")
                .hasSizeGreaterThanOrEqualTo(
                        ZaphodHeadsParser.MIN_DEBATE_HEADS);
        // Debate heads cluster tightly — 2 or 3 is the sweet spot
        // per debate/STRUCTURE.md. More than 5 is an LLM regression.
        assertThat(parsed.heads())
                .as("debate with more than 5 heads is a shape regression — "
                        + "consensus check gets noisy beyond ~3")
                .hasSizeLessThanOrEqualTo(5);

        for (ZaphodHeadsParser.HeadSpec head : parsed.heads()) {
            assertThat(head.name()).isNotBlank();
            assertThat(head.recipe()).isNotBlank();
            // Positional personae are mandatory for debate. The
            // parser doesn't enforce a non-blank persona (it is
            // technically optional in the YAML), but the system
            // prompt requires it for debate — a missing persona is
            // an LLM-shape regression we want to catch here.
            assertThat(head.persona())
                    .as("head '%s' must carry a non-blank persona",
                            head.name())
                    .isNotNull()
                    .isNotBlank();
        }

        // synthesisPrompt is optional in the parser, but the system
        // prompt requires it — assert it landed.
        assertThat(parsed.synthesisPrompt())
                .as("zaphod-recipe must include a synthesisPrompt")
                .isNotNull()
                .isNotBlank();

        // ─── Pin: parser and engine constants stay in sync. If
        //     someone bumps one but forgets the other, the debate
        //     assertions above stop matching reality silently —
        //     this guard makes the divergence loud.
        assertThat(ZaphodHeadsParser.MIN_DEBATE_HEADS)
                .isEqualTo(ZaphodEngine.MIN_DEBATE_HEADS);
        assertThat(ZaphodHeadsParser.MAX_ROUNDS_HARD_CAP)
                .isEqualTo(ZaphodEngine.MAX_ROUNDS_HARD_CAP);

        // ─── Audit chain intact: every plan-phase has at least
        //     one PASSED iteration, none ended FAILED.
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

    private Document findOne(String coll, org.bson.conversions.Bson filter) {
        return mongo.getCollection(coll).find(filter).first();
    }

    private void printSnapshot(Map<String, Object> state) {
        System.out.println("\n════════════════════════════════════════════════════════════");
        System.out.println("[ZaphodArchitectDebateShapeLlmTest] architectState snapshot");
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
