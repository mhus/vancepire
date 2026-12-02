package de.mhus.vance.brain.session;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.atLeast;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.timeout;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import de.mhus.vance.api.session.DisconnectPolicy;
import de.mhus.vance.api.session.SessionStatus;
import de.mhus.vance.api.session.SuspendCause;
import de.mhus.vance.api.thinkprocess.CloseReason;
import de.mhus.vance.api.thinkprocess.ThinkProcessStatus;
import de.mhus.vance.brain.scheduling.LaneScheduler;
import de.mhus.vance.brain.thinkengine.ProcessEventEmitter;
import de.mhus.vance.brain.thinkengine.ThinkEngineService;
import de.mhus.vance.shared.session.SessionDocument;
import de.mhus.vance.shared.session.SessionService;
import de.mhus.vance.shared.thinkprocess.ThinkProcessDocument;
import de.mhus.vance.shared.thinkprocess.ThinkProcessService;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.test.util.ReflectionTestUtils;

/**
 * Tests for the cascade contracts on {@link SessionLifecycleService}:
 * onDisconnect policy dispatch, terminal-state skip, end-of-cascade
 * session transition. Uses a real {@link LaneScheduler} so cascade
 * futures actually complete; everything else is mocked.
 */
class SessionLifecycleServiceTest {

    private SessionService sessionService;
    private ThinkProcessService thinkProcessService;
    private de.mhus.vance.shared.chat.ChatMessageService chatMessageService;
    private de.mhus.vance.shared.enginemessage.EngineMessageService engineMessageService;
    private de.mhus.vance.shared.memory.MemoryService memoryService;
    private de.mhus.vance.shared.sessiongroup.SessionGroupService sessionGroupService;
    private ThinkEngineService engineService;
    private SessionChatBootstrapper chatBootstrapper;
    private LaneScheduler laneScheduler;
    private SessionLifecycleService lifecycle;

    @BeforeEach
    void setUp() {
        sessionService = mock(SessionService.class);
        thinkProcessService = mock(ThinkProcessService.class);
        chatMessageService = mock(de.mhus.vance.shared.chat.ChatMessageService.class);
        engineMessageService = mock(de.mhus.vance.shared.enginemessage.EngineMessageService.class);
        memoryService = mock(de.mhus.vance.shared.memory.MemoryService.class);
        sessionGroupService = mock(de.mhus.vance.shared.sessiongroup.SessionGroupService.class);
        engineService = mock(ThinkEngineService.class);
        chatBootstrapper = mock(SessionChatBootstrapper.class);
        laneScheduler = new LaneScheduler();

        @SuppressWarnings("unchecked")
        ObjectProvider<ThinkEngineService> engineProvider = mock(ObjectProvider.class);
        when(engineProvider.getObject()).thenReturn(engineService);

        @SuppressWarnings("unchecked")
        ObjectProvider<SessionChatBootstrapper> bootstrapperProvider = mock(ObjectProvider.class);
        when(bootstrapperProvider.getObject()).thenReturn(chatBootstrapper);

        lifecycle = new SessionLifecycleService(
                sessionService,
                thinkProcessService,
                chatMessageService,
                engineMessageService,
                memoryService,
                sessionGroupService,
                engineProvider,
                bootstrapperProvider,
                laneScheduler,
                java.util.List.of());
        // Default forced-suspend floor — value doesn't matter for these tests.
        ReflectionTestUtils.setField(lifecycle, "forcedFloorMs", 1000L);
    }

    @AfterEach
    void tearDown() {
        // LaneScheduler.shutdown is package-private (PreDestroy); reflection
        // is the only way to call it from a different package.
        ReflectionTestUtils.invokeMethod(laneScheduler, "shutdown");
    }

    // ─── onDisconnect policy dispatch ───────────────────────────────────

    @Test
    void onDisconnect_suspendPolicy_runsSuspendCascade() {
        stubSession("s-1", SessionStatus.RUNNING, DisconnectPolicy.SUSPEND);
        when(thinkProcessService.findBySession(any(), eq("s-1"))).thenReturn(List.of());

        lifecycle.onDisconnect("s-1");

        verify(sessionService).suspend(eq("s-1"), eq(SuspendCause.DISCONNECT), anyLong());
        verify(sessionService, never()).close(any());
    }

