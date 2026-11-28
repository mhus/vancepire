package de.mhus.vance.aitest;

import static org.assertj.core.api.Assertions.assertThat;

import de.mhus.vance.brain.VanceBrainApplication;
import de.mhus.vance.brain.recipe.AppliedRecipe;
import de.mhus.vance.brain.recipe.RecipeResolver;
import de.mhus.vance.brain.thinkengine.ThinkEngine;
import de.mhus.vance.brain.thinkengine.ThinkEngineService;
import de.mhus.vance.brain.wowbagger.WowbaggerPoolService;
import de.mhus.vance.brain.wowbagger.WowbaggerState;
import de.mhus.vance.shared.document.DocumentService;
import de.mhus.vance.shared.permission.WriteActor;
import de.mhus.vance.shared.session.SessionService;
import de.mhus.vance.shared.settings.SettingService;
import de.mhus.vance.shared.thinkprocess.ThinkProcessDocument;
import de.mhus.vance.shared.thinkprocess.ThinkProcessService;
import de.mhus.vance.shared.user.UserService;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import org.bson.Document;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

/**
 * Live acceptance test for the Wowbagger worker SPI (planning/archive/wowbagger-workers.md):
 * the pool driven directly — no agent, no chat model — with the two new worker
 * types against a local decision model (Ollama {@code nimble}):
 *
 * <ol>
 *   <li><b>Zem worker:</b> a Zem profile as {@code workerRecipe} classifies every
 *       record; {@code mergeIntoRecord} hangs the answers into the record.</li>
 *   <li><b>Script worker:</b> a script in the run root does mechanical work plus
 *       {@code vance.zem} per record and returns one object per record.</li>
 *   <li><b>Per-call model gate:</b> a script calling {@code vance.llm} with a
 *       recipe whose model is not on {@code wowbagger.allowed-models} fails its
 *       chunk with the model named — no provider call.</li>
 * </ol>
 *
 * <h2>Lane</h2>
 * {@code @Tag("manual")} — needs a local Ollama (≥ 0.35) with {@code nimble}
 * pulled; no credentials, no cost:
 *
 * <pre>
 * VANCE_OLLAMA_LIVE=1 scripts/qa.sh WowbaggerWorkersLiveTest
 * </pre>
 */
@SpringBootTest(classes = VanceBrainApplication.class, webEnvironment = SpringBootTest.WebEnvironment.DEFINED_PORT)
@ActiveProfiles("aitest")
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@EnabledIfEnvironmentVariable(
        named = "VANCE_OLLAMA_LIVE",
        matches = "1",
        disabledReason = "Set VANCE_OLLAMA_LIVE=1 to run the worker tests against a local Ollama with 'nimble'")
@Tag("manual")
class WowbaggerWorkersLiveTest {

    private static final String TENANT = "acme";
    private static final String PROJECT = "instant-hole";
    private static final String USERNAME = "wile.coyote";
    private static final Duration RUN_TIMEOUT = Duration.ofSeconds(180);

    private static final List<String> MESSAGES = List.of(
            "I want my money back, I do not like the product.",
            "The screen was already cracked when I unpacked it.",
            "My order has been in transit for two weeks.",
            "There were only shards in the box.",
            "Please refund the full amount to my card.",
            "Where is my parcel? It was promised for Tuesday.");
    private static final List<String> EXPECTED =
            List.of("refund", "damaged_item", "shipping_delay", "damaged_item", "refund", "shipping_delay");

    private static final String ZEM_PROFILE = """
            description: Ticket intent for the worker live test.
            engine: zem
            internal: true
            params:
              model: ollama:nimble
              stateSelect: [message]
              questions:
                - name: intent
                  type: choice
                  instructions: Which intent does `message` express?
                  criteria:
                    refund: The customer asks for money back.
                    damaged_item: The delivered item is broken or defective.
                    shipping_delay: The order has not arrived or is late.
                    other: Anything else.
            """;

    /** A LightLlm profile pinned to a model the allowlist does NOT cover. */
    private static final String UNAPPROVED_LLM_PROFILE = """
            description: LightLlm profile pinned to a model the allowlist does not cover.
            engine: jeltz
            internal: true
            params:
              model: openrouter:openai/gpt-5
            """;

