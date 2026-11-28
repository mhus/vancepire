package de.mhus.vance.brain.ws;

import de.mhus.vance.api.tools.ToolSpec;
import de.mhus.vance.api.toolhealth.ToolHealthClassification;
import de.mhus.vance.api.toolhealth.ToolHealthScope;
import de.mhus.vance.api.ws.MessageType;
import de.mhus.vance.api.ws.ServerInfo;
import de.mhus.vance.api.ws.WebSocketEnvelope;
import de.mhus.vance.api.ws.WelcomeData;
import de.mhus.vance.brain.events.SessionConnectionRegistry;
import de.mhus.vance.brain.execution.ExecutionRegistryService;
import de.mhus.vance.brain.session.SessionLifecycleService;
import de.mhus.vance.brain.tools.client.ClientToolRegistry;
import de.mhus.vance.shared.permission.PermissionDeniedException;
import de.mhus.vance.shared.session.SessionService;
import de.mhus.vance.shared.toolhealth.ToolHealthService;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;
import org.springframework.web.socket.CloseStatus;
import org.springframework.web.socket.TextMessage;
import org.springframework.web.socket.WebSocketSession;
import org.springframework.web.socket.handler.TextWebSocketHandler;
import tools.jackson.databind.ObjectMapper;

/**
 * Central dispatcher for incoming WebSocket frames.
 *
 * <p>Frame flow (see {@code specification/public/websocket-protokoll.md} §2–§5):
 * <ol>
 *   <li>{@link #afterConnectionEstablished(WebSocketSession)} — attach the
 *       session-less {@link ConnectionContext} created by the handshake
 *       interceptor and send {@code welcome}.</li>
 *   <li>{@link #handleTextMessage(WebSocketSession, TextMessage)} — heartbeat
 *       the bound session (if any), parse the envelope, look up the matching
 *       {@link WsHandler}. If a bound session's heartbeat shows that this server
 *       lost the lease (another server took over, session was closed), drop the
 *       connection.</li>
 *   <li>{@link #afterConnectionClosed(WebSocketSession, CloseStatus)} — release
 *       the bind via {@link SessionService#unbind(String, String)} so the
 *       session can be resumed later.</li>
 * </ol>
 */
@Component
@Slf4j
public class VanceWebSocketHandler extends TextWebSocketHandler {

    private final SessionService sessionService;
    private final SessionLifecycleService sessionLifecycle;
    private final VanceBrainProperties properties;
    private final ObjectMapper objectMapper;
    private final WebSocketSender sender;
    private final ClientToolRegistry clientToolRegistry;
    private final ToolHealthService toolHealthService;
    private final SessionConnectionRegistry connectionRegistry;
    private final ExecutionRegistryService executionRegistry;
    private final de.mhus.vance.brain.script.cortex.ScriptExecutionWsRegistry
            scriptExecutionWsRegistry;
    private final de.mhus.vance.brain.daemon.DaemonRegistry daemonRegistry;
    private final org.springframework.beans.factory.ObjectProvider<
            de.mhus.vance.brain.servertool.ServerToolRegistry> serverToolRegistryProvider;
    private final WsInboundExecutor inbound;
    private final Map<String, WsHandler> handlers;

    public VanceWebSocketHandler(
            SessionService sessionService,
            SessionLifecycleService sessionLifecycle,
            VanceBrainProperties properties,
            ObjectMapper objectMapper,
            WebSocketSender sender,
            ClientToolRegistry clientToolRegistry,
            ToolHealthService toolHealthService,
            SessionConnectionRegistry connectionRegistry,
            ExecutionRegistryService executionRegistry,
            de.mhus.vance.brain.script.cortex.ScriptExecutionWsRegistry scriptExecutionWsRegistry,
            de.mhus.vance.brain.daemon.DaemonRegistry daemonRegistry,
            org.springframework.beans.factory.ObjectProvider<
                    de.mhus.vance.brain.servertool.ServerToolRegistry> serverToolRegistryProvider,
            WsInboundExecutor inbound,
            List<WsHandler> handlers) {
        this.sessionService = sessionService;
        this.sessionLifecycle = sessionLifecycle;
        this.properties = properties;
        this.objectMapper = objectMapper;
        this.sender = sender;
        this.clientToolRegistry = clientToolRegistry;
        this.toolHealthService = toolHealthService;
        this.connectionRegistry = connectionRegistry;
        this.executionRegistry = executionRegistry;
        this.scriptExecutionWsRegistry = scriptExecutionWsRegistry;
        this.daemonRegistry = daemonRegistry;
        this.serverToolRegistryProvider = serverToolRegistryProvider;
        this.inbound = inbound;
        // Wire the stale-sweep callback so dropped daemons trigger a
        // refresh in the affected project — without this, sub-tools of
        // a long-gone daemon would linger in listings until the next
        // discovery cycle.
        daemonRegistry.setOnStaleDrop(key -> {
            de.mhus.vance.brain.servertool.ServerToolRegistry serverTools =
                    this.serverToolRegistryProvider.getIfAvailable();
            if (serverTools == null) return;
            try {
                serverTools.refreshProject(key.tenantId(), key.projectId());
            } catch (RuntimeException e) {
                log.warn("daemon stale-sweep: refreshProject for {} failed: {}", key, e.toString());
            }
        });
        this.handlers = indexHandlers(handlers);
    }

