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
 * Opt-in flavour of {@link SchoolEssayPlanAndExecuteLlmTest} —
 * proves that {@code engineParams.executeOnDone=true} makes Slart
 * spawn the child execution process on its own. No parent
 * dispatcher: the test just spawns Slart and waits for either
 * Slart's terminal CLOSED or {@code essay/final-essay.md} on disk.
 *
 * <p>Cost: equivalent to the parent-dispatcher variant
 * (Slart ~2 min + Vogon pipeline ~5 min). What's tested here is
 * the engine-side wiring, not the LLM cost.
 */
@SpringBootTest(
        classes = VanceBrainApplication.class,
        webEnvironment = SpringBootTest.WebEnvironment.DEFINED_PORT)
@ActiveProfiles("aitest")
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@Disabled("Expensive Slartibartfast+Vogon essay pipeline — burns real LLM "
        + "credits and minutes per run. Kept for on-demand runs only "
        + "(remove @Disabled to run manually). See "
        + "planning/code-review-2-e2e-validation.md.")
@Tag("llm")
class SchoolEssayExecuteOnDoneLlmTest {

    private static final String TENANT = "acme";
    private static final String PROJECT = "e-auto-school-essay-optin";
    private static final String USERNAME = "wile.coyote";

    private static final Path KIT_FIXTURE = Path.of(
                    "..", "kits", "school-essay-slart")
            .toAbsolutePath().normalize();