    @Test
    void onDisconnect_closePolicy_runsCloseCascade() {
        stubSession("s-1", SessionStatus.RUNNING, DisconnectPolicy.CLOSE);
        when(thinkProcessService.findBySession(any(), eq("s-1"))).thenReturn(List.of());

        lifecycle.onDisconnect("s-1");

        verify(sessionService).close("s-1");
        verify(sessionService, never()).suspend(any(), any(), anyLong());
    }

    @Test
    void onDisconnect_keepOpenPolicy_isNoop() {
        stubSession("s-1", SessionStatus.RUNNING, DisconnectPolicy.KEEP_OPEN);

        lifecycle.onDisconnect("s-1");

        verify(sessionService, never()).suspend(any(), any(), anyLong());
        verify(sessionService, never()).close(any());
        // Doesn't even fetch processes — early branch in switch.
        verify(thinkProcessService, never()).findBySession(any(), any());
    }

    @Test
    void onDisconnect_nullPolicy_defaultsToKeepOpen() {
        stubSession("s-1", SessionStatus.RUNNING, null);

        lifecycle.onDisconnect("s-1");

        verify(sessionService, never()).suspend(any(), any(), anyLong());
        verify(sessionService, never()).close(any());
    }

    @Test
    void onDisconnect_alreadyClosedSession_isNoop() {
        stubSession("s-1", SessionStatus.CLOSED, DisconnectPolicy.SUSPEND);

        lifecycle.onDisconnect("s-1");

        verify(sessionService, never()).suspend(any(), any(), anyLong());
        verify(sessionService, never()).close(any());
    }

    @Test
    void onDisconnect_alreadySuspendedSession_isNoop() {
        stubSession("s-1", SessionStatus.SUSPENDED, DisconnectPolicy.SUSPEND);

        lifecycle.onDisconnect("s-1");

        verify(sessionService, never()).suspend(any(), any(), anyLong());
    }

    @Test
    void onDisconnect_unknownSession_isNoop() {
        when(sessionService.findBySessionId("ghost")).thenReturn(Optional.empty());

        lifecycle.onDisconnect("ghost");

        verify(sessionService, never()).suspend(any(), any(), anyLong());
        verify(sessionService, never()).close(any());
    }

    // ─── suspendCascade ─────────────────────────────────────────────────

    @Test
    void suspendCascade_suspendsAllNonTerminalProcesses_thenSession() {
        stubSession("s-1", SessionStatus.RUNNING, DisconnectPolicy.SUSPEND);
        ThinkProcessDocument p1 = process("p-1", ThinkProcessStatus.RUNNING);
        ThinkProcessDocument p2 = process("p-2", ThinkProcessStatus.IDLE);
        ThinkProcessDocument p3Closed = process("p-3", ThinkProcessStatus.CLOSED);
        ThinkProcessDocument p4Suspended = process("p-4", ThinkProcessStatus.SUSPENDED);
        when(thinkProcessService.findBySession(any(), eq("s-1"))).thenReturn(List.of(p1, p2, p3Closed, p4Suspended));

        lifecycle.suspendCascade("s-1", SuspendCause.IDLE);

        // Only the non-terminal ones go through engine.suspend.
        verify(engineService, times(1)).suspend(p1);
        verify(engineService, times(1)).suspend(p2);
        verify(engineService, never()).suspend(p3Closed);
        verify(engineService, never()).suspend(p4Suspended);
        // Session-level suspend fires after the cascade.
        verify(sessionService).suspend(eq("s-1"), eq(SuspendCause.IDLE), anyLong());
    }

