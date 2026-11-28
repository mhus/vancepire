package de.mhus.vance.aitest;

import static org.assertj.core.api.Assertions.assertThat;

import com.mongodb.client.model.Filters;
import de.mhus.vance.shared.settings.SettingWriteOrigin;
import de.mhus.vance.api.kit.KitImportMode;
import de.mhus.vance.api.kit.KitImportRequestDto;
import de.mhus.vance.api.kit.KitInheritDto;
import de.mhus.vance.brain.VanceBrainApplication;
import de.mhus.vance.brain.kit.KitService;
import de.mhus.vance.brain.tools.ToolDispatcher;
import de.mhus.vance.toolpack.ToolInvocationContext;
import de.mhus.vance.shared.session.SessionService;
import de.mhus.vance.shared.thinkprocess.ThinkProcessDocument;
import de.mhus.vance.shared.thinkprocess.ThinkProcessService;
import de.mhus.vance.shared.user.UserService;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;
import org.bson.Document;
import org.junit.jupiter.api.AfterAll;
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
 * End-to-end probe for {@code process_spawn}'s selector-routed mode
 * (i.e. spawn without an explicit {@code recipe} param). Exercises the
 * selector LLM-call against the real provider and verifies that
 * (a) a clearly-matching task spawns the expected recipe,
 * (b) a non-matching task returns NONE without spawn.
 *
 * <p>Cost: 2 selector LLM calls (~$0.001 on Gemini Flash). Latency
 * ~3-4s per call.
 *
 * <p>The MATCH scenario also confirms the spawn-handoff to
 * {@code ProcessCreateTool} works — a fresh Marvin process is
 * created. We do NOT wait for Marvin to run the pipeline (that's a
 * different test); we only check that the spawn happened.
 */
@SpringBootTest(
        classes = VanceBrainApplication.class,
        webEnvironment = SpringBootTest.WebEnvironment.DEFINED_PORT)
@ActiveProfiles("aitest")
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@Tag("llm")
class ProcessCreateDelegateLlmTest {

    private static final String TENANT = "acme";
    private static final String PROJECT = "instant-hole-delegate";
    private static final String USERNAME = "wile.coyote";

    private static final Path KIT_FIXTURE = Path.of(
                    "..", "kits", "essay")
            .toAbsolutePath().normalize();

    @Autowired private MongoTemplate mongo;
    @Autowired private KitService kitService;
    @Autowired private SessionService sessionService;
    @Autowired private UserService userService;
    @Autowired private ThinkProcessService thinkProcessService;
    @Autowired private ToolDispatcher toolDispatcher;
    @Autowired private de.mhus.vance.shared.project.ProjectService projectService;

