package de.mhus.vance.brain.ursascheduler;

import de.mhus.vance.brain.project.ProjectOwnerRequirementService;
import de.mhus.vance.shared.document.DocumentService;
import de.mhus.vance.shared.project.ProjectService;
import de.mhus.vance.shared.ursascheduler.SchedulerWakeupService;
import de.mhus.vance.shared.ursascheduler.UrsaSchedulerLoader;
import java.util.List;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.jspecify.annotations.Nullable;
import org.springframework.stereotype.Service;

/**
 * Walks the projects and makes the "next fire" index match their scheduler
 * documents — the safety net under {@link SchedulerWakeupListener}.
 *
 * <p>Change events are lost when a server dies with its queue full or when a
 * recompute fails under load; the loadtest lost about 1 400 projects' state
 * that way and nothing ever repaired it (finding B5). The index is only
 * trustworthy if something re-derives it from the documents regardless of
 * whether an event arrived, and that has to start from <em>every</em> project:
 * a candidate set taken from the index itself would miss exactly the projects
 * whose rows are missing.
 *
 * <p>The same walk also re-derives {@code ownerRequired}
 * ({@link ProjectOwnerRequirementService#reconcile}). That flag has the same
 * weakness — it is set from the same lost events — and its boot repair only
 * ever removed surplus flags, never set missing ones, which left about 1 400
 * loadtest projects unplaced for good (finding B5). It matters with the wakeup
 * off, where the flag is what keeps a scheduler project placed, and still for
 * the contributors with it on.
 *
 * <p>One page per call, resumable by cursor, so the caller spreads a pass over
 * many ticks instead of scanning tens of thousands of projects at once. Per
 * project the cost is one {@code exists} on the document index; only a project
 * that holds scheduler documents is loaded and recomputed, and only rows that
 * changed are written.
 */
@Service
@RequiredArgsConstructor
@Slf4j
public class SchedulerWakeupReconciler {

    private static final List<String> SCHEDULER_PREFIX = List.of(UrsaSchedulerLoader.SCHEDULER_PATH_PREFIX);

    private final ProjectService projectService;
    private final DocumentService documentService;
    private final SchedulerWakeupService wakeupService;
    private final ProjectOwnerRequirementService ownerRequirementService;

    /**
     * @param nextCursor last project id of this page, or {@code null} when the
     *     pass reached the end
     * @param projects projects looked at
     * @param changed index rows written or removed
     * @param ownerFlags {@code ownerRequired} flags that were wrong and are now corrected
     */
    public record Page(@Nullable String nextCursor, int projects, int changed, int ownerFlags) {}

    public Page reconcilePage(@Nullable String afterId, int limit) {
        List<ProjectService.ProjectRef> page = projectService.findPageAfter(afterId, limit);
        int changed = 0;
        int ownerFlags = 0;
        for (ProjectService.ProjectRef project : page) {
            if (ProjectService.isHomeless(project.name())) continue;
            try {
                changed += reconcileProject(project.tenantId(), project.name());
                if (ownerRequirementService.reconcile(project.tenantId(), project.name())) ownerFlags++;
            } catch (RuntimeException e) {
                // One broken project must not stop the pass; the next pass retries it.
                log.warn(
                        "Wakeup index reconcile failed for {}/{}: {}",
                        project.tenantId(),
                        project.name(),
                        e.toString());
            }
        }
        String next = page.size() < limit ? null : page.get(page.size() - 1).id();
        return new Page(next, page.size(), changed, ownerFlags);
    }

    private int reconcileProject(String tenantId, String projectId) {
        boolean hasSchedulers = documentService.existsAnyUnderPrefixes(
                tenantId, projectId, SCHEDULER_PREFIX, UrsaSchedulerLoader.SCHEDULER_PATH_SUFFIX);
        if (!hasSchedulers) {
            return (int) wakeupService.deleteProject(tenantId, projectId);
        }
        return wakeupService.refreshProject(tenantId, projectId);
    }
}
