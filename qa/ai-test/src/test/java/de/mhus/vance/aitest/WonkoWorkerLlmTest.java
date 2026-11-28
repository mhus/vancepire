package de.mhus.vance.aitest;

import static org.assertj.core.api.Assertions.assertThat;

import com.mongodb.client.model.Filters;
import de.mhus.vance.api.chat.ChatRole;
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
import java.util.Arrays;
import java.util.Date;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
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
import org.springframework.data.mongodb.core.MongoTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

/**
 * End-to-end run of Wonko's work path with a real model
 * (specification/public/wonko-engine.md §7): after the review, the user hands
 * Wonko a task that needs tools and tells the worker to ask first. The
 * worker's question comes back as a reply; the user's short answer must
 * reach that worker unchanged — not the route judge's review path, and not a
 * second worker.
 *
 * <p>What is asserted is what the engine guarantees in code:
 * <ol>
 *   <li>The task starts exactly one worker; its reply marks it waiting and is
 *       kept as {@code workerLastReply}.</li>
 *   <li>The answer lands verbatim in the worker's inbox (chat), sent by
 *       Wonko, and no second worker is started for it.</li>
 *   <li>The worker carries the answer into the subject.</li>
 * </ol>
 *
 * <p>LLM-tagged: real model calls. Runs only via {@code scripts/qa.sh WonkoWorkerLlmTest}
 * or {@code scripts/qa.sh all}.
 */
@SpringBootTest(classes = VanceBrainApplication.class, webEnvironment = SpringBootTest.WebEnvironment.DEFINED_PORT)
@ActiveProfiles("aitest")
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@Tag("llm")
class WonkoWorkerLlmTest {

    private static final String TENANT = "acme";
    private static final String PROJECT = "instant-hole";
    private static final String USERNAME = "wile.coyote";
    private static final String SUBJECT = "specs/order-flow.md";
    private static final Duration STEP_TIMEOUT = Duration.ofSeconds(300);
    private static final String ANSWER = "Store credit.";

