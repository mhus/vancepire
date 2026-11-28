package de.mhus.vance.brain.ws;

import de.mhus.vance.api.ws.LiveChannels;
import de.mhus.vance.api.ws.LiveEnvelope;
import de.mhus.vance.api.ws.WebSocketEnvelope;
import de.mhus.vance.brain.ws.clients.RemoteClientChannelHandler;
import de.mhus.vance.brain.ws.documents.DocumentChannelHandler;
import de.mhus.vance.brain.ws.documents.DocumentSubscriberRegistry;
import de.mhus.vance.brain.ws.pointers.PointerBroadcaster;
import de.mhus.vance.brain.ws.pointers.PointerChannelHandler;
import de.mhus.vance.brain.ws.signals.SignalBroadcaster;
import de.mhus.vance.brain.ws.signals.SignalChannelHandler;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;
import org.springframework.web.socket.CloseStatus;
import org.springframework.web.socket.PongMessage;
import org.springframework.web.socket.TextMessage;
import org.springframework.web.socket.WebSocketSession;
import org.springframework.web.socket.handler.ConcurrentWebSocketSessionDecorator;
import org.springframework.web.socket.handler.TextWebSocketHandler;
import tools.jackson.databind.ObjectMapper;

/**
 * WebSocket handler for the user-facing multi-channel endpoint
 * {@code /brain/{tenant}/ws}.
 *
 * <p>The inner {@link WebSocketEnvelope} payload of the {@code session} channel
 * is extracted and dispatched via {@link VanceWebSocketHandler#dispatch}.
 *
 * <p>Connection lifecycle (welcome on open, cleanup on close) is delegated
 * to {@link VanceWebSocketHandler}.
 *
 * <p>Channels without a handler are rejected — see {@code planning/archive/live-ws.md} §6.
 */
@Component
@RequiredArgsConstructor
@Slf4j
public class LiveWebSocketHandler extends TextWebSocketHandler {

    /**
     * WebSocket-session attribute marker: when present and {@code true}, the
     * connection speaks the {@link de.mhus.vance.api.ws.LiveEnvelope}-wrapped
     * protocol. {@link WebSocketSender} reads this flag to decide whether to
     * wrap outgoing frames.
     */
    public static final String ATTR_LIVE_PROTOCOL = "vance.live-protocol";

    /**
     * WebSocket-session attribute holding the {@link ConcurrentWebSocketSessionDecorator}
     * that fronts this connection. Every outbound write must go through it (via
     * {@link #resolveSendTarget}) so a slow/stale client is closed on a buffer/
     * time-limit breach instead of blocking the writing thread. The decorator
     * shares the delegate's attribute map, so it is reachable from either the
     * raw session or the decorator.
     */
    public static final String ATTR_SEND_TARGET = "vance.ws.send-target";

    private static final String CHANNEL_SESSION = "session";
    private static final String CHANNEL_DOCUMENTS = "documents";
    private static final String CHANNEL_POINTERS = "pointers";
    private static final String CHANNEL_SIGNALS = "signals";
    private static final String CHANNEL_CLIENTS = LiveChannels.CLIENTS;

    private final VanceWebSocketHandler chatHandler;
    private final ObjectMapper objectMapper;
    private final WebSocketSender sender;
    private final DocumentChannelHandler documentChannelHandler;
    private final DocumentSubscriberRegistry documentSubscriberRegistry;
    private final PointerChannelHandler pointerChannelHandler;
    private final PointerBroadcaster pointerBroadcaster;
    private final SignalChannelHandler signalChannelHandler;
    private final SignalBroadcaster signalBroadcaster;
    private final RemoteClientChannelHandler remoteClientChannelHandler;
    private final WebSocketKeepAliveService keepAlive;
    private final WsInboundExecutor inbound;
    private final VanceBrainProperties properties;

    @Override
    public void afterConnectionEstablished(WebSocketSession wsSession) throws Exception {
        // Mark the connection so WebSocketSender wraps outgoing frames in a
        // LiveEnvelope. Must happen before chatHandler.afterConnectionEstablished
        // because that already sends the welcome through WebSocketSender.
        wsSession.getAttributes().put(ATTR_LIVE_PROTOCOL, Boolean.TRUE);
        // Front every send with a concurrency-safe, self-evicting decorator so a
        // slow/stale client is closed instead of blocking the writing thread
        // (ping sweep, chat-streaming callback, notification push). Stashed in
        // the shared attribute map; resolved by WebSocketSender on every write.
        ConcurrentWebSocketSessionDecorator decorated = new ConcurrentWebSocketSessionDecorator(
                wsSession, properties.getSendTimeLimitMs(), properties.getSendBufferSizeBytes());
        wsSession.getAttributes().put(ATTR_SEND_TARGET, decorated);
        // Register for server-side keep-alive pings + stale eviction.
        keepAlive.register(decorated);
        chatHandler.afterConnectionEstablished(wsSession);
    }

