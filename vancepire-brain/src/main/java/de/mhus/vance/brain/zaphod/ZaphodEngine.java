package de.mhus.vance.brain.zaphod;

import de.mhus.vance.api.chat.ChatRole;
import de.mhus.vance.api.thinkprocess.CloseReason;
import de.mhus.vance.api.thinkprocess.ProcessEventType;
import de.mhus.vance.api.thinkprocess.ThinkProcessStatus;
import de.mhus.vance.api.thinkprocess.TodoItem;
import de.mhus.vance.api.thinkprocess.TodoStatus;
import de.mhus.vance.api.zaphod.HeadStatus;
import de.mhus.vance.api.zaphod.ZaphodHead;
import de.mhus.vance.api.zaphod.ZaphodMode;
import de.mhus.vance.api.zaphod.ZaphodPattern;
import de.mhus.vance.api.zaphod.ZaphodState;
import de.mhus.vance.api.zaphod.ZaphodStatus;
import de.mhus.vance.brain.ai.AiChat;
import de.mhus.vance.brain.ai.AiChatConfig;
import de.mhus.vance.brain.recipe.AppliedRecipe;
import de.mhus.vance.brain.recipe.RecipeResolver;
import de.mhus.vance.brain.scheduling.LaneScheduler;
import de.mhus.vance.brain.thinkengine.ParentReport;
import de.mhus.vance.brain.thinkengine.ProcessEventEmitter;
import de.mhus.vance.brain.thinkengine.SteerMessage;
import de.mhus.vance.brain.thinkengine.ThinkEngine;
import de.mhus.vance.brain.thinkengine.ThinkEngineContext;
import de.mhus.vance.brain.thinkengine.ThinkEngineService;
import de.mhus.vance.shared.chat.ChatMessageDocument;
import de.mhus.vance.shared.chat.ChatMessageService;
import de.mhus.vance.shared.thinkprocess.ThinkProcessDocument;
import de.mhus.vance.shared.thinkprocess.ThinkProcessService;
import dev.langchain4j.data.message.ChatMessage;
import dev.langchain4j.data.message.SystemMessage;
import dev.langchain4j.data.message.UserMessage;
import dev.langchain4j.model.chat.request.ChatRequest;
import dev.langchain4j.model.chat.response.ChatResponse;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ExecutionException;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.jspecify.annotations.Nullable;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Component;
import tools.jackson.databind.ObjectMapper;

/**
 * Zaphod — the multi-head engine. Spawns N heads (one Ford-style
 * sub-process each), drives them sequentially against the same
 * goal, then runs a direct synthesizer LLM-call to produce one
 * combined answer.
 *
 * <p>State persists on
 * {@code ThinkProcessDocument.engineParams.zaphodState}, brain-restart
 * resumes pick up the next pending head without losing already
 * captured replies. Each {@code runTurn} performs <em>one</em>
 * action (drive next head, or run synthesis), then yields and
 * schedules the next turn — same lane-discipline as Vogon and Marvin.
 *
 * <p>See {@code specification/public/zaphod-engine.md} for the full design.
 */
@Component
@RequiredArgsConstructor
@Slf4j
public class ZaphodEngine implements ThinkEngine {

    public static final String NAME = "zaphod";
    public static final String VERSION = "0.1.0";

    /** Set on {@code engineParams[STATE_KEY]} as the persisted
     *  {@link ZaphodState} for this process. */
    public static final String STATE_KEY = "zaphodState";

    /** {@code engineParams[PATTERN_KEY]} — pattern name string. */
    public static final String PATTERN_KEY = "pattern";

    /** {@code engineParams[HEADS_KEY]} — heads spec list. */
    public static final String HEADS_KEY = "heads";

    /** {@code engineParams[SYNTHESIS_PROMPT_KEY]} — optional. */
    public static final String SYNTHESIS_PROMPT_KEY = "synthesisPrompt";

    /** Engine-default synthesis system prompt — last-resort Java
     *  fallback. Primary source is the document cascade
     *  ({@code prompts/zaphod-synthesis.md}); recipes can override the
     *  cascade path via {@code promptDocument}. The user-message prefix
     *  remains a separate concern (recipe param {@code synthesisPrompt}).
     *
     *  <p>HARD OUTPUT CONTRACT: structured JSON object. The engine
     *  parses {@code synthesisMarkdown} and persists it under
     *  {@code _zaphod-drafts/<processId>/synthesis.md} — the LLM
     *  does NOT call any {@code doc_*} or {@code tool_*} pseudo-
     *  functions, those would be hallucinated and silently fail.
     *  Worker generates content, engine writes the file (see
     *  {@code instructions/general/engines.md} §"Tool usage"). */
    private static final String SYNTHESIS_SYSTEM_PROMPT = """
            You are the synthesizer of a Zaphod council. Consolidate
            the advisors' views into a single recommendation.

            HARD OUTPUT CONTRACT:
            - Return EXACTLY one JSON object, no Markdown wrapper,
              no text before or after it.
            - NO pseudo tool calls like `doc_write(...)`.
              You have NO tools — the engine persists the
              document deterministically from `synthesisMarkdown`.

            Schema (all fields required):
                {
                  "title":             "<5-10 words, in the question's language, no period at the end>",
                  "summary":           "<1-2 sentence summary — what the council recommends>",
                  "synthesisMarkdown": "<complete synthesis as Markdown>"
                }

            Typically structure `synthesisMarkdown` like this:
            1. Shared consensus — where does everyone agree?
            2. Differences — where do the views contradict each other,
               which arguments are put forward?
            3. Recommendation — concrete conclusion with reasoning.
            Cite concrete points from the heads (by name),
            do not paraphrase generically.

            `summary` is what the requester sees in the chat
            — so keep it short, concrete, action-oriented.
            `synthesisMarkdown` is the detailed form that is stored
            as a document.

            Language: write in the language of the original
            question. For a German question → German synthesis.
            """;

    /** Engine-internal draft namespace — analog zu Vogon's
     *  {@code _vogon-drafts/}. The engine persists one
     *  {@code <head-name>.md} per council head right after the
     *  head's reply is captured, plus a {@code synthesis.md} after
     *  the synthesizer turn. Per-process subdirectory, overwritten
     *  on re-run of the same Zaphod process. The drafts are the
     *  audit / "let me re-read what X said" surface — the
     *  user-visible synthesis lives in the chat (ASSISTANT
     *  reply) and additionally in the synthesis.md draft. */
    public static final String DRAFTS_PREFIX = "_zaphod-drafts/";

    /** Max structured-output retries when the synthesizer LLM
     *  emits invalid JSON. Same budget Slart uses for FRAMING /
     *  PROPOSING re-prompts. */
    private static final int MAX_SYNTHESIS_CORRECTIONS = 2;

    /** Cascade path for the Zaphod synthesis prompt. Loaded via
     *  {@link de.mhus.vance.brain.thinkengine.EnginePromptResolver}. */
    private static final String SYNTHESIS_PROMPT_PATH = "_vance/prompts/zaphod-synthesis.md";

    /** Soft cap on the number of heads in a single Zaphod process.
     *  Public so the Slartibartfast-side {@code ZaphodHeadsParser}
     *  can stay in sync with the engine's own start-up validation. */
    public static final int MAX_HEADS = 10;

    /** Default for {@code params.maxRounds} when a {@code debate}
     *  recipe omits it. */
    public static final int DEFAULT_MAX_ROUNDS = 3;

    /** Hard cap on {@code params.maxRounds} for {@code debate}. Higher
     *  values are rejected at start (mirror constraint in
     *  {@link ZaphodHeadsParser}). */
    public static final int MAX_ROUNDS_HARD_CAP = 10;

    /** Minimum head count for {@code debate}. A single-head debate
     *  has nothing to react against. */
    public static final int MIN_DEBATE_HEADS = 2;

    /** Internal LightLlm recipe used by the between-round consensus
     *  check. Marked {@code internal: true} so the standard recipe
     *  selector skips it — only the engine code path consumes it. */
    public static final String CONSENSUS_RECIPE = "zaphod-consensus";

    /** {@code engineParams[MAX_ROUNDS_KEY]} — optional integer for
     *  {@code debate}. Ignored for {@code council}. */
    public static final String MAX_ROUNDS_KEY = "maxRounds";

    private final ThinkProcessService thinkProcessService;
    private final ChatMessageService chatMessageService;
    private final RecipeResolver recipeResolver;
    private final de.mhus.vance.brain.progress.LlmCallTracker llmCallTracker;
    private final de.mhus.vance.brain.progress.ProgressEmitter progressEmitter;
    private final de.mhus.vance.brain.thinkengine.EnginePromptResolver enginePromptResolver;
    private final de.mhus.vance.brain.thinkengine.SystemPromptComposer composer;
    private final de.mhus.vance.brain.ai.EngineChatFactory engineChatFactory;
    private final ProcessEventEmitter eventEmitter;
    private final LaneScheduler laneScheduler;
    private final ObjectMapper objectMapper;
    /** Writes head replies and the synthesizer's structured-output
     *  markdown body to project documents under
     *  {@code _zaphod-drafts/<processId>/}. The engine — not the
     *  LLM — performs the persistence so the artefacts are
     *  guaranteed to land. */
    private final de.mhus.vance.shared.document.DocumentService documentService;

    private final ObjectProvider<ThinkEngineService> thinkEngineServiceProvider;
    /** Used by the between-round consensus check for {@code debate}
     *  — single-shot LLM call against the {@link #CONSENSUS_RECIPE}
     *  config profile, no sub-process spawned. */
    private final de.mhus.vance.brain.ai.light.LightLlmService lightLlmService;
    /** Resolves {@code chat.language} + {@code content.language} from
     *  the cascade and renders them as a "## Languages" block to
     *  append to the synthesizer's system prompt — Arthur/Eddie pick
     *  these up via MemoryContextLoader, but Zaphod's synthesizer
     *  runs inline and would otherwise miss them. */
    private final de.mhus.vance.brain.context.LanguageContextResolver languageContextResolver;
    /** Emits the per-turn {@code todos-updated} frames for the
     *  session-mode turn-progress list — same single emit-path
     *  Arthur/Eddie/Frankie use (Frankie's todo tools are the
     *  precedent for using the checklist without plan-mode). */
    private final de.mhus.vance.brain.arthur.PlanModeEventEmitter planModeEventEmitter;

    /** {@code engineParams[SESSION_MODE_KEY]} — boolean recipe param
     *  {@code sessionMode: true} switches the process to reactive
     *  session-chat semantics (see {@code planning/archive/zaphod-session-mode.md}). */
    public static final String SESSION_MODE_KEY = "sessionMode";

