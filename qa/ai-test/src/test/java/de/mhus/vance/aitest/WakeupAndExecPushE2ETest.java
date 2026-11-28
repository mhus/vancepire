package de.mhus.vance.aitest;

import static org.assertj.core.api.Assertions.assertThat;

import com.mongodb.client.model.Filters;
import de.mhus.vance.api.thinkprocess.ProcessEventType;
import de.mhus.vance.api.thinkprocess.ThinkProcessStatus;
import de.mhus.vance.brain.tools.ToolDispatcher;
import de.mhus.vance.shared.thinkprocess.ThinkProcessService;
import de.mhus.vance.toolpack.ToolInvocationContext;
import java.time.Duration;
import java.util.Map;
import org.bson.Document;
import org.bson.conversions.Bson;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

/**
 * E2E probe for the wakeup-and-exec primitive (Phases 1–3 of
 * {@code planning/archive/wakeup-and-exec.md}). No LLM involved: tools are
 * invoked via {@link ToolDispatcher} and the chat-process is suspended
 * up-front so the engine never drains the pushed events into an LLM
 * turn. Assertions read straight from the {@code engine_messages}
 * collection where {@code EngineMessageRouter.dispatch} parks them.
 *
 * <p>Covered:
 * <ul>
 *   <li><b>wakeup_in</b> → the tick is <em>swallowed</em> because the
 *       owner is PAUSED (the deliberate gate in {@code WakeupRegistry},
 *       mirroring {@code ProcessEventEmitter.runTurnNow}); the delivery
 *       half lives in {@code WakeupRegistryTest} because no status
 *       delivers a wakeup without also running an engine turn.
 *       {@code wakeup_cancel} removes the pending entry.</li>
 *   <li><b>exec_run</b> natural completion → {@code EXEC_FINISHED}.</li>
 *   <li><b>exec_run + deadlineSeconds</b> watchdog-kill →
 *       {@code EXEC_TIMEOUT} with {@code killedAfterSeconds}.</li>
 *   <li><b>exec_check(extend|kill)</b> on a still-running job.</li>
 * </ul>
 *
 * No API key required — the brain context starts but the chat lane
 * is paused before any tool call would push something into its inbox.
 */
@Tag("it")
class WakeupAndExecPushE2ETest extends AbstractAiTest {

    /**
     * Pushes an exec event through the wakeup path — via
     * {@code client_exec_run("sleep 10")}, which the source only reveals at
     * runtime (the visible tool name here is {@code runner_exec_run}). Caught
     * by the IT lane when the sandbox default flipped, which is precisely
     * what that lane is for.
     */
    @Override
    protected String footPolicyResource() {
        return "permissions-exec-echo.yaml";
    }

    private static final String PROJECT = "instant-hole";

    @Autowired
    private ToolDispatcher toolDispatcher;

    @Autowired
    private ThinkProcessService thinkProcessService;

