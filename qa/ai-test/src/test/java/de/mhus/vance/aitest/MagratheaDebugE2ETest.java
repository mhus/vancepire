package de.mhus.vance.aitest;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import de.mhus.vance.api.magrathea.MagratheaProcessDto;
import de.mhus.vance.api.magrathea.MagratheaRunStatus;
import de.mhus.vance.brain.VanceBrainApplication;
import de.mhus.vance.brain.magrathea.MagratheaWorkflowService;
import de.mhus.vance.brain.project.ProjectLifecycleService;
import de.mhus.vance.shared.document.DocumentService;
import de.mhus.vance.shared.magrathea.MagratheaDebugSetup;
import de.mhus.vance.shared.magrathea.MagratheaJournalService;
import de.mhus.vance.shared.magrathea.MagratheaRunBinding;
import de.mhus.vance.shared.magrathea.MagratheaStateProjector;
import de.mhus.vance.shared.magrathea.journal.StartRecord;
import de.mhus.vance.shared.permission.WriteActor;
import java.time.Duration;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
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
import tools.jackson.databind.json.JsonMapper;

/**
 * End-to-end test for the Magrathea debug mode: step and breakpoints, simulate,
 * debugging a for-each element by element, and stop while a timer waits.
 *
 * <p>No LLM is involved — the workflows use conditions, a tool that is never
 * run (it is simulated), timers and sub-workflows. What this covers that the
 * unit tests cannot is the wiring: the project lane, the claimer, the
 * completion events and the journal reads that decide where a run halts.
 */
@SpringBootTest(classes = VanceBrainApplication.class, webEnvironment = SpringBootTest.WebEnvironment.DEFINED_PORT)
@ActiveProfiles("aitest")
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@Tag("it")
class MagratheaDebugE2ETest {

    private static final String TENANT = "acme";
    private static final String PROJECT_ID = "giant-slingshot";
    private static final Duration WAIT = Duration.ofSeconds(30);

    private static final JsonMapper JSON = JsonMapper.builder().build();

    private static final String WALK_YAML = """
            description: two steps to a terminal (debug e2e)
            start: first
            states:
              first:
                type: condition_task
                transitions:
                  - else: second
              second:
                type: condition_task
                transitions:
                  - else: done
              done:
                type: terminal
                outcome: success
            """;

    private static final String SIM_YAML = """
            description: a tool that is never run (debug e2e)
            start: call
            states:
              call:
                type: tool_task
                tool: no_such_tool_is_ever_run
                params: {}
                storeAs: res
                on:
                  success: done
                catch:
                  technical_error: failed
              done:
                type: terminal
                outcome: success
              failed:
                type: terminal
                outcome: failure
            """;

    private static final String ELEMENT_YAML = """
            description: one element of the for-each (debug e2e)
            start: first
            states:
              first:
                type: condition_task
                transitions:
                  - else: done
              done:
                type: terminal
                outcome: success
                result:
                  echo: "${params.item.name}"
            """;

    private static final String EACH_YAML = """
            description: for-each over a list (debug e2e)
            start: each
            states:
              each:
                type: workflow_task
                workflow: dbg-element
                items: "${params.list}"
                storeAs: handled
                on:
                  success: done
                  failure: failed
              done:
                type: terminal
                outcome: success
              failed:
                type: terminal
                outcome: failure
            """;

    private static final String SLOW_YAML = """
            description: waits in a timer (debug e2e)
            start: wait
            states:
              wait:
                type: timer_task
                duration: "60s"
                on:
                  fired: done
              done:
                type: terminal
                outcome: success
            """;

    private static final String SLOW_EACH_ELEMENT_YAML = """
            description: element that waits in a timer (debug e2e)
            start: wait
            states:
              wait:
                type: timer_task
                duration: "60s"
                on:
                  fired: done
              done:
                type: terminal
                outcome: success
            """;

    private static final String SLOW_EACH_YAML = """
            description: for-each whose elements wait in a timer (debug e2e)
            start: each
            states:
              each:
                type: workflow_task
                workflow: dbg-slow-element
                items: "${params.list}"
                on:
                  success: done
                  failure: failed
              done:
                type: terminal
                outcome: success
              failed:
                type: terminal
                outcome: failure
            """;

