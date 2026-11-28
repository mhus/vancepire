package de.mhus.vance.aitest;

import static com.mongodb.client.model.Filters.eq;
import static org.assertj.core.api.Assertions.assertThat;

import com.mongodb.client.model.Filters;
import de.mhus.vance.api.inbox.MaximegalonStatus;
import de.mhus.vance.api.inbox.MaximegalonType;
import de.mhus.vance.brain.VanceBrainApplication;
import de.mhus.vance.brain.command.EngineCommand;
import de.mhus.vance.brain.command.EngineCommandDispatcher;
import de.mhus.vance.brain.command.EngineCommandResult;
import de.mhus.vance.brain.session.SessionChatBootstrapper;
import de.mhus.vance.brain.trillian.TrillianHeadService;
import de.mhus.vance.brain.trillian.TrillianInternalApi;
import de.mhus.vance.brain.trillian.TrillianSessionBootstrapper;
import de.mhus.vance.shared.inbox.MaximegalonDocument;
import de.mhus.vance.shared.inbox.MaximegalonMessage;
import de.mhus.vance.shared.inbox.MaximegalonService;
import de.mhus.vance.shared.project.ProjectDocument;
import de.mhus.vance.shared.project.ProjectService;
import de.mhus.vance.shared.session.SessionDocument;
import de.mhus.vance.shared.session.SessionService;
import de.mhus.vance.shared.settings.SettingService;
import de.mhus.vance.shared.thinkprocess.ThinkProcessDocument;
import de.mhus.vance.shared.thinkprocess.ThinkProcessService;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.function.Supplier;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.bson.Document;
import org.bson.types.ObjectId;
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
 * End-to-end of the multi-headed side: a colin Trillian whose discussion
 * threads are answered by one conversation head each — through the real
 * contribution event, the real head spawn, real scripted engine turns, the
 * task handover with its return address, and the sweep that closes what the
 * conversation closed.
 *
 * <p>Free by construction: every model call goes to the
 * {@link ScriptedAiProvider} via tenant-layer alias settings — head, loop and
 * control each get their own scripted model so the reply queues can be read
 * as "what the head said" / "what the loop said".
 *
 * <p>Turn economics of the scripted replies: a turn keeps calling the model
 * until one reply carries no tool call, so every head turn consumes one
 * action and one plain text from its queue, in that order. The test queues
 * all of them up front, in turn order — the flow below is deterministic
 * because every trigger (a contribution, the task result, the archive) is
 * created by the test itself.
 */
@SpringBootTest(
        classes = {VanceBrainApplication.class, ScriptedAiProvider.class},
        webEnvironment = SpringBootTest.WebEnvironment.DEFINED_PORT)
@ActiveProfiles("aitest")
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@Tag("it")
class TrillianExposureE2ETest {

    private static final String TENANT = "acme";
    private static final String USER = "wile.coyote";
    private static final String HEAD_MODEL = "head";
    private static final String LOOP_MODEL = "loop";
    private static final String CONTROL_MODEL = "control";
    private static final Duration WAIT = Duration.ofSeconds(25);

    @Autowired
    private com.mongodb.client.MongoClient mongoClient;

    @Autowired
    private ProjectService projectService;

    @Autowired
    private SessionService sessionService;

    @Autowired
    private ThinkProcessService thinkProcessService;

    @Autowired
    private SessionChatBootstrapper sessionChatBootstrapper;

    @Autowired
    private MaximegalonService threads;

    @Autowired
    private SettingService settingService;

    @Autowired
    private TrillianInternalApi trillianApi;

    @Autowired
    private TrillianHeadService headService;

    @Autowired
    private EngineCommandDispatcher commandDispatcher;

    private com.mongodb.client.MongoDatabase db() {
        return mongoClient.getDatabase(MongoFixture.DATABASE);
    }