    @Autowired
    private WowbaggerPoolService pool;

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

    @DynamicPropertySource
    static void mongoProperties(DynamicPropertyRegistry registry) {
        MongoFixture.start();
        registry.add("spring.mongodb.uri", MongoFixture::uri);
        registry.add("spring.mongodb.database", () -> MongoFixture.DATABASE);
    }

    @BeforeAll
    void setUp() {
        // Only local models are approved — the gate under test.
        settingService.setStringValue(
                TENANT, SettingService.SCOPE_PROJECT, PROJECT, WowbaggerPoolService.ALLOWED_MODELS_KEY, "ollama:*");
        writeDocument("_vance/recipes/wb-ticket-intent.yaml", ZEM_PROFILE);
        writeDocument("_vance/recipes/wb-unapproved-llm.yaml", UNAPPROVED_LLM_PROFILE);
    }

    @Test
    void zemWorkerClassifiesEveryRecordAndMergesTheAnswer() throws Exception {
        Run run = newRun("zem");
        WowbaggerState s = baseStructure(run);
        s.setWorkerRecipe("wb-ticket-intent");
        s.setMergeIntoRecord(true);
        pool.persistStructure(run.process(), s);

        pool.start(reload(run));
        WowbaggerState done = awaitFinished(run.process().getId());

        assertThat(done.getWorkerKind()).isEqualTo("zem");
        assertThat(done.getResolvedWorkerModel()).isEqualTo("ollama:nimble");
        assertThat(done.getFailedChunks()).isEmpty();
        List<Document> lines = resultLines(done);
        assertThat(lines).hasSize(MESSAGES.size());
        for (int i = 0; i < lines.size(); i++) {
            Document line = lines.get(i);
            assertThat(line.getInteger("id")).isEqualTo(i);
            Document intent = line.get("_zem", Document.class).get("intent", Document.class);
            assertThat(intent.getString("choice")).as("record %d", i).isEqualTo(EXPECTED.get(i));
        }
    }

    @Test
    void scriptWorkerOrchestratesMechanicsAndDecisions() throws Exception {
        Run run = newRun("script");
        writeDocument(
                de.mhus.vance.brain.wowbagger.worker.ScriptWorker.scriptDocPath(
                        run.process().getId()),
                """
                const questions = [{name: "intent", type: "choice",
                  instructions: "Which intent does `message` express?",
                  criteria: {refund: "The customer asks for money back.",
                             damaged_item: "The delivered item is broken or defective.",
                             shipping_delay: "The order has not arrived or is late.",
                             other: "Anything else."}}];
                vance.params.records.map(rec => {
                  const d = vance.zem.decide(null, {message: rec.message}, questions);
                  return {id: rec.id, words: rec.message.split(" ").length, intent: d.intent.choice};
                });
                """);
        WowbaggerState s = baseStructure(run);
        s.setWorkerScript("triage.js");
        pool.persistStructure(run.process(), s);
        // the inline questions run on the alias — point it at the local model
        settingService.setStringValue(
                TENANT, SettingService.SCOPE_PROJECT, PROJECT, "ai.alias.default.decision", "ollama:nimble");

        pool.start(reload(run));
        WowbaggerState done = awaitFinished(run.process().getId());

        assertThat(done.getWorkerKind()).isEqualTo("script");
        assertThat(done.getFailedChunks())
                .as("failures: %s", done.getFailedChunks())
                .isEmpty();
        List<Document> lines = resultLines(done);
        assertThat(lines).hasSize(MESSAGES.size());
        for (int i = 0; i < lines.size(); i++) {
            assertThat(lines.get(i).getInteger("words"))
                    .isEqualTo(MESSAGES.get(i).split(" ").length);
            assertThat(lines.get(i).getString("intent")).as("record %d", i).isEqualTo(EXPECTED.get(i));
        }
        assertThat(done.getCounters().getWorkerCalls())
                .as("one decision per record, counted by the call policy")
                .isEqualTo(MESSAGES.size());
    }

