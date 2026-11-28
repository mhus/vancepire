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
import java.nio.file.Files;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.regex.Pattern;
import org.bson.Document;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.ActiveProfiles;

/**
 * End-to-end verification of the "active message queue"
 * ({@code planning/archive/active-message-queue.md}) over the real wire — foot's
 * {@code /debug/chat} against the brain's {@code process-steer} handler,
 * deterministic via the {@link ScriptedAiProvider} (no real LLM, IT lane).
 *
 * <p>The scenario is the one the feature exists for: <b>the user sends a
 * message while the engine is still working.</b> What only this chain
 * proves:
 *
 * <ol>
 *   <li><b>Persist-bound ack</b> — the {@code process-steer} reply comes
 *       back while the running turn is parked inside its model call. A
 *       turn-bound ack (the pre-queue semantics) would block here until the
 *       gate is released.</li>
 *   <li><b>Queue, not loss</b> — the message is durable in
 *       {@code engine_messages} with {@code drainedAt} unset while the turn
 *       runs.</li>
 *   <li><b>Pickup at the loop boundary</b> — the running Arthur turn yields
 *       at its next action-loop boundary (it was mid multi-iteration turn)
 *       and the queued message is drained into the following turn, which
 *       answers it. The yield also persists the cut-short turn's narration
 *       instead of losing the in-turn record.</li>
 *   <li><b>Client queue display</b> — foot prints its "queued" note at the
 *       ack and the "picked up" note when the engine drains, both visible
 *       in {@code foot.log}.</li>
 * </ol>
 *
 * <p>Turn 1 is deliberately a <em>free-text</em> reply (no action call):
 * Arthur corrects and re-enters the action loop, so the queued message is
 * taken up mid-turn at a loop boundary rather than merely by the next turn
 * — the loop-level contract is additionally pinned by
 * {@code StructuredActionEnginePendingPickupTest} on the unit level.
 */
@SpringBootTest(
        classes = {VanceBrainApplication.class, ScriptedAiProvider.class},
        webEnvironment = SpringBootTest.WebEnvironment.DEFINED_PORT)
@ActiveProfiles("aitest")
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@Tag("it")
class ActiveMessageQueueITTest extends AbstractAiTest {

    private static final String TEST_PROJECT = "queue-e2e-hole";
    private static final String USERNAME = "wile.coyote";

    private static final String MODEL_KEY = "chat";
    private static final String MODEL_FULL = "scripted:chat";

    private static final String FIRST_TEXT = "first question — starts the long turn";
    private static final String NARRATION = "QUEUE-E2E-IN-TURN-NARRATION";
    private static final String SECOND_TEXT = "second question — sent while the turn runs";
    private static final String REPLY_TWO = "QUEUE-E2E-SECOND-REPLY-OK";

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
        // The project row must exist as a real project — foot's
        // /session-resume resolves it and 404s/500s otherwise (documents
        // alone do not create the project row).
        projectService.create(TENANT, TEST_PROJECT, "Queue E2E", null, java.util.List.of());

        auth = new BrainAuthClient(AitestPorts.HTTP + "", TENANT, USERNAME, "acme-rocket");
        auth.mint();

        // Catalog entry for the scripted model — without one the catalog
        // falls back to an 8k context and the memory compactor fires
        // EMERGENCY on every turn, whose summarizer call shares the
        // scripted queue (same reasoning as ShootyGuardE2ETest).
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
    void messageSentWhileTurnRuns_isQueued_thenTakenUpAtTheNextLoopBoundary() throws Exception {
        // The WS identity is the login name (VanceHandshakeInterceptor passes
        // claims.username() as the connection-context userId) — the session
        // must carry the same identity or foot's /session-resume is rejected
        // as a foreign session.
        var session = sessionService.create(
                TENANT, USERNAME, TEST_PROJECT, "active-message-queue", "default", "ai-test", null);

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
                "Queue E2E chat",
                "Chat process for the active-message-queue E2E.",
                /*parentProcessId*/ null,
                engineParams,
                /*recipeName*/ "arthur",
                /*promptOverride*/ null,
                /*promptOverrideAppend*/ null,
                /*promptMode*/ null,
                /*dataRelayCorrectionOverride*/ null,
                /*allowedToolsOverride*/ null,
                /*connectionProfile*/ null,
                /*defaultActiveSkills*/ java.util.List.of(),
                /*allowedSkillsOverride*/ null);
        String chatId = chat.getId();
        thinkEngineService.start(chat);