    @DynamicPropertySource
    static void mongoProperties(DynamicPropertyRegistry registry) {
        AbstractAiTest.wipeAiTestArtifacts();
        MongoFixture.start();
        registry.add("spring.mongodb.uri", MongoFixture::uri);
        registry.add("spring.mongodb.database", () -> MongoFixture.DATABASE);
        // Fast enough that "the sweep closed the head" is observable in
        // seconds; the reminder/fallback/inactivity windows stay at their
        // real defaults — those ladders have their own unit tests, and the
        // inactivity close below drives the service directly with a
        // synthetic clock instead of waiting out seven days.
        registry.add("vance.trillian.head.sweep-interval-ms", () -> "1000");
    }

    @BeforeAll
    void setUp() {
        ScriptedAiProvider.resetReplies();
        settingService.setEncryptedPassword(
                TENANT, "project", "_tenant", "ai.provider.scripted.apiKey", "test-dummy-key");
        // Tenant layer, so the aliases are in place before the bootstrap
        // resolves the loop model — and before the head spawn resolves its.
        settingService.setStringValue(
                TENANT, "project", "_tenant", "ai.alias.trillian-head-colin.analyze", "scripted:" + HEAD_MODEL);
        settingService.setStringValue(
                TENANT, "project", "_tenant", "ai.alias.trillian-colin.analyze", "scripted:" + LOOP_MODEL);
        settingService.setStringValue(
                TENANT, "project", "_tenant", "ai.alias.trillian-admin.analyze", "scripted:" + CONTROL_MODEL);
    }

    // ──────────────────── The conversation ────────────────────

