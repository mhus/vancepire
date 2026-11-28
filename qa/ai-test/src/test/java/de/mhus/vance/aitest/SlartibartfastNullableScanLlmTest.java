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
import java.nio.file.Path;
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

/**
 * Use-case probe #1 — VOGON_STRATEGY in a domain that the loaded
 * kit does NOT have any evidence for. The kit (essay-slart) carries
 * style/structure/output manuals tuned for an essay pipeline; the
 * user goal is a code-analysis task. We expect Slartibartfast to
 * either:
 *
 * <ul>
 *   <li>Recognise the lack of evidence and produce a high-speculative
 *       decomposition (BINDING gate may reject it — that IS the
 *       observation we want);</li>
 *   <li>Or fall back to a generic Vogon strategy without citing
 *       irrelevant essay claims as evidence.</li>
 * </ul>
 *
 * <p>This test is empirical — it does not assert a specific output.
 * It exports the run to {@code qa/results/SlartibartfastNullableScanLlmTest/<ts>/}
 * so a human can inspect what Slart actually did with a domain-
 * mismatched kit. Failure modes spotted here feed into the
 * auto-correction work.
 */
@SpringBootTest(
        classes = VanceBrainApplication.class,
        webEnvironment = SpringBootTest.WebEnvironment.DEFINED_PORT)
@ActiveProfiles("aitest")
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@Tag("llm")
class SlartibartfastNullableScanLlmTest {

    private static final String TENANT = "acme";
    private static final String PROJECT = "instant-hole-slart-nullable";
    private static final String USERNAME = "wile.coyote";

    /** Same essay-slart kit — we are deliberately running with the
     *  wrong manuals to see how Slart handles domain mismatch. */
    private static final Path KIT_FIXTURE = Path.of(
                    "..", "kits", "essay-slart")
            .toAbsolutePath().normalize();

    private static final Duration RUN_TIMEOUT = Duration.ofMinutes(8);

    @Autowired private MongoTemplate mongo;
    @Autowired private KitService kitService;
    @Autowired private SessionService sessionService;
    @Autowired private UserService userService;
    @Autowired private ThinkProcessService thinkProcessService;
    @Autowired private ThinkEngineService thinkEngineService;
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
        if (projectService.findByTenantAndName(TENANT, PROJECT).isEmpty()) {
            projectService.create(
                    TENANT, PROJECT, "Slartibartfast nullable-scan probe",
                    null, null);
        }