    @Test
    void suspendCascade_catchesChildSpawnedMidCascade() {
        // Regression (code-review-2 S5): a child think-process spawned by an
        // in-flight turn AFTER the initial snapshot must still be suspended,
        // not escape into a SUSPENDED session. The re-scan surfaces it: the
        // first scan sees only p-1, the second scan (after p-1's turn spawned
        // it) also returns the child p-2.
        stubSession("s-1", SessionStatus.RUNNING, DisconnectPolicy.SUSPEND);
        ThinkProcessDocument p1 = process("p-1", ThinkProcessStatus.RUNNING);
        ThinkProcessDocument p2Child = process("p-2", ThinkProcessStatus.RUNNING);
        when(thinkProcessService.findBySession(any(), eq("s-1"))).thenReturn(List.of(p1), List.of(p1, p2Child));

        lifecycle.suspendCascade("s-1", SuspendCause.IDLE);

        verify(engineService, times(1)).suspend(p1);
        verify(engineService, times(1)).suspend(p2Child); // caught by the re-scan
        verify(sessionService).suspend(eq("s-1"), eq(SuspendCause.IDLE), anyLong());
    }

    @Test
    void suspendCascade_engineFailure_fallsBackToServiceUpdate() {
        stubSession("s-1", SessionStatus.RUNNING, DisconnectPolicy.SUSPEND);
        ThinkProcessDocument p1 = process("p-1", ThinkProcessStatus.RUNNING);
        when(thinkProcessService.findBySession(any(), eq("s-1"))).thenReturn(List.of(p1));
        // engine.suspend throws — service must fall back to direct status flip.
        org.mockito.Mockito.doThrow(new RuntimeException("boom"))
                .when(engineService)
                .suspend(p1);

        lifecycle.suspendCascade("s-1", SuspendCause.DISCONNECT);

        verify(thinkProcessService).updateStatus("p-1", ThinkProcessStatus.SUSPENDED);
        verify(sessionService, atLeast(1)).suspend(eq("s-1"), eq(SuspendCause.DISCONNECT), anyLong());
    }

    @Test
    void suspendCascade_alreadySuspended_isNoop() {
        stubSession("s-1", SessionStatus.SUSPENDED, DisconnectPolicy.SUSPEND);

        lifecycle.suspendCascade("s-1", SuspendCause.DISCONNECT);

        verify(thinkProcessService, never()).findBySession(any(), any());
        verify(sessionService, never()).suspend(any(), any(), anyLong());
    }

    @Test
    void suspendCascade_forgetsPerProcessLanes() {
        stubSession("s-1", SessionStatus.RUNNING, DisconnectPolicy.SUSPEND);
        ThinkProcessDocument p1 = process("p-1", ThinkProcessStatus.RUNNING);
        ThinkProcessDocument p2 = process("p-2", ThinkProcessStatus.IDLE);
        when(thinkProcessService.findBySession(any(), eq("s-1"))).thenReturn(List.of(p1, p2));

        lifecycle.suspendCascade("s-1", SuspendCause.IDLE);

        // After the cascade the per-process lane bookkeeping is gone —
        // a SUSPENDED session must not retain in-memory state. See
        // specification/public/session-lifecycle.md §7.
        assertThat(laneScheduler.laneCount()).isZero();
    }

    // ─── resumeSessionCascade ───────────────────────────────────────────

    @Test
    void resumeSessionCascade_resumesSuspendedEngines_thenSession() {
        stubSession("s-1", SessionStatus.SUSPENDED, DisconnectPolicy.SUSPEND);
        ThinkProcessDocument p1 = process("p-1", ThinkProcessStatus.SUSPENDED);
        ThinkProcessDocument p2 = process("p-2", ThinkProcessStatus.SUSPENDED);
        ThinkProcessDocument p3Closed = process("p-3", ThinkProcessStatus.CLOSED);
        ThinkProcessDocument p4Running = process("p-4", ThinkProcessStatus.RUNNING);
        when(thinkProcessService.findBySession(any(), eq("s-1"))).thenReturn(List.of(p1, p2, p3Closed, p4Running));
        ProcessEventEmitter emitter = mock(ProcessEventEmitter.class);

        lifecycle.resumeSessionCascade("s-1", emitter);

        // Only SUSPENDED engines run through engine.resume.
        verify(engineService, times(1)).resume(p1);
        verify(engineService, times(1)).resume(p2);
        verify(engineService, never()).resume(p3Closed);
        verify(engineService, never()).resume(p4Running);
        // Session flips off SUSPENDED.
        verify(sessionService).resume("s-1");
        // Pending drain on every non-closed process — fresh signal to
        // the lane scheduler so messages queued during the freeze get
        // picked up.
        verify(emitter).scheduleTurn("p-1");
        verify(emitter).scheduleTurn("p-2");
        verify(emitter, never()).scheduleTurn("p-3");
        verify(emitter).scheduleTurn("p-4");
    }

