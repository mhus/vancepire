package de.mhus.vance.brain.ws.handlers;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import de.mhus.vance.api.session.SessionStatus;
import de.mhus.vance.brain.ws.ConnectionContext;
import de.mhus.vance.shared.project.ProjectService;
import de.mhus.vance.shared.session.SessionDocument;
import de.mhus.vance.shared.session.SessionService;
import java.time.Instant;
import java.util.List;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * The routing decision the server and the bootstrap handler share. Both ask
 * this class, so what it answers is where the handler runs — a candidate the
 * server routes by and the handler then cannot resume is a bootstrap on the
 * wrong server.
 */
class SessionBootstrapTargetsTest {

    private static final String TENANT = "acme";
    private static final String USER = "wile.coyote";
    private static final String PROFILE = "foot";

    private SessionService sessionService;
    private SessionBootstrapTargets targets;
    private ConnectionContext ctx;

    @BeforeEach
    void setUp() {
        sessionService = mock(SessionService.class);
        targets = new SessionBootstrapTargets(sessionService);
        ctx = new ConnectionContext(TENANT, USER, "Wile", PROFILE, "1.0", "cli", "ed-1", "10.0.0.1");
    }

    @Test
    void autoResumeCandidates_newestFirst_andOnlyResumableOnes() {
        Instant now = Instant.now();
        SessionDocument older = session("older", "p1", now.minusSeconds(120));
        SessionDocument newer = session("newer", "p2", now);
        SessionDocument closed = session("closed", "p3", now.plusSeconds(10));
        closed.setStatus(SessionStatus.CLOSED);
        SessionDocument bound = session("bound", "p4", now.plusSeconds(20));
        bound.setBoundConnectionId("other-editor");
        SessionDocument otherProfile = session("web", "p5", now.plusSeconds(30));
        otherProfile.setProfile("web");
        SessionDocument tenantProject = session("tenant", ProjectService.TENANT_PROJECT_NAME, now.plusSeconds(40));
        when(sessionService.listForUser(TENANT, USER))
                .thenReturn(List.of(older, closed, bound, otherProfile, tenantProject, newer));

        List<SessionDocument> candidates = targets.autoResumeCandidates(ctx);

        assertThat(candidates).extracting(SessionDocument::getSessionId).containsExactly("newer", "older");
    }

    private static SessionDocument session(String sessionId, String projectId, Instant lastActivity) {
        SessionDocument doc = new SessionDocument();
        doc.setSessionId(sessionId);
        doc.setTenantId(TENANT);
        doc.setUserId(USER);
        doc.setProjectId(projectId);
        doc.setProfile(PROFILE);
        doc.setStatus(SessionStatus.IDLE);
        doc.setLastActivityAt(lastActivity);
        return doc;
    }
}
