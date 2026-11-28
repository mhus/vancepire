package de.mhus.vance.aitest;

import static org.assertj.core.api.Assertions.assertThat;

import com.mongodb.client.model.Filters;
import de.mhus.vance.brain.VanceBrainApplication;
import de.mhus.vance.brain.ai.light.LightLlmRequest;
import de.mhus.vance.brain.ai.light.LightLlmService;
import de.mhus.vance.brain.benjy.BenjyEngine;
import de.mhus.vance.brain.enginemessage.EngineMessageRouter;
import de.mhus.vance.brain.recipe.AppliedRecipe;
import de.mhus.vance.brain.recipe.RecipeResolver;
import de.mhus.vance.brain.thinkengine.ThinkEngine;
import de.mhus.vance.brain.thinkengine.ThinkEngineService;
import de.mhus.vance.brain.tools.runner.RunnerWork;
import de.mhus.vance.shared.document.DocumentService;
import de.mhus.vance.shared.keystore.KeyService;
import de.mhus.vance.shared.permission.WriteActor;
import de.mhus.vance.shared.session.SessionService;
import de.mhus.vance.shared.thinkprocess.PendingMessageDocument;
import de.mhus.vance.shared.thinkprocess.PendingMessageType;
import de.mhus.vance.shared.thinkprocess.ThinkProcessDocument;
import de.mhus.vance.shared.thinkprocess.ThinkProcessService;
import de.mhus.vance.shared.user.UserService;
import de.mhus.vance.toolpack.ToolInvocationContext;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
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
 * End-to-end run of the Benjy engine on a real task with real models
 * (planning/archive/benjy-engine.md): interpret → items → Ford doers →
 * mechanical check → evaluate → reflect → DONE, plus an LLM judge that
 * independently verifies the result against the acceptance criteria.
 *
 * <p>Benjy is the engine-agency counterpart to Frankie — the whole
 * point is that a chain of schema-bound LightLm controller calls plus
 * focused one-item workers produces a verified artifact. This test
 * exercises exactly that chain against the configured provider: the
 * acceptance is threefold.
 * <ol>
 *   <li><b>Mechanical:</b> the process closes DONE, the two files exist
 *       in the shared RootDir on the runner, and {@code python3
 *       test_greet.py} run by the TEST (not by Benjy) exits 0 with the
 *       expected output — ground truth, no model involved.</li>
 *   <li><b>Structural:</b> at least one Ford doer process was spawned
 *       with Benjy as parent (the delegation actually happened), the
 *       persisted {@code benjyState} shows all criteria passed, and
 *       the journal produced chat entries.</li>
 *   <li><b>Judged:</b> an independent LightLlm call (own internal
 *       judge recipe, seeded at the tenant layer) sees the task, the
 *       criteria, the produced files and the test output, and answers
 *       {@code achieved: "yes"} — the result satisfies the acceptance
 *       criteria, not just the mechanics.</li>
 * </ol>
 *
 * <p>LLM-tagged: real model calls, real tokens. Runs only via
 * {@code scripts/qa.sh BenjyCodingAiTest} (creds active) or {@code scripts/qa.sh all}.
 */
@SpringBootTest(classes = VanceBrainApplication.class, webEnvironment = SpringBootTest.WebEnvironment.DEFINED_PORT)
@ActiveProfiles("aitest")
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@Tag("llm")
class BenjyCodingAiTest {

    private static final String TENANT = "acme";
    private static final String VANCE_SYSTEM_PROJECT = "_tenant";
    private static final String PROJECT = "instant-hole";
    private static final String USERNAME = "wile.coyote";

    /** Judge recipe — internal, consumed via LightLlmService. */
    private static final String JUDGE_RECIPE = "benjy-judge-test";

    private static final String JUDGE_RECIPE_YAML = """
            description: |
              TEST-ONLY internal judge for the Benjy E2E test. Decides
              whether the produced artifact satisfies the task's
              acceptance criteria — independent of Benjy's own
              evaluation.
            engine: jeltz
            internal: true
            params:
              model: default:analyze,default:fast
              maxAttempts: 2
              temperature: 0.0
            promptPrefix: |
              You are an independent judge. The user message contains:
              the original task, the acceptance criteria, the produced
              files, and the output of running the test file. Decide
              whether the artifact satisfies the acceptance criteria.

              Reply with exactly ONE JSON object, no prose, no markdown
              fences:

                  { "achieved": "yes | partially | no",
                    "reasons": ["one short reason each"] }

              "yes" only if every acceptance criterion is met by the
              evidence. Weigh the actual file contents and the test
              output — claims without evidence do not count.
            """;

