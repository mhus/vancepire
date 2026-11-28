package de.mhus.vance.aitest;

import static org.assertj.core.api.Assertions.assertThat;

import de.mhus.vance.brain.VanceBrainApplication;
import de.mhus.vance.brain.tools.ToolDispatcher;
import de.mhus.vance.shared.session.SessionService;
import de.mhus.vance.shared.thinkprocess.ThinkProcessDocument;
import de.mhus.vance.shared.thinkprocess.ThinkProcessService;
import de.mhus.vance.shared.user.UserService;
import de.mhus.vance.toolpack.ToolInvocationContext;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

/**
 * End-to-end probe for {@code RecipeSelectorService}'s semantic routing
 * over the BUNDLED recipe inventory (no kit — {@code python},
 * {@code creator}, {@code default}, {@code coding}, … are always present
 * via the cascade). It exercises the real selector LLM call and the
 * trigger fast-path against the failure mode we know: the former blind
 * recipe-NAME match routed any goal that merely mentioned a recipe name
 * as content to that recipe. The canonical break was "a mindmap ABOUT
 * python" → python recipe (whose ford worker lacks {@code doc_write}).
 *
 * <p>Each {@code @Test} is one delegation request against the same booted
 * brain (PER_CLASS) — several requests in sequence with different
 * questions, mixing content-collision cases with genuine-intent cases:
 *
 * <ol>
 *   <li><b>Content collision (python):</b> a mindmap that names Python as
 *       subject content must NOT route to the {@code python} recipe.</li>
 *   <li><b>Genuine intent (python):</b> "write and run a python script"
 *       must route to {@code python} (curated trigger fast-path).</li>
 *   <li><b>Content collision (coding):</b> "explain what 'coding' means"
 *       must NOT route to the {@code coding} worker recipe.</li>
 *   <li><b>General authoring:</b> a plain summary document must NOT route
 *       to a code/execution specialist.</li>
 * </ol>
 *
 * <p>We invoke {@code process_spawn} in selector-routed mode
 * ({@code fallbackOnNone=false} → pure routing, no child spawn) and read
 * the {@code decision}/{@code recipe}. A NONE verdict is acceptable
 * everywhere (the caller then falls back to {@code default}); the hard
 * assertion is always "did NOT route to the wrong specialist by name".
 *
 * <p>Cost: ~3 selector LLM calls (the genuine-python case hits the
 * deterministic trigger fast-path, no LLM).
 */
@SpringBootTest(
        classes = VanceBrainApplication.class,
        webEnvironment = SpringBootTest.WebEnvironment.DEFINED_PORT)
@ActiveProfiles("aitest")
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@Tag("llm")
class RecipeRoutingSemanticLlmTest {

    private static final String TENANT = "acme";
    private static final String PROJECT = "instant-hole-routing";
    private static final String USERNAME = "wile.coyote";

    @Autowired private SessionService sessionService;
    @Autowired private UserService userService;
    @Autowired private ThinkProcessService thinkProcessService;
    @Autowired private ToolDispatcher toolDispatcher;
    @Autowired private de.mhus.vance.shared.project.ProjectService projectService;

    private final List<Map<String, Object>> scenarioLog = new ArrayList<>();

    @DynamicPropertySource
    static void mongoProperties(DynamicPropertyRegistry registry) {
        AbstractAiTest.wipeAiTestArtifacts();
        MongoFixture.start();
        registry.add("spring.mongodb.uri", MongoFixture::uri);
        registry.add("spring.mongodb.database", () -> MongoFixture.DATABASE);
    }

    @BeforeAll
    void setUp() {
        if (projectService.findByTenantAndName(TENANT, PROJECT).isEmpty()) {
            projectService.create(TENANT, PROJECT, "recipe-routing probe", null, null);
        }
    }

    @Test
    void mindmapAboutPython_neverRoutesToPythonRecipe() throws Exception {
        // THE bug: "python" appears only as subject content of a mindmap.
        // The blind name match used to route this to the python recipe,
        // whose ford worker then lacked doc_write. Semantic routing must
        // send it to a document-authoring recipe (or NONE → default) — but
        // never to python.
        Map<String, Object> result = invokeDelegate(
                "mindmap-langs",
                "Erstelle eine Mindmap zu Programmiersprachen mit den Ästen "
                        + "Python, Java und Scala und speichere sie als "
                        + "Dokument unter `notes/languages.md`.");

        printResult("mindmapAboutPython", result);
        assertNotRoutedTo(result, "python",
                "a mindmap that only MENTIONS Python as content");
    }

    @Test
    void pythonExecutionIntent_routesToPython() throws Exception {
        // Genuine execution intent — the curated 'python skript' trigger
        // (or the semantic stage) must route to the python recipe. This is
        // the counterpart to the collision case: same word, real intent.
        Map<String, Object> result = invokeDelegate(
                "python-primes",
                "Schreib ein Python-Skript, das die ersten zehn Primzahlen "
                        + "berechnet, und führe es aus.");

        printResult("pythonExecutionIntent", result);
        String decision = (String) result.get("decision");
        String recipe = (String) result.get("recipe");
        // MATCH→python is the expected outcome; NONE is tolerated (falls
        // back to default, which can still run python via exec) but is a
        // weaker result, so we only hard-fail on a WRONG specialist match.
        if ("MATCH".equals(decision)) {
            assertThat(recipe)
                    .as("a real 'write and run python' task should route to "
                            + "the python recipe. Got: " + recipe)
                    .isEqualTo("python");
        }
    }

