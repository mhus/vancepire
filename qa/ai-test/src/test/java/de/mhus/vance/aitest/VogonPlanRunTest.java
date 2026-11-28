package de.mhus.vance.aitest;

import static org.assertj.core.api.Assertions.assertThat;

import de.mhus.vance.api.magrathea.MagratheaRunStatus;
import de.mhus.vance.brain.VanceBrainApplication;
import de.mhus.vance.brain.thinkengine.ThinkEngineService;
import de.mhus.vance.brain.vogon.VogonEngine;
import de.mhus.vance.shared.magrathea.MagratheaStateProjector;
import de.mhus.vance.shared.permission.WriteActor;
import de.mhus.vance.shared.session.SessionService;
import de.mhus.vance.shared.thinkprocess.ThinkProcessDocument;
import de.mhus.vance.shared.thinkprocess.ThinkProcessService;
import de.mhus.vance.shared.user.UserService;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.Map;
import org.bson.Document;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

/**
 * Vogon end to end, without a model: a plan document is started as a
 * process, runs on the workflow machinery, and reports back.
 *
 * <p>The plan is deliberately model-free — two conditions and a terminal.
 * What is under test is the seam the merge introduced (process → run →
 * process), not anything an agent does inside it; a test that needed a
 * model to show the seam works would be proving two things at once.
 *
 * <p>Covers: the process starts a run and remembers its id; the run
 * advances without waiting on the claim scanner; {@code enterCounter}
 * counts and {@code resetCounters} clears; and reaching a terminal closes
 * the owning process as DONE.
 */
@SpringBootTest(
        classes = {VanceBrainApplication.class, ScriptedAiProvider.class},
        webEnvironment = SpringBootTest.WebEnvironment.DEFINED_PORT)
@ActiveProfiles("aitest")
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@Tag("it")
class VogonPlanRunTest {

    private static final String TENANT = "acme";
    private static final String TEST_PROJECT = "_tenant";
    private static final String USERNAME = "wile.coyote";
    private static final String PLAN_PATH = "_vance/workflows/counted-loop.yaml";

    /**
     * Enters {@code work} three times, then leaves. No agent, no tools —
     * the loop bound is the whole point.
     */
    private static final String PLAN_YAML = """
            description: counts its own rounds and stops

            start: setup

            states:
              setup:
                type: condition_task
                resetCounters: [rounds]
                transitions:
                  - else: work

              work:
                type: condition_task
                enterCounter: rounds
                transitions:
                  - if: "#state['rounds'] >= 3"
                    to: done
                  - else: work

              done:
                type: terminal
                outcome: success
                result:
                  rounds: "${state.rounds}"
            """;

    @Autowired private de.mhus.vance.shared.document.DocumentService documentService;
    @Autowired private SessionService sessionService;
    @Autowired private UserService userService;
    @Autowired private ThinkProcessService thinkProcessService;
    @Autowired private ThinkEngineService thinkEngineService;
    @Autowired private MagratheaStateProjector projector;

    @DynamicPropertySource
    static void mongoProperties(DynamicPropertyRegistry registry) {
        AbstractAiTest.wipeAiTestArtifacts();
        MongoFixture.start();
        registry.add("spring.mongodb.uri", MongoFixture::uri);
        registry.add("spring.mongodb.database", () -> MongoFixture.DATABASE);
    }

    @Test
    void aPlanStartedAsAProcessRunsToItsTerminalAndClosesTheProcess() throws Exception {
        documentService.createText(
                TENANT, TEST_PROJECT, PLAN_PATH,
                /*title*/ null, /*tags*/ null, PLAN_YAML,
                /*createdBy*/ null, WriteActor.SYSTEM);

        var user = userService.findByTenantAndName(TENANT, USERNAME).orElseThrow();
        var session = sessionService.create(
                TENANT, user.getId(), TEST_PROJECT,
                "vogon-plan-run-test", "default", "ai-test", null);

        Map<String, Object> engineParams = new LinkedHashMap<>();
        engineParams.put(VogonEngine.PARAM_WORKFLOW_PATH, PLAN_PATH);

        ThinkProcessDocument vogon = thinkProcessService.create(
                TENANT, TEST_PROJECT, session.getSessionId(),
                "vogon-plan-run",
                VogonEngine.NAME, VogonEngine.VERSION,
                "Plan run", "Run the counted loop.",
                /*parentProcessId*/ null,
                engineParams,
                /*recipeName*/ null,
                /*promptOverride*/ null,
                /*promptMode*/ null,
                /*allowedTools*/ null);
        thinkEngineService.start(vogon);

        // The run id is written back onto the process — the only link
        // between the owning process and the plan below it.
        boolean started = AbstractAiTest.pollUntil(Duration.ofSeconds(30),
                () -> runIdOf(vogon.getId()) != null);
        assertThat(started)
                .as("VogonEngine.start must record the run id on the process")
                .isTrue();
        String runId = runIdOf(vogon.getId());

        // No model and no waiting: with the local dispatch every state is
        // handed straight to the lane instead of sitting out a scan.
        boolean finished = AbstractAiTest.pollUntil(Duration.ofSeconds(60), () ->
                projector.projectStatus(TENANT, TEST_PROJECT, runId)
                        == MagratheaRunStatus.DONE);
        assertThat(finished).as("the run should reach DONE").isTrue();

        var run = projector.project(TENANT, TEST_PROJECT, runId).orElseThrow();
        // Compared numerically, not by box type: the journal round-trip
        // narrows a small long back to an Integer, and a counter's width
        // is nothing a plan can observe — SpEL and ${…} read both alike.
        assertThat(run.getVars().get("rounds"))
                .as("the loop must have been entered exactly three times")
                .isInstanceOfSatisfying(Number.class,
                        n -> assertThat(n.longValue()).isEqualTo(3L));

        // And the process that owns it ends with it.
        boolean closed = AbstractAiTest.pollUntil(Duration.ofSeconds(30), () -> {
            ThinkProcessDocument fresh =
                    thinkProcessService.findById(vogon.getId()).orElse(null);
            return fresh != null && "CLOSED".equals(String.valueOf(fresh.getStatus()));
        });
        assertThat(closed).as("the owning process should close with its run").isTrue();
        assertThat(String.valueOf(
                thinkProcessService.findById(vogon.getId()).orElseThrow().getCloseReason()))
                .isEqualTo("DONE");
    }

