package de.mhus.vance.aitest;

import static org.assertj.core.api.Assertions.assertThat;

import de.mhus.vance.api.session.SessionStatus;
import de.mhus.vance.api.session.SuspendCause;
import de.mhus.vance.api.thinkprocess.ThinkProcessStatus;
import de.mhus.vance.brain.VanceBrainApplication;
import de.mhus.vance.brain.session.SessionLifecycleService;
import de.mhus.vance.shared.session.SessionDocument;
import de.mhus.vance.shared.session.SessionService;
import de.mhus.vance.shared.thinkprocess.ThinkProcessDocument;
import de.mhus.vance.shared.thinkprocess.ThinkProcessService;
import java.util.List;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

/**
 * Deterministic (no-LLM) probe for the suspend-cascade invariant:
 * <em>a suspended session drags all its non-terminal think-processes into
 * SUSPENDED</em> (CLAUDE.md / {@code specification/public/architektur-scopes-clients.md}:
 * "Session suspended ⇒ alle ihre Think-Processes suspended. Pauschal.").
 *
 * <p>A running process outside a SUSPENDED session would be a correctness +
 * cost leak, so this is worth pinning end-to-end. {@code SessionLifecycleServiceTest}
 * verifies the interactions on Mockito mocks; this is the first test to assert
 * the real Mongo status flips through the Spring-wired {@code SessionLifecycleService}.
 *
 * <p>Think-processes are created directly via {@link ThinkProcessService#create}
 * (persists {@code INIT}, no engine turn) so no LLM is involved.
 */
@SpringBootTest(
        classes = VanceBrainApplication.class,
        webEnvironment = SpringBootTest.WebEnvironment.DEFINED_PORT)
@ActiveProfiles("aitest")
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@Tag("it")
class SuspendCascadeE2ETest {

    private static final String TENANT = "acme";
    private static final String PROJECT = "instant-hole-suspend";
    private static final String USER = "wile.coyote";

    @Autowired private SessionLifecycleService sessionLifecycleService;
    @Autowired private SessionService sessionService;
    @Autowired private ThinkProcessService thinkProcessService;
    @Autowired private de.mhus.vance.shared.project.ProjectService projectService;

    @DynamicPropertySource
    static void mongoProperties(DynamicPropertyRegistry registry) {
        AbstractAiTest.wipeAiTestArtifacts();
        MongoFixture.start();
        registry.add("spring.mongodb.uri", MongoFixture::uri);
        registry.add("spring.mongodb.database", () -> MongoFixture.DATABASE);
    }

    @BeforeAll
    void setUp() {
        if (projectService.findByTenantAndName(TENANT, PROJECT).isEmpty()) {
            projectService.create(TENANT, PROJECT, "suspend-cascade probe", null, null);
        }
    }

    private String freshSessionWithProcesses(String suffix, int count) {
        SessionDocument session = sessionService.create(
                TENANT, USER, PROJECT, /*displayName*/ null,
                /*profile*/ "default", /*clientVersion*/ "0.1.0", /*clientName*/ "aitest-" + suffix);
        String sessionId = session.getSessionId();
        for (int i = 1; i <= count; i++) {
            thinkProcessService.create(
                    TENANT, PROJECT, sessionId, "w" + i + "-" + suffix,
                    /*thinkEngine*/ "arthur", /*version*/ null, /*title*/ null, /*goal*/ null);
        }
        return sessionId;
    }

    @Test
    void suspendCascade_flipsAllNonTerminalProcesses_andSession_toSuspended() {
        String sessionId = freshSessionWithProcesses("basic", 3);

        List<ThinkProcessDocument> before = thinkProcessService.findBySession(TENANT, sessionId);
        assertThat(before).hasSize(3);
        assertThat(before).allSatisfy(p ->
                assertThat(p.getStatus()).isEqualTo(ThinkProcessStatus.INIT));

        sessionLifecycleService.suspendCascade(sessionId, SuspendCause.FORCED);

        assertThat(thinkProcessService.findBySession(TENANT, sessionId))
                .as("every non-terminal think-process must be SUSPENDED after the cascade")
                .allSatisfy(p ->
                        assertThat(p.getStatus()).isEqualTo(ThinkProcessStatus.SUSPENDED));

        assertThat(sessionService.findBySessionId(sessionId).orElseThrow().getStatus())
                .as("the session itself must end SUSPENDED (flipped last)")
                .isEqualTo(SessionStatus.SUSPENDED);
    }

    @Test
    void suspendCascade_onAlreadySuspendedSession_isNoop() {
        String sessionId = freshSessionWithProcesses("idem", 1);
        sessionLifecycleService.suspendCascade(sessionId, SuspendCause.FORCED);

        // Second cascade must not throw and must leave everything SUSPENDED.
        sessionLifecycleService.suspendCascade(sessionId, SuspendCause.FORCED);

        assertThat(sessionService.findBySessionId(sessionId).orElseThrow().getStatus())
                .isEqualTo(SessionStatus.SUSPENDED);
        assertThat(thinkProcessService.findBySession(TENANT, sessionId))
                .allSatisfy(p ->
                        assertThat(p.getStatus()).isEqualTo(ThinkProcessStatus.SUSPENDED));
    }
}
