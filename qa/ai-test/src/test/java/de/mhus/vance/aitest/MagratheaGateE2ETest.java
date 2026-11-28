package de.mhus.vance.aitest;

import static org.assertj.core.api.Assertions.assertThat;

import com.mongodb.client.model.Filters;
import de.mhus.vance.api.magrathea.MagratheaProcessDto;
import de.mhus.vance.api.magrathea.MagratheaRunStatus;
import de.mhus.vance.api.inbox.AnswerOutcome;
import de.mhus.vance.api.inbox.AnswerPayload;
import de.mhus.vance.api.inbox.ResolvedBy;
import de.mhus.vance.brain.VanceBrainApplication;
import de.mhus.vance.brain.magrathea.MagratheaWorkflowService;
import de.mhus.vance.brain.project.ProjectLifecycleService;
import de.mhus.vance.shared.document.DocumentService;
import de.mhus.vance.shared.permission.WriteActor;
import de.mhus.vance.shared.magrathea.MagratheaStateProjector;
import de.mhus.vance.shared.inbox.MaximegalonDocument;
import de.mhus.vance.shared.inbox.MaximegalonService;
import java.time.Duration;
import java.util.LinkedHashMap;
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
 * End-to-end test for the Magrathea {@code gate_task} (plan W7).
 *
 * <p>Drives a two-state workflow: a {@code gate_task} suspends the run
 * on an APPROVAL Inbox item; an in-test "user" answers via
 * {@link MaximegalonService#answer}; the listener publishes the
 * completion event; the projector reports the run as DONE.
 */
@SpringBootTest(
        classes = VanceBrainApplication.class,
        webEnvironment = SpringBootTest.WebEnvironment.DEFINED_PORT)
@ActiveProfiles("aitest")
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@Tag("it")
class MagratheaGateE2ETest {

    private static final String TENANT = "acme";
    private static final String PROJECT_ID = "giant-slingshot";

    private static final String WORKFLOW_NAME = "approval-gate";
    private static final String WORKFLOW_YAML = """
            description: Approval gate test workflow (Magrathea W7 ai-test)
            start: gate
            states:
              gate:
                type: gate_task
                inbox:
                  kind: APPROVAL
                  title: "Approve test workflow?"
                  body: "Reply approved to finish, rejected to fail."
                  assignedTo: wile.coyote
                  criticality: LOW
                  tags: [magrathea, ai-test]
                on:
                  approved: success
                  rejected: failure
              success:
                type: terminal
                outcome: success
                result:
                  branch: approved
              failure:
                type: terminal
                outcome: failure
            """;

    @Autowired private MongoTemplate mongo;
    @Autowired private DocumentService documentService;
    @Autowired private MagratheaWorkflowService workflowService;
    @Autowired private MagratheaStateProjector projector;
    @Autowired private MaximegalonService inboxItemService;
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
        mongo.getCollection(MaximegalonDocument.COLLECTION).deleteMany(new Document());
        projectLifecycleService.bring(TENANT, PROJECT_ID);

        documentService.createText(
                TENANT, PROJECT_ID,
                "_vance/workflows/" + WORKFLOW_NAME + ".yaml",
                "Magrathea gate (ai-test)",
                List.of("magrathea", "ai-test"),
                WORKFLOW_YAML,
                "ai-test", WriteActor.SYSTEM);
    }

    @Test
    void approval_gate_terminates_with_success_after_user_approves() throws Exception {
        String runId = workflowService.start(
                TENANT, PROJECT_ID, WORKFLOW_NAME,
                Map.of(), "ai-test");

        // Wait for the inbox item to appear.
        MaximegalonDocument item = waitForInboxItem(runId, Duration.ofSeconds(15));
        assertThat(item).isNotNull();
        assertThat(item.getPayload()).containsEntry("workflowRunId", runId);

        // "User" answers approved=true via the service surface — same
        // path the REST controller invokes.
        AnswerPayload answer = new AnswerPayload();
        answer.setOutcome(AnswerOutcome.DECIDED);
        Map<String, Object> value = new LinkedHashMap<>();
        value.put("approved", true);
        answer.setValue(value);
        answer.setAnsweredBy("wile.coyote");
        inboxItemService.answer(TENANT, item.getId(), answer, ResolvedBy.USER);

        // Listener fires → run advances → terminal → DONE.
        boolean terminal = pollUntil(Duration.ofSeconds(15), () -> {
            Optional<MagratheaProcessDto> snap = projector.project(TENANT, PROJECT_ID, runId);
            return snap.isPresent() && snap.get().getStatus() == MagratheaRunStatus.DONE;
        });
        assertThat(terminal).isTrue();

        MagratheaProcessDto dto = projector.project(TENANT, PROJECT_ID, runId).orElseThrow();
        assertThat(dto.getCurrentState()).isEqualTo("success");
        assertThat(dto.getResult()).containsEntry("branch", "approved");
    }

    @Test
    void approval_gate_terminates_with_failure_after_user_rejects() throws Exception {
        String runId = workflowService.start(
                TENANT, PROJECT_ID, WORKFLOW_NAME,
                Map.of(), "ai-test");

        MaximegalonDocument item = waitForInboxItem(runId, Duration.ofSeconds(15));

        AnswerPayload answer = new AnswerPayload();
        answer.setOutcome(AnswerOutcome.DECIDED);
        Map<String, Object> value = new LinkedHashMap<>();
        value.put("approved", false);
        answer.setValue(value);
        answer.setAnsweredBy("wile.coyote");
        inboxItemService.answer(TENANT, item.getId(), answer, ResolvedBy.USER);

        boolean terminal = pollUntil(Duration.ofSeconds(15), () -> {
            Optional<MagratheaProcessDto> snap = projector.project(TENANT, PROJECT_ID, runId);
            return snap.isPresent() && snap.get().getStatus() == MagratheaRunStatus.FAILED;
        });
        assertThat(terminal).isTrue();
        assertThat(projector.project(TENANT, PROJECT_ID, runId).orElseThrow().getCurrentState()).isEqualTo("failure");
    }

    private MaximegalonDocument waitForInboxItem(String runId, Duration timeout) throws Exception {
        long deadline = System.nanoTime() + timeout.toNanos();
        while (System.nanoTime() < deadline) {
            Document doc = mongo.getCollection(MaximegalonDocument.COLLECTION).find(
                    Filters.eq("payload.workflowRunId", runId)).first();
            if (doc != null) {
                return inboxItemService.findById(TENANT, doc.getObjectId("_id").toHexString())
                        .orElseThrow();
            }
            Thread.sleep(500);
        }
        throw new AssertionError("No inbox item produced for run " + runId);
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
