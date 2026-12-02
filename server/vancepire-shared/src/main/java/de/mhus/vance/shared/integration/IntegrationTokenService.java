package de.mhus.vance.shared.integration;

import java.security.SecureRandom;
import java.time.Duration;
import java.time.Instant;
import java.util.Base64;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import lombok.extern.slf4j.Slf4j;
import org.jspecify.annotations.Nullable;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.data.mongodb.core.MongoTemplate;
import org.springframework.data.mongodb.core.query.Criteria;
import org.springframework.data.mongodb.core.query.Query;
import org.springframework.data.mongodb.core.query.Update;
import org.springframework.stereotype.Service;

/**
 * Data owner of {@link IntegrationTokenDocument} — mint, list, revoke, and the
 * per-request liveness check that makes a long-lived token revocable.
 *
 * <p><b>Fail-closed on an unknown token id.</b> A {@code jti} with no row is
 * rejected exactly like a revoked one. That covers the two ways a row can be
 * missing — a mint that died between signing and writing, and a row deleted by
 * hand — and both should stop the token rather than let it through.
 *
 * <p><b>The liveness check is cached, and the cache TTL is the revocation
 * latency.</b> This is the whole design trade and it is worth being explicit
 * about: without a cache every request costs a Mongo read; with an unbounded
 * cache a revoked token keeps working. A short window (default 30 s) makes the
 * normal case a map hit while bounding the damage of a revocation to seconds —
 * and, crucially, that bound is a number the operator sets, not one baked into
 * a token that was issued a year ago. Revoking on <em>this</em> server evicts
 * immediately; other servers notice within the window. No cross-process invalidation
 * channel is built for that, because a channel that can fail silently would
 * make the bound less trustworthy, not more.
 *
 * <p>{@link #lastUsedAt} is written at most once per cache window, from the
 * same miss that reloads the row. A write per request would be a database write
 * on every call of an endpoint whose whole point is being cheap; a write per
 * window still answers the only question this field exists for — "is anything
 * still using this token".
 */
@Service
@Slf4j
public class IntegrationTokenService {

    /** Token ids are opaque; 128 bits is plenty and keeps the claim short. */
    private static final int TOKEN_ID_BYTES = 16;

    private final IntegrationTokenRepository repository;
    private final MongoTemplate mongoTemplate;
    private final Duration cacheTtl;
    private final SecureRandom random = new SecureRandom();

    /**
     * {@code tokenId -> } the decision and when it was taken. Bounded in
     * practice by the number of live tokens, which is a human-scale number:
     * one per integration a person set up.
     */
    private final ConcurrentHashMap<String, Decision> cache = new ConcurrentHashMap<>();

    private record Decision(boolean active, Instant takenAt) {}

    public IntegrationTokenService(
            IntegrationTokenRepository repository,
            MongoTemplate mongoTemplate,
            @Value("${vance.integration-token.cache-ttl-seconds:30}") long cacheTtlSeconds) {
        this.repository = repository;
        this.mongoTemplate = mongoTemplate;
        this.cacheTtl = Duration.ofSeconds(Math.max(0, cacheTtlSeconds));
    }

    /** Address one row. Tenant is never part of it — {@code tokenId} is unique. */
    private static Query byTokenId(String tokenId) {
        return new Query(Criteria.where("tokenId").is(tokenId));
    }

    /**
     * Mint a registry row and return it. The caller signs a token carrying the
     * returned {@link IntegrationTokenDocument#getTokenId()} as {@code jti}.
     *
     * <p>The row is written <em>before</em> the token is signed so the failure
     * mode is a row without a token (harmless — it authenticates nothing and
     * shows up in the owner's list to be revoked) rather than a token without a
     * row (which would be unrevocable if absence meant "allow" — it does not,
     * but relying on that ordering as well costs nothing).
     *
     */
    public IntegrationTokenDocument create(
            String tenantId,
            String userId,
            List<String> scopeProfiles,
            @Nullable String projectId,
            String label,
            @Nullable String createdBy,
            @Nullable Instant expiresAt,
            @Nullable Integer idleDays) {
        IntegrationTokenDocument doc = IntegrationTokenDocument.builder()
                .tokenId(newTokenId())
                .tenantId(tenantId)
                .userId(userId)
                .scopeProfiles(List.copyOf(scopeProfiles))
                .projectId(projectId)
                .label(label)
                .createdAt(Instant.now())
                .createdBy(createdBy)
                .expiresAt(expiresAt)
                .idleDays(idleDays)
                .build();
        IntegrationTokenDocument saved = repository.save(doc);
        log.info(
                "IntegrationTokenService.create tenant='{}' user='{}' profiles={} "
                        + "project='{}' label='{}' expiresAt={}",
                tenantId,
                userId,
                scopeProfiles,
                projectId == null ? "" : projectId,
                label,
                expiresAt);
        return saved;
    }

