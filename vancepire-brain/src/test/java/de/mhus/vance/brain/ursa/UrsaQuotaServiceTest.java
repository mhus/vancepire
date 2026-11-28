package de.mhus.vance.brain.ursa;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import de.mhus.vance.brain.ursa.UrsaQuotaService.Candidate;
import de.mhus.vance.brain.ursa.UrsaQuotaService.Kind;
import de.mhus.vance.shared.settings.SettingService;
import java.time.Instant;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;

class UrsaQuotaServiceTest {

    private final SettingService settings = mock(SettingService.class);
    private final UrsaQuotaService quota = new UrsaQuotaService(settings);

    private static Candidate c(String key, String createdAt) {
        return new Candidate(key, createdAt == null ? null : Instant.parse(createdAt));
    }

    private void limit(Kind kind, int value) {
        when(settings.getIntValue(
                        eq("t"), eq(SettingService.SCOPE_PROJECT), eq("_tenant"), eq(kind.settingKey()), anyInt()))
                .thenReturn(value);
    }

    @Test
    void theOldestStayActiveAndTheRestAreOver() {
        List<Candidate> all = List.of(
                c("newest", "2026-03-01T00:00:00Z"),
                c("oldest", "2026-01-01T00:00:00Z"),
                c("middle", "2026-02-01T00:00:00Z"));

        assertThat(UrsaQuotaService.select(all, 2)).containsExactly("newest");
        assertThat(UrsaQuotaService.select(all, 1)).containsExactlyInAnyOrder("newest", "middle");
    }

    @Test
    void nothingIsOverWhenTheyAllFitOrThereIsNoLimit() {
        List<Candidate> all = List.of(c("a", "2026-01-01T00:00:00Z"), c("b", "2026-02-01T00:00:00Z"));

        assertThat(UrsaQuotaService.select(all, 2)).isEmpty();
        assertThat(UrsaQuotaService.select(all, 5)).isEmpty();
        assertThat(UrsaQuotaService.select(all, 0)).isEmpty();
    }

    @Test
    void anUnknownCreationTimeSortsLastAndTiesAreBrokenByKey() {
        List<Candidate> all =
                List.of(c("zeta", null), c("beta", "2026-01-01T00:00:00Z"), c("alpha", "2026-01-01T00:00:00Z"));

        // alpha and beta tie on time (alpha first by key), the undated one is the newest.
        assertThat(UrsaQuotaService.select(all, 2)).containsExactly("zeta");
        assertThat(UrsaQuotaService.select(all, 1)).containsExactlyInAnyOrder("beta", "zeta");
    }

    @Test
    void theChoiceDoesNotDependOnTheOrderTheCandidatesComeIn() {
        List<Candidate> forward = List.of(c("a", "2026-01-01T00:00:00Z"), c("b", "2026-01-01T00:00:00Z"));
        List<Candidate> backward = List.of(c("b", "2026-01-01T00:00:00Z"), c("a", "2026-01-01T00:00:00Z"));

        assertThat(UrsaQuotaService.select(forward, 1)).isEqualTo(UrsaQuotaService.select(backward, 1));
    }

    @Test
    void withoutALimitNobodyIsOverAndTheCandidatesAreNotEvenAsked() {
        limit(Kind.HOOK, 0);
        AtomicInteger asked = new AtomicInteger();

        boolean over = quota.isOverQuota("t", "p", Kind.HOOK, "x", () -> {
            asked.incrementAndGet();
            return List.of();
        });

        assertThat(over).isFalse();
        assertThat(asked).hasValue(0);
    }

    @Test
    void aNegativeLimitCountsAsNone() {
        limit(Kind.HOOK, -3);

        assertThat(quota.maxActive("t", Kind.HOOK)).isZero();
    }

    @Test
    void aConfigOverTheLimitIsReportedAndTheOldestIsNot() {
        limit(Kind.SCHEDULER, 1);
        List<Candidate> all = List.of(c("old", "2026-01-01T00:00:00Z"), c("new", "2026-05-01T00:00:00Z"));

        assertThat(quota.isOverQuota("t", "p", Kind.SCHEDULER, "new", () -> all))
                .isTrue();
        assertThat(quota.isOverQuota("t", "p", Kind.SCHEDULER, "old", () -> all))
                .isFalse();
    }

