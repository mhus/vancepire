package de.mhus.vance.brain.tools.client;

import de.mhus.vance.api.tools.ToolSpec;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;
import lombok.extern.slf4j.Slf4j;
import org.jspecify.annotations.Nullable;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.web.socket.WebSocketSession;

/**
 * Tracks client-registered tools per session, plus the pending
 * invocations awaiting a {@code client-tool-result}.
 *
 * <p>Only valid inside the server that holds the session's bind — client
 * tools are routed over that one WebSocket. When the session unbinds
 * (graceful close or startup cleanup), {@link #unregister} is called
 * and any pending futures fail fast with a clear message.
 *
 * <p>This is a skeleton: it stores per-session state in memory and
 * assumes a single connection per session. Sharing across servers would
 * need a pub-sub layer; that hasn't been designed yet.
 */
@Component
@Slf4j
public class ClientToolRegistry {

    private final Map<String, Entry> bySession = new ConcurrentHashMap<>();
    private final Map<String, Pending> pending = new ConcurrentHashMap<>();
    private final AtomicLong correlationSeq = new AtomicLong();

    /**
     * Stores the tool registration for {@code sessionId}.
     *
     * <p>One connection can host several tool providers: a desktop-app
     * WebView registers its agent tools AND the web UI's state tools over
     * the same WebSocket. A registration therefore replaces only the
     * {@link ToolSpec#getSource()} groups it declares — tools from other
     * sources survive (the chat page's UI-state tools carry
     * {@code source: "chat"}, the desktop agent tools their own source).
     * Clients that register one flat list (foot: no source set) keep the
     * old behaviour — their re-registration replaces exactly their group.
     * A registration from a <em>different</em> editor replaces the whole
     * entry, as before.
     */
    public void register(String sessionId, String editorId, WebSocketSession wsSession, List<ToolSpec> tools) {
        Entry existing = bySession.get(sessionId);
        Map<String, ToolSpec> byName = new java.util.LinkedHashMap<>();
        if (existing != null && existing.editorId.equals(editorId)) {
            java.util.Set<String> incomingSources = new java.util.HashSet<>();
            for (ToolSpec t : tools) {
                incomingSources.add(t.getSource());
            }
            for (ToolSpec t : existing.tools.values()) {
                if (!incomingSources.contains(t.getSource())) {
                    byName.put(t.getName(), t);
                }
            }
        }
        for (ToolSpec t : tools) {
            byName.put(t.getName(), t);
        }
        bySession.put(sessionId, new Entry(editorId, wsSession, Map.copyOf(byName)));
        log.info("ClientToolRegistry session='{}' registered {} tools: {}", sessionId, byName.size(), byName.keySet());
    }

    /**
     * Removes a session's registration and fails any pending invocations
     * that were waiting for a reply over that connection. Full-session
     * wipe — used by session-unbind / session-close paths.
     */
    public void unregister(String sessionId) {
        Entry removed = bySession.remove(sessionId);
        if (removed == null) return;
        log.info("ClientToolRegistry session='{}' unregistered", sessionId);
        pending.values().removeIf(p -> {
            if (p.sessionId.equals(sessionId)) {
                p.future.completeExceptionally(
                        new IllegalStateException("Client disconnected before answering tool '" + p.toolName + "'"));
                return true;
            }
            return false;
        });
    }

    /**
     * Editor-scoped variant — only removes the registration when the
     * stored entry was the one this {@code editorId} created. Used by
     * the per-connection close path: in a multi-user session a
     * secondary participant's disconnect must not wipe the owner's
     * tool surface (see planning/archive/multi-user-sessions.md §2.5).
     *
     * <p>Returns {@code true} when the entry was actually cleared.
     */
    public boolean unregister(String sessionId, String editorId) {
        Entry current = bySession.get(sessionId);
        if (current == null) return false;
        if (!current.editorId.equals(editorId)) {
            log.debug(
                    "ClientToolRegistry session='{}' close from non-owner "
                            + "editor='{}' — keeping owner-bound tools (owner-editor='{}')",
                    sessionId,
                    editorId,
                    current.editorId);
            return false;
        }
        unregister(sessionId);
        return true;
    }

    /** Tools registered for this session, empty if none. */
    public List<ToolSpec> toolsFor(String sessionId) {
        Entry e = bySession.get(sessionId);
        return e == null ? List.of() : List.copyOf(e.tools.values());
    }

    /** Look up one tool spec by name within a session. */
    public Optional<ToolSpec> find(String sessionId, String name) {
        Entry e = bySession.get(sessionId);
        if (e == null) return Optional.empty();
        return Optional.ofNullable(e.tools.get(name));
    }

    /**
     * Find the entry for an editorId. Used by the cross-side execution
     * registry to route {@code exec_kill}/{@code exec_stat}/{@code exec_tail}
     * to the foot client that owns a particular execution. Linear scan —
     * client count per server is small.
     */
    public Optional<Entry> entryByEditor(String editorId) {
        for (Entry e : bySession.values()) {
            if (e.editorId.equals(editorId)) return Optional.of(e);
        }
        return Optional.empty();
    }

