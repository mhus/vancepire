package de.mhus.vance.aitest;

import static org.assertj.core.api.Assertions.assertThat;

import com.mongodb.client.model.Filters;
import de.mhus.vance.api.kit.KitImportMode;
import de.mhus.vance.api.kit.KitImportRequestDto;
import de.mhus.vance.api.kit.KitInheritDto;
import de.mhus.vance.brain.VanceBrainApplication;
import de.mhus.vance.brain.kit.KitService;
import de.mhus.vance.brain.slartibartfast.SlartibartfastEngine;
import de.mhus.vance.brain.thinkengine.ThinkEngineService;
import de.mhus.vance.shared.magrathea.MagratheaWorkflowLoader;
import de.mhus.vance.shared.session.SessionService;
import de.mhus.vance.shared.settings.SettingWriteOrigin;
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
import java.util.Set;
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
 * End-to-end test of the full Slartibartfast pipeline against the
 * real LLM provider — every phase from FRAMING through PERSISTING
 * runs with actual model calls, and the final recipe document is
 * verified on disk + parseable by Vogon's resolver.
 *
 * <p>Asserts the productive output:
 * <ul>
 *   <li>the persisted plan document exists and
 *       has {@code engine: vogon} + an embedded
 *       a plan body that MagratheaWorkflowLoader
 *       accepts;</li>
 *   <li>{@code recipes/_slart/<runId>/audit.json} exists and
 *       contains the full ArchitectState dump;</li>
 *   <li>TerminationRationale is populated with non-empty coverage
 *       and a sane evidenceCoverage / iterationCount /
 *       finalConfidence;</li>
 *   <li>No phase iteration is FAILED (REQUESTED_RECOVERY entries
 *       are allowed — they show recovery loops actually exercised
 *       the validators).</li>
 * </ul>
 *
 * <p>Cost: ~6 LLM calls (FRAMING + 3×CLASSIFYING + DECOMPOSING +
 * PROPOSING; possibly more with retries / recoveries) ≈ $0.01 on
 * Gemini Flash. Latency: 30-90s typical.
 */
@SpringBootTest(classes = VanceBrainApplication.class, webEnvironment = SpringBootTest.WebEnvironment.DEFINED_PORT)
@ActiveProfiles("aitest")
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@Tag("llm")
class SlartibartfastFullPipelineLlmTest {

    private static final String TENANT = "acme";
    private static final String PROJECT = "instant-hole-slart-full";
    private static final String USERNAME = "wile.coyote";

    private static final Path KIT_FIXTURE = Path.of("..", "kits", "essay-slart")
            .toAbsolutePath()
            .normalize();

    /** Wallclock cap for the full pipeline. With recovery loops the
     *  call count can multiply; allow ample headroom. */
    private static final Duration RUN_TIMEOUT = Duration.ofMinutes(5);

    @Autowired
    private MongoTemplate mongo;

    @Autowired
    private KitService kitService;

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
    private de.mhus.vance.shared.document.DocumentService documentService;

