package de.mhus.vance.brain.scheduling;

import static org.assertj.core.api.Assertions.assertThat;

import de.mhus.vance.brain.session.SessionStaleBindSweepTick;
import de.mhus.vance.brain.storage.OrphanStorageSweepTick;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.springframework.scheduling.annotation.Scheduled;

/**
 * Sweep cadences operators configure, pinned by name, so a rename is a deliberate act with a
 * failing test attached. The general rule — no upper-case letter in any placeholder — is
 * {@code ConfigPlaceholderNamingTest}'s.
 */
class SchedulingPlaceholderNamesTest {

    @Test
    void theSweepCadencesKeepTheirNames() {
        List<String> expressions = new ArrayList<>();
        for (Class<?> tick : List.of(OrphanStorageSweepTick.class, SessionStaleBindSweepTick.class)) {
            for (var method : tick.getDeclaredMethods()) {
                Scheduled scheduled = method.getAnnotation(Scheduled.class);
                if (scheduled != null) {
                    expressions.add(scheduled.fixedDelayString());
                    expressions.add(scheduled.initialDelayString());
                }
            }
        }

        assertThat(expressions)
                .containsExactlyInAnyOrder(
                        "${vance.storage.orphan-sweep.interval:PT1H}",
                        "${vance.storage.orphan-sweep.initial-delay:PT5M}",
                        "${vance.session.stale-bind-sweep.interval:PT60S}",
                        "${vance.session.stale-bind-sweep.initial-delay:PT2M}");
    }
}
