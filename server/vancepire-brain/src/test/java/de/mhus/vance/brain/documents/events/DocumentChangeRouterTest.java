package de.mhus.vance.brain.documents.events;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;

import de.mhus.vance.shared.document.DocumentChangedEvent;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.context.ApplicationEventPublisher;

class DocumentChangeRouterTest {

    private final ApplicationEventPublisher eventPublisher = mock(ApplicationEventPublisher.class);
    private final DocumentChangeRouter router = new DocumentChangeRouter(eventPublisher);

    @Test
    void anUpsertIsPublishedAsARoutedEvent() {
        router.onDocumentChanged(new DocumentChangedEvent.Upserted("acme", "p1", "documents/a.md", "doc-1"));

        ArgumentCaptor<Object> published = ArgumentCaptor.forClass(Object.class);
        verify(eventPublisher).publishEvent(published.capture());
        assertThat(published.getValue())
                .isEqualTo(new RoutedDocumentChangedEvent.Upserted("acme", "p1", "documents/a.md", "doc-1"));
    }

    @Test
    void aDeleteIsPublishedAsARoutedEvent() {
        router.onDocumentChanged(new DocumentChangedEvent.Deleted("acme", "p1", "documents/a.md", null));

        ArgumentCaptor<Object> published = ArgumentCaptor.forClass(Object.class);
        verify(eventPublisher).publishEvent(published.capture());
        assertThat(published.getValue())
                .isEqualTo(new RoutedDocumentChangedEvent.Deleted("acme", "p1", "documents/a.md", null));
    }

    @Test
    void aFailingListenerDoesNotUnwindTheWrite() {
        doThrow(new IllegalStateException("listener broke"))
                .when(eventPublisher)
                .publishEvent(any(Object.class));

        router.onDocumentChanged(new DocumentChangedEvent.Upserted("acme", "p1", "documents/a.md", "doc-1"));

        verify(eventPublisher).publishEvent(any(Object.class));
    }
}
