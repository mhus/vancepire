package de.mhus.vance.aitest;

import static org.assertj.core.api.Assertions.assertThat;

import com.mongodb.client.model.Filters;
import de.mhus.vance.brain.execution.ExecutionOwner;
import de.mhus.vance.brain.execution.ExecutionRegistryEntry;
import de.mhus.vance.brain.execution.ExecutionRegistryService;
import de.mhus.vance.brain.execution.ExecutionStatus;
import de.mhus.vance.brain.tools.ToolDispatcher;
import de.mhus.vance.toolpack.ToolInvocationContext;
import java.time.Duration;
import java.util.Map;
import org.bson.Document;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

/**
 * E2E probe for the cross-side execution registry, no LLM involved.
 *
 * <p>Two scenarios:
 * <ol>
 *   <li>{@link #footSpawn_appearsInBrainRegistry()} — a foot-side
 *       {@code client_exec_run} pushes an {@code EXEC_EVENT}/STARTED
 *       frame to the brain, the registry indexes it as a foot-owned
 *       entry, the {@code ENDED} frame transitions it to
 *       {@code COMPLETED}. Validates the foot→brain WS push path.</li>
 *   <li>{@link #runnerSpawn_thenExecKillTool_routesViaRegistry()} —
 *       a brain-side {@code exec_run} writes an entry into the
 *       registry directly; the {@code exec_kill} tool routes through
 *       {@code ExecutionRouter} → {@code RunnerJobs} → registry
 *       transition to {@code KILLED}. Validates the runner
 *       routing branch.</li>
 * </ol>
 *
 * <p>Phase 3 covers the third leaf — {@code exec_kill} on a foot-owned
 * job, routed back through {@code CLIENT_TOOL_INVOKE} to the foot.
 *
 * <p>No API key required.
 */
@Tag("it")
class ExecutionRegistryE2ETest extends AbstractAiTest {

    /**
     * Drives {@code client_exec_run} on purpose — with an allow-list that
     * names exactly the commands it uses, rather than switching the gate
     * off wholesale.
     */
    @Override
    protected String footPolicyResource() {
        return "permissions-exec-echo.yaml";
    }

    private static final String PROJECT = "instant-hole";

    @Autowired
    private ToolDispatcher toolDispatcher;

    @Autowired
    private ExecutionRegistryService executionRegistry;

