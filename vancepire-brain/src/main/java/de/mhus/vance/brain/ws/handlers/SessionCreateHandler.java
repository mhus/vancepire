package de.mhus.vance.brain.ws.handlers;

import de.mhus.vance.api.ws.MessageType;
import de.mhus.vance.api.ws.SessionCreateRequest;
import de.mhus.vance.api.ws.SessionCreateResponse;
import de.mhus.vance.api.ws.WebSocketEnvelope;
import de.mhus.vance.brain.events.SessionConnectionRegistry;
import de.mhus.vance.brain.inbox.InboxPendingSummaryPusher;
import de.mhus.vance.brain.permission.RequestAuthority;
import de.mhus.vance.brain.progress.PlanStateInitialPusher;
import de.mhus.vance.brain.progress.ProcessCountsPusher;
import de.mhus.vance.brain.progress.WorkingProjectPusher;
import de.mhus.vance.brain.project.ProjectLifecycleService;
import de.mhus.vance.brain.session.SessionChatBootstrapper;
import de.mhus.vance.brain.ws.ConnectionContext;
import de.mhus.vance.brain.ws.WebSocketSender;
import de.mhus.vance.brain.ws.WsHandler;
import de.mhus.vance.shared.chat.ChatMessageService;
import de.mhus.vance.shared.home.HomeBootstrapService;
import de.mhus.vance.shared.permission.Action;
import de.mhus.vance.shared.permission.Resource;
import de.mhus.vance.shared.project.ProjectDocument;
import de.mhus.vance.shared.project.ProjectService;
import de.mhus.vance.shared.session.SessionDocument;
import de.mhus.vance.shared.session.SessionService;
import de.mhus.vance.shared.thinkprocess.ThinkProcessDocument;
import de.mhus.vance.shared.thinkprocess.ThinkProcessService;
import java.io.IOException;
import java.util.Optional;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;
import org.springframework.web.socket.WebSocketSession;
import tools.jackson.databind.ObjectMapper;

/**
 * Creates a new session scoped to a project and atomically binds it to the
 * current connection. Only allowed on a session-less connection.
 */
@Component
@RequiredArgsConstructor
@Slf4j
public class SessionCreateHandler implements WsHandler {

    private final ObjectMapper objectMapper;
    private final WebSocketSender sender;
    private final SessionService sessionService;
    private final ProjectService projectService;
    private final ProjectLifecycleService lifecycleService;
    private final SessionConnectionRegistry connectionRegistry;
    private final de.mhus.vance.brain.events.SessionRosterBroadcaster rosterBroadcaster;
    private final SessionChatBootstrapper chatBootstrapper;
    private final ChatMessageService chatMessageService;
    private final InboxPendingSummaryPusher inboxSummaryPusher;
    private final ProcessCountsPusher processCountsPusher;
    private final PlanStateInitialPusher planStateInitialPusher;
    private final WorkingProjectPusher workingProjectPusher;
    private final HomeBootstrapService homeBootstrapService;
    private final RequestAuthority authority;
    private final ThinkProcessService thinkProcessService;

    @Override
    public String type() {
        return MessageType.SESSION_CREATE;
    }

    @Override
    public boolean canExecute(ConnectionContext ctx) {
        return !ctx.hasSession();
    }