    /** Routing info for invocation — caller writes to the WebSocket. */
    public Optional<Entry> entry(String sessionId) {
        return Optional.ofNullable(bySession.get(sessionId));
    }

    /** Allocates a new correlation id and a future to wait on. */
    public Pending beginInvocation(String sessionId, String toolName) {
        String id = "ct-" + correlationSeq.incrementAndGet();
        Pending p = new Pending(id, sessionId, toolName, new CompletableFuture<>(), Instant.now());
        pending.put(id, p);
        return p;
    }

    /** Matches an incoming result to a pending future. */
    public Optional<Pending> completeInvocation(
            String correlationId,
            @Nullable String deliveringSessionId,
            @Nullable String deliveringEditorId,
            @Nullable Map<String, Object> result,
            @Nullable String error) {
        Pending p = pending.get(correlationId);
        if (p == null) return Optional.empty();
        // Ownership: the result must come from the connection that owns the
        // pending invocation. Correlation ids are a guessable global sequence, so
        // without this a client in session B could complete session A's client_*
        // future with forged content. The owner token in Pending.sessionId is the
        // id the producer used — a real session id (ClientToolSource) OR the
        // connection's editorId (ExecutionRouter) — so match either against the
        // delivering connection. Mismatch → reject WITHOUT removing/completing so
        // the real owner can still deliver (a forgery must not cancel it either).
        boolean owns = p.sessionId.equals(deliveringSessionId) || p.sessionId.equals(deliveringEditorId);
        if (!owns) {
            log.warn(
                    "client-tool result correlation='{}' delivered by session='{}'/editor='{}' but "
                            + "owned by '{}' — rejected",
                    correlationId,
                    deliveringSessionId,
                    deliveringEditorId,
                    p.sessionId);
            return Optional.empty();
        }
        pending.remove(correlationId);
        if (error != null) {
            p.future.completeExceptionally(new ClientToolFailureException(error));
        } else {
            p.future.complete(result == null ? Map.of() : result);
        }
        return Optional.of(p);
    }

    /** Cancels a pending invocation — used on timeout. */
    public void cancel(String correlationId, String reason) {
        Pending p = pending.remove(correlationId);
        if (p != null) {
            p.future.completeExceptionally(new ClientToolFailureException(reason));
        }
    }

    /**
     * Cancels every pending invocation tied to {@code sessionId}, used
     * by {@link de.mhus.vance.brain.ws.handlers.ProcessPauseHandler} so
     * a user-issued PAUSE doesn't leave in-flight {@code client_*}
     * calls dangling. Returns the number of pendings actually cancelled
     * so the handler can log a meaningful summary.
     *
     * <p>Each cancelled pending completes its future with
     * {@link ClientToolFailureException}{@code (reason)} — the engine's
     * tool-call site sees this as a normal tool-error, persists the
     * "cancelled" message, and moves to the next loop boundary where
     * the {@code PAUSED} status check kicks in.
     */
    public int cancelAllForSession(String sessionId, String reason) {
        List<Pending> matches = new ArrayList<>();
        for (Pending p : pending.values()) {
            if (p.sessionId.equals(sessionId)) matches.add(p);
        }
        int cancelled = 0;
        for (Pending m : matches) {
            Pending removed = pending.remove(m.correlationId);
            if (removed == null) continue;
            removed.future.completeExceptionally(new ClientToolFailureException(reason));
            cancelled++;
        }
        return cancelled;
    }

    /**
     * Periodic sweep that surfaces leaks: pending invocations older
     * than {@link #STALE_AFTER} are completed exceptionally and
     * logged WARN. Under healthy operation
     * {@link #completeInvocation} or {@link #cancel} fire well
     * before this — anything that lingers points at a missing
     * cleanup path (cancel never invoked, exception path
     * short-circuited, etc.) and we want it visible.
     */
    @Scheduled(fixedDelayString = "PT30S")
    void sweepStale() {
        Instant deadline = Instant.now().minus(STALE_AFTER);
        List<Pending> stale = new ArrayList<>();
        for (Pending p : pending.values()) {
            if (p.createdAt.isBefore(deadline)) {
                stale.add(p);
            }
        }
        for (Pending p : stale) {
            Pending removed = pending.remove(p.correlationId);
            if (removed == null) continue;
            long ageMs = Duration.between(removed.createdAt, Instant.now()).toMillis();
            log.warn(
                    "ClientToolRegistry leak: pending '{}' tool='{}' session='{}' "
                            + "older than {} (age {} ms) — completing exceptionally",
                    removed.correlationId,
                    removed.toolName,
                    removed.sessionId,
                    STALE_AFTER,
                    ageMs);
            removed.future.completeExceptionally(
                    new ClientToolFailureException("Stale pending swept after " + STALE_AFTER));
        }
    }

    /** Pendings older than this are considered leaked and swept. */
    private static final Duration STALE_AFTER = Duration.ofMinutes(2);

    /** Per-session routing data. Package-private so the source can read it. */
    public record Entry(String editorId, WebSocketSession wsSession, Map<String, ToolSpec> tools) {}

    /** A tool invocation awaiting a reply. */
    public record Pending(
            String correlationId,
            String sessionId,
            String toolName,
            CompletableFuture<Map<String, Object>> future,
            Instant createdAt) {}
}