    /** Read a document's content via the DocumentService (content lives
     *  in the storage blob; the raw Mongo row's inlineText is null for
     *  compressed docs). Returns null if the doc is absent. */
    private @org.jspecify.annotations.Nullable String readDocContent(String projectId, String path) {
        return documentService
                .findByPath(TENANT, projectId, path)
                .map(documentService::readContent)
                .orElse(null);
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
        assertThat(Files.isDirectory(KIT_FIXTURE))
                .as("essay-slart kit must exist at %s", KIT_FIXTURE)
                .isTrue();

        if (projectService.findByTenantAndName(TENANT, PROJECT).isEmpty()) {
            projectService.create(TENANT, PROJECT, "Slartibartfast full-pipeline test", null, null);
        }

        Path scratch = Path.of("target", "ai-test", "essay-slart-full-kit-source")
                .toAbsolutePath()
                .normalize();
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
    void fullPipelineProducesValidVogonRecipeOnDisk() throws Exception {
        var user = userService.findByTenantAndName(TENANT, USERNAME).orElseThrow();
        var session = sessionService.create(
                TENANT, user.getId(), PROJECT, "slart-full-pipeline-test", "default", "ai-test", null);

        Map<String, Object> engineParams = new LinkedHashMap<>();
        engineParams.put(
                SlartibartfastEngine.USER_DESCRIPTION_KEY,
                "Schreib mir ein kurzes Essay im Stil von Douglas Adams "
                        + "über einen depressiven Roboter, der seine "
                        + "Schrauben verloren hat.");
        // M4.2 supports VOGON_STRATEGY; MARVIN_RECIPE comes in M5.
        engineParams.put(SlartibartfastEngine.OUTPUT_SCHEMA_TYPE_KEY, "vogon-strategy");
        engineParams.put(SlartibartfastEngine.PLAN_ONLY_KEY, true);

        ThinkProcessDocument process = thinkProcessService.create(
                TENANT,
                PROJECT,
                session.getSessionId(),
                "slartibartfast-full-pipeline",
                SlartibartfastEngine.NAME,
                SlartibartfastEngine.VERSION,
                "Slartibartfast full-pipeline test",
                "Frame, confirm, gather, classify, decompose, bind, "
                        + "propose, validate, persist — full chain "
                        + "against essay-slart kit",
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
                .as("Slartibartfast must reach a terminal status within %s", RUN_TIMEOUT)
                .isTrue();

        Document fresh = readProcess(process.getId());
        @SuppressWarnings("unchecked")
        Map<String, Object> ep = (Map<String, Object>) fresh.get("engineParams");
        @SuppressWarnings("unchecked")
        Map<String, Object> state = (Map<String, Object>) ep.get(SlartibartfastEngine.STATE_KEY);
        printSnapshot(state);

        assertThat(state.get("status"))
                .as("full pipeline must reach DONE; if FAILED, see "
                        + "failureReason; if ESCALATED, see last "
                        + "validationReport")
                .isEqualTo("DONE");

        // ─── Plan document landed on disk
        String recipePath = (String) state.get("persistedRecipePath");
        assertThat(recipePath)
                .as("PERSISTING must have written the plan to " + "_vance/workflows/<name>.yaml")
                .startsWith("_vance/workflows/")
                .endsWith(".yaml");

        Document recipeDoc = findOne(
                "documents",
                Filters.and(
                        Filters.eq("tenantId", TENANT),
                        Filters.eq("projectId", PROJECT),
                        Filters.eq("path", recipePath)));
        assertThat(recipeDoc).as("recipe document at %s must exist", recipePath).isNotNull();
        // Content lives in the storage blob (inlineText null for
        // compressed docs) — read via the DocumentService helper.
        String recipeYaml = readDocContent(PROJECT, recipePath);
        assertThat(recipeYaml).as("recipe document must have content").isNotBlank();

        // ─── Recipe yaml is structurally valid
        Object loaded = new Yaml().load(recipeYaml);
        assertThat(loaded).as("recipe yaml top-level must be a mapping").isInstanceOf(Map.class);
        @SuppressWarnings("unchecked")
        Map<String, Object> recipeMap = (Map<String, Object>) loaded;
        // The artefact is a plan document, not a recipe: one plan
        // grammar, parsed by the one plan parser.
        var plan = MagratheaWorkflowLoader.parseYaml("slart-plan", recipeYaml);
        assertThat(plan.states()).isNotEmpty();
        assertThat(plan.states()).containsKey(plan.startState());

        // ─── audit.json sidecar
        String runId = (String) state.get("runId");
        // The audit sits next to the plan (_vance/workflows/<name>.audit.json);
        // the state remembers where, so the test does not hard-code the layout.
        String auditPath = (String) state.get("auditPath");
        assertThat(auditPath)
                .as("the state must record where PERSISTING wrote the audit")
                .isNotBlank();
        Document auditDoc = findOne(
                "documents",
                Filters.and(
                        Filters.eq("tenantId", TENANT),
                        Filters.eq("projectId", PROJECT),
                        Filters.eq("path", auditPath)));
        assertThat(auditDoc)
                .as("audit.json sidecar at %s must exist", auditPath)
                .isNotNull();
        // The audit.json may be inline-text or storage-backed
        // depending on size. Either way, size must be substantial
        // (the full state dump is at minimum a few kB).
        assertThat(auditDoc.getLong("size"))
                .as("audit.json must contain the full state dump (≥ 1kB)")
                .isGreaterThanOrEqualTo(1000L);
        // If inline, content must look like the JSON state dump.
        // If storage-backed, inlineText is null — that's fine, the
        // size + path are sufficient evidence the dump landed.
        String inlineText = auditDoc.getString("inlineText");
        if (inlineText != null) {
            assertThat(inlineText).contains("\"runId\"").contains(runId).contains("\"subgoals\"");
        }

        // ─── TerminationRationale shape
        @SuppressWarnings("unchecked")
        Map<String, Object> tr = (Map<String, Object>) state.get("terminationRationale");
        assertThat(tr).as("PERSISTING must have populated terminationRationale").isNotNull();
        @SuppressWarnings("unchecked")
        List<String> statedSatisfied = (List<String>) tr.get("statedCriteriaSatisfied");
        assertThat(statedSatisfied)
                .as("at least one stated criterion must be addressed")
                .isNotEmpty();
        Number coverage = (Number) tr.get("evidenceCoverage");
        assertThat(coverage.doubleValue())
                .as("evidenceCoverage = 1.0 - speculativeRatio; must be > " + "1 - maxSpeculativeRatio = 0.7")
                .isGreaterThanOrEqualTo(0.7);
        assertThat(((Number) tr.get("finalConfidence")).doubleValue()).isBetween(0.0, 1.0);

        // ─── Subgoal shape: every subgoal evidence-tied or speculative
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> subgoals = (List<Map<String, Object>>) state.get("subgoals");
        assertThat(subgoals).isNotEmpty();
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> claimsList = (List<Map<String, Object>>) state.get("evidenceClaims");
        Set<String> claimIds =
                claimsList.stream().map(c -> (String) c.get("id")).collect(java.util.stream.Collectors.toSet());
        assertThat(subgoals).allSatisfy(sg -> {
            @SuppressWarnings("unchecked")
            List<String> evidenceRefs = (List<String>) sg.get("evidenceRefs");
            Boolean speculative = (Boolean) sg.get("speculative");
            if (Boolean.TRUE.equals(speculative)) {
                assertThat(sg.get("speculationRationale"))
                        .as("speculative subgoal '%s' needs rationale", sg.get("id"))
                        .isInstanceOf(String.class);
            } else {
                assertThat(evidenceRefs)
                        .as("non-speculative subgoal '%s' needs evidenceRefs", sg.get("id"))
                        .isNotEmpty();
                evidenceRefs.forEach(ref -> assertThat(claimIds)
                        .as("evidenceRef '%s' on subgoal '%s' must resolve", ref, sg.get("id"))
                        .contains(ref));
            }
        });

        // ─── No FAILED iteration; recovery events allowed
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> iterations = (List<Map<String, Object>>) state.get("iterations");
        assertThat(iterations).extracting(it -> (String) it.get("outcome")).doesNotContain("FAILED");

        // Every productive phase must show at least one PASSED
        // iteration in the audit.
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
                            .as("phase %s must have at least one PASSED iteration", phase)
                            .isEqualTo("PASSED"));
        }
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

    private void printSnapshot(Map<String, Object> state) {
        System.out.println("\n════════════════════════════════════════════════════════════");
        System.out.println("[SlartibartfastFullPipelineLlmTest] architectState snapshot");
        System.out.println("════════════════════════════════════════════════════════════");
        System.out.println("status:          " + state.get("status"));
        System.out.println("runId:           " + state.get("runId"));
        System.out.println("recipePath:      " + state.get("persistedRecipePath"));
        System.out.println("recoveryCount:   " + state.get("recoveryCount"));

        @SuppressWarnings("unchecked")
        Map<String, Object> tr = (Map<String, Object>) state.get("terminationRationale");
        if (tr != null) {
            System.out.println("\n── TerminationRationale ──");
            System.out.println("evidenceCoverage:   " + tr.get("evidenceCoverage"));
            System.out.println("finalConfidence:    " + tr.get("finalConfidence"));
            System.out.println("iterationCount:     " + tr.get("iterationCount"));
            System.out.println("recoveryEvents:     " + tr.get("recoveryEvents"));
            System.out.println("statedSatisfied:    " + tr.get("statedCriteriaSatisfied"));
            System.out.println("assumedTaken:       " + tr.get("assumedCriteriaTakenForGranted"));
            System.out.println("passedChecks:       " + tr.get("passedChecks"));
        }

        @SuppressWarnings("unchecked")
        List<Map<String, Object>> subgoals = (List<Map<String, Object>>) state.get("subgoals");
        System.out.println("\n── Subgoals (" + (subgoals == null ? 0 : subgoals.size()) + ") ──");
        if (subgoals != null) {
            for (Map<String, Object> sg : subgoals) {
                Boolean spec = (Boolean) sg.get("speculative");
                System.out.println("  " + sg.get("id")
                        + (Boolean.TRUE.equals(spec) ? " [SPECULATIVE]" : "")
                        + " evidenceRefs=" + sg.get("evidenceRefs")
                        + " criterionRefs=" + sg.get("criterionRefs"));
                System.out.println("    " + abbrev((String) sg.get("goal"), 100));
            }
        }

        @SuppressWarnings("unchecked")
        Map<String, Object> recipe = (Map<String, Object>) state.get("proposedRecipe");
        if (recipe != null) {
            System.out.println("\n── proposedRecipe ──");
            System.out.println("name:        " + recipe.get("name"));
            System.out.println("confidence:  " + recipe.get("confidence"));
            String yaml = (String) recipe.get("yaml");
            System.out.println("yaml (" + (yaml == null ? 0 : yaml.length()) + " chars):");
            if (yaml != null) {
                String preview = yaml.length() > 800 ? yaml.substring(0, 800) + "\n    ...[truncated]" : yaml;
                for (String line : preview.split("\n")) {
                    System.out.println("    " + line);
                }
            }
            @SuppressWarnings("unchecked")
            Map<String, Object> just = (Map<String, Object>) recipe.get("justifications");
            System.out.println("justifications: " + (just == null ? "{}" : just));
        }

        @SuppressWarnings("unchecked")
        List<Map<String, Object>> iterations = (List<Map<String, Object>>) state.get("iterations");
        System.out.println("\n── Iterations (" + (iterations == null ? 0 : iterations.size()) + ") ──");
        if (iterations != null) {
            for (Map<String, Object> it : iterations) {
                System.out.println("  " + it.get("phase") + " #"
                        + it.get("iteration") + " (" + it.get("outcome")
                        + ", " + it.get("triggeredBy") + "): "
                        + it.get("outputSummary"));
            }
        }

        @SuppressWarnings("unchecked")
        List<Map<String, Object>> calls = (List<Map<String, Object>>) state.get("llmCallRecords");
        System.out.println("\n── LLM calls (" + (calls == null ? 0 : calls.size()) + ") ──");
        if (calls != null) {
            for (Map<String, Object> c : calls) {
                System.out.println("  " + c.get("id") + " phase="
                        + c.get("phase") + " iter=" + c.get("iteration")
                        + " ms=" + c.get("durationMs"));
            }
        }
        System.out.println("════════════════════════════════════════════════════════════\n");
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
                walk.sorted(java.util.Comparator.reverseOrder()).forEach(p -> {
                    try {
                        Files.delete(p);
                    } catch (IOException e) {
                        throw new RuntimeException(e);
                    }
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
