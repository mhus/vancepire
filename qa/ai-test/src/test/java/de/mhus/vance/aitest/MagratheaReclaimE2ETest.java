package de.mhus.vance.aitest;

import static org.assertj.core.api.Assertions.assertThat;

import com.mongodb.client.model.Filters;
import com.mongodb.client.model.Updates;
import de.mhus.vance.api.magrathea.MagratheaProcessDto;
import de.mhus.vance.api.magrathea.MagratheaRunStatus;
import de.mhus.vance.api.magrathea.MagratheaTaskStatus;
import de.mhus.vance.brain.VanceBrainApplication;
import de.mhus.vance.brain.magrathea.MagratheaReclaimScanner;
import de.mhus.vance.brain.magrathea.MagratheaWorkflowService;
import de.mhus.vance.brain.project.ProjectLifecycleService;
import de.mhus.vance.shared.document.DocumentService;
import de.mhus.vance.shared.magrathea.MagratheaDebugSetup;
import de.mhus.vance.shared.magrathea.MagratheaRunBinding;
import de.mhus.vance.shared.permission.WriteActor;
import de.mhus.vance.shared.magrathea.MagratheaStateProjector;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.bson.Document;
import org.bson.conversions.Bson;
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
 * End-to-end test for the Magrathea reclaim scanner (plan W10).
 *
 * <p>Simulates server-crash by directly hijacking a CLAIMED task row in
 * Mongo: pre-claim it onto a fictitious "gone-instance" with a stale
 * {@code claimedAt} and {@code runStatus = null} (sync-stuck shape),
 * then trigger the reclaim scanner manually. Asserts the task is
 * re-queued and ultimately re-claimed by the live server, advancing to
 * the terminal state.
 */
@SpringBootTest(
        classes = VanceBrainApplication.class,
        webEnvironment = SpringBootTest.WebEnvironment.DEFINED_PORT)
@ActiveProfiles("aitest")
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@Tag("it")
class MagratheaReclaimE2ETest {

    private static final String TENANT = "acme";
    private static final String PROJECT_ID = "giant-slingshot";
    private static final String WORKFLOW_NAME = "reclaim-target";

    private static final String YAML = """
            description: Reclaim-target workflow (Magrathea W10 ai-test)
            start: end
            states:
              end:
                type: terminal
                outcome: success
                result:
                  branch: completed
            """;

    @Autowired private MongoTemplate mongo;
    @Autowired private DocumentService documentService;
    @Autowired private MagratheaWorkflowService workflowService;
    @Autowired private MagratheaStateProjector projector;
    @Autowired private MagratheaReclaimScanner reclaimScanner;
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
                "_vance/workflows/" + WORKFLOW_NAME + ".yaml",
                "Reclaim-target", List.of("magrathea", "ai-test"),
                YAML, "ai-test", WriteActor.SYSTEM);
    }

    @Test
    void stale_claimed_task_is_reclaimed_and_re_executed() throws Exception {
        // Simulate a gone-instance claim: status=CLAIMED with a stale claimedAt +
        // claimedBy=gone-instance and runStatus=null — the synchronously-stuck
        // shape the reclaim scanner targets.
        String runId = startAndHijack(null);

        // Manually invoke the scanner — its scheduled pass is 60s, we
        // don't want the test to wait that long.
        reclaimScanner.scan();

        // The reclaim should have re-set status to PENDING with
        // claimedBy unset; subsequent claim scanner picks it up and
        // the terminal executor finishes the run.
        boolean terminal = pollUntil(Duration.ofSeconds(30), () -> {
            Optional<MagratheaProcessDto> snap = projector.project(TENANT, PROJECT_ID, runId);
            return snap.isPresent() && snap.get().getStatus() == MagratheaRunStatus.DONE;
        });
        assertThat(terminal).isTrue();

        MagratheaProcessDto dto = projector.project(TENANT, PROJECT_ID, runId).orElseThrow();
        assertThat(dto.getResult()).containsEntry("branch", "completed");

        // attemptCount should have been incremented by the reclaim.
        Document finalTask = mongo.getCollection("magrathea_tasks").find(
                Filters.eq("workflowRunId", runId)).first();
        assertThat(finalTask).isNotNull();
        assertThat(finalTask.getInteger("attemptCount")).isGreaterThanOrEqualTo(1);
    }

    @Test
    void exhausted_attempts_fail_terminally_with_technical_error() throws Exception {
        // Force attemptCount to 3 (== MAX_CLAIM_ATTEMPTS) on top of the stale
        // CLAIMED shape — the scanner will then fail terminally.
        String runId = startAndHijack(Updates.set("attemptCount", 3));

        reclaimScanner.scan();

        boolean terminal = pollUntil(Duration.ofSeconds(15), () -> {
            Optional<MagratheaProcessDto> snap = projector.project(TENANT, PROJECT_ID, runId);
            // Not "no longer RUNNING": the run reads PAUSED until the reclaim
            // layer's verdict is journalled.
            return snap.isPresent()
                    && (snap.get().getStatus() == MagratheaRunStatus.FAILED
                            || snap.get().getStatus() == MagratheaRunStatus.DONE);
        });
        assertThat(terminal).isTrue();

        MagratheaProcessDto dto = projector.project(TENANT, PROJECT_ID, runId).orElseThrow();
        // The terminal state never ran — the run failed at the reclaim layer.
        assertThat(dto.getStatus()).isEqualTo(MagratheaRunStatus.FAILED);
    }

    /**
     * Start a run and put its task into the shape a crashed server leaves behind.
     *
     * <p>The target workflow is a single terminal state and would complete in
     * milliseconds, so the run is started with a breakpoint on that state: its
     * task is written as {@code HELD}, which no executor claims. Without it the
     * test races the executor, and a run that finished anyway reads
     * {@code DONE} where {@code FAILED} is expected.
     *
     * @param extra additional updates applied together with the stale-claim shape
     * @return the run id whose task is now pinned as claimed by a dead server
     */
    private String startAndHijack(@Nullable Bson extra) {
        String runId = workflowService.start(
                TENANT, PROJECT_ID, WORKFLOW_NAME, Map.of(), "ai-test",
                null, null, MagratheaRunBinding.headless(),
                MagratheaDebugSetup.of(false, List.of("end")));
        Bson staleClaim = Updates.combine(
                Updates.set("status", MagratheaTaskStatus.CLAIMED.name()),
                Updates.set("claimedBy", "gone-instance"),
                Updates.set("claimedAt",
                        java.util.Date.from(Instant.now().minusSeconds(600))),
                Updates.unset("runStatus"),
                Updates.unset("heartbeatAt"),
                Updates.inc("version", 1L));
        if (extra != null) {
            staleClaim = Updates.combine(staleClaim, extra);
        }
        Document pinned = mongo.getCollection("magrathea_tasks").findOneAndUpdate(
                Filters.and(
                        Filters.eq("workflowRunId", runId),
                        Filters.eq("status", MagratheaTaskStatus.HELD.name())),
                staleClaim);
        assertThat(pinned).as("the held task of run %s", runId).isNotNull();
        return runId;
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
