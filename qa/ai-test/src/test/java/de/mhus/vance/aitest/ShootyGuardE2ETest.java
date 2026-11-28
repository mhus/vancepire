package de.mhus.vance.aitest;

import static org.assertj.core.api.Assertions.assertThat;

import com.mongodb.client.model.Filters;
import com.mongodb.client.model.Sorts;
import de.mhus.vance.api.command.EngineCommandOutcome;
import de.mhus.vance.brain.VanceBrainApplication;
import de.mhus.vance.brain.arthur.ArthurEngine;
import de.mhus.vance.brain.command.EngineCommand;
import de.mhus.vance.brain.command.EngineCommandDispatcher;
import de.mhus.vance.brain.command.EngineCommandResult;
import de.mhus.vance.brain.frankie.FrankieEngine;
import de.mhus.vance.brain.guard.ShootyGuardService;
import de.mhus.vance.brain.recipe.RecipeLoader;
import de.mhus.vance.brain.thinkengine.ProcessEventEmitter;
import de.mhus.vance.brain.thinkengine.SteerMessage;
import de.mhus.vance.brain.thinkengine.SteerMessageCodec;
import de.mhus.vance.brain.thinkengine.ThinkEngineService;
import de.mhus.vance.shared.session.SessionService;
import de.mhus.vance.shared.settings.SettingService;
import de.mhus.vance.shared.thinkprocess.ThinkProcessDocument;
import de.mhus.vance.shared.thinkprocess.ThinkProcessService;
import de.mhus.vance.shared.user.UserService;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.bson.Document;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.MethodOrderer;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.junit.jupiter.api.TestMethodOrder;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.ActiveProfiles;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;

/**
 * End-to-end verification of the Shooty guard system — all three hook
 * points of one recipe on one Frankie chat process, deterministically via
 * the {@link ScriptedAiProvider} (no real LLM, IT lane). Frankie is the
 * right engine for the STOP assertion because its natural stop always
 * yields — Arthur/Eddie fire the yield guard only on non-awaiting turns
 * (DELEGATE/WAIT-style), while a plain chat reply parks awaiting-user-input
 * where the shared gate is a deliberate no-op (that gate is pinned by
 * StructuredActionEngineGuardGateTest on the unit level). What only the
 * full chain proves:
 *
 * <ol>
 *   <li><b>START</b> — a {@code trigger: start} guard script (real GraalJS,
 *       loaded from the document cascade) replaces the turn's system prompt
 *       via {@code vance.guard.setTurnPrompt}; the scripted provider's
 *       captured request must carry the guard's framing and NOT the
 *       recipe's {@code promptPrefix}. The loop-scratch run counter proves
 *       the guard fired exactly once for the genuine user turn.</li>
 *   <li><b>STOP</b> — after the assistant reply, a {@code trigger: stop}
 *       guard injects a follow-up via {@code continueWith}: the
 *       {@code [completion-guard]} USER message lands in the pending queue,
 *       a lane turn runs it, the second scripted reply persists as an
 *       ASSISTANT message, and {@code guardRounds} is 1. The START counter
 *       staying at 1 proves the guard-injected turn did NOT re-fire the
 *       start guards (else every completion round would multiply them).</li>
 *   <li><b>COMMAND</b> — a {@code trigger: command} guard denies a
 *       dispatched engine command hard ({@code deniedByGuard}), while the
 *       exempt {@code guard} verb still answers — the off-switch
 *       {@code //guard ...} must survive a broken/vetoing command guard.</li>
 *   <li><b>Arthur's yield gate</b> (steps 4-5) — a conversational chat
 *       reply parks Arthur awaiting-user-input and must NOT fire the
 *       yield guard; a real {@code WAIT} action (the provider's new
 *       action-call support: an {@code arthur_action} tool call) emits
 *       its message, parks IDLE and DOES fire it — follow-up injected,
 *       follow-up turn ran, one round counted, and the START counter
 *       shows one run per genuine user turn (twice, not three times).</li>
 * </ol>
 *
 * <p>The recipe and the three guard scripts are created as real documents
 * over REST (permission path included); the guard scripts therefore load
 * through the genuine document cascade, not from test fixtures. The user
 * turn enters through the same pending-queue + lane-schedule chain the WS
 * inbound uses.
 */
