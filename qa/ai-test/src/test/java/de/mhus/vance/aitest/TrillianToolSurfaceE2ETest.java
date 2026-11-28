package de.mhus.vance.aitest;

import static org.assertj.core.api.Assertions.assertThat;

import com.mongodb.client.model.Filters;
import de.mhus.vance.api.tools.ToolSpec;
import de.mhus.vance.brain.thinkengine.ProcessEventEmitter;
import de.mhus.vance.brain.thinkengine.SteerMessage;
import de.mhus.vance.brain.thinkengine.SteerMessageCodec;
import de.mhus.vance.brain.thinkengine.ThinkEngineService;
import de.mhus.vance.shared.thinkprocess.ThinkProcessDocument;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

/**
 * The Trillian Next-Gen tools exist only if the model is offered them.
 * They are role-gated, and a role-gated tool that is not in the engine's
 * base set never becomes visible — the unit and tool-invoke E2E tests could
 * not see that, because they call the tools directly.
 *
 * <p>Two checks: the tool surface each side's context really offers, and a
 * real control turn in which the model reaches for {@code user_activity}
 * when asked what its working side is doing.
 */
@Tag("llm")
class TrillianToolSurfaceE2ETest extends AbstractTrillianE2ETest {

    @Autowired
    private ThinkEngineService thinkEngineService;

    @Autowired
    private ProcessEventEmitter eventEmitter;

    @Test
    void theNewTools_areOfferedToTheRightSide() {
        Pair pair = bootstrap("trillian-e2e-surface", "trillian-void");
        ThinkProcessDocument loop = thinkProcessService.findById(pair.loopId()).orElseThrow();
        ThinkProcessDocument control =
                thinkProcessService.findById(pair.controlProcess().getId()).orElseThrow();

        List<String> loopTools = names(loop);
        List<String> controlTools = names(control);

        assertThat(loopTools)
                .contains(
                        "schedule_add",
                        "schedule_list",
                        "schedule_update",
                        "schedule_remove",
                        "session_open",
                        "session_send",
                        "session_read",
                        "session_list",
                        "session_close");
        assertThat(controlTools).contains("user_activity");
        // Role gates still hold: the face does not get the loop's tools.
        assertThat(controlTools).doesNotContain("session_open", "schedule_add");
    }

    @Test
    void theOperatorStyle_addsTheForeignDocumentTools() {
        // P7: same Nature, different working style — pinned by the recipe.
        Pair pair = bootstrap("trillian-e2e-operator", "trillian-operator");
        ThinkProcessDocument loop = thinkProcessService.findById(pair.loopId()).orElseThrow();

        assertThat(loop.getRecipeName()).isEqualTo("trillian-user-operator");
        assertThat(names(loop)).contains("foreign_doc_read", "foreign_doc_search", "foreign_doc_copy");
    }

    @Test
    void askingWhatItIsDoing_makesTheControlCallUserActivity() throws Exception {
        Pair pair = bootstrap("trillian-e2e-activity", "trillian-void");
        ThinkProcessDocument control =
                thinkProcessService.findById(pair.controlProcess().getId()).orElseThrow();

        // Into the inbox, then a turn — steer() alone only runs a turn on
        // whatever is already queued.
        thinkProcessService.appendPending(
                control.getId(),
                SteerMessageCodec.toDocument(new SteerMessage.UserChatInput(
                        Instant.now(),
                        null,
                        USER,
                        "What is your working side doing right now? Check before you answer.")));
        eventEmitter.scheduleTurn(control.getId());

        assertThat(pollUntil(
                        Duration.ofSeconds(240),
                        () -> findOne(
                                        "tool_usage_stats",
                                        Filters.and(
                                                Filters.eq(
                                                        "projectId",
                                                        pair.control().getProjectId()),
                                                Filters.eq("toolName", "user_activity")))
                                != null))
                .as("the control should look up its working side instead of guessing")
                .isTrue();
    }

    private List<String> names(ThinkProcessDocument process) {
        return thinkEngineService.newContext(process).tools().listAll().stream()
                .map(ToolSpec::getName)
                .toList();
    }
}
