package de.mhus.vance.aitest;

import static org.assertj.core.api.Assertions.assertThat;

import com.mongodb.client.model.Filters;
import de.mhus.vance.brain.VanceBrainApplication;
import de.mhus.vance.brain.ford.Ford;
import de.mhus.vance.brain.skill.SkillSteerProcessor;
import de.mhus.vance.brain.thinkengine.ThinkEngineService;
import de.mhus.vance.shared.permission.WriteActor;
import de.mhus.vance.shared.session.SessionService;
import de.mhus.vance.shared.thinkprocess.ThinkProcessDocument;
import de.mhus.vance.shared.thinkprocess.ThinkProcessService;
import de.mhus.vance.shared.user.UserService;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.bson.Document;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.jspecify.annotations.Nullable;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.data.mongodb.core.MongoTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

/**
 * End-to-end coverage of {@code run.target: spawn} (deterministic, no real
 * LLM): activating such a skill must do its work in a <b>freshly spawned
 * worker</b> and leave the calling process completely untouched.
 *
 * <p>The chain under test has no shortcuts — skill document → cascade
 * parse → {@code SkillSteerProcessor.activate} → {@code SkillSpawnRunner}
 * → {@code ActionExecutorRegistry} → {@code SpawnActionExecutor} (recipe
 * resolution, process create, engine start) → child lane → the regular
 * activation on the child → {@code fireAction} → engine turn → persisted
 * reply. Only the model is scripted.
 *
 * <p>What the assertions pin down, beyond "a child exists":
 * <ul>
 *   <li>the caller keeps <b>nothing</b> — no active skill, no injected
 *       message. That is the whole point of the feature;</li>
 *   <li>the child carries the skill <b>sticky</b> and its {@code args},
 *       so its body can re-render them on every later turn;</li>
 *   <li>the child's first turn carries <b>no parent context block</b> —
 *       {@code inherit: none} means the reviewer never sees the
 *       conversation that produced the code;</li>
 *   <li>a second activation lands in {@code -2}, not in the collision
 *       soft-success that would silently do nothing.</li>
 * </ul>
 *
 * @see de.mhus.vance.brain.skill.SkillSpawnRunner
 */
@SpringBootTest(
        classes = {VanceBrainApplication.class, ScriptedAiProvider.class},
        webEnvironment = SpringBootTest.WebEnvironment.DEFINED_PORT)
@ActiveProfiles("aitest")
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@Tag("it")
class SkillSpawnTargetE2ETest {

    private static final String TENANT = "acme";
    private static final String VANCE_SYSTEM_PROJECT = "_tenant";
    private static final String PROJECT = "instant-hole";
    private static final String USERNAME = "wile.coyote";

    private static final String MODEL_KEY = "chat";
    private static final String SKILL = "fresh-review";
    private static final String RECIPE = "fresh-review-worker";
    private static final String WORKER_MARKER = "SPAWNED-WORKER-RAN-OK";

    @Autowired private MongoTemplate mongo;
    @Autowired private de.mhus.vance.shared.document.DocumentService documentService;
    @Autowired private de.mhus.vance.shared.settings.SettingService settingService;
    @Autowired private SessionService sessionService;
    @Autowired private UserService userService;
    @Autowired private ThinkProcessService thinkProcessService;
    @Autowired private ThinkEngineService thinkEngineService;
    @Autowired private SkillSteerProcessor skillSteerProcessor;

    @DynamicPropertySource
    static void mongoProperties(DynamicPropertyRegistry registry) {
        AbstractAiTest.wipeAiTestArtifacts();
        MongoFixture.start();
        registry.add("spring.mongodb.uri", MongoFixture::uri);
        registry.add("spring.mongodb.database", () -> MongoFixture.DATABASE);
    }

    @BeforeAll
    void setUp() {
        ScriptedAiProvider.resetReplies();
        // Every scripted reply carries the marker rather than one enqueued
        // one: both tests spawn workers against the same provider queue, and
        // a still-running worker from the other test would otherwise be able
        // to consume the queued reply first.
        ScriptedAiProvider.setDefaultReply(MODEL_KEY, WORKER_MARKER);
        settingService.setEncryptedPassword(
                TENANT, "project", VANCE_SYSTEM_PROJECT,
                "ai.provider.scripted.apiKey", "test-dummy-key");

        // The worker's engine lane. Ford + scripted model keeps the turn
        // free and deterministic.
        documentService.createText(
                TENANT, VANCE_SYSTEM_PROJECT, "_vance/recipes/" + RECIPE + ".yaml",
                /*title*/ null, /*tags*/ null,
                """
                name: fresh-review-worker
                description: Scripted worker lane for the skill-spawn E2E.
                engine: ford
                params:
                  model: scripted:chat
                  validation: false
                """,
                /*createdBy*/ null, WriteActor.SYSTEM);

        // The skill under test: body is the worker's system prompt, action:
        // its task, and the whole thing runs somewhere else.
        documentService.createText(
                TENANT, VANCE_SYSTEM_PROJECT, "_vance/skills/" + SKILL + "/SKILL.md",
                /*title*/ null, /*tags*/ null,
                """
                ---
                title: Fresh Review
                description: Review the changes in a worker without the chat history
                version: 1.0.0
                arguments: true
                run:
                  target: spawn
                  recipe: fresh-review-worker
                  inherit: none
                action: |
                  Review REVIEW-SCOPE={{ args.text }} and report back.
                ---
                Review methodology that belongs in the worker's system prompt.
                """,
                /*createdBy*/ null, WriteActor.SYSTEM);
    }