@SpringBootTest(
        classes = {VanceBrainApplication.class, ScriptedAiProvider.class},
        webEnvironment = SpringBootTest.WebEnvironment.DEFINED_PORT)
@ActiveProfiles("aitest")
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
@Tag("it")
class ShootyGuardE2ETest extends AbstractAiTest {

    private static final String TEST_PROJECT = "shooty-e2e-hole";
    private static final String USERNAME = "wile.coyote";

    private static final String MODEL_KEY = "chat";
    private static final String MODEL_FULL = "scripted:chat";
    private static final String RECIPE_NAME = "shooty-e2e";

    private static final String RECIPE_MARKER = "SHOOTY-E2E-RECIPE-PROMPT";
    private static final String TURN_PROMPT_MARKER = "SHOOTY-E2E-GUARD-FRAMING";
    private static final String REPLY_ONE = "TURN-ONE-REPLY-OK";
    private static final String REPLY_TWO = "BOOM-REPLY-7";
    private static final String ARTHUR_CHAT_REPLY = "ARTHUR-CHAT-REPLY-OK";
    private static final String ARTHUR_WAIT_MSG = "ARTHUR-WAIT-STARTED-ASYNC-WORK";
    private static final String ARTHUR_FOLLOW_UP = "ARTHUR-FOLLOW-UP-OK";

    @Autowired
    private SettingService settingService;

    @Autowired
    private SessionService sessionService;

    @Autowired
    private UserService userService;

    @Autowired
    private ThinkProcessService thinkProcessService;

    @Autowired
    private ThinkEngineService thinkEngineService;

    @Autowired
    private RecipeLoader recipeLoader;

    @Autowired
    private ShootyGuardService shootyGuardService;

    @Autowired
    private EngineCommandDispatcher commandDispatcher;

    @Autowired
    private ProcessEventEmitter eventEmitter;

    private final ObjectMapper json = JsonMapper.builder().build();
    private final HttpClient http =
            HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();

    private BrainAuthClient auth;
    /** The shared Frankie chat process — created in step 1, reused by steps 2-3. */
    private String chatProcessId;
    /** The Arthur chat process — created in step 4, reused by step 5. */
    private String arthurProcessId;

    // ──────────────────────────────────────────────────────────────────
    //  Setup — scripted model, recipe + guard scripts as real documents
    // ──────────────────────────────────────────────────────────────────