    /** TodoItem id prefix for the per-head items of the session-mode
     *  turn-progress list. */
    private static final String TODO_ID_HEAD_PREFIX = "zaphod-head-";

    /** TodoItem id of the per-turn conclusion item. */
    private static final String TODO_ID_CONCLUSION = "zaphod-conclusion";

    /** Session-mode greeting, appended once at start — analog
     *  {@code ArthurEngine.GREETING}. Head names are appended
     *  dynamically so the user sees who is on the council. */
    private static final String SESSION_GREETING_PREFIX =
            "Hi! I'm your council chat — every message you send is evaluated by my heads (";

    private static final String SESSION_GREETING_SUFFIX =
            ") and answered with their synthesis. What would you like to discuss?";

    // ──────────────────── Metadata ────────────────────

    @Override
    public String name() {
        return NAME;
    }

    @Override
    public String title() {
        return "Zaphod (Multi-Head Council)";
    }

    @Override
    public String description() {
        return "Multi-head engine. Spawns N heads (each its own Ford sub-process "
                + "with a distinct persona), drives them against the same goal, "
                + "then synthesizes one combined answer.";
    }

    @Override
    public String version() {
        return VERSION;
    }

    @Override
    public Set<String> allowedTools() {
        // Zaphod itself uses no tools — heads have their own pools
        // via their recipes.
        return Set.of();
    }

    @Override
    public boolean asyncSteer() {
        return true;
    }

    // ──────────────────── Lifecycle ────────────────────

    @Override
    public void start(ThinkProcessDocument process, ThinkEngineContext ctx) {
        ZaphodState state = buildInitialState(process);
        boolean session = sessionMode(process);
        if (session && state.getPattern() != ZaphodPattern.COUNCIL) {
            throw new IllegalStateException(
                    "Zaphod sessionMode requires pattern COUNCIL in v1 — id='" + process.getId() + "'");
        }
        state.setMode(session ? ZaphodMode.SESSION : ZaphodMode.BATCH);
        persistState(process, state);
        log.info(
                "Zaphod.start tenant='{}' session='{}' id='{}' pattern={} heads={} mode={}",
                process.getTenantId(),
                process.getSessionId(),
                process.getId(),
                state.getPattern(),
                state.getHeads().size(),
                session ? "SESSION" : "BATCH");
        thinkProcessService.updateStatus(process.getId(), ThinkProcessStatus.IDLE);
        if (session) {
            // Session chat: greet once, then WAIT for user input — no
            // scheduleTurn. The turn boundary (runTurn) drains the
            // inbox when the first user message wakes the lane; a
            // session process carries no goal and must not drive
            // heads against an empty task.
            chatMessageService.append(ChatMessageDocument.builder()
                    .tenantId(process.getTenantId())
                    .sessionId(process.getSessionId())
                    .thinkProcessId(process.getId())
                    .role(ChatRole.ASSISTANT)
                    .content(sessionGreeting(state))
                    .build());
            return;
        }
        eventEmitter.scheduleTurn(process.getId());
    }

    @Override
    public void resume(ThinkProcessDocument process, ThinkEngineContext ctx) {
        log.debug("Zaphod.resume id='{}'", process.getId());
        thinkProcessService.updateStatus(process.getId(), ThinkProcessStatus.IDLE);
        eventEmitter.scheduleTurn(process.getId());
    }

    @Override
    public void suspend(ThinkProcessDocument process, ThinkEngineContext ctx) {
        thinkProcessService.updateStatus(process.getId(), ThinkProcessStatus.SUSPENDED);
    }

    @Override
    public void steer(ThinkProcessDocument process, ThinkEngineContext ctx, SteerMessage message) {
        // Async — orchestrators just queue and we wake on the next
        // scheduled turn. Steering content is informational; v1 has
        // no live-edit path.
        eventEmitter.scheduleTurn(process.getId());
    }

    @Override
    public void stop(ThinkProcessDocument process, ThinkEngineContext ctx) {
        log.info("Zaphod.stop id='{}'", process.getId());
        ZaphodState state = loadState(process);
        if (state.getMode() == ZaphodMode.SESSION) {
            // Session-close cascade: the long-lived heads die with
            // their parent. Batch keeps its historical behaviour —
            // heads are stopped by the runTurn paths.
            stopAllHeads(state, process);
            clearTurnTodos(process);
        }
        thinkProcessService.closeProcess(process.getId(), CloseReason.STOPPED);
    }

    // ──────────────────── runTurn ────────────────────
    // ──────────────────── Session mode ────────────────────

    /** True while a session-mode turn is in flight (heads being
     *  driven, consensus check, or synthesis). At the turn boundary
     *  (fresh process, or last turn DONE/FAILED) the inbox is drained
     *  and folded instead — see {@link #runSessionTurnBoundary}. */
    private static boolean isMidTurn(ZaphodState state) {
        return state.getStatus() == ZaphodStatus.RUNNING
                || state.getStatus() == ZaphodStatus.CHECKING_CONSENSUS
                || state.getStatus() == ZaphodStatus.SYNTHESIZING;
    }

    /** Parses a boolean recipe flag from {@code engineParams} —
     *  tolerant towards YAML booleans and string serialisations. */
    private static boolean engineFlag(ThinkProcessDocument process, String key) {
        Map<String, Object> p = process.getEngineParams();
        if (p == null) return false;
        Object raw = p.get(key);
        if (raw instanceof Boolean b) return b;
        return raw instanceof String s && Boolean.parseBoolean(s.trim());
    }

    private static boolean sessionMode(ThinkProcessDocument process) {
        return engineFlag(process, SESSION_MODE_KEY);
    }

    /** Greeting with the concrete head names, so the user sees who is
     *  on the council before the first turn. */
    private static String sessionGreeting(ZaphodState state) {
        StringBuilder names = new StringBuilder();
        for (ZaphodHead head : state.getHeads()) {
            if (names.length() > 0) names.append(", ");
            names.append(head.getName());
        }
        return SESSION_GREETING_PREFIX + names + SESSION_GREETING_SUFFIX;
    }

    /**
     * Session-mode turn boundary: drain the inbox, fold every
     * {@code UserChatInput} since the last turn into the new
     * {@code turnGoal}, and start the turn. Non-user messages are not
     * expected on a session chat (no parent, leaf heads) and are
     * discarded after logging.
     *
     * <p>Inbox discipline (planning/archive/zaphod-session-mode.md §2.3):
     * draining happens ONLY here. Mid-turn arrivals stay queued —
     * the turn-end step re-checks {@code pendingSize} and schedules
     * the next turn, so nothing is lost or folded into a running
     * turn.
     */
    private void runSessionTurnBoundary(ThinkProcessDocument process, ThinkEngineContext ctx, ZaphodState state) {
        List<SteerMessage> pending = ctx.drainPending();
        String question = foldUserInputs(pending);
        if (question == null || question.isBlank()) {
            // Nothing to work on — wait quietly for the next message.
            thinkProcessService.updateStatus(process.getId(), ThinkProcessStatus.IDLE);
            return;
        }
        log.info(
                "Zaphod id='{}' session turn {} starts ({} chars, {} pending messages)",
                process.getId(),
                state.getTurnIndex() + 1,
                question.length(),
                pending.size());
        state.setTurnGoal(question);
        state.setTurnIndex(state.getTurnIndex() + 1);
        resetHeadsForTurn(state);
        state.setCurrentHeadIndex(0);
        state.setCurrentRound(0);
        state.setStatus(ZaphodStatus.RUNNING);
        persistState(process, state);
        updateTurnTodos(process, state, /*inProgressHead*/ null, /*conclusion*/ false);
        thinkProcessService.updateStatus(process.getId(), ThinkProcessStatus.RUNNING);
        eventEmitter.scheduleTurn(process.getId());
    }

    /**
     * Re-arms every head for a new turn: per-turn fields reset,
     * {@code spawnedProcessId} kept for healthy long-lived heads
     * (persona continuity — their chat history carries the
     * conversation). Failed heads and lost/closed children are
     * respawned fresh on their next drive.
     */
    private void resetHeadsForTurn(ZaphodState state) {
        for (ZaphodHead head : state.getHeads()) {
            boolean respawn = head.getStatus() == HeadStatus.FAILED;
            if (!respawn && head.getSpawnedProcessId() != null) {
                ThinkProcessDocument child =
                        thinkProcessService.findById(head.getSpawnedProcessId()).orElse(null);
                respawn = child == null || child.getStatus() == ThinkProcessStatus.CLOSED;
            }
            if (respawn) {
                head.setSpawnedProcessId(null);
            }
            head.setStatus(HeadStatus.PENDING);
            if (head.getReplies() == null) {
                head.setReplies(new ArrayList<>());
            } else {
                head.getReplies().clear();
            }
            head.setFailureReason(null);
        }
    }

    /**
     * Folds all drained {@code UserChatInput} messages into one turn
     * question (input order, blank-line separated). When more than
     * one distinct sender contributed, each block carries a
     * {@code [sender]} prefix so heads and synthesizer can tell who
     * asked what. Returns {@code null} when no user input was pending.
     */
    private @Nullable String foldUserInputs(List<SteerMessage> messages) {
        List<SteerMessage.UserChatInput> inputs = new ArrayList<>();
        for (SteerMessage m : messages) {
            if (m instanceof SteerMessage.UserChatInput uci
                    && uci.content() != null
                    && !uci.content().isBlank()) {
                inputs.add(uci);
            } else if (!(m instanceof SteerMessage.UserChatInput)) {
                log.debug(
                        "Zaphod session boundary discards non-user message: {}",
                        m.getClass().getSimpleName());
            }
        }
        if (inputs.isEmpty()) {
            return null;
        }
        long distinctSenders = inputs.stream()
                .map(SteerMessage.UserChatInput::fromUser)
                .distinct()
                .count();
        StringBuilder sb = new StringBuilder();
        for (SteerMessage.UserChatInput uci : inputs) {
            if (sb.length() > 0) {
                sb.append("\n\n");
            }
            if (distinctSenders > 1) {
                String sender = uci.fromUserDisplayName() != null
                                && !uci.fromUserDisplayName().isBlank()
                        ? uci.fromUserDisplayName()
                        : uci.fromUser();
                sb.append('[').append(sender).append("]\n");
            }
            sb.append(uci.content().trim());
        }
        return sb.toString();
    }

