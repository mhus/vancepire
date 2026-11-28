package de.mhus.vance.brain.project;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import de.mhus.vance.brain.enginemessage.EngineMessageRouter;
import de.mhus.vance.brain.rag.ProjectRagService;
import de.mhus.vance.brain.session.SessionChatBootstrapper;
import de.mhus.vance.shared.project.ProjectActualState;
import de.mhus.vance.shared.project.ProjectDocument;
import de.mhus.vance.shared.project.ProjectService;
import de.mhus.vance.shared.project.ProjectStatus;
import de.mhus.vance.shared.role.RoleBootstrap;
import de.mhus.vance.shared.session.SessionService;
import java.util.Optional;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.context.ApplicationEventPublisher;

/**
 * {@code bring} must decide "nothing to do" from what <em>this process</em> has started, not from
 * {@code status}: the stored status is the intent and, after a crash, still says {@code RUNNING}.
 * Short-circuiting on it would leave the project unstarted — no session unbind and no
 * {@link ProjectEnginesStartRequested}, so scheduler, hooks and tool preload would stay dark.
 */
class ProjectLifecycleBringTest {

    private static final String TENANT = "acme";
    private static final String PROJECT = "test1";

    private ProjectService projectService;
    private SessionService sessionService;
    private ApplicationEventPublisher eventPublisher;
    private ProjectActivationRegistry registry;
    private ProjectLifecycleService service;

    @SuppressWarnings("unchecked")
    @BeforeEach
    void setUp() {
        projectService = mock(ProjectService.class);
        sessionService = mock(SessionService.class);
        eventPublisher = mock(ApplicationEventPublisher.class);
        registry = new ProjectActivationRegistry();

        ObjectProvider<ProjectRagService> rag = mock(ObjectProvider.class);
        ObjectProvider<SessionChatBootstrapper> chat = mock(ObjectProvider.class);
        ObjectProvider<EngineMessageRouter> router = mock(ObjectProvider.class);
        RoleBootstrap perms = mock(RoleBootstrap.class);

        service = new ProjectLifecycleService(
                projectService,
                sessionService,
                eventPublisher,
                registry,
                rag,
                chat,
                router,
                perms,
                mock(de.mhus.vance.shared.projectgroup.ProjectGroupService.class),
                mock(ProjectLiveService.class),
                mock(ObjectProvider.class));
    }

    private void givenStored(ProjectStatus status) {
        ProjectDocument doc = doc(status);
        // First read: what bring decides on. Later reads: what finishBring sees.
        when(projectService.findByTenantAndName(TENANT, PROJECT))
                .thenReturn(Optional.of(doc), Optional.of(doc(ProjectStatus.RUNNING)));
        when(projectService.transitionStatus(eq(TENANT), eq(PROJECT), any(), any()))
                .thenReturn(doc);
        when(projectService.setActualState(eq(TENANT), eq(PROJECT), any())).thenReturn(true);
        when(sessionService.unbindAllForProjects(anyString(), anyList())).thenReturn(0L);
    }

    private static ProjectDocument doc(ProjectStatus status) {
        return ProjectDocument.builder()
                .tenantId(TENANT)
                .name(PROJECT)
                .status(status)
                .build();
    }

    @Test
    void runningStatusFromAPreviousProcess_runsTheFullActivationPass() {
        // The crash-recovery case: status says RUNNING because a process that no
        // longer exists wrote it, and this one has started nothing.
        givenStored(ProjectStatus.RUNNING);

        service.bring(TENANT, PROJECT);

        verify(eventPublisher, times(1)).publishEvent(new ProjectEnginesStartRequested(TENANT, PROJECT));
        verify(sessionService, times(1)).unbindAllForProjects(eq(TENANT), anyList());
    }

    @Test
    void alreadyActive_shortCircuits() {
        givenStored(ProjectStatus.RUNNING);
        registry.activate(TENANT, PROJECT);

        service.bring(TENANT, PROJECT);

        verify(eventPublisher, never()).publishEvent(any());
    }

    @Test
    void suspendedProject_runsTheFullActivationPass() {
        givenStored(ProjectStatus.SUSPENDED);

        service.bring(TENANT, PROJECT);

        verify(eventPublisher, times(1)).publishEvent(new ProjectEnginesStartRequested(TENANT, PROJECT));
    }

