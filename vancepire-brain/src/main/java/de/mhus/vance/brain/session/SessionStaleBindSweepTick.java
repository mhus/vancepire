package de.mhus.vance.brain.session;

import de.mhus.vance.shared.session.SessionService;
import java.time.Instant;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/**
 * Periodic sweep that releases {@code boundConnectionId} on sessions whose last heartbeat is older
 * than {@link SessionService#bindStaleAfter()}.
 *
 * <p>The sweep is index-supported ({@code bound_activity_idx}, partial filter on
 * {@code boundConnectionId}) and runs as a server-side {@code updateMulti} — no documents are
 * loaded into the JVM, so the cost is independent of the total session count.
 *
 * <p>Without this sweep, sessions of projects that are never brought up ({@code _tenant}, archived
 * projects) keep their stale {@code boundConnectionId} forever — the project-bring path cleans
 * those only when a project is actually started.
 */
@Component
@RequiredArgsConstructor
@Slf4j
public class SessionStaleBindSweepTick {

    private final SessionService sessionService;

    @Scheduled(
            fixedDelayString = "${vance.session.stale-bind-sweep.interval:PT60S}",
            initialDelayString = "${vance.session.stale-bind-sweep.initial-delay:PT2M}")
    public void tick() {
        try {
            sweep(Instant.now());
        } catch (RuntimeException e) {
            log.warn("SessionStaleBindSweepTick: sweep failed: {}", e.toString());
        }
    }

    /**
     * Pure sweep — extracted so tests can drive it deterministically.
     * Returns the number of sessions that were unbound.
     */
    long sweep(Instant now) {
        Instant cutoff = now.minus(sessionService.bindStaleAfter());
        return sessionService.unbindStaleConnections(cutoff);
    }
}