    @Test
    void theDecisionIsReusedWithinTheCacheSpan() {
        limit(Kind.EVENT, 1);
        AtomicInteger asked = new AtomicInteger();
        java.util.function.Supplier<List<Candidate>> supplier = () -> {
            asked.incrementAndGet();
            return List.of(c("a", "2026-01-01T00:00:00Z"), c("b", "2026-02-01T00:00:00Z"));
        };

        for (int i = 0; i < 5; i++) quota.isOverQuota("t", "p", Kind.EVENT, "b", supplier);

        assertThat(asked).hasValue(1);
    }

    @Test
    void kindsAndProjectsAreDecidedIndependently() {
        limit(Kind.HOOK, 1);
        limit(Kind.EVENT, 1);
        List<Candidate> all = List.of(c("a", "2026-01-01T00:00:00Z"), c("b", "2026-02-01T00:00:00Z"));

        assertThat(quota.isOverQuota("t", "p1", Kind.HOOK, "b", () -> all)).isTrue();
        assertThat(quota.isOverQuota("t", "p2", Kind.HOOK, "b", () -> List.of(c("b", "2026-02-01T00:00:00Z"))))
                .isFalse();
        assertThat(quota.isOverQuota("t", "p1", Kind.EVENT, "b", () -> List.of(c("b", null))))
                .isFalse();
    }

    @Test
    void theSettingKeysAreStable() {
        assertThat(Kind.SCHEDULER.settingKey()).isEqualTo("ursa.quota.scheduler.maxActive");
        assertThat(Kind.EVENT.settingKey()).isEqualTo("ursa.quota.event.maxActive");
        assertThat(Kind.HOOK.settingKey()).isEqualTo("ursa.quota.hook.maxActive");
    }

    @Test
    void settingsAreNotReadForAnUnrelatedTenant() {
        limit(Kind.HOOK, 1);

        assertThat(quota.maxActive("other", Kind.HOOK)).isZero();
        org.mockito.Mockito.verify(settings).getIntValue(eq("other"), anyString(), anyString(), anyString(), anyInt());
    }

    // ─── interactive save: requireRoom ──────────────────────────────────────

    @Test
    void requireRoom_refusesAnActivationThatWouldExceedTheLimit() {
        limit(Kind.HOOK, 2);
        List<Candidate> current = List.of(c("a", "2026-01-01T00:00:00Z"), c("b", "2026-02-01T00:00:00Z"));

        org.assertj.core.api.Assertions.assertThatThrownBy(
                        () -> quota.requireRoom("t", "p", Kind.HOOK, "c", true, current))
                .isInstanceOfSatisfying(UrsaQuotaExceededException.class, ex -> {
                    assertThat(ex.kind()).isEqualTo(Kind.HOOK);
                    assertThat(ex.active()).isEqualTo(2);
                    assertThat(ex.limit()).isEqualTo(2);
                    assertThat(ex.getMessage())
                            .contains("hook 'c'")
                            .contains("2 of 2")
                            .contains("ursa.quota.hook.maxActive");
                });
    }

    @Test
    void requireRoom_allowsWhileThereIsRoom() {
        limit(Kind.SCHEDULER, 3);

        quota.requireRoom("t", "p", Kind.SCHEDULER, "new", true, List.of(c("a", null), c("b", null)));
    }

    @Test
    void requireRoom_neverBlocksEditingAConfigThatAlreadyCounts() {
        limit(Kind.EVENT, 1);

        // At the limit, but "a" is one of the counted ones: saving it again needs no free slot.
        quota.requireRoom("t", "p", Kind.EVENT, "a", true, List.of(c("a", "2026-01-01T00:00:00Z")));
    }

    @Test
    void requireRoom_neverBlocksSavingADisabledConfig() {
        limit(Kind.HOOK, 1);

        quota.requireRoom("t", "p", Kind.HOOK, "paused", false, List.of(c("a", "2026-01-01T00:00:00Z")));
    }

    @Test
    void requireRoom_doesNothingWithoutALimit() {
        limit(Kind.HOOK, 0);

        quota.requireRoom("t", "p", Kind.HOOK, "x", true, List.of(c("a", null), c("b", null), c("c", null)));
    }
}
