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
 * End-to-end school-essay pipeline: Slart generates the Vogon
 * recipe, the test (acting as parent-dispatcher) resolves it and
 * spawns Vogon, Vogon runs the 5-phase pipeline, the test polls
 * for {@code essay/final-essay.md}.
 *
 * <p>This demonstrates the orchestration model documented in
 * specification/public/slartibartfast-engine.md: Slart plans, a parent
 * dispatches. The test plays the parent role today; in production
 * Eddie/Arthur would do this via {@code process_spawn} on
 * Slart-DONE, or a wrapper Vogon strategy would chain the two.
 *
 * <p>Cost: substantial — Slart ~6 calls + Vogon pipeline ~20-40
 * Ford-worker calls (outline + 6 chapters + editorial + assembly
 * + notify). Estimate $1-3 per run, 10-20 minutes wall.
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
class SchoolEssayPlanAndExecuteLlmTest {

    private static final String TENANT = "acme";
    private static final String PROJECT = "e-auto-school-essay-e2e";
    private static final String USERNAME = "wile.coyote";

    private static final Path KIT_FIXTURE = Path.of(
                    "..", "kits", "school-essay-slart")
            .toAbsolutePath().normalize();

    private static final Duration SLART_TIMEOUT = Duration.ofMinutes(5);
    private static final Duration VOGON_TIMEOUT = Duration.ofMinutes(25);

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
        assertThat(Files.isDirectory(KIT_FIXTURE))
                .as("school-essay-slart kit must exist at %s", KIT_FIXTURE).isTrue();

        if (projectService.findByTenantAndName(TENANT, PROJECT).isEmpty()) {
            projectService.create(
                    TENANT, PROJECT, "Slart-plan + Vogon-execute end-to-end",
                    null, null);
        }

        Path scratch = Path.of("target", "ai-test", "school-essay-slart-e2e-kit")
                .toAbsolutePath().normalize();
        copyTree(KIT_FIXTURE, scratch);

        KitImportRequestDto req = new KitImportRequestDto();
        req.setProjectId(PROJECT);
        req.setMode(KitImportMode.INSTALL);
        KitInheritDto src = new KitInheritDto();
        src.setUrl(scratch.toUri().toString());
        req.setSource(src);
        kitService.install(TENANT, req, USERNAME, SettingWriteOrigin.USER);