    @Test
    void resumeSessionCascade_engineFailure_fallsBackToServiceUpdate() {
        stubSession("s-1", SessionStatus.SUSPENDED, DisconnectPolicy.SUSPEND);
        ThinkProcessDocument p1 = process("p-1", ThinkProcessStatus.SUSPENDED);
        when(thinkProcessService.findBySession(any(), eq("s-1"))).thenReturn(List.of(p1));
        org.mockito.Mockito.doThrow(new RuntimeException("boom"))
                .when(engineService)
                .resume(p1);
        ProcessEventEmitter emitter = mock(ProcessEventEmitter.class);

        lifecycle.resumeSessionCascade("s-1", emitter);

        // engine.resume blew up — fall back so the process at least
        // gets unstuck rather than sitting in SUSPENDED forever.
        verify(thinkProcessService).updateStatus("p-1", ThinkProcessStatus.IDLE);
        verify(sessionService).resume("s-1");
    }

    @Test
    void resumeSessionCascade_closedSession_isNoop() {
        stubSession("s-1", SessionStatus.CLOSED, DisconnectPolicy.SUSPEND);
        ProcessEventEmitter emitter = mock(ProcessEventEmitter.class);

        lifecycle.resumeSessionCascade("s-1", emitter);

        verify(thinkProcessService, never()).findBySession(any(), any());
        verify(sessionService, never()).resume(any());
    }

    @Test
    void resumeSessionCascade_archivedSession_isNoop() {
        stubSession("s-1", SessionStatus.ARCHIVED, DisconnectPolicy.SUSPEND);
        ProcessEventEmitter emitter = mock(ProcessEventEmitter.class);

        lifecycle.resumeSessionCascade("s-1", emitter);

        verify(thinkProcessService, never()).findBySession(any(), any());
        verify(sessionService, never()).resume(any());
    }

    @Test
    void resumeSessionCascade_noSuspendedProcesses_isNoop() {
        // Session is in RUNNING/IDLE and no engine is suspended — there's
        // genuinely nothing to do. Skip the cascade to keep the WS
        // reconnect path cheap on the common case.
        stubSession("s-1", SessionStatus.IDLE, DisconnectPolicy.SUSPEND);
        ThinkProcessDocument p1 = process("p-1", ThinkProcessStatus.IDLE);
        when(thinkProcessService.findBySession(any(), eq("s-1"))).thenReturn(List.of(p1));
        ProcessEventEmitter emitter = mock(ProcessEventEmitter.class);

        lifecycle.resumeSessionCascade("s-1", emitter);

        verify(engineService, never()).resume(any());
        verify(sessionService, never()).resume(any());
        verify(emitter, never()).scheduleTurn(any());
    }

    @Test
    void resumeSessionCascade_unknownSession_isNoop() {
        when(sessionService.findBySessionId("ghost")).thenReturn(Optional.empty());
        ProcessEventEmitter emitter = mock(ProcessEventEmitter.class);

        lifecycle.resumeSessionCascade("ghost", emitter);

        verify(engineService, never()).resume(any());
        verify(sessionService, never()).resume(any());
    }

    @Test
    void resumeSessionCascade_sessionSuspendedButProcessesAlreadyIdle_stillFlipsSession() {
        // Edge case: process statuses got reconciled out-of-band but
        // the session document still says SUSPENDED. The cascade must
        // still bring the session back to IDLE so subsequent /resume
        // calls aren't blocked on a stale flag.
        stubSession("s-1", SessionStatus.SUSPENDED, DisconnectPolicy.SUSPEND);
        when(thinkProcessService.findBySession(any(), eq("s-1")))
                .thenReturn(List.of(process("p-1", ThinkProcessStatus.IDLE)));
        ProcessEventEmitter emitter = mock(ProcessEventEmitter.class);

        lifecycle.resumeSessionCascade("s-1", emitter);

        verify(engineService, never()).resume(any());
        verify(sessionService).resume("s-1");
    }

