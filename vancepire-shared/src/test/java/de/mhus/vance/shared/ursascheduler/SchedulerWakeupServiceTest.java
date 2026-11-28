package de.mhus.vance.shared.ursascheduler;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.mongodb.client.result.DeleteResult;
import de.mhus.vance.api.ursascheduler.LockMode;
import de.mhus.vance.api.ursascheduler.OverlapPolicy;
import de.mhus.vance.api.ursascheduler.SchedulerSource;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.data.mongodb.core.MongoTemplate;
import org.springframework.data.mongodb.core.query.Query;

/**
 * The next-fire index must predict what the brain's trigger will do — same
 * timezone rule, same granularity, same refusals — or it wakes a project for a
 * time nothing fires at.
 */
class SchedulerWakeupServiceTest {

    private static final String TENANT = "acme";
    private static final String PROJECT = "p1";
    private static final Instant NOW = Instant.parse("2026-11-18T12:03:05Z");

    private final MongoTemplate mongo = mock(MongoTemplate.class);
    private final UrsaSchedulerLoader loader = mock(UrsaSchedulerLoader.class);
    private final UrsaOneShotFireService oneShot = mock(UrsaOneShotFireService.class);

    private SchedulerWakeupService service(String granularity) {
        return new SchedulerWakeupService(mongo, loader, oneShot, granularity);
    }

    @Test
    void cron_secondsAreClampedToTheMinuteUnderMinutesGranularity() {
        var next = service("minutes").nextFire(TENANT, PROJECT, cron("every20s", "*/20 * * * * *", null), NOW);

        assertThat(next).contains(Instant.parse("2026-11-18T12:04:00Z"));
    }

    @Test
    void cron_secondsGranularityKeepsTheCronAsWritten() {
        var next = service("seconds").nextFire(TENANT, PROJECT, cron("every20s", "*/20 * * * * *", null), NOW);

        assertThat(next).contains(Instant.parse("2026-11-18T12:03:20Z"));
    }

    @Test
    void cron_hoursGranularityUsesTheSameSpreadMinuteAsTheTrigger() {
        var next = service("hours").nextFire(TENANT, PROJECT, cron("daily", "0 0 8 * * *", null), NOW);

        int minute = CronGranularityPolicy.spreadMinute(CronGranularityPolicy.spreadKey(TENANT, PROJECT, "daily"));
        assertThat(next).isPresent();
        assertThat(next.get().atZone(ZoneOffset.UTC).getHour()).isEqualTo(8);
        assertThat(next.get().atZone(ZoneOffset.UTC).getMinute()).isEqualTo(minute);
    }

    @Test
    void cron_isEvaluatedInTheSchedulersTimezone() {
        var next = service("minutes").nextFire(TENANT, PROJECT, cron("berlin", "0 0 8 * * *", "Europe/Berlin"), NOW);

        // November: Berlin is UTC+1, so 08:00 local is 07:00Z — already past, so tomorrow.
        assertThat(next).contains(Instant.parse("2026-11-19T07:00:00Z"));
    }

    @Test
    void schedulerThatCannotFireHasNoNextFire() {
        SchedulerWakeupService s = service("minutes");

        assertThat(s.nextFire(TENANT, PROJECT, with(cron("off", "0 0 * * * *", null), false, "alice"), NOW))
                .isEmpty();
        assertThat(s.nextFire(TENANT, PROJECT, with(cron("orphan", "0 0 * * * *", null), true, null), NOW))
                .isEmpty();
        assertThat(s.nextFire(TENANT, PROJECT, cron("badzone", "0 0 * * * *", "Mars/Olympus"), NOW))
                .isEmpty();
    }

    @Test
    void oneShot_firesAtItsInstantUntilTheMarkerSaysItDid() {
        Instant at = Instant.parse("2026-11-20T09:00:00Z");
        ResolvedUrsaScheduler once = oneShot("once", at);
        SchedulerWakeupService s = service("minutes");

        when(oneShot.hasFired(TENANT, PROJECT, "once", at)).thenReturn(false);
        assertThat(s.nextFire(TENANT, PROJECT, once, NOW)).contains(at);

        when(oneShot.hasFired(TENANT, PROJECT, "once", at)).thenReturn(true);
        assertThat(s.nextFire(TENANT, PROJECT, once, NOW)).isEmpty();
    }

    @Test
    void refreshProject_writesNewRows_skipsTenantTier_andRemovesTheRest() {
        ResolvedUrsaScheduler mine = cron("mine", "0 0 * * * *", null);
        ResolvedUrsaScheduler inherited = tenantTier(cron("inherited", "0 0 * * * *", null));
        when(loader.listAll(TENANT, PROJECT)).thenReturn(List.of(mine, inherited));
        when(mongo.remove(any(Query.class), eq(SchedulerWakeupDocument.class)))
                .thenReturn(DeleteResult.acknowledged(1));

        int changed = service("minutes").refreshProject(TENANT, PROJECT);

        ArgumentCaptor<SchedulerWakeupDocument> saved = ArgumentCaptor.forClass(SchedulerWakeupDocument.class);
        verify(mongo).save(saved.capture());
        assertThat(saved.getValue().getId()).isEqualTo("acme/p1/mine");
        assertThat(saved.getValue().getProjectId()).isEqualTo(PROJECT);
        assertThat(saved.getValue().getNextFireAt()).isAfter(Instant.now().minusSeconds(5));
        ArgumentCaptor<Query> removal = ArgumentCaptor.forClass(Query.class);
        verify(mongo).remove(removal.capture(), eq(SchedulerWakeupDocument.class));
        assertThat(removal.getValue().getQueryObject().toJson()).contains("nin").contains("mine");
        assertThat(changed).isEqualTo(2); // one written, one removed
    }

