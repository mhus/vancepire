package de.mhus.vance.aitest;

import static org.assertj.core.api.Assertions.assertThat;

import com.mongodb.client.model.Filters;
import com.mongodb.client.model.Sorts;
import de.mhus.vance.api.question.QuestionAnswerDto;
import de.mhus.vance.api.question.QuestionOutcome;
import de.mhus.vance.api.question.QuestionSetAnswerDto;
import de.mhus.vance.brain.VanceBrainApplication;
import de.mhus.vance.brain.enginemessage.EngineMessageRouter;
import de.mhus.vance.brain.recipe.AppliedRecipe;
import de.mhus.vance.brain.recipe.RecipeResolver;
import de.mhus.vance.brain.thinkengine.ThinkEngine;
import de.mhus.vance.brain.thinkengine.ThinkEngineService;
import de.mhus.vance.brain.wonko.WonkoEngine;
import de.mhus.vance.shared.document.DocumentService;
import de.mhus.vance.shared.permission.WriteActor;
import de.mhus.vance.shared.session.SessionService;
import de.mhus.vance.shared.thinkprocess.PendingMessageDocument;
import de.mhus.vance.shared.thinkprocess.PendingMessageType;
import de.mhus.vance.shared.thinkprocess.ThinkProcessDocument;
import de.mhus.vance.shared.thinkprocess.ThinkProcessService;
import de.mhus.vance.shared.user.UserService;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.function.Supplier;
import org.bson.Document;
import org.bson.types.ObjectId;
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
 * End-to-end run of the Wonko review loop with a real model
 * (planning/archive/wonko-engine.md): a spec with planted contradictions and gaps
 * is reviewed; the test answers the first question set with typed answers,
 * the second one in free text asking to stop, and then starts a second run
 * on the same subject to check that the register in project memory carries
 * over.
 *
 * <p>What is asserted is what the engine guarantees in code — the model's
 * wording is free:
 * <ol>
 *   <li>Round 1 parks with a question set (1..budget questions, unique
 *       keys) in the chat meta, and the planted retry contradiction is
 *       found.</li>
 *   <li>Typed answers land in the register: the answered topic is
 *       ANSWERED, the ones marked "good as it is" are SETTLED.</li>
 *   <li>No later question touches a settled topic or one of its
 *       sub-topics — within the run and in the next run.</li>
 *   <li>A free-text "stop" is understood (interpret recipe) and ends the
 *       run with the Markdown report; the chat process stays IDLE.</li>
 * </ol>
 *
 * <p>LLM-tagged: real model calls. Runs only via {@code scripts/qa.sh WonkoReviewLlmTest}
 * or {@code scripts/qa.sh all}.
 */
@SpringBootTest(classes = VanceBrainApplication.class, webEnvironment = SpringBootTest.WebEnvironment.DEFINED_PORT)
@ActiveProfiles("aitest")
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@Tag("llm")
class WonkoReviewLlmTest {

    private static final String TENANT = "acme";
    private static final String PROJECT = "instant-hole";
    private static final String USERNAME = "wile.coyote";
    private static final String SUBJECT = "specs/payment-flow.md";
    private static final Duration STEP_TIMEOUT = Duration.ofSeconds(300);

    /** Planted: retry count 3 vs. 5, float money, "quickly", undefined currency scope. */
    private static final String SPEC = """
            # Payment Flow

            ## Charging
            The shop charges the customer's card through the payment gateway.
            Amounts are stored as floating point euros.

            ## Retries
            A failed charge is retried 3 times with exponential backoff.

            ## Timeouts
            The gateway call times out after 30 seconds. After a timeout the
            charge is retried up to 5 times before the order is cancelled.

            ## Currencies
            All currencies are supported.

            ## Notifications
            The customer is notified quickly when a charge finally fails.
            """;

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
    private EngineMessageRouter engineMessageRouter;

    @Autowired
    private MongoTemplate mongo;

