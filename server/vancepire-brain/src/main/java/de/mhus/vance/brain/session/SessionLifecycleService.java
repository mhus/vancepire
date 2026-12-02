package de.mhus.vance.brain.session;

import de.mhus.vance.api.session.DisconnectPolicy;
import de.mhus.vance.api.session.SessionStatus;
import de.mhus.vance.api.session.SuspendCause;
import de.mhus.vance.api.thinkprocess.CloseReason;
import de.mhus.vance.api.thinkprocess.ThinkProcessStatus;
import de.mhus.vance.brain.scheduling.LaneScheduler;
import de.mhus.vance.brain.thinkengine.ProcessEventEmitter;
import de.mhus.vance.brain.thinkengine.ThinkEngineService;
import de.mhus.vance.shared.chat.ChatMessageService;
import de.mhus.vance.shared.enginemessage.EngineMessageService;
import de.mhus.vance.shared.memory.MemoryService;
import de.mhus.vance.shared.session.SessionDocument;
import de.mhus.vance.shared.session.SessionService;
import de.mhus.vance.shared.sessiongroup.SessionGroupService;
import de.mhus.vance.shared.thinkprocess.ThinkProcessDocument;
import de.mhus.vance.shared.thinkprocess.ThinkProcessService;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

/**
 * Centralised lifecycle transitions on the session level — suspend
 * cascade, archive cascade, close cascade, disconnect dispatch,
 * forced suspend handling.
 *
 * <p>See {@code specification/public/session-lifecycle.md} §3, §6, §8, §11.
 *
 * <p>The service is the only allowed entry point for transitioning a
 * session to {@code SUSPENDED}, {@code ARCHIVED} or {@code CLOSED}.
 * Direct calls to {@code SessionService.close()} are permitted only
 * from inside this service or from the {@code RestoreFromSuspendOnce}
 * test path.
 */
@Service
@RequiredArgsConstructor
@Slf4j
public class SessionLifecycleService {

    private final SessionService sessionService;
    private final ThinkProcessService thinkProcessService;
    private final ChatMessageService chatMessageService;
    private final EngineMessageService engineMessageService;
    private final MemoryService memoryService;
    private final SessionGroupService sessionGroupService;
    /**
     * Lazy — {@link ThinkEngineService} pulls in tools/recipes that
     * transitively reach this service in the bean graph; an eager
     * dependency closes the cycle.
     */
    private final ObjectProvider<ThinkEngineService> thinkEngineServiceProvider;
    /**
     * Lazy — {@link SessionChatBootstrapper} depends on
     * {@code ThinkEngineService} too. Used only by {@code reactivateFromArchive}.
     */
    private final ObjectProvider<SessionChatBootstrapper> chatBootstrapperProvider;

    private final LaneScheduler laneScheduler;

    /**
     * Subsystems that follow a session's lifetime. Empty by default —
     * nothing in the core needs one; Trillian is the first because its
     * worker lives in a second session.
     */
    private final java.util.List<SessionLifecycleHook> lifecycleHooks;

    /**
     * System-wide minimum keep-duration after a {@link SuspendCause#FORCED}
     * suspend. Recipe-author cannot lower this — it's a safety floor that
     * gives an operator a chance to intervene after server-shutdown / lease-loss
     * during running work. See {@code specification/public/session-lifecycle.md} §9.
     */
    @Value("${vance.session.forced-floor-ms:604800000}") // 7 days default
    private long forcedFloorMs;

    /**
     * Dispatch on the session's {@link DisconnectPolicy} when its bound
     * client connection went away. Called by
     * {@code VanceWebSocketHandler.afterConnectionClosed} after the
     * connection-side cleanup (registries, unbind) has run.
     */
    public void onDisconnect(String sessionId) {
        SessionDocument session = sessionService.findBySessionId(sessionId).orElse(null);
        if (session == null) return;
        if (session.getStatus() == SessionStatus.CLOSED
                || session.getStatus() == SessionStatus.ARCHIVED
                || session.getStatus() == SessionStatus.SUSPENDED) {
            return;
        }
        DisconnectPolicy policy = session.getOnDisconnect();
        if (policy == null) policy = DisconnectPolicy.KEEP_OPEN;
        switch (policy) {
            case SUSPEND -> suspendCascade(sessionId, SuspendCause.DISCONNECT);
            case CLOSE -> closeWithCascade(sessionId, CloseReason.STOPPED);
            case KEEP_OPEN -> {
                // Engines run on; idle-detection or explicit stop will
                // catch this session later.
            }
        }
    }

    /**
     * Suspend-cascade: every non-terminal engine in the session receives
     * {@code engine.suspend(...)} on its own lane (parallel across
     * engines, serial per engine). Once all engines are
     * {@code SUSPENDED}, the session document is flipped to
     * {@code SUSPENDED} with the given {@link SuspendCause}.
     *
     * <p>{@code FORCED} is the override case — {@code transitionAt} is
     * computed from {@code forcedFloorMs} regardless of the session's
     * {@code onSuspend} policy, see
     * {@code specification/public/session-lifecycle.md} §9.
     */
    public void suspendCascade(String sessionId, SuspendCause cause) {
        suspendCascade(sessionId, cause, Set.of());
    }

