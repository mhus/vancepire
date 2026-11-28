package de.mhus.vance.brain.ursascheduler;

import static org.assertj.core.api.Assertions.assertThat;

import de.mhus.vance.api.ursascheduler.LockMode;
import de.mhus.vance.api.ursascheduler.OverlapPolicy;
import de.mhus.vance.api.ursascheduler.SchedulerSource;
import de.mhus.vance.brain.ursa.UrsaQuotaService;
import de.mhus.vance.shared.ursascheduler.ResolvedUrsaScheduler;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.Test;

class UrsaSchedulerQuotaCandidatesTest {

    private static ResolvedUrsaScheduler scheduler(
            String name, SchedulerSource source, boolean enabled, @Nullable String createdAt) {
        return new ResolvedUrsaScheduler(
                name,
                "",
                source,
                null,
                "alice",
                "d",
                "0 0 * * * *",
                null,
                null,
                enabled,
                "default",
                null,
                null,
                Map.of(),
                null,
                null,
                OverlapPolicy.SKIP,
                LockMode.FULL,
                List.of(),
                createdAt == null ? null : Instant.parse(createdAt));
    }

    @Test
    void onlyTheProjectsOwnEnabledSchedulersCountAndCarryTheirCreationTime() {
        List<UrsaQuotaService.Candidate> candidates = UrsaSchedulerService.quotaCandidates(List.of(
                scheduler("daily", SchedulerSource.PROJECT, true, "2026-02-01T00:00:00Z"),
                scheduler("paused", SchedulerSource.PROJECT, false, "2026-01-01T00:00:00Z"),
                scheduler("tenant-wide", SchedulerSource.TENANT, true, "2026-01-01T00:00:00Z")));

        assertThat(candidates)
                .containsExactly(new UrsaQuotaService.Candidate("daily", Instant.parse("2026-02-01T00:00:00Z")));
    }
}