    @DynamicPropertySource
    static void mongoProperties(DynamicPropertyRegistry registry) {
        AbstractAiTest.wipeAiTestArtifacts();
        MongoFixture.start();
        registry.add("spring.mongodb.uri", MongoFixture::uri);
        registry.add("spring.mongodb.database", () -> MongoFixture.DATABASE);
    }

    @BeforeAll
    void setUp() {
        documentService.createText(TENANT, PROJECT, SUBJECT, "Payment flow", null, SPEC, null, WriteActor.SYSTEM);
    }

    @Test
    void reviewLoop_asksIncorporatesStops_andRemembersAcrossRuns() throws Exception {
        var user = userService.findByTenantAndName(TENANT, USERNAME).orElseThrow();
        var session = sessionService.create(TENANT, user.getId(), PROJECT, "wonko-e2e", "default", "ai-test", null);
        String wonkoId = spawnWonko(session.getSessionId()).getId();

        // ── Round 1: a question set is parked in the chat meta.
        Map<String, Object> set1 = awaitPendingSet(wonkoId, 1);
        List<Map<String, Object>> questions1 = questions(set1);
        assertThat(questions1).as("round 1 questions").isNotEmpty().hasSizeLessThanOrEqualTo(3);
        assertThat(questions1.stream().map(q -> q.get("key")).distinct().count())
                .as("question keys are unique")
                .isEqualTo(questions1.size());
        Document chatQuestion = mongo.getCollection("chat_messages")
                .find(Filters.and(Filters.eq("thinkProcessId", wonkoId), Filters.regex("content", "```questions\\n")))
                .first();
        assertThat(chatQuestion)
                .as("the question set travels as a questions fence in the chat message")
                .isNotNull();

        List<Map<String, Object>> register1 = registerTopics();
        assertThat(register1)
                .as("the planted retry contradiction (3 vs. 5) must be found; register=%s", register1)
                .anyMatch(t -> mentionsRetry(t));

        // ── Answer round 1 typed: the retry question gets an answer, all
        //    others are "good as it is".
        String retryKey = questions1.stream()
                .filter(WonkoReviewLlmTest::mentionsRetry)
                .map(q -> (String) q.get("key"))
                .findFirst()
                .orElse(null);
        List<QuestionAnswerDto> answers = new ArrayList<>();
        List<String> settledKeys = new ArrayList<>();
        for (Map<String, Object> q : questions1) {
            String key = (String) q.get("key");
            if (key.equals(retryKey)) {
                answers.add(QuestionAnswerDto.builder()
                        .key(key)
                        .outcome(QuestionOutcome.ANSWERED)
                        .value("3 retries in every case; the 5 in the timeout section is outdated.")
                        .build());
            } else {
                answers.add(QuestionAnswerDto.builder()
                        .key(key)
                        .outcome(QuestionOutcome.SETTLED)
                        .build());
                settledKeys.add(key);
            }
        }
        sendUser(
                wonkoId,
                "Answers to round 1",
                QuestionSetAnswerDto.builder()
                        .setId((String) set1.get("id"))
                        .answers(answers)
                        .build());

        // ── Round 2 (or an early finish): the typed answers are in the register.
        boolean finishedEarly = awaitRoundOrFinish(wonkoId, 2);
        Map<String, Map<String, Object>> topics = byKey(registerTopics());
        if (retryKey != null) {
            // The status may already have moved on — an answered topic may be
            // asked once more on a new contradiction (§4.1). What must hold is
            // that the answer is recorded on the topic.
            assertThat(topics.get(retryKey))
                    .as("answered retry topic")
                    .containsEntry("answer", "3 retries in every case; the 5 in the timeout section is outdated.")
                    .containsEntry("answeredRound", 1);
        }
        for (String key : settledKeys) {
            assertThat(topics.get(key)).as("topic %s marked good as it is", key).containsEntry("status", "SETTLED");
        }

        if (!finishedEarly) {
            Map<String, Object> set2 = pendingSet(wonkoId);
            assertNoSettledKeys(questions(set2), settledKeys, "round 2");

            // ── Free text answer that ends the review — goes through the
            //    interpret recipe.
            sendUser(wonkoId, "Thanks, that's enough for now — please stop the review here.", null);
            boolean stopped = pollUntil(
                    STEP_TIMEOUT, () -> Boolean.TRUE.equals(state(wonkoId).get("finished")));
            assertThat(stopped)
                    .as("the free-text stop must end the run; state=%s", state(wonkoId))
                    .isTrue();
        }

        Map<String, Object> finalState = state(wonkoId);
        assertThat(String.valueOf(finalState.get("finalReport")))
                .as("final report")
                .contains("# Review: " + SUBJECT, "## Mandate");
        assertThat(processRow(wonkoId).getString("status"))
                .as("a chat review stays open after the report")
                .isEqualTo("IDLE");

        // ── Second run on the same subject: the register carries over and
        //    settled topics stay closed.
        String secondId = spawnWonko(session.getSessionId()).getId();
        boolean secondReady = pollUntil(STEP_TIMEOUT, () -> {
            Map<String, Object> s = state(secondId);
            return s.get("pendingSet") != null || Boolean.TRUE.equals(s.get("finished"));
        });
        assertThat(secondReady)
                .as("second run asks or finishes; state=%s", state(secondId))
                .isTrue();
        if (state(secondId).get("pendingSet") != null) {
            assertNoSettledKeys(questions(pendingSet(secondId)), settledKeys, "second run");
        }
        Document register = currentRegister();
        assertThat(register.getInteger("rounds"))
                .as("rounds accumulate over runs on the same subject")
                .isGreaterThanOrEqualTo(2);
        long chain = mongo.getCollection("memories")
                .countDocuments(
                        Filters.and(Filters.eq("kind", "REVIEW"), Filters.eq("metadata.subjectKey", subjectKey())));
        assertThat(chain).as("every save supersedes — the chain is the history").isGreaterThanOrEqualTo(3);
    }