    @Override
    public void handle(ConnectionContext ctx, WebSocketSession wsSession, WebSocketEnvelope envelope)
            throws IOException {
        SessionCreateRequest request;
        try {
            request = objectMapper.convertValue(envelope.getData(), SessionCreateRequest.class);
        } catch (IllegalArgumentException e) {
            sender.sendError(wsSession, envelope, 400, "Invalid session.create payload: " + e.getMessage());
            return;
        }
        if (request == null || isBlank(request.getProjectId())) {
            sender.sendError(wsSession, envelope, 400, "projectId is required");
            return;
        }
        authority.enforce(ctx, new Resource.Project(ctx.getTenantId(), request.getProjectId()), Action.START);

        // Lazy Hub-provisioning: a session-create against an unknown
        // _user_<login> project where <login> is a real user triggers
        // the Hub bootstrap on the spot. Robustness against logins
        // that didn't go through the AccessController bootstrap path.
        Optional<ProjectDocument> project =
                homeBootstrapService.resolveOrAutoProvision(ctx.getTenantId(), request.getProjectId());
        if (project.isEmpty()) {
            sender.sendError(wsSession, envelope, 404, "Project '" + request.getProjectId() + "' not found");
            return;
        }
        if (ProjectService.isHomeless(project.get())) {
            sender.sendError(
                    wsSession,
                    envelope,
                    409,
                    SessionBootstrapHandler.homelessRefusal(project.get().getName()));
            return;
        }
        // Workspace init, desired RUNNING and engine bootstrap — without it the session would
        // attach to a project that is not running. Idempotent on an already running one.
        ProjectDocument claimed =
                lifecycleService.bring(ctx.getTenantId(), project.get().getName());

        SessionDocument created = sessionService.create(
                ctx.getTenantId(),
                ctx.getUserId(),
                claimed.getName(),
                ctx.getDisplayName(),
                ctx.getProfile(),
                ctx.getClientVersion(),
                ctx.getClientName());

        boolean bound = sessionService.tryBind(created.getSessionId(), ctx.getEditorId());
        if (!bound) {
            // Freshly created — nobody else could have bound it. If this ever
            // happens, surface the problem and leave the session in Mongo for
            // manual inspection / cleanup rather than silently closing it.
            log.warn("Freshly created session '{}' failed to bind", created.getSessionId());
            sender.sendError(wsSession, envelope, 500, "Session created but could not be bound — please retry");
            return;
        }

        ctx.bindSession(created);
        SessionConnectionRegistry.RegisterResult registerResult = connectionRegistry.register(
                created.getSessionId(),
                ctx.getUserId(),
                ctx.getEditorId(),
                ctx.getDisplayName(),
                wsSession,
                created.isAllowMultipleClients());
        SessionConnectionRegistry.closeKicked(registerResult);
        // Initial roster push — closes the timing gap with the async
        // broadcast that fires from the SessionRosterChangedEvent
        // listener queue. Only useful on shared sessions; private
        // sessions have a roster of size 1 (the owner) and nothing
        // changes on this side.
        if (created.isAllowMultipleClients()) {
            rosterBroadcaster.sendInitialRoster(created.getSessionId(), wsSession);
        }

        // Heads-up: any pending inbox items? Pushed before other frames
        // so the client UI can render the counter early.
        inboxSummaryPusher.pushIfAny(wsSession, ctx.getTenantId(), ctx.getUserId());
        // Same for the process badge. A brand-new session has no workers
        // yet, so this is a deliberate "0" — it clears a stale badge the
        // client may still show from a previous connection.
        processCountsPusher.pushInitial(wsSession, ctx.getTenantId(), created.getSessionId());
        // Plan/todo state restore: a reconnecting client must see the current
        // plan (Arthur/Eddie Plan-Mode, Frankie/Benjy TodoList) without
        // waiting for the next engine mutation.
        planStateInitialPusher.pushInitial(wsSession, ctx.getTenantId(), created.getSessionId());
        // Working-project badge: which project the hub's chat-process
        // currently coordinates (Eddie's spot). Null here — the chat
        // process is spawned below — which is the correct initial state.
        workingProjectPusher.pushInitial(wsSession, ctx.getTenantId(), created.getSessionId());

        // Auto-spawn the session-chat think-process. Greeting is pushed
        // as chat-message-appended frames before the response so the
        // client renders it when the success ack arrives.
        ThinkProcessDocument chatProcess = null;
        try {
            chatProcess = chatBootstrapper.ensureChatProcess(created).orElse(null);
            if (chatProcess != null) {
                // Greeting + any history frames are dispatched by
                // ChatMessageNotificationDispatcher on chatMessageService.append.
                // No replay needed here.
            }
        } catch (RuntimeException e) {
            log.error("Chat-process bootstrap failed for session '{}'", created.getSessionId(), e);
            // Session itself is fine — let the client connect; it just
            // won't have a default chat target. The chatProcessId fields
            // stay null in the response.
        }

        // Propagate the connection profile to every think-process on the
        // session so the per-turn tool filter (Tool.allowedForProfile)
        // sees the current bound profile. Done after chat-process spawn
        // so the freshly created process is included. See
        // engine-message-routing.md §4.1.1.
        thinkProcessService.updateBoundProfileForSession(created.getSessionId(), ctx.getProfile());

        SessionCreateResponse response = SessionCreateResponse.builder()
                .sessionId(created.getSessionId())
                .projectId(created.getProjectId())
                .chatProcessId(chatProcess == null ? null : chatProcess.getId())
                .chatProcessName(chatProcess == null ? null : chatProcess.getName())
                .chatEngine(chatProcess == null ? null : chatProcess.getThinkEngine())
                .build();
        sender.sendReply(wsSession, envelope, MessageType.SESSION_CREATE, response);
    }

    private static boolean isBlank(@org.jspecify.annotations.Nullable String s) {
        return s == null || s.isBlank();
    }
}