    /**
     * Whether the token behind {@code tokenId} may still authenticate a
     * request, for the identity the presented claims assert.
     *
     * <p>The identity cross-check is not redundant with the signature: the
     * signature proves the claims were minted by us, this proves they were
     * minted as <em>this</em> row. Without it a token whose row was later
     * re-created for another user would keep the old claims alive.
     *
     * @param clientIp IP of the requesting client, written lazily onto
     *                 {@link IntegrationTokenDocument#getLastUsedIp()} for
     *                 visibility in "Apps with Zugriff". {@code null} when the
     *                 caller does not have an IP to supply (tests, internal
     *                 callers).
     */
    public boolean isActive(
            String tokenId, String tenantId, String userId, @Nullable String projectId, @Nullable String clientIp) {
        Decision cached = cache.get(tokenId);
        if (cached != null && fresh(cached)) {
            return cached.active();
        }
        boolean active = loadAndCheck(tokenId, tenantId, userId, projectId, clientIp);
        cache.put(tokenId, new Decision(active, Instant.now()));
        return active;
    }

    /**
     * Back-compat overload for callers without a client IP — used by tests
     * and any future internal caller. Delegates with a {@code null} IP.
     */
    public boolean isActive(String tokenId, String tenantId, String userId, @Nullable String projectId) {
        return isActive(tokenId, tenantId, userId, projectId, null);
    }

    private boolean loadAndCheck(
            String tokenId, String tenantId, String userId, @Nullable String projectId, @Nullable String clientIp) {
        IntegrationTokenDocument doc = repository.findByTokenId(tokenId).orElse(null);
        if (doc == null) {
            log.debug("Integration token '{}' rejected: no registry row", tokenId);
            return false;
        }
        if (doc.getRevokedAt() != null) {
            log.debug("Integration token '{}' rejected: revoked at {}", tokenId, doc.getRevokedAt());
            return false;
        }
        if (!tenantId.equals(doc.getTenantId()) || !userId.equals(doc.getUserId())) {
            log.debug(
                    "Integration token '{}' rejected: identity mismatch — " + "claims {}/{} row {}/{}",
                    tokenId,
                    tenantId,
                    userId,
                    doc.getTenantId(),
                    doc.getUserId());
            return false;
        }
        // The project pin, cross-checked the same way and for the same reason:
        // the signature proves the claims were minted by us, this proves they
        // were minted as *this* row. It is what makes a project rename stop the
        // token instead of quietly re-aiming it — the claim cannot follow a
        // rename (it is signed), so a row that has moved no longer describes
        // the token that names it. Without this a token minted for a project
        // later renamed away would confine to whatever *new* project inherits
        // that name.
        if (!Objects.equals(projectId, doc.getProjectId())) {
            log.debug(
                    "Integration token '{}' rejected: project pin '{}' no longer matches "
                            + "the row's '{}' — the project was probably renamed",
                    tokenId,
                    projectId,
                    doc.getProjectId());
            return false;
        }
        // The signature check already refuses an expired token; this is the row
        // saying the same thing, and it is the one that still answers after a
        // token was minted without an expiry at all.
        if (doc.getExpiresAt() != null && doc.getExpiresAt().isBefore(Instant.now())) {
            log.debug("Integration token '{}' rejected: expired at {}", tokenId, doc.getExpiresAt());
            return false;
        }
        // An atomic $set, never a save() of the row we just read. A full-document
        // write here would be a lost update on the one field that must never
        // lose: request loads the row, the owner revokes, the request writes its
        // stale copy back — and revokedAt is silently null again, permanently.
        // The row *is* the revocation channel, so its writes touch one field
        // each and never carry a snapshot of the others.
        Update touch = new Update().set("lastUsedAt", Instant.now());
        if (clientIp != null) {
            touch.set("lastUsedIp", clientIp);
        }
        mongoTemplate.updateFirst(byTokenId(tokenId), touch, IntegrationTokenDocument.class);
        return true;
    }

    private boolean fresh(Decision decision) {
        return !cacheTtl.isZero()
                && Duration.between(decision.takenAt(), Instant.now()).compareTo(cacheTtl) < 0;
    }

    /** The owner's own tokens, newest first. Never carries a token value. */
    public List<IntegrationTokenDocument> list(String tenantId, String userId) {
        return repository.findByTenantIdAndUserIdOrderByCreatedAtDesc(tenantId, userId);
    }

    public Optional<IntegrationTokenDocument> find(String tenantId, String tokenId) {
        return repository.findByTokenId(tokenId).filter(d -> tenantId.equals(d.getTenantId()));
    }