    // ──────────────────── Helpers ────────────────────

    private ThinkProcessDocument spawnWonko(String sessionId) {
        Map<String, Object> callerParams = new LinkedHashMap<>();
        callerParams.put("subject", List.of(SUBJECT));
        callerParams.put("mandate", Map.of("default", "confirm", "categories", Map.of("wording", "decide")));
        AppliedRecipe applied = recipeResolver.applyDefaulting(TENANT, PROJECT, "wonko", null, callerParams);
        ThinkEngine engine = thinkEngineService.resolve(applied.engine()).orElseThrow();
        ThinkProcessDocument wonko = thinkProcessService.create(
                TENANT,
                PROJECT,
                sessionId,
                "wonko-e2e-" + System.nanoTime(),
                engine.name(),
                engine.version(),
                "Wonko E2E: payment flow review",
                "Review the payment flow spec before implementation starts.",
                null,
                applied.params(),
                applied.name(),
                applied.promptOverride(),
                applied.promptMode(),
                applied.effectiveAllowedTools());
        thinkEngineService.start(wonko);
        return wonko;
    }

    private void sendUser(String processId, String content, QuestionSetAnswerDto answers) {
        engineMessageRouter.dispatch(
                null,
                processId,
                PendingMessageDocument.builder()
                        .type(PendingMessageType.USER_CHAT_INPUT)
                        .at(Instant.now())
                        .fromUser(USERNAME)
                        .content(content)
                        .questionAnswers(answers)
                        .build());
    }

    private Map<String, Object> awaitPendingSet(String processId, int round) throws InterruptedException {
        boolean ready = pollUntil(STEP_TIMEOUT, () -> {
            Map<String, Object> set = pendingSetOrNull(processId);
            return set != null && ((Number) set.get("round")).intValue() >= round;
        });
        assertThat(ready)
                .as("round %s question set; state=%s", round, state(processId))
                .isTrue();
        return pendingSet(processId);
    }

