package de.mhus.vance.aitest;

import static org.assertj.core.api.Assertions.assertThat;

import com.mongodb.client.model.Filters;
import de.mhus.vance.brain.VanceBrainApplication;
import de.mhus.vance.brain.arthur.ArthurEngine;
import de.mhus.vance.brain.thinkengine.ThinkEngineService;
import de.mhus.vance.shared.project.ProjectService;
import de.mhus.vance.shared.session.SessionService;
import de.mhus.vance.shared.settings.SettingService;
import de.mhus.vance.shared.thinkprocess.ThinkProcessDocument;
import de.mhus.vance.shared.thinkprocess.ThinkProcessService;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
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

/**
 * ASK_USER fires mid-EXECUTING — deterministic, no real LLM.
 *
 * <p>Plan-Mode + ASK_USER in the same turn lifecycle is the trickiest branch in
 * Arthur's {@code runTurn}:
 *
 * <ul>
 *   <li>Arthur is in {@code EXECUTING} with a half-completed TodoList.</li>
 *   <li>The model emits {@code ASK_USER} for a sub-step detail.</li>
 *   <li>Arthur yields the lane with {@code awaiting_user_input=true}, persists the
 *       question into {@code chat_messages} and parks.</li>
 *   <li>The user's answer arrives over the real wire (foot {@code /debug/chat} →
 *       {@code process-steer}), lands in the pending queue, the lane drains it,
 *       Arthur consumes the answer and the plan moves on without losing its
 *       TodoList.</li>
 * </ul>
 *
 * <p>What this test pins down:
 * <ul>
 *   <li>ASK_USER mid-plan does not throw "ASK_USER is forbidden on event-turns" — that
 *       gate was lifted with the cross-engine picker refactor, and a regression
 *       would re-park Arthur indefinitely.</li>
 *   <li>The question lands as a regular ASSISTANT chat message; the plan's mode stays
 *       {@code EXECUTING} and the todos survive.</li>
 *   <li>A follow-up user chat re-drains the lane and the plan progresses.</li>
 * </ul>
 *
 * <p>The model is the {@link ScriptedAiProvider}: the action sequence is fixed, so
 * the test checks the engine's lifecycle, not a model's willingness to ask. The
 * earlier version let a real model decide when to ask and was not green on any
 * model tried — the execution prompt tells a model to do the work, so whether and
 * when it asked was luck.
 */
@SpringBootTest(
        classes = {VanceBrainApplication.class, ScriptedAiProvider.class},
        webEnvironment = SpringBootTest.WebEnvironment.DEFINED_PORT)
@ActiveProfiles("aitest")
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@Tag("it")
class PlanModeAskUserMidExecuteTest extends AbstractAiTest {

    private static final String TEST_PROJECT = "plan-ask-user-hole";
    private static final String USERNAME = "wile.coyote";

    private static final String MODEL_KEY = "chat";
    private static final String MODEL_FULL = "scripted:chat";

    private static final String QUESTION = "Soll der Notify-Channel über Email oder Slack laufen?";
    private static final String RESUMED_REPLY = "PLAN-ASK-USER-RESUMED-OK";

    private static final Duration STEP_TIMEOUT = Duration.ofSeconds(60);

    @Autowired
    private SettingService settingService;

    @Autowired
    private SessionService sessionService;

    @Autowired
    private ProjectService projectService;

    @Autowired
    private ThinkProcessService thinkProcessService;

    @Autowired
    private ThinkEngineService thinkEngineService;

    private final HttpClient http =
            HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();
    private final tools.jackson.databind.ObjectMapper json =
            tools.jackson.databind.json.JsonMapper.builder().build();

    private BrainAuthClient auth;

    @BeforeAll
    void setUp() throws Exception {
        ScriptedAiProvider.resetReplies();
        // Dummy key so ChatBehaviorBuilder accepts the scripted provider config.
        settingService.setEncryptedPassword(
                TENANT, "project", "_tenant", "ai.provider.scripted.apiKey", "test-dummy-key");
        // Evergreen fallback so an extra format round-trip never starves.
        ScriptedAiProvider.setDefaultReply(MODEL_KEY, "ok");
        projectService.create(TENANT, TEST_PROJECT, "Plan ask-user E2E", null, List.of());

        auth = new BrainAuthClient(AitestPorts.HTTP + "", TENANT, USERNAME, "acme-rocket");
        auth.mint();

        // Catalog entry for the scripted model — without one the catalog falls back
        // to an 8k context and the memory compactor fires EMERGENCY on every turn,
        // whose summarizer call shares the scripted queue (see ShootyGuardE2ETest).
        createDocument(TEST_PROJECT, "_vance/model/scripted/chat.yaml", """
                contextWindowTokens: 128000
                defaultMaxOutputTokens: 8192
                size: LARGE
                """, "text/yaml");
        BrainAuthClient admin = new BrainAuthClient(AitestPorts.HTTP + "", TENANT, "marvin.acme", "toon-boss");
        admin.mint();
        HttpResponse<String> refresh = http.send(
                HttpRequest.newBuilder(URI.create(AitestPorts.HTTP + "/brain/" + TENANT + "/admin/ai-models/refresh"))
                        .timeout(Duration.ofSeconds(15))
                        .header("Authorization", "Bearer " + admin.token())
                        .POST(HttpRequest.BodyPublishers.noBody())
                        .build(),
                HttpResponse.BodyHandlers.ofString());
        assertThat(refresh.statusCode())
                .as("POST /admin/ai-models/refresh must succeed — body: %s", refresh.body())
                .isEqualTo(200);
    }

