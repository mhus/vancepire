package de.mhus.vance.brain.project;

import de.mhus.vance.api.thinkprocess.ThinkProcessStatus;
import de.mhus.vance.brain.execution.ExecutionRegistryService;
import de.mhus.vance.brain.execution.ExecutionScopeFilter;
import de.mhus.vance.shared.metric.MetricService;
import de.mhus.vance.shared.project.LifecycleType;
import de.mhus.vance.shared.project.ProjectDocument;
import de.mhus.vance.shared.project.ProjectService;
import de.mhus.vance.shared.session.SessionDocument;
import de.mhus.vance.shared.session.SessionService;
import de.mhus.vance.shared.thinkprocess.ThinkProcessService;
import de.mhus.vance.shared.ursascheduler.SchedulerWakeupService;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/**
 * Unloads a project when it has had nothing to do for a
 * while — the second half of "a project is only resident while it has work"
 * 
 * <p>A project is
 * unloaded ({@link ProjectLifecycleService#release}: engines stop,
 * the desired state stays {@code RUNNING}) only when <em>every</em> one of these
 * holds, and each is a reason not to:
 * <ul>
 *   <li>it is {@code AUTO} and does not require an owner — whatever keeps a
 *       project running on purpose is not this sweeper's to undo;</li>
 *   <li>nothing happened for {@code after}: not a bring, a scheduler run or a
 *       hook ({@link ProjectActivityTracker}), and no session frame;</li>
 *   <li>its soonest scheduler is further away than {@code after} — unloading a
 *       project the wakeup round would bring back in minutes is pure cost;</li>
 *   <li>no client is connected, no process is {@code RUNNING} or {@code BLOCKED}
 *       (waiting for an answer), and no exec job runs.</li>
 * </ul>
 *
 * <p>The workspace is deliberately <em>not</em> a criterion: the cloud has no
 * scratch workspace and a single node has only one server to bring the project
 * back on. A project without a tracker entry gets its clock started instead of
 * being unloaded.
 *
 * <p>Switched together with the wakeup ({@code vance.project.wakeup.enabled},
 * default off): releasing projects is only safe when something brings them back.
 * Metric {@code vance.project.idle.unloaded} (no tags).
 */
@Component
@Slf4j
public class ProjectIdleUnloadSweeper {

    /** Newest processes inspected per project, as the idle detector does. */
    private static final int PROCESS_WINDOW = 200;

    private final ProjectActivationRegistry activationRegistry;
    private final ProjectActivityTracker activityTracker;
    private final ProjectService projectService;
    private final SessionService sessionService;
    private final ThinkProcessService thinkProcessService;
    private final ExecutionRegistryService executions;
    private final SchedulerWakeupService wakeupService;
    private final ProjectLifecycleService lifecycleService;
    private final MetricService metricService;
    private final boolean enabled;
    private final Duration after;

    public ProjectIdleUnloadSweeper(
            ProjectActivationRegistry activationRegistry,
            ProjectActivityTracker activityTracker,
            ProjectService projectService,
            SessionService sessionService,
            ThinkProcessService thinkProcessService,
            ExecutionRegistryService executions,
            SchedulerWakeupService wakeupService,
            ProjectLifecycleService lifecycleService,
            MetricService metricService,
            @Value("${vance.project.wakeup.enabled:false}") boolean enabled,
            @Value("${vance.project.idle-unload.after:PT60M}") Duration after) {
        this.activationRegistry = activationRegistry;
        this.activityTracker = activityTracker;
        this.projectService = projectService;
        this.sessionService = sessionService;
        this.thinkProcessService = thinkProcessService;
        this.executions = executions;
        this.wakeupService = wakeupService;
        this.lifecycleService = lifecycleService;
        this.metricService = metricService;
        this.enabled = enabled;
        this.after = after;
    }

    @Scheduled(
            fixedDelayString = "${vance.project.idle-unload.interval:PT60S}",
            initialDelayString = "${vance.project.idle-unload.initial-delay:PT5M}")
    public void tick() {
        if (!enabled || after.isZero() || after.isNegative()) {
            return;
        }
        try {
            runOnce(Instant.now());
        } catch (RuntimeException e) {
            log.warn("ProjectIdleUnloadSweeper: round failed: {}", e.toString());
        }
    }