    @BeforeAll
    void setUp() throws Exception {
        ScriptedAiProvider.resetReplies();
        // Dummy key so ChatBehaviorBuilder accepts the scripted provider config.
        settingService.setEncryptedPassword(
                TENANT, "project", "_tenant", "ai.provider.scripted.apiKey", "test-dummy-key");
        // Evergreen fallback (greeting / format-correction round-trips);
        // the distinctive replies below prove the actual turns ran.
        ScriptedAiProvider.setDefaultReply(MODEL_KEY, "ok");

        auth = new BrainAuthClient(AitestPorts.HTTP + "", TENANT, USERNAME, "acme-rocket");
        auth.mint();

        createDocument(TEST_PROJECT, "_vance/model/scripted/chat.yaml", """
                # A catalog entry for the scripted test model: without one,
                # ModelCatalog falls back to an 8k context and the memory
                # compactor fires EMERGENCY on every turn — its summarizer
                # call shares the scripted queue and would consume replies
                # the test queued for the engine turns.
                contextWindowTokens: 128000
                defaultMaxOutputTokens: 8192
                size: LARGE
                """, "text/yaml");
        // The catalog caches its snapshot — force the refresh so the
        // entry above is live before any process turn starts.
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

        createDocument(TEST_PROJECT, "_vance/guards/shooty-e2e-start.js", """
                // START guard — once per genuine user turn.
                // Count runs in the loop scratch (wiped per genuine user turn,
                // shared with the stop guard) and replace this turn's system
                // prompt entirely.
                vance.guard.loopValues.set(
                    'startRuns',
                    (vance.guard.loopValues.get('startRuns') || 0) + 1);
                vance.guard.setTurnPrompt(
                    'You are the SHOOTY-E2E-GUARD-FRAMING assistant. The guard owns this turn.');
                """, "text/javascript");

        createDocument(TEST_PROJECT, "_vance/guards/shooty-e2e-command.js", """
                // COMMAND guard — veto everything except the exempt verb
                // itself (the dispatcher exempts 'guard' before this script
                // even runs, so no special case is needed here).
                vance.guard.deny('verb ' + vance.guard.command.name + ' blocked by shooty-e2e');
                """, "text/javascript");

        createDocument(TEST_PROJECT, "_vance/guards/shooty-e2e-stop.js", """
                // STOP guard — exactly one follow-up per genuine user turn:
                // the loop scratch survives the (non-genuine) injected turn,
                // so the second stop passes without re-injecting.
                if (!vance.guard.loopValues.get('followUpDone')) {
                  vance.guard.loopValues.set('followUpDone', true);
                  vance.guard.continueWith('Reply with exactly: %s');
                }
                """.formatted(REPLY_TWO), "text/javascript");

        createDocument(
                TEST_PROJECT, "_vance/recipes/" + RECIPE_NAME + ".yaml", """
                description: |
                  Shooty E2E recipe — all three guard points wired to scripted
                  guard scripts. Used by ShootyGuardE2ETest (qa/ai-test, IT lane).
                engine: frankie
                params:
                  model: scripted:chat
                  validation: false
                promptPrefix: |
                  You are the %s worker. This prefix must NOT reach the model
                  while a start guard replaces the turn prompt.
                guard:
                  - script: _vance/guards/shooty-e2e-start.js
                    trigger: start
                  - script: _vance/guards/shooty-e2e-command.js
                    trigger: command
                  - script: _vance/guards/shooty-e2e-stop.js
                    trigger: stop
                    maxRounds: 2
                """.formatted(RECIPE_MARKER), "text/yaml");

        // Sanity: the recipe parses and carries all three guards — a
        // resolveGuards failure at runtime is only a WARN, so a parse error
        // would otherwise surface as "guards silently did nothing".
        var resolved = recipeLoader.load(TENANT, TEST_PROJECT, RECIPE_NAME).orElseThrow();
        assertThat(resolved.guards())
                .as("recipe must parse with all three guards")
                .hasSize(3);
    }

    // ──────────────────────────────────────────────────────────────────
    //  Step 1 — START: turn prompt replacement in the real LLM request
    // ──────────────────────────────────────────────────────────────────