    /** The real task Benjy has to orchestrate end-to-end. */
    private static final String TASK = """
            Create a small Python module in the workspace:

            1. A file `greet.py` containing a function `greet(name)` that
               returns the string 'Hello, <name>!' — for example,
               greet('World') == 'Hello, World!'.
            2. A file `test_greet.py` that imports greet and asserts:
               greet('World') == 'Hello, World!',
               greet('') == 'Hello, !',
               greet('Vance') == 'Hello, Vance!'.
               When all assertions pass, the script prints
               'ALL TESTS PASSED' and exits with code 0.

            Run the tests — everything must pass.
            """;

    /** Generous: several Ford turns with file tools + ~6 controller calls. */
    private static final Duration RUN_TIMEOUT = Duration.ofSeconds(480);

    @Autowired
    private DocumentService documentService;

    @Autowired
    private SessionService sessionService;

    @Autowired
    private UserService userService;

    @Autowired
    private ThinkProcessService thinkProcessService;

    @Autowired
    private ThinkEngineService thinkEngineService;

    @Autowired
    private RecipeResolver recipeResolver;

    @Autowired
    private LightLlmService lightLlmService;

    @Autowired
    private RunnerWork runner;

    @Autowired
    private KeyService keyService;

    @Autowired
    private EngineMessageRouter engineMessageRouter;

    @Autowired
    private MongoTemplate mongo;

    @DynamicPropertySource
    static void mongoProperties(DynamicPropertyRegistry registry) {
        AbstractAiTest.wipeAiTestArtifacts();
        MongoFixture.start();
        registry.add("spring.mongodb.uri", MongoFixture::uri);
        registry.add("spring.mongodb.database", () -> MongoFixture.DATABASE);
        InProcessRunner.configure(registry);
    }

    @BeforeAll
    void setUp() {
        InProcessRunner.trust(keyService);
        // Seed the judge recipe at the tenant layer so the LightLm
        // cascade (project -> _tenant -> bundled) resolves it.
        documentService.createText(
                TENANT,
                VANCE_SYSTEM_PROJECT,
                "_vance/recipes/" + JUDGE_RECIPE + ".yaml",
                /*title*/ null, /*tags*/
                null,
                JUDGE_RECIPE_YAML,
                /*createdBy*/ null,
                WriteActor.SYSTEM);
    }

