package de.mhus.vance.aitest;

import static org.assertj.core.api.Assertions.assertThat;

import de.mhus.vance.api.kit.KitImportMode;
import de.mhus.vance.api.kit.KitImportRequestDto;
import de.mhus.vance.api.kit.KitInheritDto;
import de.mhus.vance.brain.VanceBrainApplication;
import de.mhus.vance.brain.kit.KitService;
import de.mhus.vance.brain.tools.ToolDispatcher;
import de.mhus.vance.shared.session.SessionService;
import de.mhus.vance.shared.settings.SettingWriteOrigin;
import de.mhus.vance.shared.thinkprocess.ThinkProcessDocument;
import de.mhus.vance.shared.thinkprocess.ThinkProcessService;
import de.mhus.vance.shared.user.UserService;
import de.mhus.vance.toolpack.ToolInvocationContext;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.Comparator;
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

/**
 * E2E test for the {@code process_spawn} selector-routed default
 * path: a goal with no trigger keywords goes through the selector's
 * stage 2 (semantic LLM routing, {@code specification/public/recipe-routing.md})
 * and must end on the bundled {@code default} recipe (Ford engine) —
 * either as a direct MATCH or via {@code fallbackOnNone=true} after a
 * NONE verdict.
 *
 * <p>The configurable fallback recipe ({@code routing.fallback.recipe},
 * default {@code hactar}) only fires when a trigger WAS observed but
 * no concrete candidate matched after LLM disambiguation — a separate
 * code path, not exercised here.
 *
 * <p>Setup uses the {@code essay-slart} kit which provides ONLY
 * manuals (no project recipes). With no recipe carrying
 * {@code triggers.keywords} and no bundled engine name in the goal
 * text, the deterministic fast-path cannot resolve — the semantic
 * stage decides, and both of its outcomes converge on
 * {@code default} for this plain creative-writing goal.
 *
 * <p>Cost: one LightLlm selector call (stage 2) plus ford-default's
 * spawn LLM cost for the goal.
 */
@SpringBootTest(classes = VanceBrainApplication.class, webEnvironment = SpringBootTest.WebEnvironment.DEFINED_PORT)
@ActiveProfiles("aitest")
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@Tag("llm")
class ProcessCreateDelegateFallbackLlmTest {

    private static final String TENANT = "acme";
    private static final String PROJECT = "instant-hole-delegate-fallback";
    private static final String USERNAME = "wile.coyote";

    /** Manuals-only kit (no project recipes). Forces the selector to
     *  rely on bundled defaults — increases chance of NONE for
     *  essay-shaped tasks. */
    private static final Path KIT_FIXTURE = Path.of("..", "kits", "essay-slart")
            .toAbsolutePath()
            .normalize();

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
    private ToolDispatcher toolDispatcher;