    @Test
    void codingConceptQuestion_neverRoutesToCodingRecipe() throws Exception {
        // Second collision: 'coding' is a recipe name (Frankie coding
        // worker), but here it is the SUBJECT of an explanation, not a
        // coding task. Must not route to the coding worker.
        Map<String, Object> result = invokeDelegate(
                "coding-concept",
                "Erkläre mir in ein paar Sätzen, was der Begriff „Coding“ "
                        + "eigentlich bedeutet und woher er kommt.");

        printResult("codingConceptQuestion", result);
        assertNotRoutedTo(result, "coding",
                "a question that only EXPLAINS the word 'coding'");
    }

    @Test
    void plainSummaryDocument_neverRoutesToCodeSpecialist() throws Exception {
        // General authoring with no recipe-name collision at all: must not
        // be dragged into a code/execution specialist. NONE (→ default) or
        // a general/authoring recipe are both fine.
        Map<String, Object> result = invokeDelegate(
                "lisbon-summary",
                "Schreib mir eine kurze Zusammenfassung über die Geschichte "
                        + "von Lissabon als Dokument.");

        printResult("plainSummaryDocument", result);
        String decision = (String) result.get("decision");
        if ("MATCH".equals(decision)) {
            assertThat((String) result.get("recipe"))
                    .as("a plain history summary must not route to a code/"
                            + "execution specialist. Got: " + result.get("recipe"))
                    .isNotIn("python", "coding", "code-read", "code-review");
        }
    }

    // ──────────────────── helpers ────────────────────

    /** Asserts the selector did not route to {@code forbiddenRecipe}. A
     *  MATCH on another recipe or a NONE verdict both pass; only a MATCH
     *  on the forbidden recipe fails. */
    private void assertNotRoutedTo(
            Map<String, Object> result, String forbiddenRecipe, String because) {
        String decision = (String) result.get("decision");
        String recipe = (String) result.get("recipe");
        if ("MATCH".equals(decision)) {
            assertThat(recipe)
                    .as("%s must not blind-route to the '%s' recipe. Got: %s",
                            because, forbiddenRecipe, recipe)
                    .isNotEqualTo(forbiddenRecipe);
        }
        // NONE is acceptable: the caller falls back to the default recipe.
    }

    private Map<String, Object> invokeDelegate(String name, String task) throws Exception {
        ToolInvocationContext ctx = bootstrapCtx();
        Map<String, Object> params = new LinkedHashMap<>();
        params.put("name", name);
        params.put("task", task);
        params.put("fallbackOnNone", false); // pure routing — no child spawn
        return toolDispatcher.invoke("process_spawn", params, ctx);
    }

    /** Builds a caller context as if a chat-process were invoking the
     *  tool — the selector reads model preferences from the caller. */
    private ToolInvocationContext bootstrapCtx() throws Exception {
        var user = userService.findByTenantAndName(TENANT, USERNAME).orElseThrow();
        var session = sessionService.create(
                TENANT, user.getId(), PROJECT,
                "routing-probe-session", "default", "ai-test", null);
        ThinkProcessDocument caller = thinkProcessService.create(
                TENANT, PROJECT, session.getSessionId(),
                "routing-caller-" + System.nanoTime(),
                "arthur", "1.0",
                "Routing probe caller",
                "Caller stub for tool dispatch.",
                /*parentProcessId*/ null,
                Map.of(), /*recipeName*/ null,
                /*promptOverride*/ null,
                /*promptOverrideAppend*/ null,
                /*promptMode*/ null, /*dataRelayCorrectionOverride*/ null,
                /*allowedToolsOverride*/ null,
                /*connectionProfile*/ null,
                /*defaultActiveSkills*/ List.of(),
                /*allowedSkillsOverride*/ null);
        return new ToolInvocationContext(
                TENANT, PROJECT, session.getSessionId(),
                caller.getId(), user.getId());
    }

    private void printResult(String label, Map<String, Object> result) {
        System.out.println("\n[Routing:" + label + "]");
        System.out.println("  decision:  " + result.get("decision"));
        System.out.println("  recipe:    " + result.get("recipe"));
        System.out.println("  engine:    " + result.get("engine"));
        System.out.println("  rationale: " + result.get("rationale"));
        Map<String, Object> entry = new LinkedHashMap<>();
        entry.put("label", label);
        entry.put("decision", result.get("decision"));
        entry.put("recipe", result.get("recipe"));
        entry.put("rationale", result.get("rationale"));
        scenarioLog.add(entry);
    }

    @AfterAll
    void dumpScenarios() {
        System.out.println("\n── RecipeRoutingSemanticLlmTest routing decisions ──");
        for (Map<String, Object> e : scenarioLog) {
            System.out.printf("  [%-24s] decision=%-6s recipe=%s%n",
                    e.get("label"), e.get("decision"), e.get("recipe"));
        }
    }
}
