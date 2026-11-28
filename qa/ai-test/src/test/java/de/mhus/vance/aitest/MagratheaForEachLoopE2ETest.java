package de.mhus.vance.aitest;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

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
 * End-to-end test for the inline loop: {@code for_each_task} with a body closed by {@code end}, through the real
 * engine — collecting results, an empty list, a list that is none, a skipped element, nested loops, and an
 * {@code end} outside any loop refused at the start.
 *
 * <p>No LLM is involved; the bodies are shell commands and conditions.
 */
@SpringBootTest(classes = VanceBrainApplication.class, webEnvironment = SpringBootTest.WebEnvironment.DEFINED_PORT)
@ActiveProfiles("aitest")
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@Tag("it")
class MagratheaForEachLoopE2ETest {

    private static final String TENANT = "acme";
    private static final String PROJECT_ID = "giant-slingshot";
    private static final Duration WAIT = Duration.ofSeconds(60);

    private static final String COLLECT_YAML = """
            description: loop that collects one value per element (loop e2e)
            start: loop
            states:
              loop:
                type: for_each_task
                items: "${params.list}"
                as: who
                collect: "${state.who}"
                storeAs: out
                on: { each: body, done: finished }
              body:
                type: shell_task
                run: "true"
                on: { success: next }
              next:
                type: end
              finished:
                type: terminal
                outcome: success
            """;

    private static final String SKIP_YAML = """
            description: a failing element is skipped by its catch (loop e2e)
            start: loop
            states:
              loop:
                type: for_each_task
                items: "${params.list}"
                collect: "${state.item}"
                storeAs: out
                on: { each: body, done: finished }
              body:
                type: shell_task
                run: "test '${state.item}' != 'b'"
                on: { success: next }
                catch: { business_error: skip }
              next:
                type: end
              skip:
                type: end
              finished:
                type: terminal
                outcome: success
            """;

    private static final String NOT_A_LIST_YAML = """
            description: items is not a list (loop e2e)
            start: loop
            states:
              loop:
                type: for_each_task
                items: "${params.list}"
                on: { each: body, done: finished, failure: failed }
              body:
                type: shell_task
                run: "true"
                on: { success: next }
              next:
                type: end
              finished:
                type: terminal
                outcome: success
              failed:
                type: terminal
                outcome: failure
            """;

    private static final String NESTED_YAML = """
            description: a loop in a loop, each closed by its own end (loop e2e)
            start: outer
            states:
              outer:
                type: for_each_task
                items: "${params.rows}"
                as: row
                collect: "${state.inner_out}"
                storeAs: grid
                on: { each: inner, done: finished }
              inner:
                type: for_each_task
                items: "${state.row}"
                as: cell
                collect: "${state.cell}"
                storeAs: inner_out
                on: { each: work, done: row_end }
              work:
                type: shell_task
                run: "true"
                on: { success: cell_end }
              cell_end:
                type: end
              row_end:
                type: end
              finished:
                type: terminal
                outcome: success
            """;

