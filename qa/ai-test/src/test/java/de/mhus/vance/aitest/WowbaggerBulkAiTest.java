package de.mhus.vance.aitest;

import static org.assertj.core.api.Assertions.assertThat;

import com.mongodb.client.model.Filters;
import de.mhus.vance.brain.VanceBrainApplication;
import de.mhus.vance.brain.enginemessage.EngineMessageRouter;
import de.mhus.vance.brain.recipe.AppliedRecipe;
import de.mhus.vance.brain.recipe.RecipeResolver;
import de.mhus.vance.brain.thinkengine.ThinkEngine;
import de.mhus.vance.brain.thinkengine.ThinkEngineService;
import de.mhus.vance.brain.tools.runner.RunnerWork;
import de.mhus.vance.brain.wowbagger.WowbaggerPoolService;
import de.mhus.vance.shared.document.DocumentService;
import de.mhus.vance.shared.keystore.KeyService;
import de.mhus.vance.shared.session.SessionService;
import de.mhus.vance.shared.settings.SettingService;
import de.mhus.vance.shared.thinkprocess.PendingMessageDocument;
import de.mhus.vance.shared.thinkprocess.PendingMessageType;
import de.mhus.vance.shared.thinkprocess.ThinkProcessDocument;
import de.mhus.vance.shared.thinkprocess.ThinkProcessService;
import de.mhus.vance.shared.user.UserService;
import de.mhus.vance.toolpack.ToolInvocationContext;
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
 * End-to-end run of the Wowbagger bulk engine on a real dataset with real
 * models (planning/archive/wowbagger-engine.md): agent conversation → configure →
 * check → start → pool rotation → per-chunk publish → merge → finish.
 *
 * <p>The acceptance is deliberately MECHANICAL, not judged: the task is a
 * deterministic transform ({@code id, n} → {@code id, doubled = 2n}), so
 * every output record can be verified exactly — for a bulk engine that
 * is stronger than an LLM opinion about the result. Three layers:
 * <ol>
 *   <li><b>Run:</b> the persisted {@code wowbaggerState} shows finished,
 *       20/20 records done, zero unacked failures, tokens booked, and a
 *       resolved worker model that passed the allowlist gate.</li>
 *   <li><b>Result doc:</b> {@code _wowbagger/<run>/result.jsonl} exists,
 *       carries exactly 20 lines, each a JSON object with the right id and
 *       the correct {@code doubled} value — every record, no exceptions.</li>
 *   <li><b>Chunks:</b> at least two chunk docs exist (chunk size 6 on 12
 *       records — rotation and the ordered merge both fired).</li>
 * </ol>
 *
 * <p>LLM-tagged: real agent turns plus real worker calls. Runs only via
 * {@code scripts/qa.sh WowbaggerBulkAiTest} (creds active) or {@code scripts/qa.sh all}.
 */
@SpringBootTest(classes = VanceBrainApplication.class, webEnvironment = SpringBootTest.WebEnvironment.DEFINED_PORT)
@ActiveProfiles("aitest")
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@Tag("llm")
class WowbaggerBulkAiTest {

    private static final String TENANT = "acme";
    private static final String PROJECT = "instant-hole";
    private static final String USERNAME = "wile.coyote";

    /**
     * The functional dataset: 20 records, chunk size 2 → 10 chunks on
     * 2 threads (2×5 sequential worker calls) — enough to exercise rotation,
     * publish and the ordered merge without burning budget.
     */
    private static final int RECORDS = 20;

    private static final int CHUNK_SIZE = 2;

    /** Generous: several agent turns (configure/check/start/report) + worker calls. */
    private static final Duration RUN_TIMEOUT = Duration.ofSeconds(480);

    private static final String GOAL = """
            Bulk-process the file `input.jsonl` in your work directory with the
            wowbagger tools. The file holds %d JSON records, one per line, each
            of the form {"id": <number>, "n": <number>}.

            Task for EVERY record: output exactly one JSON object per line
            with the keys "id" (unchanged) and "doubled" (the value of n
            multiplied by 2).

            Steps: wowbagger_configure (source input.jsonl, inputFormat jsonl,
            outputFormat jsonl, chunkSize %d, threadsDesired 2), then
            wowbagger_check, then wowbagger_start. When the run finishes,
            report the result document path and the run statistics.
            """.formatted(RECORDS, CHUNK_SIZE);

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
    private SettingService settingService;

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
    void setUp() throws Exception {
        // Operator allowlist for the model gate (project scope): the fast
        // tier resolves to whatever the creds provide — '*' accepts it.
        settingService.setStringValue(
                TENANT, SettingService.SCOPE_PROJECT, PROJECT, WowbaggerPoolService.ALLOWED_MODELS_KEY, "*");
    }