    // Generous because each recovery cycle re-runs the full
    // Vogon pipeline (5-8 min). Five recoveries × 7 min plan-
    // execute-validate ≈ 35 min plus the initial pass.
    private static final Duration RUN_TIMEOUT = Duration.ofMinutes(60);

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
                    TENANT, PROJECT, "Slart executeOnDone test",
                    null, null);
        }

        Path scratch = Path.of("target", "ai-test", "school-essay-slart-optin-kit")
                .toAbsolutePath().normalize();
        copyTree(KIT_FIXTURE, scratch);

        KitImportRequestDto req = new KitImportRequestDto();
        req.setProjectId(PROJECT);
        req.setMode(KitImportMode.INSTALL);
        KitInheritDto src = new KitInheritDto();
        src.setUrl(scratch.toUri().toString());
        req.setSource(src);
        kitService.install(TENANT, req, USERNAME, SettingWriteOrigin.USER);

        seedResearchData();
    }

    private void seedResearchData() {
        var doc = new Document()
                .append("tenantId", TENANT)
                .append("projectId", PROJECT)
                .append("path", "items/research-answers.md")
                .append("name", "research-answers.md")
                .append("mimeType", "text/plain")
                .append("inlineText",
                        "**Frage:** Was ist das Ziel?\n"
                                + "**Antwort:** BEV vs FCEV Vergleich.\n"
                                + "**Quelle:** https://example.org/1\n\n"
                                + "**Frage:** Wie funktioniert BEV?\n"
                                + "**Antwort:** Batterie + Elektromotor.\n"
                                + "**Quelle:** https://example.org/2\n\n"
                                + "**Frage:** Wie funktioniert FCEV?\n"
                                + "**Antwort:** Brennstoffzelle erzeugt Strom.\n"
                                + "**Quelle:** https://example.org/3\n")
                .append("createdBy", USERNAME)
                .append("status", "ACTIVE")
                .append("createdAt", new java.util.Date())
                .append("updatedAt", new java.util.Date())
                .append("_class", "de.mhus.vance.shared.document.DocumentDocument");
        mongo.getCollection("documents").insertOne(doc);
    }

    @Test
    void slartExecuteOnDone_spawnsChildAndFinishes() throws Exception {
        var user = userService.findByTenantAndName(TENANT, USERNAME).orElseThrow();
        var session = sessionService.create(
                TENANT, user.getId(), PROJECT,
                "school-essay-optin", "default", "ai-test", null);

        Map<String, Object> slartParams = new LinkedHashMap<>();
        // Explicit user criteria phrased as "Wert lege ich auf..."
        // so FRAMING lifts them as USER_STATED — that activates
        // ContentValidatingPhase post-execution.
        slartParams.put(SlartibartfastEngine.USER_DESCRIPTION_KEY,
                "Schreib mir einen Schul-Aufsatz Klasse 9-10 zum "
                        + "Thema 'E-Auto vs. Wasserstoffauto'. "
                        + "Recherche-Daten sind im Projekt vorhanden "
                        + "(items/research-answers.md). "
                        + "Wert lege ich auf: (1) sachlicher Ton ohne "
                        + "umgangssprachliche Wendungen; (2) klare "
                        + "Pro/Contra-Struktur mit ausgewogener "
                        + "Behandlung beider Antriebsarten; (3) "
                        + "Quellen-Belege in (vgl. ..., JJJJ)-Form "
                        + "im Fließtext.");
        slartParams.put(SlartibartfastEngine.OUTPUT_SCHEMA_TYPE_KEY,
                "vogon-strategy");
        // Default is execute (planOnly=false). Test relies on this
        // default to verify the auto-execute pipeline end-to-end.

        ThinkProcessDocument slart = thinkProcessService.create(
                TENANT, PROJECT, session.getSessionId(),
                "slart-optin",
                SlartibartfastEngine.NAME, SlartibartfastEngine.VERSION,
                "Slart executeOnDone test",
                "Plan + auto-execute via engineParams.executeOnDone",
                /*parentProcessId*/ null,
                slartParams, /*recipeName*/ null,
                null, null, null, null, null, null,
                List.of(), null);

        thinkEngineService.start(slart);

        // Wait until Slart's own process closes — that only
        // happens after the child finishes (executeOnDone parks
        // until terminal ProcessEvent flips status).
        boolean closed = pollUntil(RUN_TIMEOUT, () -> {
            Document fresh = readProcess(slart.getId());
            return fresh != null && "CLOSED".equals(fresh.getString("status"));
        });

        Document fresh = readProcess(slart.getId());
        @SuppressWarnings("unchecked")
        Map<String, Object> ep = (Map<String, Object>) fresh.get("engineParams");
        @SuppressWarnings("unchecked")
        Map<String, Object> state = (Map<String, Object>) ep.get(
                SlartibartfastEngine.STATE_KEY);
        printSnapshot(state);
        printChapterArtifacts();

        // Persist run artifacts to qa/results/ for human inspection
        // regardless of pass/fail — empirical evidence is the whole
        // point of this test. Done BEFORE the assertions so a
        // failure still leaves a usable bundle on disk.
        exportResult(state);

        assertThat(closed)
                .as("Slart must reach terminal close within %s — "
                        + "EXECUTING parks until the child finishes",
                        RUN_TIMEOUT)
                .isTrue();

        assertThat(state.get("status"))
                .as("Slart must end DONE; FAILED means the child closed bad")
                .isEqualTo("DONE");

        assertThat(state.get("childExecutionProcessId"))
                .as("Slart must have recorded the spawned child id")
                .isNotNull();
        assertThat(state.get("childExecutionOutcome"))
                .as("childExecutionOutcome must reflect the terminal event")
                .isEqualTo("DONE");

        // The opt-in mechanism is what's under test here (engine
        // wiring: spawn child, wait, flip status). Whether the
        // Slart-generated Vogon recipe puts output at one path or
        // another is LLM-variance, tested separately. We just
        // verify SOMETHING got produced beyond the recipe itself.
        long essayArtifacts = mongo.getCollection("documents")
                .countDocuments(Filters.and(
                        Filters.eq("tenantId", TENANT),
                        Filters.eq("projectId", PROJECT),
                        Filters.regex("path",
                                "^(essay/|essay-|.*\\.md$)"),
                        Filters.ne("path", "items/research-answers.md")));
        assertThat(essayArtifacts)
                .as("executed Vogon pipeline must have produced at "
                        + "least one essay-related document")
                .isGreaterThan(0L);
    }

    /**
     * Persist the Slart final state + every essay-related document
     * (recipe yaml, audit.json, outline, chapters, final essay,
     * vogon-drafts) to {@code qa/results/SchoolEssayExecuteOnDoneLlmTest/<ts>/}.
     * Runs regardless of pass/fail so a human can inspect what the
     * recovery loop actually converged to.
     */
    private void exportResult(Map<String, Object> state) {
        try {
            java.nio.file.Path qa = java.nio.file.Path.of("").toAbsolutePath();
            java.nio.file.Path results = (qa.getFileName().toString().equals("ai-test")
                    ? qa.getParent() : qa.resolve("qa"))
                    .resolve("results")
                    .resolve("SchoolEssayExecuteOnDoneLlmTest")
                    .resolve(java.time.LocalDateTime.now().format(
                            java.time.format.DateTimeFormatter.ofPattern(
                                    "yyyy-MM-dd_HH-mm-ss")));
            java.nio.file.Files.createDirectories(results);

            // Slart's full state dump as JSON
            java.nio.file.Files.writeString(
                    results.resolve("architect-state.json"),
                    new Document(state).toJson(),
                    java.nio.charset.StandardCharsets.UTF_8);

            // Every essay-related document in the project,
            // each as its own file inside results/documents/
            java.nio.file.Path docsDir = results.resolve("documents");
            java.nio.file.Files.createDirectories(docsDir);
            int essayDocCount = 0;
            try (var cursor = mongo.getCollection("documents")
                    .find(Filters.and(
                            Filters.eq("tenantId", TENANT),
                            Filters.eq("projectId", PROJECT)))
                    .iterator()) {
                while (cursor.hasNext()) {
                    Document d = cursor.next();
                    String path = d.getString("path");
                    if (path == null || path.startsWith("manuals/")
                            || path.equals("_vance/kit-manifest.yaml")) {
                        continue;
                    }
                    String content = d.getString("inlineText");
                    if (content == null) continue;
                    // Flatten path into a filename inside docsDir
                    String safeName = path.replace('/', '_');
                    java.nio.file.Files.writeString(
                            docsDir.resolve(safeName), content,
                            java.nio.charset.StandardCharsets.UTF_8);
                    essayDocCount++;
                }
            }

            // Compact summary
            StringBuilder s = new StringBuilder();
            s.append("Test:                  SchoolEssayExecuteOnDoneLlmTest\n");
            s.append("Tenant:                ").append(TENANT).append('\n');
            s.append("Project:               ").append(PROJECT).append('\n');
            s.append("Slart status:          ").append(state.get("status")).append('\n');
            s.append("Slart runId:           ").append(state.get("runId")).append('\n');
            s.append("recoveryCount:         ").append(state.get("recoveryCount")).append('\n');
            s.append("maxRecoveries:         ").append(state.get("maxRecoveries")).append('\n');
            s.append("persistedRecipePath:   ").append(state.get("persistedRecipePath")).append('\n');
            s.append("planOnly:              ").append(state.get("planOnly")).append('\n');
            s.append("childExecutionProcId:  ").append(state.get("childExecutionProcessId")).append('\n');
            s.append("childExecutionOutcome: ").append(state.get("childExecutionOutcome")).append('\n');
            s.append("failureReason:         ").append(state.get("failureReason")).append('\n');
            s.append("\nessayDocCount:         ").append(essayDocCount).append('\n');
            Object tr = state.get("terminationRationale");
            if (tr instanceof Map<?, ?> trMap) {
                s.append("\n── TerminationRationale ──\n");
                trMap.forEach((k, v) -> s.append("  ").append(k)
                        .append(": ").append(v).append('\n'));
            }
            // Iteration audit chain — surfaces recovery-loop progression
            Object iterations = state.get("iterations");
            if (iterations instanceof List<?> itList) {
                s.append("\n── Iterations (")
                        .append(itList.size()).append(") ──\n");
                for (Object it : itList) {
                    if (it instanceof Map<?, ?> itMap) {
                        s.append("  ").append(itMap.get("phase"))
                                .append(" #").append(itMap.get("iteration"))
                                .append(" (").append(itMap.get("outcome"))
                                .append("): ").append(itMap.get("outputSummary"))
                                .append('\n');
                    }
                }
            }
            // Validation report — last set of checks
            Object vr = state.get("validationReport");
            if (vr instanceof List<?> vrList) {
                s.append("\n── ValidationReport (latest) ──\n");
                for (Object v : vrList) {
                    if (v instanceof Map<?, ?> vMap) {
                        s.append("  [").append(vMap.get("passed"))
                                .append("] ").append(vMap.get("rule"))
                                .append(": ").append(vMap.get("message"))
                                .append('\n');
                    }
                }
            }
            java.nio.file.Files.writeString(
                    results.resolve("_summary.txt"),
                    s.toString(),
                    java.nio.charset.StandardCharsets.UTF_8);

            System.out.println("[SchoolEssayExecuteOnDoneLlmTest] "
                    + "result exported to " + results.toAbsolutePath());
        } catch (java.io.IOException | RuntimeException e) {
            System.err.println(
                    "[SchoolEssayExecuteOnDoneLlmTest] export failed: " + e);
        }
    }

    private void printSnapshot(Map<String, Object> state) {
        System.out.println("\n────────── Slart final state ──────────");
        System.out.println("status:                       " + state.get("status"));
        System.out.println("runId:                        " + state.get("runId"));
        System.out.println("persistedRecipePath:          " + state.get("persistedRecipePath"));
        System.out.println("executeOnDone:                " + state.get("executeOnDone"));
        System.out.println("childExecutionProcessId:      " + state.get("childExecutionProcessId"));
        System.out.println("childExecutionOutcome:        " + state.get("childExecutionOutcome"));
        System.out.println("childExecutionSummary:        " + state.get("childExecutionSummary"));
        System.out.println("failureReason:                " + state.get("failureReason"));
    }

    private void printChapterArtifacts() {
        System.out.println("\n────────── essay/ artifacts ──────────");
        try (var cursor = mongo.getCollection("documents")
                .find(Filters.and(
                        Filters.eq("tenantId", TENANT),
                        Filters.eq("projectId", PROJECT),
                        Filters.regex("path", "^essay/")))
                .iterator()) {
            while (cursor.hasNext()) {
                Document d = cursor.next();
                String inline = d.getString("inlineText");
                System.out.println("  " + d.getString("path")
                        + " (" + (inline == null ? 0 : inline.length()) + " chars)");
            }
        }
    }

    private Document readProcess(String id) {
        return mongo.getCollection("think_processes")
                .find(Filters.eq("_id", new org.bson.types.ObjectId(id)))
                .first();
    }

    private Document findOne(String coll, org.bson.conversions.Bson filter) {
        return mongo.getCollection(coll).find(filter).first();
    }

    private static boolean pollUntil(Duration timeout, java.util.function.BooleanSupplier check)
            throws InterruptedException {
        long deadline = System.nanoTime() + timeout.toNanos();
        while (System.nanoTime() < deadline) {
            if (check.getAsBoolean()) return true;
            Thread.sleep(5_000);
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
