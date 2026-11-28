package de.mhus.vance.brain.ai;

import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;
import com.github.benmanes.caffeine.cache.Ticker;
import de.mhus.vance.shared.llmusage.CallAttribution;
import de.mhus.vance.shared.session.SessionDocument;
import de.mhus.vance.shared.session.SessionService;
import de.mhus.vance.shared.thinkprocess.ThinkProcessDocument;
import de.mhus.vance.shared.thinkprocess.ThinkProcessService;
import java.time.Duration;
import org.apache.commons.lang3.StringUtils;
import org.jspecify.annotations.Nullable;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

/**
 * Says which user a model call runs for. The one place that turns a
 * {@link CallAttribution} into a login: the power gate and the ledger writer
 * ask here instead of each walking process → session → user on their own.
 *
 * <p>A call that names its user directly is taken at its word. Otherwise the
 * owner of its session is used, or — for a process-only call — the owner of
 * the process's session. A call with neither belongs to nobody, which means no
 * per-user switch applies to it.
 *
 * <p>Resolved owners are cached for {@link #OWNER_TTL}: the lookup runs on every
 * model-call attempt, and a session's owner does not change. A miss is not
 * remembered, the session may simply not be written yet.
 */
@Component
public class CallOwnerResolver {

    /** Bound on remembered owners; the cache evicts, entries are cheap to rebuild. */
    static final int MAX_OWNERS = 10_000;

    /** How long a resolved owner is trusted. Bounds how long a user rename can leave a stale login here. */
    public static final Duration OWNER_TTL = Duration.ofMinutes(5);

    private final SessionService sessionService;
    private final ThinkProcessService thinkProcessService;
    private final Cache<String, String> userBySession;
    private final Cache<String, String> userByProcess;

    @Autowired
    public CallOwnerResolver(SessionService sessionService, ThinkProcessService thinkProcessService) {
        this(sessionService, thinkProcessService, Ticker.systemTicker());
    }

    /** With an explicit clock, for tests that need to age the cache. */
    public CallOwnerResolver(SessionService sessionService, ThinkProcessService thinkProcessService, Ticker ticker) {
        this.sessionService = sessionService;
        this.thinkProcessService = thinkProcessService;
        this.userBySession = ownerCache(ticker);
        this.userByProcess = ownerCache(ticker);
    }

    /** The user the call runs for, {@code null} when it cannot be told. */
    public @Nullable String userOf(CallAttribution attribution) {
        return userOf(attribution.userId(), attribution.sessionId(), attribution.processId());
    }

    /** {@code userId} when given, else the owner of {@code sessionId}, else of the session of {@code processId}. */
    public @Nullable String userOf(@Nullable String userId, @Nullable String sessionId, @Nullable String processId) {
        if (StringUtils.isNotBlank(userId)) {
            return userId;
        }
        if (StringUtils.isNotBlank(sessionId)) {
            return sessionOwner(sessionId);
        }
        if (StringUtils.isNotBlank(processId)) {
            String cached = userByProcess.getIfPresent(processId);
            if (cached != null) {
                return cached;
            }
            String owner = thinkProcessService
                    .findById(processId)
                    .map(ThinkProcessDocument::getSessionId)
                    .filter(StringUtils::isNotBlank)
                    .map(this::sessionOwner)
                    .orElse(null);
            remember(userByProcess, processId, owner);
            return owner;
        }
        return null;
    }

    private @Nullable String sessionOwner(String sessionId) {
        String cached = userBySession.getIfPresent(sessionId);
        if (cached != null) {
            return cached;
        }
        String owner = sessionService
                .findBySessionId(sessionId)
                .map(SessionDocument::getUserId)
                .filter(StringUtils::isNotBlank)
                .orElse(null);
        remember(userBySession, sessionId, owner);
        return owner;
    }

    private static void remember(Cache<String, String> cache, String key, @Nullable String owner) {
        if (owner != null) {
            cache.put(key, owner);
        }
    }

    private static Cache<String, String> ownerCache(Ticker ticker) {
        return Caffeine.newBuilder()
                .ticker(ticker)
                .maximumSize(MAX_OWNERS)
                .expireAfterWrite(OWNER_TTL)
                .build();
    }
}