    // ─── closeWithCascade ───────────────────────────────────────────────

    @Test
    void closeWithCascade_stopsAllNonClosedProcesses_thenSession() {
        stubSession("s-1", SessionStatus.RUNNING, DisconnectPolicy.CLOSE);
        ThinkProcessDocument p1 = process("p-1", ThinkProcessStatus.RUNNING);
        ThinkProcessDocument p2Suspended = process("p-2", ThinkProcessStatus.SUSPENDED);
        ThinkProcessDocument p3Closed = process("p-3", ThinkProcessStatus.CLOSED);
        when(thinkProcessService.findBySession(any(), eq("s-1"))).thenReturn(List.of(p1, p2Suspended, p3Closed));

        lifecycle.closeWithCascade("s-1");

        // p3 already CLOSED → skipped. SUSPENDED is not terminal-for-close.
        verify(engineService, times(1)).stop(p1);
        verify(engineService, times(1)).stop(p2Suspended);
        verify(engineService, never()).stop(p3Closed);
        verify(sessionService).close("s-1");
    }

    @Test
    void closeWithCascade_engineFailure_fallsBackToCloseProcess() {
        stubSession("s-1", SessionStatus.RUNNING, DisconnectPolicy.CLOSE);
        ThinkProcessDocument p1 = process("p-1", ThinkProcessStatus.RUNNING);
        when(thinkProcessService.findBySession(any(), eq("s-1"))).thenReturn(List.of(p1));
        org.mockito.Mockito.doThrow(new RuntimeException("boom"))
                .when(engineService)
                .stop(p1);

        lifecycle.closeWithCascade("s-1");

        verify(thinkProcessService).closeProcess("p-1", CloseReason.STOPPED);
        verify(sessionService).close("s-1");
    }

    @Test
    void closeWithCascade_alreadyClosed_isNoop() {
        stubSession("s-1", SessionStatus.CLOSED, DisconnectPolicy.CLOSE);

        lifecycle.closeWithCascade("s-1");

        verify(thinkProcessService, never()).findBySession(any(), any());
        verify(sessionService, never()).close(any());
    }

    // ─── engine stop: graceful + force ──────────────────────────────────

    @Test
    void forceStopProcess_writesClosedOffLane_withForceReason() {
        ThinkProcessDocument p = process("p-1", ThinkProcessStatus.RUNNING);

        lifecycle.forceStopProcess(p);

        // The cut: halt flag for the running turn, immediate CLOSED with
        // FORCE — never engine.stop, which would queue behind the very turn
        // being killed.
        verify(thinkProcessService).requestHalt("p-1");
        verify(thinkProcessService).closeProcess("p-1", CloseReason.FORCE);
        verify(engineService, never()).stop(any());
    }

    @Test
    void stopAllInSession_stopsEveryNonClosedProcess_chatProcessIncluded() {
        ThinkProcessDocument chat = process("chat", ThinkProcessStatus.RUNNING);
        chat.setName("chat");
        ThinkProcessDocument worker = process("w-1", ThinkProcessStatus.IDLE);
        worker.setName("w-1");
        ThinkProcessDocument closed = process("x", ThinkProcessStatus.CLOSED);
        closed.setName("x");
        when(thinkProcessService.findBySession(any(), eq("s-1"))).thenReturn(List.of(chat, worker, closed));

        List<String> stopped = lifecycle.stopAllInSession("acme", "s-1");

        // Unlike stopChildrenOfChat (foot's /stop) this includes the chat
        // process — the operator said "this session shall compute no more".
        assertThat(stopped).containsExactly("chat", "w-1");
        verify(engineService).stop(chat);
        verify(engineService).stop(worker);
        verify(engineService, never()).stop(closed);
    }

