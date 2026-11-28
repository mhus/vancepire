package de.mhus.vance.shared.project;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;

/** Defaults of the actual state, and which desired states are started unasked. */
class ProjectActualStateTest {


    @Test
    void aNewProjectDefaultsToStopped() {
        assertThat(ProjectDocument.builder().build().getActualState()).isEqualTo(ProjectActualState.STOPPED);
    }

    @Test
    void anIdleProjectIsNotStartedUnasked() {
        assertThat(ProjectService.wantsToRun(ProjectStatus.IDLE)).isFalse();
        assertThat(ProjectService.wantsToRun(ProjectStatus.SUSPENDED)).isFalse();
        assertThat(ProjectService.wantsToRun(ProjectStatus.RUNNING)).isTrue();
    }
}