    @Test
    @Order(1)
    void startGuard_replacesSystemPrompt_inRealLlmRequest() throws Exception {
        var user = userService.findByTenantAndName(TENANT, USERNAME).orElseThrow();
        var session = sessionService.create(
                TENANT, user.getId(), TEST_PROJECT, "shooty-e2e-test", "default", "ai-test", null);

        Map<String, Object> engineParams = new LinkedHashMap<>();
        engineParams.put("model", MODEL_FULL);
        engineParams.put("validation", false);

        ThinkProcessDocument chat = thinkProcessService.create(
                TENANT,
                TEST_PROJECT,
                session.getSessionId(),
                "chat",
                FrankieEngine.NAME,
                FrankieEngine.VERSION,
                "Shooty E2E chat",
                "Chat process for the Shooty guard E2E.",
                /*parentProcessId*/ null,
                engineParams,
                /*recipeName*/ RECIPE_NAME,
                /*promptOverride*/ null,
                /*promptOverrideAppend*/ null,
                /*promptMode*/ null,
                /*dataRelayCorrectionOverride*/ null,
                /*allowedToolsOverride*/ null,
                /*connectionProfile*/ null,
                /*defaultActiveSkills*/ List.of(),
                /*allowedSkillsOverride*/ null);
        chatProcessId = chat.getId();
        thinkEngineService.start(chat);

        ScriptedAiProvider.enqueueReply(MODEL_KEY, REPLY_ONE);
        ScriptedAiProvider.enqueueReply(MODEL_KEY, REPLY_TWO);
        sendUserTurn(chatProcessId, "hello from the shooty e2e");

        boolean replied = pollUntil(Duration.ofSeconds(60), () -> assistantReplyExists(chatProcessId, REPLY_ONE));
        assertThat(replied)
                .as("the scripted ASSISTANT reply '%s' must persist within 60s", REPLY_ONE)
                .isTrue();

        // The request that reached the model: the START guard's framing is
        // in, the recipe's promptPrefix is gone — full replacement, not
        // additive, proven on the real request path.
        String system = ScriptedAiProvider.lastSystemMessage(MODEL_KEY);
        assertThat(system)
                .as("the model request must carry the guard's turn prompt")
                .contains(TURN_PROMPT_MARKER);
        assertThat(system)
                .as("the recipe promptPrefix must be gone (full replacement)")
                .doesNotContain(RECIPE_MARKER);

        // The START guard ran exactly once for this genuine user turn.
        assertThat(scratchInt(chatProcessId, "startRuns"))
                .as("the start guard must have run exactly once for the user turn")
                .isEqualTo(1);
    }

    // ──────────────────────────────────────────────────────────────────
    //  Step 2 — STOP: follow-up injection + no start-guard re-fire
    // ──────────────────────────────────────────────────────────────────

    @Test
    @Order(2)
    void stopGuard_injectsFollowUp_withoutRefiringStartGuards() throws Exception {
        // The stop guard fired after step 1's reply: the follow-up is in the
        // pending queue as a [completion-guard] USER message and a lane turn
        // runs it — the second scripted reply must persist.
        boolean followedUp = pollUntil(Duration.ofSeconds(60), () -> assistantReplyExists(chatProcessId, REPLY_TWO));
        assertThat(followedUp)
                .as("the guard-injected follow-up turn must produce the " + "scripted reply '%s' within 60s", REPLY_TWO)
                .isTrue();

        // The injection went through the pending queue with the
        // [completion-guard] marker. (No sender-id assertion: Frankie
        // persists no senderUserId on USER turns — the _guard exclusion
        // is a SteerMessage-level concern, proven by startRuns below.)
        Document injected = mongo.getCollection("chat_messages")
                .find(Filters.and(
                        Filters.eq("thinkProcessId", chatProcessId),
                        Filters.eq("role", "USER"),
                        Filters.regex("content", "\\[completion-guard\\]")))
                .sort(Sorts.descending("createdAt"))
                .first();
        assertThat(injected)
                .as("continueWith must inject a [completion-guard] USER turn")
                .isNotNull();
        assertThat(injected.getString("content")).contains(REPLY_TWO);

        // The guard round was counted persistently …
        ThinkProcessDocument fresh = thinkProcessService.findById(chatProcessId).orElseThrow();
        assertThat(fresh.getGuardRounds())
                .as("continueWith must increment guardRounds (once)")
                .isEqualTo(1);
        // … and the injected turn did NOT re-fire the start guards —
        // the loop scratch survived it, so the counter still reads 1.
        assertThat(scratchInt(chatProcessId, "startRuns"))
                .as("guard-injected turns must not re-run start guards")
                .isEqualTo(1);
    }

    // ──────────────────────────────────────────────────────────────────
    //  Step 3 — COMMAND: hard deny, exempt off-switch verb
    // ──────────────────────────────────────────────────────────────────