    @Test
    void aConversation_runsOnItsOwnHead_headToLoopAndBack_closesWithItsThread() throws Exception {
        Pair pair = bootstrap("trillian-heads-flow");
        String threadId = new ObjectId().toHexString();

        // All head turns, in the order the flow triggers them:
        //  1. opener → answer in the thread
        //  2. second contribution → hand the work to the loop
        //  3. task_done arrives → post the result into the thread
        //  4. third contribution → conclude and archive
        String answer = "The docs live in _vance/docs — I fetched them for you.";
        enqueueHeadAction("thread_message_add", threadId, answer);
        ScriptedAiProvider.enqueueReply(HEAD_MODEL, "answered the opener");
        String taskDescription = "Count the markdown documents in this project.";
        ScriptedAiProvider.enqueueAction(HEAD_MODEL, "task_enqueue", "{\"description\": \"" + taskDescription + "\"}");
        ScriptedAiProvider.enqueueReply(HEAD_MODEL, "handed the counting to my loop");
        String result = "42 markdown documents, 3 folders.";
        enqueueHeadAction("thread_message_add", threadId, result);
        ScriptedAiProvider.enqueueReply(HEAD_MODEL, "posted the result");
        ScriptedAiProvider.enqueueAction(HEAD_MODEL, "inbox_archive", "{\"threadIds\": [\"" + threadId + "\"]}");
        ScriptedAiProvider.enqueueReply(HEAD_MODEL, "archived the conversation");
        // The loop's first turn (the task_request) acts — one tool call, then
        // the default reply: a turn that holds a task and calls no tool is
        // nudged and then reported as not taken up. The real task_complete
        // action is queued below once the task id is known.
        ScriptedAiProvider.enqueueAction(LOOP_MODEL, "current_time", "{}");
        ScriptedAiProvider.setDefaultReply(LOOP_MODEL, "standby");

        // 1. The opener: a human writes into a discussion thread assigned to
        //    the Trillian — the thread IS the conversation, the opener rides
        //    along at creation.
        createConversation(pair.account(), threadId, "Where are the docs?", "Where are the docs?");

        // The head spawned in the loop's session, on the colin recipe.
        String headId = pollProcessIdByName("trillian-head-" + threadId);
        ThinkProcessDocument head = thinkProcessService.findById(headId).orElseThrow();
        assertThat(head.getSessionId()).isEqualTo(pair.loopSessionId());
        assertThat(head.getThinkEngine()).isEqualTo("trillian-head");
        assertThat(head.getProjectId()).isEqualTo(pair.home());
        assertThat(head.getEngineParams())
                .containsEntry(TrillianHeadService.PARAM_HEAD_THREAD, threadId)
                .containsEntry(TrillianSessionBootstrapper.PARAM_TRILLIAN_USER_NAME, pair.account());

        // The head answered — in the thread, as the account, not in its chat.
        pollUntil(() -> threadHasMessageFrom(pair.account(), threadId, answer));
        pollUntil(() -> thinkProcessService
                .findById(headId)
                .map(p -> p.getStatus())
                .filter(s -> s == de.mhus.vance.api.thinkprocess.ThinkProcessStatus.IDLE)
                .isPresent());

        // The head's system prompt is the head engine's own conversation
        // doctrine — not Frankie's worker prompt ("not a chat partner"),
        // which an appended recipe prefix could never take back.
        assertThat(ScriptedAiProvider.lastSystemMessage(HEAD_MODEL))
                .contains("You are this Trillian in one conversation")
                .contains("thread_message_add")
                .doesNotContain("not a chat partner");

        // 2. A second contribution — the head hands real work to its loop.
        threads.postMessage(TENANT, threadId, USER, "And how many are there?", null);
        String taskId = pollTaskIdFromLoopChat(pair.loopId());
        assertThat(taskId).isNotBlank();

        // 3. The loop reports — and the report goes BACK TO THE HEAD, not to
        //    the human's control process: results return to the requester.
        ScriptedAiProvider.enqueueAction(
                LOOP_MODEL, "task_complete", "{\"taskId\": \"" + taskId + "\", \"result\": \"" + result + "\"}");
        trillianApi.wakePeer(pair.loopId());

        pollUntil(() -> threadHasMessageFrom(pair.account(), threadId, result));
        // The task_done, not the task_request that carries the same id —
        // the routing claim is about where the RESULT went.
        Document taskDone = pollOne(
                "engine_messages",
                Filters.and(
                        Filters.eq("payload.taskId", taskId), Filters.eq("payload.trillianTaskEvent", "task_done")));
        assertThat(taskDone.getString("targetProcessId")).isEqualTo(headId);

        // 4. Conclude: the head archives the thread, the sweep closes the
        //    head — thread and head end together.
        threads.postMessage(TENANT, threadId, USER, "Thanks, that settles it.", null);
        pollUntil(() -> threads.findById(TENANT, threadId)
                .map(t -> t.getStatus() == MaximegalonStatus.ARCHIVED)
                .orElse(false));
        pollUntil(() -> thinkProcessService
                .findById(headId)
                .map(p -> p.getStatus() == de.mhus.vance.api.thinkprocess.ThinkProcessStatus.CLOSED)
                .isPresent());
    }

    // ──────────────────── The mechanical end ────────────────────

    @Test
    void anIdleConversation_isClosedByTheSweep_withAFarewell() throws Exception {
        Pair pair = bootstrap("trillian-heads-sweep");
        String threadId = new ObjectId().toHexString();
        String answer = "Still here, ask away.";
        enqueueHeadAction("thread_message_add", threadId, answer);
        ScriptedAiProvider.enqueueReply(HEAD_MODEL, "answered");

        createConversation(pair.account(), threadId, "Ping", "Ping");
        pollUntil(() -> threadHasMessageFrom(pair.account(), threadId, answer));
        String headId = pollProcessIdByName("trillian-head-" + threadId);
        // Idle is measured on the head: a head still in its turn is working.
        pollUntil(() -> thinkProcessService
                .findById(headId)
                .map(p -> p.getStatus() == de.mhus.vance.api.thinkprocess.ThinkProcessStatus.IDLE)
                .orElse(false));

        // Nine days later, one sweep round: nothing owed, the head idle —
        // closing line from the account, thread archived; the head follows
        // on the next real tick.
        ThinkProcessDocument loop = thinkProcessService.findById(pair.loopId()).orElseThrow();
        headService.sweepLoop(loop, Instant.now().plus(Duration.ofDays(9)));

        MaximegalonDocument closed = threads.findById(TENANT, threadId).orElseThrow();
        assertThat(closed.getStatus()).isEqualTo(MaximegalonStatus.ARCHIVED);
        assertThat(closed.getMessages().stream()
                        .anyMatch(m -> pair.account().equals(m.getAuthorUserId())
                                && m.getBody().contains("idle")))
                .isTrue();
        pollUntil(() -> thinkProcessService
                .findById(headId)
                .map(p -> p.getStatus() == de.mhus.vance.api.thinkprocess.ThinkProcessStatus.CLOSED)
                .isPresent());
    }

