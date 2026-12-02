package de.mhus.vance.brain.ursa;

import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;
import de.mhus.vance.shared.project.ProjectService;
import de.mhus.vance.shared.settings.SettingService;
import java.time.Duration;
import java.time.Instant;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.function.Supplier;
import lombok.extern.slf4j.Slf4j;
import org.jspecify.annotations.Nullable;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

/**
 * Caps how many active configurations of one Ursa trigger kind — scheduler, event, hook — a project may have.
 *
 * <p>Together with the limit each configuration carries (the cron granularity, an event's or hook's rate) this
 * bounds what a project's triggers can cost: <em>number of active configs × load per config</em>.
 *
 * <p>The limit is a setting on the tenant's {@code _tenant} project ({@code ursa.quota.<kind>.maxActive}); unset,
 * blank or {@code <= 0} means no limit. The count is per project and covers the project's <b>own</b> documents:
 * those inherited from {@code _tenant} are written by the operator and always run.
 *
 * <p><b>The documents are never touched.</b> A config over the limit keeps {@code enabled: true} as its author
 * wrote it; it is only not run. That keeps kit-delivered documents intact, loses nothing when the limit is
 * raised again, and covers every way a document can arrive — kit apply, WebDAV, restore, move, REST — because
 * the decision is taken where the config is used, not where it is written. Which configs stay active is decided
 * oldest first (by creation time), so a newly added config never displaces one that already runs.
 *
 * <p>The answer is cached for {@code vance.ursa.quota.cache-ttl} (default {@link #CACHE_TTL}) per project and kind — a changed limit or a new document takes
 * effect within that span. That keeps the check cheap on paths that run per request, such as the event endpoint.
 */
@Service
@Slf4j
public class UrsaQuotaService {

    /** The three Ursa trigger kinds a quota applies to. */
    public enum Kind {
        SCHEDULER("scheduler"),
        EVENT("event"),
        HOOK("hook");

        private final String id;

        Kind(String id) {
            this.id = id;
        }

        /** Setting key on the {@code _tenant} project, e.g. {@code ursa.quota.hook.maxActive}. */
        public String settingKey() {
            return "ursa.quota." + id + ".maxActive";
        }

        /** Singular name for messages: {@code scheduler}, {@code event}, {@code hook}. */
        public String label() {
            return id;
        }
    }

    /**
     * One active config that counts toward the limit.
     *
     * @param key       stable name of the config within its project and kind
     * @param createdAt creation time of its document; {@code null} sorts last
     */
    public record Candidate(String key, @Nullable Instant createdAt) {}

    /** How long a limit and a decision are reused unless {@code vance.ursa.quota.cache-ttl} says otherwise. */
    public static final Duration CACHE_TTL = Duration.ofSeconds(30);

    private final SettingService settingService;
    private final Cache<String, Integer> limits;
    private final Cache<String, Set<String>> decisions;

    @Autowired
    public UrsaQuotaService(
            SettingService settingService, @Value("${vance.ursa.quota.cache-ttl:PT30S}") Duration cacheTtl) {
        this.settingService = settingService;
        this.limits = Caffeine.newBuilder()
                .expireAfterWrite(cacheTtl)
                .maximumSize(10_000)
                .build();
        this.decisions = Caffeine.newBuilder()
                .expireAfterWrite(cacheTtl)
                .maximumSize(10_000)
                .build();
    }

    public UrsaQuotaService(SettingService settingService) {
        this(settingService, CACHE_TTL);
    }

    /** The limit for {@code kind} in {@code tenantId}; {@code 0} when there is none. */
    public int maxActive(String tenantId, Kind kind) {
        return limits.get(tenantId + '/' + kind, k -> {
            int raw = settingService.getIntValue(
                    tenantId, SettingService.SCOPE_PROJECT, ProjectService.TENANT_PROJECT_NAME, kind.settingKey(), 0);
            return Math.max(0, raw);
        });
    }

    /**
     * Whether the config {@code key} is over the limit and so must not run.
     *
     * @param candidates the project's own active configs of this kind. Only asked for when a limit is set and
     *                   the cached decision has run out — an unlimited tenant costs nothing.
     */
    public boolean isOverQuota(
            String tenantId, String projectId, Kind kind, String key, Supplier<List<Candidate>> candidates) {
        return overQuota(tenantId, projectId, kind, candidates).contains(key);
    }

    /**
     * Refuses an interactive write that would activate one config too many. The count is not cached: the caller
     * passes the project's current active configs, read live, so a writer is never told yes on the strength of a
     * stale answer. Does nothing for an unlimited tenant, for a config that is saved disabled, and for one that
     * already counts — editing a running config never needs a free slot.
     *
     * @throws UrsaQuotaExceededException when the project is at its limit and {@code key} is not among
     *                                    {@code current}
     */
    public void requireRoom(
            String tenantId, String projectId, Kind kind, String key, boolean enabled, List<Candidate> current) {
        if (!enabled) {
            return;
        }
        int limit = maxActive(tenantId, kind);
        if (limit <= 0 || current.stream().anyMatch(c -> c.key().equals(key))) {
            return;
        }
        if (current.size() >= limit) {
            log.trace(
                    "Ursa {} quota: refusing '{}' in '{}/{}' — {} of {}",
                    kind,
                    key,
                    tenantId,
                    projectId,
                    current.size(),
                    limit);
            throw new UrsaQuotaExceededException(kind, key, current.size(), limit);
        }
    }

    /** Keys of the configs that are over the limit; empty when none is, or when there is no limit. */
    public Set<String> overQuota(String tenantId, String projectId, Kind kind, Supplier<List<Candidate>> candidates) {
        int limit = maxActive(tenantId, kind);
        if (limit <= 0) {
            return Set.of();
        }
        String cacheKey = tenantId + '/' + projectId + '/' + kind;
        Set<String> cached = decisions.getIfPresent(cacheKey);
        if (cached != null) {
            return cached;
        }
        // Not inside Caffeine's compute: the supplier may read documents, and that must not hold a map lock.
        Set<String> over = select(candidates.get(), limit);
        if (!over.isEmpty()) {
            log.trace(
                    "Ursa {} quota: project '{}/{}' has {} over the limit of {}: {}",
                    kind,
                    tenantId,
                    projectId,
                    over.size(),
                    limit,
                    over);
        }
        decisions.put(cacheKey, over);
        return over;
    }

    /**
     * The configs that do not fit into {@code limit}: all but the {@code limit} oldest. Ties and unknown
     * creation times are broken by key, so the choice is the same on every server and on every call.
     */
    static Set<String> select(List<Candidate> candidates, int limit) {
        if (limit <= 0 || candidates.size() <= limit) {
            return Set.of();
        }
        List<Candidate> ordered = candidates.stream()
                .sorted(Comparator.comparing(Candidate::createdAt, Comparator.nullsLast(Comparator.naturalOrder()))
                        .thenComparing(Candidate::key))
                .toList();
        Set<String> over = new HashSet<>();
        for (int i = limit; i < ordered.size(); i++) {
            over.add(ordered.get(i).key());
        }
        return Set.copyOf(over);
    }
}
