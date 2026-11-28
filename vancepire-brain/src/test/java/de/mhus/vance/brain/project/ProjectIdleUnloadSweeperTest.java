package de.mhus.vance.brain.project;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import de.mhus.vance.api.thinkprocess.ThinkProcessStatus;
import de.mhus.vance.brain.execution.ExecutionOwner;
import de.mhus.vance.brain.execution.ExecutionRegistryEntry;
import de.mhus.vance.brain.execution.ExecutionRegistryService;
import de.mhus.vance.brain.execution.ExecutionStatus;
import de.mhus.vance.shared.metric.MetricService;
import de.mhus.vance.shared.project.LifecycleType;
import de.mhus.vance.shared.project.ProjectDocument;
import de.mhus.vance.shared.project.ProjectService;
import de.mhus.vance.shared.session.SessionDocument;
import de.mhus.vance.shared.session.SessionService;
import de.mhus.vance.shared.thinkprocess.ThinkProcessDocument;
import de.mhus.vance.shared.thinkprocess.ThinkProcessService;
import de.mhus.vance.shared.ursascheduler.SchedulerWakeupService;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.Test;

/** Every reason not to unload, one at a time — and the one case that does. */
class ProjectIdleUnloadSweeperTest {

    private static final Instant NOW = Instant.parse("2026-11-18T12:00:00Z");
    private static final Duration AFTER = Duration.ofMinutes(60);

    private final ProjectActivationRegistry activation = new ProjectActivationRegistry();
    private final ProjectActivityTracker tracker = new ProjectActivityTracker();
    private final ProjectService projects = mock(ProjectService.class);
    private final SessionService sessions = mock(SessionService.class);
    private final ThinkProcessService processes = mock(ThinkProcessService.class);
    private final ExecutionRegistryService exec = new ExecutionRegistryService();
    private final SchedulerWakeupService wakeups = mock(SchedulerWakeupService.class);
    private final ProjectLifecycleService lifecycle = mock(ProjectLifecycleService.class);
    private final ProjectIdleUnloadSweeper sweeper = new ProjectIdleUnloadSweeper(
            activation,
            tracker,
            projects,
            sessions,
            processes,
            exec,
            wakeups,
            lifecycle,
            new MetricService(new SimpleMeterRegistry()),
            true,
            AFTER);

    private void held(String name, Instant lastTouch) {
        activation.activate("acme", name);
        tracker.touch("acme", name, lastTouch);
        ProjectDocument p = new ProjectDocument();
        p.setTenantId("acme");
        p.setName(name);
        p.setLifecycleType(LifecycleType.AUTO);
        p.setOwnerRequired(false);
        when(projects.findByTenantAndName("acme", name)).thenReturn(Optional.of(p));
        when(wakeups.earliestNextFire("acme", name)).thenReturn(Optional.empty());
        when(sessions.listForProject("acme", name)).thenReturn(List.of());
        when(processes.findByProject(anyString(), anyString(), anyInt())).thenReturn(List.of());
        when(lifecycle.release("acme", name, false)).thenReturn(true);
    }

    private static Instant longAgo() {
        return NOW.minus(AFTER).minusSeconds(60);
    }

    @Test
    void aQuietProjectIsUnloaded() {
        held("a", longAgo());

        assertThat(sweeper.runOnce(NOW)).isEqualTo(1);
        verify(lifecycle).release("acme", "a", false);
    }

    @Test
    void recentActivityKeepsIt() {
        held("a", NOW.minus(Duration.ofMinutes(10)));

        assertThat(sweeper.runOnce(NOW)).isZero();
        verify(lifecycle, never()).release(any(), any(), org.mockito.ArgumentMatchers.anyBoolean());
    }

    @Test
    void aProjectNeverSeenStartsItsClockInsteadOfBeingUnloaded() {
        activation.activate("acme", "fresh");

        assertThat(sweeper.runOnce(NOW)).isZero();
        assertThat(tracker.lastTouch("acme", "fresh")).contains(NOW);
    }

    @Test
    void ownerRequiredAndNonAutoProjectsStay() {
        held("pinned", longAgo());
        ProjectDocument pinned = projects.findByTenantAndName("acme", "pinned").get();
        pinned.setOwnerRequired(true);
        held("perm", longAgo());
        projects.findByTenantAndName("acme", "perm").get().setLifecycleType(LifecycleType.PERMANENT);

        assertThat(sweeper.runOnce(NOW)).isZero();
    }