    @Test
    void stopAllInSession_engineFailure_fallsBackToCloseStopped() {
        ThinkProcessDocument p = process("p-1", ThinkProcessStatus.RUNNING);
        p.setName("p-1");
        when(thinkProcessService.findBySession(any(), eq("s-1"))).thenReturn(List.of(p));
        org.mockito.Mockito.doThrow(new RuntimeException("boom"))
                .when(engineService)
                .stop(p);

        lifecycle.stopAllInSession("acme", "s-1");

        verify(thinkProcessService).closeProcess("p-1", CloseReason.STOPPED);
    }

    @Test
    void forceStopAllInSession_cutsEveryNonClosedProcess() {
        ThinkProcessDocument p1 = process("p-1", ThinkProcessStatus.RUNNING);
        p1.setName("p-1");
        ThinkProcessDocument p2 = process("p-2", ThinkProcessStatus.BLOCKED);
        p2.setName("p-2");
        ThinkProcessDocument closed = process("p-3", ThinkProcessStatus.CLOSED);
        closed.setName("p-3");
        when(thinkProcessService.findBySession(any(), eq("s-1"))).thenReturn(List.of(p1, p2, closed));

        List<String> stopped = lifecycle.forceStopAllInSession("acme", "s-1");

        assertThat(stopped).containsExactly("p-1", "p-2");
        verify(thinkProcessService).closeProcess("p-1", CloseReason.FORCE);
        verify(thinkProcessService).closeProcess("p-2", CloseReason.FORCE);
        verify(thinkProcessService, never()).closeProcess("p-3", CloseReason.FORCE);
    }

    // ─── helpers ────────────────────────────────────────────────────────

    // ─── delete cascade cleanup (session-move §8 parity) ────────────────

    @Test
    void deleteSession_dropsMemoryAndClearsGroupMembership() {
        SessionDocument doc = new SessionDocument();
        doc.setSessionId("s-del");
        doc.setTenantId("acme");
        doc.setProjectId("proj");
        doc.setStatus(SessionStatus.CLOSED);
        when(sessionService.findBySessionId("s-del")).thenReturn(Optional.of(doc));

        lifecycle.deleteSession("s-del");

        verify(chatMessageService).deleteBySession("acme", "s-del");
        verify(thinkProcessService).deleteBySession("acme", "s-del");
        verify(memoryService).deleteBySession("acme", "s-del");
        verify(sessionGroupService).removeSessionFromProject("acme", "proj", "s-del");
        verify(sessionService).delete("s-del");
    }

    // ─── user-driven pause (ESC) ────────────────────────────────────────

    @Test
    void pauseActiveInSession_pausesOnlyProcessesWithSomethingToInterrupt() {
        stubSession("s-1", SessionStatus.RUNNING, DisconnectPolicy.KEEP_OPEN);
        when(thinkProcessService.findBySession("acme", "s-1"))
                .thenReturn(List.of(
                        process("p-running", ThinkProcessStatus.RUNNING),
                        process("p-init", ThinkProcessStatus.INIT),
                        process("p-idle", ThinkProcessStatus.IDLE),
                        process("p-blocked", ThinkProcessStatus.BLOCKED),
                        process("p-paused", ThinkProcessStatus.PAUSED),
                        process("p-closed", ThinkProcessStatus.CLOSED)));

        List<String> paused = lifecycle.pauseActiveInSession("s-1");

        assertThat(paused).hasSize(2);
        verify(thinkProcessService).requestHalt("p-running");
        verify(thinkProcessService).requestHalt("p-init");
        // An IDLE chat-process must stay IDLE: flipping it to PAUSED puts a
        // bogus "USER INTERRUPTED — RECONSIDER" preamble on the user's next
        // message. foot sends ESC unconditionally, so this filter is what
        // keeps an idle ESC harmless.
        verify(thinkProcessService, never()).requestHalt("p-idle");
        verify(thinkProcessService, never()).requestHalt("p-blocked");
        verify(thinkProcessService, never()).requestHalt("p-paused");
        verify(thinkProcessService, never()).requestHalt("p-closed");
    }