    /**
     * A spawn that cannot work does not leave a process standing IDLE.
     *
     * <p>Which spawns those are narrowed when the task became a message:
     * a Vogon that was told nothing yet is <em>unfinished</em>, not broken
     * — the message pushed after {@code start()} returns can still name the
     * plan, so the engine waits (see the sibling test below). Broken is a
     * plan that <em>was</em> declared and does not resolve: a typo in
     * {@code workflow:}, or a plan document that does not parse. No message
     * makes that name exist, so the spawn fails at once and the process is
     * closed — {@code vogon-engine.md} §2, "kein Prozess, der ewig idle
     * steht".
     */
    @Test
    void aProcessWhosePlanCannotBeResolvedDoesNotLingerAsAnIdleShell() throws Exception {
        var user = userService.findByTenantAndName(TENANT, USERNAME).orElseThrow();
        var session = sessionService.create(
                TENANT, user.getId(), TEST_PROJECT,
                "vogon-no-plan-test", "default", "ai-test", null);

        Map<String, Object> engineParams = new LinkedHashMap<>();
        engineParams.put(VogonEngine.PARAM_WORKFLOW, "no-such-plan-here");

        ThinkProcessDocument vogon = thinkProcessService.create(
                TENANT, TEST_PROJECT, session.getSessionId(),
                "vogon-no-plan",
                VogonEngine.NAME, VogonEngine.VERSION,
                "No plan", "Nothing to run.",
                null, engineParams, null, null, null, null);

        try {
            thinkEngineService.start(vogon);
        } catch (RuntimeException expected) {
            // The engine refuses and says why; what matters is what it
            // leaves behind — not an idle shell nobody will ever close.
        }

        boolean closed = AbstractAiTest.pollUntil(Duration.ofSeconds(30), () -> {
            ThinkProcessDocument fresh =
                    thinkProcessService.findById(vogon.getId()).orElse(null);
            return fresh != null && "CLOSED".equals(String.valueOf(fresh.getStatus()));
        });
        assertThat(closed)
                .as("a declared plan that does not resolve must close the process, not idle it")
                .isTrue();
    }

    /**
     * The other half of the same rule: nothing declared at all is the
     * intake window, not a failure.
     *
     * <p>{@code SpawnActionExecutor} pushes the task message <em>after</em>
     * {@code start()} returns, so reading it there would mean reading
     * something that is not there yet. The engine goes IDLE and the message
     * begins the run. Pinning it here keeps the test above from being read
     * as "any Vogon without {@code workflow:} closes" — it does not, and
     * closing it would break every spawn whose plan is named in prose.
     */
    @Test
    void aProcessThatDeclaresNothingWaitsForItsTaskMessage() throws Exception {
        var user = userService.findByTenantAndName(TENANT, USERNAME).orElseThrow();
        var session = sessionService.create(
                TENANT, user.getId(), TEST_PROJECT,
                "vogon-intake-window-test", "default", "ai-test", null);

        ThinkProcessDocument vogon = thinkProcessService.create(
                TENANT, TEST_PROJECT, session.getSessionId(),
                "vogon-intake-window",
                VogonEngine.NAME, VogonEngine.VERSION,
                "No plan yet", "Nothing to run.",
                null, new LinkedHashMap<>(), null, null, null, null);
        thinkEngineService.start(vogon);

        boolean idle = AbstractAiTest.pollUntil(Duration.ofSeconds(15), () -> {
            ThinkProcessDocument fresh =
                    thinkProcessService.findById(vogon.getId()).orElse(null);
            return fresh != null && "IDLE".equals(String.valueOf(fresh.getStatus()));
        });
        assertThat(idle).as("a Vogon with nothing declared waits for its task").isTrue();
        assertThat(runIdOf(vogon.getId()))
                .as("and it has not started a run behind that wait")
                .isNull();
    }

    /** Read through the owning service — the process document is its data. */
    private String runIdOf(String processId) {
        return thinkProcessService.findById(processId)
                .map(ThinkProcessDocument::getEngineParams)
                .map(p -> p.get(VogonEngine.PARAM_RUN_ID))
                .filter(String.class::isInstance)
                .map(String.class::cast)
                .orElse(null);
    }
}