    @Test
    void refreshProject_writesNothingWhenTheRowAlreadyHasTheValue() {
        Instant at = Instant.parse("2026-11-20T09:00:00Z");
        when(loader.listAll(TENANT, PROJECT)).thenReturn(List.of(oneShot("once", at)));
        when(mongo.findById("acme/p1/once", SchedulerWakeupDocument.class))
                .thenReturn(SchedulerWakeupDocument.builder()
                        .id("acme/p1/once")
                        .nextFireAt(at)
                        .build());
        when(mongo.remove(any(Query.class), eq(SchedulerWakeupDocument.class)))
                .thenReturn(DeleteResult.acknowledged(0));

        int changed = service("minutes").refreshProject(TENANT, PROJECT);

        verify(mongo, never()).save(any(SchedulerWakeupDocument.class));
        assertThat(changed).isZero();
    }

    @Test
    void refreshProject_keepsAnOverdueRowThatIsStillTheTickTheSchedulerIsDueFor() {
        when(loader.listAll(TENANT, PROJECT)).thenReturn(List.of(cron("every5", "0 */5 * * * *", null)));
        when(mongo.findById("acme/p1/every5", SchedulerWakeupDocument.class))
                .thenReturn(SchedulerWakeupDocument.builder()
                        .id("acme/p1/every5")
                        .nextFireAt(Instant.parse("2026-11-18T12:00:00Z"))
                        .build());
        when(mongo.remove(any(Query.class), eq(SchedulerWakeupDocument.class)))
                .thenReturn(DeleteResult.acknowledged(0));

        int changed = service("minutes").refreshProject(TENANT, PROJECT);

        // 12:00 was missed; moving the row to 12:05 would hide it from the wakeup round
        verify(mongo, never()).save(any(SchedulerWakeupDocument.class));
        assertThat(changed).isZero();
    }

    @Test
    void refreshProject_movesAnOverdueRowWhoseScheduleHasChanged() {
        when(loader.listAll(TENANT, PROJECT)).thenReturn(List.of(cron("every5", "0 */5 * * * *", null)));
        when(mongo.findById("acme/p1/every5", SchedulerWakeupDocument.class))
                .thenReturn(SchedulerWakeupDocument.builder()
                        .id("acme/p1/every5")
                        // not a slot of this cron any more
                        .nextFireAt(Instant.parse("2026-11-18T12:01:00Z"))
                        .build());
        when(mongo.remove(any(Query.class), eq(SchedulerWakeupDocument.class)))
                .thenReturn(DeleteResult.acknowledged(0));

        service("minutes").refreshProject(TENANT, PROJECT);

        verify(mongo).save(any(SchedulerWakeupDocument.class));
    }

    @Test
    void deleteProject_removesEveryRowOfTheProject() {
        when(mongo.remove(any(Query.class), eq(SchedulerWakeupDocument.class)))
                .thenReturn(DeleteResult.acknowledged(3));

        assertThat(service("minutes").deleteProject(TENANT, PROJECT)).isEqualTo(3);
    }

    // ───────────────────────── fixtures ─────────────────────────

    private static ResolvedUrsaScheduler cron(String name, String cron, @Nullable String tz) {
        return new ResolvedUrsaScheduler(
                name,
                "",
                SchedulerSource.PROJECT,
                null,
                "alice",
                "d",
                cron,
                null,
                tz,
                true,
                "default",
                null,
                null,
                Map.of(),
                null,
                null,
                OverlapPolicy.SKIP,
                LockMode.FULL,
                List.of(),
                null);
    }

    private static ResolvedUrsaScheduler oneShot(String name, Instant at) {
        return new ResolvedUrsaScheduler(
                name,
                "",
                SchedulerSource.PROJECT,
                null,
                "alice",
                "d",
                null,
                at,
                null,
                true,
                "default",
                null,
                null,
                Map.of(),
                null,
                null,
                OverlapPolicy.SKIP,
                LockMode.FULL,
                List.of(),
                null);
    }

    private static ResolvedUrsaScheduler with(ResolvedUrsaScheduler s, boolean enabled, @Nullable String createdBy) {
        return new ResolvedUrsaScheduler(
                s.name(),
                s.yaml(),
                s.source(),
                null,
                createdBy,
                s.description(),
                s.cron(),
                s.at(),
                s.timezone(),
                enabled,
                s.recipe(),
                null,
                null,
                s.params(),
                null,
                null,
                s.overlap(),
                s.lockMode(),
                s.tags(),
                s.createdAt());
    }

    private static ResolvedUrsaScheduler tenantTier(ResolvedUrsaScheduler s) {
        return new ResolvedUrsaScheduler(
                s.name(),
                s.yaml(),
                SchedulerSource.TENANT,
                null,
                s.createdBy(),
                s.description(),
                s.cron(),
                s.at(),
                s.timezone(),
                s.enabled(),
                s.recipe(),
                null,
                null,
                s.params(),
                null,
                null,
                s.overlap(),
                s.lockMode(),
                s.tags(),
                s.createdAt());
    }
}
