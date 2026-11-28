package de.mhus.vance.aitest;

import static org.assertj.core.api.Assertions.assertThat;

import de.mhus.vance.brain.trillian.TrillianAttributeStore;
import de.mhus.vance.brain.trillian.TrillianScheduleStore;
import de.mhus.vance.brain.trillian.TrillianSessionBootstrapper;
import de.mhus.vance.shared.session.SessionDocument;
import de.mhus.vance.shared.thinkprocess.ThinkProcessDocument;
import java.util.Map;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

/**
 * End-to-end: a Trillian-Control session bootstraps the whole pair —
 * service account, its own home, the headless user-loop session living in
 * that home — and the lifecycle rules of D1 hold: the loop is fluid, the
 * control session is the life of the Trillian.
 *
 * <p>LLM-flavored: every bootstrap starts the loop engine, and the adam
 * variant generates its character through the model. Assertions are on
 * durable state, so a chatty or taciturn model cannot fail them.
 */
@Tag("llm")
class TrillianBootstrapE2ETest extends AbstractTrillianE2ETest {

    @Autowired
    private TrillianAttributeStore attributeStore;

    @Autowired
    private TrillianScheduleStore scheduleStore;

    @Test
    void voidControl_bootsWithHomePairAndAnnouncement() {
        Pair pair = bootstrap("trillian-e2e-void", "trillian-void");

        // The minted account and the home that outlives a mere archive.
        assertThat(pair.account()).startsWith("_trillian-void-");
        assertThat(userService.findByTenantAndName(TENANT, pair.account())).isPresent();
        assertThat(projectService.findByTenantAndName(TENANT, pair.home())).isPresent();

        // The loop is a headless session of the account, in the home —
        // not an appendage of the control project.
        SessionDocument loopSession =
                sessionService.findBySessionId(pair.loopSessionId()).orElseThrow();
        assertThat(loopSession.getProjectId()).isEqualTo(pair.home());
        assertThat(loopSession.getUserId()).isEqualTo(pair.account());

        ThinkProcessDocument loop = thinkProcessService.findById(pair.loopId()).orElseThrow();
        assertThat(loop.getThinkEngine()).isEqualTo("trillian-user");
        assertThat(loop.getName()).isEqualTo("trillian-user-loop");

        // The face introduced itself — first person, with the account
        // name an operator needs to widen access.
        assertThat(chatLines(pair.control().getSessionId()))
                .anyMatch(m -> String.valueOf(m.get("content")).startsWith("I am "));
        assertThat(chatLines(pair.control().getSessionId()))
                .anyMatch(m -> String.valueOf(m.get("content")).contains(pair.account()));
    }

    @Test
    void fluidLoop_isRebuiltOnDemand() {
        Pair pair = bootstrap("trillian-e2e-fluid", "trillian-void");
        sessionLifecycleService.closeWithCascade(pair.loopSessionId());

        assertThat(trillianSessionBootstrapper.ensureUserLoop(pair.controlProcess()))
                .isTrue();

        ThinkProcessDocument refreshed =
                thinkProcessService.findById(pair.controlProcess().getId()).orElseThrow();
        String newLoopSession = param(refreshed, TrillianSessionBootstrapper.PARAM_PEER_SESSION_ID);
        assertThat(newLoopSession).isNotEqualTo(pair.loopSessionId());
        assertThat(sessionService.findBySessionId(newLoopSession)).isPresent();

        // The loop is disposable, the identity is not.
        assertThat(userService.findByTenantAndName(TENANT, pair.account())).isPresent();
    }

    @Test
    void closingControl_removesAccountAndHome() {
        Pair pair = bootstrap("trillian-e2e-close", "trillian-void");
        // Something durable in the home, the way the loop would file it.
        scheduleStore.save(
                TENANT,
                pair.home(),
                new TrillianScheduleStore.Schedule(
                        "standup",
                        null,
                        java.time.Instant.now().plusSeconds(3600),
                        "1d",
                        "Ask for status.",
                        true,
                        null));

        sessionLifecycleService.closeWithCascade(pair.control().getSessionId());

        assertThat(userService.findByTenantAndName(TENANT, pair.account())).isEmpty();
        assertThat(projectService.findByTenantAndName(TENANT, pair.home())).isEmpty();
        // D1: the home goes with everything in it — a later Trillian minted
        // under the same name must not inherit its schedules or its loop.
        assertThat(findAll("documents", com.mongodb.client.model.Filters.eq("projectId", pair.home())))
                .isEmpty();
        assertThat(findAll("sessions", com.mongodb.client.model.Filters.eq("projectId", pair.home())))
                .isEmpty();
        assertThat(chatCount(pair.loopSessionId())).isZero();
    }

    @Test
    void adamCharacter_livesInTheHub() {
        Pair pair = bootstrap("trillian-e2e-adam", "trillian-adam");

        assertThat(pair.account()).startsWith("_trillian-adam-");
        // The character the model generated is filed in the home — the
        // store an adopted account keeps across control sessions.
        Map<String, Object> attributes = attributeStore.load(TENANT, pair.home(), pair.account());
        assertThat(attributes).isNotEmpty();
    }
}
