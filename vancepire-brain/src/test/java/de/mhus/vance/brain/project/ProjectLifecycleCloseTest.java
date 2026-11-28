package de.mhus.vance.brain.project;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import de.mhus.vance.brain.session.SessionLifecycleService;
import de.mhus.vance.shared.project.ProjectDocument;
import de.mhus.vance.shared.project.ProjectService;
import de.mhus.vance.shared.project.ProjectStatus;
import de.mhus.vance.shared.projectgroup.ProjectGroupService;
import de.mhus.vance.shared.role.RoleBootstrap;
import de.mhus.vance.shared.session.SessionService;
import java.util.Optional;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.InOrder;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.context.ApplicationEventPublisher;

/**
 * Archiving writes CLOSED first, so nothing can bring the project up mid-teardown, and then stops
 * it if it is running, with its sessions suspended.
 */
class ProjectLifecycleCloseTest {

    private static final String TENANT = "acme";
    private static final String PROJECT = "kunde-x";

    private ProjectService projectService;
    private ApplicationEventPublisher eventPublisher;
    private ProjectActivationRegistry registry;
    private SessionLifecycleService sessionLifecycle;
    private ProjectLifecycleService service;

    @SuppressWarnings("unchecked")
    @BeforeEach
    void setUp() {
        projectService = mock(ProjectService.class);
        eventPublisher = mock(ApplicationEventPublisher.class);
        registry = new ProjectActivationRegistry();
        sessionLifecycle = mock(SessionLifecycleService.class);
        ObjectProvider<SessionLifecycleService> sessionProvider = mock(ObjectProvider.class);
        when(sessionProvider.getObject()).thenReturn(sessionLifecycle);
        when(projectService.close(TENANT, PROJECT, "archived")).thenReturn(doc(ProjectStatus.CLOSED));
        service = new ProjectLifecycleService(
                projectService,
                mock(SessionService.class),
                eventPublisher,
                registry,
                mock(ObjectProvider.class),
                mock(ObjectProvider.class),
                mock(ObjectProvider.class),
                mock(RoleBootstrap.class),
                mock(ProjectGroupService.class),
                mock(ProjectLiveService.class),
                sessionProvider);
    }

    private static ProjectDocument doc(ProjectStatus status) {
        return ProjectDocument.builder()
                .tenantId(TENANT)
                .name(PROJECT)
                .status(status)
                .build();
    }

    @Test
    void aRunningProject_isClosedFirst_thenStoppedWithItsSessionsSuspended() {
        registry.activate(TENANT, PROJECT);

        service.close(TENANT, PROJECT, "archived");

        InOrder order = inOrder(projectService, sessionLifecycle, eventPublisher);
        order.verify(projectService).close(TENANT, PROJECT, "archived");
        order.verify(sessionLifecycle).suspendProjectSessions(TENANT, PROJECT);
        order.verify(eventPublisher).publishEvent(new ProjectEnginesStopRequested(TENANT, PROJECT));
        assertThat(registry.isActive(TENANT, PROJECT)).isFalse();
    }

    @Test
    void aStoppedProject_stopsNothing() {
        service.close(TENANT, PROJECT, "archived");

        verify(eventPublisher, never()).publishEvent(any());
    }

    @Test
    void systemProject_touchesNothing() {
        assertThatThrownBy(() -> service.close(TENANT, "_user_alice", "archived"))
                .isInstanceOf(ProjectService.SystemProjectProtectedException.class);

        verify(projectService, never()).close(anyString(), anyString(), anyString());
    }

    @Test
    void shutdown_stopsTheRunningProjects_andWritesNoStatus() {
        registry.activate(TENANT, "alpha");
        registry.activate(TENANT, "beta");

        service.stopAllOnShutdown();

        verify(eventPublisher).publishEvent(new ProjectEnginesStopRequested(TENANT, "alpha"));
        verify(eventPublisher).publishEvent(new ProjectEnginesStopRequested(TENANT, "beta"));
        verify(sessionLifecycle, never()).suspendProjectSessions(anyString(), anyString());
        verify(projectService, never()).transitionStatus(any(), any(), any(), any());
        assertThat(registry.size()).isZero();
    }
}
