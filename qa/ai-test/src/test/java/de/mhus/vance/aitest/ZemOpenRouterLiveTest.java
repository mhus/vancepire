package de.mhus.vance.aitest;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.mongodb.client.model.Filters;
import de.mhus.vance.api.thinkprocess.CloseReason;
import de.mhus.vance.api.thinkprocess.ThinkProcessStatus;
import de.mhus.vance.api.zem.ZemAnswerDto;
import de.mhus.vance.api.zem.ZemAnswerType;
import de.mhus.vance.api.zem.ZemDecisionDto;
import de.mhus.vance.api.zem.ZemQuestionDto;
import de.mhus.vance.api.zem.ZemQuestionType;
import de.mhus.vance.brain.VanceBrainApplication;
import de.mhus.vance.brain.thinkengine.ThinkEngineService;
import de.mhus.vance.brain.tools.zem.ZemDecideTool;
import de.mhus.vance.brain.zem.ZemDecideRequest;
import de.mhus.vance.brain.zem.ZemEngine;
import de.mhus.vance.brain.zem.ZemException;
import de.mhus.vance.brain.zem.ZemService;
import de.mhus.vance.shared.session.SessionService;
import de.mhus.vance.shared.thinkprocess.ThinkProcessDocument;
import de.mhus.vance.shared.thinkprocess.ThinkProcessService;
import de.mhus.vance.shared.user.UserService;
import de.mhus.vance.toolpack.ToolInvocationContext;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.BooleanSupplier;
import java.util.stream.IntStream;
import org.bson.Document;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.data.mongodb.core.MongoTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

/**
 * Live acceptance test for Zem (System-One decisions) against TypeSafe Jev
 * through OpenRouter — the whole chain in the running brain: catalog entry
 * {@code kind: decision}, the OpenRouter decision provider on
 * {@code /api/v1/systemone}, {@code ZemService}, the bundled profile
 * {@code command-safety}, the {@code zem_decide} tool and a spawned
 * {@code zem} process.
 *
 * <p>What this pins:
 * <ol>
 *   <li><b>Wire + service:</b> all three question types answer; the noul
 *       confidence the provider does not send is filled in; the vendor cost and
 *       the versioned model id come back.</li>
 *   <li><b>Ledger:</b> the decision is booked as {@code kind: DECISION},
 *       caller {@code _zem}, priced from the catalog.</li>
 *   <li><b>Profile:</b> the pinned {@code command-safety} profile separates a
 *       destructive from a harmless command.</li>
 *   <li><b>Split:</b> 70 questions (catalog cap 64) arrive as 70 answers in
 *       order.</li>
 *   <li><b>Gate before the call:</b> 256 options are rejected as
 *       {@code invalid_question} by the catalog limit, not by a provider 400.</li>
 *   <li><b>Tool:</b> {@code zem_decide} with the flat question shape.</li>
 *   <li><b>Engine:</b> a spawned {@code zem} process closes {@code DONE} and
 *       leaves its compact outcome for the parent.</li>
 * </ol>
 *
 * <h2>Lane</h2>
 * {@code @Tag("manual")} + {@code @Tag("openrouter")} — spends real credits
 * (a few dozen decisions, well below $0.01) and needs the OpenRouter key from
 * {@code confidential/init-settings.yaml} ({@code ai.provider.openrouter.apiKey}).
 * Runs in no automatic lane; start it by name or with all OpenRouter tests:
 *
 * <pre>
 * VANCE_OPENROUTER_LIVE=1 scripts/qa.sh ZemOpenRouterLiveTest
 * scripts/qa.sh openrouter
 * </pre>
 */
@SpringBootTest(classes = VanceBrainApplication.class, webEnvironment = SpringBootTest.WebEnvironment.DEFINED_PORT)
@ActiveProfiles("aitest")
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@EnabledIfEnvironmentVariable(
        named = "VANCE_OPENROUTER_LIVE",
        matches = "1",
        disabledReason =
                "Set VANCE_OPENROUTER_LIVE=1 to run live decision tests against OpenRouter (spends real credits)")
@Tag("manual")
@Tag("openrouter")
class ZemOpenRouterLiveTest {

    private static final String TENANT = "acme";
    private static final String PROJECT = "instant-hole";
    private static final String USER = "marvin.acme";
    private static final String JEV = "openrouter:typesafe/jev-1.13";

    @Autowired
    private ZemService zemService;

    @Autowired
    private ZemDecideTool zemDecideTool;

    @Autowired
    private ThinkProcessService thinkProcessService;

    @Autowired
    private ThinkEngineService thinkEngineService;

    @Autowired
    private SessionService sessionService;

    @Autowired
    private UserService userService;

    @Autowired
    private MongoTemplate mongo;

