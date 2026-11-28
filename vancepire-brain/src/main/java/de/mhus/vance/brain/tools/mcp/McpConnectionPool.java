package de.mhus.vance.brain.tools.mcp;

import de.mhus.vance.shared.servertool.ServerToolDocument;
import de.mhus.vance.toolpack.ToolInvocationContext;
import de.mhus.vance.toolpack.core.McpJsonRpc;
import de.mhus.vance.toolpack.core.PackHttpClient;
import de.mhus.vance.toolpack.core.SecretResolver;
import de.mhus.vance.toolpack.mcp.McpConfig;
import de.mhus.vance.toolpack.mcp.McpConnection;
import de.mhus.vance.toolpack.mcp.McpHttpTransport;
import de.mhus.vance.toolpack.mcp.McpStdioTransport;
import de.mhus.vance.toolpack.mcp.McpTransport;
import de.mhus.vance.toolpack.mcp.SessionGuard;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import lombok.extern.slf4j.Slf4j;
import org.jspecify.annotations.Nullable;

/**
 * Per-{@code (documentId, tenantId, userId)} {@link McpConnection} cache.
 * User-scoped because the auth header may resolve to a per-user secret and
 * a remote server binds its session id to that credential. Each user
 * therefore gets their own connection.
 *
 * <p>Entries are invalidated by document (server-tool config changed or
 * removed) and all at once on shutdown ({@link #close}).
 *
 * <p>In-memory only; no persistent state. JVM restart drops every
 * subprocess and live HTTP session — {@link McpConnection#ensureInitialized}
 * re-spawns lazily on the next call.
 */
@Slf4j
public final class McpConnectionPool implements AutoCloseable {

    private final PackHttpClient httpClient;
    private final SecretResolver secretResolver;
    private final @Nullable McpLeaseSupport leaseSupport;

    /** Keyed by {@code docId|tenantId|userId}. Anonymous / bootstrap calls keyed with empty user. */
    private final ConcurrentHashMap<String, McpConnection> entries = new ConcurrentHashMap<>();

    public McpConnectionPool(PackHttpClient httpClient, SecretResolver secretResolver) {
        this(httpClient, secretResolver, null);
    }

    public McpConnectionPool(
            PackHttpClient httpClient, SecretResolver secretResolver, @Nullable McpLeaseSupport leaseSupport) {
        this.httpClient = httpClient;
        this.secretResolver = secretResolver == null ? SecretResolver.PASSTHROUGH : secretResolver;
        this.leaseSupport = leaseSupport;
    }

    /**
     * Returns a {@link McpConnection} for the {@code (doc, user)} pair.
     * Reuses the cached connection when one exists for the calling user;
     * otherwise builds a fresh one. Documents without an id (in-memory
     * tests) skip the cache — each call builds a fresh connection.
     */
    public synchronized McpConnection acquire(ServerToolDocument doc, ToolInvocationContext ctx) {
        if (doc.getId() == null) {
            return build(doc, ctx);
        }
        String key = entryKey(doc, ctx);
        McpConnection hit = entries.get(key);
        if (hit != null) {
            return hit;
        }
        McpConnection fresh = build(doc, ctx);
        entries.put(key, fresh);
        return fresh;
    }

    /**
     * Drops every cached connection for {@code docId} (all users); closes
     * each transport. Called by the registry when the server-tool config
     * is replaced or removed.
     */
    public synchronized void invalidate(String docId) {
        String prefix = docId + "|";
        List<String> matching = new ArrayList<>();
        for (String k : entries.keySet()) {
            if (k.startsWith(prefix)) matching.add(k);
        }
        for (String key : matching) {
            closeAndForget(key);
        }
    }

    @Override
    public synchronized void close() {
        for (McpConnection c : entries.values()) {
            try {
                c.close();
            } catch (RuntimeException ex) {
                log.warn("McpConnectionPool: error closing connection on shutdown: {}", ex.toString());
            }
        }
        entries.clear();
    }

    private void closeAndForget(String key) {
        McpConnection hit = entries.remove(key);
        if (hit != null) {
            try {
                hit.close();
            } catch (RuntimeException e) {
                log.warn("McpConnectionPool: error closing connection '{}': {}", key, e.toString());
            }
        }
    }

    private McpConnection build(ServerToolDocument doc, ToolInvocationContext ctx) {
        McpConfig cfg = McpConfig.fromParameters(doc.getParameters());
        McpJsonRpc rpc = new McpJsonRpc();
        McpTransport transport =
                switch (cfg.transport()) {
                    case STDIO -> new McpStdioTransport(cfg, rpc);
                    case HTTP -> new McpHttpTransport(cfg, rpc, httpClient, secretResolver);
                };
        SessionGuard guard = leaseSupport == null || doc.getId() == null
                ? null
                : leaseSupport.createGuard(doc, cfg, ctx, entryKey(doc, ctx));
        return new McpConnection(cfg, transport, ctx, secretResolver, guard);
    }

    /**
     * Revokes one pooled connection by its entry key
     * ({@code docId|tenant|user}) — the lease-revoke path
     * ({@link McpLeaseHandler}). Only the session the revoked claim was
     * issued for is closed: when the entry has meanwhile opened a new
     * session under a new lease, the revocation is stale and ignored.
     * Closing runs the connection's guard (idempotent release of the
     * revoked lease) and terminates the server session via the transport.
     *
     * @return whether a session of this pool held {@code holderToken}
     */
    public synchronized boolean revokeEntry(String key, String holderToken) {
        McpConnection hit = entries.get(key);
        if (hit == null || !holderToken.equals(hit.sessionToken())) {
            return false;
        }
        closeAndForget(key);
        return true;
    }

    /**
     * Terminates a remote HTTP session this server never held — the lease
     * reaper's cleanup after a dead holder server. Builds an unopened
     * transport for the tool's config so the DELETE carries the
     * configured auth resolved under {@code ctx}.
     */
    public void terminateRemoteSession(McpConfig cfg, String sessionId, ToolInvocationContext ctx) {
        if (cfg.transport() != McpConfig.Transport.HTTP) return;
        new McpHttpTransport(cfg, new McpJsonRpc(), httpClient, secretResolver)
                .terminateSession(sessionId, ctx);
    }

    /** {@code docId|tenant|user}. */
    private static String entryKey(ServerToolDocument doc, @Nullable ToolInvocationContext ctx) {
        String tenant = ctx == null ? "" : nullSafe(ctx.tenantId());
        String user = ctx == null ? "" : nullSafe(ctx.userId());
        return doc.getId() + "|" + tenant + "|" + user;
    }

    private static String nullSafe(@Nullable String s) {
        return s == null ? "" : s;
    }

    /** Visible for tests — current cache contents. */
    Map<String, McpConnection> entriesSnapshot() {
        return Map.copyOf(entries);
    }
}
