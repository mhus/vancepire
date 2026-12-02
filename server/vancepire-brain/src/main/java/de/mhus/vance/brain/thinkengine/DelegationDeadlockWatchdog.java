package de.mhus.vance.brain.thinkengine;

import de.mhus.vance.api.thinkprocess.CloseReason;
import de.mhus.vance.shared.thinkprocess.ThinkProcessDocument;
import de.mhus.vance.shared.thinkprocess.ThinkProcessService;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/**
 * Safety-net for the dangling-delegation pattern: a sub-process worker
 * sits in {@link de.mhus.vance.api.thinkprocess.ThinkProcessStatus#BLOCKED}
 * with an empty inbox and no progress for longer than
 * {@link #staleAfter}, while its parent's
 * {@code activeDelegationWorkerId} still points at it. The worker has
 * nothing that will wake it up, the parent can't move forward — without
 * intervention the conversation is dead.
 *
 * <p>{@link de.mhus.vance.brain.ford.Ford} and
 * {@link de.mhus.vance.brain.arthur.ArthurEngine} close themselves
 * proactively when their action-loop / format-correction recovery path
 * fires (see those engines' {@code runTurnFor} finally blocks). This
 * watchdog catches the residual cases: bugs in other engines, scheduler
 * glitches, lost wakeups across servers, anything we haven't anticipated.
 *
 * <p>Action: {@link ThinkProcessService#closeProcess} the worker with
 * {@link CloseReason#STOPPED} (abnormal termination — distinct from
 * {@link CloseReason#DONE} which the engines emit on graceful recovery).
 * The close fires a status-change event, which
 * {@link ParentNotificationListener} turns into a STOPPED ProcessEvent
 * on the parent's inbox; the parent's
 * {@code reconcileWorkerLinksFromInbox} then clears the delegation
 * pointer.
 *
 * <p>Configurable via:
 * <ul>
 *   <li>{@code vance.thinkengine.deadlockWatchdog.enabled} (default {@code true})</li>
 *   <li>{@code vance.thinkengine.deadlock-watchdog.interval} (default {@code PT60S})</li>
 *   <li>{@code vance.thinkengine.deadlock-watchdog.initial-delay} (default {@code PT2M})</li>
 *   <li>{@code vance.thinkengine.deadlock-watchdog.stale-after} (default {@code PT10M})</li>
 * </ul>
 */
@Component
// The key is dashed for the same reason the placeholders below are:
// @ConditionalOnProperty resolves through Environment.getProperty, so a
// camel-cased name is invisible to a word-separated environment variable.
// With matchIfMissing = true that was the worse half of the defect — the
// watchdog is on by default and could not be switched off from a deployment.
@ConditionalOnProperty(
        name = "vance.thinkengine.deadlock-watchdog.enabled",
        havingValue = "true",
        matchIfMissing = true)
@Slf4j
public class DelegationDeadlockWatchdog {

    private final ThinkProcessService thinkProcessService;
    private final Duration staleAfter;

    public DelegationDeadlockWatchdog(
            ThinkProcessService thinkProcessService,
            @Value("${vance.thinkengine.deadlock-watchdog.stale-after:PT10M}") Duration staleAfter) {
        this.thinkProcessService = thinkProcessService;
        this.staleAfter = staleAfter;
    }

    @Scheduled(
            fixedDelayString = "${vance.thinkengine.deadlock-watchdog.interval:PT60S}",
            initialDelayString = "${vance.thinkengine.deadlock-watchdog.initial-delay:PT2M}")
    public void tick() {
        try {
            sweep(Instant.now());
        } catch (RuntimeException e) {
            log.warn("DelegationDeadlockWatchdog sweep failed: {}", e.toString());
        }
    }

    /**
     * Pure sweep — extracted so tests can drive it deterministically.
     * Returns the number of stalled workers that were closed.
     */
    int sweep(Instant now) {
        Instant cutoff = now.minus(staleAfter);
        List<ThinkProcessDocument> stalled = thinkProcessService.findStalledDelegatedWorkers(cutoff);
        if (stalled.isEmpty()) {
            return 0;
        }
        int closed = 0;
        for (ThinkProcessDocument worker : stalled) {
            log.warn(
                    "Watchdog closing stalled delegated worker id='{}' parent='{}' "
                            + "tenant='{}' session='{}' updatedAt={} cutoff={}",
                    worker.getId(),
                    worker.getParentProcessId(),
                    worker.getTenantId(),
                    worker.getSessionId(),
                    worker.getUpdatedAt(),
                    cutoff);
            if (thinkProcessService.closeProcess(worker.getId(), CloseReason.STOPPED)) {
                closed++;
            }
        }
        log.info("DelegationDeadlockWatchdog swept {} stalled worker(s) (cutoff={})", closed, cutoff);
        return closed;
    }
}