    @Test
    void aThreadWhoseHeadWasClosed_getsANewHead_andIsAnsweredAgain() throws Exception {
        // Process names are unique per session even for CLOSED processes — the
        // real Mongo index is the point of this test: a second head for the
        // same thread must not collide with the first one forever.
        Pair pair = bootstrap("trillian-heads-rebuild");
        String threadId = new ObjectId().toHexString();
        String first = "First answer.";
        enqueueHeadAction("thread_message_add", threadId, first);
        ScriptedAiProvider.enqueueReply(HEAD_MODEL, "answered");

        createConversation(pair.account(), threadId, "Hello", "Hello");
        pollUntil(() -> threadHasMessageFrom(pair.account(), threadId, first));
        String firstHead = pollProcessIdByName("trillian-head-" + threadId);
        pollUntil(() -> thinkProcessService
                .findById(firstHead)
                .map(p -> p.getStatus() == de.mhus.vance.api.thinkprocess.ThinkProcessStatus.IDLE)
                .orElse(false));

        // The head dies while its thread stays open (force-stop, crash).
        thinkProcessService.closeProcess(firstHead, de.mhus.vance.api.thinkprocess.CloseReason.STOPPED);

        String second = "Second answer, from a fresh head.";
        enqueueHeadAction("thread_message_add", threadId, second);
        ScriptedAiProvider.enqueueReply(HEAD_MODEL, "answered again");
        threads.postMessage(TENANT, threadId, USER, "Are you still there?", null);

        String secondHead = pollProcessIdByName("trillian-head-" + threadId + "-2");
        assertThat(secondHead).isNotEqualTo(firstHead);
        pollUntil(() -> threadHasMessageFrom(pair.account(), threadId, second));
    }

    // ──────────────────── The axis, seen from the command path ────────────────────

    @Test
    void colinReportsMultiHeadedInInfo() throws Exception {
        Pair pair = bootstrap("trillian-heads-info");

        EngineCommandResult result = commandDispatcher.dispatch(
                thinkProcessService.findById(pair.controlProcessId()).orElseThrow(),
                new EngineCommand("trillian", Map.of("text", "info")));

        assertThat(result.message()).contains("multi-headed");
        @SuppressWarnings("unchecked")
        Map<String, Object> control = (Map<String, Object>) ((Map<String, Object>) result.value()).get("control");
        assertThat(control).containsEntry("nature", "colin").containsEntry("heads", "multi");
    }

    // ──────────────────── Helpers ────────────────────

    private record Pair(String account, String home, String controlProcessId, String loopSessionId, String loopId) {}

