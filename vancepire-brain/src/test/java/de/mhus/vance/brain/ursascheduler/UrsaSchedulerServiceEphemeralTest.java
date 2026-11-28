package de.mhus.vance.brain.ursascheduler;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import de.mhus.vance.shared.project.ProjectService;
import de.mhus.vance.shared.ursascheduler.UrsaSchedulerLoader;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

/** An EPHEMERAL project registers no scheduler, however it comes up or is refreshed. */
@ExtendWith(MockitoExtension.class)
class UrsaSchedulerServiceEphemeralTest {

    @Mock
    private UrsaSchedulerLoader loader;

    @Mock
    private ProjectService projects;

    @InjectMocks
    private UrsaSchedulerService service;

    @Test
    void bootstrapOfAnEphemeralProjectRegistersNothing() {
        when(projects.isEphemeral("acme", "hub")).thenReturn(true);

        assertThat(service.bootstrapProject("acme", "hub")).isZero();

        verifyNoInteractions(loader);
    }

    @Test
    void refreshOneOfAnEphemeralProjectRegistersNothing() {
        when(projects.isEphemeral("acme", "hub")).thenReturn(true);

        assertThat(service.refreshOne("acme", "hub", "nightly")).isFalse();

        verifyNoInteractions(loader);
    }
}
