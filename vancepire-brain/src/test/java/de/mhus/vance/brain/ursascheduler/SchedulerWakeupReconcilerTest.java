package de.mhus.vance.brain.ursascheduler;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import de.mhus.vance.brain.project.ProjectOwnerRequirementService;
import de.mhus.vance.shared.document.DocumentService;
import de.mhus.vance.shared.project.ProjectService;
import de.mhus.vance.shared.project.ProjectService.ProjectRef;
import de.mhus.vance.shared.ursascheduler.SchedulerWakeupService;
import java.util.List;
import org.junit.jupiter.api.Test;

class SchedulerWakeupReconcilerTest {

    private final ProjectService projects = mock(ProjectService.class);
    private final DocumentService documents = mock(DocumentService.class);
    private final SchedulerWakeupService wakeups = mock(SchedulerWakeupService.class);
    private final ProjectOwnerRequirementService owners = mock(ProjectOwnerRequirementService.class);
    private final SchedulerWakeupReconciler reconciler =
            new SchedulerWakeupReconciler(projects, documents, wakeups, owners);

    private static ProjectRef ref(String id, String name) {
        return new ProjectRef(id, "acme", name);
    }

    @Test
    void projectWithSchedulerDocuments_isRecomputed() {
        when(projects.findPageAfter(null, 10)).thenReturn(List.of(ref("1", "a")));
        when(documents.existsAnyUnderPrefixes(eq("acme"), eq("a"), anyList(), eq(".yaml")))
                .thenReturn(true);
        when(wakeups.refreshProject("acme", "a")).thenReturn(1);

        var page = reconciler.reconcilePage(null, 10);

        assertThat(page.changed()).isEqualTo(1);
        assertThat(page.projects()).isEqualTo(1);
        verify(wakeups, never()).deleteProject(any(), any());
    }

    @Test
    void projectWithoutSchedulerDocuments_losesItsRowsAndIsNotLoaded() {
        when(projects.findPageAfter(null, 10)).thenReturn(List.of(ref("1", "a")));
        when(documents.existsAnyUnderPrefixes(eq("acme"), eq("a"), anyList(), eq(".yaml")))
                .thenReturn(false);
        when(wakeups.deleteProject("acme", "a")).thenReturn(2L);

        var page = reconciler.reconcilePage(null, 10);

        assertThat(page.changed()).isEqualTo(2);
        verify(wakeups, never()).refreshProject(any(), any());
    }

    @Test
    void homelessProjectIsSkipped() {
        when(projects.findPageAfter(null, 10)).thenReturn(List.of(ref("1", "_tenant")));

        reconciler.reconcilePage(null, 10);

        verify(documents, never()).existsAnyUnderPrefixes(any(), any(), anyList(), any());
    }

    @Test
    void oneBrokenProjectDoesNotStopThePage() {
        when(projects.findPageAfter(null, 10)).thenReturn(List.of(ref("1", "bad"), ref("2", "good")));
        when(documents.existsAnyUnderPrefixes(any(), any(), anyList(), any())).thenReturn(true);
        when(wakeups.refreshProject("acme", "bad")).thenThrow(new IllegalStateException("boom"));
        when(wakeups.refreshProject("acme", "good")).thenReturn(1);

        var page = reconciler.reconcilePage(null, 10);

        assertThat(page.changed()).isEqualTo(1);
    }

    @Test
    void cursorIsTheLastIdOfAFullPage_andNullOnceThePassReachesTheEnd() {
        when(projects.findPageAfter(null, 2)).thenReturn(List.of(ref("1", "a"), ref("2", "b")));
        when(projects.findPageAfter("2", 2)).thenReturn(List.of(ref("3", "c")));
        when(documents.existsAnyUnderPrefixes(any(), any(), anyList(), any())).thenReturn(false);

        assertThat(reconciler.reconcilePage(null, 2).nextCursor()).isEqualTo("2");
        assertThat(reconciler.reconcilePage("2", 2).nextCursor()).isNull();
    }

    @Test
    void aWrongOwnerRequiredFlagIsCorrectedAndCounted() {
        when(projects.findPageAfter(null, 10)).thenReturn(List.of(ref("1", "a"), ref("2", "b")));
        when(documents.existsAnyUnderPrefixes(any(), any(), anyList(), any())).thenReturn(false);
        when(owners.reconcile("acme", "a")).thenReturn(true);
        when(owners.reconcile("acme", "b")).thenReturn(false);

        var page = reconciler.reconcilePage(null, 10);

        assertThat(page.ownerFlags()).isEqualTo(1);
    }
}