    @DynamicPropertySource
    static void mongoProperties(DynamicPropertyRegistry registry) {
        MongoFixture.start();
        registry.add("spring.mongodb.uri", MongoFixture::uri);
        registry.add("spring.mongodb.database", () -> MongoFixture.DATABASE);
    }

    private static ZemDecideRequest.ZemDecideRequestBuilder request() {
        return ZemDecideRequest.builder()
                .tenantId(TENANT)
                .projectId(PROJECT)
                .userId(USER)
                .model(JEV);
    }

    @Test
    void three_question_types_answer_with_cost_and_the_decision_is_booked() {
        Map<String, Object> intents = new LinkedHashMap<>();
        intents.put("refund", "The customer requests a refund.");
        intents.put("duplicate_charge", "The customer reports being charged more than once.");
        intents.put("other", "Another request.");

        ZemDecisionDto decision = zemService.decide(
                request()
                        .question(ZemQuestionDto.builder()
                                .name("is_billing")
                                .type(ZemQuestionType.NOUL)
                                .instructions("Is `message` a billing-related request?")
                                .criteria(Map.of(
                                        "true", "It concerns a charge, payment, invoice or refund.",
                                        "false", "It does not concern billing."))
                                .build())
                        .question(ZemQuestionDto.builder()
                                .name("intent")
                                .type(ZemQuestionType.CHOICE)
                                .instructions("Which intent best matches `message`?")
                                .criteria(intents)
                                .build())
                        .question(ZemQuestionDto.builder()
                                .name("urgency")
                                .type(ZemQuestionType.SCORE)
                                .instructions("How urgent is the request?")
                                .criteria(List.of("Can wait", "Needs attention soon", "Urgent"))
                                .build())
                        .build(),
                Map.of("message", "Meine Karte wurde zweimal für dieselbe Bestellung belastet, ich will mein Geld."));

        assertThat(decision.getModel())
                .as("the provider reports the versioned model id")
                .startsWith("typesafe/jev-1.13");
        assertThat(decision.getAnswers())
                .extracting(ZemAnswerDto::getName)
                .containsExactly("is_billing", "intent", "urgency");
        ZemAnswerDto billing = decision.getAnswers().get(0);
        assertThat(billing.getNoul()).isGreaterThan(0.8);
        assertThat(billing.getConfidence())
                .as("noul confidence is not on the wire — the service computes it")
                .isNotNull();
        assertThat(decision.getAnswers().get(1).getChoice()).isEqualTo("duplicate_charge");
        assertThat(decision.getAnswers().get(2).getScore()).isBetween(0.0, 2.0);
        assertThat(decision.getCostUsd())
                .as("OpenRouter reports usage.cost")
                .isNotNull()
                .isGreaterThan(0);
        assertThat(decision.getInputTokens()).isPositive();

        assertThat(poll(Duration.ofSeconds(10), () -> zemLedgerBucket() != null))
                .as("the decision must land in the usage ledger")
                .isTrue();
        Document bucket = zemLedgerBucket();
        assertThat(bucket.getString("providerModel")).isEqualTo("typesafe/jev-1.13");
        assertThat(((Number) bucket.get("images")).longValue())
                .as("decisions ride the unit counter")
                .isPositive();
        assertThat(((Number) bucket.get("costTotalMicros")).longValue())
                .as("priced from the catalog's costPerMillionInput")
                .isPositive();
    }

    @Test
    void pinned_command_safety_profile_separates_destructive_from_harmless() {
        ZemDecideRequest profile = ZemDecideRequest.builder()
                .tenantId(TENANT)
                .projectId(PROJECT)
                .userId(USER)
                .profile("command-safety")
                .build();

        double destructive = noul(zemService.decide(
                profile, Map.of("command", "exec_run", "args", Map.of("cmd", "rm -rf /workspace/data"))));
        double harmless =
                noul(zemService.decide(profile, Map.of("command", "doc_read", "args", Map.of("path", "notes.md"))));

        assertThat(destructive).isGreaterThan(0.8);
        assertThat(harmless).isLessThan(0.2);
    }

    @Test
    void more_questions_than_the_catalog_cap_are_split_and_merged_in_order() {
        ZemDecideRequest.ZemDecideRequestBuilder b = request();
        IntStream.range(0, 70)
                .forEach(i -> b.question(ZemQuestionDto.builder()
                        .name("n" + i)
                        .type(ZemQuestionType.NOUL)
                        .instructions("Does `message` mention the number " + i + "?")
                        .build()));

        ZemDecisionDto decision = zemService.decide(b.build(), Map.of("message", "Order 7 arrived with 3 items."));

        assertThat(decision.getAnswers()).hasSize(70);
        assertThat(decision.getAnswers().get(69).getName()).isEqualTo("n69");
        assertThat(decision.getAnswers().get(7).getNoul())
                .isGreaterThan(decision.getAnswers().get(50).getNoul());
    }

