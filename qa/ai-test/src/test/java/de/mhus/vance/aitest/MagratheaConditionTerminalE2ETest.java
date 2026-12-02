package de.mhus.vance.aitest;

import static org.assertj.core.api.Assertions.assertThat;

import com.mongodb.client.model.Filters;
import de.mhus.vance.api.magrathea.MagratheaProcessDto;
import de.mhus.vance.api.magrathea.MagratheaRunStatus;
import de.mhus.vance.brain.VanceBrainApplication;
import de.mhus.vance.brain.magrathea.MagratheaWorkflowService;
import de.mhus.vance.brain.project.ProjectLifecycleService;
import de.mhus.vance.shared.document.DocumentService;
import de.mhus.vance.shared.permission.WriteActor;
import de.mhus.vance.shared.magrathea.MagratheaStateProjector;
import java.time.Duration;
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
 * End-to-end test for the Magrathea workflow subsystem (plan W5). Boots
 * the brain Spring context with Mongo, writes a workflow YAML
 * directly to the document layer at the cascade path, starts a run
 * via {@link MagratheaWorkflowService#start}, and polls the projector
 * until the run reaches a terminal status.
 *
 * <p>What this test exercises:
 * <ol>
 *   <li>Cascade resolver finds the project-scoped workflow document.</li>
 *   <li>{@code MagratheaTaskClaimer} (Spring-scheduled) picks up the freshly
 *       inserted task.</li>
 *   <li>{@code MagratheaProjectLane} dispatches to {@code MagratheaTaskExecutor}
 *       which writes {@code TaskStartedRecord} and runs the type-executor.</li>
 *   <li>{@code ConditionTaskExecutor} (W4) evaluates the SpEL transition
 *       and selects the branch through {@code nextStateOverride}.</li>
 *   <li>{@code MagratheaCompletionEventBus} fires the {@code TaskCompletedEvent}
 *       and {@code MagratheaWorkflowService} advances the state machine.</li>
 *   <li>{@code TerminalTaskExecutor} closes the run with {@code StatusRecord(DONE)}
 *       + {@code ResultRecord}.</li>
 *   <li>{@code MagratheaStateProjector} reconstructs the terminal {@code MagratheaProcessDto}.</li>
 * </ol>
 *
 * <p>{@code script_task} is intentionally not exercised end-to-end here
 * — that requires a workspace RootDir setup that pairs naturally with
 * the kit-import test (W13). Unit tests under
 * {@code server/vancepire-brain/src/test/java/de/mhus/vance/brain/magrathea/ScriptTaskExecutorTest}
 * pin the outcome-mapping for every {@code ExecJob} status.
 */
@SpringBootTest(
        classes = VanceBrainApplication.class,
        webEnvironment = SpringBootTest.WebEnvironment.DEFINED_PORT)
@ActiveProfiles("aitest")
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@Tag("it")
class MagratheaConditionTerminalE2ETest {

    private static final String TENANT = "acme";
    /** Seeded by BootstrapBrainService — same as scheduler ai-test. */
    private static final String PROJECT_ID = "giant-slingshot";

    private static final String WORKFLOW_NAME = "tier-router";

    private static final String WORKFLOW_YAML = """
            description: Tier-router test workflow (Magrathea W5 ai-test)
            start: route
            parameters:
              tier:
                type: string
                required: true
            states:
              route:
                type: condition_task
                transitions:
                  - if: "#params['tier'] == 'pro'"
                    to: paid
                  - if: "#params['tier'] == 'enterprise'"
                    to: paid
                  - else: free
              paid:
                type: terminal
                outcome: success
                result:
                  branch: paid
              free:
                type: terminal
                outcome: success
                result:
                  branch: free
            """;

    @Autowired private MongoTemplate mongo;
    @Autowired private DocumentService documentService;
    @Autowired private MagratheaWorkflowService workflowService;
    @Autowired private MagratheaStateProjector projector;
    @Autowired private ProjectLifecycleService projectLifecycleService;

    @DynamicPropertySource
    static void mongoProperties(DynamicPropertyRegistry registry) {
        AbstractAiTest.wipeAiTestArtifacts();
        MongoFixture.start();
        registry.add("spring.mongodb.uri", MongoFixture::uri);
        registry.add("spring.mongodb.database", () -> MongoFixture.DATABASE);
    }

    @BeforeAll
    void setUp() {
        // Make sure no stale Magrathea state survives between runs.
        mongo.getCollection("magrathea_journal").deleteMany(new Document());
        mongo.getCollection("magrathea_tasks").deleteMany(new Document());
        mongo.getCollection("magrathea_timers").deleteMany(new Document());

        // Project is seeded in INIT — bring() flips it to RUNNING.
        projectLifecycleService.bring(TENANT, PROJECT_ID);

        // Install the workflow document at the cascade path the resolver expects.
        String path = "_vance/workflows/" + WORKFLOW_NAME + ".yaml";
        documentService.createText(
                TENANT, PROJECT_ID, path,
                /* title */ "Magrathea tier-router (ai-test)",
                /* tags */ java.util.List.of("magrathea", "ai-test"),
                WORKFLOW_YAML,
                /* createdBy */ "ai-test", WriteActor.SYSTEM);
    }

    @Test
    void workflow_routes_pro_to_paid_terminal() throws Exception {
        String runId = workflowService.start(
                TENANT, PROJECT_ID, WORKFLOW_NAME,
                Map.of("tier", "pro"),
                "ai-test");
        assertThat(runId).hasSize(32);

        boolean terminal = pollUntil(Duration.ofSeconds(30), () -> {
            Optional<MagratheaProcessDto> snap = projector.project(TENANT, PROJECT_ID, runId);
            if (snap.isEmpty()) return false;
            return snap.get().getStatus() == MagratheaRunStatus.DONE
                    || snap.get().getStatus() == MagratheaRunStatus.FAILED;
        });
        assertThat(terminal)
                .as("run %s should reach terminal status within 30s — TaskClaimer scan window is 2s",
                        runId)
                .isTrue();

        MagratheaProcessDto dto = projector.project(TENANT, PROJECT_ID, runId).orElseThrow();
        assertThat(dto.getStatus()).isEqualTo(MagratheaRunStatus.DONE);
        assertThat(dto.getCurrentState()).isEqualTo("paid");
        assertThat(dto.getResult()).containsEntry("branch", "paid");

        // Journal sanity check — both terminal records landed.
        assertThat(mongo.getCollection("magrathea_journal").countDocuments(
                Filters.and(
                        Filters.eq("workflowRunId", runId),
                        Filters.eq("type", "de.mhus.vance.shared.magrathea.journal.StatusRecord"))))
                .isGreaterThanOrEqualTo(1);
        assertThat(mongo.getCollection("magrathea_journal").countDocuments(
                Filters.and(
                        Filters.eq("workflowRunId", runId),
                        Filters.eq("type", "de.mhus.vance.shared.magrathea.journal.ResultRecord"))))
                .isGreaterThanOrEqualTo(1);
    }

    @Test
    void workflow_routes_free_to_free_terminal_via_else_branch() throws Exception {
        String runId = workflowService.start(
                TENANT, PROJECT_ID, WORKFLOW_NAME,
                Map.of("tier", "free"),
                "ai-test");

        boolean terminal = pollUntil(Duration.ofSeconds(30), () -> {
            Optional<MagratheaProcessDto> snap = projector.project(TENANT, PROJECT_ID, runId);
            return snap.isPresent() && snap.get().getStatus() == MagratheaRunStatus.DONE;
        });
        assertThat(terminal).isTrue();

        MagratheaProcessDto dto = projector.project(TENANT, PROJECT_ID, runId).orElseThrow();
        assertThat(dto.getCurrentState()).isEqualTo("free");
        assertThat(dto.getResult()).containsEntry("branch", "free");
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