    /** Boots a colin control session through the real bootstrap path. */
    private Pair bootstrap(String projectName) throws Exception {
        ProjectDocument project = projectService.create(TENANT, projectName, null, null, null);
        SessionDocument control = sessionService.create(
                TENANT, USER, project.getName(), "Trillian heads E2E", "default", "e2e", "e2e-" + projectName);
        ThinkProcessDocument controlProcess = sessionChatBootstrapper
                .ensureChatProcess(control, null, "trillian-colin")
                .orElseThrow();
        controlProcess = thinkProcessService.findById(controlProcess.getId()).orElseThrow();
        String account = param(controlProcess, TrillianSessionBootstrapper.PARAM_TRILLIAN_USER_NAME);
        String loopSessionId = param(controlProcess, TrillianSessionBootstrapper.PARAM_PEER_SESSION_ID);
        String loopId = param(controlProcess, TrillianSessionBootstrapper.PARAM_PEER_PROCESS_ID);
        assertThat(account).startsWith("_trillian-colin-");
        return new Pair(
                account,
                de.mhus.vance.shared.home.HomeBootstrapService.hubProjectName(account),
                controlProcess.getId(),
                loopSessionId,
                loopId);
    }

    private static String param(ThinkProcessDocument process, String key) {
        Object v = process.getEngineParams() == null
                ? null
                : process.getEngineParams().get(key);
        return v == null ? null : v.toString();
    }

    private static void enqueueHeadAction(String tool, String threadId, String body) {
        ScriptedAiProvider.enqueueAction(
                HEAD_MODEL, tool, "{\"threadId\": \"" + threadId + "\", \"body\": \"" + body + "\"}");
    }

    private void createConversation(String account, String threadId, String title, String opener) {
        MaximegalonMessage openerMessage = MaximegalonMessage.builder()
                .id(new ObjectId().toHexString())
                .authorUserId(USER)
                .body(opener)
                .createdAt(Instant.now())
                .readBy(new ArrayList<>(List.of(USER)))
                .reactions(new ArrayList<>())
                .build();
        MaximegalonDocument item = new MaximegalonDocument();
        item.setId(threadId);
        item.setTenantId(TENANT);
        item.setAssignedToUserId(account);
        item.setOriginatorUserId(USER);
        item.setType(MaximegalonType.OUTPUT_TEXT);
        item.setStatus(MaximegalonStatus.PENDING);
        item.setTitle(title);
        item.setBody(opener);
        item.setCriticality(de.mhus.vance.api.inbox.Criticality.LOW);
        item.setTags(new ArrayList<>(List.of(MaximegalonService.TAG_DISCUSSION)));
        item.setMessages(new ArrayList<>(List.of(openerMessage)));
        threads.create(item);
    }

    private boolean threadHasMessageFrom(String account, String threadId, String body) {
        return threads.findById(TENANT, threadId).orElseThrow().getMessages().stream()
                .anyMatch(
                        m -> account.equals(m.getAuthorUserId()) && m.getBody().contains(body));
    }

    /** The task id of the first task_request that reached the loop's chat log. */
    private String pollTaskIdFromLoopChat(String loopId) throws InterruptedException {
        Pattern taskPattern = Pattern.compile("taskId=\"([^\"]+)\"");
        return pollUntil(() -> {
            for (Document row : db().getCollection("chat_messages")
                    .find(Filters.and(eq("thinkProcessId", loopId), Filters.regex("content", "Task request")))) {
                Matcher m = taskPattern.matcher(row.getString("content"));
                if (m.find()) {
                    return m.group(1);
                }
            }
            return null;
        });
    }

    private String pollProcessIdByName(String name) throws InterruptedException {
        return pollUntil(() -> {
            Document row =
                    db().getCollection("think_processes").find(eq("name", name)).first();
            return row == null ? null : row.get("_id").toString();
        });
    }

    private Document pollOne(String collection, org.bson.conversions.Bson filter) throws InterruptedException {
        return pollUntil(() -> db().getCollection(collection).find(filter).first());
    }

    private <T> T pollUntil(Supplier<T> probe) throws InterruptedException {
        Instant deadline = Instant.now().plus(WAIT);
        T last = null;
        while (Instant.now().isBefore(deadline)) {
            last = probe.get();
            if (last != null) {
                if (!(last instanceof Boolean b) || b) {
                    return last;
                }
            }
            Thread.sleep(200);
        }
        throw new AssertionError("Condition not met within " + WAIT + " — last observation: " + last);
    }
}
