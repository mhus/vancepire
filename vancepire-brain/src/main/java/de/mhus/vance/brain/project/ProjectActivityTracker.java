package de.mhus.vance.brain.project;

import java.time.Instant;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Component;

/**
 * When this server last did something for a project that no session records: it
 * was brought up, a scheduler ran, a hook ran.
 *
 * <p>In memory on purpose. The only reader is the idle unload of <em>this</em>
 * server, deciding about projects <em>this</em> server holds; after a restart nothing
 * is held, so there is nothing to remember. The first time the sweeper sees a
 * project without an entry it starts the clock rather than guessing, so a
 * project can never be unloaded for activity the tracker simply missed.
 *
 * <p>What does not pass through here is covered by the sweeper's own checks:
 * session activity ({@code SessionDocument.lastActivityAt}, touched on every
 * inbound frame), connected clients, running or waiting processes and running
 * exec jobs.
 */
@Component
public class ProjectActivityTracker {

    private final ConcurrentHashMap<String, Instant> lastTouch = new ConcurrentHashMap<>();

    public void touch(String tenantId, String projectName) {
        touch(tenantId, projectName, Instant.now());
    }

    void touch(String tenantId, String projectName, Instant at) {
        lastTouch.put(ProjectActivationRegistry.key(tenantId, projectName), at);
    }

    public Optional<Instant> lastTouch(String tenantId, String projectName) {
        return Optional.ofNullable(lastTouch.get(ProjectActivationRegistry.key(tenantId, projectName)));
    }

    /** A project brought up here has just been used by whoever brought it. */
    @EventListener
    void onEnginesStart(ProjectEnginesStartRequested event) {
        touch(event.tenantId(), event.projectName());
    }

    @EventListener
    void onEnginesStop(ProjectEnginesStopRequested event) {
        lastTouch.remove(ProjectActivationRegistry.key(event.tenantId(), event.projectName()));
    }
}