    /**
     * Interrupt and suspend every open session of a project — what an archive
     * does to the work running in it ({@code project-archive-quota.md} §1).
     * Must run on the project's server: the lanes the suspend lands on live
     * there.
     *
     * <p>Interrupt first: every {@linkplain #isInterruptible interruptible}
     * process gets the halt flag, so a turn in the middle of a model call
     * bails out at its next check instead of making the suspend wait behind
     * it. The flag is cleared on the lane once the suspend has landed, so the
     * session resumes cleanly after an unarchive.
     *
     * <p>A session with an interrupted process is suspended {@link
     * SuspendCause#FORCED} — work was in flight and was cut, which is what
     * that cause records; a quiet one {@link SuspendCause#IDLE}.
     *
     * @return the ids of the sessions suspended
     */
    public List<String> suspendProjectSessions(String tenantId, String projectId) {
        List<String> suspended = new ArrayList<>();
        for (SessionDocument session : sessionService.listForProject(tenantId, projectId)) {
            if (session.getStatus() == SessionStatus.CLOSED
                    || session.getStatus() == SessionStatus.ARCHIVED
                    || session.getStatus() == SessionStatus.SUSPENDED) {
                continue;
            }
            Set<String> halted = new HashSet<>();
            for (ThinkProcessDocument p : thinkProcessService.findBySession(tenantId, session.getSessionId())) {
                if (isInterruptible(p)) {
                    thinkProcessService.requestHalt(p.getId());
                    halted.add(p.getId());
                }
            }
            suspendCascade(session.getSessionId(), halted.isEmpty() ? SuspendCause.IDLE : SuspendCause.FORCED, halted);
            suspended.add(session.getSessionId());
        }
        log.info("Suspended {} session(s) of project '{}/{}'", suspended.size(), tenantId, projectId);
        return suspended;
    }

    /**
     * The fallback of {@link #suspendProjectSessions} for an archive that
     * cannot reach the server. The halt flag still goes out — it lives in
     * Mongo, so a turn on that server reads it at its next check — but the
     * suspend cannot land on lanes this process does not have, so statuses are
     * written off-lane, the way a force-stop writes CLOSED. Best effort: a turn
     * that is already past its last halt check may still write a status of its
     * own afterwards.
     *
     * <p>The flag stays set; {@link #resumeSessionCascade} clears it, so the
     * first turn after a resume is not cut short.
     *
     * @return the ids of the sessions suspended
     */
    public List<String> suspendProjectSessionsOffLane(String tenantId, String projectId) {
        List<String> suspended = new ArrayList<>();
        for (SessionDocument session : sessionService.listForProject(tenantId, projectId)) {
            if (session.getStatus() == SessionStatus.CLOSED
                    || session.getStatus() == SessionStatus.ARCHIVED
                    || session.getStatus() == SessionStatus.SUSPENDED) {
                continue;
            }
            boolean interrupted = false;
            for (ThinkProcessDocument p : thinkProcessService.findBySession(tenantId, session.getSessionId())) {
                if (p.getStatus() == ThinkProcessStatus.CLOSED || p.getStatus() == ThinkProcessStatus.SUSPENDED) {
                    continue;
                }
                if (isInterruptible(p)) {
                    thinkProcessService.requestHalt(p.getId());
                    interrupted = true;
                }
                thinkProcessService.updateStatus(p.getId(), ThinkProcessStatus.SUSPENDED);
            }
            sessionService.suspend(
                    session.getSessionId(), interrupted ? SuspendCause.FORCED : SuspendCause.IDLE, forcedFloorMs);
            suspended.add(session.getSessionId());
        }
        log.info("Suspended {} session(s) of project '{}/{}' off-lane", suspended.size(), tenantId, projectId);
        return suspended;
    }

    private void suspendCascade(String sessionId, SuspendCause cause, Set<String> halted) {
        SessionDocument session = sessionService.findBySessionId(sessionId).orElse(null);
        if (session == null) return;
        if (session.getStatus() == SessionStatus.CLOSED
                || session.getStatus() == SessionStatus.ARCHIVED
                || session.getStatus() == SessionStatus.SUSPENDED) {
            return;
        }
        log.info("Suspend cascade sessionId='{}' cause={}", sessionId, cause);
        ThinkEngineService engines = thinkEngineServiceProvider.getObject();
        // Drain with re-scan: a child think-process spawned by an in-flight turn
        // AFTER the initial snapshot but before the terminal flip would otherwise
        // escape the cascade (running process outside a SUSPENDED session). The
        // loop re-scans until no new non-terminal process appears.
        List<String> laneIdsToForget = drainSessionProcesses(session.getTenantId(), sessionId, p -> {
            if (p.getStatus() == ThinkProcessStatus.SUSPENDED) {
                return null; // already suspended — only its lane needs forgetting
            }
            return laneScheduler.submit(p.getId(), () -> {
                try {
                    engines.suspend(p);
                } catch (RuntimeException e) {
                    log.warn("engine.suspend failed during cascade id='{}': {}", p.getId(), e.toString());
                    thinkProcessService.updateStatus(p.getId(), ThinkProcessStatus.SUSPENDED);
                }
                if (halted.contains(p.getId())) {
                    // The interrupt served its purpose; left set, the first
                    // turn after a resume would halt at once.
                    thinkProcessService.clearHalt(p.getId());
                }
                return null;
            });
        });
        // Memory cleanup: drop each suspended process's lane and per-engine
        // state so a SUSPENDED session lives only in MongoDB. The lane map
        // would otherwise grow monotonically over the server's lifetime.
        // Lanes are lazily re-created on the next submit (e.g. on resume).
        for (String id : laneIdsToForget) {
            laneScheduler.forget(id);
        }
        sessionService.suspend(sessionId, cause, forcedFloorMs);
    }

