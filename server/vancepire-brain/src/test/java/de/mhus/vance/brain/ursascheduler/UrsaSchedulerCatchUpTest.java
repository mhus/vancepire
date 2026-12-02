package de.mhus.vance.brain.ursascheduler;

import static org.assertj.core.api.Assertions.assertThat;

import de.mhus.vance.brain.ursascheduler.UrsaSchedulerService.CatchUp;
import java.time.Duration;
import java.time.Instant;
import org.junit.jupiter.api.Test;

class UrsaSchedulerCatchUpTest {

    private static final Instant NOW = Instant.parse("2026-11-18T12:00:00Z");
    private static final Duration WINDOW = Duration.ofMinutes(5);

    @Test
    void noRowOrAFutureRowMeansNothingWasMissed() {
        assertThat(UrsaSchedulerService.decideCatchUp(null, NOW, WINDOW)).isEqualTo(CatchUp.NONE);
        assertThat(UrsaSchedulerService.decideCatchUp(NOW.plusSeconds(1), NOW, WINDOW))
                .isEqualTo(CatchUp.NONE);
    }

    @Test
    void aTickInsideTheWindowIsRunOnce() {
        assertThat(UrsaSchedulerService.decideCatchUp(NOW.minusSeconds(30), NOW, WINDOW))
                .isEqualTo(CatchUp.FIRE);
        assertThat(UrsaSchedulerService.decideCatchUp(NOW.minus(WINDOW), NOW, WINDOW))
                .isEqualTo(CatchUp.FIRE);
    }

    @Test
    void aTickBeyondTheWindowIsOnlyRecorded() {
        assertThat(UrsaSchedulerService.decideCatchUp(NOW.minus(WINDOW).minusSeconds(1), NOW, WINDOW))
                .isEqualTo(CatchUp.MISSED);
    }
}