        Path scratch = Path.of("target", "ai-test", "essay-slart-nullable-kit-source")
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
    void slartHandlesDomainMismatchedKit() throws Exception {
        var user = userService.findByTenantAndName(TENANT, USERNAME).orElseThrow();
        var session = sessionService.create(
                TENANT, user.getId(), PROJECT,
                "slart-nullable-scan", "default", "ai-test", null);

        Map<String, Object> engineParams = new LinkedHashMap<>();
        engineParams.put(SlartibartfastEngine.USER_DESCRIPTION_KEY,
                "Analysiere die Vance-Codebase und finde Java-Felder die "
                        + "potenziell null sein können aber nicht mit "
                        + "@Nullable annotiert sind. Erstelle einen "
                        + "Bericht mit Pfad, Klasse, Feldname und einer "
                        + "kurzen Begründung pro Treffer.");
        engineParams.put(SlartibartfastEngine.OUTPUT_SCHEMA_TYPE_KEY,
                "vogon-strategy");
        engineParams.put(SlartibartfastEngine.PLAN_ONLY_KEY, true);

        ThinkProcessDocument process = thinkProcessService.create(
                TENANT, PROJECT, session.getSessionId(),
                "slartibartfast-nullable-scan",
                SlartibartfastEngine.NAME, SlartibartfastEngine.VERSION,
                "Slartibartfast nullable-scan probe",
                "Domain mismatch: code analysis goal vs. essay manuals.",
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
                .as("Slartibartfast must reach a terminal status within %s",
                        RUN_TIMEOUT)
                .isTrue();

        Document fresh = readProcess(process.getId());
        @SuppressWarnings("unchecked")
        Map<String, Object> ep = (Map<String, Object>) fresh.get("engineParams");
        @SuppressWarnings("unchecked")
        Map<String, Object> state = (Map<String, Object>) ep.get(
                SlartibartfastEngine.STATE_KEY);

        // No assertion on success — this test exports the snapshot
        // and reports what happened, regardless of DONE/FAILED/ESCALATED.
        System.out.println("\n[NullableScan] Slart status: " + state.get("status"));
        System.out.println("[NullableScan] failureReason:  " + state.get("failureReason"));
        System.out.println("[NullableScan] runId:          " + state.get("runId"));
        System.out.println("[NullableScan] persistedRecipePath: "
                + state.get("persistedRecipePath"));

        exportResults(state);

        // Loose check: Slart at least left a coherent state object
        // — proving the run executed end-to-end, even if it bailed
        // at some phase.
        assertThat(state).containsKey("status");
        assertThat(state.get("status"))
                .isIn("DONE", "FAILED", "ESCALATED", "STOPPED");

        // Anti "grün aber leer": the run must have actually executed
        // phases AND left outcome-appropriate evidence. DONE without a
        // recipe / FAILED without a reason / empty iterations would
        // sneak past the status-only check.
        SlartibartfastAssertions.assertSubstantiveRun(state);
    }

    @SuppressWarnings("unchecked")
    private void exportResults(Map<String, Object> state) {
        StringBuilder summary = new StringBuilder();
        summary.append("Test:        SlartibartfastNullableScanLlmTest\n");
        summary.append("Tenant:      ").append(TENANT).append('\n');
        summary.append("Project:     ").append(PROJECT).append('\n');
        summary.append("Slart status:    ").append(state.get("status")).append('\n');
        summary.append("Slart runId:     ").append(state.get("runId")).append('\n');
        summary.append("failureReason:   ").append(state.get("failureReason")).append('\n');
        summary.append("Recipe path:     ").append(state.get("persistedRecipePath")).append('\n');
        Map<String, Object> recipe =
                (Map<String, Object>) state.get("proposedRecipe");
        if (recipe != null) {
            summary.append("Recipe name:     ").append(recipe.get("name")).append('\n');
            summary.append("Recipe conf.:    ").append(recipe.get("confidence")).append('\n');
        }
        summary.append('\n');

        // Phase iteration log — shows where Slart bounced, where it
        // succeeded, where it failed.
        summary.append("── Phase iterations ──\n");
        Object iters = state.get("iterations");
        if (iters instanceof List<?> list) {
            for (Object it : list) {
                if (it instanceof Map<?, ?> m) {
                    summary.append(String.format("  [%s] %-12s  %-20s  %s%n",
                            m.get("outcome"),
                            m.get("phase"),
                            m.get("triggeredBy"),
                            m.get("outputSummary")));
                }
            }
        }
        summary.append('\n');

        // Validation report (last) — what the validator complained
        // about, if any.
        summary.append("── Validation report (last) ──\n");
        Object report = state.get("validationReport");
        if (report instanceof List<?> list) {
            for (Object check : list) {
                if (check instanceof Map<?, ?> m) {
                    summary.append(String.format("  [%s] %-40s  %s%n",
                            Boolean.TRUE.equals(m.get("passed")) ? "OK " : "BAD",
                            m.get("rule"),
                            m.get("message")));
                }
            }
        }

        Map<String, String> extras = new java.util.LinkedHashMap<>();
        if (recipe != null && recipe.get("yaml") instanceof String yaml) {
            extras.put("_recipe.yaml", yaml);
        }
        EssayResultExporter.export(
                "SlartibartfastNullableScanLlmTest",
                mongo,
                TENANT, PROJECT,
                summary.toString(),
                extras);
    }

    // ──────────────────── helpers ────────────────────

    private Document readProcess(String id) {
        return mongo.getCollection("think_processes")
                .find(Filters.eq("_id", new org.bson.types.ObjectId(id)))
                .first();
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

    private static void copyTree(Path src, Path dst) throws java.io.IOException {
        if (java.nio.file.Files.exists(dst)) {
            try (java.util.stream.Stream<Path> walk = java.nio.file.Files.walk(dst)) {
                walk.sorted(java.util.Comparator.reverseOrder())
                        .forEach(p -> {
                            try { java.nio.file.Files.delete(p); }
                            catch (java.io.IOException e) { throw new RuntimeException(e); }
                        });
            }
        }
        java.nio.file.Files.createDirectories(dst);
        try (java.util.stream.Stream<Path> walk = java.nio.file.Files.walk(src)) {
            walk.forEach(p -> {
                try {
                    Path rel = src.relativize(p);
                    Path target = dst.resolve(rel);
                    if (java.nio.file.Files.isDirectory(p)) {
                        java.nio.file.Files.createDirectories(target);
                    } else {
                        java.nio.file.Files.createDirectories(target.getParent());
                        java.nio.file.Files.copy(p, target,
                                java.nio.file.StandardCopyOption.REPLACE_EXISTING);
                    }
                } catch (java.io.IOException e) {
                    throw new RuntimeException(e);
                }
            });
        }
    }
}