    private static final String SPEC = """
            # Order Flow

            ## Checkout
            The customer pays the full order amount at checkout.

            ## Shipping
            Orders ship within two working days.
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
        documentService.createText(TENANT, PROJECT, SUBJECT, "Order flow", null, SPEC, null, WriteActor.SYSTEM);
    }

    @Test
    void workerQuestion_answerReachesTheWorkerUnchanged() throws Exception {
        var user = userService.findByTenantAndName(TENANT, USERNAME).orElseThrow();
        var session =
                sessionService.create(TENANT, user.getId(), PROJECT, "wonko-worker-e2e", "default", "ai-test", null);
        String wonkoId = spawnWonko(session.getSessionId()).getId();

        // ── Get the review out of the way: stop it at its first question set.
        boolean asked = pollUntil(STEP_TIMEOUT, () -> {
            Map<String, Object> s = state(wonkoId);
            return s.get("pendingSet") != null || Boolean.TRUE.equals(s.get("finished"));
        });
        assertThat(asked)
                .as("review asks or finishes; state=%s", state(wonkoId))
                .isTrue();
        if (!Boolean.TRUE.equals(state(wonkoId).get("finished"))) {
            sendUser(wonkoId, "Thanks, that's enough — please stop the review here.");
            boolean stopped = pollUntil(
                    STEP_TIMEOUT, () -> Boolean.TRUE.equals(state(wonkoId).get("finished")));
            assertThat(stopped)
                    .as("the stop ends the review; state=%s", state(wonkoId))
                    .isTrue();
        }

        // ── A task for a worker that must ask before it writes.
        sendUser(
                wonkoId,
                "Work this into the document: write a new section '## Refunds' into " + SUBJECT + "."
                        + " I have not decided yet whether refunds go back to the card or are paid out as store"
                        + " credit — whoever writes the section has to ask me that first and must not write it"
                        + " before I answered.");
        boolean waiting = pollUntil(STEP_TIMEOUT, () -> {
            Map<String, Object> s = state(wonkoId);
            return s.get("workerId") != null && Boolean.TRUE.equals(s.get("workerWaiting"));
        });
        assertThat(waiting)
                .as("a worker starts and its question marks it waiting; state=%s", state(wonkoId))
                .isTrue();
        Map<String, Object> afterQuestion = state(wonkoId);
        String workerId = (String) afterQuestion.get("workerId");
        String workerName = (String) afterQuestion.get("workerName");
        assertThat(String.valueOf(afterQuestion.get("workerLastReply")))
                .as("the worker's question is kept for the route judge")
                .isNotBlank();
        long workersBefore = wonkoWorkers(session.getSessionId());
        assertThat(workersBefore).as("one task, one worker").isEqualTo(1);
        assertThat(subjectText().toLowerCase(Locale.ROOT))
                .as("the worker asks before it writes — nothing about refunds in the subject yet")
                .doesNotContain("refund");

        // ── The short answer goes to the worker as it is.
        Instant answeredAt = Instant.now();
        sendUser(wonkoId, ANSWER);
        boolean forwarded = pollUntil(STEP_TIMEOUT, () -> workerReceived(workerId, ANSWER, answeredAt));
        assertThat(forwarded)
                .as("the answer reaches the waiting worker verbatim; state=%s", state(wonkoId))
                .isTrue();
        assertThat(wonkoWorkers(session.getSessionId()))
                .as("answering the worker starts no second worker")
                .isEqualTo(workersBefore);
        Object nameNow = state(wonkoId).get("workerName");
        assertThat(nameNow == null || workerName.equals(nameNow))
                .as("the same worker carries on (or has ended); workerName=%s", nameNow)
                .isTrue();

        // ── The worker carries the answer into the subject.
        boolean written = pollUntil(STEP_TIMEOUT, () -> refundsSection().contains("credit"));
        assertThat(written)
                .as("the refunds section with the user's choice is written; subject=%s", subjectText())
                .isTrue();
        // The other option of the question must not have been written as the
        // route. The spec mentions no card anywhere, so any "card" here comes
        // from the worker — acceptable only where it is ruled out.
        assertThat(cardAsRefundRoute(refundsSection()))
                .as("refunds are not routed back to the card; subject=%s", subjectText())
                .isEmpty();
    }

    // ──────────────────── Helpers ────────────────────

    private ThinkProcessDocument spawnWonko(String sessionId) {
        Map<String, Object> callerParams = new LinkedHashMap<>();
        callerParams.put("subject", List.of(SUBJECT));
        AppliedRecipe applied = recipeResolver.applyDefaulting(TENANT, PROJECT, "wonko", null, callerParams);
        ThinkEngine engine = thinkEngineService.resolve(applied.engine()).orElseThrow();
        ThinkProcessDocument wonko = thinkProcessService.create(
                TENANT,
                PROJECT,
                sessionId,
                "wonko-worker-e2e-" + System.nanoTime(),
                engine.name(),
                engine.version(),
                "Wonko E2E: order flow work",
                "Review the order flow spec and work on it with the user.",
                null,
                applied.params(),
                applied.name(),
                applied.promptOverride(),
                applied.promptMode(),
                applied.effectiveAllowedTools());
        thinkEngineService.start(wonko);
        return wonko;
    }

    private void sendUser(String processId, String content) {
        engineMessageRouter.dispatch(
                null,
                processId,
                PendingMessageDocument.builder()
                        .type(PendingMessageType.USER_CHAT_INPUT)
                        .at(Instant.now())
                        .fromUser(USERNAME)
                        .content(content)
                        .build());
    }

    /**
     * The worker's chat holds the message — the worker read it into its turn.
     *
     * <p>Narrow on purpose: a user-role turn, created after the answer was
     * sent, whose whole content is the answer. The worker's brief and its
     * own question both mention store credit; matching any message that
     * merely contains the words would pass without anything being
     * forwarded. The sender is not on the row — the worker engine persists
     * a forwarded turn without {@code senderUserId} — so the time window and
     * the exact content stand in for "sent by Wonko".
     */
    private boolean workerReceived(String workerId, String content, Instant sentAfter) {
        return mongo.getCollection("chat_messages")
                        .countDocuments(Filters.and(
                                Filters.eq("thinkProcessId", workerId),
                                Filters.eq("role", ChatRole.USER.name()),
                                Filters.gte("createdAt", Date.from(sentAfter)),
                                Filters.regex("content", "^\\s*" + Pattern.quote(content) + "\\s*$")))
                > 0;
    }

    /** The {@code ## Refunds} section of the subject, lower-cased; empty while there is none. */
    private String refundsSection() {
        String body = subjectText().toLowerCase(Locale.ROOT);
        Matcher m = Pattern.compile("(?m)^#+\\s*refunds?\\b.*$").matcher(body);
        if (!m.find()) return "";
        int start = m.end();
        Matcher next = Pattern.compile("(?m)^#+\\s").matcher(body);
        int end = next.find(start) ? next.start() : body.length();
        return body.substring(start, end);
    }

    /** Sentences that mention the card without ruling it out. */
    private static List<String> cardAsRefundRoute(String section) {
        return Arrays.stream(section.split("[.!?\\n]"))
                .filter(sentence -> sentence.contains("card"))
                .filter(sentence -> !NEGATION.matcher(sentence).find())
                .map(String::trim)
                .toList();
    }

    private static final Pattern NEGATION =
            Pattern.compile("\\b(not|no|never|instead of|rather than|excluding|except)\\b");

    /** Workers Wonko spawned in this session. */
    private long wonkoWorkers(String sessionId) {
        return mongo.getCollection("think_processes")
                .countDocuments(Filters.and(Filters.eq("sessionId", sessionId), Filters.regex("name", "^wonko-work-")));
    }

    private String subjectText() {
        return documentService
                .findByPath(TENANT, PROJECT, SUBJECT)
                .map(documentService::readContent)
                .orElse("");
    }

    @SuppressWarnings("unchecked")
    private Map<String, Object> state(String processId) {
        Document row = mongo.getCollection("think_processes")
                .find(Filters.eq("_id", new ObjectId(processId)))
                .first();
        assertThat(row).as("process row %s", processId).isNotNull();
        Document engineParams = row.get("engineParams", Document.class);
        Object raw = engineParams == null ? null : engineParams.get(WonkoEngine.STATE_KEY);
        return raw instanceof Map<?, ?> m ? (Map<String, Object>) m : Map.of();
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
