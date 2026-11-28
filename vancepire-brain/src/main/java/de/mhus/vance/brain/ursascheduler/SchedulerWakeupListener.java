package de.mhus.vance.brain.ursascheduler;

import de.mhus.vance.shared.document.DocumentChangedEvent;
import de.mhus.vance.shared.project.ProjectService;
import de.mhus.vance.shared.ursascheduler.SchedulerWakeupService;
import de.mhus.vance.shared.ursascheduler.UrsaSchedulerLoader;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.context.event.EventListener;
import org.springframework.scheduling.annotation.Async;
import org.springframework.stereotype.Component;

/**
 * Keeps the "next fire" index current when a scheduler document is created,
 * edited or deleted.
 *
 * <p>Listens to the raw event on every server, not the routed one: the index is
 * cluster-wide data about a project that may be held by no server at all, so
 * ownership cannot be a precondition. The same reasoning as
 * {@code ProjectOwnerRequirementListener}.
 *
 * <p>The event is a fast path, not a guarantee — it is lost when the server dies
 * with a full queue. {@link SchedulerWakeupReconcileTick} is what makes the
 * index correct.
 */
@Component
@RequiredArgsConstructor
@Slf4j
public class SchedulerWakeupListener {

    private final SchedulerWakeupService wakeupService;

    @Async
    @EventListener
    public void onDocumentChanged(DocumentChangedEvent event) {
        String path = event.path();
        if (!path.startsWith(UrsaSchedulerLoader.SCHEDULER_PATH_PREFIX)
                || !path.endsWith(UrsaSchedulerLoader.SCHEDULER_PATH_SUFFIX)
                || ProjectService.isHomeless(event.projectId())) {
            return;
        }
        try {
            wakeupService.refreshProject(event.tenantId(), event.projectId());
        } catch (RuntimeException e) {
            log.warn(
                    "Wakeup index refresh failed for {}/{} after '{}': {}",
                    event.tenantId(),
                    event.projectId(),
                    path,
                    e.toString());
        }
    }
}
