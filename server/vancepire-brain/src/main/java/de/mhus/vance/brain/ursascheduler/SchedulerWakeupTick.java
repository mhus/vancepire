package de.mhus.vance.brain.ursascheduler;

import de.mhus.vance.brain.project.ProjectActivationRegistry;
import de.mhus.vance.brain.project.ProjectLifecycleService;
import de.mhus.vance.shared.metric.MetricService;
import de.mhus.vance.shared.project.LifecycleType;
import de.mhus.vance.shared.project.ProjectDocument;
import de.mhus.vance.shared.project.ProjectService;
import de.mhus.vance.shared.ursascheduler.SchedulerWakeupDocument;
import de.mhus.vance.shared.ursascheduler.SchedulerWakeupService;
import java.time.Duration;
import java.time.Instant;
import java.util.HashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/**
 * The wakeup round: brings the projects whose scheduler is about to fire.
 *
 * <p>Runs on the Cluster-Master only. Reads the next-fire index
 * ({@code SchedulerWakeupService#findDue}) for rows due within {@code lead},
 * and for every project behind one that is awake in the sense of "wants to run,
 * is {@code AUTO}, and nobody holds a live lease" asks the placement for a server
 * ({@link PlacementTrigger#WAKEUP}). The server's project bootstrap then registers
 * the scheduler, which fires on its own cron trigger — or catches up once if
 * the placement came late ({@code UrsaSchedulerService#decideCatchUp}).
 *
 * <p>Resident projects are skipped, so most due rows cost one point read. The
 * round places at most {@code max-per-tick} projects and stops at the first
 * {@link ClusterFullException}: when no server has room, asking again for the next
 * project in the same tick only repeats the answer.
 *
 * <p>Switched by {@code vance.project.wakeup.enabled} (default off); an off tick
 * returns immediately. Metrics (no tenant tags):
 * {@code vance.scheduler.wakeup.placed} and {@code vance.scheduler.wakeup.refused}.
 */
@Component
@Slf4j
public class SchedulerWakeupTick {

    private static final int PAGE = 500;
    /** Bound on how deep one tick reads into the due rows. */
    private static final int MAX_PAGES = 20;

    private final SchedulerWakeupService wakeupService;
    private final ProjectService projectService;
    private final ProjectLifecycleService lifecycleService;
    private final ProjectActivationRegistry activationRegistry;
    private final MetricService metricService;
    private final boolean enabled;
    private final Duration lead;
    private final int maxPerTick;

    public SchedulerWakeupTick(
            SchedulerWakeupService wakeupService,
            ProjectService projectService,
            ProjectLifecycleService lifecycleService,
            ProjectActivationRegistry activationRegistry,
            MetricService metricService,
            @Value("${vance.project.wakeup.enabled:false}") boolean enabled,
            @Value("${vance.project.wakeup.lead:PT2M}") Duration lead,
            @Value("${vance.project.wakeup.max-per-tick:500}") int maxPerTick) {
        this.wakeupService = wakeupService;
        this.projectService = projectService;
        this.lifecycleService = lifecycleService;
        this.activationRegistry = activationRegistry;
        this.metricService = metricService;
        this.enabled = enabled;
        this.lead = lead;
        this.maxPerTick = maxPerTick;
    }

    @Scheduled(
            fixedDelayString = "${vance.project.wakeup.interval:PT15S}",
            initialDelayString = "${vance.project.wakeup.initial-delay:PT1M}")
    public void tick() {
        if (!enabled || maxPerTick <= 0) {
            return;
        }
        try {
            runOnce(Instant.now());
        } catch (RuntimeException e) {
            log.warn("SchedulerWakeupTick: round failed: {}", e.toString());
        }
    }

    /** One round — extracted so tests can drive it deterministically. Returns the projects started. */
    int runOnce(Instant now) {
        Instant until = now.plus(lead);
        Set<String> seen = new HashSet<>();
        int placed = 0;
        SchedulerWakeupDocument last = null;
        for (int page = 0; page < MAX_PAGES && placed < maxPerTick; page++) {
            List<SchedulerWakeupDocument> due = wakeupService.findDue(until, last, PAGE);
            if (due.isEmpty()) break;
            last = due.get(due.size() - 1);
            for (SchedulerWakeupDocument row : due) {
                if (placed >= maxPerTick) break;
                if (!seen.add(row.getTenantId() + "/" + row.getProjectId())) continue;
                switch (wake(row.getTenantId(), row.getProjectId())) {
                    case PLACED -> placed++;
                    case SKIPPED -> {}
                }
            }
            if (due.size() < PAGE) break;
        }
        return placed;
    }

    private enum Outcome {
        PLACED,
        SKIPPED
    }

    private Outcome wake(String tenantId, String projectId) {
        Optional<ProjectDocument> found = projectService.findByTenantAndName(tenantId, projectId);
        if (found.isEmpty()) {
            // the project is gone: its rows would only be read again and again
            wakeupService.deleteProject(tenantId, projectId);
            return Outcome.SKIPPED;
        }
        ProjectDocument project = found.get();
        if (project.getLifecycleType() != LifecycleType.AUTO
                || !ProjectService.wantsToRun(project.getStatus())
                || activationRegistry.isActive(tenantId, projectId)) {
            return Outcome.SKIPPED;
        }
        try {
            lifecycleService.bring(tenantId, projectId);
            metricService.counter("vance.scheduler.wakeup.placed").increment();
            return Outcome.PLACED;
        } catch (RuntimeException e) {
            metricService.counter("vance.scheduler.wakeup.refused").increment();
            log.warn("SchedulerWakeupTick: could not wake '{}/{}': {}", tenantId, projectId, e.toString());
            return Outcome.SKIPPED;
        }
    }
}