    /**
     * Two phases in one method — the foot subprocess + brain context
     * are PER_CLASS; rebinding the same session twice is not what we
     * want to exercise here.
     */
    @Test
    void registry_observesFootSpawnAndRoutesBrainKill() throws Exception {
        ToolInvocationContext ctx = bootstrap();

        // ── Phase 1: foot spawn round-trips through EXEC_EVENT ─────

        Map<String, Object> footSpawn = toolDispatcher.invoke(
                "client_exec_run", Map.of("command", "echo hello; sleep 1; echo bye", "waitMs", 50), ctx);
        String footExecutionId = (String) footSpawn.get("id");
        assertThat(footExecutionId).as("client_exec_run must return job id").isNotBlank();

        boolean inRegistry = pollUntil(
                Duration.ofSeconds(10),
                () -> executionRegistry.find(footExecutionId).isPresent());
        assertThat(inRegistry)
                .as(
                        "foot-spawned '%s' must reach the brain registry " + "via EXEC_EVENT/STARTED within 10s",
                        footExecutionId)
                .isTrue();

        ExecutionRegistryEntry footEntry =
                executionRegistry.find(footExecutionId).orElseThrow();
        assertThat(footEntry.owner())
                .as("foot-spawned jobs are owned by the foot connection")
                .isInstanceOf(ExecutionOwner.Foot.class);
        assertThat(footEntry.tenantId()).isEqualTo(TENANT);
        assertThat(footEntry.projectId()).isEqualTo(PROJECT);
        assertThat(footEntry.sessionId()).isEqualTo(ctx.sessionId());

        boolean completedInRegistry = pollUntil(Duration.ofSeconds(10), () -> {
            ExecutionRegistryEntry e = executionRegistry.find(footExecutionId).orElse(null);
            return e != null && e.status() == ExecutionStatus.COMPLETED;
        });
        assertThat(completedInRegistry)
                .as("foot's EXEC_EVENT/ENDED must transition the entry " + "to COMPLETED within 10s of process exit")
                .isTrue();
        assertThat(executionRegistry.find(footExecutionId).orElseThrow().exitCode())
                .as("a clean shell exit reports exitCode=0")
                .isEqualTo(0);

        // ── Phase 2: brain spawn + exec_kill via registry routing ──

        // runner_exec_run is the explicit runner backend — the job outlives
        // its waitMs, so the brain registers it in the cross-side registry
        // as a Runner-owned entry. (The generic exec_run wrapper would route
        // to CLIENT here, because WorkTargetService defaults to CLIENT
        // whenever a Foot is bound to the session — which this test's
        // Phase 1 established — so we target the runner backend directly.)
        Map<String, Object> spawn =
                toolDispatcher.invoke("runner_exec_run", Map.of("command", "sleep 30", "waitMs", 200), ctx);
        String executionId = (String) spawn.get("id");
        assertThat(executionId).isNotBlank();
        assertThat(spawn).containsEntry("status", "RUNNING");

        ExecutionRegistryEntry brainEntry = executionRegistry.find(executionId).orElseThrow();
        assertThat(brainEntry.owner())
                .as("runner-spawned jobs are owned by the runner")
                .isEqualTo(new ExecutionOwner.Runner(InProcessRunner.RUNNER_ID));
        assertThat(brainEntry.status()).isEqualTo(ExecutionStatus.RUNNING);
        assertThat(brainEntry.sessionId()).isEqualTo(ctx.sessionId());

        // runner_exec_kill kills the job on the runner and the registry
        // transitions to KILLED. (Same reason as the spawn above: the
        // generic exec_kill wrapper would route to the Foot with a client
        // bound, so we kill via the runner backend.)
        Map<String, Object> killReply = toolDispatcher.invoke("runner_exec_kill", Map.of("id", executionId), ctx);
        assertThat(killReply)
                .as("exec_kill should return killed=true for a still-running runner job")
                .containsEntry("killed", true);

        boolean killedInRegistry = pollUntil(Duration.ofSeconds(5), () -> {
            ExecutionRegistryEntry e = executionRegistry.find(executionId).orElse(null);
            return e != null && e.status() == ExecutionStatus.KILLED;
        });
        assertThat(killedInRegistry)
                .as("registry must reflect KILLED within 5s of exec_kill returning")
                .isTrue();

        // ── Phase 3: foot spawn + exec_kill routed back to the foot ──
        // Validates the third routing leaf (foot-owned job killed via
        // brain registry → CLIENT_TOOL_INVOKE → foot's client_exec_kill).

        Map<String, Object> footLong =
                toolDispatcher.invoke("client_exec_run", Map.of("command", "sleep 30", "waitMs", 200), ctx);
        String footLongId = (String) footLong.get("id");
        assertThat(footLongId).isNotBlank();
        assertThat(footLong).containsEntry("status", "RUNNING");

        boolean footEntryKnown = pollUntil(
                Duration.ofSeconds(5), () -> executionRegistry.find(footLongId).isPresent());
        assertThat(footEntryKnown).isTrue();

        Map<String, Object> footKillReply = toolDispatcher.invoke("exec_kill", Map.of("id", footLongId), ctx);
        assertThat(footKillReply)
                .as("exec_kill must round-trip CLIENT_TOOL_INVOKE → foot → reply " + "and return killed=true")
                .containsEntry("killed", true);

        boolean footKilled = pollUntil(Duration.ofSeconds(5), () -> {
            ExecutionRegistryEntry e = executionRegistry.find(footLongId).orElse(null);
            return e != null && e.status() == ExecutionStatus.KILLED;
        });
        assertThat(footKilled)
                .as("foot's EXEC_EVENT/ENDED must transition the entry "
                        + "to KILLED within 5s of the routed exec_kill")
                .isTrue();
    }

    /**
     * Drive {@code /connect} + {@code /session-create} via the foot
     * subprocess so the foot's tool-pack registration runs, then build
     * a tool-invocation context whose {@code sessionId} matches the
     * one the foot is bound to. {@code client_exec_*} tools route via
     * that sessionId.
     */
    private ToolInvocationContext bootstrap() throws Exception {
        String chatProcessId = connectAndCreateSession(PROJECT);
        Document chat = findOne("think_processes", Filters.eq("_id", new org.bson.types.ObjectId(chatProcessId)));
        assertThat(chat).as("chat-process doc").isNotNull();
        String sessionId = chat.getString("sessionId");
        assertThat(sessionId).isNotBlank();
        return new ToolInvocationContext(TENANT, PROJECT, sessionId, chatProcessId, /*userId*/ null);
    }
}
