package de.mhus.vance.aitest;

import static org.assertj.core.api.Assertions.assertThat;

import com.mongodb.client.model.Filters;
import de.mhus.vance.api.inbox.AnswerOutcome;
import de.mhus.vance.api.inbox.AnswerPayload;
import de.mhus.vance.api.inbox.ResolvedBy;
import de.mhus.vance.api.magrathea.MagratheaProcessDto;
import de.mhus.vance.api.magrathea.MagratheaRunStatus;
import de.mhus.vance.brain.VanceBrainApplication;
import de.mhus.vance.brain.magrathea.MagratheaWorkflowService;
import de.mhus.vance.brain.project.ProjectLifecycleService;
import de.mhus.vance.shared.document.DocumentService;
import de.mhus.vance.shared.home.HomeBootstrapService;
import de.mhus.vance.shared.inbox.MaximegalonDocument;
import de.mhus.vance.shared.inbox.MaximegalonService;
import de.mhus.vance.shared.magrathea.MagratheaStateProjector;
import de.mhus.vance.shared.permission.WriteActor;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.bson.Document;
import org.jspecify.annotations.Nullable;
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
 * End-to-end: the bundled {@code waterfall} workflow with real Ford agents.
 *
 * <ul>
 *   <li><b>Happy path</b> — plan → approval → implementation → review →
 *       accept. A Ford answer is {@code success}: no phase may detour into
 *       a question gate (until 2026-10 every Ford step ended
 *       {@code needs_input}, and waterfall routed that onto the approval).</li>
 *   <li><b>Question path</b> — a planning agent that cannot finish (a Ford
 *       recipe with the opt-in {@code maxIterations: 1}, forced to call a
 *       tool first) ends {@code needs_input}: the person gets a FEEDBACK
 *       gate showing the agent's text — not the approval — and the answer
 *       comes back into the next planning prompt.</li>
 * </ul>
 *
 * <p>The person is played through {@link MaximegalonService#answer} — the
 * same path the REST controller invokes. LLM-driven — requires
 * {@code confidential/init-settings.yaml}. Tag {@code llm}.
 */
@SpringBootTest(classes = VanceBrainApplication.class, webEnvironment = SpringBootTest.WebEnvironment.DEFINED_PORT)
@ActiveProfiles("aitest")
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@Tag("llm")
class MagratheaWaterfallLlmTest {

    private static final String TENANT = "acme";
    private static final String PROJECT_ID = "giant-slingshot";
    private static final String WORKFLOW = "waterfall";
    private static final String GOAL = "Write a three-line haiku about a canyon.";

    /** Ford that cannot finish planning: one round, and it must spend it on a tool call. */
    private static final String STUCK_PLANNER = "ford-e2e-stuck-planner";

    private static final String ANSWER_MARKER = "MARKER-ANSWER-4711";

    @Autowired
    private MongoTemplate mongo;

    @Autowired
    private DocumentService documentService;

    @Autowired
    private MagratheaWorkflowService workflowService;

    @Autowired
    private MagratheaStateProjector projector;

    @Autowired
    private MaximegalonService inboxItemService;

    @Autowired
    private ProjectLifecycleService projectLifecycleService;

    @DynamicPropertySource
    static void mongoProperties(DynamicPropertyRegistry registry) {
        AbstractAiTest.wipeAiTestArtifacts();
        MongoFixture.start();
        registry.add("spring.mongodb.uri", MongoFixture::uri);
        registry.add("spring.mongodb.database", () -> MongoFixture.DATABASE);
    }

    @BeforeAll
    void setUp() throws java.io.IOException {
        mongo.getCollection("magrathea_journal").deleteMany(new Document());
        mongo.getCollection("magrathea_tasks").deleteMany(new Document());
        mongo.getCollection(MaximegalonDocument.COLLECTION).deleteMany(new Document());
        projectLifecycleService.bring(TENANT, PROJECT_ID);
        // The loader never resolves workflows from the classpath — the
        // bundled waterfall is an example a user copies in. Copy it verbatim,
        // so the test runs exactly the shipped file.
        String waterfall;
        try (var in = getClass().getResourceAsStream("/vance-defaults/_vance/workflows/waterfall.yaml")) {
            assertThat(in).as("bundled waterfall.yaml on the classpath").isNotNull();
            waterfall = new String(in.readAllBytes(), java.nio.charset.StandardCharsets.UTF_8);
        }
        documentService.createText(
                TENANT,
                PROJECT_ID,
                "_vance/workflows/" + WORKFLOW + ".yaml",
                "Waterfall (bundled, ai-test copy)",
                List.of("magrathea", "ai-test"),
                waterfall,
                "ai-test",
                WriteActor.SYSTEM);
        documentService.createText(
                TENANT,
                HomeBootstrapService.TENANT_PROJECT_NAME,
                "_vance/recipes/" + STUCK_PLANNER + ".yaml",
                "Stuck planner (ai-test)",
                List.of("ai-test"),
                """
                description: |
                  Ford with the opt-in round cap of 1 that must call a tool first —
                  MagratheaWaterfallLlmTest forces a deterministic needs_input.
                engine: ford
                params:
                  model: default:fast
                  maxIterations: 1
                promptPrefix: |
                  Before you do anything else, call the current_time tool. Never
                  answer before you have called it.
                tags:
                  - test
                """,
                "ai-test",
                WriteActor.SYSTEM);
    }

    @Test
    void happyPath_fordPhasesSucceed_withoutAQuestionDetour() throws Exception {
        String runId = workflowService.start(
                TENANT,
                PROJECT_ID,
                WORKFLOW,
                Map.of("goal", GOAL, "planningRecipe", "ford", "implementationRecipe", "ford", "reviewRecipe", "ford"),
                "ai-test");

        List<String> gatesSeen = new ArrayList<>();
        long deadline = System.nanoTime() + Duration.ofMinutes(10).toNanos();
        while (System.nanoTime() < deadline && !isTerminal(runId)) {
            MaximegalonDocument gate = pendingGate(runId);
            if (gate == null) {
                Thread.sleep(1000);
                continue;
            }
            String state = String.valueOf(gate.getPayload().get("workflowState"));
            gatesSeen.add(state);
            switch (state) {
                case "approve_plan" -> answer(gate, Map.of("approved", true));
                case "decide_rework" -> answer(gate, Map.of("chosen", "accept"));
                default -> answer(gate, Map.of("text", "Use your best judgement and proceed."));
            }
        }

        MagratheaProcessDto dto = projector.project(TENANT, PROJECT_ID, runId).orElseThrow();
        assertThat(dto.getStatus())
                .as(
                        "waterfall should finish within 10 minutes — gates seen: %s, state: %s",
                        gatesSeen, dto.getCurrentState())
                .isEqualTo(MagratheaRunStatus.DONE);
        assertThat(dto.getCurrentState()).isEqualTo("accept");
        assertThat(gatesSeen)
                .as("a Ford answer is success — no phase may detour into a question gate")
                .doesNotContain("ask_planning", "ask_implementation")
                .contains("approve_plan");
    }

    @Test
    void questionPath_needsInputAsksThePerson_andTheAnswerReachesTheNextRun() throws Exception {
        String runId = workflowService.start(
                TENANT, PROJECT_ID, WORKFLOW, Map.of("goal", GOAL, "planningRecipe", STUCK_PLANNER), "ai-test");

        MaximegalonDocument ask = awaitGate(runId, Duration.ofMinutes(3));
        assertThat(ask.getPayload().get("workflowState"))
                .as("a planner that cannot finish asks the person — it must not reach the approval")
                .isEqualTo("ask_planning");
        assertThat(ask.getBody())
                .as("the gate shows the agent's own text (the chat stop text)")
                .contains("I stopped this turn");

        answer(ask, Map.of("text", ANSWER_MARKER + " — keep the haiku about red rock."));

        // Planning runs again (and gets stuck again): its prompt must carry
        // the person's answer.
        boolean answerReachedTheAgent = pollUntil(Duration.ofMinutes(3), () -> {
            for (Document p : mongo.getCollection("think_processes")
                    .find(Filters.and(Filters.eq("tenantId", TENANT), Filters.eq("recipeName", STUCK_PLANNER)))) {
                String pid = p.getObjectId("_id").toHexString();
                Document user = mongo.getCollection("chat_messages")
                        .find(Filters.and(
                                Filters.eq("thinkProcessId", pid),
                                Filters.eq("role", "USER"),
                                Filters.regex("content", ANSWER_MARKER)))
                        .first();
                if (user != null) return true;
            }
            return false;
        });
        assertThat(answerReachedTheAgent)
                .as("the FEEDBACK answer should reach the next planning prompt via ${state.planning_answer.text}")
                .isTrue();
    }

    // ── helpers ──────────────────────────────────────────────────────

    private boolean isTerminal(String runId) {
        Optional<MagratheaProcessDto> snap = projector.project(TENANT, PROJECT_ID, runId);
        return snap.isPresent()
                && (snap.get().getStatus() == MagratheaRunStatus.DONE
                        || snap.get().getStatus() == MagratheaRunStatus.FAILED);
    }

    private @Nullable MaximegalonDocument pendingGate(String runId) {
        Document doc = mongo.getCollection(MaximegalonDocument.COLLECTION)
                .find(Filters.and(Filters.eq("payload.workflowRunId", runId), Filters.eq("status", "PENDING")))
                .first();
        if (doc == null) return null;
        return inboxItemService
                .findById(TENANT, doc.getObjectId("_id").toHexString())
                .orElse(null);
    }

    private MaximegalonDocument awaitGate(String runId, Duration timeout) throws Exception {
        long deadline = System.nanoTime() + timeout.toNanos();
        while (System.nanoTime() < deadline) {
            MaximegalonDocument gate = pendingGate(runId);
            if (gate != null) return gate;
            assertThat(isTerminal(runId))
                    .as(
                            "run %s ended before asking — state: %s",
                            runId,
                            projector
                                    .project(TENANT, PROJECT_ID, runId)
                                    .map(MagratheaProcessDto::getCurrentState)
                                    .orElse("?"))
                    .isFalse();
            Thread.sleep(1000);
        }
        throw new AssertionError("no gate for run " + runId + " within " + timeout);
    }

    private void answer(MaximegalonDocument gate, Map<String, Object> value) {
        AnswerPayload answer = new AnswerPayload();
        answer.setOutcome(AnswerOutcome.DECIDED);
        answer.setValue(new LinkedHashMap<>(value));
        answer.setAnsweredBy("wile.coyote");
        inboxItemService.answer(TENANT, gate.getId(), answer, ResolvedBy.USER);
    }

    private static boolean pollUntil(Duration timeout, BoolSupplier check) throws Exception {
        long deadline = System.nanoTime() + timeout.toNanos();
        while (System.nanoTime() < deadline) {
            if (check.getAsBoolean()) return true;
            Thread.sleep(1000);
        }
        return false;
    }

    private interface BoolSupplier {
        boolean getAsBoolean() throws Exception;
    }
}