    @Test
    void benjyOrchestratesRealTask_judgeConfirms() throws Exception {
        var user = userService.findByTenantAndName(TENANT, USERNAME).orElseThrow();
        var session =
                sessionService.create(TENANT, user.getId(), PROJECT, "benjy-e2e-test", "default", "ai-test", null);

        // Named RootDir with deleteOnCreatorClose=false: the artifacts must
        // survive Benjy's DONE-close (a process-owned temp RootDir is disposed
        // when its creator closes — the judge and the mechanical asserts need
        // the files afterwards).
        ToolInvocationContext runnerCtx =
                new ToolInvocationContext(TENANT, PROJECT, session.getSessionId(), null, USERNAME);
        String workDir = (String) runner.call(
                        runnerCtx,
                        "root.create",
                        Map.of("type", "temp", "creatorProcessId", session.getSessionId(), "label", "benjy-e2e"))
                .get("dirName");
        ThinkProcessDocument benjy = spawnBenjy(session.getSessionId(), workDir);
        String benjyId = benjy.getId();

        // ── 1. Run to DONE. Benjy's whole chain runs asynchronously on
        //        lanes (controller calls, doer spawns, worker replies) —
        //        poll the persisted row like any observer would.
        boolean done = pollUntil(RUN_TIMEOUT, () -> {
            Document row = mongo.getCollection("think_processes")
                    .find(Filters.eq("_id", new org.bson.types.ObjectId(benjyId)))
                    .first();
            return row != null && "CLOSED".equals(row.getString("status"));
        });
        Document finalRow = mongo.getCollection("think_processes")
                .find(Filters.eq("_id", new org.bson.types.ObjectId(benjyId)))
                .first();
        assertThat(done)
                .as(
                        "Benjy should close within %s. Last status=%s, state=%s",
                        RUN_TIMEOUT,
                        finalRow == null ? "?" : finalRow.getString("status"),
                        finalRow == null ? "?" : finalRow.get("engineParams"))
                .isTrue();
        assertThat(finalRow.getString("closeReason"))
                .as("Benjy must close DONE — BLOCKED/INCOMPLETE means the "
                        + "orchestration failed; inspect engineParams.benjyState "
                        + "and the journal chat entries for the diagnosis")
                .isEqualTo("DONE");

        // ── 2. Structural: the delegation happened and the state is sound.
        long doers = mongo.getCollection("think_processes").countDocuments(Filters.eq("parentProcessId", benjyId));
        assertThat(doers)
                .as("Benjy must spawn at least one focused doer process")
                .isGreaterThanOrEqualTo(1);

        Map<String, Object> state = benjyState(benjyId);
        assertThat(String.valueOf(state.get("interpretedGoal"))).isNotBlank();
        List<Map<String, Object>> criteria = rawList(state.get("criteria"));
        assertThat(criteria)
                .as("the interpret call must produce acceptance criteria")
                .isNotEmpty();
        for (Map<String, Object> criterion : criteria) {
            assertThat(String.valueOf(criterion.get("status")))
                    .as("criterion '%s' must be pass after a DONE run", criterion.get("text"))
                    .isEqualTo("pass");
        }
        assertThat(String.valueOf(state.get("finalReport"))).isNotBlank();

        long journalEntries =
                mongo.getCollection("chat_messages").countDocuments(Filters.eq("thinkProcessId", benjyId));
        assertThat(journalEntries)
                .as("the journal must have produced chat entries (dialogue + worklist)")
                .isGreaterThanOrEqualTo(3);

        // ── 3. Mechanical ground truth: the files exist in the shared
        //        RootDir on the runner and the test file passes — run by THIS test,
        //        independent of Benjy's own check.
        String greetSource = readFromRunner(runnerCtx, workDir, "greet.py");
        String testSource = readFromRunner(runnerCtx, workDir, "test_greet.py");
        assertThat(greetSource).contains("def greet");
        assertThat(testSource).contains("import");

        ProcessResult run = runOnRunner(runnerCtx, workDir, "python3 test_greet.py");
        assertThat(run.exitCode())
                .as("python3 test_greet.py must exit 0. stdout=%s stderr=%s", run.stdout(), run.stderr())
                .isZero();

        // ── 4. The judge: independent LightLlm verdict against the criteria.
        StringBuilder judgeInput = new StringBuilder();
        judgeInput.append("## Original task\n").append(TASK);
        judgeInput.append("\n\n## Acceptance criteria (from the run)\n");
        for (Map<String, Object> criterion : criteria) {
            judgeInput.append("- ").append(criterion.get("text")).append('\n');
        }
        judgeInput
                .append("\n\n## Produced file: greet.py\n```python\n")
                .append(greetSource)
                .append("\n```\n\n## Produced file: test_greet.py\n```python\n")
                .append(testSource)
                .append("\n```\n\n## Test run output (exit ")
                .append(run.exitCode())
                .append(")\n")
                .append(run.stdout());

        Map<String, Object> verdict = lightLlmService.callForJson(LightLlmRequest.builder()
                .recipeName(JUDGE_RECIPE)
                .userPrompt(judgeInput.toString())
                .schema(Map.of(
                        "type", "object",
                        "properties",
                                Map.of(
                                        "achieved", Map.of("type", "string", "enum", List.of("yes", "partially", "no")),
                                        "reasons", Map.of("type", "array", "items", Map.of("type", "string"))),
                        "required", List.of("achieved")))
                .tenantId(TENANT)
                .projectId(PROJECT)
                .build());

        assertThat(String.valueOf(verdict.get("achieved")))
                .as(
                        "the independent judge must confirm the artifact satisfies "
                                + "the acceptance criteria; reasons=%s",
                        verdict.get("reasons"))
                .isEqualTo("yes");
    }

    // ──────────────────── Helpers ────────────────────