    @Autowired
    private de.mhus.vance.shared.project.ProjectService projectService;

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
            projectService.create(TENANT, PROJECT, "delegate fallback E2E probe", null, null);
        }

        Path scratch = Path.of("target", "ai-test", "delegate-fallback-kit-source")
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
    void delegateWithoutTrigger_spawnsDefaultRecipe() throws Exception {
        // Niche task with no engine name and no recipe-name from the
        // inventory: greeting-card generation. Zero trigger hits put the
        // selector into stage 2 (semantic LLM routing), so the decision
        // is the model's: a plain creative-writing task either MATCHes
        // the bundled `default` recipe directly or comes back as NONE —
        // and fallbackOnNone=true maps the NONE branch onto the same
        // `default` recipe (Ford engine). Either way this goal MUST end
        // on the default Ford path; any other recipe would be a routing
        // misfire worth a red test. The configurable fallback recipe
        // (`routing.fallback.recipe`, default hactar) stays reserved for
        // the trigger-but-no-match case — not exercised here.
        Map<String, Object> result = invokeWithFallback(
                "fallback-spawn",
                "Generate a personalised birthday greeting card text "
                        + "for my colleague Sarah, a software architect "
                        + "specialising in distributed systems. Include "
                        + "an inside joke about CAP theorem, a kind "
                        + "wish for the year ahead, and a closing in "
                        + "her favourite programming language idiom "
                        + "(Rust). About 80-120 words total.");

        printResult(result);

        assertThat(result.get("decision"))
                .as("Zero trigger hits route through stage 2 (semantic LLM "
                        + "routing): MATCH on the default recipe, or NONE "
                        + "into the fallbackOnNone default-recipe path")
                .isIn("NONE", "MATCH");

        Object r = result.get("rationale");
        String rs = r instanceof String s ? s : null;
        assertThat(rs).as("rationale must be present").isNotBlank();

        if ("NONE".equals(result.get("decision"))) {
            @SuppressWarnings("unchecked")
            Map<String, Object> fb = (Map<String, Object>) result.get("fallback");
            assertThat(fb)
                    .as("NONE with fallbackOnNone=true must "
                            + "carry a fallback block describing the "
                            + "default-recipe path")
                    .isNotNull();
            assertThat((String) fb.get("recipe"))
                    .as("No trigger observed → fall through to bundled `default` recipe")
                    .isEqualTo("default");
            assertThat((String) fb.get("source")).contains("default-recipe");
        } else {
            assertThat(result.get("fallback"))
                    .as("A MATCH routes directly — no fallback block expected")
                    .isNull();
        }

        assertThat(result.get("process"))
                .as("Default-recipe path must spawn ford via the bundled `default` recipe")
                .isNotNull();
        @SuppressWarnings("unchecked")
        Map<String, Object> proc = (Map<String, Object>) result.get("process");
        assertThat((String) proc.get("recipe")).isEqualTo("default");
        assertThat((String) proc.get("engine")).isEqualTo("ford");

        exportResult(result);
    }

    /**
     * Persist the routing decision + rationale + (if fallback fired)
     * the generated-recipe metadata to
     * {@code qa/results/ProcessCreateDelegateFallbackLlmTest/<ts>/}.
     */
    private void exportResult(Map<String, Object> result) {
        try {
            Path qa = Path.of("").toAbsolutePath();
            Path results = (qa.getFileName().toString().equals("ai-test") ? qa.getParent() : qa.resolve("qa"))
                    .resolve("results")
                    .resolve("ProcessCreateDelegateFallbackLlmTest")
                    .resolve(LocalDateTime.now().format(DateTimeFormatter.ofPattern("yyyy-MM-dd_HH-mm-ss")));
            Files.createDirectories(results);

            StringBuilder s = new StringBuilder();
            s.append("Test:      ProcessCreateDelegateFallbackLlmTest\n");
            s.append("Tenant:    ").append(TENANT).append('\n');
            s.append("Project:   ").append(PROJECT).append('\n');
            s.append("Decision:  ").append(result.get("decision")).append('\n');
            s.append("Recipe:    ").append(result.get("recipe")).append('\n');
            s.append("Engine:    ").append(result.get("engine")).append('\n');
            s.append("\n## Rationale\n\n").append(result.get("rationale")).append('\n');
            if (result.get("fallback") instanceof Map<?, ?> fb) {
                s.append("\n## Fallback (routing.fallback.recipe)\n\n");
                for (Map.Entry<?, ?> e : fb.entrySet()) {
                    s.append("- ")
                            .append(e.getKey())
                            .append(": ")
                            .append(e.getValue())
                            .append('\n');
                }
            }
            if (result.get("process") instanceof Map<?, ?> p) {
                s.append("\n## Spawned process\n\n");
                for (Map.Entry<?, ?> e : p.entrySet()) {
                    s.append("- ")
                            .append(e.getKey())
                            .append(": ")
                            .append(e.getValue())
                            .append('\n');
                }
            }
            Files.writeString(results.resolve("_summary.md"), s.toString(), StandardCharsets.UTF_8);
            System.out.println("[ProcessCreateDelegateFallbackLlmTest] result exported to " + results.toAbsolutePath());
        } catch (IOException e) {
            System.err.println("[ProcessCreateDelegateFallbackLlmTest] export failed: " + e);
        }
    }

    // ──────────────────── tool-invoke helpers ────────────────────

    private Map<String, Object> invokeWithFallback(String name, String task) throws Exception {
        ToolInvocationContext ctx = bootstrapCtx();
        Map<String, Object> params = new LinkedHashMap<>();
        params.put("name", name);
        params.put("task", task);
        params.put("fallbackOnNone", true);
        return toolDispatcher.invoke("process_spawn", params, ctx);
    }

    private ToolInvocationContext bootstrapCtx() throws Exception {
        var user = userService.findByTenantAndName(TENANT, USERNAME).orElseThrow();
        var session = sessionService.create(
                TENANT, user.getId(), PROJECT, "delegate-fallback-session", "default", "ai-test", null);

        ThinkProcessDocument caller = thinkProcessService.create(
                TENANT,
                PROJECT,
                session.getSessionId(),
                "delegate-fallback-caller-" + System.nanoTime(),
                "arthur",
                "1.0",
                "Delegate fallback probe caller",
                "Caller stub for tool dispatch.",
                /*parentProcessId*/ null,
                Map.of(), /*recipeName*/
                null,
                /*promptOverride*/ null,
                /*promptOverrideAppend*/ null,
                /*promptMode*/ null, /*dataRelayCorrectionOverride*/
                null,
                /*allowedToolsOverride*/ null,
                /*connectionProfile*/ null,
                /*defaultActiveSkills*/ List.of(),
                /*allowedSkillsOverride*/ null);

        return new ToolInvocationContext(TENANT, PROJECT, session.getSessionId(), caller.getId(), user.getId());
    }

    @SuppressWarnings("unchecked")
    private static void printResult(Map<String, Object> result) {
        System.out.println("\n[Delegate-Fallback]");
        System.out.println("  decision:  " + result.get("decision"));
        System.out.println("  recipe:    " + result.get("recipe"));
        System.out.println("  engine:    " + result.get("engine"));
        System.out.println("  rationale: " + result.get("rationale"));
        Object fb = result.get("fallback");
        if (fb instanceof Map<?, ?> fbm) {
            System.out.println("  fallback.recipe: " + fbm.get("recipe"));
            System.out.println("  fallback.source: " + fbm.get("source"));
        }
        Object proc = result.get("process");
        if (proc instanceof Map<?, ?> p) {
            System.out.println("  process.name:   " + p.get("name"));
            System.out.println("  process.engine: " + p.get("engine"));
            System.out.println("  process.recipe: " + p.get("recipe"));
            System.out.println("  process.status: " + p.get("status"));
        }
    }

    private Document findOne(String coll, org.bson.conversions.Bson filter) {
        return mongo.getCollection(coll).find(filter).first();
    }

    private static void copyTree(Path src, Path dst) throws IOException {
        if (Files.exists(dst)) {
            try (Stream<Path> walk = Files.walk(dst)) {
                walk.sorted(Comparator.reverseOrder()).forEach(p -> {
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