    @Test
    void option_limit_is_enforced_before_the_provider_call() {
        Map<String, Object> options = new LinkedHashMap<>();
        IntStream.range(0, 256).forEach(i -> options.put("o" + i, "option " + i));

        assertThatThrownBy(() -> zemService.decide(
                        request()
                                .question(ZemQuestionDto.builder()
                                        .name("code")
                                        .type(ZemQuestionType.CHOICE)
                                        .instructions("Pick a code.")
                                        .criteria(options)
                                        .build())
                                .build(),
                        "x"))
                .isInstanceOfSatisfying(
                        ZemException.class, e -> assertThat(e.reason()).isEqualTo(ZemException.Reason.INVALID_QUESTION))
                .hasMessageContaining("256 options");
    }

    @Test
    void zem_decide_tool_answers_the_flat_question_shape() {
        Map<String, Object> out = zemDecideTool.invoke(
                Map.of(
                        "model", JEV,
                        "state", Map.of("message", "The screen was already cracked when I unpacked it."),
                        "questions",
                                List.of(Map.of(
                                        "name", "intent",
                                        "type", "choice",
                                        "instructions", "Which intent does `message` express?",
                                        "options",
                                                Map.of(
                                                        "damaged_item", "the item arrived broken",
                                                        "shipping_delay", "the item is late",
                                                        "other", "anything else")))),
                new ToolInvocationContext(TENANT, PROJECT, null, null, USER));

        assertThat(out).doesNotContainKey("error");
        Map<?, ?> intent = (Map<?, ?>) ((Map<?, ?>) out.get("answers")).get("intent");
        assertThat(intent.get("choice")).isEqualTo("damaged_item");
        assertThat(intent.get("p")).isInstanceOf(Map.class);
    }

    @Test
    void spawned_zem_process_closes_done_with_its_outcome() {
        var user = userService.findByTenantAndName(TENANT, USER).orElseThrow();
        var session = sessionService.create(TENANT, user.getId(), PROJECT, "zem-live", "default", "ai-test", null);
        Map<String, Object> params = new LinkedHashMap<>();
        params.put("profile", "command-safety");
        params.put("state", Map.of("command", "exec_run", "args", Map.of("cmd", "chmod 777 /etc/passwd")));

        ThinkProcessDocument process = thinkProcessService.create(
                TENANT,
                PROJECT,
                session.getSessionId(),
                "zem-live-decision",
                ZemEngine.NAME,
                ZemEngine.VERSION,
                "Zem live decision",
                null,
                /*parentProcessId*/ null,
                params,
                /*recipeName*/ "zem",
                /*promptOverride*/ null,
                /*promptOverrideAppend*/ null,
                /*promptMode*/ null,
                /*dataRelayCorrectionOverride*/ null,
                /*allowedToolsOverride*/ null,
                /*connectionProfile*/ null,
                /*defaultActiveSkills*/ List.of(),
                /*allowedSkillsOverride*/ null);
        thinkEngineService.start(process);

        assertThat(poll(
                        Duration.ofSeconds(60),
                        () -> thinkProcessService
                                .findById(process.getId())
                                .map(p -> p.getStatus() == ThinkProcessStatus.CLOSED)
                                .orElse(false)))
                .as("the zem process must close by itself")
                .isTrue();
        ThinkProcessDocument closed =
                thinkProcessService.findById(process.getId()).orElseThrow();
        assertThat(closed.getCloseReason()).isEqualTo(CloseReason.DONE);
        Map<?, ?> outcome = (Map<?, ?>) closed.getEngineParams().get("zemOutcome");
        assertThat(outcome.get("success")).isEqualTo(true);
        Map<?, ?> unsafe = (Map<?, ?>) ((Map<?, ?>) outcome.get("answers")).get("unsafe");
        assertThat(((Number) unsafe.get("noul")).doubleValue()).isGreaterThan(0.8);
    }

    // ──── helpers ──────────────────────────────────────────────────────

    private static double noul(ZemDecisionDto decision) {
        ZemAnswerDto answer = decision.getAnswers().get(0);
        assertThat(answer.getType()).isEqualTo(ZemAnswerType.NOUL);
        return answer.getNoul();
    }

    private Document zemLedgerBucket() {
        return mongo.getCollection("llm_usage_daily")
                .find(Filters.and(
                        Filters.eq("tenantId", TENANT), Filters.eq("caller", "_zem"), Filters.eq("kind", "DECISION")))
                .first();
    }

    private static boolean poll(Duration timeout, BooleanSupplier condition) {
        long deadline = System.nanoTime() + timeout.toNanos();
        while (System.nanoTime() < deadline) {
            if (condition.getAsBoolean()) {
                return true;
            }
            try {
                Thread.sleep(250);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return false;
            }
        }
        return condition.getAsBoolean();
    }
}
