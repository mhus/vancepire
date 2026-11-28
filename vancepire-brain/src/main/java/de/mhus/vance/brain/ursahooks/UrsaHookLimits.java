package de.mhus.vance.brain.ursahooks;

import de.mhus.vance.brain.ursa.UrsaRateLimiter;
import de.mhus.vance.brain.ursa.UrsaSkipNotices;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/**
 * How often, and how many at once, a hook may run.
 *
 * <p>A hook fires from inside the brain, so unlike an inbound event no caller paces it: a lifecycle event that
 * happens often makes its hook run often. Each hook therefore carries two limits — a token bucket for the rate
 * ({@code rateLimit.perMinute}, default {@code vance.hooks.rate-limit-per-minute}) and a cap on runs in flight,
 * running or still queued ({@code maxConcurrent}, default {@code vance.hooks.max-concurrent}). {@code 0} switches
 * a limit off. Together with the number of active hooks they bound what a project's hooks can cost.
 *
 * <p>Everything is in memory and per server. A project's hooks fire on the server that holds it, so there the limits
 * are exact; after a restart or a handover the buckets start full, which costs one burst and nothing else.
 *
 * <p>A turned-away fire is skipped, never queued: a queue only moves the load, and behind a hook that feeds
 * itself it grows without end. The skip is not silent — {@link #skipNotice} hands the dispatcher one message
 * per hook and hour to put into the activity feed, counting the skips it stands for.
 */
@Component
class UrsaHookLimits {

    private final UrsaRateLimiter rateLimiter;
    private final int defaultRatePerMinute;
    private final int defaultMaxConcurrent;

    /** Runs in flight per hook; an entry disappears when its count reaches zero. */
    private final ConcurrentMap<String, Integer> inFlight = new ConcurrentHashMap<>();

    /** Skip notices per hook, throttled to one per hour. */
    private final UrsaSkipNotices notices;

    @Autowired
    UrsaHookLimits(
            UrsaRateLimiter rateLimiter,
            @Value("${vance.hooks.rate-limit-per-minute:60}") int defaultRatePerMinute,
            @Value("${vance.hooks.max-concurrent:4}") int defaultMaxConcurrent) {
        this(rateLimiter, defaultRatePerMinute, defaultMaxConcurrent, new UrsaSkipNotices());
    }

    UrsaHookLimits(
            UrsaRateLimiter rateLimiter, int defaultRatePerMinute, int defaultMaxConcurrent, UrsaSkipNotices notices) {
        this.rateLimiter = rateLimiter;
        this.defaultRatePerMinute = defaultRatePerMinute;
        this.defaultMaxConcurrent = defaultMaxConcurrent;
        this.notices = notices;
    }

    /**
     * Ask whether {@code def} may run now. Empty means yes, and the caller then holds a slot it must hand back
     * through {@link #release}. Otherwise the reason it may not — and nothing is held.
     */
    Optional<String> tryAcquire(String tenantId, String projectId, UrsaHookDef def) {
        String key = key(tenantId, projectId, def);
        int maxConcurrent = def.maxConcurrent() != null ? def.maxConcurrent() : defaultMaxConcurrent;
        if (!takeSlot(key, maxConcurrent)) {
            return Optional.of("already " + maxConcurrent + " run(s) of this hook in flight");
        }
        int perMinute = def.rateLimitPerMinute() != null ? def.rateLimitPerMinute() : defaultRatePerMinute;
        if (rateLimiter.refusal(key, perMinute).isPresent()) {
            // The bucket said no after the slot was taken: give it back, or a rate-limited hook would
            // leak a slot per refusal and end up blocked by its own concurrency cap.
            release(tenantId, projectId, def);
            return Optional.of("more than " + perMinute + " runs per minute");
        }
        return Optional.empty();
    }

    /** Hand back the slot {@link #tryAcquire} granted. */
    void release(String tenantId, String projectId, UrsaHookDef def) {
        inFlight.computeIfPresent(key(tenantId, projectId, def), (k, n) -> n <= 1 ? null : n - 1);
    }

    /**
     * Count one skip of {@code def} and say whether it is time to tell someone: the message for the activity
     * feed at most once per hook and hour, otherwise empty. See {@link UrsaSkipNotices}.
     */
    Optional<String> skipNotice(String tenantId, String projectId, UrsaHookDef def, String reason) {
        return notices.note(key(tenantId, projectId, def), reason);
    }

    private boolean takeSlot(String key, int maxConcurrent) {
        if (maxConcurrent <= 0) return true;
        boolean[] taken = new boolean[1];
        inFlight.compute(key, (k, n) -> {
            int current = n == null ? 0 : n;
            if (current >= maxConcurrent) return n;
            taken[0] = true;
            return current + 1;
        });
        return taken[0];
    }

    private static String key(String tenantId, String projectId, UrsaHookDef def) {
        return tenantId + '/' + projectId + '/' + def.sourceKey();
    }
}