    @Test
    void pauseProcess_raisesTheHaltFlag_beforeItReturns() {
        // Same two channels as the session-wide pause: the PAUSED write is
        // a lane task and cannot run while the turn it is meant to stop
        // holds the lane, so the out-of-band flag is the only signal that
        // reaches a running loop in time. It must therefore be written
        // synchronously — everything else may lag.
        assertThat(lifecycle.pauseProcess(process("p-1", ThinkProcessStatus.RUNNING)))
                .isTrue();

        verify(thinkProcessService).requestHalt("p-1");
    }

    @Test
    void pauseProcess_queuesThePausedWrite_withoutWaitingForTheLane() {
        // The bug this guards: pause used to block its caller until the lane
        // landed — up to a full model call — which on a WebSocket receive
        // thread also stalled the client's pongs until the keep-alive sweep
        // killed the connection. The lane task must still run, just not on
        // the caller's clock.
        lifecycle.pauseProcess(process("p-1", ThinkProcessStatus.RUNNING));

        verify(thinkProcessService, timeout(2000)).updateStatus("p-1", ThinkProcessStatus.PAUSED);
        verify(thinkProcessService, timeout(2000)).clearHalt("p-1");
    }

    @Test
    void pauseProcess_leavesAlone_whatHasNothingToInterrupt() {
        // The single-process path used the filter that the session-wide one
        // applies — an IDLE process flipped to PAUSED mints a bogus "USER
        // INTERRUPTED — RECONSIDER" preamble on the next message, and a
        // BLOCKED one is owed an answer by somebody.
        for (ThinkProcessStatus status : List.of(
                ThinkProcessStatus.IDLE,
                ThinkProcessStatus.BLOCKED,
                ThinkProcessStatus.PAUSED,
                ThinkProcessStatus.SUSPENDED,
                ThinkProcessStatus.CLOSED)) {
            assertThat(lifecycle.pauseProcess(process("p-" + status, status)))
                    .as("pause of a %s process", status)
                    .isFalse();
        }
        verify(thinkProcessService, never()).requestHalt(any());
        verify(thinkProcessService, never()).updateStatus(any(), eq(ThinkProcessStatus.PAUSED));
    }

    // ─── reactivate ─────────────────────────────────────────────────────

    @Test
    void reactivate_keepsTheRecipeOfTheArchivedChatProcess() {
        SessionDocument archived = new SessionDocument();
        archived.setSessionId("s-1");
        archived.setTenantId("acme");
        archived.setStatus(SessionStatus.ARCHIVED);
        archived.setChatProcessId("old-chat");
        when(sessionService.findBySessionId("s-1")).thenReturn(Optional.of(archived));
        when(thinkProcessService.findById("old-chat"))
                .thenReturn(Optional.of(ThinkProcessDocument.builder()
                        .id("old-chat")
                        .tenantId("acme")
                        .sessionId("s-1")
                        .recipeName("trillian")
                        .status(ThinkProcessStatus.CLOSED)
                        .build()));

        lifecycle.reactivateFromArchive("s-1");

        // Without carrying it over the spawn falls back to the tenant
        // default, and a Trillian session comes back as an Arthur one —
        // silently, because nothing about that looks like an error.
        verify(chatBootstrapper).ensureChatProcess(any(), eq(null), eq("trillian"));
    }

    @Test
    void reactivate_withoutAPreviousRecipe_passesNone() {
        SessionDocument archived = new SessionDocument();
        archived.setSessionId("s-1");
        archived.setTenantId("acme");
        archived.setStatus(SessionStatus.ARCHIVED);
        when(sessionService.findBySessionId("s-1")).thenReturn(Optional.of(archived));

        lifecycle.reactivateFromArchive("s-1");

        verify(chatBootstrapper).ensureChatProcess(any(), eq(null), eq(null));
    }

    // ─── project archive: interrupt + suspend ───────────────────────────

    private SessionDocument projectSession(String sessionId, SessionStatus status) {
        SessionDocument doc = new SessionDocument();
        doc.setSessionId(sessionId);
        doc.setTenantId("acme");
        doc.setProjectId("proj");
        doc.setStatus(status);
        when(sessionService.findBySessionId(sessionId)).thenReturn(Optional.of(doc));
        return doc;
    }

    private static ThinkProcessDocument process(String id, String sessionId, ThinkProcessStatus status) {
        return ThinkProcessDocument.builder()
                .id(id)
                .tenantId("acme")
                .projectId("proj")
                .sessionId(sessionId)
                .status(status)
                .build();
    }