    /**
     * Backwards-compatible overload for legacy callers that did not
     * thread through a {@link CloseReason}. Treats the close as a
     * {@code STOPPED} cascade (logout / direct stop).
     */
    public void closeWithCascade(String sessionId) {
        closeWithCascade(sessionId, CloseReason.STOPPED);
    }

    /**
     * Close-cascade: every non-terminal engine receives {@code engine.stop(...)}
     * on its lane. Once all engines are {@code CLOSED}, the session
     * document is flipped to {@code CLOSED}.
     *
     * <p>{@code reason} is the audit reason stamped on every closed
     * process: {@link CloseReason#STOPPED} for logout, user-stop, or
     * disconnect-CLOSE; {@link CloseReason#AUTO_CLOSE} for the
     * {@code onSuspend=CLOSE} sweeper path; {@link CloseReason#ABANDONED}
     * for the abandoned-detection sweep path;
     * {@link CloseReason#USER_DELETE} for the hard-delete endpoint.
     */
    public void closeWithCascade(String sessionId, CloseReason reason) {
        SessionDocument session = sessionService.findBySessionId(sessionId).orElse(null);
        if (session == null) return;
        if (session.getStatus() == SessionStatus.CLOSED) return;
        log.info("Close cascade sessionId='{}' reason={}", sessionId, reason);
        ThinkEngineService engines = thinkEngineServiceProvider.getObject();
        // Drain with re-scan (see suspendCascade) so a mid-cascade-spawned child
        // is stopped too rather than escaping into a CLOSED session.
        List<String> closedProcessIds = drainSessionProcesses(
                session.getTenantId(),
                sessionId,
                p -> laneScheduler.submit(p.getId(), () -> {
                    try {
                        engines.stop(p);
                    } catch (RuntimeException e) {
                        log.warn("engine.stop failed during cascade id='{}': {}", p.getId(), e.toString());
                        thinkProcessService.closeProcess(p.getId(), CloseReason.STOPPED);
                    }
                    return null;
                }));
        // Engines closed with reason=STOPPED — re-stamp to the cascade's
        // audit reason for everything that actually went through stop.
        // closeProcess is idempotent, but our overrideCloseReason only
        // rewrites the STOPPED case so DONE/STALE survives.
        if (reason != CloseReason.STOPPED) {
            for (String id : closedProcessIds) {
                thinkProcessService.overrideCloseReason(id, reason);
            }
        }
        // Drop pending engine messages — the session is going terminal.
        engineMessageService.purgeForProcesses(closedProcessIds);
        sessionService.close(sessionId);
        fireHooks("closed", session, SessionLifecycleHook::onSessionClosed);
    }

    /**
     * Archive-cascade: stop every non-CLOSED engine ({@code closeReason=ARCHIVED}),
     * purge the engine-message inbox, then flip the session to
     * {@link SessionStatus#ARCHIVED}. Conversation history in
     * {@code chat_messages} is left in place — it is the substance of
     * the archive.
     *
     * <p>Idempotent — re-archiving a session already in ARCHIVED is a
     * no-op. See {@code specification/public/session-lifecycle.md} §11.1.
     */
    public void archiveWithCascade(String sessionId) {
        SessionDocument session = sessionService.findBySessionId(sessionId).orElse(null);
        if (session == null) return;
        if (session.getStatus() == SessionStatus.ARCHIVED || session.getStatus() == SessionStatus.CLOSED) {
            return;
        }
        log.info("Archive cascade sessionId='{}'", sessionId);
        ThinkEngineService engines = thinkEngineServiceProvider.getObject();
        // Drain with re-scan (see suspendCascade) so a mid-cascade-spawned child
        // is stopped too rather than escaping into an ARCHIVED session.
        List<String> closedProcessIds = drainSessionProcesses(
                session.getTenantId(),
                sessionId,
                p -> laneScheduler.submit(p.getId(), () -> {
                    try {
                        engines.stop(p);
                    } catch (RuntimeException e) {
                        log.warn("engine.stop failed during archive cascade id='{}': {}", p.getId(), e.toString());
                        thinkProcessService.closeProcess(p.getId(), CloseReason.STOPPED);
                    }
                    return null;
                }));
        for (String id : closedProcessIds) {
            thinkProcessService.overrideCloseReason(id, CloseReason.ARCHIVED);
        }
        engineMessageService.purgeForProcesses(closedProcessIds);
        sessionService.archive(sessionId);
        fireHooks("archived", session, SessionLifecycleHook::onSessionArchived);
    }

