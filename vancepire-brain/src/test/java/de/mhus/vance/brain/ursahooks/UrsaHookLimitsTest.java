package de.mhus.vance.brain.ursahooks;

import static org.assertj.core.api.Assertions.assertThat;

import de.mhus.vance.api.action.TriggerAction;
import de.mhus.vance.api.ursahooks.UrsaHookEventName;
import de.mhus.vance.api.ursahooks.UrsaHookSource;
import de.mhus.vance.brain.ursa.UrsaRateLimiter;
import de.mhus.vance.brain.ursa.UrsaSkipNotices;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.concurrent.atomic.AtomicLong;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.Test;

class UrsaHookLimitsTest {

    private final AtomicLong nanos = new AtomicLong();
    private final AtomicLong millis = new AtomicLong(1_000_000L);
    private final Clock clock = new Clock() {
        @Override
        public java.time.ZoneId getZone() {
            return ZoneOffset.UTC;
        }

        @Override
        public Clock withZone(java.time.ZoneId zone) {
            return this;
        }

        @Override
        public Instant instant() {
            return Instant.ofEpochMilli(millis.get());
        }
    };

    private UrsaHookLimits limits(int defaultRate, int defaultConcurrent) {
        return new UrsaHookLimits(
                new UrsaRateLimiter(nanos::get), defaultRate, defaultConcurrent, new UrsaSkipNotices(clock));
    }

    private static UrsaHookDef hook(String name, @Nullable Integer rate, @Nullable Integer concurrent) {
        return new UrsaHookDef(
                name,
                UrsaHookEventName.PROCESS_COMPLETED,
                UrsaHookSource.PROJECT,
                true,
                /*description*/ null,
                Duration.ofSeconds(5),
                rate,
                concurrent, /*tags*/
                null,
                "recipe: notify\n", /*createdByUserId*/
                null, /*privileged*/
                false,
                TriggerAction.Recipe.of("notify", null, null, null),
                /*createdAt*/ null);
    }

    @Test
    void aBurstUpToTheRateRunsAndTheNextOneIsRefused() {
        UrsaHookLimits limits = limits(3, 0);
        UrsaHookDef def = hook("h", null, null);

        for (int i = 0; i < 3; i++) assertThat(limits.tryAcquire("t", "p", def)).isEmpty();

        assertThat(limits.tryAcquire("t", "p", def))
                .hasValueSatisfying(r -> assertThat(r).contains("3 runs per minute"));
    }

    @Test
    void theHooksOwnLimitBeatsTheDefault() {
        UrsaHookLimits limits = limits(100, 0);
        UrsaHookDef def = hook("h", 1, null);

        assertThat(limits.tryAcquire("t", "p", def)).isEmpty();
        assertThat(limits.tryAcquire("t", "p", def)).isPresent();
    }

    @Test
    void zeroSwitchesTheRateLimitOffForThatHook() {
        UrsaHookLimits limits = limits(1, 0);
        UrsaHookDef def = hook("h", 0, null);

        for (int i = 0; i < 50; i++)
            assertThat(limits.tryAcquire("t", "p", def)).isEmpty();
    }

    @Test
    void runsInFlightAreCappedAndASlotComesBackOnRelease() {
        UrsaHookLimits limits = limits(0, 2);
        UrsaHookDef def = hook("h", null, null);

        assertThat(limits.tryAcquire("t", "p", def)).isEmpty();
        assertThat(limits.tryAcquire("t", "p", def)).isEmpty();
        assertThat(limits.tryAcquire("t", "p", def))
                .hasValueSatisfying(r -> assertThat(r).contains("2 run(s)"));

        limits.release("t", "p", def);

        assertThat(limits.tryAcquire("t", "p", def)).isEmpty();
    }

    @Test
    void aRateRefusalDoesNotKeepTheSlot() {
        // Cap of 1 and a bucket of 1: after the first run ends, a refused second call must not leave a slot
        // taken, or the hook would block itself even once the bucket has refilled.
        UrsaHookLimits limits = limits(1, 1);
        UrsaHookDef def = hook("h", null, null);

        assertThat(limits.tryAcquire("t", "p", def)).isEmpty();
        limits.release("t", "p", def);
        assertThat(limits.tryAcquire("t", "p", def))
                .hasValueSatisfying(r -> assertThat(r).contains("per minute"));

        nanos.addAndGet(Duration.ofMinutes(2).toNanos());

        assertThat(limits.tryAcquire("t", "p", def)).isEmpty();
    }

    @Test
    void hooksAreLimitedIndependentlyAcrossProjectsAndNames() {
        UrsaHookLimits limits = limits(1, 0);

        assertThat(limits.tryAcquire("t", "p1", hook("h", null, null))).isEmpty();
        assertThat(limits.tryAcquire("t", "p2", hook("h", null, null))).isEmpty();
        assertThat(limits.tryAcquire("t", "p1", hook("other", null, null))).isEmpty();
        assertThat(limits.tryAcquire("t", "p1", hook("h", null, null))).isPresent();
    }

    @Test
    void theFirstSkipIsReportedAtOnceAndLaterOnesOncePerHour() {
        UrsaHookLimits limits = limits(1, 0);
        UrsaHookDef def = hook("h", null, null);

        assertThat(limits.skipNotice("t", "p", def, "why"))
                .hasValueSatisfying(n -> assertThat(n).contains("why").contains("1 run skipped"));

        millis.addAndGet(Duration.ofMinutes(10).toMillis());
        assertThat(limits.skipNotice("t", "p", def, "why")).isEmpty();
        assertThat(limits.skipNotice("t", "p", def, "why")).isEmpty();

        millis.addAndGet(Duration.ofMinutes(51).toMillis());
        assertThat(limits.skipNotice("t", "p", def, "why"))
                .hasValueSatisfying(n -> assertThat(n).contains("3 runs skipped"));
    }
}
