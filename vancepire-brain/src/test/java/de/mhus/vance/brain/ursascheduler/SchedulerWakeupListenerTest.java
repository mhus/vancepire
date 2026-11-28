package de.mhus.vance.brain.ursascheduler;

import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;

import de.mhus.vance.shared.document.DocumentChangedEvent;
import de.mhus.vance.shared.ursascheduler.SchedulerWakeupService;
import org.junit.jupiter.api.Test;

class SchedulerWakeupListenerTest {

    private final SchedulerWakeupService wakeups = mock(SchedulerWakeupService.class);
    private final SchedulerWakeupListener listener = new SchedulerWakeupListener(wakeups);

    @Test
    void aSchedulerDocumentRefreshesItsProject() {
        listener.onDocumentChanged(
                new DocumentChangedEvent.Upserted("acme", "p1", "_vance/scheduler/nightly.yaml", "d1"));

        verify(wakeups).refreshProject("acme", "p1");
    }

    @Test
    void deletionRefreshesToo_soTheRowGoesAway() {
        listener.onDocumentChanged(
                new DocumentChangedEvent.Deleted("acme", "p1", "_vance/scheduler/nightly.yaml", "d1"));

        verify(wakeups).refreshProject("acme", "p1");
    }

    @Test
    void otherDocumentsAreIgnored() {
        listener.onDocumentChanged(new DocumentChangedEvent.Upserted("acme", "p1", "notes/a.md", "d1"));
        listener.onDocumentChanged(new DocumentChangedEvent.Upserted("acme", "p1", "_vance/scheduler/README.md", "d2"));

        verify(wakeups, never()).refreshProject(org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.any());
    }

    @Test
    void theTenantProjectHasNoIndex() {
        listener.onDocumentChanged(
                new DocumentChangedEvent.Upserted("acme", "_tenant", "_vance/scheduler/x.yaml", "d1"));

        verify(wakeups, never()).refreshProject(org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.any());
    }
}