        // Bind foot to that session over the real WebSocket.
        assertThat(foot.command("/connect").matched())
                .as("/connect should match")
                .isTrue();
        assertThat(pollUntil(
                        Duration.ofSeconds(30),
                        () -> Boolean.TRUE.equals(foot.state().get("connectionOpen"))))
                .as("WebSocket should reach connectionOpen=true")
                .isTrue();
        assertThat(foot.command("/session-resume " + session.getSessionId()).matched())
                .as("/session-resume should match")
                .isTrue();
        assertThat(foot.command("/process chat").matched())
                .as("/process chat should match")
                .isTrue();

        // Turn 1: the model's first reply is free text (no action), so the
        // turn would normally run another action-loop iteration — and the
        // call itself is held at the gate.
        ScriptedAiProvider.blockNextCall();
        ScriptedAiProvider.enqueueReply(MODEL_KEY, NARRATION);
        // The queued message's turn answers with a terminal action.
        ScriptedAiProvider.enqueueAction(MODEL_KEY, "arthur_action", answerJson(REPLY_TWO));

        FootProcess.InputResult first = foot.chatNoWait(FIRST_TEXT);
        assertThat(first.ok())
                .as("first steer must be acked: %s", first.error())
                .isTrue();

        // The turn is now parked inside its model call.
        assertThat(ScriptedAiProvider.awaitCallStarted(Duration.ofSeconds(30)))
                .as("the first turn must reach the model call within 30s — see "
                        + foot.workdir().resolve("foot.log"))
                .isTrue();

        // ── The feature: send while the engine works ────────────────────
        long t0 = System.nanoTime();
        FootProcess.InputResult second = foot.chatNoWait(SECOND_TEXT);
        long ackMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - t0);

        assertThat(second.ok())
                .as("the steer ack must not wait for the running turn: %s", second.error())
                .isTrue();
        assertThat(ackMs)
                .as("the persist-bound ack must return in seconds while the turn is parked")
                .isLessThan(20_000);

        // Queued, not lost: the message sits undrained in the queue.
        Document queued = pollForOne(
                "engine_messages",
                Filters.and(
                        Filters.eq("targetProcessId", chatId),
                        Filters.regex("content", Pattern.quote(SECOND_TEXT)),
                        Filters.eq("drainedAt", null)),
                Duration.ofSeconds(10));
        assertThat(queued)
                .as("the second message must be queued in engine_messages while the turn runs")
                .isNotNull();

        // ── Release the model: the turn yields, the queue drains ────────
        ScriptedAiProvider.releaseCall();

        boolean answered = pollUntil(Duration.ofSeconds(90), () -> assistantReplyExists(chatId, REPLY_TWO));
        assertThat(answered)
                .as("the queued message must be picked up and answered — see "
                        + foot.workdir().resolve("foot.log"))
                .isTrue();

        Document drained = findOne(
                "engine_messages",
                Filters.and(
                        Filters.eq("targetProcessId", chatId),
                        Filters.regex("content", Pattern.quote(SECOND_TEXT)),
                        Filters.ne("drainedAt", null)));
        assertThat(drained)
                .as("the engine must have drained the queued message (drainedAt set)")
                .isNotNull();

        // The cut-short turn keeps its in-turn record: the narration is
        // persisted as an ASSISTANT message instead of vanishing with the
        // yield.
        assertThat(assistantReplyExists(chatId, NARRATION))
                .as("the yielded turn's narration must survive as an ASSISTANT message")
                .isTrue();

        // The client display: foot noted the queue at the ack and the
        // uptake when the engine drained (QueuedSendState tracks only this
        // client's sends).
        String footLog = Files.readString(foot.workdir().resolve("foot.log"));
        assertThat(footLog)
                .as("foot must print the queue note and the pickup note — see foot.log")
                .contains("queued")
                .contains("picked up");
    }

    /** {@code arthur_action} ANSWER payload for the scripted provider. */
    private static String answerJson(String message) {
        return "{\"type\":\"ANSWER\",\"reason\":\"done\",\"message\":\"" + message + "\"}";
    }

    /** Whether an ASSISTANT message carrying {@code marker} exists for the process. */
    private boolean assistantReplyExists(String processId, String marker) {
        Document reply = mongo.getCollection("chat_messages")
                .find(Filters.and(
                        Filters.eq("thinkProcessId", processId),
                        Filters.eq("role", "ASSISTANT"),
                        Filters.regex("content", Pattern.quote(marker))))
                .first();
        return reply != null;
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
