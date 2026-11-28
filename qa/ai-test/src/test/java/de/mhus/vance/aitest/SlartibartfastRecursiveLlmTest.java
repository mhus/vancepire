package de.mhus.vance.aitest;

import static org.assertj.core.api.Assertions.assertThat;

import com.mongodb.client.model.Filters;
import de.mhus.vance.shared.settings.SettingWriteOrigin;
import de.mhus.vance.api.kit.KitImportMode;
import de.mhus.vance.api.kit.KitImportRequestDto;
import de.mhus.vance.api.kit.KitInheritDto;
import de.mhus.vance.brain.VanceBrainApplication;
import de.mhus.vance.brain.kit.KitService;
import de.mhus.vance.brain.recipe.AppliedRecipe;
import de.mhus.vance.brain.recipe.RecipeResolver;
import de.mhus.vance.brain.slartibartfast.SlartibartfastEngine;
import de.mhus.vance.brain.thinkengine.ThinkEngine;
import de.mhus.vance.brain.thinkengine.ThinkEngineService;
import de.mhus.vance.shared.session.SessionService;
import de.mhus.vance.shared.thinkprocess.ThinkProcessDocument;
import de.mhus.vance.shared.thinkprocess.ThinkProcessService;
import de.mhus.vance.shared.user.UserService;
import de.mhus.vance.shared.inbox.MaximegalonDocument;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Stream;
import org.bson.Document;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Disabled;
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
 * Recursive end-to-end test — the Stufe-3-Rekursion proof:
 *
 * <ol>
 *   <li>Slartibartfast generates a Marvin recipe from a free-text
 *       goal against the {@code qa/essay} kit (which provides the
 *       sub-recipes the generated recipe will reference:
 *       {@code outline_loop}, {@code chapter_loop},
 *       {@code aggregator_run}, plus their workers).</li>
 *   <li>The test resolves the generated recipe via
 *       {@link RecipeResolver} and spawns Marvin with it.</li>
 *   <li>Marvin's PLAN-validator enforces all the constraints
 *       Slartibartfast emitted (engine-params, promptPrefix);
 *       PLAN-LLM produces children that respect them.</li>
 *   <li>The pipeline runs through outline → chapters → aggregator
 *       and the test polls for {@code essay/final-essay.md}.</li>
 * </ol>
 *
 * <p>This is the <em>empirical</em> proof that Slartibartfast can
 * generate working recipes — not just shape-valid ones. The
 * fragility is real: the LLM may emit constraints that don't
 * exactly match the kit's sub-recipe names. Recovery loops in
 * Slartibartfast (BINDING/VALIDATING) and Marvin (PLAN-correction)
 * absorb most mismatches; if not, the test fails empirically and
 * we learn what to harden.
 *
 * <p>Cost: ~$0.05 typical (Slartibartfast ~6 calls + Marvin
 * pipeline ~20-30 calls). Latency: 5-20 minutes — slower than the
 * non-recursive tests because Marvin actually runs the pipeline.
 */
@SpringBootTest(
        classes = VanceBrainApplication.class,
        webEnvironment = SpringBootTest.WebEnvironment.DEFINED_PORT)
@ActiveProfiles("aitest")
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@Disabled("Model-limited with the aitest model (deepseek-v4-pro): the "
        + "generated recipe applies and Marvin runs, but Marvin does not "
        + "decompose into vogon/ford sub-processes, so the downstream-spawn "
        + "assertion fails — a known LLM-thoroughness dependency the test "
        + "itself notes. Recipe generation + persistence are validated green "
        + "by MarvinRecipe/ProjectArchitect/FullPipeline. Re-enable with a "
        + "stronger model. See planning/code-review-2-e2e-validation.md.")
@Tag("llm")
class SlartibartfastRecursiveLlmTest {

    private static final String TENANT = "acme";
    private static final String PROJECT = "instant-hole-slart-recursive";
    private static final String USERNAME = "wile.coyote";

    /** qa/essay kit: provides outline_loop, chapter_loop,
     *  aggregator_run, plus their workers (creative_writer, writer,
     *  lector, aggregator). The hand-authored essay-pipeline.yaml
     *  in this kit is unused — Slartibartfast generates its own. */
    private static final Path KIT_FIXTURE = Path.of(
                    "..", "kits", "essay")
            .toAbsolutePath().normalize();

    /** Wallclock cap. Slartibartfast (~1-2min) + Marvin pipeline
     *  (5-15min, with retries) — be generous. */
    private static final Duration SLART_TIMEOUT = Duration.ofMinutes(5);
    private static final Duration MARVIN_TIMEOUT = Duration.ofMinutes(20);

