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

/**
 * End-to-end test of Slartibartfast's FRAMING phase against the
 * real LLM provider. Spawns a Slartibartfast process directly
 * (no Arthur, no Marvin sub-spawn) with a free-text user request
 * and asserts that the FRAMING output:
 * <ul>
 *   <li>produces at least one {@code USER_STATED} criterion</li>
 *   <li>produces at least one {@code INFERRED_*} assumed criterion</li>
 *   <li>every assumed criterion has a non-null rationaleId pointing
 *       at a {@link de.mhus.vance.api.slartibartfast.Rationale} in
 *       the pool</li>
 *   <li>confidence values are in [0.0, 1.0]</li>
 * </ul>
 *
 * <p>The downstream stub phases (CONFIRMING, GATHERING, …) carry
 * the FramedGoal through to DONE without modification, so reading
 * {@code architectState.goal} on the terminated process gives us
 * exactly what FRAMING produced.
 *
 * <p>Uses the {@code essay-slart} kit which contains <em>only</em>
 * manuals — no recipes, no strategies. The Slartibartfast
 * promise is that those get generated; this test verifies the
 * planning side independently of a hand-authored pipeline.
 *
 * <p>Cost: one LLM call per run (~$0.001 on Gemini Flash).
 * Latency: 5-15s typical.
 */
@SpringBootTest(
        classes = VanceBrainApplication.class,
        webEnvironment = SpringBootTest.WebEnvironment.DEFINED_PORT)
@ActiveProfiles("aitest")
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@Tag("llm")
class SlartibartfastFramingLlmTest {

    private static final String TENANT = "acme";
    private static final String PROJECT = "instant-hole-slart";
    private static final String USERNAME = "wile.coyote";

    /** Path to the essay-slart kit fixture. Manuals only — no
     *  recipes; that's the whole point of this test. */
    private static final Path KIT_FIXTURE = Path.of(
                    "..", "kits", "essay-slart")
            .toAbsolutePath().normalize();

    /** Wallclock cap for one Slartibartfast run. FRAMING is one
     *  LLM call (with up to 2 corrective retries); the downstream
     *  stub phases are essentially free. */
    private static final Duration RUN_TIMEOUT = Duration.ofMinutes(2);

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
                .as("essay-slart kit fixture must exist at %s", KIT_FIXTURE).isTrue();

        if (projectService.findByTenantAndName(TENANT, PROJECT).isEmpty()) {
            projectService.create(
                    TENANT, PROJECT, "Slartibartfast framing test",
                    null, null);
        }

        Path scratch = Path.of("target", "ai-test", "essay-slart-kit-source")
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
    void framingProducesStatedAndAssumedCriteriaWithRationales() throws Exception {
        var user = userService.findByTenantAndName(TENANT, USERNAME).orElseThrow();
        var session = sessionService.create(
                TENANT, user.getId(), PROJECT,
                "slart-framing-test", "default", "ai-test", null);

        Map<String, Object> engineParams = new LinkedHashMap<>();
        engineParams.put(SlartibartfastEngine.USER_DESCRIPTION_KEY,
                "Schreib mir ein kurzes Essay im Stil von Douglas Adams "
                        + "über einen depressiven Roboter, der seine Schrauben "
                        + "verloren hat.");
        engineParams.put(SlartibartfastEngine.OUTPUT_SCHEMA_TYPE_KEY,
                "marvin-recipe");
        engineParams.put(SlartibartfastEngine.PLAN_ONLY_KEY, true);

        ThinkProcessDocument process = thinkProcessService.create(
                TENANT, PROJECT, session.getSessionId(),
                "slartibartfast-framing",
                SlartibartfastEngine.NAME, SlartibartfastEngine.VERSION,
                "Slartibartfast FRAMING test",
                "Frame the Adams essay request", /*parentProcessId*/ null,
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
            // CLOSED in the brain corresponds to DONE/STALE/STOPPED
            // close-reasons. We poll on the close having happened
            // and read the architectState afterwards.
            return "CLOSED".equals(status);
        });
        assertThat(done)
                .as("Slartibartfast should reach a terminal status within %s",
                        RUN_TIMEOUT)
                .isTrue();

        Document fresh = readProcess(process.getId());
        @SuppressWarnings("unchecked")
        Map<String, Object> ep = (Map<String, Object>) fresh.get("engineParams");
        assertThat(ep).containsKey(SlartibartfastEngine.STATE_KEY);

        @SuppressWarnings("unchecked")
        Map<String, Object> state = (Map<String, Object>) ep.get(
                SlartibartfastEngine.STATE_KEY);
        printSnapshot(state);

        // This test's subject is the FRAMING phase, which runs very
        // early in the lifecycle and persists its FramedGoal onto the
        // architectState regardless of what happens downstream. We
        // therefore accept any terminal state that carries a framed
        // goal — DONE (the full pipeline succeeded) *or* ESCALATED (a
        // later phase, typically PROPOSING/VALIDATING generating a
        // valid recipe YAML, exhausted its recoveries). Recipe-YAML
        // generation is a separate, model-dependent concern (a weaker
        // model may fail to emit a parseable multi-line promptPrefix)
        // and is exercised by the full-pipeline tests, not here. The
        // goal/criteria assertions below still enforce that FRAMING
        // actually produced its output.
        assertThat(state.get("status"))
                .as("FRAMING produced a valid result; the run reached a terminal "
                        + "state (DONE or ESCALATED). If FAILED with no goal, "
                        + "see failureReason")
                .isIn("DONE", "ESCALATED");

        @SuppressWarnings("unchecked")
        Map<String, Object> goal = (Map<String, Object>) state.get("goal");
        assertThat(goal)
                .as("FRAMING populated architectState.goal").isNotNull();