    /**
     * Reactivates an {@link SessionStatus#ARCHIVED} session: flips it back
     * to {@code IDLE}, renames the old chat-process so its name slot is
     * free, clears the {@code chatProcessId} link, and spawns a fresh
     * chat-process via the bootstrapper. The new engine sees an empty
     * conversation context by default — engine-specific replay of the
     * archived {@code ChatMessageDocument} history is the engine's
     * concern (see {@code specification/public/session-lifecycle.md} §11.2).
     *
     * <p>Throws {@link IllegalStateException} when called on a session
     * that is not {@code ARCHIVED}.
     */
    public void reactivateFromArchive(String sessionId) {
        SessionDocument session = sessionService.findBySessionId(sessionId).orElse(null);
        if (session == null) {
            throw new IllegalStateException("Session not found: " + sessionId);
        }
        if (session.getStatus() != SessionStatus.ARCHIVED) {
            throw new IllegalStateException("Session is not ARCHIVED: " + sessionId + " status=" + session.getStatus());
        }
        log.info("Reactivate session sessionId='{}'", sessionId);

        // Rename the old chat-process so the "chat" name slot is free
        // for the fresh spawn. Old conversation history in chat_messages
        // remains queryable by sessionId; the renamed process keeps its
        // CLOSED status with closeReason=ARCHIVED.
        String oldChatProcessId = session.getChatProcessId();
        // Carry the recipe over. Without it the fresh spawn falls back to
        // the tenant default, so reactivating silently turned a session
        // into an Arthur one — observed on a Trillian session, where the
        // pairing then never happened because the bootstrap keys on the
        // control engine. Every non-default recipe was affected; only
        // Arthur sessions could not tell.
        String previousRecipe = oldChatProcessId == null
                ? null
                : thinkProcessService
                        .findById(oldChatProcessId)
                        .map(ThinkProcessDocument::getRecipeName)
                        .orElse(null);
        if (oldChatProcessId != null) {
            String archivedName = SessionChatBootstrapper.CHAT_PROCESS_NAME
                    + "_archived_"
                    + (session.getArchivedAt() == null
                            ? java.time.Instant.now().toEpochMilli()
                            : session.getArchivedAt().toEpochMilli());
            thinkProcessService.renameClosedProcess(oldChatProcessId, archivedName);
        }
        sessionService.replaceChatProcessId(sessionId, null);

        // Status: ARCHIVED → IDLE.
        sessionService.reactivate(sessionId);

        // Before the spawn: the fresh chat-process bootstrap may want to
        // pick up whatever a hook prepares here.
        fireHooks("unarchived", session, SessionLifecycleHook::onSessionUnarchived);

        // Spawn the new chat-process.
        SessionDocument refreshed = sessionService
                .findBySessionId(sessionId)
                .orElseThrow(() -> new IllegalStateException("Session disappeared mid-reactivate: " + sessionId));
        chatBootstrapperProvider.getObject().ensureChatProcess(refreshed, /*parentProcessId*/ null, previousRecipe);
    }

    /**
     * Hard-delete a session: archive cascade (if not already archived
     * or closed) → close cascade with {@code reason=USER_DELETE} → drop
     * chat messages, processes, then the session document itself.
     *
     * <p>UI confirm-prompt is the caller's responsibility — this method
     * does not undo.
     */
    public void deleteSession(String sessionId) {
        SessionDocument session = sessionService.findBySessionId(sessionId).orElse(null);
        if (session == null) return;
        log.info("Hard-delete session sessionId='{}'", sessionId);
        if (session.getStatus() != SessionStatus.CLOSED && session.getStatus() != SessionStatus.ARCHIVED) {
            // Drive through the close cascade so engines see stop and
            // the per-process audit reason is correct.
            closeWithCascade(sessionId, CloseReason.USER_DELETE);
        } else if (session.getStatus() == SessionStatus.ARCHIVED) {
            // Already archived — engines are CLOSED with reason=ARCHIVED;
            // rewrite reason to USER_DELETE for the audit trail.
            List<ThinkProcessDocument> processes = thinkProcessService.findBySession(session.getTenantId(), sessionId);
            for (ThinkProcessDocument p : processes) {
                thinkProcessService.overrideCloseReason(p.getId(), CloseReason.USER_DELETE);
            }
        }
        // Hooks first: whatever hangs off this session is usually linked
        // through a process's engineParams, and those rows are about to
        // go away.
        fireHooks("deleted", session, SessionLifecycleHook::onSessionDeleted);
        // Hard-delete the dependent collections, then the session row.
        // Memory + group cleanup share the semantics of the session-move
        // path (see planning/archive/session-move.md §8) — both had been leaking
        // session-scoped memories and orphaned group memberships.
        chatMessageService.deleteBySession(session.getTenantId(), sessionId);
        thinkProcessService.deleteBySession(session.getTenantId(), sessionId);
        memoryService.deleteBySession(session.getTenantId(), sessionId);
        sessionGroupService.removeSessionFromProject(session.getTenantId(), session.getProjectId(), sessionId);
        sessionService.delete(sessionId);
    }

    /**
     * Runs every {@link SessionLifecycleHook} for one transition.
     *
     * <p>A throwing hook is logged and skipped: the transition the user
     * asked for has to happen regardless of whether some subsystem
     * managed to follow it. A hook that fails leaves its own mess, not a
     * half-archived session.
     */
    private void fireHooks(
            String transition,
            SessionDocument session,
            java.util.function.BiConsumer<SessionLifecycleHook, SessionDocument> call) {
        for (SessionLifecycleHook hook : lifecycleHooks) {
            try {
                call.accept(hook, session);
            } catch (RuntimeException e) {
                log.warn(
                        "Session-lifecycle hook {} failed on {} for session '{}': {}",
                        hook.getClass().getSimpleName(),
                        transition,
                        session.getSessionId(),
                        e.toString(),
                        e);
            }
        }
    }

