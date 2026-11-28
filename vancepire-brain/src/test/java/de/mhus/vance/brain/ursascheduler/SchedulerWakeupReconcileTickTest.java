package de.mhus.vance.brain.ursascheduler;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import de.mhus.vance.shared.metric.MetricService;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.time.Instant;
import org.junit.jupiter.api.Test;

class SchedulerWakeupReconcileTickTest {

    private final SchedulerWakeupReconciler reconciler = mock(SchedulerWakeupReconciler.class);
    private final SimpleMeterRegistry registry = new SimpleMeterRegistry();
    private final MetricService metrics = new MetricService(registry);

    private SchedulerWakeupReconcileTick tick(int batch) {
        return new SchedulerWakeupReconcileTick(reconciler, metrics, batch);
    }

    @Test
    void batchSizeZeroSwitchesTheTickOff() {

        tick(0).tick();

        verify(reconciler, never()).reconcilePage(isNull(), anyInt());
    }

    @Test
    void theCursorAdvancesAcrossTicksAndWrapsToTheStart() {
        when(reconciler.reconcilePage(null, 100)).thenReturn(new SchedulerWakeupReconciler.Page("42", 100, 0, 0));
        when(reconciler.reconcilePage("42", 100)).thenReturn(new SchedulerWakeupReconciler.Page(null, 7, 0, 0));
        SchedulerWakeupReconcileTick t = tick(100);

        t.runOnce(Instant.now());
        t.runOnce(Instant.now());
        t.runOnce(Instant.now());

        verify(reconciler, org.mockito.Mockito.times(2)).reconcilePage(null, 100);
        verify(reconciler).reconcilePage("42", 100);
    }

    @Test
    void repairedRowsAreCounted() {
        when(reconciler.reconcilePage(null, 100)).thenReturn(new SchedulerWakeupReconciler.Page(null, 5, 3, 2));

        tick(100).runOnce(Instant.now());

        assertThat(registry.get("vance.scheduler.wakeup.repaired").counter().count())
                .isEqualTo(3.0);
    }
}
