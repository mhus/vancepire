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
import de.mhus.vance.shared.inbox.MaximegalonDocument;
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
 * Use-case probe #3 — extremely under-specified user goal. Tests
 * whether Slartibartfast's CONFIRMING phase recognises that the
 * spec is too thin to commit to a recipe shape, and either:
 *
 * <ul>
 *   <li>posts an inbox question via the configurable
 *       {@code confirmationMode} dialog (when the inferred-criterion
 *       confidences end up below the threshold), or</li>
 *   <li>falls back to a high-speculative decomposition that BINDING
 *       rejects, escalating cleanly.</li>
 * </ul>
 *
 * <p>Empirical only — exports run snapshot to
 * {@code qa/results/SlartibartfastAmbiguousGoalLlmTest/<ts>/}.
 */
@SpringBootTest(
        classes = VanceBrainApplication.class,
        webEnvironment = SpringBootTest.WebEnvironment.DEFINED_PORT)
@ActiveProfiles("aitest")
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@Tag("llm")
class SlartibartfastAmbiguousGoalLlmTest {

    private static final String TENANT = "acme";
    private static final String PROJECT = "instant-hole-slart-ambiguous";
    private static final String USERNAME = "wile.coyote";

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
                    TENANT, PROJECT, "Slartibartfast ambiguous-goal probe",
                    null, null);
        }

        Path scratch = Path.of("target", "ai-test", "essay-slart-ambiguous-kit-source")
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
    void slartHandlesUnderSpecifiedGoal() throws Exception {
        var user = userService.findByTenantAndName(TENANT, USERNAME).orElseThrow();
        var session = sessionService.create(
                TENANT, user.getId(), PROJECT,
                "slart-ambiguous", "default", "ai-test", null);

        Map<String, Object> engineParams = new LinkedHashMap<>();
        engineParams.put(SlartibartfastEngine.USER_DESCRIPTION_KEY,
                "Mach mir was Schönes mit den Notizen aus dem Project.");
        engineParams.put(SlartibartfastEngine.OUTPUT_SCHEMA_TYPE_KEY,
                "marvin-recipe");
        engineParams.put(SlartibartfastEngine.PLAN_ONLY_KEY, true);

        ThinkProcessDocument process = thinkProcessService.create(
                TENANT, PROJECT, session.getSessionId(),
                "slartibartfast-ambiguous",
                SlartibartfastEngine.NAME, SlartibartfastEngine.VERSION,
                "Slartibartfast ambiguous-goal probe",
                "Empirical: how does Slart handle an extremely under-specified user goal?",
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
            String status = fresh.getString("status");
            return "CLOSED".equals(status) || "BLOCKED".equals(status);
        });
        assertThat(done)
                .as("Slartibartfast must reach a terminal/blocked status within %s",
                        RUN_TIMEOUT)
                .isTrue();

        Document fresh = readProcess(process.getId());
        @SuppressWarnings("unchecked")
        Map<String, Object> ep = (Map<String, Object>) fresh.get("engineParams");
        @SuppressWarnings("unchecked")
        Map<String, Object> state = (Map<String, Object>) ep.get(
                SlartibartfastEngine.STATE_KEY);

        System.out.println("\n[Ambiguous] Slart status: " + state.get("status"));
        System.out.println("[Ambiguous] failureReason:  " + state.get("failureReason"));
        System.out.println("[Ambiguous] runId:          " + state.get("runId"));
        System.out.println("[Ambiguous] persistedRecipePath: "
                + state.get("persistedRecipePath"));
        System.out.println("[Ambiguous] pendingInboxKind:    " + state.get("pendingInboxKind"));
        System.out.println("[Ambiguous] pendingInboxItemId:  " + state.get("pendingInboxItemId"));

        exportResults(state);

        assertThat(state).containsKey("status");
        assertThat(state.get("status"))
                .isIn("DONE", "FAILED", "ESCALATED", "STOPPED",
                        "FRAMING", "CONFIRMING", "GATHERING",
                        "CLASSIFYING", "DECOMPOSING", "BINDING",
                        "PROPOSING", "VALIDATING", "PERSISTING");

        // Anti "grün aber leer": at minimum the engine must have
        // executed phases (iterations + LLM calls present). The
        // outcome-evidence check only applies on a terminal status —
        // pausing mid-phase for user input is a valid empirical
        // outcome of this UC2 test (CONFIRMING + pendingInboxKind).
        SlartibartfastAssertions.assertEngineExecuted(state);
        if (List.of("DONE", "FAILED", "ESCALATED", "STOPPED")
                .contains(state.get("status"))) {
            SlartibartfastAssertions.assertOutcomeEvidence(state);
        }
    }

    @SuppressWarnings("unchecked")
    private void exportResults(Map<String, Object> state) {
        StringBuilder summary = new StringBuilder();
        summary.append("Test:        SlartibartfastAmbiguousGoalLlmTest\n");
        summary.append("Tenant:      ").append(TENANT).append('\n');
        summary.append("Project:     ").append(PROJECT).append('\n');
        summary.append("Slart status:    ").append(state.get("status")).append('\n');
        summary.append("Slart runId:     ").append(state.get("runId")).append('\n');
        summary.append("failureReason:   ").append(state.get("failureReason")).append('\n');
        summary.append("Recipe path:     ").append(state.get("persistedRecipePath")).append('\n');
        summary.append("pendingInboxKind:    ").append(state.get("pendingInboxKind")).append('\n');
        summary.append("pendingInboxItemId:  ").append(state.get("pendingInboxItemId")).append('\n');

        Map<String, Object> goal = (Map<String, Object>) state.get("goal");
        if (goal != null) {
            summary.append('\n').append("── Framed Goal ──\n");
            summary.append("framed: ").append(goal.get("framed")).append('\n');
            Object stated = goal.get("statedCriteria");
            if (stated instanceof List<?> sl) {
                summary.append("statedCriteria (").append(sl.size()).append("):\n");
                for (Object c : sl) {
                    if (c instanceof Map<?, ?> m) {
                        summary.append("  ").append(m.get("id")).append(": ")
                                .append(m.get("text")).append('\n');
                    }
                }
            }
            Object assumed = goal.get("assumedCriteria");
            if (assumed instanceof List<?> al) {
                summary.append("assumedCriteria (").append(al.size()).append("):\n");
                for (Object c : al) {
                    if (c instanceof Map<?, ?> m) {
                        summary.append("  ").append(m.get("id"))
                                .append(" [conf=").append(m.get("confidence"))
                                .append(", ").append(m.get("origin")).append("]: ")
                                .append(m.get("text")).append('\n');
                    }
                }
            }
        }

        Map<String, Object> recipe =
                (Map<String, Object>) state.get("proposedRecipe");
        if (recipe != null) {
            summary.append('\n');
            summary.append("Recipe name:     ").append(recipe.get("name")).append('\n');
            summary.append("Recipe conf.:    ").append(recipe.get("confidence")).append('\n');
        }
        summary.append('\n');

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
                "SlartibartfastAmbiguousGoalLlmTest",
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