    /**
     * Pause every non-CLOSED process in the session — that's the
     * chat-process plus all its children. Used by the foot ESC
     * binding and {@code /pause} command: "halt activity so I can
     * redirect". The chat itself goes PAUSED too so the user's next
     * typed message arrives at a stopped engine; the
     * {@code process-steer} WS handler auto-resumes the target on
     * inbound user input, so the user sees the next chat round-trip
     * naturally pick up the correction.
     *
     * <p>Two channels, and only one of them is prompt: the halt flag is
     * written here and now — that is what an engine's loop head reads, and
     * what makes the pause take effect inside the current turn. The status
     * transition to {@code PAUSED} is a lane task, so it lands at the next
     * safe boundary, after the current LLM call.
     *
     * <p><b>Never waits for that lane task.</b> A pause is a request; the
     * caller is a request thread (WS frame, REST call) and the lane it would
     * wait on is by definition the busy one — that is why a pause was asked
     * for. Waiting was measured at 70s on a single model call, and it took
     * the connection down with it. The landed transition is observable
     * through the {@code ENGINE_PAUSED} progress ping instead.
     *
     * @return the names of the processes whose pause was requested (empty
     *         when nothing was active)
     */
    public List<String> pauseActiveInSession(String sessionId) {
        SessionDocument session = sessionService.findBySessionId(sessionId).orElse(null);
        if (session == null) return List.of();

        List<ThinkProcessDocument> processes = thinkProcessService.findBySession(session.getTenantId(), sessionId);
        List<String> pausedNames = new ArrayList<>();
        for (ThinkProcessDocument p : processes) {
            if (!isInterruptible(p)) {
                continue;
            }
            pausedNames.add(p.getName());
            requestPauseOfInterruptible(p.getId());
        }
        log.info("Pause requested for {} process(es) in session='{}': {}", pausedNames.size(), sessionId, pausedNames);
        return pausedNames;
    }

    /**
     * The two channels of a pause, for one already-{@linkplain #isInterruptible
     * interruptible} process. Shared by both pause entry points so they cannot
     * drift — the session-wide one once grew an unbounded wait the single-
     * process one did not have.
     *
     * <p>Order matters: the halt flag goes out <em>before</em> the lane task is
     * queued, so an engine whose {@code runTurn} drain-loop is still gobbling
     * pendings sees it and bails out. The other way round, the drain would
     * keep the lane busy and the queued task would never fire.
     */
    private void requestPauseOfInterruptible(String processId) {
        thinkProcessService.requestHalt(processId);
        laneScheduler.submit(processId, () -> {
            thinkProcessService.updateStatus(processId, ThinkProcessStatus.PAUSED);
            thinkProcessService.clearHalt(processId);
            return null;
        });
    }

    /**
     * Whether a user-driven pause has anything to interrupt on this
     * process — {@code true} only for {@code RUNNING} (mid-turn) and
     * {@code INIT} (spawned, first turn queued).
     *
     * <p>This is the authoritative answer for the "was anything actually
     * running?" question that clients must not try to answer themselves:
     * foot sends the ESC pause unconditionally (its busy counter is a
     * reconstruction from turn-boundary pings and goes stale on a
     * reconnect), so the filter has to sit here. Everything else is
     * deliberately left alone:
     * <ul>
     *   <li>{@code IDLE} — nothing to halt, and flipping it to
     *       {@code PAUSED} would mint a bogus "USER INTERRUPTED —
     *       RECONSIDER" preamble on the user's next message
     *       ({@code ProcessSteerHandler#buildResumeContext}).</li>
     *   <li>{@code BLOCKED} — waiting on an answer (inbox / delegation);
     *       pausing would strand the party that owes the reply. Use
     *       {@code /stop} to end it.</li>
     *   <li>{@code PAUSED} / {@code SUSPENDED} / {@code CLOSED} — already
     *       halted.</li>
     * </ul>
     */
    public static boolean isInterruptible(ThinkProcessDocument process) {
        ThinkProcessStatus s = process.getStatus();
        return s == ThinkProcessStatus.RUNNING || s == ThinkProcessStatus.INIT;
    }

