package de.mhus.vance.aitest;

import static org.assertj.core.api.Assertions.assertThat;

import com.mongodb.client.model.Filters;
import com.mongodb.client.model.Sorts;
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
 * End-to-end test for {@code workflow_task} (plan W9).
 *
 * <p>The parent workflow spawns the sub-workflow as a task, waits for
 * the sub-run's terminal status, captures the sub's {@code result:}
 * payload as a parent variable via {@code storeAs:}, and routes its
 * own terminal state by reading that variable.
 */
@SpringBootTest(
        classes = VanceBrainApplication.class,
        webEnvironment = SpringBootTest.WebEnvironment.DEFINED_PORT)
@ActiveProfiles("aitest")
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@Tag("it")
class MagratheaSubWorkflowE2ETest {

    private static final String TENANT = "acme";
    private static final String PROJECT_ID = "giant-slingshot";

    private static final String SUB_WORKFLOW = "compute-answer";
    private static final String SUB_YAML = """
            description: Sub-workflow returns a fixed payload (Magrathea W9 ai-test)
            start: end
            states:
              end:
                type: terminal
                outcome: success
                result:
                  answer: 42
                  label: ok
            """;

    private static final String PARENT_WORKFLOW = "ask-and-route";
    private static final String PARENT_YAML = """
            description: Parent spawns sub-workflow, captures result, routes (Magrathea W9 ai-test)
            start: ask
            states:
              ask:
                type: workflow_task
                workflow: compute-answer
                storeAs: sub_result
                on:
                  success: route
                  failure: failure
              route:
                type: condition_task
                transitions:
                  - if: "#state['sub_result']['answer'] == 42"
                    to: success
                  - else: failure
              success:
                type: terminal
                outcome: success
                result:
                  routed: matched
              failure:
                type: terminal
                outcome: failure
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
                "_vance/workflows/" + SUB_WORKFLOW + ".yaml",
                "Sub-workflow", List.of("magrathea", "ai-test"),
                SUB_YAML, "ai-test", WriteActor.SYSTEM);
        documentService.createText(
                TENANT, PROJECT_ID,
                "_vance/workflows/" + PARENT_WORKFLOW + ".yaml",
                "Parent", List.of("magrathea", "ai-test"),
                PARENT_YAML, "ai-test", WriteActor.SYSTEM);
    }

    @Test
    void parent_captures_sub_workflow_result_and_routes_via_condition() throws Exception {
        String parentRunId = workflowService.start(
                TENANT, PROJECT_ID, PARENT_WORKFLOW, Map.of(), "ai-test");

        boolean terminal = pollUntil(Duration.ofSeconds(30), () -> {
            Optional<MagratheaProcessDto> snap = projector.project(TENANT, PROJECT_ID, parentRunId);
            return snap.isPresent() && snap.get().getStatus() == MagratheaRunStatus.DONE;
        });
        assertThat(terminal).isTrue();

        MagratheaProcessDto dto = projector.project(TENANT, PROJECT_ID, parentRunId).orElseThrow();
        assertThat(dto.getCurrentState()).isEqualTo("success");
        assertThat(dto.getResult()).containsEntry("routed", "matched");
        @SuppressWarnings("unchecked")
        Map<String, Object> subResult = (Map<String, Object>) dto.getVars().get("sub_result");
        assertThat(subResult).containsEntry("answer", 42).containsEntry("label", "ok");

        // The sub-run is also recorded — its StartRecord carries the parent linkage.
        Document subStart = mongo.getCollection("magrathea_journal").find(
                        Filters.and(
                                Filters.eq("type", "de.mhus.vance.shared.magrathea.journal.StartRecord"),
                                Filters.regex("data", ".*\"workflowName\":\"compute-answer\".*"),
                                Filters.regex("data", ".*\"parentMagratheaProcessId\":\""
                                        + parentRunId + "\".*")))
                .sort(Sorts.descending("createdAt"))
                .first();
        assertThat(subStart).isNotNull();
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