    @Test
    @Order(3)
    void commandGuard_deniesHard_whileGuardVerbStaysExempt() {
        ThinkProcessDocument fresh = thinkProcessService.findById(chatProcessId).orElseThrow();

        EngineCommandResult denied = commandDispatcher.dispatch(fresh, new EngineCommand("ping", Map.of("text", "hi")));
        assertThat(denied.outcome()).as("a denied command must fail hard").isEqualTo(EngineCommandOutcome.ERROR);
        assertThat(denied.deniedByGuard())
                .as("the denial must carry the deniedByGuard marker")
                .isTrue();
        assertThat(denied.message())
                .as("the denial reason must name the verb and the guard")
                .contains("ping")
                .contains("blocked by shooty-e2e");

        // The off-switch survives: 'guard' is gate-exempt, so //guard …
        // stays reachable even under a deny-everything command guard.
        EngineCommandResult exempt =
                commandDispatcher.dispatch(fresh, new EngineCommand("guard", Map.of("text", "status")));
        assertThat(exempt.outcome())
                .as("the exempt 'guard' verb must not be vetoed by the command guard")
                .isEqualTo(EngineCommandOutcome.OK);
    }

    // ──────────────────────────────────────────────────────────────────
    //  Steps 4-5 — Arthur's yield gate: awaiting chat reply vs. WAIT yield
    // ──────────────────────────────────────────────────────────────────

    @Test
    @Order(4)
    void arthurChatReply_parksAwaiting_yieldGateDoesNotFire() throws Exception {
        var user = userService.findByTenantAndName(TENANT, USERNAME).orElseThrow();
        var session = sessionService.create(
                TENANT, user.getId(), TEST_PROJECT, "shooty-e2e-arthur", "default", "ai-test", null);

        Map<String, Object> engineParams = new LinkedHashMap<>();
        engineParams.put("model", MODEL_FULL);
        engineParams.put("validation", false);

        ThinkProcessDocument arthur = thinkProcessService.create(
                TENANT,
                TEST_PROJECT,
                session.getSessionId(),
                "chat",
                ArthurEngine.NAME,
                ArthurEngine.VERSION,
                "Shooty E2E Arthur chat",
                "Arthur process for the yield-gate part of the Shooty guard E2E.",
                /*parentProcessId*/ null,
                engineParams,
                /*recipeName*/ RECIPE_NAME,
                /*promptOverride*/ null,
                /*promptOverrideAppend*/ null,
                /*promptMode*/ null,
                /*dataRelayCorrectionOverride*/ null,
                /*allowedToolsOverride*/ null,
                /*connectionProfile*/ null,
                /*defaultActiveSkills*/ List.of(),
                /*allowedSkillsOverride*/ null);
        arthurProcessId = arthur.getId();
        thinkEngineService.start(arthur);

        // A conversational reply: scripted free text (Arthur wraps it as
        // ANSWER after its correction round-trips, fed by the default
        // reply) parks the process awaiting the user — the yield gate
        // must keep the stop guard out of it.
        ScriptedAiProvider.enqueueReply(MODEL_KEY, ARTHUR_CHAT_REPLY);
        sendUserTurn(arthurProcessId, "hi arthur, just chatting — no work");

        boolean replied =
                pollUntil(Duration.ofSeconds(60), () -> assistantReplyExists(arthurProcessId, ARTHUR_CHAT_REPLY));
        assertThat(replied)
                .as("the scripted conversational reply must persist within 60s")
                .isTrue();

        // The gate: a chat reply parks awaiting-user-input, so the stop
        // guard never judged this turn — no round, no injection.
        assertThat(thinkProcessService.findById(arthurProcessId).orElseThrow().getGuardRounds())
                .as("a conversational reply must not fire the yield guard (gate)")
                .isZero();
        assertThat(guardInjectionExists(arthurProcessId))
                .as("no [completion-guard] turn may exist for a parked chat reply")
                .isFalse();
    }