    @Autowired private MongoTemplate mongo;
    @Autowired private KitService kitService;
    @Autowired private SessionService sessionService;
    @Autowired private UserService userService;
    @Autowired private ThinkProcessService thinkProcessService;
    @Autowired private ThinkEngineService thinkEngineService;
    @Autowired private RecipeResolver recipeResolver;
    @Autowired private de.mhus.vance.shared.project.ProjectService projectService;

    @DynamicPropertySource
    static void mongoProperties(DynamicPropertyRegistry registry) {
        AbstractAiTest.wipeAiTestArtifacts();
        MongoFixture.start();
        registry.add("spring.mongodb.uri", MongoFixture::uri);
        registry.add("spring.mongodb.database", () -> MongoFixture.DATABASE);
    }

    @BeforeAll
    void setUp() throws Exception {
        // Ensure the target project document exists before installing
        // the kit. KitInstaller writes documents/settings/tools under
        // the projectId but does NOT create the ProjectDocument
        // itself; without one, every Eddie/Ford tool that goes through
        // EddieContext.resolveProject would fail with "project not
        // found in tenant".
        if (projectService.findByTenantAndName(TENANT, PROJECT).isEmpty()) {
            projectService.create(
                    TENANT, PROJECT, /*title*/ "Slartibartfast recursive test",
                    /*projectGroupId*/ null, /*teamIds*/ null);
        }

        Path scratch = Path.of("target", "ai-test", "essay-recursive-kit-source")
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
    void recursivePipeline_slartGeneratesRecipe_marvinRunsIt() throws Exception {
        var user = userService.findByTenantAndName(TENANT, USERNAME).orElseThrow();
        var session = sessionService.create(
                TENANT, user.getId(), PROJECT,
                "slart-recursive-test", "default", "ai-test", null);

        // ─── Phase 1: Slartibartfast generates a marvin-recipe
        Map<String, Object> slartParams = new LinkedHashMap<>();
        slartParams.put(SlartibartfastEngine.USER_DESCRIPTION_KEY,
                "Schreib mir ein kurzes Essay im Stil von Douglas Adams "
                        + "über einen depressiven Roboter, der seine "
                        + "Schrauben verloren hat.");
        slartParams.put(SlartibartfastEngine.OUTPUT_SCHEMA_TYPE_KEY,
                "marvin-recipe");
        slartParams.put(SlartibartfastEngine.PLAN_ONLY_KEY, true);

        ThinkProcessDocument slartProcess = thinkProcessService.create(
                TENANT, PROJECT, session.getSessionId(),
                "slartibartfast-recursive",
                SlartibartfastEngine.NAME, SlartibartfastEngine.VERSION,
                "Slartibartfast recursive test",
                "Generate a marvin-recipe; the test then spawns Marvin with it",
                /*parentProcessId*/ null,
                slartParams, /*recipeName*/ null,
                /*promptOverride*/ null,
                /*promptOverrideAppend*/ null,
                /*promptMode*/ null, /*dataRelayCorrectionOverride*/ null,
                /*allowedToolsOverride*/ null,
                /*connectionProfile*/ null,
                /*defaultActiveSkills*/ List.of(),
                /*allowedSkillsOverride*/ null);
        thinkEngineService.start(slartProcess);

        boolean slartDone = pollUntil(SLART_TIMEOUT, () -> {
            Document fresh = readProcess(slartProcess.getId());
            if (fresh == null) return false;
            return "CLOSED".equals(fresh.getString("status"));
        });
        assertThat(slartDone)
                .as("Slartibartfast must reach CLOSED within %s", SLART_TIMEOUT)
                .isTrue();

        Document slartFresh = readProcess(slartProcess.getId());
        @SuppressWarnings("unchecked")
        Map<String, Object> slartEp = (Map<String, Object>) slartFresh.get("engineParams");
        @SuppressWarnings("unchecked")
        Map<String, Object> slartState = (Map<String, Object>) slartEp.get(
                SlartibartfastEngine.STATE_KEY);
        printSlartibartfastSnapshot(slartState);

        assertThat(slartState.get("status"))
                .as("Slartibartfast must reach DONE")
                .isEqualTo("DONE");

        String recipePath = (String) slartState.get("persistedRecipePath");
        assertThat(recipePath).startsWith("_vance/recipes/_slart/").endsWith(".yaml");

        // recipeName = path without the "_vance/recipes/" prefix and
        // ".yaml" suffix — the cascade key RecipeLoader resolves by.
        String recipeName = recipePath
                .substring("_vance/recipes/".length(), recipePath.length() - ".yaml".length());
        System.out.println("[Recursive] Generated recipe name: " + recipeName);

        // ─── Phase 2: spawn Marvin with the generated recipe
        AppliedRecipe applied;
        try {
            applied = recipeResolver.apply(
                    TENANT, PROJECT, recipeName, /*connectionProfile*/ null,
                    /*callerParams*/ null);
        } catch (RuntimeException e) {
            throw new AssertionError(
                    "Generated recipe '" + recipeName
                            + "' couldn't be resolved by RecipeResolver: "
                            + e.getMessage(), e);
        }

        ThinkEngine engine = thinkEngineService.resolve(applied.engine())
                .orElseThrow(() -> new AssertionError(
                        "RecipeResolver returned applied.engine='"
                                + applied.engine() + "' which has no registered ThinkEngine"));
        assertThat(engine.name())
                .as("Generated recipe must declare engine: marvin")
                .isEqualTo("marvin");

        ThinkProcessDocument marvinProcess = thinkProcessService.create(
                TENANT, PROJECT, session.getSessionId(),
                "marvin-from-slart-recipe",
                engine.name(), engine.version(),
                "Marvin running Slartibartfast-generated recipe",
                slartParams.get(SlartibartfastEngine.USER_DESCRIPTION_KEY)
                        .toString(),
                /*parentProcessId*/ null,
                applied.params(), applied.name(),
                applied.promptOverride(),
                applied.promptOverrideAppend(),
                applied.promptMode(), applied.dataRelayCorrection(),
                applied.effectiveAllowedTools(),
                applied.connectionProfile(),
                applied.defaultActiveSkills(),
                applied.allowedSkills() == null
                        ? null : Set.copyOf(applied.allowedSkills()));
        thinkEngineService.start(marvinProcess);

        // ─── Phase 3: wait for the pipeline output
        long deadline = System.nanoTime() + MARVIN_TIMEOUT.toNanos();
        String terminationReason = null;
        while (System.nanoTime() < deadline) {
            Document finalEssay = findOne("documents",
                    Filters.and(
                            Filters.eq("tenantId", TENANT),
                            Filters.eq("projectId", PROJECT),
                            Filters.eq("path", "essay/final-essay.md")));
            if (finalEssay != null) {
                terminationReason = "essay/final-essay.md created";
                break;
            }
            // Or Marvin reached terminal close.
            Document marvinFresh = readProcess(marvinProcess.getId());
            if (marvinFresh != null
                    && "CLOSED".equals(marvinFresh.getString("status"))) {
                terminationReason = "Marvin process CLOSED";
                break;
            }
            Thread.sleep(2_000);
        }
        if (terminationReason == null) {
            terminationReason = "TIMEOUT after " + MARVIN_TIMEOUT;
        }
        System.out.println("[Recursive] termination: " + terminationReason);

        printPipelineSnapshot(marvinProcess.getId());

        // ─── Loose final assertion: at least the structural
        //     integration worked. Marvin spawned, ran, produced
        //     SOMETHING. Empirical detail (chapters etc.) is
        //     printed but not asserted — it depends on LLM
        //     correctness across many phases and the Slartibartfast-
        //     generated constraints' fitness.
        long anyVogonOrFord = mongo.getCollection("think_processes")
                .countDocuments(Filters.and(
                        Filters.eq("tenantId", TENANT),
                        Filters.eq("projectId", PROJECT),
                        Filters.in("thinkEngine", "vogon", "ford")));
        assertThat(anyVogonOrFord)
                .as("Marvin must have spawned at least one downstream "
                        + "(vogon or ford) sub-process — proof that the "
                        + "PLAN ran and the constraints didn't lock it out")
                .isGreaterThan(0);

        // Anti "grün aber leer": Slart must have actually executed (and
        // for terminal status, left outcome-appropriate evidence). The
        // recursive-test specifically must produce a recipe so Marvin
        // could even start, so this guards against that contract.
        SlartibartfastAssertions.assertEngineExecuted(slartState);
        if (java.util.List.of("DONE", "FAILED", "ESCALATED", "STOPPED")
                .contains(slartState.get("status"))) {
            SlartibartfastAssertions.assertOutcomeEvidence(slartState);
        }

        exportResults(slartState, marvinProcess.getId(), terminationReason);
    }

    @SuppressWarnings("unchecked")
    private void exportResults(
            Map<String, Object> slartState,
            String marvinId,
            String terminationReason) {
        StringBuilder summary = new StringBuilder();
        summary.append("Test:        SlartibartfastRecursiveLlmTest\n");
        summary.append("Tenant:      ").append(TENANT).append('\n');
        summary.append("Project:     ").append(PROJECT).append('\n');
        summary.append("Termination: ").append(terminationReason).append('\n');
        summary.append("Slart status:    ").append(slartState.get("status")).append('\n');
        summary.append("Slart runId:     ").append(slartState.get("runId")).append('\n');
        summary.append("Recipe path:     ").append(slartState.get("persistedRecipePath")).append('\n');
        Map<String, Object> recipe =
                (Map<String, Object>) slartState.get("proposedRecipe");
        if (recipe != null) {
            summary.append("Recipe name:     ").append(recipe.get("name")).append('\n');
            summary.append("Recipe conf.:    ").append(recipe.get("confidence")).append('\n');
        }
        long subProcesses = mongo.getCollection("think_processes")
                .countDocuments(Filters.eq("parentProcessId", marvinId));
        summary.append("Marvin children: ").append(subProcesses).append('\n');
        summary.append('\n');
        summary.append("── Documents under essay/ ──\n");
        for (Document d : mongo.getCollection("documents")
                .find(Filters.and(
                        Filters.eq("tenantId", TENANT),
                        Filters.eq("projectId", PROJECT),
                        Filters.regex("path", "^essay/")))) {
            summary.append("  ").append(d.getString("path"))
                    .append("  size=").append(d.getLong("size")).append('\n');
        }
        summary.append('\n');
        summary.append("── Inbox items (tenant=").append(TENANT).append(") ──\n");
        for (Document item : mongo.getCollection(MaximegalonDocument.COLLECTION)
                .find(Filters.eq("tenantId", TENANT))) {
            summary.append("  type=").append(item.getString("type"))
                    .append(" status=").append(item.getString("status"))
                    .append(" title=").append(item.getString("title")).append('\n');
        }

        Map<String, String> extras = new java.util.LinkedHashMap<>();
        if (recipe != null && recipe.get("yaml") instanceof String yaml) {
            extras.put("_recipe.yaml", yaml);
        }
        EssayResultExporter.export(
                "SlartibartfastRecursiveLlmTest",
                mongo,
                TENANT, PROJECT,
                summary.toString(),
                extras);
    }

    // ──────────────────── snapshot + helpers ────────────────────

    private Document readProcess(String id) {
        return mongo.getCollection("think_processes")
                .find(Filters.eq("_id", new org.bson.types.ObjectId(id)))
                .first();
    }

    private Document findOne(String coll, org.bson.conversions.Bson filter) {
        return mongo.getCollection(coll).find(filter).first();
    }

    private void printSlartibartfastSnapshot(Map<String, Object> state) {
        System.out.println("\n────── Slartibartfast result ──────");
        System.out.println("status:          " + state.get("status"));
        System.out.println("runId:           " + state.get("runId"));
        System.out.println("recipePath:      " + state.get("persistedRecipePath"));
        @SuppressWarnings("unchecked")
        Map<String, Object> recipe =
                (Map<String, Object>) state.get("proposedRecipe");
        if (recipe != null) {
            System.out.println("recipe.name:     " + recipe.get("name"));
            System.out.println("recipe.confidence: " + recipe.get("confidence"));
            String yaml = (String) recipe.get("yaml");
            if (yaml != null) {
                System.out.println("\n── Generated recipe YAML ──");
                int show = Math.min(yaml.length(), 1500);
                for (String line : yaml.substring(0, show).split("\n")) {
                    System.out.println("  " + line);
                }
                if (yaml.length() > show) {
                    System.out.println("  ...[truncated " + (yaml.length() - show) + " chars]");
                }
            }
        }
        System.out.println();
    }

    private void printPipelineSnapshot(String marvinId) {
        System.out.println("\n────── Marvin pipeline state ──────");
        Document marvin = readProcess(marvinId);
        if (marvin != null) {
            System.out.println("marvin.status:    " + marvin.getString("status"));
            System.out.println("marvin.engine:    " + marvin.getString("thinkEngine"));
        }

        long subProcesses = mongo.getCollection("think_processes")
                .countDocuments(Filters.eq("parentProcessId", marvinId));
        System.out.println("sub-processes spawned by Marvin: " + subProcesses);

        // Document inventory under essay/
        System.out.println("\n── Documents under essay/ ──");
        for (Document d : mongo.getCollection("documents")
                .find(Filters.and(
                        Filters.eq("tenantId", TENANT),
                        Filters.eq("projectId", PROJECT),
                        Filters.regex("path", "^essay/")))) {
            System.out.println("  " + d.getString("path")
                    + "  size=" + d.getLong("size"));
        }

        // Inbox notifications (aggregator's final FEEDBACK)
        System.out.println("\n── Inbox items (tenant=" + TENANT + ") ──");
        for (Document item : mongo.getCollection(MaximegalonDocument.COLLECTION)
                .find(Filters.eq("tenantId", TENANT))) {
            System.out.println("  type=" + item.getString("type")
                    + " status=" + item.getString("status")
                    + " title=" + abbrev(item.getString("title"), 70));
        }
        System.out.println();
    }

    private static String abbrev(String s, int max) {
        if (s == null) return "";
        return s.length() <= max ? s : s.substring(0, max - 3) + "...";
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
