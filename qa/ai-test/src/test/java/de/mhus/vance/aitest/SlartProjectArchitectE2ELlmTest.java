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
 * End-to-end test for Slart's Project-Architect mode (Phase D):
 *
 * <ol>
 *   <li>Named CREATE — user description ends with "speicher es
 *       unter 'rat-der-macher'". FRAMING extracts the name,
 *       PERSISTING writes to {@code recipes/_user/rat-der-macher.yaml}
 *       (not the legacy {@code _slart/<runId>/} sandbox).</li>
 *   <li>EDIT — user description starts with "Erweitere
 *       'rat-der-macher'". FRAMING extracts mode=EDIT and the
 *       target name; LOADING_EXISTING loads the recipe and
 *       detects ZAPHOD_RECIPE from the {@code engine:} field
 *       (overriding any caller-supplied outputSchemaType);
 *       PROPOSING patches the heads list with the new persona;
 *       PERSISTING overwrites the same path with the new yaml.</li>
 * </ol>
 *
 * <p>{@code planOnly=true} for both runs — the test inspects the
 * persisted artifacts, not execution outputs. Validates D-1
 * (named persistence) + D-2 (LLM-naming from description) + D-4
 * (edit mode) in one ai-test. D-3 (EXECUTION_PLANNING) is
 * exercised only structurally (planOnly skips it).
 *
 * <p>Cost: 2× full Slart pipeline ≈ 8-15 LLM calls. Latency:
 * 3-6 min total for the two phases.
 */
@SpringBootTest(
        classes = VanceBrainApplication.class,
        webEnvironment = SpringBootTest.WebEnvironment.DEFINED_PORT)
@ActiveProfiles("aitest")
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@Tag("llm")
class SlartProjectArchitectE2ELlmTest {

    private static final String TENANT = "acme";
    private static final String PROJECT = "instant-hole-slart-architect-d";
    private static final String USERNAME = "wile.coyote";

    private static final String RECIPE_NAME = "rat-der-macher";
    private static final String USER_PATH =
            "_vance/recipes/_user/" + RECIPE_NAME + ".yaml";

    private static final Path KIT_FIXTURE = Path.of(
                    "..", "kits",
                    "zaphod-council-slart")
            .toAbsolutePath().normalize();