    /**
     * The desired state moves to RUNNING first, as a strict CAS from what the
     * bring read — so an explicit suspend or close that landed in between wins
     * over the implicit bring — and the actual state walks STARTING → RUNNING.
     */
    @Test
    void bring_movesDesiredStateFirst_thenRecordsStartingAndRunning() {
        givenStored(ProjectStatus.IDLE);

        service.bring(TENANT, PROJECT);

        org.mockito.InOrder order = org.mockito.Mockito.inOrder(projectService);
        order.verify(projectService).transitionStatus(TENANT, PROJECT, ProjectStatus.IDLE, ProjectStatus.RUNNING);
        order.verify(projectService).setActualState(TENANT, PROJECT, ProjectActualState.STARTING);
        order.verify(projectService).setActualState(TENANT, PROJECT, ProjectActualState.RUNNING);
    }

    /**
     * An operator suspended the project while it was starting. The conflict
     * must surface — operator intent beats an implicit bring — and the actual
     * state must not be reported as RUNNING.
     */
    @Test
    void desiredStateChangedWhileStarting_surfacesTheConflict() {
        givenStored(ProjectStatus.SUSPENDED);
        when(projectService.findByTenantAndName(TENANT, PROJECT))
                .thenReturn(Optional.of(doc(ProjectStatus.SUSPENDED)));

        org.assertj.core.api.Assertions.assertThatThrownBy(() -> service.bring(TENANT, PROJECT))
                .isInstanceOf(ProjectService.ProjectStatusConflictException.class);

        verify(projectService, never()).setActualState(TENANT, PROJECT, ProjectActualState.RUNNING);
    }

    @Test
    void aMachineTriggerDoesNotWakeAnIdleProject() {
        givenStored(ProjectStatus.IDLE);

        org.assertj.core.api.Assertions.assertThat(service.bringIfWanted(TENANT, PROJECT))
                .isFalse();

        verify(eventPublisher, never()).publishEvent(any());
    }

    @Test
    void aMachineTriggerBringsAProjectThatWantsToRun() {
        givenStored(ProjectStatus.RUNNING);

        org.assertj.core.api.Assertions.assertThat(service.bringIfWanted(TENANT, PROJECT))
                .isTrue();

        verify(eventPublisher).publishEvent(new ProjectEnginesStartRequested(TENANT, PROJECT));
    }

    /**
     * Two callers (the autostart tick and a WS handler, say) bring the
     * same project at once. The second one must wait for the first and then
     * take the "already active here" short-circuit instead of running the
     * activation pass a second time.
     */
    @Test
    void concurrentBringsOnThisServer_activateOnce() throws Exception {
        ProjectDocument suspended = ProjectDocument.builder()
                .tenantId(TENANT)
                .name(PROJECT)
                .status(ProjectStatus.SUSPENDED)
                .build();
        ProjectDocument running = ProjectDocument.builder()
                .tenantId(TENANT)
                .name(PROJECT)
                .status(ProjectStatus.RUNNING)
                .build();
        when(projectService.findByTenantAndName(TENANT, PROJECT))
                .thenReturn(Optional.of(suspended), Optional.of(running));
        when(projectService.transitionStatus(eq(TENANT), eq(PROJECT), any(), any()))
                .thenReturn(running);
        when(sessionService.unbindAllForProjects(anyString(), anyList())).thenReturn(0L);

        Thread[] second = new Thread[1];
        java.util.concurrent.atomic.AtomicReference<Throwable> secondFailure =
                new java.util.concurrent.atomic.AtomicReference<>();
        org.mockito.Mockito.doAnswer(inv -> {
                    // While the first bring is inside its activation pass,
                    // start the second one and give it time to run into the
                    // lock. Without the lock it would start right now.
                    second[0] = new Thread(() -> {
                        try {
                            service.bring(TENANT, PROJECT);
                        } catch (Throwable t) {
                            secondFailure.set(t);
                        }
                    });
                    second[0].start();
                    second[0].join(300);
                    return null;
                })
                .doNothing()
                .when(eventPublisher)
                .publishEvent(any(Object.class));

        service.bring(TENANT, PROJECT);
        second[0].join(5_000);

        org.assertj.core.api.Assertions.assertThat(second[0].isAlive()).isFalse();
        org.assertj.core.api.Assertions.assertThat(secondFailure.get()).isNull();
        verify(eventPublisher, times(1)).publishEvent(new ProjectEnginesStartRequested(TENANT, PROJECT));
    }
}