    @Test
    void spawnSkill_worksInAFreshWorkerAndLeavesTheCallerUntouched() throws Exception {
        String sessionId = newSession("skill-spawn-e2e");
        ThinkProcessDocument chat = newChatProcess(sessionId, "chat");

        SkillSteerProcessor.ActivationResult result = skillSteerProcessor.activate(
                thinkProcessService.findById(chat.getId()).orElseThrow(),
                SKILL, /*oneShot*/ false, "src/main/java", "u1");

        assertThat(result.newlyActivated()).isTrue();
        assertThat(result.activeAfter())
                .as("a spawn skill registers nothing on the caller")
                .isEmpty();

        // ── the caller is genuinely untouched by the activation
        //
        // ORDER IS LOAD-BEARING — these three must stay *here*, before the
        // worker polls below. The claim is about the activation: it registers
        // no skill on the caller and injects no message into it. It is not a
        // claim about the caller's whole lifetime, because once the worker
        // answers it reports back over the REPLY channel
        // (ProgressEmitter → EngineMessageRouter → the caller's pending
        // queue), and the caller then legitimately runs a turn and persists an
        // ASSISTANT message. That is the feature, not a leak. Moved below the
        // polls, the assertions race that reply on a window of a few dozen
        // milliseconds and fail on a loaded machine.
        Document freshChat = byId(chat.getId());
        assertThat(activeSkillNames(freshChat))
                .as("nothing to clear on the caller afterwards")
                .doesNotContain(SKILL);
        assertThat(countUserTurns(chat.getId()))
                .as("no message may be injected into the caller — neither the "
                        + "action: prompt nor the raw arguments")
                .isZero();
        assertThat(countAssistant(chat.getId()))
                .as("the activation must not make the caller run a turn of its own")
                .isZero();

        // ── the worker exists, is a child of the chat, and carries the skill
        assertThat(pollUntil(Duration.ofSeconds(25), () -> workerIsSkilled(sessionId, 1)))
                .as("activating the skill must spawn worker '%s-1' and activate the "
                        + "skill on it", SKILL)
                .isTrue();
        Document worker = worker(sessionId, 1);
        assertThat(worker.getString("parentProcessId"))
                .as("the worker must hang under the caller so its result reports back")
                .isEqualTo(chat.getId());
        assertThat(worker.getString("recipeName")).isEqualTo(RECIPE);
        assertThat(activeSkillNames(worker))
                .as("the skill is sticky on the worker — its body is that "
                        + "worker's system prompt")
                .contains(SKILL);
        assertThat(activeSkillArgs(worker, SKILL))
                .as("args ride along so the sticky body can re-render them each turn")
                .isEqualTo("src/main/java");

        // ── the worker actually ran the task
        String workerId = worker.getObjectId("_id").toHexString();
        assertThat(pollUntil(Duration.ofSeconds(25),
                () -> assistantContaining(workerId, WORKER_MARKER) != null))
                .as("the worker must run its action: turn and reply within 25s")
                .isTrue();

        Document task = userTurn(workerId);
        assertThat(task).as("the action: prompt must reach the worker as a USER turn")
                .isNotNull();
        assertThat(task.getString("content"))
                .as("the caller's arguments must be rendered into the worker's task")
                .contains("REVIEW-SCOPE=src/main/java");
        assertThat(task.getString("content"))
                .as("inherit: none — the worker must not receive the caller's history")
                .doesNotContain("## Parent context");
    }

    @Test
    void spawnSkillTwice_usesTheNextIndexInsteadOfSilentlyDoingNothing() throws Exception {
        String sessionId = newSession("skill-spawn-e2e-twice");
        ThinkProcessDocument chat = newChatProcess(sessionId, "chat");

        skillSteerProcessor.activate(
                thinkProcessService.findById(chat.getId()).orElseThrow(),
                SKILL, /*oneShot*/ false, "first", "u1");
        assertThat(pollUntil(Duration.ofSeconds(25), () -> workerIsSkilled(sessionId, 1)))
                .as("first activation spawns '%s-1'", SKILL)
                .isTrue();

        skillSteerProcessor.activate(
                thinkProcessService.findById(chat.getId()).orElseThrow(),
                SKILL, /*oneShot*/ false, "second", "u1");

        // A fixed name would hit the executor's already-exists soft-success:
        // ActionResult.success without a processId, which reads as "fine" and
        // would leave the second review silently unstarted.
        assertThat(pollUntil(Duration.ofSeconds(25), () -> workerIsSkilled(sessionId, 2)))
                .as("second activation must spawn '%s-2' and set it up fully, not "
                        + "no-op on the taken name", SKILL)
                .isTrue();
        assertThat(activeSkillArgs(worker(sessionId, 2), SKILL))
                .as("the second worker gets its own arguments")
                .isEqualTo("second");
    }

