package de.mhus.vance.addon.brain.nutrimat.doppio;

import de.mhus.vance.addon.brain.nutrimat.AbstractNutrimat;
import de.mhus.vance.addon.brain.nutrimat.NutrimatInterruptedException;
import de.mhus.vance.brain.ai.EngineChatFactory;
import de.mhus.vance.brain.ai.ModelCatalog;
import de.mhus.vance.brain.context.PromptDateContextResolver;
import de.mhus.vance.brain.events.StreamingProperties;
import de.mhus.vance.brain.guard.ShootyGuardService;
import de.mhus.vance.brain.memory.MemoryCompactionService;
import de.mhus.vance.brain.memory.MemoryContextLoader;
import de.mhus.vance.brain.notification.NotificationService;
import de.mhus.vance.brain.prak.HistoryStrengthFilter;
import de.mhus.vance.brain.progress.LlmCallTracker;
import de.mhus.vance.brain.prompt.ClientTurnContextResolver;
import de.mhus.vance.brain.prompt.ScratchpadPromptContributor;
import de.mhus.vance.brain.skill.SkillPromptComposer;
import de.mhus.vance.brain.skill.SkillResolver;
import de.mhus.vance.brain.skill.SkillTriggerMatcher;
import de.mhus.vance.brain.skill.SkillTurnSupport;
import de.mhus.vance.brain.thinkengine.EnginePromptResolver;
import de.mhus.vance.brain.thinkengine.SystemPromptComposer;
import de.mhus.vance.brain.thinkengine.ThinkEngineContext;
import de.mhus.vance.brain.thinkengine.TurnContextHandlerRegistry;
import de.mhus.vance.brain.tools.runner.RunnerSurface;
import de.mhus.vance.shared.memory.MemoryService;
import de.mhus.vance.shared.session.SessionService;
import de.mhus.vance.shared.thinkprocess.ThinkProcessDocument;
import de.mhus.vance.shared.thinkprocess.ThinkProcessService;
import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.data.message.SystemMessage;
import dev.langchain4j.data.message.UserMessage;
import java.util.Map;
import lombok.extern.slf4j.Slf4j;
import org.jspecify.annotations.Nullable;
import org.springframework.stereotype.Component;
import tools.jackson.databind.ObjectMapper;

/**
 * Nature {@code doppio} — every round is followed by an explicit decision.
 * A <em>work round</em> is one model call whose tool calls are dispatched; it
 * is followed, always, by a <em>decision round</em>: a second model call that
 * must answer {@code {"done": true|false, "reason": "…", "answer": "…"}}.
 * Only {@code done=true} ends the turn. Neither a tool call nor its absence
 * says anything about completion — that is the difference to {@code salitos},
 * which asks only when the model stops calling tools.
 *
 * <p>The question is transient: it is removed again after the call, so the
 * history holds the work and, after {@code done=false}, the model's own reason
 * as the nudge. The decision round keeps the tool specs of the turn (dropping
 * them would change the cached prompt prefix); a tool call there is never
 * dispatched and counts as a format error. After
 * {@value #MAX_FORMAT_CORRECTIONS} corrections the turn ends with the latest
 * work text, or else the raw decision text.
 *
 * <p>Endless by design like {@code salitos}: no round or decision cap, the
 * interrupt comes from {@code round()}. A failed model call ends the turn as a
 * failure, and so does a decision round that stays empty.
 */
@Component
@Slf4j
public class NutrimatDoppio extends AbstractNutrimat {

    public NutrimatDoppio(
            ThinkProcessService thinkProcessService,
            ObjectMapper objectMapper,
            StreamingProperties streamingProperties,
            ModelCatalog modelCatalog,
            LlmCallTracker llmCallTracker,
            MemoryContextLoader memoryContextLoader,
            EnginePromptResolver enginePromptResolver,
            SystemPromptComposer composer,
            EngineChatFactory engineChatFactory,
            MemoryService memoryService,
            MemoryCompactionService memoryCompactionService,
            SkillResolver skillResolver,
            SkillPromptComposer skillPromptComposer,
            SkillTriggerMatcher skillTriggerMatcher,
            SessionService sessionService,
            PromptDateContextResolver promptDateContextResolver,
            ScratchpadPromptContributor scratchpadPromptContributor,
            RunnerSurface runnerSurface,
            HistoryStrengthFilter historyStrengthFilter,
            ClientTurnContextResolver clientTurnContextResolver,
            TurnContextHandlerRegistry turnContextHandlers,
            ShootyGuardService guardService,
            NotificationService notifications,
            SkillTurnSupport skillTurnSupport) {
        super(
                thinkProcessService,
                objectMapper,
                streamingProperties,
                modelCatalog,
                llmCallTracker,
                memoryContextLoader,
                enginePromptResolver,
                composer,
                engineChatFactory,
                memoryService,
                memoryCompactionService,
                skillResolver,
                skillPromptComposer,
                skillTriggerMatcher,
                sessionService,
                promptDateContextResolver,
                scratchpadPromptContributor,
                runnerSurface,
                historyStrengthFilter,
                clientTurnContextResolver,
                turnContextHandlers,
                guardService,
                notifications,
                skillTurnSupport);
    }

