package de.mhus.vance.aitest;

import static org.assertj.core.api.Assertions.assertThat;

import com.mongodb.client.model.Filters;
import de.mhus.vance.api.magrathea.MagratheaProcessDto;
import de.mhus.vance.api.magrathea.MagratheaRunStatus;
import de.mhus.vance.brain.VanceBrainApplication;
import de.mhus.vance.brain.magrathea.MagratheaWorkflowService;
import de.mhus.vance.brain.project.ProjectLifecycleService;
import de.mhus.vance.shared.document.DocumentService;
import de.mhus.vance.shared.magrathea.MagratheaStateProjector;
import de.mhus.vance.shared.permission.WriteActor;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.bson.Document;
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
 * End-to-end: a Magrathea {@code agent_task} running the {@code ford} recipe
 * answers and the step completes as {@code success} — not as {@code
 * needs_input}.
 *
 * <p>Regression guard for the Ford exit status (ford-engine.md §4): the
 * agent process is spawned without a parent, so Ford sees itself as a
 * primary. Until 2026-10 a primary Ford parked {@code BLOCKED} after every
 * answer, and the completion listener maps {@code RUNNING → BLOCKED} to
 * {@code needs_input} — every Ford step "asked back". Now an answer leaves
 * Ford {@code IDLE} → {@code success}, and the agent process closes
 * {@code DONE}.
 *
 * <p>LLM-driven — requires {@code confidential/init-settings.yaml} with a
 * working provider. Tag {@code llm}: runs in {@code scripts/qa.sh all} / per-name.
 */
@SpringBootTest(classes = VanceBrainApplication.class, webEnvironment = SpringBootTest.WebEnvironment.DEFINED_PORT)
@ActiveProfiles("aitest")
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@Tag("llm")
class MagratheaFordAgentTaskLlmTest {

    private static final String TENANT = "acme";
    private static final String PROJECT_ID = "giant-slingshot";

    private static final String WORKFLOW = "ford-answers";
    private static final String WORKFLOW_YAML = """
            description: A Ford agent_task answers — success, not needs_input (ai-test)
            start: ask
            states:
              ask:
                type: agent_task
                recipe: ford
                params:
                  prompt: What is 21 times 2? Reply with just the number and one short sentence.
                storeAs: answer
                on:
                  success: answered
                  needs_input: asked_back
                catch:
                  agent_error: failed
              answered:
                type: terminal
                outcome: success
                result:
                  reason: answered
              asked_back:
                type: terminal
                outcome: failure
                result:
                  reason: needs-input
              failed:
                type: terminal
                outcome: failure
                result:
                  reason: agent-error
            """;

    @Autowired
    private MongoTemplate mongo;

    @Autowired
    private DocumentService documentService;

    @Autowired
    private MagratheaWorkflowService workflowService;

    @Autowired
    private MagratheaStateProjector projector;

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
    void setUp() {
        mongo.getCollection("magrathea_journal").deleteMany(new Document());
        mongo.getCollection("magrathea_tasks").deleteMany(new Document());
        mongo.getCollection("magrathea_timers").deleteMany(new Document());
        projectLifecycleService.bring(TENANT, PROJECT_ID);
        documentService.createText(
                TENANT,
                PROJECT_ID,
                "_vance/workflows/" + WORKFLOW + ".yaml",
                "Ford answers",
                List.of("magrathea", "ai-test"),
                WORKFLOW_YAML,
                "ai-test",
                WriteActor.SYSTEM);
    }

    @Test
    void fordAgentTask_answer_completesAsSuccess() throws Exception {
        String runId = workflowService.start(TENANT, PROJECT_ID, WORKFLOW, Map.of(), "ai-test");

        boolean terminal = pollUntil(Duration.ofSeconds(180), () -> {
            Optional<MagratheaProcessDto> snap = projector.project(TENANT, PROJECT_ID, runId);
            return snap.isPresent()
                    && (snap.get().getStatus() == MagratheaRunStatus.DONE
                            || snap.get().getStatus() == MagratheaRunStatus.FAILED);
        });
        assertThat(terminal)
                .as("the run should reach a terminal within 180s — see target/ai-test/brain.log")
                .isTrue();

        MagratheaProcessDto dto = projector.project(TENANT, PROJECT_ID, runId).orElseThrow();
        assertThat(dto.getCurrentState())
                .as(
                        "a Ford answer is success — 'asked_back' means the step ended needs_input (result: %s)",
                        dto.getResult())
                .isEqualTo("answered");
        assertThat(dto.getStatus()).isEqualTo(MagratheaRunStatus.DONE);

        // The agent process closed DONE (an answered step), not INCOMPLETE
        // (the listener's close for a step that asked back).
        Document agent = mongo.getCollection("think_processes")
                .find(Filters.and(Filters.eq("tenantId", TENANT), Filters.eq("recipeName", "ford")))
                .first();
        assertThat(agent)
                .as("the agent_task should have spawned a ford process")
                .isNotNull();
        assertThat(agent.getString("status")).isEqualTo("CLOSED");
        assertThat(agent.getString("closeReason")).isEqualTo("DONE");
    }

    private static boolean pollUntil(Duration timeout, BoolSupplier check) throws Exception {
        long deadline = System.nanoTime() + timeout.toNanos();
        while (System.nanoTime() < deadline) {
            if (check.getAsBoolean()) return true;
            Thread.sleep(500);
        }
        return false;
    }

    private interface BoolSupplier {
        boolean getAsBoolean() throws Exception;
    }
}