    /**
     * Spawns the Benjy process through the real recipe path (resolver,
     * defaults, caller-param merge) and seeds the task as its first
     * user message — the same mechanics {@code SpawnActionExecutor} /
     * {@code ProcessSpawnTool} use, minus the tool surface.
     */
    private ThinkProcessDocument spawnBenjy(String sessionId, String workDirName) {
        Map<String, Object> features = new LinkedHashMap<>();
        features.put("interpret", Map.of("recipe", "benjy-interpret"));
        features.put("route", Map.of("recipe", "benjy-route"));
        features.put("check", Map.of("command", "python3 test_greet.py"));
        features.put("evaluate", Map.of("recipe", "benjy-evaluate"));
        features.put("reflect", Map.of("recipe", "benjy-reflect"));

        Map<String, Object> callerParams = new LinkedHashMap<>();
        callerParams.put("features", features);
        callerParams.put("taskTypes", List.of("coding"));
        callerParams.put("maxStagnation", 30);
        callerParams.put("maxToolCalls", 12);
        callerParams.put("maxWallclockMinutes", 10);
        callerParams.put("maxTokens", 1_000_000L);
        // Pin Benjy AND its doers to the named RootDir — the dispatcher
        // threads targetName into every work_* call, so doer writes and
        // Benjy's own check command share one RootDir.
        callerParams.put("workTarget", Map.of("kind", "RUNNER", "targetName", workDirName));

        AppliedRecipe applied = recipeResolver.applyDefaulting(
                TENANT, PROJECT, "benjy-coding", /*connectionProfile*/ null, callerParams);
        ThinkEngine engine = thinkEngineService.resolve(applied.engine()).orElseThrow();

        ThinkProcessDocument benjy = thinkProcessService.create(
                TENANT,
                PROJECT,
                sessionId,
                "benjy-e2e-" + System.nanoTime(),
                engine.name(),
                engine.version(),
                "Benjy E2E: greet module",
                TASK,
                /*parentProcessId*/ null,
                applied.params(),
                applied.name(),
                applied.promptOverride(),
                applied.promptMode(),
                applied.effectiveAllowedTools());

        thinkEngineService.start(benjy);
        engineMessageRouter.dispatch(
                /*senderProcessId*/ null,
                benjy.getId(),
                PendingMessageDocument.builder()
                        .type(PendingMessageType.USER_CHAT_INPUT)
                        .at(Instant.now())
                        .fromUser(USERNAME)
                        .content(TASK)
                        .build());
        return benjy;
    }

    @SuppressWarnings("unchecked")
    private Map<String, Object> benjyState(String processId) {
        Document row = mongo.getCollection("think_processes")
                .find(Filters.eq("_id", new org.bson.types.ObjectId(processId)))
                .first();
        assertThat(row).isNotNull();
        Document engineParams = row.get("engineParams", Document.class);
        assertThat(engineParams).as("engineParams on the Benjy row").isNotNull();
        Object raw = engineParams.get(BenjyEngine.STATE_KEY);
        assertThat(raw)
                .as("engineParams.benjyState — the engine must have persisted its state")
                .isInstanceOf(Map.class);
        return (Map<String, Object>) raw;
    }

    @SuppressWarnings("unchecked")
    private static List<Map<String, Object>> rawList(Object raw) {
        if (raw instanceof List<?> list) {
            return (List<Map<String, Object>>) (Object) list;
        }
        return List.of();
    }

    private static boolean pollUntil(Duration timeout, java.util.function.Supplier<Boolean> check)
            throws InterruptedException {
        Instant deadline = Instant.now().plus(timeout);
        while (Instant.now().isBefore(deadline)) {
            if (Boolean.TRUE.equals(check.get())) {
                return true;
            }
            Thread.sleep(5000);
        }
        return Boolean.TRUE.equals(check.get());
    }

    private record ProcessResult(int exitCode, String stdout, String stderr) {}

    private String readFromRunner(ToolInvocationContext ctx, String dirName, String path) {
        byte[] body = runner.callBinary(ctx, "file.get", Map.of("dirName", dirName, "path", path), new byte[0])
                .body();
        return new String(body, StandardCharsets.UTF_8);
    }

    private ProcessResult runOnRunner(ToolInvocationContext ctx, String dirName, String command) {
        Map<String, Object> job = runner.call(
                ctx,
                "exec.start",
                Map.of("command", command, "dirName", dirName, "waitMs", 60_000, "deadlineSeconds", 60));
        int exit = job.get("exitCode") instanceof Number n ? n.intValue() : -1;
        return new ProcessResult(exit, String.valueOf(job.get("stdout")), String.valueOf(job.get("stderr")));
    }
}