    /** Format corrections per decision before the turn ends without one. */
    static final int MAX_FORMAT_CORRECTIONS = 2;

    /** The loop protocol — a turn-local system instruction, never persisted. */
    static final String PROTOCOL = "LOOP PROTOCOL (doppio): after every step you are asked separately whether "
            + "the work is done. Work with tool calls as usual; neither calling a tool nor stopping ends the "
            + "turn — only your decision does.";

    /** The decision question — transient, removed after the call. */
    static final String DECISION_REQUEST = "LOOP DECISION (doppio): is the work of this turn done? Do not call "
            + "tools now. Reply with exactly one JSON object and nothing else:\n"
            + "{\"done\": true|false, \"reason\": \"<why you are done, or what is still missing>\", "
            + "\"answer\": \"<your complete answer to the user — required when done is true>\"}";

    static final String FORMAT_CORRECTION =
            "FORMAT: your last reply to this question was not the required JSON object.";

    static final String CONTINUE_PREFIX = "Continue working. You said what is still missing: ";

    @Override
    protected String natureId() {
        return "doppio";
    }

    @Override
    protected String loopType() {
        return "decision after every round — a separate JSON done/continue call, tool calls decide nothing";
    }

    @Override
    protected TurnOutcome runLoop(
            ThinkProcessDocument process, ThinkEngineContext ctx, LoopInputs in, LoopStats stats) {
        in.messages().add(SystemMessage.from(PROTOCOL));
        String workText = "";
        for (int iter = 0; ; iter++) {
            narrateRound(ctx, process, "round " + (iter + 1));
            AiMessage work;
            try {
                work = round(process, ctx, in);
            } catch (NutrimatInterruptedException e) {
                throw e;
            } catch (RuntimeException e) {
                return TurnOutcome.failed("The LLM call failed mid-loop: " + e.getMessage());
            }
            stats.iterationsConsumed = iter + 1;
            String text = work.text() == null ? "" : work.text();
            appendInterimRoundText(ctx, process, text);
            if (!text.isBlank()) {
                workText = text;
            }
            if (work.hasToolExecutionRequests()) {
                dispatchTools(process, in, work);
            } else if (!text.isBlank()) {
                in.messages().add(work);
            }

            stats.stopCandidates++;
            Decision decision = null;
            String raw = "";
            for (int attempt = 0; decision == null && attempt <= MAX_FORMAT_CORRECTIONS; attempt++) {
                AiMessage verdict;
                try {
                    verdict = askDecision(process, ctx, in, attempt > 0);
                } catch (NutrimatInterruptedException e) {
                    throw e;
                } catch (RuntimeException e) {
                    return TurnOutcome.failed("The decision call failed mid-loop: " + e.getMessage());
                }
                raw = verdict.text() == null ? "" : verdict.text();
                if (!verdict.hasToolExecutionRequests()) {
                    decision = decisionOf(raw);
                }
                if (decision == null && attempt < MAX_FORMAT_CORRECTIONS) {
                    narrate(ctx, process, "stop decision: correct — not the JSON decision");
                }
            }
            if (decision == null) {
                String fallback = workText.isBlank() ? raw : workText;
                if (fallback.isBlank()) {
                    return TurnOutcome.failed("The model returned neither a decision nor any text.");
                }
                report(process, "decision: none — format fallback");
                narrate(ctx, process, "format fallback — no decision, the latest text is the reply");
                return TurnOutcome.terminal(fallback, false);
            }
            report(process, "decision: " + (decision.done() ? "done" : "continue") + " — " + decision.reason());
            if (decision.done()) {
                narrate(ctx, process, "stop decision: done — " + decision.reason());
                return TurnOutcome.terminal(decision.answer(), false);
            }
            // The decision is intermediate working state, never the reply.
            appendInterimRoundText(ctx, process, raw);
            narrate(ctx, process, "stop decision: continue — " + decision.reason());
            in.messages().add(UserMessage.from(CONTINUE_PREFIX + decision.reason()));
        }
    }

    /** One decision call over the history plus the question, which does not stay in it. */
    private AiMessage askDecision(
            ThinkProcessDocument process, ThinkEngineContext ctx, LoopInputs in, boolean correction) {
        String question = correction ? FORMAT_CORRECTION + "\n" + DECISION_REQUEST : DECISION_REQUEST;
        in.messages().add(UserMessage.from(question));
        try {
            return round(process, ctx, in);
        } finally {
            in.messages().remove(in.messages().size() - 1);
        }
    }

    /** The model's own decision — {@code null} when the reply is not the protocol object. */
    record Decision(boolean done, String reason, String answer) {}

    @Nullable
    Decision decisionOf(String text) {
        Map<String, Object> json = jsonObjectOf(text);
        if (json == null || !(json.get("done") instanceof Boolean done)) return null;
        String reason = json.get("reason") instanceof String r && !r.isBlank() ? r.strip() : "(no reason given)";
        String answer = json.get("answer") instanceof String a ? a.strip() : "";
        if (done && answer.isEmpty()) return null; // done without an answer is a format error
        return new Decision(done, reason, answer);
    }
}
