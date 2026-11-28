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
import de.mhus.vance.shared.inbox.MaximegalonDocument;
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
 * End-to-end tests for the Magrathea timer-scanner path (plan W8):
 *
 * <ol>
 *   <li>A {@code timer_task} fires after a short delay and the
 *       workflow advances to the next state.</li>
 *   <li>A {@code gate_task} with a short {@code timeoutSeconds:}
 *       fires its timeout-timer when no user answers in time, and the
 *       gate's {@code catch.timeout:} catch block routes the run.</li>
 * </ol>
 *
 * <p>The scanner runs every 5s — both scenarios use a 2s delay and a
 * 30s polling budget so the scanner has at least two scan windows to
 * catch the timer.
 */
@SpringBootTest(
        classes = VanceBrainApplication.class,
        webEnvironment = SpringBootTest.WebEnvironment.DEFINED_PORT)
@ActiveProfiles("aitest")
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@Tag("it")
class MagratheaTimerE2ETest {

    private static final String TENANT = "acme";
    private static final String PROJECT_ID = "giant-slingshot";

    private static final String TIMER_WORKFLOW = "tick-tock";
    private static final String TIMER_YAML = """
            description: Timer-task fires and advances (Magrathea W8 ai-test)
            start: wait
            states:
              wait:
                type: timer_task
                duration: "2s"
                on:
                  fired: done
              done:
                type: terminal
                outcome: success
                result:
                  branch: timer-fired
            """;

    private static final String GATE_TIMEOUT_WORKFLOW = "deadline-gate";
    private static final String GATE_TIMEOUT_YAML = """
            description: Gate with timeout fires and routes via catch (Magrathea W8 ai-test)
            start: review
            states:
              review:
                type: gate_task
                inbox:
                  kind: APPROVAL
                  title: "Approve in 2s or be timed out"
                  assignedTo: wile.coyote
                  criticality: LOW
                timeoutSeconds: 2
                on:
                  approved: success
                  rejected: failure
                catch:
                  timeout: escalated
              success:
                type: terminal
                outcome: success
              failure:
                type: terminal
                outcome: failure
              escalated:
                type: terminal
                outcome: failure
                result:
                  reason: timeout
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
        mongo.getCollection(MaximegalonDocument.COLLECTION).deleteMany(new Document());
        projectLifecycleService.bring(TENANT, PROJECT_ID);

        documentService.createText(
                TENANT, PROJECT_ID,
                "_vance/workflows/" + TIMER_WORKFLOW + ".yaml",
                "Magrathea tick-tock (ai-test)",
                List.of("magrathea", "ai-test"),
                TIMER_YAML, "ai-test", WriteActor.SYSTEM);
        documentService.createText(
                TENANT, PROJECT_ID,
                "_vance/workflows/" + GATE_TIMEOUT_WORKFLOW + ".yaml",
                "Magrathea deadline-gate (ai-test)",
                List.of("magrathea", "ai-test"),
                GATE_TIMEOUT_YAML, "ai-test", WriteActor.SYSTEM);
    }

    @Test
    void timer_task_fires_and_advances_workflow() throws Exception {
        String runId = workflowService.start(
                TENANT, PROJECT_ID, TIMER_WORKFLOW, Map.of(), "ai-test");

        boolean terminal = pollUntil(Duration.ofSeconds(30), () -> {
            Optional<MagratheaProcessDto> snap = projector.project(TENANT, PROJECT_ID, runId);
            return snap.isPresent() && snap.get().getStatus() == MagratheaRunStatus.DONE;
        });
        assertThat(terminal)
                .as("timer_task should fire within 30s — scanner window is 5s, duration is 2s")
                .isTrue();

        MagratheaProcessDto dto = projector.project(TENANT, PROJECT_ID, runId).orElseThrow();
        assertThat(dto.getCurrentState()).isEqualTo("done");
        assertThat(dto.getResult()).containsEntry("branch", "timer-fired");
    }

    @Test
    void gate_timeout_fires_when_no_user_answers() throws Exception {
        String runId = workflowService.start(
                TENANT, PROJECT_ID, GATE_TIMEOUT_WORKFLOW, Map.of(), "ai-test");

        // No-one answers. The 2s timeout-timer should fire on the next
        // scanner pass and route via catch.timeout: escalated.
        boolean terminal = pollUntil(Duration.ofSeconds(30), () -> {
            Optional<MagratheaProcessDto> snap = projector.project(TENANT, PROJECT_ID, runId);
            return snap.isPresent()
                    && (snap.get().getStatus() == MagratheaRunStatus.DONE
                        || snap.get().getStatus() == MagratheaRunStatus.FAILED);
        });
        assertThat(terminal).isTrue();

        MagratheaProcessDto dto = projector.project(TENANT, PROJECT_ID, runId).orElseThrow();
        assertThat(dto.getCurrentState()).isEqualTo("escalated");
        assertThat(dto.getResult()).containsEntry("reason", "timeout");

        // The inbox item is still answerable from a UI standpoint but
        // the run no longer reacts — proven by absence of further state
        // transitions in the journal.
        long stateEntries = mongo.getCollection("magrathea_journal").countDocuments(
                Filters.and(
                        Filters.eq("workflowRunId", runId),
                        Filters.eq("type", "de.mhus.vance.shared.magrathea.journal.StateEnteredRecord")));
        // start + escalated → exactly 2.
        assertThat(stateEntries).isEqualTo(2);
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
