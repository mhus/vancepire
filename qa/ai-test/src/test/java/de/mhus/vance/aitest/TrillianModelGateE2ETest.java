package de.mhus.vance.aitest;

import static org.assertj.core.api.Assertions.assertThat;

import de.mhus.vance.brain.thinkengine.SteerMessage;
import de.mhus.vance.brain.trillian.TrillianModelGate;
import de.mhus.vance.brain.trillian.TrillianSessionBootstrapper;
import de.mhus.vance.shared.project.ProjectDocument;
import de.mhus.vance.shared.session.SessionDocument;
import de.mhus.vance.shared.settings.SettingService;
import de.mhus.vance.shared.thinkprocess.ThinkProcessDocument;
import java.time.Duration;
import java.time.Instant;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

/**
 * End-to-end for the D8 cost gate: an unapproved loop model must cost the
 * operator the loop and nothing else. The control session — the face —
 * stays alive and is told why; fixing the setting heals the pair on the
 * next turn.
 */
@Tag("llm")
class TrillianModelGateE2ETest extends AbstractTrillianE2ETest {

    @Autowired
    private SettingService settingService;

    @Autowired
    private de.mhus.vance.brain.thinkengine.ProcessEventEmitter eventEmitter;

    @Test
    void deniedLoopModel_keepsTheControlAliveAndSaysWhy() throws Exception {
        // Set at the project the Trillian is started in — D8's project
        // layer (user hub -> project -> tenant).
        ProjectDocument project = projectService.create(TENANT, "trillian-e2e-gate", null, null, null);
        settingService.setStringValue(
                TENANT,
                SettingService.SCOPE_PROJECT,
                project.getName(),
                TrillianModelGate.ALLOWED_MODELS_KEY,
                "oai:definitely-not-this-model");

        SessionDocument control =
                sessionService.create(TENANT, USER, project.getName(), "Gate", "default", "e2e", "e2e-gate");
        // The bootstrap completes — only the loop is withheld.
        ThinkProcessDocument controlProcess = sessionChatBootstrapper
                .ensureChatProcess(control, null, "trillian-void")
                .orElseThrow();
        controlProcess = thinkProcessService.findById(controlProcess.getId()).orElseThrow();

        assertThat(param(controlProcess, TrillianSessionBootstrapper.PARAM_PEER_SESSION_ID))
                .isNull();
        // A refusal mints nothing: no account recorded, none created.
        assertThat(param(controlProcess, TrillianSessionBootstrapper.PARAM_TRILLIAN_USER_NAME))
                .isNull();
        long trillianAccountsBefore = trillianAccounts();
        assertThat(chatLines(control.getSessionId()))
                .anyMatch(m -> String.valueOf(m.get("content")).contains(TrillianModelGate.ALLOWED_MODELS_KEY));

        // A second look does not nag: the refusal is announced once.
        assertThat(trillianSessionBootstrapper.ensureUserLoop(controlProcess)).isFalse();
        assertThat(chatLines(control.getSessionId()))
                .filteredOn(m -> String.valueOf(m.get("content")).contains("switched off"))
                .hasSize(1);

        // The face stays alive: a control turn still gets an answer.
        long before = chatCount(control.getSessionId());
        thinkProcessService.appendPending(
                controlProcess.getId(),
                de.mhus.vance.brain.thinkengine.SteerMessageCodec.toDocument(
                        new SteerMessage.UserChatInput(Instant.now(), null, USER, "Say hi in three words or fewer.")));
        eventEmitter.scheduleTurn(controlProcess.getId());
        assertThat(pollUntil(Duration.ofSeconds(180), () -> chatCount(control.getSessionId()) > before))
                .as("the control chat must keep answering while the loop is suppressed")
                .isTrue();

        // Every refused turn used to mint another account with project-ADMIN.
        assertThat(trillianAccounts())
                .as("refused loop attempts must not mint service accounts")
                .isEqualTo(trillianAccountsBefore);

        // Fixing the setting heals the pair on the next attempt.
        settingService.setStringValue(
                TENANT, SettingService.SCOPE_PROJECT, project.getName(), TrillianModelGate.ALLOWED_MODELS_KEY, "*");
        assertThat(trillianSessionBootstrapper.ensureUserLoop(controlProcess)).isTrue();
        ThinkProcessDocument refreshed =
                thinkProcessService.findById(controlProcess.getId()).orElseThrow();
        assertThat(param(refreshed, TrillianSessionBootstrapper.PARAM_PEER_SESSION_ID))
                .isNotNull();
    }

    private long trillianAccounts() {
        return mongo.getCollection("users")
                .countDocuments(com.mongodb.client.model.Filters.regex("name", "^_trillian-"));
    }
}
