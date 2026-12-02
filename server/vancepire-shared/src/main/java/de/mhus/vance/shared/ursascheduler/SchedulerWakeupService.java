package de.mhus.vance.shared.ursascheduler;

import de.mhus.vance.api.ursascheduler.SchedulerGranularity;
import de.mhus.vance.api.ursascheduler.SchedulerSource;
import java.time.DateTimeException;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import lombok.extern.slf4j.Slf4j;
import org.jspecify.annotations.Nullable;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.data.mongodb.core.MongoTemplate;
import org.springframework.data.mongodb.core.query.Criteria;
import org.springframework.data.mongodb.core.query.Query;
import org.springframework.scheduling.support.CronExpression;
import org.springframework.stereotype.Service;

/**
 * Keeps {@link SchedulerWakeupDocument} — the "next fire" index — in line with
 * the scheduler documents.
 *
 * <p>The next fire time is computed here, in {@code vance-shared}, from the
 * document alone: the same parser, the same timezone rule, the same cron
 * granularity ({@link CronGranularityPolicy}) and the same "already fired"
 * marker ({@link UrsaOneShotFireService}) that the brain's trigger uses. That
 * is the point of the index — a server that does not hold the project can still
 * say when it is due. It also means the two must agree on <em>which</em>
 * schedulers can fire at all, which is why {@link #nextFire} mirrors the
 * brain's registration refusals (disabled, bad timezone, no {@code runAs}).
 *
 * <p>Writes only when the value changed, so the periodic reconcile costs reads
 * and no disk writes in the steady state.
 */
@Service
@Slf4j
public class SchedulerWakeupService {

    private final MongoTemplate mongoTemplate;
    private final UrsaSchedulerLoader loader;
    private final UrsaOneShotFireService oneShotFireService;
    private final SchedulerGranularity granularity;

    public SchedulerWakeupService(
            MongoTemplate mongoTemplate,
            UrsaSchedulerLoader loader,
            UrsaOneShotFireService oneShotFireService,
            @Value("${vance.scheduler.granularity:minutes}") String granularityRaw) {
        this.mongoTemplate = mongoTemplate;
        this.loader = loader;
        this.oneShotFireService = oneShotFireService;
        this.granularity = CronGranularityPolicy.parse(granularityRaw);
    }

    /**
     * When {@code scheduler} fires next after {@code now}, or empty when it
     * cannot fire. Pure apart from the one-shot marker lookup.
     */
    public Optional<Instant> nextFire(String tenantId, String projectId, ResolvedUrsaScheduler scheduler, Instant now) {
        if (!scheduler.enabled() || scheduler.effectiveRunAs() == null) {
            return Optional.empty();
        }
        ZoneId zone;
        try {
            String tz = scheduler.timezone();
            zone = (tz == null || tz.isBlank()) ? ZoneId.of("UTC") : ZoneId.of(tz);
        } catch (DateTimeException ex) {
            return Optional.empty();
        }
        if (scheduler.isOneShot()) {
            Instant at = scheduler.at();
            if (at == null || oneShotFireService.hasFired(tenantId, projectId, scheduler.name(), at)) {
                return Optional.empty();
            }
            return Optional.of(at);
        }
        String cron = scheduler.cron();
        if (cron == null) {
            return Optional.empty();
        }
        try {
            String effective = CronGranularityPolicy.apply(
                    cron, granularity, CronGranularityPolicy.spreadKey(tenantId, projectId, scheduler.name()));
            ZonedDateTime next = CronExpression.parse(effective).next(now.atZone(zone));
            return next == null ? Optional.empty() : Optional.of(next.toInstant());
        } catch (RuntimeException ex) {
            return Optional.empty();
        }
    }

    /**
     * Recomputes every project-level scheduler of one project: writes the rows
     * that changed and removes the ones that no longer apply.
     *
     * @return how many rows were written or removed — zero in the steady state
     */
    public int refreshProject(String tenantId, String projectId) {
        Instant now = Instant.now();
        List<String> keep = new ArrayList<>();
        int changed = 0;
        for (ResolvedUrsaScheduler scheduler : loader.listAll(tenantId, projectId)) {
            if (scheduler.source() != SchedulerSource.PROJECT) continue;
            Optional<Instant> next = nextFire(tenantId, projectId, scheduler, now);
            if (next.isEmpty()) continue;
            keep.add(scheduler.name());
            if (isMissedSlot(tenantId, projectId, scheduler, now)) continue;
            if (write(tenantId, projectId, scheduler.name(), next.get())) changed++;
        }
        changed += (int) removeExcept(tenantId, projectId, keep);
        return changed;
    }