    /**
     * Rebuilds and persists the per-turn TodoList (one item per head
     * plus a conclusion item) and emits {@code todos-updated}.
     * {@code inProgressHead} marks the head currently being driven;
     * {@code conclusionInProgress} flips the conclusion item while
     * the synthesizer runs. Same full-replace pattern PlanModeService
     * uses — ids are stable within the turn, so the UI ticks items
     * in place.
     */
    private void updateTurnTodos(
            ThinkProcessDocument process,
            ZaphodState state,
            @Nullable String inProgressHead,
            boolean conclusionInProgress) {
        List<TodoItem> items = new ArrayList<>();
        for (ZaphodHead head : state.getHeads()) {
            TodoStatus status;
            if (head.getStatus() == HeadStatus.RUNNING || head.getName().equals(inProgressHead)) {
                status = TodoStatus.IN_PROGRESS;
            } else if (head.getStatus() == HeadStatus.PENDING) {
                status = TodoStatus.PENDING;
            } else {
                // DONE and FAILED alike: work on this head concluded for
                // the turn (TodoStatus has no failed state — failures
                // surface through the turn-level failure note).
                status = TodoStatus.COMPLETED;
            }
            items.add(TodoItem.builder()
                    .id(TODO_ID_HEAD_PREFIX + head.getName())
                    .status(status)
                    .content("Consult " + head.getName())
                    .activeForm(capitalise(head.getName()) + " is thinking")
                    .build());
        }
        items.add(TodoItem.builder()
                .id(TODO_ID_CONCLUSION)
                .status(conclusionInProgress ? TodoStatus.IN_PROGRESS : TodoStatus.PENDING)
                .content("Synthesise conclusion")
                .activeForm("Synthesising conclusion")
                .build());
        thinkProcessService.setTodos(process.getId(), items);
        planModeEventEmitter.emitTodosUpdated(process, items);
    }

    /** Clears the turn TodoList — turn end (done or failed) and
     *  process stop. Mirrors TodoUpdateTool's clean-leave pattern:
     *  {@code setTodos([])} plus a final empty {@code todos-updated}. */
    private void clearTurnTodos(ThinkProcessDocument process) {
        thinkProcessService.setTodos(process.getId(), List.of());
        planModeEventEmitter.emitTodosUpdated(process, List.of());
    }

    private static String capitalise(String s) {
        if (s == null || s.isEmpty()) return s;
        return Character.toUpperCase(s.charAt(0)) + s.substring(1);
    }

    /**
     * Session-mode turn end: the synthesis chat reply was already
     * appended by {@code runSynthesis} (DONE case). Here: surface a
     * failure note when the turn failed, close the TodoList, flip the
     * process back to IDLE (no {@code closeProcess} — the session
     * chat survives its turns), and schedule the next turn when user
     * input arrived meanwhile.
     */
    private void finishSessionTurn(ThinkProcessDocument process, ZaphodState state) {
        if (state.getStatus() == ZaphodStatus.FAILED) {
            appendChatNote(
                    process,
                    "Turn failed",
                    state.getFailureReason() == null ? "unknown error" : state.getFailureReason());
        }
        clearTurnTodos(process);
        thinkProcessService.updateStatus(process.getId(), ThinkProcessStatus.IDLE);
        if (thinkProcessService.pendingSize(process.getId()) > 0) {
            eventEmitter.scheduleTurn(process.getId());
        }
    }

    @Override
    public void runTurn(ThinkProcessDocument process, ThinkEngineContext ctx) {
        ZaphodState state = loadState(process);

        boolean session = state.getMode() == ZaphodMode.SESSION;

        // Terminal check FIRST — avoid spurious RUNNING→DONE flickers.
        // Each runHead iteration calls scheduleTurn(self), so by the
        // time synthesis finishes there are typically several queued
        // runTurn tasks still pending on the lane. They must NOT pass
        // through RUNNING again, or each one re-fires a DONE-transition
        // and the parent (Arthur) gets duplicate notifications.
        //
        // SESSION re-arms instead of closing: DONE/FAILED mean "last
        // turn finished" — the process stays open and falls through to
        // the turn boundary, which drains the inbox and either starts
        // the next turn or parks quietly until the next message.
        if (!session) {
            if (state.getStatus() == ZaphodStatus.DONE) {
                thinkProcessService.closeProcess(process.getId(), CloseReason.DONE);
                return;
            }
            if (state.getStatus() == ZaphodStatus.FAILED) {
                thinkProcessService.closeProcess(process.getId(), CloseReason.STALE);
                return;
            }
        } else if (!isMidTurn(state)) {
            runSessionTurnBoundary(process, ctx, state);
            return;
        }
        thinkProcessService.updateStatus(process.getId(), ThinkProcessStatus.RUNNING);
        try {
            // Bail immediately when ESC / /pause already halted this
            // process before the turn drove a head.
            de.mhus.vance.brain.thinkengine.OrchestratorInterrupt.check(thinkProcessService, process.getId());
            if (!session) {
                // Drain any incoming messages — defensively, V1 doesn't
                // expect inbox-answers / process-events on Zaphod itself.
                for (SteerMessage ignored : ctx.drainPending()) {
                    // discard
                }
            }
            // SESSION mid-turn: do NOT drain — a user message arriving
            // while heads are being driven stays queued and is picked
            // up by the next turn boundary (see finishSessionTurn).
            // 1. Drive the next head in the current round (if any).
            if (state.getCurrentHeadIndex() < state.getHeads().size()) {
                ZaphodHead head = state.getHeads().get(state.getCurrentHeadIndex());
                if (session) {
                    // Flip the head's todo item to IN_PROGRESS before the
                    // drive so the user sees who is thinking.
                    updateTurnTodos(process, state, head.getName(), false);
                }
                driveHeadForRound(process, ctx, state, head);
                state.setCurrentHeadIndex(state.getCurrentHeadIndex() + 1);
                state.setStatus(ZaphodStatus.RUNNING);
                persistState(process, state);
                if (session) {
                    updateTurnTodos(process, state, /*inProgressHead*/ null, false);
                }
                eventEmitter.scheduleTurn(process.getId());
                thinkProcessService.updateStatus(process.getId(), ThinkProcessStatus.IDLE);
                return;
            }

            // 2. Round complete. Decide: synthesise or consensus-check?
            //    Single-shot council OR last round of debate → straight to synthesis.
            boolean lastRound =
                    state.getPattern() == ZaphodPattern.COUNCIL || state.getCurrentRound() + 1 >= state.getMaxRounds();
            if (lastRound) {
                if (session) {
                    // Long-lived heads: they stay spawned across turns —
                    // only failed heads were stopped per-round. Flip the
                    // conclusion todo before the synthesizer runs.
                    updateTurnTodos(process, state, /*inProgressHead*/ null, /*conclusion*/ true);
                } else {
                    stopAllHeads(state, process);
                }
                state.setStatus(ZaphodStatus.SYNTHESIZING);
                persistState(process, state);
                runSynthesis(process, ctx, state);
                persistState(process, state);
                if (session) {
                    // Turn end without closeProcess — the session chat
                    // survives its turns; the next boundary re-arms.
                    finishSessionTurn(process, state);
                } else if (state.getStatus() == ZaphodStatus.DONE) {
                    emitFinalReply(process, ctx, state);
                    thinkProcessService.closeProcess(process.getId(), CloseReason.DONE);
                } else {
                    emitFailureNote(process, ctx, state);
                    thinkProcessService.closeProcess(process.getId(), CloseReason.STALE);
                }
                return;
            }

            // 3. Debate, rounds remaining — run consensus check.
            state.setStatus(ZaphodStatus.CHECKING_CONSENSUS);
            persistState(process, state);
            ConsensusResult cr = runConsensusCheck(process, state);
            state.setConsensusReached(cr.consensus());
            state.setConsensusReason(cr.reason());
            persistState(process, state);
            appendChatNote(
                    process,
                    "Round " + (state.getCurrentRound() + 1) + " — consensus "
                            + (cr.consensus() ? "REACHED" : "NOT reached"),
                    cr.reason());

            if (cr.consensus()) {
                stopAllHeads(state, process);
                state.setStatus(ZaphodStatus.SYNTHESIZING);
                persistState(process, state);
                runSynthesis(process, ctx, state);
                persistState(process, state);
                if (state.getStatus() == ZaphodStatus.DONE) {
                    emitFinalReply(process, ctx, state);
                    thinkProcessService.closeProcess(process.getId(), CloseReason.DONE);
                } else {
                    emitFailureNote(process, ctx, state);
                    thinkProcessService.closeProcess(process.getId(), CloseReason.STALE);
                }
                return;
            }

            // 4. No consensus, budget left — start the next round.
            state.setCurrentRound(state.getCurrentRound() + 1);
            state.setCurrentHeadIndex(0);
            state.setStatus(ZaphodStatus.RUNNING);
            persistState(process, state);
            log.info(
                    "Zaphod id='{}' debate round {} starts — no consensus: {}",
                    process.getId(),
                    state.getCurrentRound() + 1,
                    cr.reason());
            eventEmitter.scheduleTurn(process.getId());
            thinkProcessService.updateStatus(process.getId(), ThinkProcessStatus.IDLE);
        } catch (de.mhus.vance.brain.thinkengine.OrchestratorInterruptedException ie) {
            // ESC / /pause bailed the head-round. Zaphod state persists;
            // on resume the round continues. Don't STALE-close.
            if (ie.kind() == de.mhus.vance.brain.thinkengine.OrchestratorInterrupt.Kind.HALT) {
                log.info("Zaphod id='{}' interrupted (halt) — parking PAUSED", process.getId());
                thinkProcessService.clearHalt(process.getId());
                thinkProcessService.updateStatus(process.getId(), ThinkProcessStatus.PAUSED);
            } else {
                log.info("Zaphod id='{}' interrupted (status) — leaving pause-handler status", process.getId());
            }
        } catch (RuntimeException e) {
            log.warn("Zaphod runTurn failed id='{}': {}", process.getId(), e.toString(), e);
            if (session) {
                // Session survives a turn crash: park the turn as
                // FAILED, keep the process open (and healthy heads
                // spawned — a failed head respawns next turn), surface
                // the error to the user, then rethrow so the WS path
                // reports it.
                state.setStatus(ZaphodStatus.FAILED);
                state.setFailureReason(e.getMessage());
                persistState(process, state);
                appendChatNote(process, "Turn failed", e.getMessage());
                clearTurnTodos(process);
                thinkProcessService.updateStatus(process.getId(), ThinkProcessStatus.IDLE);
                if (thinkProcessService.pendingSize(process.getId()) > 0) {
                    eventEmitter.scheduleTurn(process.getId());
                }
            } else {
                stopAllHeads(state, process);
                thinkProcessService.closeProcess(process.getId(), CloseReason.STALE);
            }
            throw e;
        }
    }

    // ──────────────────── Head spawn + sync drive ────────────────────

