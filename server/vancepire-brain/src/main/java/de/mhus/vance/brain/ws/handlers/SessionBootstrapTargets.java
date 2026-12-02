package de.mhus.vance.brain.ws.handlers;

import de.mhus.vance.api.session.SessionStatus;
import de.mhus.vance.brain.ws.ConnectionContext;
import de.mhus.vance.shared.home.HomeBootstrapService;
import de.mhus.vance.shared.project.ProjectService;
import de.mhus.vance.shared.session.SessionDocument;
import de.mhus.vance.shared.session.SessionService;
import java.time.Instant;
import java.util.Comparator;
import java.util.List;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

/**
 * Which project a {@code session-bootstrap} lands in.
 *
 * <ul>
 *   <li>{@code sessionId} set — that session's project.</li>
 *   <li>{@code projectId} set — that project.</li>
 *   <li>neither — the newest resumable session of the caller
 *       ({@link #autoResumeCandidates}), else the caller's own hub
 *       ({@link #defaultProject}).</li>
 * </ul>
 */
@Component
@RequiredArgsConstructor
public class SessionBootstrapTargets {

    private final SessionService sessionService;

    /**
     * The caller's sessions a project-less bootstrap may resume, newest
     * activity first: not closed, not bound to another connection, created
     * with the caller's connection profile, and not in the homeless tenant
     * project — sessions from before user hubs got a server may still sit
     * there, and nothing can be brought up for them.
     */
    public List<SessionDocument> autoResumeCandidates(ConnectionContext ctx) {
        return sessionService.listForUser(ctx.getTenantId(), ctx.getUserId()).stream()
                .filter(s -> s.getStatus() != SessionStatus.CLOSED)
                .filter(s -> !ProjectService.isHomeless(s.getProjectId()))
                .filter(s -> s.getBoundConnectionId() == null)
                .filter(s -> profileMatches(ctx, s))
                .sorted(Comparator.comparing(
                        SessionDocument::getLastActivityAt, Comparator.nullsLast(Comparator.<Instant>reverseOrder())))
                .toList();
    }

    /**
     * Where a bootstrap without project and without a resumable session
     * creates its session: the caller's own hub {@code _user_<login>}.
     */
    public String defaultProject(ConnectionContext ctx) {
        return HomeBootstrapService.hubProjectName(ctx.getUserId());
    }

    /** Whether {@code session} was created with the connection's profile. */
    public static boolean profileMatches(ConnectionContext ctx, SessionDocument session) {
        String sessionProfile = session.getProfile();
        String ctxProfile = ctx.getProfile();
        return sessionProfile != null && sessionProfile.equals(ctxProfile);
    }
}