    @Override
    protected void handlePongMessage(WebSocketSession wsSession, PongMessage message) {
        // Client answered a server keep-alive ping — mark it live so the
        // eviction sweep leaves it alone.
        keepAlive.recordPong(wsSession.getId());
    }

    /**
     * Returns the send target for a connection: the self-evicting
     * {@link ConcurrentWebSocketSessionDecorator} when present (all external
     * Live-WS sessions), else the raw session (undecorated endpoints). The decorator shares the raw session's
     * attribute map, so this resolves correctly from either reference.
     */
    public static WebSocketSession resolveSendTarget(WebSocketSession wsSession) {
        Object target = wsSession.getAttributes().get(ATTR_SEND_TARGET);
        return target instanceof WebSocketSession decorated ? decorated : wsSession;
    }

    /**
     * Hands the frame to {@link WsInboundExecutor} and returns, so the
     * container's read thread stays free to deliver the next frame — and,
     * crucially, the PONG that keeps {@link WebSocketKeepAliveService} from
     * evicting a connection whose handler is merely busy. Ordering within the
     * connection is preserved by the executor.
     */
    @Override
    protected void handleTextMessage(WebSocketSession wsSession, TextMessage message) {
        inbound.submit(wsSession, () -> handleFrame(wsSession, message));
    }

    private void handleFrame(WebSocketSession wsSession, TextMessage message)
            throws Exception {
        ConnectionContext ctx = resolveContext(wsSession);
        // Raw inbound frame — every Live-WS message (the web-UI path),
        // plain, at TRACE. Primary lens for "did the client actually
        // send X?" without inferring from parsed side-effects.
        log.trace("WS inbound [editor={} session={}]: {}",
                ctx.getEditorId(), ctx.getSessionId(), message.getPayload());
        LiveEnvelope live;
        try {
            live = objectMapper.readValue(message.getPayload(), LiveEnvelope.class);
        } catch (Exception parseError) {
            sender.sendError(wsSession, null, 400,
                    "Invalid live envelope: " + parseError.getMessage());
            return;
        }

        String channel = live.getChannel();
        if (channel == null || channel.isBlank()) {
            sender.sendError(wsSession, null, 400, "Live envelope missing 'channel' field");
            return;
        }
        switch (channel) {
            case CHANNEL_SESSION -> handleSessionChannel(wsSession, ctx, live);
            case CHANNEL_DOCUMENTS -> documentChannelHandler.handle(wsSession, ctx, live);
            case CHANNEL_POINTERS -> pointerChannelHandler.handle(wsSession, ctx, live);
            case CHANNEL_SIGNALS -> signalChannelHandler.handle(wsSession, ctx, live);
            case CHANNEL_CLIENTS -> remoteClientChannelHandler.handle(wsSession, ctx, live);
            default -> sender.sendError(wsSession, null, 400,
                    "Channel not supported in v1: '" + channel + "'");
        }
    }

    private void handleSessionChannel(WebSocketSession wsSession, ConnectionContext ctx, LiveEnvelope live)
            throws Exception {
        if (live.getPayload() == null) {
            sender.sendError(wsSession, null, 400,
                    "session-channel frame missing 'payload'");
            return;
        }
        WebSocketEnvelope inner;
        try {
            inner = objectMapper.convertValue(live.getPayload(), WebSocketEnvelope.class);
        } catch (Exception convertError) {
            sender.sendError(wsSession, null, 400,
                    "Invalid session-channel payload: " + convertError.getMessage());
            return;
        }

        chatHandler.dispatch(wsSession, ctx, inner);
    }

    @Override
    public void afterConnectionClosed(WebSocketSession wsSession, CloseStatus status) {
        keepAlive.unregister(wsSession.getId());
        // Before the teardown below: frames still queued for a socket that is
        // gone can no longer be answered, and running them would mutate
        // session state the client will never hear about.
        inbound.forget(wsSession.getId());
        try {
            documentSubscriberRegistry.unsubscribeAll(wsSession);
        } catch (RuntimeException e) {
            log.warn("documents.unsubscribeAll for external='{}' failed: {}",
                    wsSession.getId(), e.toString());
        }
        try {
            pointerBroadcaster.unsubscribeAll(wsSession);
            pointerChannelHandler.forgetConnection(wsSession);
        } catch (RuntimeException e) {
            log.warn("pointers.unsubscribeAll for external='{}' failed: {}",
                    wsSession.getId(), e.toString());
        }
        try {
            signalBroadcaster.unsubscribeAll(wsSession);
        } catch (RuntimeException e) {
            log.warn("signals.unsubscribeAll for external='{}' failed: {}",
                    wsSession.getId(), e.toString());
        }
        try {
            // Both roles at once: this connection may have been a CLI client
            // (drop its roster entry) or a watcher (drop its attachments, and
            // tell the client it lost one so it stops streaming).
            remoteClientChannelHandler.forgetConnection(wsSession);
        } catch (RuntimeException e) {
            log.warn("clients.forgetConnection for external='{}' failed: {}",
                    wsSession.getId(), e.toString());
        }
        chatHandler.afterConnectionClosed(wsSession, status);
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