    @Test
    void scriptCallToAnUnapprovedModelFailsTheChunkWithoutACall() throws Exception {
        Run run = newRun("gate");
        writeDocument(
                de.mhus.vance.brain.wowbagger.worker.ScriptWorker.scriptDocPath(
                        run.process().getId()),
                """
                vance.params.records.map(rec => vance.llm.call("wb-unapproved-llm", rec.message));
                """);
        WowbaggerState s = baseStructure(run);
        s.setWorkerScript("expensive.js");
        s.setChunkRetries(0);
        pool.persistStructure(run.process(), s);

        pool.start(reload(run));
        WowbaggerState done = awaitFinished(run.process().getId());

        assertThat(done.getRecordsDone()).isZero();
        assertThat(done.getFailedChunks()).isNotEmpty();
        assertThat(done.getFailedChunks().getFirst().getLastError())
                .contains("openrouter:openai/gpt-5")
                .contains("not approved");
    }

    // ──────────────────── Helpers ────────────────────

    private record Run(ThinkProcessDocument process) {}

    /** A Wowbagger process without a running agent — the test drives the pool itself. */
    private Run newRun(String label) {
        var user = userService.findByTenantAndName(TENANT, USERNAME).orElseThrow();
        var session = sessionService.create(
                TENANT, user.getId(), PROJECT, "wowbagger-workers-" + label, "default", "ai-test", null);
        StringBuilder source = new StringBuilder();
        for (int i = 0; i < MESSAGES.size(); i++) {
            source.append(new Document("id", i)
                            .append("message", MESSAGES.get(i))
                            .toJson())
                    .append('\n');
        }

        AppliedRecipe applied = recipeResolver.applyDefaulting(TENANT, PROJECT, "wowbagger", null, Map.of());
        ThinkEngine engine = thinkEngineService.resolve(applied.engine()).orElseThrow();
        ThinkProcessDocument process = thinkProcessService.create(
                TENANT,
                PROJECT,
                session.getSessionId(),
                "wowbagger-workers-" + label + "-" + System.nanoTime(),
                engine.name(),
                engine.version(),
                "Wowbagger workers: " + label,
                null,
                null,
                applied.params(),
                applied.name(),
                applied.promptOverride(),
                applied.promptMode(),
                applied.effectiveAllowedTools());
        // What wowbagger_start would have imported from the work target: the
        // test drives the pool directly, so it lays the source document itself.
        writeDocument("_wowbagger/" + process.getId() + "/source.jsonl", source.toString());
        return new Run(process);
    }

    /**
     * The process as persisted — {@code pool.start} reads the structure from
     * the document's engineParams, so it must see what persistStructure wrote
     * (the agent's tools reload the process on every call the same way).
     */
    private ThinkProcessDocument reload(Run run) {
        return thinkProcessService.findById(run.process().getId()).orElseThrow();
    }

    private WowbaggerState baseStructure(Run run) {
        WowbaggerState s = pool.structure(run.process().getId());
        s.setSourcePath("input.jsonl");
        s.setInputFormat("jsonl");
        s.setOutputFormat("jsonl");
        s.setChunkSize(2);
        s.setThreadsDesired(1);
        s.setWakeEveryRecords(0);
        return s;
    }

    private WowbaggerState awaitFinished(String processId) throws InterruptedException {
        Instant deadline = Instant.now().plus(RUN_TIMEOUT);
        while (Instant.now().isBefore(deadline)) {
            if (!pool.isRunning(processId)) {
                return pool.structure(processId);
            }
            Thread.sleep(500);
        }
        throw new AssertionError("run did not finish within " + RUN_TIMEOUT + ": " + pool.structure(processId));
    }

    private List<Document> resultLines(WowbaggerState done) {
        var result = documentService
                .findByPath(TENANT, PROJECT, done.getOutputDocPath())
                .orElseThrow();
        return documentService
                .readContent(result)
                .lines()
                .filter(l -> !l.isBlank())
                .map(Document::parse)
                .toList();
    }

    private void writeDocument(String path, String content) {
        documentService
                .findByPath(TENANT, PROJECT, path)
                .ifPresentOrElse(
                        doc -> documentService.update(doc.getId(), null, null, content, null, WriteActor.SYSTEM),
                        () -> documentService.createText(
                                TENANT, PROJECT, path, null, null, content, null, WriteActor.SYSTEM));
    }
}