    /**
     * Tools that let a process spawn or drive <b>other</b> think-processes.
     * A Zaphod head is a leaf worker: it contributes exactly one
     * perspective and terminates. Left in a head's manifest,
     * {@code process_spawn} in particular turns a head into a rogue
     * orchestrator — a persona like "you are jury member X" led an LLM to
     * spawn the other jury members as full nested councils, fanning out
     * recursively (the 2026-07-29 Got-Talent incident). These are stripped
     * from every head's tool manifest at spawn time, engine-agnostically
     * (a head recipe may be {@code ford}, {@code arthur}, …). Read-only
     * introspection ({@code process_status}, {@code process_list}) stays —
     * it cannot fan out and is inert for a childless leaf.
     */
    private static final Set<String> HEAD_ORCHESTRATION_EXCLUDES = Set.of(
            "process_spawn",
            "cross_process_create",
            "hactar_run",
            "process_steer",
            "process_stop",
            "process_pause",
            "process_resume");

    /**
     * Materialise a head's effective tool set with the orchestration
     * family removed. {@code effective} is {@code null} when the head
     * recipe made no adjustment to the engine default; in that case we
     * resolve the engine's own default set so the exclusion still bites —
     * a {@code null} override would otherwise fall through to the
     * unrestricted engine default downstream (see
     * {@code ThinkEngineService}), re-granting {@code process_spawn}.
     */
    /**
     * Head params with the worker tool pool switched off. The pool adds
     * labelled tools per turn on top of the allow-set — it would hand the
     * orchestration family straight back to a head that
     * {@link #restrictHeadTools} just stripped it from.
     */
    static java.util.Map<String, Object> withoutToolPool(java.util.@Nullable Map<String, Object> params) {
        java.util.Map<String, Object> out =
                params == null ? new java.util.LinkedHashMap<>() : new java.util.LinkedHashMap<>(params);
        out.put(ThinkEngine.PARAM_TOOL_POOL, Boolean.FALSE);
        return out;
    }

    static Set<String> restrictHeadTools(@Nullable Set<String> effective, ThinkEngine engine) {
        Set<String> base = effective != null ? effective : engine.allowedTools();
        Set<String> restricted = new LinkedHashSet<>(base);
        restricted.removeAll(HEAD_ORCHESTRATION_EXCLUDES);
        return restricted;
    }

    /**
     * Drive a head through one round. For round 0 the head is spawned
     * (recipe → child process) and started; the steer message carries
     * the original goal + persona. For round 1+ ({@code debate} only)
     * the SAME child process is reused (Worker's chat history carries
     * forward what the head itself said), and the steer message is an
     * "[Round N of M]"-prefixed block with the last-round replies of
     * the OTHER live heads — see spec §5.
     *
     * <p>For {@code council} the child is stopped at the end of the
     * (single) round. For {@code debate} the child is kept alive
     * across rounds and stopped by {@link #stopAllHeads} when the
     * Zaphod process finishes (success, failure, or external stop).
     */
    private void driveHeadForRound(
            ThinkProcessDocument process, ThinkEngineContext ctx, ZaphodState state, ZaphodHead head) {
        // Failed heads are skipped silently — they remain failed for
        // the rest of the run.
        if (head.getStatus() == HeadStatus.FAILED) {
            return;
        }

        head.setStatus(HeadStatus.RUNNING);
        ThinkProcessDocument child;
        boolean justSpawned = false;

        if (head.getSpawnedProcessId() == null) {
            // First-time spawn — round 0 (or restart with an empty
            // history if a head somehow lost its child id mid-run).
            try {
                AppliedRecipe applied = recipeResolver.apply(
                        process.getTenantId(), ctx.projectId(), head.getRecipe(), process.getConnectionProfile(), null);
                ThinkEngine targetEngine = thinkEngineServiceProvider
                        .getObject()
                        .resolve(applied.engine())
                        .orElseThrow(() -> new IllegalStateException("Recipe '" + applied.name()
                                + "' references unknown engine '" + applied.engine() + "'"));
                String childName = "zaphod-" + process.getId() + "-" + head.getName();
                child = thinkProcessService.create(
                        process.getTenantId(),
                        process.getProjectId(),
                        process.getSessionId(),
                        childName,
                        targetEngine.name(),
                        targetEngine.version(),
                        "Zaphod head: " + head.getName(),
                        process.getGoal(),
                        process.getId(),
                        withoutToolPool(applied.params()),
                        applied.name(),
                        applied.promptOverride(),
                        applied.promptOverrideAppend(),
                        applied.promptMode(),
                        applied.dataRelayCorrection(),
                        restrictHeadTools(applied.effectiveAllowedTools(), targetEngine),
                        applied.connectionProfile(),
                        applied.defaultActiveSkills(),
                        applied.allowedSkills() == null ? null : java.util.Set.copyOf(applied.allowedSkills()));
                head.setSpawnedProcessId(child.getId());
                if (state.getMode() == ZaphodMode.SESSION) {
                    // Machinery process: the head's transcript stays
                    // audit-readable (process history, //zaphod info)
                    // but must not narrate into the session chat —
                    // seven heads × every user message would flood the
                    // scrollback. BATCH keeps its visible transcript.
                    thinkProcessService.setSilent(child.getId(), true);
                }
                thinkEngineServiceProvider.getObject().start(child);
                justSpawned = true;
                log.info(
                        "Zaphod id='{}' head '{}' spawned child='{}' recipe='{}'",
                        process.getId(),
                        head.getName(),
                        child.getId(),
                        applied.name());
            } catch (RecipeResolver.UnknownRecipeException ure) {
                head.setStatus(HeadStatus.FAILED);
                head.setFailureReason("Unknown recipe: " + head.getRecipe());
                log.warn(
                        "Zaphod id='{}' head '{}' unknown recipe '{}'",
                        process.getId(),
                        head.getName(),
                        head.getRecipe());
                return;
            } catch (RuntimeException e) {
                head.setStatus(HeadStatus.FAILED);
                head.setFailureReason("Spawn failed: " + e.getMessage());
                log.warn("Zaphod id='{}' head '{}' spawn failed: {}", process.getId(), head.getName(), e.toString());
                return;
            }
        } else {
            child = thinkProcessService.findById(head.getSpawnedProcessId()).orElse(null);
            if (child == null) {
                head.setStatus(HeadStatus.FAILED);
                head.setFailureReason("Sub-process " + head.getSpawnedProcessId() + " not found");
                log.warn(
                        "Zaphod id='{}' head '{}' lost child='{}'",
                        process.getId(),
                        head.getName(),
                        head.getSpawnedProcessId());
                return;
            }
        }

        try {
            String steerContent = buildSteerContent(process, state, head, justSpawned);
            driveHeadTurn(child, process.getId(), steerContent);
            String reply = readLastAssistantText(process.getTenantId(), process.getSessionId(), child.getId());

            if (reply != null && !reply.isBlank() && closedIncomplete(child.getId())) {
                // The head's worker gave up (e.g. a Ford safety stop): its
                // reply is a failure report, not a perspective — never count
                // it as a contribution to the synthesis.
                head.setStatus(HeadStatus.FAILED);
                head.setFailureReason("worker stopped without finishing in round " + state.getCurrentRound());
                log.warn(
                        "Zaphod id='{}' head '{}' round {} worker closed INCOMPLETE",
                        process.getId(),
                        head.getName(),
                        state.getCurrentRound());
                appendChatNote(
                        process,
                        headRoundHeader(state.getPattern(), head, state.getCurrentRound()) + " — FAILED",
                        reply);
            } else if (reply == null || reply.isBlank()) {
                head.setStatus(HeadStatus.FAILED);
                head.setFailureReason("worker produced no assistant reply in round " + state.getCurrentRound());
                log.warn(
                        "Zaphod id='{}' head '{}' round {} empty reply",
                        process.getId(),
                        head.getName(),
                        state.getCurrentRound());
                appendChatNote(
                        process,
                        headRoundHeader(state.getPattern(), head, state.getCurrentRound()) + " — empty reply",
                        "Head produced no assistant text. Marked failed.");
            } else {
                head.getReplies().add(reply);
                // status DONE only after the final round; during
                // earlier rounds keep RUNNING so the lifecycle reads
                // naturally (the worker is still alive).
                boolean finalRound = state.getPattern() == ZaphodPattern.COUNCIL
                        || state.getCurrentRound() + 1 >= state.getMaxRounds();
                head.setStatus(finalRound ? HeadStatus.DONE : HeadStatus.RUNNING);
                boolean batch = state.getMode() != ZaphodMode.SESSION;
                if (batch) {
                    // BATCH keeps the draft documents as the audit
                    // artefact; SESSION writes none — chat reply and
                    // head-process histories are the surfaces there.
                    writeRoundDraft(process, state.getPattern(), head, state.getCurrentRound(), reply);
                }
                log.info(
                        "Zaphod id='{}' head '{}' round {} done — chars={}",
                        process.getId(),
                        head.getName(),
                        state.getCurrentRound(),
                        reply.length());
                if (batch) {
                    appendChatNote(
                            process,
                            headRoundHeader(state.getPattern(), head, state.getCurrentRound())
                                    + (finalRound ? " — done" : " — replied"),
                            reply);
                } else {
                    // SESSION: the head's reply becomes a readable,
                    // attributed chat note — interim, so it shows live
                    // and in the scrollback (dimmed) without joining the
                    // real conversation payload. Same pattern as Frankie's
                    // interim working-log.
                    appendHeadReplyNote(process, head, reply);
                }
            }
        } catch (de.mhus.vance.brain.thinkengine.OrchestratorInterruptedException ie) {
            throw ie;
        } catch (RuntimeException e) {
            head.setStatus(HeadStatus.FAILED);
            head.setFailureReason("Drive failed in round " + state.getCurrentRound() + ": " + e.getMessage());
            log.warn(
                    "Zaphod id='{}' head '{}' drive failed in round {}: {}",
                    process.getId(),
                    head.getName(),
                    state.getCurrentRound(),
                    e.toString());
            appendChatNote(
                    process,
                    headRoundHeader(state.getPattern(), head, state.getCurrentRound()) + " — FAILED",
                    e.getMessage());
        } finally {
            // Council heads are one-shot in BATCH — stop the child as
            // soon as the (single) round is done. SESSION keeps heads
            // alive across turns (persona continuity); only failed
            // heads are stopped so the next turn respawns them
            // fresh. Debate heads stay alive across rounds and are
            // stopped by stopAllHeads() at the end of the run.
            boolean councilOneShot =
                    state.getPattern() == ZaphodPattern.COUNCIL && state.getMode() != ZaphodMode.SESSION;
            boolean stopNow = councilOneShot || head.getStatus() == HeadStatus.FAILED;
            if (stopNow && child != null) {
                try {
                    thinkEngineServiceProvider.getObject().stop(child);
                } catch (RuntimeException e) {
                    log.warn("Zaphod id='{}' head '{}' stop failed: {}", process.getId(), head.getName(), e.toString());
                }
            }
        }
    }