    private static final String STRAY_END_YAML = """
            description: an end that belongs to no loop (loop e2e)
            start: first
            states:
              first:
                type: condition_task
                transitions:
                  - else: stray
              stray:
                type: end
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
        InProcessRunner.configure(registry);
    }

    @Autowired
    private de.mhus.vance.shared.keystore.KeyService keyService;

    @BeforeAll
    void setUp() {
        InProcessRunner.trust(keyService);
        mongo.getCollection("magrathea_journal").deleteMany(new Document());
        mongo.getCollection("magrathea_tasks").deleteMany(new Document());
        projectLifecycleService.bring(TENANT, PROJECT_ID);
        define("loop-collect", COLLECT_YAML);
        define("loop-skip", SKIP_YAML);
        define("loop-not-a-list", NOT_A_LIST_YAML);
        define("loop-nested", NESTED_YAML);
    }

    @Test
    void every_element_runs_the_body_and_collect_gathers_one_value_each_in_order() throws Exception {
        String run = workflowService.start(
                TENANT, PROJECT_ID, "loop-collect", Map.of("list", List.of("a", "b", "c")), "ai-test");

        MagratheaProcessDto done = awaitDone(run);
        assertThat(done.getVars()).containsEntry("out", List.of("a", "b", "c"));
    }

    @Test
    void an_empty_list_leaves_the_loop_at_once_by_done() throws Exception {
        String run = workflowService.start(TENANT, PROJECT_ID, "loop-collect", Map.of("list", List.of()), "ai-test");

        MagratheaProcessDto done = awaitDone(run);
        assertThat(done.getVars().get("out")).isIn(List.of(), null);
    }

    @Test
    void an_element_whose_body_fails_is_skipped_through_its_catch_and_the_loop_goes_on() throws Exception {
        String run = workflowService.start(
                TENANT, PROJECT_ID, "loop-skip", Map.of("list", List.of("a", "b", "c")), "ai-test");

        MagratheaProcessDto done = awaitDone(run);
        // The skipped element still counts as a pass of the body: the loop reached the end of the list.
        assertThat(done.getVars().get("out")).asList().contains("a", "c");
    }

    @Test
    void items_that_is_no_list_ends_the_loop_by_failure_without_running_a_body() throws Exception {
        String run = workflowService.start(
                TENANT, PROJECT_ID, "loop-not-a-list", Map.of("list", "plainly a string"), "ai-test");

        awaitEnded(run);
        assertThat(project(run).getCurrentState()).isEqualTo("failed");
    }

    @Test
    void a_loop_in_a_loop_each_closed_by_its_own_end_collects_a_grid() throws Exception {
        String run = workflowService.start(
                TENANT, PROJECT_ID, "loop-nested", Map.of("rows", List.of(List.of("a", "b"), List.of("c"))), "ai-test");

        MagratheaProcessDto done = awaitDone(run);
        assertThat(done.getVars()).containsEntry("grid", List.of(List.of("a", "b"), List.of("c")));
    }

    @Test
    void an_end_outside_any_loop_is_refused_when_the_run_starts() {
        define("loop-stray-end", STRAY_END_YAML);

        assertThatThrownBy(() -> workflowService.start(TENANT, PROJECT_ID, "loop-stray-end", Map.of(), "ai-test"))
                .isInstanceOf(RuntimeException.class)
                .hasMessageContaining("end");
    }

    // ──────────── helpers ────────────

    private void define(String name, String yaml) {
        documentService.createText(
                TENANT,
                PROJECT_ID,
                "_vance/workflows/" + name + ".yaml",
                name,
                List.of("magrathea", "ai-test"),
                yaml,
                "ai-test",
                WriteActor.SYSTEM);
    }

    private MagratheaProcessDto project(String runId) {
        return projector.project(TENANT, PROJECT_ID, runId).orElseThrow();
    }

    private void awaitEnded(String runId) throws Exception {
        long deadline = System.nanoTime() + WAIT.toNanos();
        while (System.nanoTime() < deadline) {
            Optional<MagratheaProcessDto> snap = projector.project(TENANT, PROJECT_ID, runId);
            if (snap.isPresent() && snap.get().getStatus() != MagratheaRunStatus.RUNNING) return;
            Thread.sleep(250);
        }
        assertThat(project(runId).getStatus()).as("run %s to end", runId).isNotEqualTo(MagratheaRunStatus.RUNNING);
    }

    private MagratheaProcessDto awaitDone(String runId) throws Exception {
        awaitEnded(runId);
        MagratheaProcessDto dto = project(runId);
        assertThat(dto.getStatus())
                .as("run %s ended in %s", runId, dto.getCurrentState())
                .isEqualTo(MagratheaRunStatus.DONE);
        return dto;
    }
}