        // Seed a minimal research data file so the Vogon pipeline
        // has something to draw from in the prepare-foundation
        // phase. The generated recipe references items/research-
        // answers.md — we provide a stub so phase 1 has input.
        seedResearchData();
    }

    private void seedResearchData() {
        var doc = new Document()
                .append("tenantId", TENANT)
                .append("projectId", PROJECT)
                .append("path", "items/research-answers.md")
                .append("name", "research-answers.md")
                .append("mimeType", "text/plain")
                .append("inlineText", "**Frage:** Einleitung: Was ist das Ziel?\n"
                        + "**Antwort:** Vergleich BEV vs. FCEV.\n"
                        + "**Quelle:** https://www.bundesregierung.de/...\n\n"
                        + "**Frage:** Grundlagen: Wie funktioniert BEV?\n"
                        + "**Antwort:** Hochvolt-Batterie speist Elektromotor.\n"
                        + "**Quelle:** https://dello-gruppe.de/elektromobilitaet/\n\n"
                        + "**Frage:** Grundlagen: Wie funktioniert FCEV?\n"
                        + "**Antwort:** Brennstoffzelle erzeugt Strom aus H2 + O2.\n"
                        + "**Quelle:** https://chargehere.de/glossar/\n\n"
                        + "**Frage:** Pro-E-Auto: Ladeinfrastruktur?\n"
                        + "**Antwort:** Weit ausgebaut, Heim- und öffentliches Laden.\n"
                        + "**Quelle:** https://www.adac.de/.../\n\n"
                        + "**Frage:** Pro-E-Auto: Wirkungsgrad?\n"
                        + "**Antwort:** 70-80 Prozent vs. 25-35 Prozent bei H2.\n"
                        + "**Quelle:** https://www.umweltbundesamt.de/.../\n\n"
                        + "**Frage:** Pro-Wasserstoff: Reichweite?\n"
                        + "**Antwort:** 500-700 km pro Tankfüllung.\n"
                        + "**Quelle:** https://www.huk.de/.../\n\n"
                        + "**Frage:** Pro-Wasserstoff: Tankzeit?\n"
                        + "**Antwort:** 3-5 Minuten Volltanken.\n"
                        + "**Quelle:** https://sventronik.com/.../\n\n"
                        + "**Frage:** Vergleich: TCO?\n"
                        + "**Antwort:** E-Auto derzeit günstiger.\n"
                        + "**Quelle:** https://www.adac.de/.../\n\n"
                        + "**Frage:** Fazit: Welche Technologie kurz-mittelfristig?\n"
                        + "**Antwort:** E-Auto für Alltag/Stadt; H2 für Langstrecke/Schwerlast.\n"
                        + "**Quelle:** https://www.umweltbundesamt.de/.../")
                .append("createdBy", USERNAME)
                .append("status", "ACTIVE")
                .append("createdAt", new java.util.Date())
                .append("updatedAt", new java.util.Date())
                .append("_class", "de.mhus.vance.shared.document.DocumentDocument");
        mongo.getCollection("documents").insertOne(doc);
    }

    @Test
    void slartPlansThenVogonExecutes_producesFinalEssay() throws Exception {
        var user = userService.findByTenantAndName(TENANT, USERNAME).orElseThrow();
        var session = sessionService.create(
                TENANT, user.getId(), PROJECT,
                "school-essay-e2e", "default", "ai-test", null);

        // ─── Phase 1: Slartibartfast plans
        Map<String, Object> slartParams = new LinkedHashMap<>();
        slartParams.put(SlartibartfastEngine.USER_DESCRIPTION_KEY,
                "Schreib mir einen Schul-Aufsatz Klasse 9-10 zum "
                        + "Thema 'E-Auto vs. Wasserstoffauto'. Ziel "
                        + "sind etwa 10 Seiten getippter Fließtext "
                        + "mit Quellen-Belegen in (vgl. ..., JJJJ)-Form. "
                        + "Recherche-Daten zum Thema sind im Projekt "
                        + "bereits vorhanden (items/research-answers.md). "
                        + "Erwartet wird ein klassischer Pro/Contra-"
                        + "Aufsatz mit Einleitung, Grundlagen, "
                        + "Pro-Argumenten beider Seiten, Vergleich "
                        + "und Fazit.");
        slartParams.put(SlartibartfastEngine.OUTPUT_SCHEMA_TYPE_KEY,
                "vogon-strategy");
        slartParams.put(SlartibartfastEngine.PLAN_ONLY_KEY, true);

        ThinkProcessDocument slartProcess = thinkProcessService.create(
                TENANT, PROJECT, session.getSessionId(),
                "slart-school-essay",
                SlartibartfastEngine.NAME, SlartibartfastEngine.VERSION,
                "Slartibartfast school-essay planner",
                "Plan the school-essay Vogon recipe",
                /*parentProcessId*/ null,
                slartParams, /*recipeName*/ null,
                null, null, null, null, null, null,
                List.of(), null);

        thinkEngineService.start(slartProcess);

        assertThat(pollUntil(SLART_TIMEOUT, () -> {
            Document fresh = readProcess(slartProcess.getId());
            return fresh != null && "CLOSED".equals(fresh.getString("status"));
        }))
                .as("Slart must reach terminal status within %s", SLART_TIMEOUT)
                .isTrue();

        Document slartFresh = readProcess(slartProcess.getId());
        @SuppressWarnings("unchecked")
        Map<String, Object> slartEp = (Map<String, Object>) slartFresh.get("engineParams");
        @SuppressWarnings("unchecked")
        Map<String, Object> slartState = (Map<String, Object>) slartEp.get(
                SlartibartfastEngine.STATE_KEY);

        assertThat(slartState.get("status"))
                .as("Slart must reach DONE")
                .isEqualTo("DONE");

        String recipePath = (String) slartState.get("persistedRecipePath");
        String recipeName = recipePath
                .substring("recipes/".length(), recipePath.length() - ".yaml".length());
        System.out.println("\n[Phase 1 done] Slart generated recipe: " + recipeName);

        // ─── Phase 2: Vogon executes the generated recipe
        AppliedRecipe applied = recipeResolver.apply(
                TENANT, PROJECT, recipeName, null, null);
        ThinkEngine engine = thinkEngineService.resolve(applied.engine())
                .orElseThrow();
        assertThat(engine.name())
                .as("Generated recipe must declare engine: vogon")
                .isEqualTo("vogon");

        ThinkProcessDocument vogonProcess = thinkProcessService.create(
                TENANT, PROJECT, session.getSessionId(),
                "vogon-from-slart-recipe",
                engine.name(), engine.version(),
                "Vogon running the Slart-generated school-essay recipe",
                slartParams.get(SlartibartfastEngine.USER_DESCRIPTION_KEY).toString(),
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
        thinkEngineService.start(vogonProcess);

        System.out.println("[Phase 2 started] Vogon spawned with recipe '" + recipeName
                + "' — polling for essay/final-essay.md (timeout " + VOGON_TIMEOUT + ")");

        // ─── Phase 3: wait for final essay
        long deadline = System.nanoTime() + VOGON_TIMEOUT.toNanos();
        String terminationReason = null;
        Document finalEssay = null;
        while (System.nanoTime() < deadline) {
            finalEssay = findOne("documents",
                    Filters.and(
                            Filters.eq("tenantId", TENANT),
                            Filters.eq("projectId", PROJECT),
                            Filters.eq("path", "essay/final-essay.md")));
            if (finalEssay != null) {
                terminationReason = "essay/final-essay.md created";
                break;
            }
            Document vogonFresh = readProcess(vogonProcess.getId());
            if (vogonFresh != null && "CLOSED".equals(vogonFresh.getString("status"))) {
                terminationReason = "Vogon CLOSED";
                break;
            }
            Thread.sleep(5_000);
        }

        Document vogonFresh = readProcess(vogonProcess.getId());
        printVogonSnapshot(vogonFresh);

        printChapterArtifacts();

        assertThat(terminationReason)
                .as("Vogon must terminate (essay created or process CLOSED) within %s",
                        VOGON_TIMEOUT)
                .isNotNull();

        assertThat(finalEssay)
                .as("essay/final-essay.md must exist — that's the productive output")
                .isNotNull();

        String text = finalEssay.getString("inlineText");
        assertThat(text)
                .as("final-essay.md must have substantive content")
                .isNotBlank();
        System.out.println("\n══════════════════════════════════════════════════════════");
        System.out.println("FINAL ESSAY SIZE: " + text.length() + " chars (~"
                + (text.length() / 2200) + " A4 pages)");
        System.out.println("══════════════════════════════════════════════════════════\n");
        System.out.println(text.length() > 1500 ? text.substring(0, 1500) + "\n...[truncated]" : text);
    }

    private void printVogonSnapshot(Document vogon) {
        System.out.println("\n────────── Vogon final state ──────────");
        System.out.println("status: " + vogon.getString("status"));
        @SuppressWarnings("unchecked")
        Map<String, Object> ep = (Map<String, Object>) vogon.get("engineParams");
        if (ep != null) {
            Object strategyState = ep.get("strategyState");
            if (strategyState instanceof Map<?, ?> ss) {
                System.out.println("strategy status: " + ss.get("status"));
                System.out.println("currentPhase:    " + ss.get("currentPhase"));
                System.out.println("phaseHistory:    " + ss.get("phaseHistory"));
                Object flags = ss.get("flags");
                if (flags instanceof Map<?, ?> fm) {
                    fm.forEach((k, v) -> {
                        if (k.toString().contains("completed")
                                || k.toString().contains("failed")) {
                            System.out.println("  flag " + k + " = " + v);
                        }
                    });
                }
            }
        }
    }

    private void printChapterArtifacts() {
        System.out.println("\n────────── Essay artifacts on disk ──────────");
        try (var cursor = mongo.getCollection("documents")
                .find(Filters.and(
                        Filters.eq("tenantId", TENANT),
                        Filters.eq("projectId", PROJECT),
                        Filters.regex("path", "^essay/")))
                .iterator()) {
            while (cursor.hasNext()) {
                Document d = cursor.next();
                String inline = d.getString("inlineText");
                int size = inline == null ? 0 : inline.length();
                System.out.println("  " + d.getString("path")
                        + " (" + size + " chars)");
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
            Thread.sleep(2_000);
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