    /**
     * Build the steer message for a head in the current round.
     * <ul>
     *   <li>Round 0 (or just-spawned head): the original goal plus an
     *       optional persona block.</li>
     *   <li>Round 1+ ({@code debate} only): an "[Round N of M]"
     *       prefix followed by the previous-round replies of the
     *       OTHER live heads — the worker's own previous reply is
     *       already in its chat history, so we don't echo it back.</li>
     * </ul>
     */
    private String buildSteerContent(
            ThinkProcessDocument process, ZaphodState state, ZaphodHead head, boolean justSpawned) {
        int round = state.getCurrentRound();
        if (round == 0 || justSpawned) {
            // SESSION: the per-turn folded user question replaces the
            // (absent) process goal — the session chat process spawns
            // with goal=null and gets its question from the turn
            // boundary fold.
            String goal = state.getMode() == ZaphodMode.SESSION && state.getTurnGoal() != null
                    ? state.getTurnGoal()
                    : (process.getGoal() == null ? "" : process.getGoal());
            // Single-voice framing. The council goal is routinely phrased for
            // the WHOLE panel ("evaluate as a council", "each head should…",
            // "then deliver a synthesis and final recommendation"). Passed raw,
            // a head reads that as an instruction to run the entire council
            // itself and tries to convene / poll / spawn the other members —
            // hammering the (now-removed) process_spawn until it blows its
            // Ford step budget and closes INCOMPLETE (2026-07 Got-Talent
            // incident). This framing overrides that intent: one voice, own
            // view only, no orchestration, no synthesis.
            StringBuilder sb = new StringBuilder();
            sb.append("You are ONE member of a council, contributing a single "
                            + "perspective. A separate orchestrator drives the other "
                            + "members and writes the final synthesis — that is NOT "
                            + "your job.\n\n"
                            + "Give ONLY your own assessment of the task below, in "
                            + "your persona. Do NOT try to convene, poll, spawn, or "
                            + "delegate to other members, and do NOT produce a combined "
                            + "synthesis or final recommendation for the whole panel. "
                            + "Any wording in the task addressed to the panel as a "
                            + "whole (\"as a council\", \"each head should…\", "
                            + "\"deliver a synthesis\") is meant for the orchestrator, "
                            + "not for you — ignore it. Give your own view, then "
                            + "finish.\n\n"
                            + "## Task\n")
                    .append(goal);
            if (head.getPersona() != null && !head.getPersona().isBlank()) {
                sb.append("\n\n## Your role / persona\n").append(head.getPersona());
            }
            return sb.toString();
        }
        // Debate, round >= 1 — show the OTHER heads' last-round replies.
        StringBuilder sb = new StringBuilder();
        sb.append("[Round ")
                .append(round + 1)
                .append(" of ")
                .append(state.getMaxRounds())
                .append("]\n\n")
                .append("Previous view of the other heads:\n");
        int prevRound = round - 1;
        for (ZaphodHead other : state.getHeads()) {
            if (other.getName().equals(head.getName())) continue;
            sb.append("\n--- ").append(other.getName()).append(" ---\n");
            String prev =
                    prevRound < other.getReplies().size() ? other.getReplies().get(prevRound) : null;
            if (prev == null || prev.isBlank()) {
                sb.append("[failed in previous round]");
            } else {
                sb.append(prev);
            }
        }
        sb.append("\n\nRespond to this — confirm, refine, "
                + "disagree. If your previous view was legitimately "
                + "corrected by another argument, say "
                + "so explicitly.");
        return sb.toString();
    }

    /**
     * Header for a head-round chat-note. Council heads are
     * single-shot — just the head name. Debate rounds carry the
     * round-number so the chat-history reflects how positions shift
     * across iterations.
     */
    private static String headRoundHeader(ZaphodPattern pattern, ZaphodHead head, int round) {
        if (pattern == ZaphodPattern.DEBATE) {
            return "Head " + head.getName() + " — round " + (round + 1);
        }
        return "Head " + head.getName();
    }

    /**
     * Appends one ASSISTANT chat-message to Zaphod's own chat-history.
     * Mirrors per-head and per-round lifecycle events (head replies,
     * failures, consensus decisions, synthesis aborts) so a forensic
     * lookup via {@code process_history_text(name='<zaphod-process>')}
     * returns the engine's decision trail. The
     * {@link #writeRoundDraft} document copies stay as the audit
     * asset; the chat is the primary visibility channel.
     *
     * <p>Best-effort: failures are logged and swallowed. Pattern
     * parallels {@code VogonEngine.appendPhaseNote} — see
     * {@code planning/archive/vogon-result-spec.md} §1 for the rationale.
     */
    private void appendChatNote(ThinkProcessDocument process, String header, @Nullable String body) {
        if (chatMessageService == null) return;
        StringBuilder content = new StringBuilder();
        content.append("**[").append(header).append("]**");
        if (body != null && !body.isBlank()) {
            content.append("\n\n").append(body);
        }
        try {
            chatMessageService.append(ChatMessageDocument.builder()
                    .tenantId(process.getTenantId())
                    .sessionId(process.getSessionId())
                    .thinkProcessId(process.getId())
                    .role(ChatRole.ASSISTANT)
                    .content(content.toString())
                    .build());
        } catch (RuntimeException e) {
            log.debug("Zaphod id='{}' chat-history append failed for '{}': {}", process.getId(), header, e.toString());
        }
    }

    /**
     * SESSION mode: writes one head's reply into the session chat as a
     * readable, attributed note — {@code "**<Name>:**\n\n<reply>"} —
     * flagged {@code KIND_INTERIM}. The interim marker keeps it out of
     * every LLM-replay / compaction path while the live push and the
     * scrollback still show it (the UI dims interims) — the user reads
     * what each head said without it counting as conversation payload.
     * The head's own raw transcript stays hidden (silent machinery)
     * because it also carries the internal steer framing. Mirrors
     * Frankie's {@code persistInterimAssistantReply} pattern.
     */
    private void appendHeadReplyNote(ThinkProcessDocument process, ZaphodHead head, String reply) {
        if (chatMessageService == null) return;
        Map<String, Object> meta = new LinkedHashMap<>();
        meta.put(ChatMessageDocument.META_KIND, ChatMessageDocument.KIND_INTERIM);
        try {
            chatMessageService.append(ChatMessageDocument.builder()
                    .tenantId(process.getTenantId())
                    .sessionId(process.getSessionId())
                    .thinkProcessId(process.getId())
                    .role(ChatRole.ASSISTANT)
                    .content("**" + capitalise(head.getName()) + ":**\n\n" + reply)
                    .meta(meta)
                    .build());
        } catch (RuntimeException e) {
            log.debug(
                    "Zaphod id='{}' head-note append failed for '{}': {}",
                    process.getId(),
                    head.getName(),
                    e.toString());
        }
    }

    /**
     * Persists a head's round-reply as a draft document. Path layout:
     * {@code _zaphod-drafts/<processId>/<head>.md} for {@code council}
     * (single round, overwrite-on-rerun) and
     * {@code _zaphod-drafts/<processId>/<head>-round-<N>.md} for
     * {@code debate} (one file per round so the user can audit how
     * positions shifted).
     */
    private void writeRoundDraft(
            ThinkProcessDocument process, ZaphodPattern pattern, ZaphodHead head, int round, String reply) {
        String draftPath;
        String title;
        if (pattern == ZaphodPattern.DEBATE) {
            draftPath = DRAFTS_PREFIX + process.getId() + "/" + head.getName() + "-round-" + (round + 1) + ".md";
            title = "Debate head '" + head.getName() + "' — round " + (round + 1);
        } else {
            draftPath = DRAFTS_PREFIX + process.getId() + "/" + head.getName() + ".md";
            title = "Council head '" + head.getName() + "' reply";
        }
        try {
            writeDraftDocument(process, draftPath, reply, title);
        } catch (RuntimeException e) {
            log.warn(
                    "Zaphod id='{}' head '{}' draft persist failed: {}", process.getId(), head.getName(), e.toString());
        }
    }

    /**
     * Stops every still-alive head sub-process. Called when the
     * Zaphod process leaves the run-state — synthesis just finished,
     * the run failed, or runTurn caught an exception. Idempotent:
     * each call surveys {@code spawnedProcessId} once and ignores
     * children that are already closed.
     */
    private void stopAllHeads(ZaphodState state, ThinkProcessDocument process) {
        for (ZaphodHead head : state.getHeads()) {
            String childId = head.getSpawnedProcessId();
            if (childId == null) continue;
            ThinkProcessDocument child = thinkProcessService.findById(childId).orElse(null);
            if (child == null) continue;
            try {
                thinkEngineServiceProvider.getObject().stop(child);
            } catch (RuntimeException e) {
                log.warn("Zaphod id='{}' head '{}' stop failed: {}", process.getId(), head.getName(), e.toString());
            }
        }
    }

    private void driveHeadTurn(ThinkProcessDocument child, String zaphodProcessId, String content) {
        // Mid-orchestration interrupt: bail before driving another head
        // turn when ESC / /pause halted this Zaphod process. Unwinds the
        // per-head drive (its catch re-throws) to runTurn's handler.
        de.mhus.vance.brain.thinkengine.OrchestratorInterrupt.check(thinkProcessService, zaphodProcessId);
        SteerMessage.UserChatInput message = new SteerMessage.UserChatInput(
                java.time.Instant.now(), /*idempotencyKey*/ null, "zaphod:" + zaphodProcessId, content);
        try {
            laneScheduler
                    .submit(
                            child.getId(),
                            () -> thinkEngineServiceProvider.getObject().steer(child, message))
                    .get();
        } catch (InterruptedException ie) {
            Thread.currentThread().interrupt();
            throw new RuntimeException("Zaphod head interrupted child='" + child.getId() + "'", ie);
        } catch (ExecutionException ee) {
            Throwable cause = ee.getCause() == null ? ee : ee.getCause();
            throw new RuntimeException(
                    "Zaphod head turn failed child='" + child.getId() + "': " + cause.getMessage(), cause);
        }
    }

    // ──────────────────── Consensus check (debate only) ────────────────────

    /** Result of a between-round consensus check. */
    private record ConsensusResult(boolean consensus, String reason) {}