    @Test
    void askUserMidExecuting_persistsQuestion_andResumesPlanOnAnswer() throws Exception {
        var session =
                sessionService.create(TENANT, USERNAME, TEST_PROJECT, "plan-ask-user", "default", "ai-test", null);

        Map<String, Object> engineParams = new LinkedHashMap<>();
        engineParams.put("model", MODEL_FULL);
        engineParams.put("validation", false);

        ThinkProcessDocument chat = thinkProcessService.create(
                TENANT,
                TEST_PROJECT,
                session.getSessionId(),
                "chat",
                ArthurEngine.NAME,
                ArthurEngine.VERSION,
                "Plan ask-user chat",
                "Chat process for the plan-mode ASK_USER E2E.",
                /*parentProcessId*/ null,
                engineParams,
                /*recipeName*/ "arthur",
                /*promptOverride*/ null,
                /*promptOverrideAppend*/ null,
                /*promptMode*/ null,
                /*dataRelayCorrectionOverride*/ null,
                /*allowedToolsOverride*/ null,
                /*connectionProfile*/ null,
                /*defaultActiveSkills*/ List.of(),
                /*allowedSkillsOverride*/ null);
        String arthurId = chat.getId();
        thinkEngineService.start(chat);

        bindFootTo(session.getSessionId());

        // The scripted model's whole conversation, in the order the engine will ask:
        //   turn 1 (plan request):  START_PLAN → PROPOSE_PLAN         → parks in PLANNING
        //   turn 2 (approval):      START_EXECUTION → TODO_UPDATE → ASK_USER → parks in EXECUTING
        //   turn 3 (the answer):    TODO_UPDATE → ANSWER
        ScriptedAiProvider.enqueueAction(MODEL_KEY, "arthur_action", startPlanJson());
        ScriptedAiProvider.enqueueAction(MODEL_KEY, "arthur_action", proposePlanJson());
        ScriptedAiProvider.enqueueAction(MODEL_KEY, "arthur_action", startExecutionJson());
        ScriptedAiProvider.enqueueAction(MODEL_KEY, "arthur_action", todoUpdateJson("1", "IN_PROGRESS"));
        ScriptedAiProvider.enqueueAction(MODEL_KEY, "arthur_action", askUserJson(QUESTION));
        ScriptedAiProvider.enqueueAction(MODEL_KEY, "arthur_action", todoUpdateJson("1", "COMPLETED"));
        ScriptedAiProvider.enqueueAction(MODEL_KEY, "arthur_action", answerJson(RESUMED_REPLY));

        // 1. The plan request ends with PROPOSE_PLAN: Arthur waits in PLANNING.
        FootProcess.InputResult planRequest = foot.chat("Plane bitte das Feature NOTIFY_TEAM in 3 Phasen.");
        assertThat(planRequest.ok()).as("plan request: %s", planRequest.error()).isTrue();
        Document planning = pollForOne(
                "think_processes",
                Filters.and(Filters.eq("_id", new ObjectId(arthurId)), Filters.eq("mode", "PLANNING")),
                STEP_TIMEOUT);
        assertThat(planning)
                .as("Arthur should reach PLANNING — see %s", foot.workdir().resolve("foot.log"))
                .isNotNull();

        // 2. Approval: START_EXECUTION, a first TODO_UPDATE, then the engineered ASK_USER.
        Instant beforeApprove = Instant.now();
        FootProcess.InputResult approve = foot.chat("OK, das passt. Bitte führ den Plan jetzt aus.");
        assertThat(approve.ok()).as("approval: %s", approve.error()).isTrue();

        Document asked = pollForOne(
                "chat_messages",
                Filters.and(
                        Filters.eq("thinkProcessId", arthurId),
                        Filters.eq("role", "ASSISTANT"),
                        Filters.gt("createdAt", beforeApprove),
                        Filters.regex("content", Pattern.quote(QUESTION))),
                STEP_TIMEOUT);
        assertThat(asked)
                .as("the ASK_USER question must land as an ASSISTANT chat message after the approval")
                .isNotNull();

        // The regression this guards: the mid-plan ASK_USER must not wipe the TodoList
        // or reset the mode.
        Document afterAsk = findOne("think_processes", Filters.eq("_id", new ObjectId(arthurId)));
        assertThat(afterAsk)
                .as("chat process should still exist after ASK_USER")
                .isNotNull();
        assertThat(afterAsk.getString("mode"))
                .as("ASK_USER must not reset the plan mode")
                .isEqualTo("EXECUTING");
        List<Document> todosAfterAsk = afterAsk.getList("todos", Document.class);
        assertThat(todosAfterAsk)
                .as("ASK_USER must not wipe the TodoList")
                .isNotNull()
                .hasSize(3);

        // 3. The answer re-drains the lane: the plan consumes it and progresses.
        Instant beforeAnswer = Instant.now();
        FootProcess.InputResult answer = foot.chat("Slack.");
        assertThat(answer.ok()).as("answer: %s", answer.error()).isTrue();

        Document resumed = pollForOne(
                "chat_messages",
                Filters.and(
                        Filters.eq("thinkProcessId", arthurId),
                        Filters.eq("role", "ASSISTANT"),
                        Filters.gt("createdAt", beforeAnswer),
                        Filters.regex("content", Pattern.quote(RESUMED_REPLY))),
                STEP_TIMEOUT);
        assertThat(resumed)
                .as("the resumed lane must consume the answer and produce the next output")
                .isNotNull();

        Document afterAnswer = findOne("think_processes", Filters.eq("_id", new ObjectId(arthurId)));
        List<Document> todosAfterAnswer = afterAnswer.getList("todos", Document.class);
        assertThat(todosAfterAnswer)
                .as("the TodoList must survive the answer")
                .isNotNull()
                .hasSize(3);
        assertThat(todosAfterAnswer.get(0).getString("status"))
                .as("the scripted TODO_UPDATE after the answer completes the first item")
                .isEqualTo("COMPLETED");
        assertThat(ScriptedAiProvider.remaining(MODEL_KEY))
                .as("every scripted step must have been consumed — fewer means the engine took a different path")
                .isZero();
    }