    // ──────────────────── Fixtures ────────────────────

    private String newSession(String title) {
        var user = userService.findByTenantAndName(TENANT, USERNAME).orElseThrow();
        return sessionService.create(
                TENANT, user.getId(), PROJECT, title, "default", "ai-test", null)
                .getSessionId();
    }

    /**
     * A plain Ford chat process. Model and validation go straight onto
     * engineParams — the raw create bypasses {@code RecipeResolver}, and
     * {@code ChatBehaviorBuilder} reads the spec from the process.
     */
    private ThinkProcessDocument newChatProcess(String sessionId, String name) {
        Map<String, Object> engineParams = new LinkedHashMap<>();
        engineParams.put("model", "scripted:chat");
        engineParams.put("validation", false);
        ThinkProcessDocument chat = thinkProcessService.create(
                TENANT, PROJECT, sessionId, name,
                Ford.NAME, Ford.VERSION,
                "Spawn skill chat", "Chat process for the skill-spawn E2E.",
                /*parentProcessId*/ null,
                engineParams,
                /*recipeName*/ null,
                /*promptOverride*/ null,
                /*promptOverrideAppend*/ null,
                /*promptMode*/ null,
                /*dataRelayCorrectionOverride*/ null,
                /*allowedToolsOverride*/ null,
                /*connectionProfile*/ null,
                /*defaultActiveSkills*/ List.of(),
                /*allowedSkillsOverride*/ null);
        thinkEngineService.start(chat);
        return chat;
    }

    // ──────────────────── Queries ────────────────────

    private @Nullable Document worker(String sessionId, int index) {
        return mongo.getCollection("think_processes")
                .find(Filters.and(
                        Filters.eq("tenantId", TENANT),
                        Filters.eq("sessionId", sessionId),
                        Filters.eq("name", SKILL + "-" + index)))
                .first();
    }

    /**
     * Readiness condition for a spawned worker. The process document
     * appears at spawn time, but the skill only lands on it once the
     * activation runs on the worker's own lane — polling for mere
     * existence races that second step.
     */
    private boolean workerIsSkilled(String sessionId, int index) {
        return activeSkillNames(worker(sessionId, index)).contains(SKILL);
    }

    private @Nullable Document byId(String processId) {
        return mongo.getCollection("think_processes")
                .find(Filters.eq("_id", new org.bson.types.ObjectId(processId)))
                .first();
    }

    private static List<String> activeSkillNames(@Nullable Document process) {
        if (process == null || !(process.get("activeSkills") instanceof List<?> list)) {
            return List.of();
        }
        return list.stream()
                .filter(e -> e instanceof Document)
                .map(e -> ((Document) e).getString("name"))
                .filter(n -> n != null)
                .toList();
    }

    private static @Nullable String activeSkillArgs(@Nullable Document process, String skill) {
        if (process == null || !(process.get("activeSkills") instanceof List<?> list)) {
            return null;
        }
        return list.stream()
                .filter(e -> e instanceof Document)
                .map(e -> (Document) e)
                .filter(d -> skill.equals(d.getString("name")))
                .map(d -> d.getString("args"))
                .findFirst()
                .orElse(null);
    }

    private @Nullable Document assistantContaining(String processId, String marker) {
        return mongo.getCollection("chat_messages")
                .find(Filters.and(
                        Filters.eq("thinkProcessId", processId),
                        Filters.eq("role", "ASSISTANT"),
                        Filters.regex("content", marker)))
                .first();
    }

    private @Nullable Document userTurn(String processId) {
        return mongo.getCollection("chat_messages")
                .find(Filters.and(
                        Filters.eq("thinkProcessId", processId),
                        Filters.eq("role", "USER")))
                .first();
    }

    private long countUserTurns(String processId) {
        return mongo.getCollection("chat_messages").countDocuments(Filters.and(
                Filters.eq("thinkProcessId", processId),
                Filters.eq("role", "USER")));
    }

    private long countAssistant(String processId) {
        return mongo.getCollection("chat_messages").countDocuments(Filters.and(
                Filters.eq("thinkProcessId", processId),
                Filters.eq("role", "ASSISTANT")));
    }

    private static boolean pollUntil(Duration timeout, BoolCheck check) throws Exception {
        long deadline = System.nanoTime() + timeout.toNanos();
        while (System.nanoTime() < deadline) {
            if (check.test()) return true;
            Thread.sleep(200);
        }
        return false;
    }

    @FunctionalInterface
    private interface BoolCheck { boolean test() throws Exception; }
}
