package de.mhus.vance.brain.bootstrap;

import de.mhus.vance.brain.project.ProjectActivationRegistry;
import de.mhus.vance.brain.project.ProjectLifecycleService;
import de.mhus.vance.brain.project.ProjectOwnerRequirementService;
import de.mhus.vance.shared.project.ProjectDocument;
import de.mhus.vance.shared.project.ProjectService;
import jakarta.annotation.PostConstruct;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

/**
 * Brings up the projects that have to run although nobody asked for them: those carrying
 * schedulers or hooks, and those pinned {@code PERMANENT}. Runs when the server is ready and then
 * periodically, which picks up a project that has gained such work since.
 *
 * <p>{@code vance.project.autostart.enabled=false} turns both rounds off.
 */
@Service
@RequiredArgsConstructor
@Slf4j
public class ProjectStartupReclaimer {

    private final ProjectService projectService;
    private final ProjectLifecycleService lifecycleService;
    private final ProjectActivationRegistry activationRegistry;
    private final ProjectOwnerRequirementService ownerRequirementService;

    @Value("${vance.project.autostart.enabled:true}")
    private boolean enabled = true;

    /** Nothing is loaded in a fresh process, whatever a previous one left in the store. */
    @PostConstruct
    void forgetPreviousRun() {
        long reset = projectService.resetActualStates();
        if (reset > 0) {
            log.info("Marked {} project(s) of a previous run as stopped", reset);
        }
    }

    @EventListener(ApplicationReadyEvent.class)
    @Order(Ordered.LOWEST_PRECEDENCE)
    void onReady() {
        releaseStalePins();
        startPending("boot");
    }

    @Scheduled(
            fixedDelayString = "${vance.project.autostart.interval:PT5M}",
            initialDelayString = "${vance.project.autostart.interval:PT5M}")
    void tick() {
        try {
            startPending("scheduled");
        } catch (RuntimeException e) {
            log.warn("Project autostart: scheduled round failed: {}", e.toString());
        }
    }

    /** Brings every project that needs to run and does not yet. */
    public void startPending(String reason) {
        if (!enabled) {
            return;
        }
        int started = 0;
        for (ProjectDocument project : projectService.findProjectsNeedingStart()) {
            if (ProjectService.isHomeless(project)
                    || activationRegistry.isActive(project.getTenantId(), project.getName())) {
                continue;
            }
            try {
                lifecycleService.bring(project.getTenantId(), project.getName());
                started++;
            } catch (RuntimeException e) {
                log.warn(
                        "Project autostart ({}) failed for '{}/{}': {}",
                        reason,
                        project.getTenantId(),
                        project.getName(),
                        e.toString());
            }
        }
        if (started > 0) {
            log.info("Project autostart ({}): started {} project(s)", reason, started);
        }
    }

    private void releaseStalePins() {
        try {
            int released = ownerRequirementService.releaseNoLongerQualifying();
            if (released > 0) {
                log.info("Project autostart: released {} project(s) that no longer hold waiting work", released);
            }
        } catch (RuntimeException e) {
            // Worst case we start a project that has nothing to do — wasteful, not wrong.
            log.warn("Project autostart: owner-requirement re-derivation failed: {}", e.toString());
        }
    }
}