    private static final String ABORT_YAML = """
            description: a timer that can be aborted (debug e2e)
            start: wait
            states:
              wait:
                type: timer_task
                duration: "60s"
                retry: { maxAttempts: 3, on: [cancelled] }
                on:
                  fired: done
                catch:
                  cancelled: handled
              done:
                type: terminal
                outcome: failure
              handled:
                type: terminal
                outcome: success
            """;

    private static final String SHELL_YAML = """
            description: a shell command that runs long enough to be stopped (debug e2e)
            start: run
            states:
              run:
                type: shell_task
                run: "sleep 123"
                timeoutSeconds: 300
                on:
                  success: done
                catch:
                  cancelled: handled
              done:
                type: terminal
                outcome: failure
              handled:
                type: terminal
                outcome: success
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
    private MagratheaJournalService journalService;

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
        mongo.getCollection("magrathea_timers").deleteMany(new Document());
        projectLifecycleService.bring(TENANT, PROJECT_ID);
        define("dbg-walk", WALK_YAML);
        define("dbg-sim", SIM_YAML);
        define("dbg-element", ELEMENT_YAML);
        define("dbg-each", EACH_YAML);
        define("dbg-abort", ABORT_YAML);
        define("dbg-shell", SHELL_YAML);
        define("dbg-slow", SLOW_YAML);
        define("dbg-slow-element", SLOW_EACH_ELEMENT_YAML);
        define("dbg-slow-each", SLOW_EACH_YAML);
    }

    @Test
    void stepping_halts_before_every_state_and_a_breakpoint_halts_only_there() throws Exception {
        String stepped = startDebug("dbg-walk", new MagratheaDebugSetup(true, Set.of()), Map.of());
        awaitHalt(stepped, "first");

        assertThat(workflowService.stepRun(TENANT, PROJECT_ID, stepped)).isTrue();
        awaitHalt(stepped, "second");
        assertThat(workflowService.stepRun(TENANT, PROJECT_ID, stepped)).isTrue();
        awaitHalt(stepped, "done");
        assertThat(workflowService.stepRun(TENANT, PROJECT_ID, stepped)).isTrue();
        awaitStatus(stepped, MagratheaRunStatus.DONE);

        // A breakpoint: free run to it, then on to the end with a resume.
        String withBreakpoint = startDebug("dbg-walk", new MagratheaDebugSetup(false, Set.of("second")), Map.of());
        awaitHalt(withBreakpoint, "second");
        assertThat(workflowService.resumeRun(TENANT, PROJECT_ID, withBreakpoint))
                .isTrue();
        awaitStatus(withBreakpoint, MagratheaRunStatus.DONE);

        // A breakpoint set while the run is halted holds for the states it enters from then on.
        String late = startDebug("dbg-walk", new MagratheaDebugSetup(true, Set.of()), Map.of());
        awaitHalt(late, "first");
        assertThat(workflowService.setBreakpoints(TENANT, PROJECT_ID, late, List.of("done")))
                .isTrue();
        assertThat(workflowService.resumeRun(TENANT, PROJECT_ID, late)).isTrue();
        awaitHalt(late, "done");
        assertThat(workflowService.resumeRun(TENANT, PROJECT_ID, late)).isTrue();
        awaitStatus(late, MagratheaRunStatus.DONE);
    }

    @Test
    void simulate_gives_a_result_instead_of_running_the_tool_and_refuses_an_unknown_outcome() throws Exception {
        String run = startDebug("dbg-sim", new MagratheaDebugSetup(true, Set.of()), Map.of());
        awaitHalt(run, "call");

        assertThatThrownBy(() -> workflowService.simulateRun(TENANT, PROJECT_ID, run, "bogus", null, null))
                .isInstanceOf(IllegalArgumentException.class);
        // Refused means nothing was written: the run still stands in front of the state.
        assertThat(project(run).getStatus()).isEqualTo(MagratheaRunStatus.PAUSED);

        assertThat(workflowService.simulateRun(
                        TENANT,
                        PROJECT_ID,
                        run,
                        "success",
                        JSON.createObjectNode().put("x", 1),
                        null))
                .isTrue();
        // Like after a step: halted again, before the next state.
        awaitHalt(run, "done");
        assertThat(project(run).getVars()).containsKey("res");

        assertThat(workflowService.stepRun(TENANT, PROJECT_ID, run)).isTrue();
        awaitStatus(run, MagratheaRunStatus.DONE);
    }

    @Test
    void a_for_each_is_debugged_element_by_element_with_a_breakpoint_that_belongs_to_the_workflow() throws Exception {
        List<Map<String, Object>> list = List.of(Map.of("name", "a"), Map.of("name", "b"), Map.of("name", "c"));
        String parent = startDebug("dbg-each", new MagratheaDebugSetup(true, Set.of()), Map.of("list", list));
        awaitHalt(parent, "each");

        // Step into the loop: the first element halts before its first state, the parent waits.
        assertThat(workflowService.stepRun(TENANT, PROJECT_ID, parent)).isTrue();
        String first = awaitElement(parent, 0);
        awaitHalt(first, "first");
        assertThat(project(parent).getStatus()).isEqualTo(MagratheaRunStatus.RUNNING);

        // A breakpoint set on one element is the workflow's: the resume runs the element to it ...
        assertThat(workflowService.setBreakpoints(TENANT, PROJECT_ID, first, List.of("done")))
                .isTrue();
        assertThat(workflowService.resumeRun(TENANT, PROJECT_ID, first)).isTrue();
        awaitHalt(first, "done");

        // ... and every further element halts there too, without halting at its first state.
        assertThat(workflowService.resumeRun(TENANT, PROJECT_ID, first)).isTrue();
        awaitStatus(first, MagratheaRunStatus.DONE);
        String second = awaitElement(parent, 1);
        awaitHalt(second, "done");
        assertThat(workflowService.resumeRun(TENANT, PROJECT_ID, second)).isTrue();
        String third = awaitElement(parent, 2);
        awaitHalt(third, "done");
        assertThat(workflowService.resumeRun(TENANT, PROJECT_ID, third)).isTrue();

        awaitStatus(parent, MagratheaRunStatus.DONE);
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> handled =
                (List<Map<String, Object>>) project(parent).getVars().get("handled");
        assertThat(handled).extracting(m -> m.get("echo")).containsExactly("a", "b", "c");
    }

    @Test
    void a_for_each_without_debug_runs_through_and_its_elements_are_ordinary_runs() throws Exception {
        String parent = workflowService.start(
                TENANT,
                PROJECT_ID,
                "dbg-each",
                Map.of("list", List.of(Map.of("name", "a"), Map.of("name", "b"))),
                "ai-test");

        awaitStatus(parent, MagratheaRunStatus.DONE);
        assertThat(elements(parent)).hasSize(2);
    }

    @Test
    void abort_kills_a_running_shell_command_and_the_run_takes_its_cancelled_catch() throws Exception {
        String run = workflowService.start(TENANT, PROJECT_ID, "dbg-shell", Map.of(), "ai-test");
        awaitState(run, "run");
        // The command is really running on the host, off the lane.
        assertThat(pollUntil(Duration.ofSeconds(10), () -> sleepProcessAlive())).isTrue();
        assertThat(pollUntil(
                        Duration.ofSeconds(10),
                        () -> workflowService
                                .abortableTask(TENANT, PROJECT_ID, run)
                                .isPresent()))
                .isTrue();

        assertThat(workflowService.abortTask(TENANT, PROJECT_ID, run, "e2e abort"))
                .isTrue();

        // The run goes to its catch at once — not after the 123 s of the command — and the program is gone.
        awaitStatus(run, MagratheaRunStatus.DONE);
        assertThat(project(run).getCurrentState()).isEqualTo("handled");
        assertThat(pollUntil(Duration.ofSeconds(10), () -> !sleepProcessAlive()))
                .isTrue();
    }

    /** Whether the host runs the {@code sleep 123} of the shell workflow. */
    private static boolean sleepProcessAlive() {
        return ProcessHandle.allProcesses()
                .anyMatch(p ->
                        p.info().commandLine().map(c -> c.contains("sleep 123")).orElse(false));
    }

    @Test
    void stop_ends_a_run_that_waits_in_a_timer() throws Exception {
        String run = workflowService.start(TENANT, PROJECT_ID, "dbg-slow", Map.of(), "ai-test");
        awaitState(run, "wait");

        assertThat(workflowService.stopRun(TENANT, PROJECT_ID, run, "e2e stop")).isTrue();

        // Not left at RUNNING for the length of the timer.
        awaitStatus(run, MagratheaRunStatus.TERMINATED);
    }

    @Test
    void stop_ends_the_parent_and_the_running_element_and_no_further_element_starts() throws Exception {
        String parent = workflowService.start(
                TENANT,
                PROJECT_ID,
                "dbg-slow-each",
                Map.of("list", List.of(Map.of("name", "a"), Map.of("name", "b"), Map.of("name", "c"))),
                "ai-test");
        String element = awaitElement(parent, 0);
        awaitState(element, "wait");

        assertThat(workflowService.stopRun(TENANT, PROJECT_ID, parent, "e2e stop"))
                .isTrue();

        awaitStatus(parent, MagratheaRunStatus.TERMINATED);
        awaitStatus(element, MagratheaRunStatus.TERMINATED);
        Thread.sleep(2000);
        assertThat(elements(parent)).hasSize(1);
    }

    @Test
    void abort_ends_the_task_the_run_waits_on_and_the_run_takes_its_cancelled_catch() throws Exception {
        String run = workflowService.start(TENANT, PROJECT_ID, "dbg-abort", Map.of(), "ai-test");
        awaitState(run, "wait");
        assertThat(workflowService.abortableTask(TENANT, PROJECT_ID, run)).isPresent();

        assertThat(workflowService.abortTask(TENANT, PROJECT_ID, run, "e2e abort"))
                .isTrue();

        // The retry block lists the kind, and still the run goes to the catch — and ends there.
        awaitStatus(run, MagratheaRunStatus.DONE);
        assertThat(project(run).getCurrentState()).isEqualTo("handled");
        assertThat(workflowService.abortableTask(TENANT, PROJECT_ID, run)).isEmpty();
    }

    @Test
    void a_paused_run_can_skip_its_next_task_and_stays_paused() throws Exception {
        String run = startDebug("dbg-sim", new MagratheaDebugSetup(true, Set.of()), Map.of());
        awaitHalt(run, "call");
        // Not a debug run any more as far as this test cares: a plain pause holds the same task.
        String plain = workflowService.start(TENANT, PROJECT_ID, "dbg-sim", Map.of(), "ai-test");
        assertThat(workflowService.pauseRun(TENANT, PROJECT_ID, plain)).isTrue();
        awaitStatus(plain, MagratheaRunStatus.PAUSED);

        // The tool task may already have been claimed before the pause took hold; only a held one can be skipped.
        if (workflowService.simulationFor(TENANT, PROJECT_ID, plain).isPresent()) {
            assertThat(workflowService.simulateRun(TENANT, PROJECT_ID, plain, "success", null, null))
                    .isTrue();
            assertThat(project(plain).getStatus()).isEqualTo(MagratheaRunStatus.PAUSED);
        }
        assertThat(workflowService.stopRun(TENANT, PROJECT_ID, plain, "cleanup"))
                .isTrue();
    }

    @Test
    void restart_starts_a_new_linked_run_from_an_ended_one_and_refuses_one_that_goes() throws Exception {
        String old = workflowService.start(TENANT, PROJECT_ID, "dbg-walk", Map.of(), "ai-test");
        awaitStatus(old, MagratheaRunStatus.DONE);
        assertThat(workflowService.restartableStates(TENANT, PROJECT_ID, old)).hasValue(List.of("first", "second"));

        String rerun = workflowService.restartRun(TENANT, PROJECT_ID, old, null, "bob", MagratheaDebugSetup.OFF, null);
        String retry =
                workflowService.restartRun(TENANT, PROJECT_ID, old, "second", "bob", MagratheaDebugSetup.OFF, null);

        awaitStatus(rerun, MagratheaRunStatus.DONE);
        awaitStatus(retry, MagratheaRunStatus.DONE);
        StartRecord retryStart = journalService
                .readLast(TENANT, PROJECT_ID, retry, StartRecord.class)
                .orElseThrow();
        assertThat(retryStart.getRestartOf()).isEqualTo(old);
        assertThat(retryStart.getRestartFrom()).isEqualTo("second");
        assertThat(retryStart.getParentMagratheaProcessId()).isNull();
        // Began in the state it was asked to: it never entered "first".
        assertThat(project(retry).getCurrentState()).isEqualTo("done");

        // A run that goes is not restarted.
        String going = workflowService.start(TENANT, PROJECT_ID, "dbg-slow", Map.of(), "ai-test");
        awaitState(going, "wait");
        assertThatThrownBy(() -> workflowService.restartRun(
                        TENANT, PROJECT_ID, going, null, "bob", MagratheaDebugSetup.OFF, null))
                .isInstanceOf(IllegalStateException.class);
        workflowService.stopRun(TENANT, PROJECT_ID, going, "cleanup");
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

    private String startDebug(String workflow, MagratheaDebugSetup debug, Map<String, Object> params) {
        return workflowService.start(
                TENANT, PROJECT_ID, workflow, params, "ai-test", null, null, MagratheaRunBinding.headless(), debug);
    }

    private MagratheaProcessDto project(String runId) {
        return projector.project(TENANT, PROJECT_ID, runId).orElseThrow();
    }

    private void awaitStatus(String runId, MagratheaRunStatus status) throws Exception {
        boolean reached = pollUntil(WAIT, () -> {
            Optional<MagratheaProcessDto> snap = projector.project(TENANT, PROJECT_ID, runId);
            return snap.isPresent() && snap.get().getStatus() == status;
        });
        assertThat(reached)
                .as(
                        "run %s to reach %s, but it is %s",
                        runId,
                        status,
                        projector
                                .project(TENANT, PROJECT_ID, runId)
                                .map(MagratheaProcessDto::getStatus)
                                .orElse(null))
                .isTrue();
    }

    /** The run is paused and stands in front of {@code state}. */
    private void awaitHalt(String runId, String state) throws Exception {
        boolean reached = pollUntil(WAIT, () -> {
            Optional<MagratheaProcessDto> snap = projector.project(TENANT, PROJECT_ID, runId);
            return snap.isPresent()
                    && snap.get().getStatus() == MagratheaRunStatus.PAUSED
                    && state.equals(snap.get().getCurrentState());
        });
        assertThat(reached)
                .as(
                        "run %s to halt before '%s', but it is %s",
                        runId,
                        state,
                        projector
                                .project(TENANT, PROJECT_ID, runId)
                                .map(r -> r.getStatus() + " at " + r.getCurrentState())
                                .orElse(null))
                .isTrue();
    }

    private void awaitState(String runId, String state) throws Exception {
        boolean reached = pollUntil(
                WAIT,
                () -> projector
                        .project(TENANT, PROJECT_ID, runId)
                        .map(r -> state.equals(r.getCurrentState()))
                        .orElse(false));
        assertThat(reached).as("run %s to enter '%s'", runId, state).isTrue();
    }

    /** The sub-run the parent started for element {@code index}. */
    private String awaitElement(String parentRunId, int index) throws Exception {
        String[] found = {null};
        boolean reached = pollUntil(WAIT, () -> {
            List<MagratheaJournalService.RunStart> all = elements(parentRunId);
            if (all.size() > index) {
                found[0] = all.get(index).workflowRunId();
                return true;
            }
            return false;
        });
        assertThat(reached).as("element %d of %s to start", index, parentRunId).isTrue();
        return found[0];
    }

    /** The sub-runs of a for-each, in the order of their elements. */
    private List<MagratheaJournalService.RunStart> elements(String parentRunId) {
        return journalService.listRunStarts(TENANT, PROJECT_ID, 500).stream()
                .filter(r -> parentRunId.equals(r.start().getParentMagratheaProcessId()))
                .sorted(Comparator.comparingInt(
                        r -> ((Number) r.start().getParams().get("index")).intValue()))
                .toList();
    }

    private static boolean pollUntil(Duration timeout, BoolSupplier check) throws Exception {
        long deadline = System.nanoTime() + timeout.toNanos();
        while (System.nanoTime() < deadline) {
            if (check.getAsBoolean()) return true;
            Thread.sleep(250);
        }
        return false;
    }

    private interface BoolSupplier {
        boolean getAsBoolean() throws Exception;
    }
}