    /**
     * Runs the {@link #CONSENSUS_RECIPE} LightLlm call to decide
     * whether the heads have converged after the current round.
     * Returns {@code consensus=false} with a "check failed" reason on
     * any error — the engine prefers to let the round-loop continue
     * (potentially exhausting {@code maxRounds}) over hard-failing
     * the entire process because a small LLM-call glitched.
     */
    private ConsensusResult runConsensusCheck(ThinkProcessDocument process, ZaphodState state) {
        List<Map<String, Object>> heads = new ArrayList<>();
        int round = state.getCurrentRound();
        for (ZaphodHead h : state.getHeads()) {
            if (h.getStatus() == HeadStatus.FAILED) continue;
            String reply = round < h.getReplies().size() ? h.getReplies().get(round) : null;
            if (reply == null || reply.isBlank()) continue;
            Map<String, Object> entry = new LinkedHashMap<>();
            entry.put("name", h.getName());
            entry.put("reply", reply);
            heads.add(entry);
        }
        if (heads.size() < 2) {
            // Nothing to compare — treat as "consensus" so we proceed
            // to synthesis with what we have.
            return new ConsensusResult(true, "Fewer than 2 heads produced a reply — nothing to debate further");
        }

        Map<String, Object> vars = new LinkedHashMap<>();
        vars.put("goal", process.getGoal() == null ? "" : process.getGoal());
        vars.put("roundIndex", round);
        vars.put("maxRounds", state.getMaxRounds());
        vars.put("heads", heads);

        de.mhus.vance.brain.ai.light.LightLlmRequest req = de.mhus.vance.brain.ai.light.LightLlmRequest.builder()
                .recipeName(CONSENSUS_RECIPE)
                .userPrompt("")
                .pebbleVars(vars)
                .tenantId(process.getTenantId())
                .projectId(process.getProjectId())
                .processId(process.getId())
                .build();
        try {
            Map<String, Object> json = lightLlmService.callForJson(req);
            Object consensusRaw = json.get("consensus");
            boolean consensus = consensusRaw instanceof Boolean b && b;
            Object reasonRaw = json.get("reason");
            String reason = reasonRaw instanceof String s && !s.isBlank() ? s.trim() : "(no reason provided)";
            log.info(
                    "Zaphod id='{}' consensus-check round {} → {} ({})", process.getId(), round + 1, consensus, reason);
            return new ConsensusResult(consensus, reason);
        } catch (RuntimeException e) {
            log.warn("Zaphod id='{}' consensus-check failed: {}", process.getId(), e.toString());
            return new ConsensusResult(false, "check failed: " + e.getMessage());
        }
    }

    /** Whether the child closed itself as INCOMPLETE — a worker that gave up. */
    private boolean closedIncomplete(String childId) {
        return thinkProcessService
                .findById(childId)
                .map(c -> c.getStatus() == ThinkProcessStatus.CLOSED && c.getCloseReason() == CloseReason.INCOMPLETE)
                .orElse(false);
    }

    private @Nullable String readLastAssistantText(String tenantId, String sessionId, String workerProcessId) {
        List<ChatMessageDocument> history = chatMessageService.history(tenantId, sessionId, workerProcessId);
        for (int i = history.size() - 1; i >= 0; i--) {
            ChatMessageDocument m = history.get(i);
            if (m.getRole() == ChatRole.ASSISTANT
                    && m.getContent() != null
                    && !m.getContent().isBlank()) {
                return m.getContent();
            }
        }
        return null;
    }

    // ──────────────────── Synthesis ────────────────────

    private void runSynthesis(ThinkProcessDocument process, ThinkEngineContext ctx, ZaphodState state) {
        // Bail if nobody produced a final-round reply — there's nothing
        // to synthesize.
        boolean anyReply = false;
        for (ZaphodHead h : state.getHeads()) {
            if (h.getLastReply() != null && !h.getLastReply().isBlank()) {
                anyReply = true;
                break;
            }
        }
        if (!anyReply) {
            state.setStatus(ZaphodStatus.FAILED);
            state.setFailureReason("All heads failed — nothing to synthesize.");
            log.warn(
                    "Zaphod id='{}' synthesis aborted — all {} heads failed",
                    process.getId(),
                    state.getHeads().size());
            appendChatNote(
                    process,
                    "Synthesis aborted",
                    "All " + state.getHeads().size() + " heads failed — nothing to synthesize.");
            return;
        }
        try {
            de.mhus.vance.brain.ai.EngineChatFactory.EngineChatBundle bundle =
                    engineChatFactory.forProcess(process, ctx, NAME);
            AiChat ai = bundle.chat();
            AiChatConfig config = bundle.primaryConfig();

            StringBuilder body = new StringBuilder();
            if (state.getSynthesizerPrompt() != null
                    && !state.getSynthesizerPrompt().isBlank()) {
                body.append(state.getSynthesizerPrompt()).append("\n\n");
            }
            boolean session = state.getMode() == ZaphodMode.SESSION;
            if (session && state.getTurnIndex() > 1 && state.getSynthesisTitle() != null) {
                // Continuity: the synthesizer is stateless — from turn 2 on,
                // carry the previous turn's conclusion so a follow-up
                // question is answered in context. The heads don't need
                // this block (their own histories carry the conversation).
                body.append("[Previous council conclusion (turn ")
                        .append(state.getTurnIndex() - 1)
                        .append(")]\n")
                        .append("Title: ")
                        .append(state.getSynthesisTitle())
                        .append('\n')
                        .append("Summary: ")
                        .append(state.getSynthesisSummary() == null ? "" : state.getSynthesisSummary())
                        .append("\n\n");
            }
            body.append("Question: ")
                    .append(
                            session && state.getTurnGoal() != null
                                    ? state.getTurnGoal()
                                    : (process.getGoal() == null ? "" : process.getGoal()));
            if (state.getPattern() == ZaphodPattern.DEBATE) {
                body.append("\n\n[Debate over ")
                        .append(state.getCurrentRound() + 1)
                        .append(" round(s) of ")
                        .append(state.getMaxRounds())
                        .append(", consensus=")
                        .append(state.isConsensusReached() ? "yes — " : "no (maxRounds reached) — ")
                        .append(state.getConsensusReason() == null ? "—" : state.getConsensusReason())
                        .append("]");
            }
            body.append("\n\nFinal head replies:\n");
            for (ZaphodHead h : state.getHeads()) {
                body.append("\n--- ").append(h.getName()).append(" ---\n");
                String reply = h.getLastReply();
                if (reply != null && !reply.isBlank()) {
                    body.append(reply);
                } else {
                    body.append("[head failed: ")
                            .append(h.getFailureReason() == null ? "?" : h.getFailureReason())
                            .append("]");
                }
                body.append('\n');
            }
            List<ChatMessage> messages = new ArrayList<>();
            String basePath = paramString(process, "promptDocument", SYNTHESIS_PROMPT_PATH);
            String synthTpl = enginePromptResolver.resolve(process, basePath, SYNTHESIS_SYSTEM_PROMPT);
            de.mhus.vance.brain.prompt.PromptContextBuilder synthCtxBuilder =
                    de.mhus.vance.brain.prompt.PromptContextBuilder.forProcess(process, null)
                            .tier(de.mhus.vance.brain.ai.ModelSize.LARGE)
                            .engine(NAME);
            // Pebble vars consumed by zaphod-synthesis.md — let the
            // template differentiate between council single-shot and
            // debate-with-consensus contexts.
            synthCtxBuilder.var("pattern", state.getPattern().name().toLowerCase(java.util.Locale.ROOT));
            synthCtxBuilder.var("rounds", state.getCurrentRound() + 1);
            synthCtxBuilder.var("maxRounds", state.getMaxRounds());
            synthCtxBuilder.var("consensusReached", state.isConsensusReached());
            synthCtxBuilder.var(
                    "consensusReason", state.getConsensusReason() == null ? "" : state.getConsensusReason());
            composer.withAddons(NAME, synthCtxBuilder);
            String renderedSystem = composer.render(synthTpl, synthCtxBuilder.build());
            String langBlock = languageContextResolver.formatBlock(process);
            if (!langBlock.isEmpty()) {
                renderedSystem = renderedSystem + "\n\n" + langBlock;
            }
            messages.add(SystemMessage.from(renderedSystem));
            messages.add(UserMessage.from(body.toString()));
            String modelAlias = config.providerInstance() + ":" + config.modelName();

            // The synthesis is the longest silent stretch of a council run —
            // observed 2026-09-28: five provider attempts over five minutes
            // with no visible activity, which the user read as a fatal
            // "system error". Mark the turn as parked-on-model so the
            // activity strip shows a running wait (with its timer) instead
            // of silence. The session mode's conclusion todo says the same
            // thing on the plan channel.
            progressEmitter.emitStatus(
                    process,
                    de.mhus.vance.api.progress.StatusTag.WAITING,
                    "Synthesizing the council's perspectives — a heavy model turn");
            // Structured-output loop: the synthesizer must emit a
            // JSON object with title/summary/synthesisMarkdown.
            // Up to MAX_SYNTHESIS_CORRECTIONS re-prompt attempts on
            // parse failure — same budget Slart uses for its
            // structured phases.
            SynthesisResult parsed = null;
            String validationError = null;
            for (int attempt = 0; attempt <= MAX_SYNTHESIS_CORRECTIONS; attempt++) {
                long startMs = System.currentTimeMillis();
                ChatRequest request = ChatRequest.builder().messages(messages).build();
                ChatResponse response;
                try {
                    response = ai.chatModel().chat(request);
                } catch (RuntimeException providerError) {
                    // An exhausted retry chain arrives here as
                    // AiChatException. A flaky provider is a normal outcome
                    // for this turn, not a crashed one — record it like any
                    // other attempt failure and let the budget decide.
                    validationError = "provider call failed: " + providerError.getMessage();
                    log.warn(
                            "Zaphod id='{}' synthesis attempt {} provider call failed: {}",
                            process.getId(),
                            attempt,
                            providerError.toString());
                    if (attempt < MAX_SYNTHESIS_CORRECTIONS) {
                        continue;
                    }
                    break;
                }
                llmCallTracker.record(process, request, response, System.currentTimeMillis() - startMs, modelAlias);
                String text = response.aiMessage() == null
                        ? null
                        : response.aiMessage().text();
                if (text == null || text.isBlank()) {
                    validationError = "synthesizer returned empty reply";
                    if (attempt < MAX_SYNTHESIS_CORRECTIONS) {
                        // Symmetric with the parse-failure path: a silent
                        // identical re-request gives the model nothing to
                        // correct against — name the failure so the retry
                        // has the same standing as the JSON-fix re-prompt
                        // (Code-Review 12, N2).
                        messages.add(UserMessage.from("Your last reply was empty. Return EXACTLY ONE JSON "
                                + "object per the schema above — no Markdown "
                                + "wrapper, NO pseudo tool calls."));
                    }
                } else {
                    try {
                        parsed = parseSynthesisJson(text);
                        validationError = null;
                        break;
                    } catch (RuntimeException ve) {
                        validationError = ve.getMessage();
                        log.info(
                                "Zaphod id='{}' synthesis attempt {} parse failed: {}",
                                process.getId(),
                                attempt,
                                validationError);
                        if (attempt < MAX_SYNTHESIS_CORRECTIONS) {
                            messages.add(dev.langchain4j.data.message.AiMessage.from(text));
                            messages.add(UserMessage.from("Your last JSON was invalid: "
                                    + validationError
                                    + "\n\nFix it and return "
                                    + "EXACTLY ONE JSON object per the schema "
                                    + "above — no Markdown wrapper, NO "
                                    + "pseudo tool calls."));
                        }
                    }
                }
            }
            if (parsed == null) {
                state.setStatus(ZaphodStatus.FAILED);
                state.setFailureReason("Synthesizer failed after "
                        + MAX_SYNTHESIS_CORRECTIONS
                        + " corrections — last error: " + validationError);
                log.warn("Zaphod id='{}' synthesizer budget exhausted: {}", process.getId(), validationError);
                return;
            }

            // Persist the synthesis markdown as a draft document
            // under the per-process drafts namespace — BATCH only.
            // SESSION writes no draft documents: the user sits in
            // the chat, the ASSISTANT reply is the delivery, and the
            // heads' own process histories carry the per-head audit
            // (planning/archive/zaphod-session-mode.md §5).
            String outputPath = DRAFTS_PREFIX + process.getId() + "/synthesis.md";
            if (!session) {
                try {
                    writeDraftDocument(process, outputPath, parsed.synthesisMarkdown(), parsed.title());
                } catch (RuntimeException e) {
                    // Persist failure — keep the synthesis in-state so
                    // the user can still see it via the parent-summary,
                    // but mark the run failed because the document
                    // contract is broken.
                    state.setSynthesis(parsed.synthesisMarkdown());
                    state.setSynthesisTitle(parsed.title());
                    state.setSynthesisSummary(parsed.summary());
                    state.setStatus(ZaphodStatus.FAILED);
                    state.setFailureReason("Synthesizer produced output but "
                            + "document write to '" + outputPath + "' failed: "
                            + e.getMessage());
                    log.warn(
                            "Zaphod id='{}' synthesis-doc write failed at '{}': {}",
                            process.getId(),
                            outputPath,
                            e.toString());
                    return;
                }
                state.setSynthesisDocumentPath(outputPath);
            }

            state.setSynthesis(parsed.synthesisMarkdown());
            state.setSynthesisTitle(parsed.title());
            state.setSynthesisSummary(parsed.summary());
            state.setStatus(ZaphodStatus.DONE);

            // Persist the FULL synthesis as the ASSISTANT chat message
            // so Arthur's RELAY hands the user the complete consolidated
            // answer in one go — not a summary with a path the user has
            // to open. The document copy (above) stays as an audit
            // asset; the chat is the primary output channel.
            StringBuilder reply = new StringBuilder();
            reply.append("**").append(parsed.title()).append("**\n\n").append(parsed.synthesisMarkdown());
            if (!session) {
                // Draft-path footer only where a draft exists — a
                // SESSION reply must not link a file that was never
                // written.
                reply.append("\n\n---\n_Synthesis saved under `")
                        .append(outputPath)
                        .append("`._");
            }
            ChatMessageDocument assistantReply = ChatMessageDocument.builder()
                    .tenantId(process.getTenantId())
                    .sessionId(process.getSessionId())
                    .thinkProcessId(process.getId())
                    .role(ChatRole.ASSISTANT)
                    .content(reply.toString())
                    .createdAt(java.time.Instant.now())
                    .build();
            chatMessageService.append(assistantReply);

            log.info(
                    "Zaphod id='{}' synthesis done — {} chars markdown, " + "persisted at '{}'",
                    process.getId(),
                    parsed.synthesisMarkdown().length(),
                    outputPath);
        } catch (RuntimeException e) {
            state.setStatus(ZaphodStatus.FAILED);
            state.setFailureReason("Synthesizer failed: " + e.getMessage());
            log.warn("Zaphod id='{}' synthesis failed: {}", process.getId(), e.toString());
        }
    }