    /** Binds foot to the session over the real WebSocket and selects the chat process. */
    private void bindFootTo(String sessionId) throws Exception {
        assertThat(foot.command("/connect").matched())
                .as("/connect should match")
                .isTrue();
        assertThat(pollUntil(
                        Duration.ofSeconds(30),
                        () -> Boolean.TRUE.equals(foot.state().get("connectionOpen"))))
                .as("WebSocket should reach connectionOpen=true")
                .isTrue();
        assertThat(foot.command("/session-resume " + sessionId).matched())
                .as("/session-resume should match")
                .isTrue();
        assertThat(foot.command("/process chat").matched())
                .as("/process chat should match")
                .isTrue();
    }

    private static String startPlanJson() {
        return "{\"type\":\"START_PLAN\",\"reason\":\"architecture change\","
                + "\"goal\":\"Add the NOTIFY_TEAM action type to Arthur\"}";
    }

    private static String proposePlanJson() {
        return "{\"type\":\"PROPOSE_PLAN\",\"reason\":\"exploration done\","
                + "\"summary\":\"NOTIFY_TEAM in three phases\","
                + "\"plan\":\"## Plan\\n1. Schema\\n2. Handler\\n3. Unit test\","
                + "\"todos\":[{\"id\":\"1\",\"content\":\"Extend the action schema\"},"
                + "{\"id\":\"2\",\"content\":\"Add the engine handler\"},"
                + "{\"id\":\"3\",\"content\":\"Write the unit test\"}]}";
    }

    private static String startExecutionJson() {
        return "{\"type\":\"START_EXECUTION\",\"reason\":\"user accepted the plan\"}";
    }

    private static String todoUpdateJson(String id, String status) {
        return "{\"type\":\"TODO_UPDATE\",\"reason\":\"progress\"," + "\"updates\":[{\"id\":\"" + id
                + "\",\"status\":\"" + status + "\"}]}";
    }

    private static String askUserJson(String question) {
        return "{\"type\":\"ASK_USER\",\"reason\":\"sub-step detail\",\"message\":\"" + question + "\"}";
    }

    private static String answerJson(String message) {
        return "{\"type\":\"ANSWER\",\"reason\":\"done\",\"message\":\"" + message + "\"}";
    }

    private void createDocument(String projectId, String path, String inlineText, String mimeType) throws Exception {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("path", path);
        body.put("inlineText", inlineText);
        body.put("mimeType", mimeType);

        HttpResponse<String> response = http.send(
                HttpRequest.newBuilder(
                                URI.create(AitestPorts.HTTP + "/brain/" + TENANT + "/documents?projectId=" + projectId))
                        .timeout(Duration.ofSeconds(15))
                        .header("Content-Type", "application/json")
                        .header("Authorization", "Bearer " + auth.token())
                        .POST(HttpRequest.BodyPublishers.ofString(json.writeValueAsString(body)))
                        .build(),
                HttpResponse.BodyHandlers.ofString());
        assertThat(response.statusCode())
                .as("POST /documents projectId=%s path=%s — body: %s", projectId, path, response.body())
                .isEqualTo(201);
    }
}