    @Test
    void agentRunsBulkJob_resultVerifiedPerRecord() throws Exception {
        var user = userService.findByTenantAndName(TENANT, USERNAME).orElseThrow();
        var session =
                sessionService.create(TENANT, user.getId(), PROJECT, "wowbagger-e2e-test", "default", "ai-test", null);

        // Named, persistent RootDir: the source must survive the run and the
        // test's own asserts (a process temp dir dies with its creator).
        InProcessRunner.trust(keyService);
        ToolInvocationContext runnerCtx =
                new ToolInvocationContext(TENANT, PROJECT, session.getSessionId(), null, USERNAME);
        String workDir = (String) runner.call(
                        runnerCtx,
                        "root.create",
                        Map.of("type", "temp", "creatorProcessId", session.getSessionId(), "label", "wowbagger-e2e"))
                .get("dirName");

        StringBuilder source = new StringBuilder();
        for (int i = 0; i < RECORDS; i++) {
            source.append("{\"id\": ")
                    .append(i)
                    .append(", \"n\": ")
                    .append(i + 3)
                    .append("}\n");
        }
        runner.call(
                runnerCtx,
                "file.write",
                Map.of("dirName", workDir, "path", "input.jsonl", "content", source.toString()));

        ThinkProcessDocument wowbagger = spawnWowbagger(session.getSessionId(), workDir);
        String pid = wowbagger.getId();

        // ── 1. Run to finish: the pool persists wowbaggerState after every
        //        chunk transition — poll the persisted row like any observer.
        boolean finished = pollUntil(RUN_TIMEOUT, () -> {
            Map<String, Object> state = wowbaggerState(pid);
            return Boolean.TRUE.equals(state.get("finished"));
        });
        Map<String, Object> state = wowbaggerState(pid);
        assertThat(finished)
                .as("the run should finish within %s — last state=%s", RUN_TIMEOUT, state)
                .isTrue();

        // ── 2. Run layer: counts, failures, cost, gate.
        assertThat(((Number) state.get("recordsDone")).longValue())
                .as("all records must be committed; state=%s", state)
                .isEqualTo(RECORDS);
        assertThat(((Number) state.get("recordsTotal")).longValue()).isEqualTo(RECORDS);
        assertThat(((Number) state.get("failureCount")).longValue()).isZero();
        assertThat((List<?>) state.get("failedChunks")).isEmpty();
        assertThat(state.get("resolvedWorkerModel"))
                .as("the gate must have resolved the worker model")
                .isNotNull();
        Object counters = state.get("counters");
        assertThat(counters).isInstanceOf(Map.class);
        assertThat(((Map<?, ?>) counters).get("tokensIn"))
                .as("worker calls must have booked input tokens (cost report)")
                .isInstanceOf(Number.class);
        assertThat(((Number) ((Map<?, ?>) counters).get("workerCalls")).longValue())
                .as("10 chunks of 2 records = 10 worker calls")
                .isEqualTo(10);

        // ── 3. Result doc: every record verified exactly.
        String outputDoc = (String) state.get("outputDocPath");
        assertThat(outputDoc)
                .as("default result doc naming follows the output format")
                .isEqualTo("_wowbagger/" + pid + "/result.jsonl");
        var result = documentService.findByPath(TENANT, PROJECT, outputDoc);
        assertThat(result).as("the merged result document must exist").isPresent();
        List<String> lines = documentService
                .readContent(result.get())
                .lines()
                .map(String::trim)
                .filter(s -> !s.isEmpty())
                .toList();
        assertThat(lines).as("one output line per record").hasSize(RECORDS);
        for (int i = 0; i < RECORDS; i++) {
            String line = lines.get(i);
            org.bson.Document parsed = org.bson.Document.parse(line);
            assertThat(parsed.getInteger("id"))
                    .as("record %d: id must be preserved in order", i)
                    .isEqualTo(i);
            assertThat(parsed.getInteger("doubled"))
                    .as("record %d: doubled must be exactly 2*n", i)
                    .isEqualTo(2 * (i + 3));
        }

        // ── 4. Chunk docs: first and last of the ten chunks (rotation +
        //        ordered merge across the whole index range).
        assertThat(documentService.findByPath(TENANT, PROJECT, "_wowbagger/" + pid + "/results/chunk-000000.jsonl"))
                .isPresent();
        assertThat(documentService.findByPath(TENANT, PROJECT, "_wowbagger/" + pid + "/results/chunk-000009.jsonl"))
                .isPresent();
    }

    // ──────────────────── Helpers ────────────────────

    /**
     * Spawns the Wowbagger process through the real recipe path and seeds
     * the goal as its first user message — the same mechanics
     * {@code ProcessSpawnTool} uses, minus the tool surface. The pinned
     * workTarget names the test's RootDir; {@code wowbagger_start} imports the source from it
     * through {@code file_read}.
     */
    private ThinkProcessDocument spawnWowbagger(String sessionId, String workDirName) {
        Map<String, Object> callerParams = new LinkedHashMap<>();
        callerParams.put("workTarget", Map.of("kind", "RUNNER", "targetName", workDirName));

        AppliedRecipe applied =
                recipeResolver.applyDefaulting(TENANT, PROJECT, "wowbagger", /*connectionProfile*/ null, callerParams);
        ThinkEngine engine = thinkEngineService.resolve(applied.engine()).orElseThrow();

        ThinkProcessDocument process = thinkProcessService.create(
                TENANT,
                PROJECT,
                sessionId,
                "wowbagger-e2e-" + System.nanoTime(),
                engine.name(),
                engine.version(),
                "Wowbagger E2E: double the numbers",
                GOAL,
                /*parentProcessId*/ null,
                applied.params(),
                applied.name(),
                applied.promptOverride(),
                applied.promptMode(),
                applied.effectiveAllowedTools());

        thinkEngineService.start(process);
        engineMessageRouter.dispatch(
                /*senderProcessId*/ null,
                process.getId(),
                PendingMessageDocument.builder()
                        .type(PendingMessageType.USER_CHAT_INPUT)
                        .at(Instant.now())
                        .fromUser(USERNAME)
                        .content(GOAL)
                        .build());
        return process;
    }

    @SuppressWarnings("unchecked")
    private Map<String, Object> wowbaggerState(String processId) {
        Document row = mongo.getCollection("think_processes")
                .find(Filters.eq("_id", new org.bson.types.ObjectId(processId)))
                .first();
        if (row == null) {
            return Map.of();
        }
        Document engineParams = row.get("engineParams", Document.class);
        if (engineParams == null) {
            return Map.of();
        }
        Object raw = engineParams.get(WowbaggerPoolService.ENGINE_STATE_KEY);
        return raw instanceof Map<?, ?> map ? (Map<String, Object>) map : Map.of();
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
}
