package de.mhus.vance.shared.messaging;

import java.time.Duration;
import java.util.Map;
import java.util.function.BiConsumer;
import org.jspecify.annotations.Nullable;

/**
 * Live-feature primitives: {@link #publish}/{@link #subscribeAcrossTenants} (pub/sub) and
 * {@link #hashPut}/{@link #hashGetAll} (ephemeral hash state with a TTL).
 *
 * <p>The core ships {@link LocalMessagingService}, which serves the contract inside this process.
 * Another transport can replace it by registering its own bean.
 *
 * <p>Topics are tenant-scoped: {@code vance:{tenant}:{channel}} — membership deltas,
 * document-change events, signals.
 *
 * <p>Subscribing is idempotent per topic: a repeated subscribe is a no-op. A pattern subscribe
 * ({@code vance:*:documents:presence}) hands the handler the topic that actually matched, so the
 * consumer can parse the tenant out of it.
 *
 * <p>Delivery is asynchronous: a handler never runs on the publisher's thread.
 */
public interface MessagingService {

    // ─── topics ───────────────────────────────────────────────────────

    static String topicOf(String tenantId, String channel) {
        return "vance:" + tenantId + ":" + channel;
    }

    // ─── pub/sub ──────────────────────────────────────────────────────

    /** Publish a string-encoded message to {@code vance:{tenant}:{channel}}. */
    void publish(String tenantId, String channel, String message);

    // ─── cross-tenant pattern pub/sub ─────────────────────────────────

    /**
     * Subscribe to a {@code channel} across all tenants via the {@code vance:*:{channel}} pattern.
     * The handler receives the matched topic so the caller can extract the tenant.
     */
    void subscribeAcrossTenants(String channel, BiConsumer<String, String> handler);

    void unsubscribeAcrossTenants(String channel);

    // ─── tenant-scoped HASH state with TTL ────────────────────────────
    //
    // Hash keys are tenant-prefixed exactly like pub/sub topics (`vance:{tenant}:{subKey}`). The
    // TTL is on the whole key and every hashPut refreshes it, so heartbeating any field keeps the
    // roster alive. When a writer stops, the key expires on its own.

    /** Set {@code field → value} on the hash at {@code subKey} and (re)set the key TTL. */
    void hashPut(String tenantId, String subKey, String field, String value, Duration ttl);

    /** All fields of the hash at {@code subKey}; empty when the key is missing or expired. */
    Map<String, String> hashGetAll(String tenantId, String subKey);

    /** Drop one field; an emptied hash disappears. */
    void hashDelete(String tenantId, String subKey, String field);

    /** Refresh the TTL of an existing hash key. */
    void hashRefreshTtl(String tenantId, String subKey, Duration ttl);

    /**
     * Extracts the tenant segment from a {@code vance:{tenant}:{channel}} topic — the form
     * delivered to {@link #subscribeAcrossTenants} handlers. The channel itself may contain colons
     * (e.g. {@code documents:presence}), so only the segment between the first two colons is the
     * tenant. Returns {@code ""} for a malformed topic.
     *
     * <p>Fan-out handlers MUST scope delivery to this tenant: path strings collide
     * across tenants, so an unscoped local fan-out leaks presence/content across tenant
     * boundaries.
     */
    static String tenantFromTopic(@Nullable String topic) {
        if (topic == null) return "";
        int first = topic.indexOf(':');
        if (first < 0) return "";
        int second = topic.indexOf(':', first + 1);
        if (second < 0) return "";
        return topic.substring(first + 1, second);
    }
}