    /**
     * Whether the stored row is a tick that is overdue and still the one this
     * scheduler is due for. Such a row stays: moving it to the next future slot
     * would hide the missed tick from the wakeup round and the catch-up. Only
     * firing ({@link #advance}) or a changed schedule moves it.
     */
    private boolean isMissedSlot(String tenantId, String projectId, ResolvedUrsaScheduler scheduler, Instant now) {
        SchedulerWakeupDocument existing = find(tenantId, projectId, scheduler.name());
        if (existing == null || existing.getNextFireAt().isAfter(now)) {
            return false;
        }
        Instant slot = existing.getNextFireAt();
        return nextFire(tenantId, projectId, scheduler, slot.minusMillis(1))
                .filter(slot::equals)
                .isPresent();
    }

    /**
     * Recomputes one scheduler after it fired. A cron whose row kept the time
     * it just fired at would look overdue to the next reader.
     */
    public void advance(String tenantId, String projectId, ResolvedUrsaScheduler scheduler) {
        Optional<Instant> next = nextFire(tenantId, projectId, scheduler, Instant.now());
        if (next.isPresent()) {
            write(tenantId, projectId, scheduler.name(), next.get());
        } else {
            mongoTemplate.remove(
                    Query.query(Criteria.where("_id")
                            .is(SchedulerWakeupDocument.idOf(tenantId, projectId, scheduler.name()))),
                    SchedulerWakeupDocument.class);
        }
    }

    /** Removes every row of a project; returns how many. */
    public long deleteProject(String tenantId, String projectId) {
        return removeExcept(tenantId, projectId, List.of());
    }

    /**
     * Rows due at or before {@code until}, soonest first (ties by id). Includes
     * rows already in the past: an overdue row is a project that missed its
     * wakeup and still has to be brought.
     *
     * <p>Paged by the last row of the previous page ({@code after}), not by an
     * offset: rows the caller skips for good stay where they are, and an offset
     * would count them again on every round until they crowd out the rows behind.
     *
     * @param after the last row of the previous page, or {@code null} for the first
     */
    public List<SchedulerWakeupDocument> findDue(Instant until, @Nullable SchedulerWakeupDocument after, int limit) {
        Criteria due = Criteria.where("nextFireAt").lte(until);
        if (after != null) {
            due = new Criteria()
                    .andOperator(
                            due,
                            new Criteria()
                                    .orOperator(
                                            Criteria.where("nextFireAt").gt(after.getNextFireAt()),
                                            Criteria.where("nextFireAt")
                                                    .is(after.getNextFireAt())
                                                    .and("_id")
                                                    .gt(after.getId())));
        }
        Query query = new Query(due)
                .with(org.springframework.data.domain.Sort.by("nextFireAt", "_id"))
                .limit(Math.max(1, limit));
        return mongoTemplate.find(query, SchedulerWakeupDocument.class);
    }

    /**
     * When the project's soonest scheduler is next due, or empty when it has
     * none. Asked by the idle unload: a project whose next tick is close is not
     * worth giving up only to be brought straight back.
     */
    public Optional<Instant> earliestNextFire(String tenantId, String projectId) {
        Query query = new Query(
                        Criteria.where("tenantId").is(tenantId).and("projectId").is(projectId))
                .with(org.springframework.data.domain.Sort.by("nextFireAt"))
                .limit(1);
        return mongoTemplate.find(query, SchedulerWakeupDocument.class).stream()
                .findFirst()
                .map(SchedulerWakeupDocument::getNextFireAt);
    }

    /** The row of one scheduler, for diagnostics and tests. */
    public @Nullable SchedulerWakeupDocument find(String tenantId, String projectId, String name) {
        return mongoTemplate.findById(
                SchedulerWakeupDocument.idOf(tenantId, projectId, name), SchedulerWakeupDocument.class);
    }

    private boolean write(String tenantId, String projectId, String name, Instant nextFireAt) {
        String id = SchedulerWakeupDocument.idOf(tenantId, projectId, name);
        SchedulerWakeupDocument existing = mongoTemplate.findById(id, SchedulerWakeupDocument.class);
        if (existing != null && nextFireAt.equals(existing.getNextFireAt())) {
            return false;
        }
        mongoTemplate.save(SchedulerWakeupDocument.builder()
                .id(id)
                .tenantId(tenantId)
                .projectId(projectId)
                .name(name)
                .nextFireAt(nextFireAt)
                .updatedAt(Instant.now())
                .build());
        return true;
    }

    private long removeExcept(String tenantId, String projectId, List<String> keepNames) {
        Criteria scope =
                Criteria.where("tenantId").is(tenantId).and("projectId").is(projectId);
        if (!keepNames.isEmpty()) {
            scope = scope.and("name").nin(keepNames);
        }
        return mongoTemplate
                .remove(new Query(scope), SchedulerWakeupDocument.class)
                .getDeletedCount();
    }
}