    /**
     * Session-level resume cascade — the symmetric counterpart to
     * {@link #suspendCascade(String, SuspendCause)}. For every
     * {@code SUSPENDED} engine on the session, calls
     * {@code engine.resume(process, ctx)} on its lane; once the lanes
     * land, the session document flips back from {@code SUSPENDED} to
     * {@code IDLE} and the runtime-suspend fields are cleared. Pending
     * messages that accumulated while suspended get drained via
     * {@link ProcessEventEmitter#scheduleTurn(String)} on each
     * non-closed process.
     *
     * <p>Idempotent: a no-op when the session is {@code CLOSED} or
     * {@code ARCHIVED}, and skips engines that aren't actually
     * {@code SUSPENDED} (so calling on a fully-IDLE session is safe).
     *
     * <p>Generic over the suspend cause — handles {@code IDLE},
     * {@code DISCONNECT}, and {@code FORCED} suspends from a single
     * code path, per {@code specification/public/session-lifecycle.md} §10.2.
     *
     * <p>Callers — the WS {@code session-resume} handler (on
     * reconnect) and the REST {@code POST /sessions/{id}/resume}
     * endpoint — pass in their own {@link ProcessEventEmitter}
     * because the bean graph wouldn't let the lifecycle service take
     * a direct dependency on the emitter without a cycle.
     */
    public void resumeSessionCascade(String sessionId, ProcessEventEmitter eventEmitter) {
        SessionDocument session = sessionService.findBySessionId(sessionId).orElse(null);
        if (session == null) return;
        if (session.getStatus() == SessionStatus.CLOSED || session.getStatus() == SessionStatus.ARCHIVED) {
            return;
        }
        List<ThinkProcessDocument> processes = thinkProcessService.findBySession(session.getTenantId(), sessionId);
        boolean anySuspended = false;
        for (ThinkProcessDocument p : processes) {
            if (p.getStatus() == ThinkProcessStatus.SUSPENDED) {
                anySuspended = true;
                break;
            }
        }
        if (!anySuspended && session.getStatus() != SessionStatus.SUSPENDED) {
            // Nothing to resume — neither session nor any engine is
            // suspended. Skip the noise.
            return;
        }
        log.info("Resume cascade sessionId='{}' (sessionStatus={})", sessionId, session.getStatus());
        ThinkEngineService engines = thinkEngineServiceProvider.getObject();
        List<CompletableFuture<Void>> futures = new ArrayList<>();
        for (ThinkProcessDocument p : processes) {
            if (p.getStatus() != ThinkProcessStatus.SUSPENDED) continue;
            futures.add(laneScheduler.submit(p.getId(), () -> {
                try {
                    engines.resume(p);
                } catch (RuntimeException e) {
                    log.warn("engine.resume failed during cascade id='{}': {}", p.getId(), e.toString());
                    // Best-effort fallback: at least lift the status
                    // off SUSPENDED so the lane can run again.
                    thinkProcessService.updateStatus(p.getId(), ThinkProcessStatus.IDLE);
                }
                // A halt from before the suspend (an interrupt written off-lane,
                // see suspendProjectSessionsOffLane) must not cut the first
                // turn after the resume.
                thinkProcessService.clearHalt(p.getId());
                return null;
            }));
        }
        joinAll(futures);
        // Session document: SUSPENDED → IDLE, clear runtime fields.
        // {@link SessionService#resume} is itself idempotent — a no-op
        // when the session wasn't SUSPENDED to begin with (e.g. only
        // a single FORCED-suspended engine without session-level
        // suspend, possible at server-shutdown per spec §10).
        sessionService.resume(sessionId);
        // Drain any pending that piled up while the engines were down.
        // Scheduling a turn on a CLOSED process is a no-op inside
        // ProcessEventEmitter; iterate over the original list to keep
        // the call set deterministic.
        for (ThinkProcessDocument p : processes) {
            if (p.getStatus() == ThinkProcessStatus.CLOSED) continue;
            eventEmitter.scheduleTurn(p.getId());
        }
    }

    /**
     * Pause a single process — the named-process counterpart of
     * {@link #pauseActiveInSession(String)}, and the same two channels
     * through {@link #requestPauseOfInterruptible}: halt flag now, status
     * transition on the lane.
     *
     * <p>Returns as soon as the halt is requested, for the reason spelled out
     * on the session-wide variant: the lane a pause would wait for is the busy
     * one by construction.
     *
     * <p>Only {@linkplain #isInterruptible interruptible} processes are
     * touched, the same filter the session-wide pause uses: an IDLE
     * process has nothing to halt and flipping it to PAUSED would mint a
     * bogus "USER INTERRUPTED — RECONSIDER" preamble on the user's next
     * message; a BLOCKED one is owed an answer and pausing it strands the
     * party that owes it.
     *
     * @return {@code true} when this call requested the pause
     */
    public boolean pauseProcess(ThinkProcessDocument process) {
        if (!isInterruptible(process)) {
            log.debug(
                    "pauseProcess id='{}' skipped — status {} has nothing to interrupt",
                    process.getId(),
                    process.getStatus());
            return false;
        }
        requestPauseOfInterruptible(process.getId());
        return true;
    }