    /**
     * Revoke a token. Idempotent — revoking an already-revoked token keeps the
     * original timestamp, because when it stopped working is the interesting
     * fact and a second call should not rewrite it.
     *
     * @return true when a row was found (whether or not it was already revoked)
     */
    public boolean revoke(String tenantId, String tokenId) {
        IntegrationTokenDocument doc = repository.findByTokenId(tokenId).orElse(null);
        if (doc == null || !tenantId.equals(doc.getTenantId())) {
            return false;
        }
        // Conditional on revokedAt still being unset, which is what keeps the
        // original timestamp on a second call — no read-then-write, so two
        // concurrent revokes cannot each believe they were the first.
        long revoked = mongoTemplate
                .updateFirst(
                        byTokenId(tokenId)
                                .addCriteria(Criteria.where("revokedAt").is(null)),
                        new Update().set("revokedAt", Instant.now()),
                        IntegrationTokenDocument.class)
                .getModifiedCount();
        if (revoked > 0) {
            log.info(
                    "IntegrationTokenService.revoke tenant='{}' user='{}' tokenId='{}'",
                    tenantId,
                    doc.getUserId(),
                    tokenId);
        }
        // Local eviction so a revocation is immediate on the server that took it.
        cache.remove(tokenId);
        return true;
    }

    private String newTokenId() {
        byte[] bytes = new byte[TOKEN_ID_BYTES];
        random.nextBytes(bytes);
        return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
    }

    /**
     * Set a sliding-lifetime token's {@link IntegrationTokenDocument#getExpiresAt()}
     * to {@code now + idleDays} on a successful run, so a continuously-used
     * token never trips over its own fixed expiry. See
     * {@code planning/user-backup.md} §7.6.
     *
     * <p>The update is conditional on the row still being alive: {@code revokedAt
     * == null} AND {@code expiresAt > now}. Both halves matter:
     * <ul>
     *   <li>{@code revokedAt == null} — a revoked token cannot be brought back.
     *       The owner revoked it for a reason; the next successful run from
     *       the thief should not undo that.</li>
     *   <li>{@code expiresAt > now} — an expired-but-not-revoked token is
     *       dead from the cache's point of view, and {@link #isActive}
     *       already rejected it on the last request. Extending it would be
     *       resurrecting a forgotten credential, exactly the failure mode the
     *       sliding-lifetime design avoids.</li>
     * </ul>
     *
     * <p>One atomic {@code \$set}, never a read-then-write: a concurrent
     * {@link #revoke} between load and write would be undone by a stale save
     * (the row is the revocation channel — same reasoning as the
     * {@code lastUsedAt} write in {@link #loadAndCheck}).
     *
     * @return {@code true} when the row was extended, {@code false} when the
     *         token was already revoked or had expired (the caller treats
     *         this as a sign the tool should stop, not retry)
     */
    public boolean extend(String tokenId) {
        IntegrationTokenDocument doc = repository.findByTokenId(tokenId).orElse(null);
        if (doc == null) {
            log.debug("IntegrationTokenService.extend rejected: no registry row for '{}'", tokenId);
            return false;
        }
        Integer idleDays = doc.getIdleDays();
        if (idleDays == null || idleDays <= 0) {
            // A non-sliding token has no business being extended — the design
            // says the property lives on the profile, and a profile that did
            // not opt in should never reach this path. Logged as INFO, not
            // DEBUG, because the only way a non-sliding token gets here is a
            // caller bug — the liveness signal is wired to the profile for a
            // reason.
            log.info(
                    "IntegrationTokenService.extend rejected: token '{}' has no idleDays (not a sliding-lifetime token)",
                    tokenId);
            return false;
        }
        Instant newExpiry = Instant.now().plus(Duration.ofDays(idleDays));
        long modified = mongoTemplate
                .updateFirst(
                        new Query(Criteria.where("tokenId")
                                .is(tokenId)
                                .and("revokedAt")
                                .is(null)
                                .and("expiresAt")
                                .gt(Instant.now())),
                        new Update().set("expiresAt", newExpiry),
                        IntegrationTokenDocument.class)
                .getModifiedCount();
        if (modified == 0) {
            // Either revoked, expired, or both — the cache eviction is safe
            // regardless; the next isActive() will reload.
            cache.remove(tokenId);
            log.debug("IntegrationTokenService.extend rejected: token '{}' is revoked or already expired", tokenId);
            return false;
        }
        // Local cache eviction: the next isActive() call will re-read the row
        // with the new expiry, so the extended token is recognised immediately
        // on this server. Other servers notice within the cache window.
        cache.remove(tokenId);
        log.debug("IntegrationTokenService.extend tokenId='{}' newExpiresAt={}", tokenId, newExpiry);
        return true;
    }
}
