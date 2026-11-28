package de.mhus.vance.aitest;

import static org.assertj.core.api.Assertions.assertThat;

import de.mhus.vance.api.magrathea.MagratheaProcessDto;
import de.mhus.vance.api.magrathea.MagratheaRunStatus;
import de.mhus.vance.brain.VanceBrainApplication;
import de.mhus.vance.brain.magrathea.MagratheaWorkflowService;
import de.mhus.vance.brain.project.ProjectLifecycleService;
import de.mhus.vance.shared.document.DocumentService;
import de.mhus.vance.shared.permission.WriteActor;
import de.mhus.vance.shared.magrathea.MagratheaStateProjector;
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
 * Magrathea W11 error-path coverage: catch-routing and bounds.
 *
 * <p>Three scenarios:
 * <ol>
 *   <li>{@code business_error} from a missing-workflow {@code tool_task}
 *       is routed via the {@code catch.technical_error:} block to an
 *       {@code escalated} terminal — proves the catch-block resolver.</li>
 *   <li>{@code maxTaskSpawns} on a tight loop trips the bounds check;
 *       the run fails with a bounds reason.</li>
 * </ol>
 *
 * <p>Retry is unit-tested directly against
 * {@code MagratheaWorkflowServiceRetryAndBoundsTest}. Building a flaky
 * {@code tool_task} that fails reliably exactly N times in an
 * end-to-end test would need a dedicated test-only stateful tool —
 * out of scope for W11.
 */
@SpringBootTest(
        classes = VanceBrainApplication.class,
        webEnvironment = SpringBootTest.WebEnvironment.DEFINED_PORT)
@ActiveProfiles("aitest")
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@Tag("it")
class MagratheaRetryCatchBoundsE2ETest {

    private static final String TENANT = "acme";
    private static final String PROJECT_ID = "giant-slingshot";

    private static final String CATCH_WORKFLOW = "catch-routing";
    private static final String CATCH_YAML = """
            description: Catch routing for tool_task error (Magrathea W11 ai-test)
            start: try_call
            states:
              try_call:
                type: tool_task
                tool: magrathea.no.such.tool
                catch:
                  technical_error: escalated
              escalated:
                type: terminal
                outcome: failure
                result:
                  reason: tool-missing
            """;

    private static final String BOUNDS_WORKFLOW = "bounded-loop";
    private static final String BOUNDS_YAML = """
            description: maxTaskSpawns bounds (Magrathea W11 ai-test)
            bounds:
              maxTaskSpawns: 3
            start: loop
            states:
              loop:
                type: condition_task
                transitions:
                  - else: loop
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
        mongo.getCollection("magrathea_journal").deleteMany(new Document());
        mongo.getCollection("magrathea_tasks").deleteMany(new Document());
        mongo.getCollection("magrathea_timers").deleteMany(new Document());
        projectLifecycleService.bring(TENANT, PROJECT_ID);

        documentService.createText(
                TENANT, PROJECT_ID,
                "_vance/workflows/" + CATCH_WORKFLOW + ".yaml",
                "Catch routing", List.of("magrathea", "ai-test"),
                CATCH_YAML, "ai-test", WriteActor.SYSTEM);
        documentService.createText(
                TENANT, PROJECT_ID,
                "_vance/workflows/" + BOUNDS_WORKFLOW + ".yaml",
                "Bounded loop", List.of("magrathea", "ai-test"),
                BOUNDS_YAML, "ai-test", WriteActor.SYSTEM);
    }

    @Test
    void tool_failure_routes_through_catch_block_to_escalated_terminal() throws Exception {
        String runId = workflowService.start(
                TENANT, PROJECT_ID, CATCH_WORKFLOW, Map.of(), "ai-test");

        boolean terminal = pollUntil(Duration.ofSeconds(30), () -> {
            Optional<MagratheaProcessDto> snap = projector.project(TENANT, PROJECT_ID, runId);
            return snap.isPresent()
                    && (snap.get().getStatus() == MagratheaRunStatus.DONE
                        || snap.get().getStatus() == MagratheaRunStatus.FAILED);
        });
        assertThat(terminal).isTrue();

        MagratheaProcessDto dto = projector.project(TENANT, PROJECT_ID, runId).orElseThrow();
        assertThat(dto.getCurrentState()).isEqualTo("escalated");
        assertThat(dto.getResult()).containsEntry("reason", "tool-missing");
    }

    @Test
    void maxTaskSpawns_caps_a_runaway_loop_with_a_bounds_failure() throws Exception {
        String runId = workflowService.start(
                TENANT, PROJECT_ID, BOUNDS_WORKFLOW, Map.of(), "ai-test");

        boolean terminal = pollUntil(Duration.ofSeconds(30), () -> {
            Optional<MagratheaProcessDto> snap = projector.project(TENANT, PROJECT_ID, runId);
            return snap.isPresent() && snap.get().getStatus() == MagratheaRunStatus.FAILED;
        });
        assertThat(terminal)
                .as("bounded loop should FAIL within 30s once maxTaskSpawns=3 is exceeded")
                .isTrue();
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