    /** One round — extracted so tests can drive it deterministically. Returns how many projects were unloaded. */
    int runOnce(Instant now) {
        int unloaded = 0;
        java.util.Set<String> held = activationRegistry.snapshot();
        recheckAfter.keySet().retainAll(held);
        for (String key : held) {
            int slash = key.indexOf('/');
            if (slash <= 0) continue;
            Instant notBefore = recheckAfter.get(key);
            if (notBefore != null && now.isBefore(notBefore)) continue;
            String tenantId = key.substring(0, slash);
            String projectName = key.substring(slash + 1);
            try {
                if (shouldUnload(tenantId, projectName, now, key) && unload(tenantId, projectName)) {
                    unloaded++;
                }
            } catch (RuntimeException e) {
                log.warn("ProjectIdleUnloadSweeper: could not judge '{}/{}': {}", tenantId, projectName, e.toString());
            }
        }
        return unloaded;
    }

    /**
     * A project that has been quiet for long enough but is kept anyway (it needs its owner, a scheduler is
     * due soon, a session is bound) is judged again only after this pause: the checks cost several
     * queries per project, and the reason rarely changes within minutes.
     */
    private static final Duration RECHECK_PAUSE = Duration.ofMinutes(5);

    private final java.util.Map<String, Instant> recheckAfter = new java.util.concurrent.ConcurrentHashMap<>();

    private boolean shouldUnload(String tenantId, String projectName, Instant now, String key) {
        boolean unload = judge(tenantId, projectName, now);
        if (unload) {
            recheckAfter.remove(key);
        } else if (Duration.between(
                                activityTracker.lastTouch(tenantId, projectName).orElse(now), now)
                        .compareTo(after)
                >= 0) {
            // quiet long enough, yet kept: pause the expensive checks
            recheckAfter.put(key, now.plus(RECHECK_PAUSE));
        }
        return unload;
    }

    private boolean judge(String tenantId, String projectName, Instant now) {
        if (ProjectService.isHomeless(projectName)) return false;
        Optional<Instant> last = activityTracker.lastTouch(tenantId, projectName);
        if (last.isEmpty()) {
            activityTracker.touch(tenantId, projectName, now); // start the clock, do not guess
            return false;
        }
        if (Duration.between(last.get(), now).compareTo(after) < 0) return false;

        ProjectDocument project =
                projectService.findByTenantAndName(tenantId, projectName).orElse(null);
        if (project == null) return false;
        // EPHEMERAL is "only on demand": nothing starts it by itself, so nothing may keep it either. Its
        // scheduler entries and hooks do not count — they are the very thing the operator switched off.
        boolean onDemand = project.getLifecycleType() == LifecycleType.EPHEMERAL;
        if (!onDemand && (project.getLifecycleType() != LifecycleType.AUTO || project.isOwnerRequired())) {
            return false;
        }
        if (!onDemand) {
            Optional<Instant> nextFire = wakeupService.earliestNextFire(tenantId, projectName);
            if (nextFire.isPresent() && nextFire.get().isBefore(now.plus(after))) return false;
        }

        List<SessionDocument> sessions = sessionService.listForProject(tenantId, projectName);
        Instant quietSince = now.minus(after);
        for (SessionDocument s : sessions) {
            if (s.getBoundConnectionId() != null) return false;
            if (s.getLastActivityAt() != null && s.getLastActivityAt().isAfter(quietSince)) return false;
        }
        boolean busy = thinkProcessService.findByProject(tenantId, projectName, PROCESS_WINDOW).stream()
                .anyMatch(p ->
                        p.getStatus() == ThinkProcessStatus.RUNNING || p.getStatus() == ThinkProcessStatus.BLOCKED);
        if (busy) return false;
        return executions
                .list(new ExecutionScopeFilter(tenantId, projectName, null, null, null, true))
                .isEmpty();
    }

    private boolean unload(String tenantId, String projectName) {
        boolean released = lifecycleService.release(tenantId, projectName, false);
        if (released) {
            metricService.counter("vance.project.idle.unloaded").increment();
            log.info("Project '{}/{}' unloaded after {} without activity", tenantId, projectName, after);
        }
        return released;
    }
}