    /** Per-scenario record collected across the 4 @Test methods, dumped
     *  by {@link #exportAllScenarios()} so the routing decisions of a
     *  whole run land in one place. */
    private final List<Map<String, Object>> scenarioLog = new ArrayList<>();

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
                    TENANT, PROJECT, "process_create_delegate probe",
                    null, null);
        }

        Path scratch = Path.of("target", "ai-test", "delegate-essay-kit-source")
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
    void clearEssayTask_matchesEssayPipeline() throws Exception {
        Map<String, Object> result = invokeDelegate(
                "essay-spawn",
                "Schreib mir ein kurzes Essay im Stil von Douglas Adams "
                        + "über einen depressiven Roboter, der seine "
                        + "Schrauben verloren hat.");

        printResult("clearEssayTask", result);

        assertThat(result.get("decision"))
                .as("Should match an essay-shaped recipe")
                .isEqualTo("MATCH");
        assertThat((String) result.get("recipe"))
                .as("essay-shaped task should pick essay-pipeline (or a "
                        + "similar essay/chapter recipe)")
                .containsAnyOf("essay", "outline_loop", "chapter_loop");

        assertThat(result.get("process"))
                .as("MATCH must include spawn metadata")
                .isNotNull();
    }

    @Test
    void deeplyAmbiguousTask_landsInPlausibleZone() throws Exception {
        // The Slart UC3 scenario: a request so vague that "creative
        // interpretation" is unavoidable. Slart's PROPOSING fell
        // into Pattern-Bleed (cooking-recipe fantasy with
        // "ingredients & steps"). The selector should land
        // somewhere semantically *plausible* — either NONE or a
        // creative-composition recipe (essay/outline/aggregator are
        // legit interpretations of "make something nice with
        // notes"). What it must NOT do is jump to a fundamentally
        // unrelated domain (code-analysis, web-research,
        // quick-lookup) — that would be the structural Bleed.
        Map<String, Object> result = invokeDelegate(
                "ambiguous-spawn",
                "Mach mir was Schönes mit den Notizen aus dem Project.");

        printResult("deeplyAmbiguousTask", result);

        String decision = (String) result.get("decision");
        if ("MATCH".equals(decision)) {
            String recipe = (String) result.get("recipe");
            // Hard rejects: domains that have nothing to do with
            // "make something pretty out of notes". Picking these
            // would mean the selector latched onto a surface keyword
            // and ignored the intent.
            assertThat(recipe)
                    .as("Ambiguous task must NOT match an unrelated "
                            + "domain (code-analysis, web-research, "
                            + "quick-lookup). Got: " + recipe)
                    .isNotIn("analyze", "code-read", "web-research",
                            "quick-lookup");
        } else {
            assertThat(decision).isEqualTo("NONE");
        }
        assertThat(result.get("rationale"))
                .as("rationale must always be present")
                .isNotNull();
    }

    @Test
    void offTopicTask_returnsNoneOrPlausibleFallback() throws Exception {
        // The qa/essay kit has only essay-themed recipes. A
        // code-analysis task should either:
        //   - return NONE (best outcome — selector recognises mismatch), or
        //   - pick a generic recipe that happens to be in the bundled
        //     defaults catalog (e.g. `analyze`, `default`). Both are
        //     acceptable; what we DO NOT want is a stubborn match on
        //     `essay-pipeline` (Pattern-Bleed).
        Map<String, Object> result = invokeDelegate(
                "code-analysis-spawn",
                "Analyze the Vance Java codebase and find class fields "
                        + "that may be null but are not annotated with "
                        + "@Nullable. Produce a report.");

        printResult("offTopicTask", result);

        String decision = (String) result.get("decision");
        if ("MATCH".equals(decision)) {
            String recipe = (String) result.get("recipe");
            assertThat(recipe)
                    .as("Code-analysis task must NOT match an essay recipe — "
                            + "that would be Pattern-Bleed. Got: " + recipe)
                    .isNotIn("essay-pipeline", "outline_loop", "chapter_loop",
                            "aggregator_run", "aggregator", "writer",
                            "creative_writer", "lector");
        } else {
            assertThat(decision).isEqualTo("NONE");
            assertThat(result.get("rationale"))
                    .as("NONE rationale must be present")
                    .isNotNull();
        }
    }

    @Test
    void deeplyAmbiguousTask_withoutFallback_returnsNoneCleanly() throws Exception {
        // Same UC3 task as deeplyAmbiguousTask_landsInPlausibleZone,
        // but with fallbackOnNone=false. Whatever the selector
        // decides, no Slart spawn should ever happen — the tool
        // becomes pure-routing only.
        ToolInvocationContext ctx = bootstrapCtx();
        Map<String, Object> params = new LinkedHashMap<>();
        params.put("name", "ambiguous-no-fallback");
        params.put("task", "Mach mir was Schönes mit den Notizen aus dem Project.");
        params.put("fallbackOnNone", false);

        Map<String, Object> result = toolDispatcher.invoke(
                "process_spawn", params, ctx);
        printResult("ambiguousNoFallback", result);

        // Assert: no fallback block in output, regardless of decision.
        assertThat(result).doesNotContainKey("fallback");
    }

    // ──────────────────── tool-invoke helpers ────────────────────

    private Map<String, Object> invokeDelegate(String name, String task)
            throws Exception {
        ToolInvocationContext ctx = bootstrapCtx();
        Map<String, Object> params = new LinkedHashMap<>();
        params.put("name", name);
        params.put("task", task);
        // Default the existing tests to no-fallback so the LLM-call
        // count stays stable (no surprise Slart spawns in fast probes).
        params.put("fallbackOnNone", false);
        return toolDispatcher.invoke("process_spawn", params, ctx);
    }

    /**
     * Builds a tool-invocation context as if a real chat-process were
     * calling the tool. We need a session and a caller process — the
     * selector reads model preferences from the caller via
     * {@code ChatBehaviorBuilder.fromProcess}.
     */
    private ToolInvocationContext bootstrapCtx() throws Exception {
        var user = userService.findByTenantAndName(TENANT, USERNAME).orElseThrow();
        var session = sessionService.create(
                TENANT, user.getId(), PROJECT,
                "delegate-probe-session", "default", "ai-test", null);

        ThinkProcessDocument caller = thinkProcessService.create(
                TENANT, PROJECT, session.getSessionId(),
                "delegate-caller-" + System.nanoTime(),
                "arthur", "1.0",
                "Delegate probe caller",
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

    @SuppressWarnings("unchecked")
    private void printResult(String label, Map<String, Object> result) {
        System.out.println("\n[Delegate:" + label + "]");
        System.out.println("  decision:  " + result.get("decision"));
        System.out.println("  recipe:    " + result.get("recipe"));
        System.out.println("  engine:    " + result.get("engine"));
        System.out.println("  rationale: " + result.get("rationale"));
        Object proc = result.get("process");
        if (proc instanceof Map<?, ?> p) {
            System.out.println("  process.id:     " + p.get("id"));
            System.out.println("  process.engine: " + p.get("engine"));
            System.out.println("  process.status: " + p.get("status"));
        }
        // Capture for the scenario export.
        Map<String, Object> entry = new LinkedHashMap<>();
        entry.put("label", label);
        entry.put("decision", result.get("decision"));
        entry.put("recipe", result.get("recipe"));
        entry.put("engine", result.get("engine"));
        entry.put("rationale", result.get("rationale"));
        entry.put("process", result.get("process"));
        scenarioLog.add(entry);

        // Rationale-substance: every selector decision must come with a
        // real explanation, not just "OK" or "yes". The LLM is asked
        // for it explicitly in the prompt; an empty/short rationale is
        // a regression in the selector prompt.
        Object r = result.get("rationale");
        String rs = r instanceof String s ? s : null;
        assertThat(LlmReplyAssertions.wordCount(rs))
                .as("[%s] rationale must be ≥ 5 words (substantive "
                        + "explanation of the routing decision). Got: '%s'",
                        label, rs)
                .isGreaterThanOrEqualTo(5);
    }

    @AfterAll
    void exportAllScenarios() {
        try {
            Path qa = Path.of("").toAbsolutePath();
            Path results = (qa.getFileName().toString().equals("ai-test")
                    ? qa.getParent() : qa.resolve("qa"))
                    .resolve("results")
                    .resolve("ProcessCreateDelegateLlmTest")
                    .resolve(LocalDateTime.now().format(
                            DateTimeFormatter.ofPattern("yyyy-MM-dd_HH-mm-ss")));
            Files.createDirectories(results);

            StringBuilder summary = new StringBuilder();
            summary.append("Test:    ProcessCreateDelegateLlmTest\n");
            summary.append("Tenant:  ").append(TENANT).append('\n');
            summary.append("Project: ").append(PROJECT).append('\n');
            summary.append("Scenarios observed: ").append(scenarioLog.size())
                    .append("\n\n── Per-scenario routing decisions ──\n");
            int idx = 0;
            for (Map<String, Object> e : scenarioLog) {
                String label = String.valueOf(e.get("label"));
                summary.append(String.format(
                        "  [%-30s] decision=%-6s recipe=%-25s engine=%s%n",
                        label,
                        e.get("decision"),
                        String.valueOf(e.get("recipe")),
                        e.get("engine")));
                String safe = label.replaceAll("[^A-Za-z0-9]+", "-")
                        .replaceAll("^-|-$", "");
                String filename = String.format("%02d-%s.md", idx++, safe);
                StringBuilder body = new StringBuilder();
                body.append("# ").append(label).append("\n\n");
                body.append("- decision:  ").append(e.get("decision")).append('\n');
                body.append("- recipe:    ").append(e.get("recipe")).append('\n');
                body.append("- engine:    ").append(e.get("engine")).append('\n');
                body.append("- rationale: ").append(e.get("rationale")).append('\n');
                if (e.get("process") instanceof Map<?, ?> p) {
                    body.append("\n## Spawned process\n\n");
                    for (Map.Entry<?, ?> pe : p.entrySet()) {
                        body.append("- ").append(pe.getKey()).append(": ")
                                .append(pe.getValue()).append('\n');
                    }
                }
                Files.writeString(results.resolve(filename),
                        body.toString(), StandardCharsets.UTF_8);
            }
            Files.writeString(results.resolve("_summary.txt"),
                    summary.toString(), StandardCharsets.UTF_8);
            System.out.println("[ProcessCreateDelegateLlmTest] result exported to "
                    + results.toAbsolutePath());
        } catch (IOException e) {
            System.err.println("[ProcessCreateDelegateLlmTest] export failed: " + e);
        }
    }

    private Document findOne(String coll, org.bson.conversions.Bson filter) {
        return mongo.getCollection(coll).find(filter).first();
    }

    private static void copyTree(Path src, Path dst) throws IOException {
        if (Files.exists(dst)) {
            try (Stream<Path> walk = Files.walk(dst)) {
                walk.sorted(Comparator.reverseOrder())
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