    /**
     * Resume a previously paused process: status PAUSED → IDLE on the
     * lane, then a {@code runTurn} is scheduled so any pending
     * messages that piled up while paused get drained.
     */
    public void resumeProcess(ThinkProcessDocument process, ProcessEventEmitter eventEmitter) {
        try {
            laneScheduler
                    .submit(process.getId(), () -> {
                        if (process.getStatus() == ThinkProcessStatus.PAUSED
                                || process.getStatus() == ThinkProcessStatus.SUSPENDED) {
                            thinkProcessService.updateStatus(process.getId(), ThinkProcessStatus.IDLE);
                        }
                        thinkProcessService.clearHalt(process.getId());
                        return null;
                    })
                    .get(LANE_JOIN_TIMEOUT_SECONDS, TimeUnit.SECONDS);
        } catch (InterruptedException ie) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("Interrupted resuming process", ie);
        } catch (java.util.concurrent.TimeoutException te) {
            // The lane is still busy with the turn we are resuming from. The
            // status write stays queued and the drain below is a no-op until
            // it lands — better than binding the caller to a stuck lane.
            log.warn("resumeProcess id='{}' — lane busy, IDLE stays queued", process.getId());
        } catch (ExecutionException ee) {
            Throwable cause = ee.getCause() == null ? ee : ee.getCause();
            throw new IllegalStateException("resume failed: " + cause.getMessage(), cause);
        }
        // Drain any pending that piled up while paused. scheduleTurn is a
        // no-op if status isn't drainable (handled inside ProcessEventEmitter).
        eventEmitter.scheduleTurn(process.getId());
    }

    /**
     * Stop every non-CLOSED <em>child</em> of the session's chat-process.
     * The hard counterpart to {@link #pauseActiveInSession}: workers
     * receive {@code engine.stop} on their lanes and transition to
     * {@code CLOSED} with {@code closeReason=STOPPED}. Chat-process
     * itself is never closed by this — use the close-cascade
     * (logout) for that.
     *
     * <p>Used by the foot {@code /stop} command — "abandon the
     * current direction, start fresh". Arthur sees the resulting
     * STOPPED parent-notifications and decides whether to spawn
     * something new.
     *
     * @return the names of the processes that were stopped (empty
     *         when no active workers existed)
     */
    public List<String> stopChildrenOfChat(String sessionId) {
        SessionDocument session = sessionService.findBySessionId(sessionId).orElse(null);
        if (session == null) return List.of();
        String chatProcessId = session.getChatProcessId();
        if (chatProcessId == null) return List.of();

        List<ThinkProcessDocument> processes = thinkProcessService.findBySession(session.getTenantId(), sessionId);
        ThinkEngineService engines = thinkEngineServiceProvider.getObject();
        List<String> stoppedNames = new ArrayList<>();
        List<CompletableFuture<Void>> futures = new ArrayList<>();
        for (ThinkProcessDocument p : processes) {
            if (!chatProcessId.equals(p.getParentProcessId())) continue;
            if (p.getStatus() == ThinkProcessStatus.CLOSED) continue;
            stoppedNames.add(p.getName());
            futures.add(laneScheduler.submit(p.getId(), () -> {
                try {
                    engines.stop(p);
                } catch (RuntimeException e) {
                    log.warn("engine.stop failed on cascade child id='{}': {}", p.getId(), e.toString());
                    thinkProcessService.closeProcess(p.getId(), CloseReason.STOPPED);
                }
                return null;
            }));
        }
        joinAll(futures);
        log.info(
                "Stopped {} worker(s) under chat-process of session='{}': {}",
                stoppedNames.size(),
                sessionId,
                stoppedNames);
        return stoppedNames;
    }

    /**
     * Stop a single process on its lane (user-driven WS process-stop).
     * Returns when the lane has finished the {@code engine.stop} call.
     */
    public void stopProcess(ThinkProcessDocument process) {
        ThinkEngineService engines = thinkEngineServiceProvider.getObject();
        try {
            laneScheduler
                    .submit(process.getId(), () -> {
                        try {
                            engines.stop(process);
                        } catch (RuntimeException e) {
                            log.warn("engine.stop failed for process id='{}': {}", process.getId(), e.toString());
                            thinkProcessService.closeProcess(process.getId(), CloseReason.STOPPED);
                        }
                        return null;
                    })
                    .get(LANE_JOIN_TIMEOUT_SECONDS, TimeUnit.SECONDS);
        } catch (InterruptedException ie) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("Interrupted waiting for engine.stop", ie);
        } catch (java.util.concurrent.TimeoutException te) {
            // Queued behind the turn being stopped. Reporting success is
            // honest here — engine.stop will run, it just has not yet.
            log.warn("stopProcess id='{}' — lane busy, engine.stop stays queued", process.getId());
        } catch (ExecutionException ee) {
            Throwable cause = ee.getCause() == null ? ee : ee.getCause();
            throw new IllegalStateException("engine.stop failed: " + cause.getMessage(), cause);
        }
    }

    /**
     * Force-stop a wedged process: the opposite of waiting. Halt flag out
     * first (the prompt channel a mid-turn engine reads), then the CLOSED
     * write immediately and off-lane — a stop that queues behind the turn it
     * should kill is not a stop. {@code engine.stop} is deliberately NOT
     * called: engine shutdown runs on the lane by contract, and waiting for
     * the lane is exactly what cannot be done here. The running turn dies at
     * its next halt check ({@code isHaltRequested}); queued lane work
     * self-cancels because engines skip CLOSED processes.
     *
     * <p>Closes with {@link CloseReason#FORCE} — an operator can then tell
     * "graceful stop landed" from "we cut it". In-flight tool calls are not
     * awaited and their partial work stays as-is: force is a cut, not a
     * rollback.
     */
    public void forceStopProcess(ThinkProcessDocument process) {
        thinkProcessService.requestHalt(process.getId());
        thinkProcessService.closeProcess(process.getId(), CloseReason.FORCE);
        laneScheduler.forget(process.getId());
    }

    /**
     * Graceful stop of every non-CLOSED process of the session — the
     * session-level "stop all" of the insights inspector. Unlike {@link
     * #stopChildrenOfChat} this includes the chat-process itself: the caller
     * is an operator saying "this session shall compute no more", not the
     * foot {@code /stop} command resetting direction.
     *
     * <p>Each {@code engine.stop} runs on its own lane, all lanes in
     * parallel — one wedged lane must not turn the round trip into
     * N × 30s.
     *
     * @return the names of the processes that were stopped
     */
    public List<String> stopAllInSession(String tenantId, String sessionId) {
        ThinkEngineService engines = thinkEngineServiceProvider.getObject();
        List<String> stoppedNames = new ArrayList<>();
        List<CompletableFuture<Void>> futures = new ArrayList<>();
        for (ThinkProcessDocument p : thinkProcessService.findBySession(tenantId, sessionId)) {
            if (p.getStatus() == ThinkProcessStatus.CLOSED) continue;
            stoppedNames.add(p.getName());
            futures.add(laneScheduler.submit(p.getId(), () -> {
                try {
                    engines.stop(p);
                } catch (RuntimeException e) {
                    log.warn("engine.stop failed on session-stop id='{}': {}", p.getId(), e.toString());
                    thinkProcessService.closeProcess(p.getId(), CloseReason.STOPPED);
                }
                return null;
            }));
        }
        joinAll(futures);
        log.info("Stopped {} process(es) of session='{}': {}", stoppedNames.size(), sessionId, stoppedNames);
        return stoppedNames;
    }

    /**
     * Force variant of {@link #stopAllInSession} — same scope (every
     * non-CLOSED process, chat-process included), same cut semantics as
     * {@link #forceStopProcess}.
     *
     * @return the names of the processes that were force-stopped
     */
    public List<String> forceStopAllInSession(String tenantId, String sessionId) {
        List<String> stoppedNames = new ArrayList<>();
        for (ThinkProcessDocument p : thinkProcessService.findBySession(tenantId, sessionId)) {
            if (p.getStatus() == ThinkProcessStatus.CLOSED) continue;
            stoppedNames.add(p.getName());
            forceStopProcess(p);
        }
        log.info("Force-stopped {} process(es) of session='{}': {}", stoppedNames.size(), sessionId, stoppedNames);
        return stoppedNames;
    }

    /**
     * Upper bound on how long a cascade waits for one lane to land.
     *
     * <p>The cascades below genuinely want their lane work finished before
     * they flip the session terminal — but "genuinely want" is not "may wait
     * forever". Every caller is a request thread, and a lane occupied by a
     * model call holds it for as long as the provider takes. Unbounded, a
     * single wedged engine turns a logout or a server shutdown into a hang.
     *
     * <p>Generous on purpose: this is a backstop against a stuck lane, not a
     * latency budget. A cascade that trips it says so and carries on — the
     * lane task itself stays queued and still runs.
     */
    private static final long LANE_JOIN_TIMEOUT_SECONDS = 30;

    private static void joinAll(List<CompletableFuture<Void>> futures) {
        for (CompletableFuture<Void> f : futures) {
            try {
                f.get(LANE_JOIN_TIMEOUT_SECONDS, TimeUnit.SECONDS);
            } catch (InterruptedException ie) {
                Thread.currentThread().interrupt();
                return;
            } catch (java.util.concurrent.TimeoutException te) {
                log.warn("Lane task did not land within {}s — cascade continues without it", LANE_JOIN_TIMEOUT_SECONDS);
            } catch (ExecutionException ee) {
                // Already logged at the lane callback's catch.
            }
        }
    }

    /** Round cap for the cascade drain loop — a backstop against a runaway spawner. */
    private static final int MAX_CASCADE_ROUNDS = 8;

    /**
     * Applies {@code action} to every non-CLOSED think-process of the session,
     * re-scanning after each round until a scan surfaces no new non-terminal
     * process (stable) or {@link #MAX_CASCADE_ROUNDS} is hit.
     *
     * <p>Closes the mid-cascade-spawn window: the lifecycle cascades used to
     * snapshot the process set once, submit their engine actions, join, then
     * flip the session terminal. A child spawned by an in-flight turn (which is
     * serialized on a lane and thus runs after the snapshot) escaped — a running
     * process outside a SUSPENDED/CLOSED/ARCHIVED session. Re-scanning catches it
     * before the flip.
     *
     * @param action submits the per-process engine action and returns its future,
     *               or {@code null} to record the id without an action (e.g. an
     *               already-SUSPENDED process that only needs its lane forgotten)
     * @return the ids of every non-CLOSED process handled, across all rounds
     */
    private List<String> drainSessionProcesses(
            String tenantId,
            String sessionId,
            java.util.function.Function<ThinkProcessDocument, CompletableFuture<Void>> action) {
        java.util.LinkedHashSet<String> handled = new java.util.LinkedHashSet<>();
        boolean stable = false;
        int rounds = 0;
        while (rounds++ < MAX_CASCADE_ROUNDS) {
            List<ThinkProcessDocument> processes = thinkProcessService.findBySession(tenantId, sessionId);
            List<CompletableFuture<Void>> futures = new ArrayList<>();
            boolean sawNew = false;
            for (ThinkProcessDocument p : processes) {
                if (p.getStatus() == ThinkProcessStatus.CLOSED) continue;
                if (!handled.add(p.getId())) continue;
                sawNew = true;
                CompletableFuture<Void> f = action.apply(p);
                if (f != null) futures.add(f);
            }
            if (!sawNew) {
                stable = true;
                break;
            }
            joinAll(futures);
        }
        if (!stable) {
            log.warn(
                    "Session cascade '{}' hit the {}-round drain cap — a process may still "
                            + "be spawning children; proceeding to the terminal flip",
                    sessionId,
                    MAX_CASCADE_ROUNDS);
        }
        return new ArrayList<>(handled);
    }
}