    @Test
    void wakeup_andExecPush_deliverEventsToOwnerInbox() throws Exception {
        ToolInvocationContext ctx = bootstrap();
        String owner = ctx.processId();

        // ── 1. wakeup_in on a PAUSED owner is swallowed at fire time ──
        //
        // The chat lane is paused for the whole test (see bootstrap()).
        // Since `fix(wakeup): drop scheduled wakeups for paused processes`
        // WakeupRegistry.fire re-reads the owner's status and drops the tick
        // for PAUSED / SUSPENDED / CLOSED — the same set
        // ProcessEventEmitter.runTurnNow gates on. That is deliberate: a
        // wakeup is a poll tick, and a tick whose moment has passed has no
        // value once nobody drains the inbox.
        //
        // There is therefore no process status that delivers a wakeup
        // *without* also running an engine turn, so asserting delivery here
        // would mean un-pausing the chat process and paying for a real LLM
        // turn — which this it-lane test must not do. The delivery half of
        // the contract is pinned by WakeupRegistryTest
        // (schedule_thenFire_dispatchesProcessEventViaRouter); the
        // router → engine_messages transport it would exercise is covered
        // end-to-end by steps 3–6 below, which travel the very same
        // EngineMessageRouter.dispatch path.

        Map<String, Object> wakeup = toolDispatcher.invoke(
                "wakeup_in", Map.of("seconds", 1, "label", "test-wakeup", "payload", Map.of("k", "v")), ctx);
        String correlationId = (String) wakeup.get("correlationId");
        assertThat(correlationId).as("wakeup_in must return a correlationId").isNotBlank();

        // Well past fireAt (+1s): nothing may have been queued for the
        // paused owner.
        Thread.sleep(2_500);
        boolean pausedLanded = mongo.getCollection("engine_messages")
                .find(Filters.and(
                        eventFilter(owner, ProcessEventType.SCHEDULED_WAKEUP),
                        Filters.eq("payload.correlationId", correlationId)))
                .iterator()
                .hasNext();
        assertThat(pausedLanded)
                .as("a wakeup whose owner is PAUSED must be dropped at fire "
                        + "time, not stacked in an inbox nobody drains "
                        + "— see brain.log on failure")
                .isFalse();

        // ── 2. wakeup_cancel removes the pending entry ──────────────
        // The registry is in-memory and has no read surface on the tool
        // side, so "the entry is gone" is asserted the only non-vacuous way
        // available end-to-end: the second cancel finds nothing to cancel.
        // (A "never delivered" assertion would be vacuous here — step 1 just
        // showed that a paused owner never receives a wakeup anyway.)

        Map<String, Object> toCancel =
                toolDispatcher.invoke("wakeup_in", Map.of("seconds", 30, "label", "cancel-me"), ctx);
        String cancelId = (String) toCancel.get("correlationId");

        Map<String, Object> cancelReply =
                toolDispatcher.invoke("wakeup_cancel", Map.of("correlationId", cancelId), ctx);
        assertThat(cancelReply)
                .as("cancelling a pending wakeup must report it was cancelled")
                .containsEntry("cancelled", true);

        Map<String, Object> secondCancel =
                toolDispatcher.invoke("wakeup_cancel", Map.of("correlationId", cancelId), ctx);
        assertThat(secondCancel)
                .as("the cancelled entry must be gone from the registry")
                .containsEntry("cancelled", false);

        // ── 3. exec_run natural completion pushes EXEC_FINISHED ─────

        Map<String, Object> quickRun = toolDispatcher.invoke(
                "runner_exec_run",
                // waitMs 0: the job is still running when the call returns, which is what enters it into
                // the registry — a job that ended inside the call needs no event.
                Map.of("command", "echo hello-vance", "waitMs", 0),
                ctx);
        String quickJobId = (String) quickRun.get("id");
        assertThat(quickJobId).isNotBlank();

        Document finished = pollForOne(
                "engine_messages",
                Filters.and(
                        eventFilter(owner, ProcessEventType.EXEC_FINISHED), Filters.eq("payload.jobId", quickJobId)),
                Duration.ofSeconds(10));
        assertThat(finished)
                .as("EXEC_FINISHED for quick job should arrive within 10s")
                .isNotNull();
        Document finishedPayload = finished.get("payload", Document.class);
        assertThat(finishedPayload.getString("status")).isEqualTo("COMPLETED");
        assertThat(finishedPayload.getInteger("exitCode")).isEqualTo(0);

        // ── 4. deadlineSeconds → watchdog kill pushes EXEC_TIMEOUT ──

        Map<String, Object> doomedRun = toolDispatcher.invoke(
                "runner_exec_run", Map.of("command", "sleep 10", "waitMs", 200, "deadlineSeconds", 1), ctx);
        String doomedJobId = (String) doomedRun.get("id");
        assertThat(doomedJobId).isNotBlank();

        Document timedOut = pollForOne(
                "engine_messages",
                Filters.and(
                        eventFilter(owner, ProcessEventType.EXEC_TIMEOUT), Filters.eq("payload.jobId", doomedJobId)),
                Duration.ofSeconds(10));
        assertThat(timedOut)
                .as("EXEC_TIMEOUT for deadline-exceeded job within 10s")
                .isNotNull();
        Document timedOutPayload = timedOut.get("payload", Document.class);
        assertThat(timedOutPayload.getString("status")).isEqualTo("KILLED");
        assertThat(timedOutPayload).containsKey("killedAfterSeconds");

        // ── 5. exec_check force-decision on running job ─────────────

        // exec_check (the extend/kill watchdog decision) is gone with the brain workspace; a
        // running runner job is ended with runner_exec_kill.
        Map<String, Object> longRun = toolDispatcher.invoke(
                "runner_exec_run", Map.of("command", "sleep 30", "waitMs", 0, "deadlineSeconds", 60), ctx);
        String longJobId = (String) longRun.get("id");

        Map<String, Object> killReply = toolDispatcher.invoke("runner_exec_kill", Map.of("id", longJobId), ctx);
        assertThat(killReply).containsEntry("killed", true);

        // The kill path also drains an EXEC_FINISHED (status=KILLED)
        // — we deliberately don't poll for it here because the chat
        // lane is suspended and the message will just sit in the
        // inbox like the others.

        // ── 6. foot client_exec_run + deadlineSeconds → EXEC_TIMEOUT ──
        // Validates that foot's watchdog kills the subprocess, the
        // ENDED frame carries timedOut=true, and brain's
        // ExecEventHandler dispatches an EXEC_TIMEOUT push to the
        // chat-process inbox via the propagated processId.

        Map<String, Object> footRun = toolDispatcher.invoke(
                "client_exec_run", Map.of("command", "sleep 10", "waitMs", 200, "deadlineSeconds", 1), ctx);
        String footJobId = (String) footRun.get("id");
        assertThat(footJobId).as("client_exec_run must return a job id").isNotBlank();

        Document footTimedOut = pollForOne(
                "engine_messages",
                Filters.and(eventFilter(owner, ProcessEventType.EXEC_TIMEOUT), Filters.eq("payload.jobId", footJobId)),
                Duration.ofSeconds(10));
        assertThat(footTimedOut)
                .as("Foot watchdog should push EXEC_TIMEOUT for " + "deadline-exceeded client job within 10s")
                .isNotNull();
        Document footPayload = footTimedOut.get("payload", Document.class);
        assertThat(footPayload.getString("source")).isEqualTo("foot");
        assertThat(footPayload).containsKey("killedAfterSeconds");
        assertThat(footPayload.getString("status")).isEqualTo("KILLED");
    }

    /**
     * Drives /connect + /session-create, then suspends the chat lane
     * so the brain context never drains the events we push during the
     * test (which would otherwise wake Arthur into LLM calls).
     */
    private ToolInvocationContext bootstrap() throws Exception {
        String chatProcessId = connectAndCreateSession(PROJECT);
        Document chat = findOne("think_processes", Filters.eq("_id", new org.bson.types.ObjectId(chatProcessId)));
        assertThat(chat).as("chat-process doc").isNotNull();
        String sessionId = chat.getString("sessionId");
        assertThat(sessionId).isNotBlank();
        boolean paused = thinkProcessService.updateStatus(chatProcessId, ThinkProcessStatus.PAUSED);
        assertThat(paused).as("chat-process must be suspendable").isTrue();
        return new ToolInvocationContext(TENANT, PROJECT, sessionId, chatProcessId, /*userId*/ null);
    }

    private static Bson eventFilter(String targetProcessId, ProcessEventType eventType) {
        return Filters.and(
                Filters.eq("targetProcessId", targetProcessId),
                Filters.eq("type", "PROCESS_EVENT"),
                Filters.eq("eventType", eventType.name()));
    }
}
