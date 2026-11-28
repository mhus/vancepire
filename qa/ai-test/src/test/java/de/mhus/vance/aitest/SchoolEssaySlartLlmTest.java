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
import de.mhus.vance.shared.magrathea.MagratheaWorkflowLoader;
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
import org.yaml.snakeyaml.Yaml;

/**
 * End-to-end test of Slartibartfast generating a Vogon recipe for a
 * sachlich-argumentativen School-Aufsatz Klasse 9-10. Uses the
 * school-essay-slart kit (STRUCTURE/STYLE/OUTPUT manuals) so that
 * the synthesised recipe carries the school-essay conventions —
 * 5-6 chapters, sachlicher Ton, Quellen in (vgl. ..., JJJJ)-Form,
 * Lektorat-Pass before final consolidation.
 *
 * <p>Asserts the productive output:
 * <ul>
 *   <li>the persisted plan document exists and
 *       is a parseable plan via MagratheaWorkflowLoader;</li>
 *   <li>terminationRationale carries non-empty stated criteria and
 *       evidenceCoverage ≥ 0.7;</li>
 *   <li>no phase iteration is FAILED.</li>
 * </ul>
 *
 * <p>The substantive question — "is the generated recipe actually
 * useful for writing a 10-page school essay?" — is answered by
 * inspecting the snapshot output, not by automated assertion. The
 * test passes on structural validity.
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
class SchoolEssaySlartLlmTest {

    private static final String TENANT = "acme";
    private static final String PROJECT = "e-auto-school-essay-slart";
    private static final String USERNAME = "wile.coyote";

    private static final Path KIT_FIXTURE = Path.of(
                    "..", "kits", "school-essay-slart")
            .toAbsolutePath().normalize();

    private static final Duration RUN_TIMEOUT = Duration.ofMinutes(5);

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
        assertThat(Files.isDirectory(KIT_FIXTURE))
                .as("school-essay-slart kit must exist at %s", KIT_FIXTURE).isTrue();

        if (projectService.findByTenantAndName(TENANT, PROJECT).isEmpty()) {
            projectService.create(
                    TENANT, PROJECT, "Slartibartfast school-essay test",
                    null, null);
        }

        Path scratch = Path.of("target", "ai-test", "school-essay-slart-kit-source")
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
    void slartGeneratesVogonRecipeForSchoolEssay() throws Exception {
        var user = userService.findByTenantAndName(TENANT, USERNAME).orElseThrow();
        var session = sessionService.create(
                TENANT, user.getId(), PROJECT,
                "school-essay-slart-test", "default", "ai-test", null);

        Map<String, Object> engineParams = new LinkedHashMap<>();
        engineParams.put(SlartibartfastEngine.USER_DESCRIPTION_KEY,
                "Schreib mir einen Schul-Aufsatz Klasse 9-10 zum "
                        + "Thema 'E-Auto vs. Wasserstoffauto'. Ziel "
                        + "sind etwa 10 Seiten getippter Fließtext "
                        + "mit Quellen-Belegen in (vgl. ..., JJJJ)-Form. "
                        + "Recherche-Daten zum Thema sind im Projekt "
                        + "bereits vorhanden (items/research-answers.md, "
                        + "items/pro-contra.md). Erwartet wird ein "
                        + "klassischer Pro/Contra-Aufsatz mit Einleitung, "
                        + "Grundlagen, Pro-Argumenten beider Seiten, "
                        + "Vergleich und Fazit.");
        engineParams.put(SlartibartfastEngine.OUTPUT_SCHEMA_TYPE_KEY,
                "vogon-strategy");
        engineParams.put(SlartibartfastEngine.PLAN_ONLY_KEY, true);

        ThinkProcessDocument process = thinkProcessService.create(
                TENANT, PROJECT, session.getSessionId(),
                "slartibartfast-school-essay",
                SlartibartfastEngine.NAME, SlartibartfastEngine.VERSION,
                "Slartibartfast school-essay test",
                "Synthesise a Vogon recipe for a Klasse 9-10 "
                        + "Pro/Contra-Aufsatz from the school-essay-slart "
                        + "manuals",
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
        printSnapshot(state);

        assertThat(state.get("status"))
                .as("school-essay pipeline must reach DONE")
                .isEqualTo("DONE");

        String recipePath = (String) state.get("persistedRecipePath");
        assertThat(recipePath)
                .as("a Vogon plan is persisted flat under _vance/workflows/")
                .startsWith("_vance/workflows/")
                .endsWith(".yaml");

        Document recipeDoc = findOne("documents",
                Filters.and(
                        Filters.eq("tenantId", TENANT),
                        Filters.eq("projectId", PROJECT),
                        Filters.eq("path", recipePath)));
        assertThat(recipeDoc).isNotNull();
        String recipeYaml = recipeDoc.getString("inlineText");
        assertThat(recipeYaml).isNotBlank();

        // The artefact is a plan document: one plan grammar, parsed by
        // the one plan parser. It used to be a recipe carrying an inline
        // strategy — that indirection is gone with the merge.
        var plan = MagratheaWorkflowLoader.parseYaml("essay-plan", recipeYaml);
        assertThat(plan.states())
                .as("a plan needs states")
                .isNotEmpty();
        assertThat(plan.states()).containsKey(plan.startState());
        assertThat(plan.states().values())
                .as("an essay pipeline must end somewhere the person hears about")
                .anySatisfy(st -> assertThat(st.type())
                        .isEqualTo(de.mhus.vance.api.magrathea.MagratheaTaskType.TERMINAL));

        @SuppressWarnings("unchecked")
        Map<String, Object> tr = (Map<String, Object>) state.get("terminationRationale");
        assertThat(tr).isNotNull();
        @SuppressWarnings("unchecked")
        List<String> statedSatisfied = (List<String>) tr.get("statedCriteriaSatisfied");
        assertThat(statedSatisfied).isNotEmpty();
        assertThat(((Number) tr.get("evidenceCoverage")).doubleValue())
                .isGreaterThanOrEqualTo(0.7);

        @SuppressWarnings("unchecked")
        List<Map<String, Object>> iterations =
                (List<Map<String, Object>>) state.get("iterations");
        assertThat(iterations)
                .extracting(it -> (String) it.get("outcome"))
                .doesNotContain("FAILED");
    }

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
        System.out.println("[SchoolEssaySlartLlmTest] architectState snapshot");
        System.out.println("════════════════════════════════════════════════════════════");
        System.out.println("status:          " + state.get("status"));
        System.out.println("runId:           " + state.get("runId"));
        System.out.println("recipePath:      " + state.get("persistedRecipePath"));

        @SuppressWarnings("unchecked")
        Map<String, Object> tr = (Map<String, Object>) state.get("terminationRationale");
        if (tr != null) {
            System.out.println("\n── TerminationRationale ──");
            System.out.println("evidenceCoverage:   " + tr.get("evidenceCoverage"));
            System.out.println("finalConfidence:    " + tr.get("finalConfidence"));
            System.out.println("statedSatisfied:    " + tr.get("statedCriteriaSatisfied"));
            System.out.println("assumedTaken:       " + tr.get("assumedCriteriaTakenForGranted"));
        }

        @SuppressWarnings("unchecked")
        List<Map<String, Object>> subgoals =
                (List<Map<String, Object>>) state.get("subgoals");
        System.out.println("\n── Subgoals (" + (subgoals == null ? 0 : subgoals.size())
                + ") ──");
        if (subgoals != null) {
            for (Map<String, Object> sg : subgoals) {
                Boolean spec = (Boolean) sg.get("speculative");
                System.out.println("  " + sg.get("id")
                        + (Boolean.TRUE.equals(spec) ? " [SPECULATIVE]" : "")
                        + " evidenceRefs=" + sg.get("evidenceRefs"));
                System.out.println("    " + abbrev((String) sg.get("goal"), 120));
            }
        }

        @SuppressWarnings("unchecked")
        Map<String, Object> recipe =
                (Map<String, Object>) state.get("proposedRecipe");
        if (recipe != null) {
            System.out.println("\n── proposedRecipe ──");
            System.out.println("name:        " + recipe.get("name"));
            System.out.println("confidence:  " + recipe.get("confidence"));
            String yaml = (String) recipe.get("yaml");
            System.out.println("yaml ("
                    + (yaml == null ? 0 : yaml.length()) + " chars):");
            if (yaml != null) {
                for (String line : yaml.split("\n")) {
                    System.out.println("    " + line);
                }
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