    /** @return {@code true} when the run finished instead of asking round {@code round} */
    private boolean awaitRoundOrFinish(String processId, int round) throws InterruptedException {
        boolean ready = pollUntil(STEP_TIMEOUT, () -> {
            Map<String, Object> s = state(processId);
            Map<String, Object> set = pendingSetOrNull(processId);
            return Boolean.TRUE.equals(s.get("finished"))
                    || (set != null && ((Number) set.get("round")).intValue() >= round);
        });
        assertThat(ready)
                .as("round %s or finish; state=%s", round, state(processId))
                .isTrue();
        return Boolean.TRUE.equals(state(processId).get("finished"));
    }

    private static void assertNoSettledKeys(List<Map<String, Object>> questions, List<String> settled, String where) {
        for (Map<String, Object> q : questions) {
            String key = (String) q.get("key");
            for (String s : settled) {
                assertThat(key.equals(s) || key.startsWith(s + "/"))
                        .as("%s must not ask settled topic %s again (asked %s)", where, s, key)
                        .isFalse();
            }
        }
    }

    private static boolean mentionsRetry(Map<String, Object> entry) {
        String text = (entry.get("key") + " " + entry.get("title") + " " + entry.get("text") + " "
                        + entry.get("question"))
                .toLowerCase(Locale.ROOT);
        return text.contains("retr");
    }

    private Document processRow(String processId) {
        Document row = mongo.getCollection("think_processes")
                .find(Filters.eq("_id", new ObjectId(processId)))
                .first();
        assertThat(row).as("process row %s", processId).isNotNull();
        return row;
    }

    @SuppressWarnings("unchecked")
    private Map<String, Object> state(String processId) {
        Document engineParams = processRow(processId).get("engineParams", Document.class);
        Object raw = engineParams == null ? null : engineParams.get(WonkoEngine.STATE_KEY);
        return raw instanceof Map<?, ?> m ? (Map<String, Object>) m : Map.of();
    }

    @SuppressWarnings("unchecked")
    private Map<String, Object> pendingSetOrNull(String processId) {
        Object raw = state(processId).get("pendingSet");
        return raw instanceof Map<?, ?> m ? (Map<String, Object>) m : null;
    }

    private Map<String, Object> pendingSet(String processId) {
        Map<String, Object> set = pendingSetOrNull(processId);
        assertThat(set).as("pending question set of %s", processId).isNotNull();
        return set;
    }

    @SuppressWarnings("unchecked")
    private static List<Map<String, Object>> questions(Map<String, Object> set) {
        return (List<Map<String, Object>>) set.get("questions");
    }

    private static String subjectKey() {
        return "documents:" + SUBJECT;
    }

    private Document currentRegister() {
        Document entry = mongo.getCollection("memories")
                .find(Filters.and(
                        Filters.eq("kind", "REVIEW"),
                        Filters.eq("projectId", PROJECT),
                        Filters.eq("metadata.subjectKey", subjectKey()),
                        Filters.eq("supersededAt", null)))
                .sort(Sorts.descending("createdAt"))
                .first();
        assertThat(entry).as("current review register in project memory").isNotNull();
        return Document.parse(entry.getString("content"));
    }

    @SuppressWarnings("unchecked")
    private List<Map<String, Object>> registerTopics() {
        return (List<Map<String, Object>>) (Object) currentRegister().getList("topics", Document.class);
    }

    private static Map<String, Map<String, Object>> byKey(List<Map<String, Object>> topics) {
        Map<String, Map<String, Object>> out = new LinkedHashMap<>();
        for (Map<String, Object> t : topics) {
            out.put((String) t.get("key"), t);
        }
        return out;
    }

    private static boolean pollUntil(Duration timeout, Supplier<Boolean> check) throws InterruptedException {
        Instant deadline = Instant.now().plus(timeout);
        while (Instant.now().isBefore(deadline)) {
            if (Boolean.TRUE.equals(check.get())) {
                return true;
            }
            Thread.sleep(3000);
        }
        return Boolean.TRUE.equals(check.get());
    }
}
