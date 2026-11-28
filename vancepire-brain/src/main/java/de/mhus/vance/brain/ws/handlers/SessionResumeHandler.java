package de.mhus.vance.brain.ws.handlers;

import de.mhus.vance.api.session.SessionStatus;
import de.mhus.vance.api.thinkprocess.ActiveProcessRef;
import de.mhus.vance.api.thinkprocess.ThinkProcessStatus;
import de.mhus.vance.api.ws.MessageType;
import de.mhus.vance.api.ws.SessionResumeRequest;
import de.mhus.vance.api.ws.SessionResumeResponse;
import de.mhus.vance.api.ws.WebSocketEnvelope;
import de.mhus.vance.brain.events.SessionConnectionRegistry;
import de.mhus.vance.brain.inbox.InboxPendingSummaryPusher;
import de.mhus.vance.brain.permission.RequestAuthority;
import de.mhus.vance.brain.progress.PlanStateInitialPusher;
import de.mhus.vance.brain.progress.ProcessCountsPusher;
import de.mhus.vance.brain.progress.WorkingProjectPusher;
import de.mhus.vance.brain.project.ProjectLifecycleService;
import de.mhus.vance.brain.session.SessionAccess;
import de.mhus.vance.brain.session.SessionLifecycleService;
import de.mhus.vance.brain.thinkengine.ProcessEventEmitter;
import de.mhus.vance.brain.ws.ConnectionContext;
import de.mhus.vance.brain.ws.WebSocketSender;
import de.mhus.vance.brain.ws.WsHandler;
import de.mhus.vance.shared.permission.Action;
import de.mhus.vance.shared.permission.Resource;
import de.mhus.vance.shared.session.SessionDocument;
import de.mhus.vance.shared.session.SessionService;
import de.mhus.vance.shared.thinkprocess.ThinkProcessService;
import java.io.IOException;
import java.util.Optional;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;
import org.springframework.web.socket.WebSocketSession;
import tools.jackson.databind.ObjectMapper;

/**
 * Atomically binds an existing, unbound session to the current connection.
 * Only allowed on a session-less connection. The caller must own the target
 * session (same tenant + user).
 */
@Component
@RequiredArgsConstructor
@Slf4j
public class SessionResumeHandler implements WsHandler {

    private final ObjectMapper objectMapper;
    private final WebSocketSender sender;
    private final SessionService sessionService;
    private final ProjectLifecycleService lifecycleService;
    private final SessionConnectionRegistry connectionRegistry;
    private final de.mhus.vance.brain.events.SessionRosterBroadcaster rosterBroadcaster;
    private final InboxPendingSummaryPusher inboxSummaryPusher;
    private final ProcessCountsPusher processCountsPusher;
    private final PlanStateInitialPusher planStateInitialPusher;
    private final WorkingProjectPusher workingProjectPusher;
    private final RequestAuthority authority;
    private final ThinkProcessService thinkProcessService;
    private final SessionLifecycleService sessionLifecycle;
    private final ProcessEventEmitter processEventEmitter;

    @Override
    public String type() {
        return MessageType.SESSION_RESUME;
    }

    @Override
    public boolean canExecute(ConnectionContext ctx) {
        return !ctx.hasSession();
    }