    private static Map<String, WsHandler> indexHandlers(List<WsHandler> handlers) {
        Map<String, WsHandler> index = new HashMap<>();
        for (WsHandler handler : handlers) {
            WsHandler previous = index.putIfAbsent(handler.type(), handler);
            if (previous != null) {
                throw new IllegalStateException(
                        "Duplicate WsHandler for type '" + handler.type() + "': "
                                + previous.getClass().getName() + " vs. "
                                + handler.getClass().getName());
            }
        }
        return Map.copyOf(index);
    }

    @Override
    public void afterConnectionEstablished(WebSocketSession wsSession) throws Exception {
        ConnectionContext ctx = resolveContext(wsSession);
        ctx.attach(wsSession);

        WelcomeData welcome = WelcomeData.builder()
                .userId(ctx.getUserId())
                .displayName(ctx.getDisplayName())
                .tenantId(ctx.getTenantId())
                .editorId(ctx.getEditorId())
                .server(ServerInfo.builder()
                        .version(properties.getServerVersion())
                        .protocolVersion(properties.getProtocolVersion())
                        .pingInterval(properties.getPingIntervalSeconds())
                        .capabilities(properties.getCapabilities())
                        .build())
                .build();

        sender.sendNotification(wsSession, MessageType.WELCOME, welcome);
    }

    /**
     * Same hand-off as {@link LiveWebSocketHandler#handleTextMessage}: this
     * endpoint (the server-to-server chat tunnel) runs the identical handler chain,
     * so it inherits the identical hazard of a waiting handler stalling the
     * whole connection.
     */
    @Override
    protected void handleTextMessage(WebSocketSession wsSession, TextMessage message) {
        inbound.submit(wsSession, () -> handleFrame(wsSession, message));
    }

    private void handleFrame(WebSocketSession wsSession, TextMessage message) throws Exception {
        ConnectionContext ctx = resolveContext(wsSession);
        // Raw inbound frame — every WS message, plain, at TRACE. The
        // single most useful thing when debugging "did the client send
        // X?" without guessing from parsed side-effects.
        log.trace("WS inbound [editor={} session={}]: {}",
                ctx.getEditorId(), ctx.getSessionId(), message.getPayload());
        WebSocketEnvelope envelope;
        try {
            envelope = objectMapper.readValue(message.getPayload(), WebSocketEnvelope.class);
        } catch (Exception parseError) {
            sender.sendError(wsSession, null, 400,
                    "Invalid message envelope: " + parseError.getMessage());
            return;
        }
        dispatch(wsSession, ctx, envelope);
    }

    /**
     * Run a parsed {@link WebSocketEnvelope} through the heartbeat check and
     * the {@link WsHandler} dispatch chain. Public so the Live-WS handler can
     * re-use the same processing pipeline after unwrapping its outer
     * {@link de.mhus.vance.api.ws.LiveEnvelope}.
     */
    public void dispatch(WebSocketSession wsSession, ConnectionContext ctx, WebSocketEnvelope envelope)
            throws Exception {
        if (ctx.hasSession()
                && !sessionService.heartbeat(ctx.getSessionId(), ctx.getEditorId())
                && !reclaimLapsedBind(ctx)) {
            // Another server took the session over, or it was closed. Drop this connection.
            wsSession.close(CloseStatus.POLICY_VIOLATION.withReason("Session no longer bound"));
            return;
        }

        dispatchToHandler(wsSession, ctx, envelope);
    }

    /**
     * Second chance for a heartbeat that missed because the bind lease
     * lapsed rather than because somebody else took the session.
     *
     * <p>The frame we are holding is proof this client is alive, so killing
     * the connection over an expired lease throws away a working session:
     * the client reconnects, re-adopts with {@code takeover}, and loses its
     * per-connection state (registered client-tools, in-flight tool
     * dispatches, busy/progress tracking) while the engine keeps running
     * on the brain. {@code tryBind} only grants the lease when nobody holds
     * it, when we hold it already, or when the current holder itself went
     * stale — a session genuinely taken over by another connection still
     * fails here and the caller closes as before.
     */
    private boolean reclaimLapsedBind(ConnectionContext ctx) {
        String sessionId = ctx.getSessionId();
        if (sessionId == null) return false;
        boolean reclaimed = sessionService.tryBind(sessionId, ctx.getEditorId());
        if (reclaimed) {
            log.info("Re-bound live connection to session '{}' after lease lapse (editor='{}')",
                    sessionId, ctx.getEditorId());
        }
        return reclaimed;
    }

