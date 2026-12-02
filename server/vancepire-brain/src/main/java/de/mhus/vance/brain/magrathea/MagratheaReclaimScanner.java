package de.mhus.vance.brain.magrathea;

import de.mhus.vance.api.magrathea.MagratheaTaskType;
import de.mhus.vance.shared.magrathea.MagratheaTaskDocument;
import de.mhus.vance.shared.magrathea.MagratheaTaskService;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/**
 * In-memory scheduled scanner that frees orphaned CLAIMED tasks
 * (plan §11). A "stale" task is one with
 * {@code status == CLAIMED AND runStatus IS NULL} (i.e. a synchronous
 * type-executor that lost its server mid-run) whose
 * {@code claimedAt < now - graceTimeout} and whose {@code heartbeatAt}
 * is either unset or also stale.
 *
 * <p>Tasks in {@code WAITING_SUBPROCESS} / {@code WAITING_INBOX} /
 * {@code WAITING_TIMER} / {@code WAITING_SUBWORKFLOW} are
 * <strong>not</strong> reclaimed — their completion arrives through
 * the matching listener regardless of which server claimed them.
 *
 * <p>When {@code attemptCount > maxClaimAttempts}, the task is failed
 * terminally with {@code outcome = technical_error}; the
 * state-machine's {@code catch:} block handles recovery from there.
 */
@Component
@ConditionalOnProperty(value = "vance.services.magrathea", havingValue = "true", matchIfMissing = false)
@RequiredArgsConstructor
@Slf4j
public class MagratheaReclaimScanner {

    private static final long SCAN_INTERVAL_MS = 60_000L;
    private static final int SCAN_BATCH = 64;
    private static final Duration GRACE_TIMEOUT = Duration.ofMinutes(5);
    private static final int MAX_CLAIM_ATTEMPTS = 3;

    private final MagratheaTaskService taskService;
    private final MagratheaCompletionEventBus eventBus;
    private final MagratheaThinkProcessCompletionListener subProcessReconciler;

    @Scheduled(fixedDelay = SCAN_INTERVAL_MS, initialDelay = SCAN_INTERVAL_MS)
    public void scan() {
        Instant threshold = Instant.now().minus(GRACE_TIMEOUT);
        List<MagratheaTaskDocument> stale = taskService.findStaleClaimed(threshold, SCAN_BATCH);
        if (stale.isEmpty()) return;
        for (MagratheaTaskDocument task : stale) {
            if (task.getAttemptCount() >= MAX_CLAIM_ATTEMPTS) {
                failTerminally(task);
            } else {
                reclaim(task);
            }
        }
    }

    /**
     * Crash-recovery for lost subprocess-completion events (plan §11,
     * code-review Phase 2 HIGH #4). The {@code agent_task} completion path
     * rides an in-memory {@code ThinkProcessStatusChangedEvent}: a server
     * crash between event-fire and lane dispatch — or a subprocess that
     * closed while no server was listening — leaves the task stuck in
     * {@code WAITING_SUBPROCESS} with no timeout and no recovery. This
     * scan finds tasks that have waited past the grace and reconciles
     * each against the persisted ThinkProcess status; a still-running
     * subprocess is left untouched, a terminal one re-drives the same
     * completion mapping the live listener would have produced.
     */
    @Scheduled(fixedDelay = SCAN_INTERVAL_MS, initialDelay = SCAN_INTERVAL_MS)
    public void recoverLostSubprocessCompletions() {
        Instant threshold = Instant.now().minus(GRACE_TIMEOUT);
        List<MagratheaTaskDocument> waiting = taskService.findWaitingSubprocessClaimedBefore(threshold, SCAN_BATCH);
        for (MagratheaTaskDocument task : waiting) {
            String subProcessId = task.getSubProcessId();
            if (subProcessId == null) {
                continue;
            }
            try {
                boolean reconciled = subProcessReconciler.reconcile(task, subProcessId);
                if (reconciled) {
                    log.warn(
                            "Magrathea recovery: task='{}' state='{}' subProcess='{}'"
                                    + " re-driven from persisted status (lost completion event)",
                            task.getId(),
                            task.getStateName(),
                            subProcessId);
                }
            } catch (RuntimeException ex) {
                log.warn(
                        "Magrathea recovery: reconcile failed for task {} (subProcess {})",
                        task.getId(),
                        subProcessId,
                        ex);
            }
        }
    }

    private void reclaim(MagratheaTaskDocument task) {
        Optional<MagratheaTaskDocument> reclaimed = taskService.reclaim(task.getId());
        if (reclaimed.isEmpty()) {
            log.debug("Magrathea reclaim race lost for task {}", task.getId());
            return;
        }
        log.warn(
                "Magrathea reclaim: task='{}' state='{}' attemptCount={} re-queued",
                task.getId(),
                task.getStateName(),
                reclaimed.get().getAttemptCount());
    }

    private void failTerminally(MagratheaTaskDocument task) {
        // The completion-event flow handles the actual termination —
        // we publish the same shape the type-executor would have
        // produced on its own failure. The dispatcher's idempotency
        // (appendIfAbsent on TaskResultRecord) keeps duplicates safe.
        log.warn(
                "Magrathea reclaim: task='{}' state='{}' attemptCount={} exhausted — failing",
                task.getId(),
                task.getStateName(),
                task.getAttemptCount());
        eventBus.publish(new TaskCompletedEvent(
                task.getTenantId(),
                task.getProjectId(),
                task.getWorkflowRunId(),
                task.getId(),
                task.getStateName(),
                task.getTaskType() == null ? MagratheaTaskType.CONDITION_TASK : task.getTaskType(),
                "technical_error",
                /* output */ null,
                "Magrathea task exhausted max claim attempts (" + MAX_CLAIM_ATTEMPTS + ") — last server="
                        + task.getClaimedBy(),
                /* durationMs */ 0L,
                /* nextStateOverride */ null));
    }
}