    @Test
    void anEphemeralProjectIsUnloadedEvenWithAnOwnerRequirementAndADueScheduler() {
        held("hub", longAgo());
        ProjectDocument hub = projects.findByTenantAndName("acme", "hub").get();
        hub.setLifecycleType(LifecycleType.EPHEMERAL);
        hub.setOwnerRequired(true);
        when(wakeups.earliestNextFire("acme", "hub")).thenReturn(Optional.of(NOW.plusSeconds(30)));

        assertThat(sweeper.runOnce(NOW)).isEqualTo(1);
        verify(lifecycle).release("acme", "hub", false);
    }

    @Test
    void anEphemeralProjectWithAConnectedClientStays() {
        held("hub", longAgo());
        projects.findByTenantAndName("acme", "hub").get().setLifecycleType(LifecycleType.EPHEMERAL);
        SessionDocument bound = new SessionDocument();
        bound.setBoundConnectionId("conn-1");
        when(sessions.listForProject("acme", "hub")).thenReturn(List.of(bound));

        assertThat(sweeper.runOnce(NOW)).isZero();
    }

    @Test
    void aSchedulerDueSoonKeepsItWarm() {
        held("a", longAgo());
        when(wakeups.earliestNextFire("acme", "a")).thenReturn(Optional.of(NOW.plus(Duration.ofMinutes(10))));

        assertThat(sweeper.runOnce(NOW)).isZero();
    }

    @Test
    void aSchedulerFarAwayDoesNotKeepItWarm() {
        held("a", longAgo());
        when(wakeups.earliestNextFire("acme", "a")).thenReturn(Optional.of(NOW.plus(Duration.ofHours(5))));

        assertThat(sweeper.runOnce(NOW)).isEqualTo(1);
    }

    @Test
    void aConnectedClientKeepsIt() {
        held("a", longAgo());
        SessionDocument s = new SessionDocument();
        s.setBoundConnectionId("conn-1");
        when(sessions.listForProject("acme", "a")).thenReturn(List.of(s));

        assertThat(sweeper.runOnce(NOW)).isZero();
    }

    @Test
    void recentSessionTrafficKeepsIt() {
        held("a", longAgo());
        SessionDocument s = new SessionDocument();
        s.setLastActivityAt(NOW.minus(Duration.ofMinutes(5)));
        when(sessions.listForProject("acme", "a")).thenReturn(List.of(s));

        assertThat(sweeper.runOnce(NOW)).isZero();
    }

    @Test
    void aRunningOrWaitingProcessKeepsIt() {
        for (ThinkProcessStatus status : List.of(ThinkProcessStatus.RUNNING, ThinkProcessStatus.BLOCKED)) {
            held("a", longAgo());
            ThinkProcessDocument p = new ThinkProcessDocument();
            p.setStatus(status);
            when(processes.findByProject("acme", "a", 200)).thenReturn(List.of(p));

            assertThat(sweeper.runOnce(NOW)).as(status.name()).isZero();
        }
    }

    @Test
    void anIdleProcessDoesNotKeepIt() {
        held("a", longAgo());
        ThinkProcessDocument p = new ThinkProcessDocument();
        p.setStatus(ThinkProcessStatus.IDLE);
        when(processes.findByProject("acme", "a", 200)).thenReturn(List.of(p));

        assertThat(sweeper.runOnce(NOW)).isEqualTo(1);
    }

    @Test
    void aRunningExecJobKeepsIt() {
        held("a", longAgo());
        Instant now = Instant.now();
        exec.register(new ExecutionRegistryEntry(
                "job-1",
                new ExecutionOwner.Runner("runner-acme"),
                "acme",
                "a",
                null,
                null,
                "sleep 600",
                null,
                now,
                now,
                null,
                ExecutionStatus.RUNNING,
                null,
                null,
                null));

        assertThat(sweeper.runOnce(NOW)).isZero();
    }

    @Test
    void theTenantProjectIsNeverUnloaded() {
        activation.activate("acme", "_tenant");
        tracker.touch("acme", "_tenant", longAgo());

        assertThat(sweeper.runOnce(NOW)).isZero();
    }

    @Test
    void aReleaseThatThrowsDoesNotStopTheRound() {
        held("bad", longAgo());
        held("good", longAgo());
        when(lifecycle.release("acme", "bad", false)).thenThrow(new IllegalStateException("boom"));

        assertThat(sweeper.runOnce(NOW)).isEqualTo(1);
    }
}
