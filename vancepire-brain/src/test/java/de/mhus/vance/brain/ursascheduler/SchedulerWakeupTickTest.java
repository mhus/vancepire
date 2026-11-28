package de.mhus.vance.brain.ursascheduler;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import de.mhus.vance.brain.project.ProjectActivationRegistry;
import de.mhus.vance.brain.project.ProjectLifecycleService;
import de.mhus.vance.shared.metric.MetricService;
import de.mhus.vance.shared.project.LifecycleType;
import de.mhus.vance.shared.project.ProjectDocument;
import de.mhus.vance.shared.project.ProjectService;
import de.mhus.vance.shared.project.ProjectStatus;
import de.mhus.vance.shared.ursascheduler.SchedulerWakeupDocument;
import de.mhus.vance.shared.ursascheduler.SchedulerWakeupService;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.Test;

class SchedulerWakeupTickTest {

    private static final Instant NOW = Instant.parse("2026-11-18T12:00:00Z");

    private final SchedulerWakeupService wakeups = mock(SchedulerWakeupService.class);
    private final ProjectService projects = mock(ProjectService.class);
    private final ProjectLifecycleService lifecycle = mock(ProjectLifecycleService.class);
    private final ProjectActivationRegistry activation = new ProjectActivationRegistry();
    private final MetricService metrics = new MetricService(new SimpleMeterRegistry());

    private SchedulerWakeupTick tick(boolean enabled, int max) {
        return new SchedulerWakeupTick(
                wakeups, projects, lifecycle, activation, metrics, enabled, Duration.ofMinutes(2), max);
    }

    private static SchedulerWakeupDocument row(String project) {
        return SchedulerWakeupDocument.builder()
                .tenantId("acme")
                .projectId(project)
                .name("s")
                .nextFireAt(NOW.plusSeconds(30))
                .build();
    }

    private void project(String name, ProjectStatus status, LifecycleType type) {
        ProjectDocument p = new ProjectDocument();
        p.setTenantId("acme");
        p.setName(name);
        p.setStatus(status);
        p.setLifecycleType(type);
        when(projects.findByTenantAndName("acme", name)).thenReturn(Optional.of(p));
    }

    private void due(SchedulerWakeupDocument... rows) {
        when(wakeups.findDue(any(Instant.class), any(), anyInt()))
                .thenReturn(List.of(rows))
                .thenReturn(List.of());
    }

    @Test
    void aSleepingProjectWithADueSchedulerIsStarted() {
        project("a", ProjectStatus.RUNNING, LifecycleType.AUTO);
        due(row("a"));

        int started = tick(true, 10).runOnce(NOW);

        assertThat(started).isEqualTo(1);
        verify(lifecycle).bring("acme", "a");
    }

    @Test
    void aRunningProjectIsLeftAlone() {
        project("a", ProjectStatus.RUNNING, LifecycleType.AUTO);
        activation.activate("acme", "a");
        due(row("a"));

        assertThat(tick(true, 10).runOnce(NOW)).isZero();
        verify(lifecycle, never()).bring(any(), any());
    }

    @Test
    void idleSuspendedAndNonAutoProjectsAreNotWoken() {
        project("idle", ProjectStatus.IDLE, LifecycleType.AUTO);
        project("susp", ProjectStatus.SUSPENDED, LifecycleType.AUTO);
        project("perm", ProjectStatus.RUNNING, LifecycleType.PERMANENT);
        due(row("idle"), row("susp"), row("perm"));

        assertThat(tick(true, 10).runOnce(NOW)).isZero();
        verify(lifecycle, never()).bring(any(), any());
    }

    @Test
    void aFailingStartDoesNotEndTheRound() {
        project("a", ProjectStatus.RUNNING, LifecycleType.AUTO);
        project("b", ProjectStatus.RUNNING, LifecycleType.AUTO);
        when(lifecycle.bring("acme", "a")).thenThrow(new IllegalStateException("broken"));
        due(row("a"), row("b"));

        assertThat(tick(true, 10).runOnce(NOW)).isEqualTo(1);
        verify(lifecycle).bring("acme", "b");
    }

    @Test
    void aProjectWithSeveralDueSchedulersIsStartedOnce() {
        project("a", ProjectStatus.RUNNING, LifecycleType.AUTO);
        due(row("a"), row("a"), row("a"));

        assertThat(tick(true, 10).runOnce(NOW)).isEqualTo(1);
    }

    @Test
    void maxPerTickBoundsTheRound() {
        project("a", ProjectStatus.RUNNING, LifecycleType.AUTO);
        project("b", ProjectStatus.RUNNING, LifecycleType.AUTO);
        project("c", ProjectStatus.RUNNING, LifecycleType.AUTO);
        due(row("a"), row("b"), row("c"));

        assertThat(tick(true, 2).runOnce(NOW)).isEqualTo(2);
    }

    @Test
    void anUnknownProjectIsSkipped() {
        when(projects.findByTenantAndName("acme", "gone")).thenReturn(Optional.empty());
        due(row("gone"));

        assertThat(tick(true, 10).runOnce(NOW)).isZero();
    }

    @Test
    void disabledDoesNothing() {
        tick(false, 10).tick();

        verify(wakeups, never()).findDue(any(), any(), anyInt());
    }
}