    @Override
    public void handle(ConnectionContext ctx, WebSocketSession wsSession, WebSocketEnvelope envelope)
            throws IOException {
        SessionResumeRequest request;
        try {
            request = objectMapper.convertValue(envelope.getData(), SessionResumeRequest.class);
        } catch (IllegalArgumentException e) {
            sender.sendError(wsSession, envelope, 400, "Invalid session.resume payload: " + e.getMessage());
            return;
        }
        if (request == null || isBlank(request.getSessionId())) {
            sender.sendError(wsSession, envelope, 400, "sessionId is required");
            return;
        }

        Optional<SessionDocument> existing = sessionService.findBySessionId(request.getSessionId());
        if (existing.isEmpty() || existing.get().getStatus() == SessionStatus.CLOSED) {
            sender.sendError(wsSession, envelope, 404, "Session '" + request.getSessionId() + "' not found");
            return;
        }
        SessionDocument doc = existing.get();
        if (!doc.getTenantId().equals(ctx.getTenantId())) {
            sender.sendError(
                    wsSession, envelope, 403, "Session '" + request.getSessionId() + "' belongs to another tenant");
            return;
        }
        // Same access rule as the REST surfaces — kept in one place so the
        // call sites cannot drift apart (that drift is what let
        // SessionProcessController hand out foreign transcripts).
        if (!SessionAccess.mayAccess(doc, ctx.getUserId())) {
            sender.sendError(
                    wsSession, envelope, 403, "Session '" + request.getSessionId() + "' belongs to another user");
            return;
        }
        // Being allowed in is not the same as owning it: only the owner
        // takes the bind, sets the session profile and resumes engines.
        // A guest on an allowMultipleClients session gets neither.
        boolean isOwner = doc.getUserId().equals(ctx.getUserId());
        authority.enforce(
                ctx, new Resource.Session(doc.getTenantId(), doc.getProjectId(), doc.getSessionId()), Action.START);
        // The project has to run before the session attaches to it. Idempotent.
        lifecycleService.bring(doc.getTenantId(), doc.getProjectId());

        // Concurrent-owner guard: when another *live* connection of the
        // same user already holds this session, a silent takeover starts a
        // connect/kick ping-pong — the kicked window auto-reconnects, re-
        // resumes, kicks back, forever (see planning/archive/session-takeover.md).
        // Refuse with a 409 + machine-readable reason unless the caller
        // explicitly asked to take over (interactive: after a user
        // confirmation; daemon: unconditionally). A *stale* sibling (socket
        // already closed, only a leftover registry / Mongo bind) is not a
        // conflict — fall through and bind, so plain network reconnects
        // never prompt.
        if (isOwner && !request.isTakeover()) {
            boolean liveSibling = connectionRegistry
                    .findForUser(doc.getSessionId(), ctx.getUserId())
                    .map(WebSocketSession::isOpen)
                    .orElse(false);
            if (liveSibling) {
                sender.sendError(
                        wsSession,
                        envelope,
                        409,
                        "Session '" + doc.getSessionId() + "' is open in another connection of the same user",
                        de.mhus.vance.api.ws.ErrorData.REASON_SESSION_BOUND_ELSEWHERE);
                return;
            }
        }

        // Bind strategy depends on who's joining:
        //  - Owner: same-user takeover from a fresh tab / server — the
        //    userId-match above guarantees we're the same human; the
        //    concurrent-owner guard above gated the live-sibling case.
        //  - Non-owner on a shared session: try to claim the Mongo
        //    bind only if it's currently free or stale; never preempt
        //    the owner. If the owner is bound and fresh, we still
        //    accept the connection but it's "secondary" — no Mongo
        //    bind, just an entry in the connection registry so the
        //    broadcast paths reach it.
        boolean bound;
        if (isOwner) {
            bound = sessionService.tryBindWithUserTakeover(doc.getSessionId(), ctx.getEditorId());
            if (!bound) {
                sender.sendError(
                        wsSession, envelope, 409, "Session '" + doc.getSessionId() + "' is closed or archived");
                return;
            }
        } else {
            // Best-effort: gladly take the bind if nobody holds it.
            // Failure is fine — we'll attach as a secondary participant.
            sessionService.tryBind(doc.getSessionId(), ctx.getEditorId());
        }

        ctx.bindSession(doc);
        SessionConnectionRegistry.RegisterResult registerResult = connectionRegistry.register(
                doc.getSessionId(),
                ctx.getUserId(),
                ctx.getEditorId(),
                ctx.getDisplayName(),
                wsSession,
                doc.isAllowMultipleClients());
        if (registerResult.outcome() == SessionConnectionRegistry.RegisterOutcome.REJECTED) {
            // Defensive: tryBindWithUserTakeover above gates same-user-only
            // resumes, so this should be unreachable for a private session.
            // If we do land here, fall back to a 409 so the client knows
            // not to retry blindly.
            sender.sendError(
                    wsSession,
                    envelope,
                    409,
                    "Session '" + doc.getSessionId() + "' is private and already held by another user");
            ctx.unbindSession();
            return;
        }
        SessionConnectionRegistry.closeKicked(registerResult);
        // Initial roster push — see SessionCreateHandler for details.
        if (doc.isAllowMultipleClients()) {
            rosterBroadcaster.sendInitialRoster(doc.getSessionId(), wsSession);
        }
        // Owner-driven session-state changes: profile update +
        // resume cascade. A secondary participant joining a shared
        // session is just a viewer/contributor — they must not flip
        // the per-session profile (would mis-filter the owner's tool
        // surface) and must not wake suspended engines (only the owner
        // controls suspend/resume).
        if (isOwner) {
            thinkProcessService.updateBoundProfileForSession(doc.getSessionId(), ctx.getProfile());
            try {
                sessionLifecycle.resumeSessionCascade(doc.getSessionId(), processEventEmitter);
            } catch (RuntimeException e) {
                log.warn(
                        "Resume cascade failed during session-resume sessionId='{}': {}",
                        doc.getSessionId(),
                        e.toString());
            }
        }
        inboxSummaryPusher.pushIfAny(wsSession, ctx.getTenantId(), ctx.getUserId());
        // Process badge: current worker counts for this session (see
        // ProcessCountsPusher — deltas follow on status transitions).
        processCountsPusher.pushInitial(wsSession, ctx.getTenantId(), doc.getSessionId());
        // Plan/todo state restore: a reconnecting client must see the current
        // plan (Arthur/Eddie Plan-Mode, Frankie/Benjy TodoList) without
        // waiting for the next engine mutation.
        planStateInitialPusher.pushInitial(wsSession, ctx.getTenantId(), doc.getSessionId());
        // Working-project badge: which project the hub's chat-process
        // currently coordinates (Eddie's spot). Deltas follow on every
        // spot mutation via the WorkingProjectChangedEvent.
        workingProjectPusher.pushInitial(wsSession, ctx.getTenantId(), doc.getSessionId());
        // Look up the chat-process name (typically "chat") so the
        // client can set its active-process pointer in the same round
        // trip — same convenience SessionBootstrapResponse provides.
        String chatProcessName = null;
        if (doc.getChatProcessId() != null && !doc.getChatProcessId().isBlank()) {
            chatProcessName = thinkProcessService
                    .findById(doc.getChatProcessId())
                    .map(p -> p.getName())
                    .orElse(null);
        }
        SessionResumeResponse response = SessionResumeResponse.builder()
                .sessionId(doc.getSessionId())
                .projectId(doc.getProjectId())
                .chatProcessName(chatProcessName)
                .activeProcesses(activeProcesses(doc))
                .planStates(planStateInitialPusher.collectPlanStates(ctx.getTenantId(), doc.getSessionId()))
                .build();
        sender.sendReply(wsSession, envelope, MessageType.SESSION_RESUME, response);
    }

    /**
     * The session's processes that are mid-turn, so a client that reconnected
     * into a running turn can restore its busy state instead of showing an
     * idle composer while answers keep arriving.
     *
     * <p>Deliberately <b>not</b> {@link SessionLifecycleService#isInterruptible},
     * which also admits {@code INIT}. The pause path asks "is there a turn to
     * interrupt?"; this one asks "is a turn in flight whose
     * {@code ENGINE_TURN_END} will arrive?" — and those come apart at exactly
     * one status. A process whose engine {@code start()} threw stays in
     * {@code INIT} forever and emits no end frame, so handing it to the client
     * arms a busy indicator that nothing ever clears, re-armed on every
     * reconnect.
     */
    private java.util.List<ActiveProcessRef> activeProcesses(SessionDocument doc) {
        return thinkProcessService.findBySession(doc.getTenantId(), doc.getSessionId()).stream()
                .filter(p -> p.getStatus() == ThinkProcessStatus.RUNNING)
                .map(p -> ActiveProcessRef.builder()
                        .processId(p.getId())
                        .name(p.getName())
                        .build())
                .toList();
    }

    private static boolean isBlank(@org.jspecify.annotations.Nullable String s) {
        return s == null || s.isBlank();
    }
}