    @Test
    void suspendProjectSessions_interruptsRunningWorkAndSuspendsEveryOpenSession() {
        SessionDocument busy = projectSession("s-busy", SessionStatus.RUNNING);
        SessionDocument quiet = projectSession("s-quiet", SessionStatus.IDLE);
        SessionDocument archived = projectSession("s-arch", SessionStatus.ARCHIVED);
        when(sessionService.listForProject("acme", "proj")).thenReturn(List.of(busy, quiet, archived));
        when(thinkProcessService.findBySession("acme", "s-busy"))
                .thenReturn(List.of(process("p-run", "s-busy", ThinkProcessStatus.RUNNING)));
        when(thinkProcessService.findBySession("acme", "s-quiet"))
                .thenReturn(List.of(process("p-idle", "s-quiet", ThinkProcessStatus.IDLE)));

        List<String> suspended = lifecycle.suspendProjectSessions("acme", "proj");

        assertThat(suspended).containsExactly("s-busy", "s-quiet");
        verify(thinkProcessService).requestHalt("p-run");
        verify(thinkProcessService, never()).requestHalt("p-idle");
        verify(sessionService).suspend(eq("s-busy"), eq(SuspendCause.FORCED), anyLong());
        verify(sessionService).suspend(eq("s-quiet"), eq(SuspendCause.IDLE), anyLong());
        verify(sessionService, never()).suspend(eq("s-arch"), any(), anyLong());
        // The interrupt is cleared on the lane once the suspend landed.
        verify(thinkProcessService, timeout(2000)).clearHalt("p-run");
        verify(thinkProcessService, never()).clearHalt("p-idle");
    }

    @Test
    void suspendProjectSessionsOffLane_haltsAndWritesStatusesWithoutTheEngine() {
        SessionDocument busy = projectSession("s-busy", SessionStatus.RUNNING);
        when(sessionService.listForProject("acme", "proj")).thenReturn(List.of(busy));
        when(thinkProcessService.findBySession("acme", "s-busy"))
                .thenReturn(List.of(
                        process("p-run", "s-busy", ThinkProcessStatus.RUNNING),
                        process("p-done", "s-busy", ThinkProcessStatus.CLOSED)));

        lifecycle.suspendProjectSessionsOffLane("acme", "proj");

        verify(thinkProcessService).requestHalt("p-run");
        verify(thinkProcessService).updateStatus("p-run", ThinkProcessStatus.SUSPENDED);
        verify(thinkProcessService, never()).updateStatus("p-done", ThinkProcessStatus.SUSPENDED);
        verify(sessionService).suspend(eq("s-busy"), eq(SuspendCause.FORCED), anyLong());
        verify(engineService, never()).suspend(any());
        // Left set for the resume to clear — clearing here would let the turn run on.
        verify(thinkProcessService, never()).clearHalt("p-run");
    }

    @Test
    void resumeSessionCascade_clearsAStaleHalt() {
        SessionDocument doc = projectSession("s-1", SessionStatus.SUSPENDED);
        when(thinkProcessService.findBySession("acme", "s-1"))
                .thenReturn(List.of(process("p-1", "s-1", ThinkProcessStatus.SUSPENDED)));

        lifecycle.resumeSessionCascade(doc.getSessionId(), mock(ProcessEventEmitter.class));

        verify(thinkProcessService).clearHalt("p-1");
    }

    private void stubSession(String sessionId, SessionStatus status, DisconnectPolicy policy) {
        SessionDocument doc = new SessionDocument();
        doc.setSessionId(sessionId);
        doc.setTenantId("acme");
        doc.setStatus(status);
        doc.setOnDisconnect(policy);
        when(sessionService.findBySessionId(sessionId)).thenReturn(Optional.of(doc));
    }

    private static ThinkProcessDocument process(String id, ThinkProcessStatus status) {
        return ThinkProcessDocument.builder()
                .id(id)
                .tenantId("acme")
                .projectId("proj")
                .sessionId("s-1")
                .status(status)
                .build();
    }
}