    @Test
    @Order(5)
    void arthurWaitYield_firesYieldGuard_andFollowUpTurnRuns() throws Exception {
        // FIFO: the WAIT action call is consumed by this turn's model call;
        // the follow-up text is already queued for the guard-injected turn
        // (which the guard schedules before this method regains control).
        ScriptedAiProvider.enqueueAction(
                MODEL_KEY,
                "arthur_action",
                "{\"type\":\"WAIT\",\"reason\":\"the build is running in the background\"," + "\"message\":\""
                        + ARTHUR_WAIT_MSG + "\"}");
        ScriptedAiProvider.enqueueReply(MODEL_KEY, ARTHUR_FOLLOW_UP);
        sendUserTurn(arthurProcessId, "kick off the build in the background");

        // The WAIT action emits its message and parks the process IDLE —
        // the non-awaiting yield where the completion guard belongs.
        boolean waitPersisted =
                pollUntil(Duration.ofSeconds(60), () -> assistantReplyExists(arthurProcessId, ARTHUR_WAIT_MSG));
        assertThat(waitPersisted)
                .as("the WAIT action message must persist within 60s")
                .isTrue();

        // The guard fired on Arthur's yield: follow-up injected, follow-up
        // turn ran, round counted.
        boolean followUp =
                pollUntil(Duration.ofSeconds(60), () -> assistantReplyExists(arthurProcessId, ARTHUR_FOLLOW_UP));
        assertThat(followUp)
                .as(
                        "the guard-injected follow-up turn must produce the " + "scripted reply '%s' within 60s",
                        ARTHUR_FOLLOW_UP)
                .isTrue();
        assertThat(guardInjectionExists(arthurProcessId))
                .as("continueWith must have injected a [completion-guard] turn")
                .isTrue();
        assertThat(thinkProcessService.findById(arthurProcessId).orElseThrow().getGuardRounds())
                .as("the yield guard must have counted exactly one round")
                .isEqualTo(1);
        // START anchors work on Arthur too — and the counter proves the
        // injected turn did not re-run them: loopValues is wiped per
        // GENUINE user turn, so the WAIT turn reset it to 1; the guard-
        // injected follow-up (not genuine, no wipe) must leave it at 1 —
        // a re-fire would read 2.
        assertThat(scratchInt(arthurProcessId, "startRuns"))
                .as("the guard-injected follow-up must not re-run Arthur's start guard")
                .isEqualTo(1);
    }

    // ──────────────────────────────────────────────────────────────────
    //  Helpers
    // ──────────────────────────────────────────────────────────────────

    /** Appends a genuine user chat input and schedules the lane turn —
     *  the same inbound channel the WS chat path feeds. */
    private void sendUserTurn(String processId, String text) {
        thinkProcessService.appendPending(
                processId,
                SteerMessageCodec.toDocument(new SteerMessage.UserChatInput(Instant.now(), null, USERNAME, text)));
        eventEmitter.scheduleTurn(processId);
    }

    /** Whether an ASSISTANT message carrying {@code marker} has been
     * persisted for the chat process (existence, not "latest" — both
     * turn replies can share a createdAt second, which makes
     * latest-only sorting ambiguous). */
    private boolean assistantReplyExists(String processId, String marker) {
        Document reply = mongo.getCollection("chat_messages")
                .find(Filters.and(
                        Filters.eq("thinkProcessId", processId),
                        Filters.eq("role", "ASSISTANT"),
                        Filters.regex("content", java.util.regex.Pattern.quote(marker))))
                .first();
        return reply != null;
    }

    /** A loop-scratch value written by a guard script, as int (JS numbers
     *  are stored as Double). */
    private int scratchInt(String processId, String key) {
        ThinkProcessDocument fresh = thinkProcessService.findById(processId).orElseThrow();
        Object v = shootyGuardService.loopScratchView(fresh).get(key);
        return v instanceof Number n ? n.intValue() : -1;
    }

    /** Whether the process has a [completion-guard] injected USER turn. */
    private boolean guardInjectionExists(String processId) {
        return mongo.getCollection("chat_messages")
                        .find(Filters.and(
                                Filters.eq("thinkProcessId", processId),
                                Filters.eq("role", "USER"),
                                Filters.regex("content", "\\[completion-guard\\]")))
                        .first()
                != null;
    }

    /** Creates a project document over REST — the same permission-checked
     *  path every author uses (copied from RecipeCustomizationTest). */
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