        @SuppressWarnings("unchecked")
        List<Map<String, Object>> stated = (List<Map<String, Object>>) goal.get("statedCriteria");
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> assumed = (List<Map<String, Object>>) goal.get("assumedCriteria");

        assertThat(stated)
                .as("user stated explicit criteria like 'essay' and 'adams style' — "
                        + "FRAMING should pick at least one up")
                .isNotEmpty();
        assertThat(stated)
                .allSatisfy(c -> {
                    assertThat(c.get("origin")).isEqualTo("USER_STATED");
                    assertThat(c.get("text")).asString().isNotBlank();
                });

        assertThat(assumed)
                .as("the user said 'essay' which implies persistence — "
                        + "FRAMING should infer at least one criterion")
                .isNotEmpty();
        assertThat(assumed)
                .allSatisfy(c -> {
                    String origin = (String) c.get("origin");
                    assertThat(origin)
                            .as("assumed criterion '%s' must have INFERRED_* origin", c.get("text"))
                            .startsWith("INFERRED_");
                    assertThat(c.get("rationaleId"))
                            .as("assumed criterion '%s' must reference a rationale",
                                    c.get("text"))
                            .isNotNull();
                    Number conf = (Number) c.get("confidence");
                    assertThat(conf.doubleValue())
                            .isBetween(0.0, 1.0);
                });

        // Every rationaleId in assumedCriteria resolves to a
        // Rationale entry in the pool — the central audit invariant.
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> rationales = (List<Map<String, Object>>) state.get("rationales");
        assertThat(rationales).isNotEmpty();
        assertThat(assumed).allSatisfy(c -> {
            String rid = (String) c.get("rationaleId");
            assertThat(rationales)
                    .anySatisfy(r -> assertThat(r.get("id")).isEqualTo(rid));
        });

        // PhaseIteration history shows FRAMING completed PASSED (not
        // FAILED). Multiple entries per phase are possible if there
        // were retries, but the last FRAMING entry must be PASSED.
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> iterations = (List<Map<String, Object>>) state.get("iterations");
        Map<String, Object> lastFraming = iterations.stream()
                .filter(it -> "FRAMING".equals(it.get("phase")))
                .reduce((a, b) -> b).orElseThrow();
        assertThat(lastFraming.get("outcome"))
                .as("the last FRAMING iteration must be PASSED for the run "
                        + "to reach DONE")
                .isEqualTo("PASSED");

        // LLM-call audit: at least one FRAMING call recorded with
        // a non-blank promptHash.
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> calls = (List<Map<String, Object>>) state.get("llmCallRecords");
        assertThat(calls)
                .as("auditLlmCalls is true by default — should have at least "
                        + "one FRAMING call recorded")
                .isNotEmpty();
        assertThat(calls)
                .anySatisfy(call -> {
                    assertThat(call.get("phase")).isEqualTo("FRAMING");
                    assertThat(call.get("promptHash")).asString().isNotBlank();
                    assertThat(call.get("modelAlias")).asString().isNotBlank();
                });
    }

    // ──────────────────── helpers ────────────────────

    private Document readProcess(String id) {
        return mongo.getCollection("think_processes")
                .find(Filters.eq("_id", new org.bson.types.ObjectId(id)))
                .first();
    }

    private void printSnapshot(Map<String, Object> state) {
        System.out.println("\n════════════════════════════════════════════════════════════");
        System.out.println("[SlartibartfastFramingLlmTest] architectState snapshot");
        System.out.println("════════════════════════════════════════════════════════════");
        System.out.println("status:       " + state.get("status"));
        System.out.println("runId:        " + state.get("runId"));
        System.out.println("schema-type:  " + state.get("outputSchemaType"));

        @SuppressWarnings("unchecked")
        Map<String, Object> goal = (Map<String, Object>) state.get("goal");
        if (goal != null) {
            System.out.println("\n── FramedGoal ──");
            System.out.println("framed:  " + goal.get("framed"));
            @SuppressWarnings("unchecked")
            List<Map<String, Object>> stated = (List<Map<String, Object>>) goal.get("statedCriteria");
            System.out.println("stated:  " + (stated == null ? 0 : stated.size()));
            if (stated != null) {
                for (Map<String, Object> c : stated) {
                    System.out.println("  • " + c.get("id") + ": " + c.get("text"));
                }
            }
            @SuppressWarnings("unchecked")
            List<Map<String, Object>> assumed = (List<Map<String, Object>>) goal.get("assumedCriteria");
            System.out.println("assumed: " + (assumed == null ? 0 : assumed.size()));
            if (assumed != null) {
                for (Map<String, Object> c : assumed) {
                    System.out.println("  • " + c.get("id") + " [" + c.get("origin")
                            + ", conf=" + c.get("confidence") + "]");
                    System.out.println("    text:      " + c.get("text"));
                    System.out.println("    rationale: " + c.get("rationaleId"));
                }
            }
        }

        @SuppressWarnings("unchecked")
        List<Map<String, Object>> rationales = (List<Map<String, Object>>) state.get("rationales");
        if (rationales != null) {
            System.out.println("\n── Rationales (" + rationales.size() + ") ──");
            for (Map<String, Object> r : rationales) {
                System.out.println("  " + r.get("id") + " @ " + r.get("inferredAt")
                        + ": " + r.get("text"));
            }
        }
        System.out.println("════════════════════════════════════════════════════════════\n");
    }

    private static boolean pollUntil(Duration timeout, java.util.function.BooleanSupplier check)
            throws InterruptedException {
        long deadline = System.nanoTime() + timeout.toNanos();
        while (System.nanoTime() < deadline) {
            if (check.getAsBoolean()) return true;
            Thread.sleep(500);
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