    /**
     * Strict JSON-object parse for the synthesizer reply. Required
     * fields: title (non-blank string), summary (non-blank), and
     * synthesisMarkdown (non-blank). Tolerates incidental prose
     * outside the braces by extracting the first balanced JSON
     * object — same shape Slart's FRAMING/PROPOSING parsers use.
     */
    private SynthesisResult parseSynthesisJson(String raw) {
        String jsonOnly = extractFirstJsonObject(raw);
        if (jsonOnly == null) {
            throw new IllegalStateException("no JSON object found in synthesizer reply");
        }
        Map<String, Object> root;
        try {
            @SuppressWarnings("unchecked")
            Map<String, Object> parsed = objectMapper.readValue(jsonOnly, Map.class);
            root = parsed;
        } catch (RuntimeException e) {
            throw new IllegalStateException("JSON parse error: " + e.getMessage(), e);
        }
        String title = requireSynthesisString(root, "title");
        String summary = requireSynthesisString(root, "summary");
        String markdown = requireSynthesisString(root, "synthesisMarkdown");
        // Defensive: refuse pseudo-tool-call bodies that some LLMs
        // produce despite the explicit "no doc_*" instruction.
        if (markdown.startsWith("doc_write(") || markdown.startsWith("doc_create_kind(")) {
            throw new IllegalStateException("synthesisMarkdown begins with a pseudo-tool-call — "
                    + "emit pure markdown text, no `doc_*(...)` syntax");
        }
        return new SynthesisResult(title, summary, markdown);
    }

    private static String requireSynthesisString(Map<String, Object> root, String key) {
        Object v = root.get(key);
        if (!(v instanceof String s) || s.isBlank()) {
            throw new IllegalStateException("required field '" + key + "' missing or blank");
        }
        return s.trim();
    }

    private static @org.jspecify.annotations.Nullable String extractFirstJsonObject(String raw) {
        if (raw == null) return null;
        int start = raw.indexOf('{');
        if (start < 0) return null;
        int depth = 0;
        boolean inString = false;
        boolean escape = false;
        for (int i = start; i < raw.length(); i++) {
            char c = raw.charAt(i);
            if (escape) {
                escape = false;
                continue;
            }
            if (inString) {
                if (c == '\\') escape = true;
                else if (c == '"') inString = false;
                continue;
            }
            if (c == '"') {
                inString = true;
                continue;
            }
            if (c == '{') depth++;
            else if (c == '}') {
                depth--;
                if (depth == 0) return raw.substring(start, i + 1);
            }
        }
        return null;
    }

    private record SynthesisResult(String title, String summary, String synthesisMarkdown) {}

    /**
     * Persists one draft document under
     * {@code _zaphod-drafts/<processId>/} via the
     * {@link de.mhus.vance.shared.document.DocumentService}.
     * Upserts — if the same process re-runs (recovery, restart),
     * the draft is overwritten in place. Same find-or-update
     * pattern Vogon uses for its phase drafts.
     */
    private void writeDraftDocument(ThinkProcessDocument process, String path, String content, String title) {
        String tenantId = process.getTenantId();
        String projectId = process.getProjectId();
        java.util.Optional<de.mhus.vance.shared.document.DocumentDocument> existing =
                documentService.findByPath(tenantId, projectId, path);
        if (existing.isPresent()) {
            documentService.update(
                    existing.get().getId(),
                    title, /*tags*/
                    null,
                    content, /*newPath*/
                    null,
                    de.mhus.vance.shared.permission.WriteActor.SYSTEM);
        } else {
            documentService.createText(
                    tenantId,
                    projectId,
                    path,
                    title,
                    java.util.List.of("council", "draft"),
                    content,
                    "zaphod:" + process.getId(),
                    de.mhus.vance.shared.permission.WriteActor.SYSTEM);
        }
    }

    /**
     * Pushes the consolidated council/debate synthesis as a REPLY to
     * the parent before the lifecycle DONE transition. Idempotent
     * guard via {@link ZaphodState#isReplyEmitted()} — the runTurn
     * task can re-enter when the lane scheduler queues a follow-up
     * after closeProcess; without the guard the parent would receive
     * two duplicate REPLYs.
     */
    private void emitFinalReply(ThinkProcessDocument process, ThinkEngineContext ctx, ZaphodState state) {
        if (process.getParentProcessId() == null || process.getParentProcessId().isBlank()) {
            return;
        }
        if (state.isReplyEmitted()) {
            return;
        }
        try {
            ParentReport report = summarizeForParent(process, ProcessEventType.DONE);
            String body = report == null ? null : report.humanSummary();
            if (body == null || body.isBlank()) {
                return;
            }
            ctx.emitReply(body, /*inResponseToAt*/ null, report.payload());
            state.setReplyEmitted(true);
            persistState(process, state);
        } catch (RuntimeException e) {
            log.warn("Zaphod id='{}' emitFinalReply failed: {}", process.getId(), e.toString());
        }
    }

    /**
     * BATCH councils otherwise close silently when the synthesizer gives up
     * ({@code CloseReason.STALE}): the user is left with a dead process and
     * only the head replies in the drafts folder — observed 2026-09-28, where
     * the user reported "system fehler" while the heads' material sat unread.
     * Send the failure as the turn's result so the parent chat and the user
     * learn what happened and where the material is. SESSION councils report
     * through {@code finishSessionTurn} instead.
     */
    private void emitFailureNote(ThinkProcessDocument process, ThinkEngineContext ctx, ZaphodState state) {
        if (process.getParentProcessId() == null || process.getParentProcessId().isBlank()) {
            return;
        }
        if (state.isReplyEmitted()) {
            return;
        }
        try {
            String reason = state.getFailureReason() == null ? "unknown error" : state.getFailureReason();
            ctx.emitReply("The council synthesis failed — "
                    + reason
                    + "\n\nThe individual perspectives are saved under `"
                    + DRAFTS_PREFIX
                    + process.getId()
                    + "/`.");
            state.setReplyEmitted(true);
            persistState(process, state);
        } catch (RuntimeException e) {
            log.warn("Zaphod id='{}' emitFailureNote failed: {}", process.getId(), e.toString());
        }
    }

    // ──────────────────── summarizeForParent ────────────────────