    private static final Duration RUN_TIMEOUT = Duration.ofMinutes(6);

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
                    TENANT, PROJECT,
                    "Slart project-architect e2e", null, null);
        }

        Path scratch = Path.of("target", "ai-test",
                        "zaphod-council-slart-arch-d-kit-source")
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
    void namedCreate_thenEdit_landsAtUserNamespaceAndPatches() throws Exception {
        var user = userService.findByTenantAndName(TENANT, USERNAME).orElseThrow();
        var session = sessionService.create(
                TENANT, user.getId(), PROJECT,
                "slart-architect-d-test", "default", "ai-test", null);

        // ─────────── Phase 1: named CREATE ───────────
        Map<String, Object> createParams = new LinkedHashMap<>();
        createParams.put(SlartibartfastEngine.USER_DESCRIPTION_KEY,
                "Erstelle ein Gremium aus drei distinkten Beratern für "
                        + "strategische Refactoring-Entscheidungen: einen "
                        + "Security-Reviewer, einen Performance-Reviewer, "
                        + "und einen Maintainability-Reviewer. Speicher es "
                        + "unter '" + RECIPE_NAME + "'.");
        createParams.put(SlartibartfastEngine.OUTPUT_SCHEMA_TYPE_KEY,
                "zaphod-recipe");
        createParams.put(SlartibartfastEngine.PLAN_ONLY_KEY, true);

        ThinkProcessDocument createProc = thinkProcessService.create(
                TENANT, PROJECT, session.getSessionId(),
                "slart-arch-d-create",
                SlartibartfastEngine.NAME, SlartibartfastEngine.VERSION,
                "Slart project-architect e2e — phase 1 named CREATE",
                "Build a council with three reviewers, save as "
                        + RECIPE_NAME,
                /*parentProcessId*/ null,
                createParams, /*recipeName*/ null,
                null, null, null, null,
                null, null, List.of(), null);

        thinkEngineService.start(createProc);
        boolean createDone = pollUntilClosed(createProc.getId());
        assertThat(createDone)
                .as("Phase 1 (named CREATE) must reach CLOSED within %s",
                        RUN_TIMEOUT)
                .isTrue();

        Map<String, Object> state1 = readState(createProc.getId());
        printSnapshot("phase-1 CREATE", state1);

        // ───── D-1 + D-2 assertions ─────
        assertThat(state1.get("status"))
                .as("phase 1 must reach DONE")
                .isEqualTo("DONE");
        assertThat(state1.get("mode"))
                .as("phase 1 must record mode=CREATE")
                .isEqualTo("CREATE");
        assertThat(state1.get("recipeName"))
                .as("phase 1 must extract recipeName from "
                        + "'speicher es unter ...' clause")
                .isEqualTo(RECIPE_NAME);
        assertThat(state1.get("persistedRecipePath"))
                .as("phase 1 must persist into the _user/ namespace")
                .isEqualTo(USER_PATH);

        Document phase1Doc = findOne("documents",
                Filters.and(
                        Filters.eq("tenantId", TENANT),
                        Filters.eq("projectId", PROJECT),
                        Filters.eq("path", USER_PATH)));
        assertThat(phase1Doc)
                .as("recipe document must exist at %s", USER_PATH)
                .isNotNull();
        String phase1Yaml = readDocContent(PROJECT, USER_PATH);
        assertThat(phase1Yaml).isNotBlank();
        Map<String, Object> phase1Recipe = parseYaml(phase1Yaml);
        assertThat(phase1Recipe.get("engine")).isEqualTo("zaphod");
        @SuppressWarnings("unchecked")
        Map<String, Object> phase1Params =
                (Map<String, Object>) phase1Recipe.get("params");
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> phase1Heads =
                (List<Map<String, Object>>) phase1Params.get("heads");
        assertThat(phase1Heads)
                .as("council must have at least 3 heads")
                .hasSizeGreaterThanOrEqualTo(3);
        int phase1HeadCount = phase1Heads.size();

        // ─────────── Phase 2: EDIT ───────────
        Map<String, Object> editParams = new LinkedHashMap<>();
        editParams.put(SlartibartfastEngine.USER_DESCRIPTION_KEY,
                "Erweitere '" + RECIPE_NAME + "' um einen vierten Berater: "
                        + "einen Cost-Optimization-Reviewer, der "
                        + "Refactorings rein nach Cloud-Spend und "
                        + "Operations-Kostenwirkung bewertet.");
        // Bewusst kein outputSchemaType — LOADING_EXISTING soll
        // ihn aus dem geladenen Recipe (engine: zaphod) detecten.
        editParams.put(SlartibartfastEngine.PLAN_ONLY_KEY, true);

        ThinkProcessDocument editProc = thinkProcessService.create(
                TENANT, PROJECT, session.getSessionId(),
                "slart-arch-d-edit",
                SlartibartfastEngine.NAME, SlartibartfastEngine.VERSION,
                "Slart project-architect e2e — phase 2 EDIT",
                "Add a fourth reviewer to " + RECIPE_NAME,
                /*parentProcessId*/ null,
                editParams, /*recipeName*/ null,
                null, null, null, null,
                null, null, List.of(), null);

        thinkEngineService.start(editProc);
        boolean editDone = pollUntilClosed(editProc.getId());
        assertThat(editDone)
                .as("Phase 2 (EDIT) must reach CLOSED within %s",
                        RUN_TIMEOUT)
                .isTrue();

        Map<String, Object> state2 = readState(editProc.getId());
        printSnapshot("phase-2 EDIT", state2);

        // ───── D-4 assertions ─────
        assertThat(state2.get("status"))
                .as("phase 2 must reach DONE")
                .isEqualTo("DONE");
        assertThat(state2.get("mode"))
                .as("phase 2 must record mode=EDIT")
                .isEqualTo("EDIT");
        assertThat(state2.get("targetRecipeName"))
                .as("phase 2 must extract targetRecipeName from "
                        + "'Erweitere ...' clause")
                .isEqualTo(RECIPE_NAME);
        assertThat(state2.get("existingRecipeYaml"))
                .as("LOADING_EXISTING must have stashed the original yaml")
                .isInstanceOf(String.class);
        assertThat(state2.get("outputSchemaType"))
                .as("LOADING_EXISTING must detect ZAPHOD_RECIPE from "
                        + "the loaded recipe's engine field")
                .isEqualTo("ZAPHOD_RECIPE");
        assertThat(state2.get("persistedRecipePath"))
                .as("phase 2 must overwrite the same _user/ path")
                .isEqualTo(USER_PATH);

        // Iterations should include LOADING_EXISTING phase
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> iters2 =
                (List<Map<String, Object>>) state2.get("iterations");
        assertThat(iters2)
                .as("LOADING_EXISTING iteration must be recorded")
                .anySatisfy(it -> assertThat(it.get("phase"))
                        .isEqualTo("LOADING_EXISTING"));

        Document phase2Doc = findOne("documents",
                Filters.and(
                        Filters.eq("tenantId", TENANT),
                        Filters.eq("projectId", PROJECT),
                        Filters.eq("path", USER_PATH)));
        assertThat(phase2Doc)
                .as("recipe document must still exist at %s after EDIT",
                        USER_PATH)
                .isNotNull();
        String phase2Yaml = readDocContent(PROJECT, USER_PATH);
        assertThat(phase2Yaml).isNotBlank();
        assertThat(phase2Yaml)
                .as("phase 2 must have produced a NEW yaml (different "
                        + "from phase 1)")
                .isNotEqualTo(phase1Yaml);

        Map<String, Object> phase2Recipe = parseYaml(phase2Yaml);
        assertThat(phase2Recipe.get("engine"))
                .as("post-edit recipe still has engine=zaphod")
                .isEqualTo("zaphod");
        @SuppressWarnings("unchecked")
        Map<String, Object> phase2Params =
                (Map<String, Object>) phase2Recipe.get("params");
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> phase2Heads =
                (List<Map<String, Object>>) phase2Params.get("heads");
        assertThat(phase2Heads)
                .as("post-edit council must have ONE MORE head than before "
                        + "(was %d, modification asked to add one)",
                        phase1HeadCount)
                .hasSize(phase1HeadCount + 1);
    }

    // ──────────────────── helpers ────────────────────

    private boolean pollUntilClosed(String processId) throws InterruptedException {
        long deadline = System.nanoTime() + RUN_TIMEOUT.toNanos();
        while (System.nanoTime() < deadline) {
            Document fresh = readProcess(processId);
            if (fresh != null && "CLOSED".equals(fresh.getString("status"))) {
                return true;
            }
            Thread.sleep(1_000);
        }
        return false;
    }

    @SuppressWarnings("unchecked")
    private Map<String, Object> readState(String processId) {
        Document fresh = readProcess(processId);
        if (fresh == null) {
            throw new AssertionError("Process " + processId + " not found");
        }
        Map<String, Object> ep = (Map<String, Object>) fresh.get("engineParams");
        return (Map<String, Object>) ep.get(SlartibartfastEngine.STATE_KEY);
    }

    private Document readProcess(String id) {
        return mongo.getCollection("think_processes")
                .find(Filters.eq("_id", new org.bson.types.ObjectId(id)))
                .first();
    }

    private Document findOne(String coll, org.bson.conversions.Bson filter) {
        return mongo.getCollection(coll).find(filter).first();
    }

    private static Map<String, Object> parseYaml(String yaml) {
        Object parsed = new Yaml().load(yaml);
        if (!(parsed instanceof Map)) {
            throw new AssertionError("yaml top-level is not a map");
        }
        @SuppressWarnings("unchecked")
        Map<String, Object> m = (Map<String, Object>) parsed;
        return m;
    }

    private void printSnapshot(String label, Map<String, Object> state) {
        System.out.println("\n════════════════════════════════════════════════════════════");
        System.out.println("[SlartProjectArchitectE2ELlmTest] " + label);
        System.out.println("════════════════════════════════════════════════════════════");
        System.out.println("status:              " + state.get("status"));
        System.out.println("mode:                " + state.get("mode"));
        System.out.println("recipeName:          " + state.get("recipeName"));
        System.out.println("targetRecipeName:    " + state.get("targetRecipeName"));
        System.out.println("modificationSummary: " + state.get("modificationSummary"));
        System.out.println("outputSchemaType:    " + state.get("outputSchemaType"));
        System.out.println("persistedRecipePath: " + state.get("persistedRecipePath"));
        System.out.println("recoveryCount:       " + state.get("recoveryCount"));
        System.out.println("executionDecision:   " + state.get("executionDecision"));
        System.out.println("executionPrompt:     " + state.get("executionPrompt"));

        @SuppressWarnings("unchecked")
        List<Map<String, Object>> iterations =
                (List<Map<String, Object>>) state.get("iterations");
        System.out.println("\n── Iterations ("
                + (iterations == null ? 0 : iterations.size()) + ") ──");
        if (iterations != null) {
            for (Map<String, Object> it : iterations) {
                System.out.println("  " + it.get("phase") + " #"
                        + it.get("iteration") + " ("
                        + it.get("outcome") + ")");
            }
        }
        System.out.println("════════════════════════════════════════════════════════════\n");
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
