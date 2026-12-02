package de.mhus.vance.brain.documents.events;

import de.mhus.vance.shared.document.DocumentChangedEvent;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Component;

/**
 * Turns a {@link DocumentChangedEvent} into the {@link RoutedDocumentChangedEvent} the caches of
 * the loaded projects listen to. Fires inline, so the writer sees the refresh before its next read.
 */
@Component
@RequiredArgsConstructor
@Slf4j
public class DocumentChangeRouter {

    private final ApplicationEventPublisher eventPublisher;

    @EventListener
    public void onDocumentChanged(DocumentChangedEvent event) {
        try {
            eventPublisher.publishEvent(routed(event));
        } catch (RuntimeException ex) {
            // The router is the last line between a successful Mongo write and any cache-refresh
            // side effect. A failure here must not unwind the write — log it loudly and let the
            // next read fall back to a lazy bootstrap.
            log.warn(
                    "DocumentChangeRouter: failed to route '{}/{}/{}': {}",
                    event.tenantId(),
                    event.projectId(),
                    event.path(),
                    ex.toString(),
                    ex);
        }
    }

    private static RoutedDocumentChangedEvent routed(DocumentChangedEvent event) {
        return switch (event) {
            case DocumentChangedEvent.Upserted u ->
                new RoutedDocumentChangedEvent.Upserted(u.tenantId(), u.projectId(), u.path(), u.documentId());
            case DocumentChangedEvent.Deleted d ->
                new RoutedDocumentChangedEvent.Deleted(d.tenantId(), d.projectId(), d.path(), d.documentId());
        };
    }
}