    @Override
    public ParentReport summarizeForParent(ThinkProcessDocument process, ProcessEventType eventType) {
        ZaphodState state;
        try {
            state = loadState(process);
        } catch (RuntimeException e) {
            return ParentReport.of("Zaphod process " + process.getId() + " status="
                    + eventType.name().toLowerCase());
        }
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("eventType", eventType.name());
        payload.put(
                "pattern",
                state.getPattern() == null ? null : state.getPattern().name());
        payload.put("currentRound", state.getCurrentRound() + 1);
        payload.put("maxRounds", state.getMaxRounds());
        payload.put("consensusReached", state.isConsensusReached());
        payload.put("consensusReason", state.getConsensusReason());
        List<Map<String, Object>> headEntries = new ArrayList<>();
        int repliedThisRound = 0;
        for (ZaphodHead h : state.getHeads()) {
            Map<String, Object> entry = new LinkedHashMap<>();
            entry.put("name", h.getName());
            entry.put("status", h.getStatus() == null ? null : h.getStatus().name());
            entry.put("replyCount", h.getReplies() == null ? 0 : h.getReplies().size());
            headEntries.add(entry);
            // "replied for this round" — used for the in-progress
            // message below. During debate intermediate rounds a head's
            // status is RUNNING (worker stays alive); the reliable
            // indicator is whether replies.size() > currentRound.
            if (h.getReplies() != null && h.getReplies().size() > state.getCurrentRound()) {
                repliedThisRound++;
            }
        }
        payload.put("heads", headEntries);
        payload.put(
                "synthesisChars",
                state.getSynthesis() == null ? 0 : state.getSynthesis().length());
        payload.put("synthesisTitle", state.getSynthesisTitle());
        payload.put("synthesisSummary", state.getSynthesisSummary());
        payload.put("synthesisDocumentPath", state.getSynthesisDocumentPath());

        String patternLabel = state.getPattern() == null
                ? "process"
                : state.getPattern().name().toLowerCase(java.util.Locale.ROOT);

        if (state.getStatus() == ZaphodStatus.DONE && state.getSynthesis() != null) {
            // Parent-facing chat reply: the FULL consolidated synthesis
            // so Arthur's RELAY hands it back to the user directly. The
            // document persistence (above) is an audit asset, not the
            // primary delivery channel. The user asked a question; the
            // user gets the answer inline.
            StringBuilder reply = new StringBuilder();
            if (state.getSynthesisTitle() != null) {
                reply.append("**").append(state.getSynthesisTitle()).append("**\n\n");
            }
            reply.append(state.getSynthesis());
            if (state.getSynthesisDocumentPath() != null) {
                reply.append("\n\n---\n_Synthesis saved under `")
                        .append(state.getSynthesisDocumentPath())
                        .append("`._");
            }
            return new ParentReport(reply.toString().trim(), payload);
        }
        if (state.getStatus() == ZaphodStatus.FAILED) {
            return new ParentReport(
                    "Zaphod " + patternLabel + " failed: "
                            + (state.getFailureReason() == null ? "unknown reason" : state.getFailureReason()),
                    payload);
        }
        StringBuilder progress = new StringBuilder();
        progress.append("Zaphod ").append(patternLabel).append(" in progress");
        if (state.getPattern() == ZaphodPattern.DEBATE) {
            progress.append(" (round ")
                    .append(state.getCurrentRound() + 1)
                    .append("/")
                    .append(state.getMaxRounds())
                    .append(", ");
        } else {
            progress.append(" (");
        }
        progress.append(repliedThisRound)
                .append("/")
                .append(state.getHeads().size())
                .append(" heads done in this round)");
        return new ParentReport(progress.toString(), payload);
    }

    // ──────────────────── State construction ────────────────────

    @SuppressWarnings("unchecked")
    private ZaphodState buildInitialState(ThinkProcessDocument process) {
        Map<String, Object> p = process.getEngineParams() == null ? new LinkedHashMap<>() : process.getEngineParams();
        // Pattern.
        Object patternRaw = p.get(PATTERN_KEY);
        ZaphodPattern pattern;
        if (patternRaw == null) {
            throw new IllegalStateException(
                    "Zaphod.start requires engineParams.pattern — id='" + process.getId() + "'");
        }
        try {
            pattern = ZaphodPattern.valueOf(String.valueOf(patternRaw).trim().toUpperCase());
        } catch (IllegalArgumentException e) {
            throw new IllegalStateException(
                    "Zaphod: unknown pattern '" + patternRaw + "' (supported: COUNCIL, DEBATE)", e);
        }
        if (pattern != ZaphodPattern.COUNCIL && pattern != ZaphodPattern.DEBATE) {
            throw new IllegalStateException("Zaphod currently supports only COUNCIL and DEBATE; got " + pattern);
        }
        // Heads.
        Object headsRaw = p.get(HEADS_KEY);
        if (!(headsRaw instanceof List<?> headList) || headList.isEmpty()) {
            throw new IllegalStateException("Zaphod.start requires engineParams.heads (non-empty list)");
        }
        if (pattern == ZaphodPattern.DEBATE && headList.size() < MIN_DEBATE_HEADS) {
            throw new IllegalStateException(
                    "Zaphod debate requires at least " + MIN_DEBATE_HEADS + " heads; got " + headList.size());
        }
        if (headList.size() > MAX_HEADS) {
            log.warn(
                    "Zaphod id='{}' heads={} exceeds soft-cap {} — truncating",
                    process.getId(),
                    headList.size(),
                    MAX_HEADS);
        }
        List<ZaphodHead> heads = new ArrayList<>();
        Set<String> seenNames = new LinkedHashSet<>();
        int limit = Math.min(headList.size(), MAX_HEADS);
        for (int i = 0; i < limit; i++) {
            Object entry = headList.get(i);
            if (!(entry instanceof Map<?, ?> m)) {
                throw new IllegalStateException("Zaphod heads[" + i + "] is not a map");
            }
            Map<String, Object> spec = stringMap((Map<String, Object>) m);
            String name = stringOrThrow(spec, "name", "heads[" + i + "].name");
            String recipe = stringOrThrow(spec, "recipe", "heads[" + i + "].recipe");
            if (!seenNames.add(name)) {
                throw new IllegalStateException("Zaphod heads must have unique names — duplicate: '" + name + "'");
            }
            String persona = optString(spec.get("persona"));
            heads.add(ZaphodHead.builder()
                    .name(name)
                    .recipe(recipe)
                    .persona(persona)
                    .status(HeadStatus.PENDING)
                    .replies(new ArrayList<>())
                    .build());
        }
        // maxRounds — only meaningful for debate. Council forces 1.
        int maxRounds = parseMaxRounds(p, pattern, process.getId());

        // Synthesizer prompt (optional).
        String synthesizerPrompt = optString(p.get(SYNTHESIS_PROMPT_KEY));

        return ZaphodState.builder()
                .pattern(pattern)
                .heads(heads)
                .currentHeadIndex(0)
                .currentRound(0)
                .maxRounds(maxRounds)
                .consensusReached(false)
                .turnIndex(0)
                .synthesizerPrompt(synthesizerPrompt)
                .status(ZaphodStatus.SPAWNING)
                .build();
    }

    private int parseMaxRounds(Map<String, Object> p, ZaphodPattern pattern, String processId) {
        if (pattern == ZaphodPattern.COUNCIL) {
            return 1;
        }
        Object raw = p.get(MAX_ROUNDS_KEY);
        if (raw == null) {
            return DEFAULT_MAX_ROUNDS;
        }
        int value;
        if (raw instanceof Number n) {
            value = n.intValue();
        } else {
            try {
                value = Integer.parseInt(String.valueOf(raw).trim());
            } catch (NumberFormatException e) {
                throw new IllegalStateException(
                        "Zaphod id='" + processId + "' params.maxRounds='" + raw + "' is not an integer", e);
            }
        }
        if (value < 1) {
            throw new IllegalStateException(
                    "Zaphod id='" + processId + "' params.maxRounds=" + value + " must be >= 1");
        }
        if (value > MAX_ROUNDS_HARD_CAP) {
            log.warn(
                    "Zaphod id='{}' maxRounds={} exceeds hard cap {} — clamping",
                    processId,
                    value,
                    MAX_ROUNDS_HARD_CAP);
            return MAX_ROUNDS_HARD_CAP;
        }
        return value;
    }

    // ──────────────────── State persistence ────────────────────

    @SuppressWarnings("unchecked")
    private ZaphodState loadState(ThinkProcessDocument process) {
        Map<String, Object> p = process.getEngineParams();
        if (p == null) return ZaphodState.builder().build();
        Object raw = p.get(STATE_KEY);
        if (raw == null) return ZaphodState.builder().build();
        ZaphodState state = objectMapper.convertValue(raw, ZaphodState.class);
        // Normalise fields that a persisted pre-session-mode state
        // lacks: Jackson 3 deserialises via the all-args creator, so
        // absent keys arrive as null (the reason turnIndex is a
        // nullable Integer). Without this, a mid-run batch council
        // resumed after the deploy would crash on the null mode.
        if (state.getMode() == null) {
            state.setMode(ZaphodMode.BATCH);
        }
        if (state.getTurnIndex() == null) {
            state.setTurnIndex(0);
        }
        return state;
    }

    @SuppressWarnings("unchecked")
    private void persistState(ThinkProcessDocument process, ZaphodState state) {
        Map<String, Object> p = process.getEngineParams() == null ? new LinkedHashMap<>() : process.getEngineParams();
        Map<String, Object> serialized = objectMapper.convertValue(state, Map.class);
        p.put(STATE_KEY, serialized);
        process.setEngineParams(p);
        thinkProcessService.replaceEngineParams(process.getId(), p);
    }

    private static @Nullable String paramString(ThinkProcessDocument process, String key, @Nullable String fallback) {
        Map<String, Object> p = process.getEngineParams();
        Object v = p == null ? null : p.get(key);
        return v instanceof String s && !s.isBlank() ? s : fallback;
    }

    // ──────────────────── Map helpers ────────────────────

    private static String stringOrThrow(Map<String, Object> spec, String key, String trail) {
        Object raw = spec.get(key);
        if (!(raw instanceof String s) || s.isBlank()) {
            throw new IllegalStateException(trail + " is required and must be a non-empty string");
        }
        return s;
    }

    private static @Nullable String optString(@Nullable Object raw) {
        return raw instanceof String s && !s.isBlank() ? s : null;
    }

    private static Map<String, Object> stringMap(Map<String, Object> raw) {
        Map<String, Object> out = new LinkedHashMap<>();
        for (Map.Entry<String, Object> e : raw.entrySet()) {
            out.put(String.valueOf(e.getKey()), e.getValue());
        }
        return out;
    }
}