    private void dispatchToHandler(
            WebSocketSession wsSession, ConnectionContext ctx, WebSocketEnvelope envelope)
            throws Exception {
        String type = envelope.getType();
        WsHandler handler = handlers.get(type);
        if (handler == null) {
            sender.sendError(wsSession, envelope, 400, "Unknown message type: " + type);
            return;
        }
        if (!handler.canExecute(ctx)) {
            sender.sendError(wsSession, envelope, 403,
                    ctx.hasSession()
                            ? "Message type '" + type + "' not allowed in current state"
                            : "Message type '" + type + "' requires a bound session");
            return;
        }

        try {
            handler.handle(ctx, wsSession, envelope);
        } catch (PermissionDeniedException e) {
            log.debug("permission denied on '{}': {}", type, e.getMessage());
            sender.sendError(wsSession, envelope, 403, "permission_denied");
        } catch (RuntimeException e) {
            log.warn("Handler for '{}' failed", type, e);
            sender.sendError(wsSession, envelope, 500, e.getMessage());
        }
    }

    @Override
    public void afterConnectionClosed(WebSocketSession wsSession, CloseStatus status) {
        // Ahead of the early return: a tunnel connection without a context
        // still has an inbox to drop. Idempotent, so the Live-WS path calling
        // it first costs nothing.
        inbound.forget(wsSession.getId());
        Object attr = wsSession.getAttributes().get(VanceHandshakeInterceptor.ATTR_CONNECTION);
        if (!(attr instanceof ConnectionContext ctx)) return;
        // Daemon registrations are keyed by ws-session, not session-id —
        // safe to unconditionally call (no-op for non-daemon connections).
        // When a daemon goes away, refresh the affected project's server-
        // tool scope so the now-orphan foot_daemon sub-tools disappear
        // from the registry without waiting for the next discovery pass.
        daemonRegistry.unregister(wsSession).ifPresent(key -> {
            de.mhus.vance.brain.servertool.ServerToolRegistry serverTools =
                    serverToolRegistryProvider.getIfAvailable();
            if (serverTools != null) {
                try {
                    serverTools.refreshProject(key.tenantId(), key.projectId());
                } catch (RuntimeException e) {
                    log.warn("daemon disconnect: refreshProject for {} failed: {}",
                            key, e.toString());
                }
            }
        });
        executionRegistry.removeByFootClient(ctx.getEditorId());
        scriptExecutionWsRegistry.unregisterAllFor(wsSession);
        if (ctx.hasSession()) {
            String sessionId = ctx.getSessionId();
            // Snapshot the client-tools before we unregister so we can
            // mark them DOWN in the tool-health doc — once unregister
            // runs the registry no longer knows what was there.
            // Editor-scoped: in a multi-user session, a secondary
            // participant's close must not wipe the owner's tools.
            // (see planning/archive/multi-user-sessions.md §2.5).
            List<ToolSpec> clientTools = clientToolRegistry.toolsFor(sessionId);
            boolean wipedTools = clientToolRegistry.unregister(sessionId, ctx.getEditorId());
            if (wipedTools) {
                markClientToolsUnavailable(ctx.getTenantId(), sessionId, clientTools);
            }
            connectionRegistry.unregister(sessionId, ctx.getEditorId());
            // Bind-holder escalation (multi-user — see
            // planning/archive/multi-user-sessions.md §3b): if the leaving
            // connection held the Mongo bind but other connections
            // remain in the session, hand the bind over to a survivor
            // and skip the onDisconnect lifecycle. The session stays
            // live for the participants who are still attached.
            java.util.Optional<de.mhus.vance.brain.events.ConnectionEntry> survivor =
                    connectionRegistry.firstEntry(sessionId);
            if (survivor.isPresent()
                    && sessionService.tryEscalateBind(
                            sessionId,
                            ctx.getEditorId(),
                            survivor.get().editorId())) {
                log.debug("Connection close: bind escalated for session='{}'", sessionId);
            } else {
                sessionService.unbind(sessionId, ctx.getEditorId());
                // Drive the per-session onDisconnect policy AFTER the
                // connection bookkeeping has been cleared. The lifecycle
                // service may suspend / close the session; engines on
                // the lane finish at the next safe boundary.
                try {
                    sessionLifecycle.onDisconnect(sessionId);
                } catch (RuntimeException e) {
                    log.warn("onDisconnect dispatch failed for session='{}'", sessionId, e);
                }
            }
        }
    }

    private void markClientToolsUnavailable(
            String tenantId, String sessionId, List<ToolSpec> tools) {
        if (tools.isEmpty()) return;
        for (ToolSpec spec : tools) {
            try {
                toolHealthService.markUnavailable(
                        tenantId,
                        ToolHealthScope.SESSION,
                        sessionId,
                        spec.getName(),
                        ToolHealthClassification.TECHNICALLY_BROKEN,
                        null,
                        "Client disconnected — tool reachable again on next bind",
                        "ws-disconnect");
            } catch (RuntimeException e) {
                log.warn("markUnavailable for client tool '{}' on session '{}' failed: {}",
                        spec.getName(), sessionId, e.toString());
            }
        }
    }

    private static ConnectionContext resolveContext(WebSocketSession wsSession) {
        Object attr = wsSession.getAttributes().get(VanceHandshakeInterceptor.ATTR_CONNECTION);
        if (!(attr instanceof ConnectionContext ctx)) {
            throw new IllegalStateException(
                    "No ConnectionContext attached — handshake interceptor did not run");
        }
        return ctx;
    }
}
