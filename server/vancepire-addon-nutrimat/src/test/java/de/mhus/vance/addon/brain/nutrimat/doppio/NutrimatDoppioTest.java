package de.mhus.vance.addon.brain.nutrimat.doppio;

import static de.mhus.vance.addon.brain.nutrimat.NutrimatLoopHarness.text;
import static de.mhus.vance.addon.brain.nutrimat.NutrimatLoopHarness.toolCall;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import de.mhus.vance.addon.brain.nutrimat.AbstractNutrimat.LoopInputs;
import de.mhus.vance.addon.brain.nutrimat.AbstractNutrimat.LoopStats;
import de.mhus.vance.addon.brain.nutrimat.AbstractNutrimat.TurnOutcome;
import de.mhus.vance.addon.brain.nutrimat.NutrimatLoopHarness;
import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.data.message.ChatMessage;
import dev.langchain4j.data.message.UserMessage;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * doppio's own loop: every work round is followed by a separate decision call,
 * and only {@code done=true} ends the turn.
 */
class NutrimatDoppioTest {

    private final NutrimatLoopHarness h = new NutrimatLoopHarness();

    // Positional args on purpose — a constructor change must break compile.
    private final NutrimatDoppio engine = new NutrimatDoppio(
            h.thinkProcessService,
            h.objectMapper,
            h.streamingProperties,
            null,
            h.llmCallTracker,
            null,
            null,
            null,
            null,
            null,
            null,
            null,
            null,
            null,
            null,
            null,
            null,
            null,
            null,
            null,
            h.turnContextHandlers,
            null,
            h.notifications,
            null);

    private static AiMessage decision(boolean done, String reason, String answer) {
        return text("{\"done\": " + done + ", \"reason\": \"" + reason + "\", \"answer\": \"" + answer + "\"}");
    }

    private TurnOutcome run() {
        return engine.runLoop(h.process, h.ctx, h.inputs(), new LoopStats());
    }

    private static boolean isQuestion(ChatMessage m) {
        return m instanceof UserMessage u && u.singleText().contains(NutrimatDoppio.DECISION_REQUEST);
    }

    /** The messages of every model call, as they were when the call was made. */
    private List<List<ChatMessage>> captureRequests() {
        List<List<ChatMessage>> requests = new ArrayList<>();
        when(h.turnContextHandlers.apply(any(), any(), any())).thenAnswer(inv -> {
            List<ChatMessage> messages = inv.getArgument(0);
            requests.add(List.copyOf(messages));
            return messages;
        });
        return requests;
    }

    @Test
    void aReplyWithoutToolCalls_doesNotEndTheTurn_theDecisionDoes() {
        h.script(text("draft"), decision(true, "complete", "the answer"));

        TurnOutcome out = run();

        assertThat(h.calls()).isEqualTo(2);
        assertThat(out.finalText()).isEqualTo("the answer");
        assertThat(out.awaitingUserInput()).isFalse();
    }

    @Test
    void aToolRound_isFollowedByADecisionToo_whichCanEndTheTurn() {
        h.script(toolCall("{\"n\":1}", ""), decision(true, "the tool said it all", "42"));
        LoopStats stats = new LoopStats();

        TurnOutcome out = engine.runLoop(h.process, h.ctx, h.inputs(), stats);

        assertThat(out.finalText()).isEqualTo("42");
        assertThat(h.calls()).isEqualTo(2);
        assertThat(stats.iterationsConsumed).isEqualTo(1);
        assertThat(stats.stopCandidates).isEqualTo(1);
    }

    @Test
    void notDone_nudgesWithTheReason_andTheQuestionDoesNotStayInTheHistory() {
        List<List<ChatMessage>> requests = captureRequests();
        h.script(
                toolCall("{\"n\":1}", ""),
                decision(false, "the brain module is missing", ""),
                text("found it"),
                decision(true, "complete now", "api, shared, brain"));
        LoopInputs in = h.inputs();

        TurnOutcome out = engine.runLoop(h.process, h.ctx, in, new LoopStats());

        assertThat(out.finalText()).isEqualTo("api, shared, brain");
        assertThat(requests).hasSize(4);
        assertThat(isQuestion(requests.get(1).getLast())).isTrue();
        assertThat(requests.get(2)).noneMatch(NutrimatDoppioTest::isQuestion);
        assertThat(requests.get(2).getLast())
                .isEqualTo(UserMessage.from(NutrimatDoppio.CONTINUE_PREFIX + "the brain module is missing"));
        assertThat(in.messages()).noneMatch(NutrimatDoppioTest::isQuestion);
    }

    @Test
    void endlessByDesign_noDecisionCap() {
        AiMessage[] script = new AiMessage[42];
        for (int i = 0; i < 40; i += 2) {
            script[i] = text("step " + i);
            script[i + 1] = decision(false, "not yet", "");
        }
        script[40] = text("last step");
        script[41] = decision(true, "finally", "the answer");
        h.script(script);

        assertThat(run().finalText()).isEqualTo("the answer");
        assertThat(h.calls()).isEqualTo(42);
    }

    @Test
    void toolCallInTheDecisionRound_isNotDispatched_andIsCorrected() {
        h.script(text("draft"), toolCall("{\"n\":1}", ""), decision(true, "ok", "the answer"));

        assertThat(run().finalText()).isEqualTo("the answer");
        assertThat(h.calls()).isEqualTo(3);
        verify(h.tools, never()).invoke(anyString(), any());
    }

    @Test
    void noProtocol_endsWithTheLatestWorkText() {
        h.script(text("the work result"), text("prose"));

        TurnOutcome out = run();

        assertThat(h.calls()).isEqualTo(NutrimatDoppio.MAX_FORMAT_CORRECTIONS + 2);
        assertThat(out.finalText()).isEqualTo("the work result");
    }

    @Test
    void doneWithoutAnAnswer_isAFormatError() {
        h.script(text("draft"), decision(true, "done", ""), decision(true, "done", "here it is"));

        assertThat(run().finalText()).isEqualTo("here it is");
        assertThat(h.calls()).isEqualTo(3);
    }

    @Test
    void emptyWorkAndEmptyDecisions_areAFailure() {
        h.script(text(""));

        TurnOutcome out = run();

        assertThat(out.recovered()).isTrue();
        assertThat(out.finalText()).contains("neither a decision nor any text");
    }

    @Test
    void failedDecisionCall_isAFailure() {
        h.script(toolCall("{\"n\":1}", "")).failAt(2, new IllegalStateException("boom"));

        TurnOutcome out = run();

        assertThat(out.recovered()).isTrue();
        assertThat(out.finalText()).contains("decision call failed");
        verify(h.tools, times(1)).invoke(anyString(), any());
    }
}
