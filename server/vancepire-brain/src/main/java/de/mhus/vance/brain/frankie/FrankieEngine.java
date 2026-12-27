package de.mhus.vance.brain.frankie;

import de.mhus.vance.api.chat.ChatMessageChunkData;
import de.mhus.vance.api.chat.ChatRole;
import de.mhus.vance.api.thinkprocess.CloseReason;
import de.mhus.vance.api.thinkprocess.ThinkProcessStatus;
import de.mhus.vance.api.thinkprocess.TodoItem;
import de.mhus.vance.api.thinkprocess.TodoStatus;
import de.mhus.vance.api.ws.MessageType;
import de.mhus.vance.brain.ai.AiChat;
import de.mhus.vance.brain.ai.AiChatConfig;
import de.mhus.vance.brain.ai.AiChatException;
import de.mhus.vance.brain.ai.EngineChatFactory;
import de.mhus.vance.brain.ai.ModelCatalog;
import de.mhus.vance.brain.ai.ModelInfo;
import de.mhus.vance.brain.ai.StreamedReply;
import de.mhus.vance.brain.ai.VanceSystemMessage;
import de.mhus.vance.brain.ai.attachment.AttachedUserMessageComposer;
import de.mhus.vance.brain.events.ChunkBatcher;
import de.mhus.vance.brain.events.ClientEventPublisher;
import de.mhus.vance.brain.events.StreamingProperties;
import de.mhus.vance.brain.memory.CompactionResult;
import de.mhus.vance.brain.memory.MemoryCompactionService;
import de.mhus.vance.brain.memory.MemoryContextLoader;
import de.mhus.vance.brain.progress.LlmCallTracker;
import de.mhus.vance.brain.prompt.ClientTurnContextResolver;
import de.mhus.vance.brain.prompt.PromptContextBuilder;
import de.mhus.vance.brain.skill.ResolvedSkill;
import de.mhus.vance.brain.skill.SkillPromptComposer;
import de.mhus.vance.brain.skill.SkillResolver;
import de.mhus.vance.brain.skill.SkillScopeContext;
import de.mhus.vance.brain.skill.UnknownSkillException;
import de.mhus.vance.brain.thinkengine.EnginePromptResolver;
import de.mhus.vance.brain.thinkengine.MidTurnPickup;
import de.mhus.vance.brain.thinkengine.SteerMessage;
import de.mhus.vance.brain.thinkengine.SystemPromptComposer;
import de.mhus.vance.brain.thinkengine.ThinkEngine;
import de.mhus.vance.brain.thinkengine.ThinkEngineContext;
import de.mhus.vance.brain.thinkengine.action.ReasoningExtractor;
import de.mhus.vance.brain.thinkengine.action.ThinkStreamSplitter;
import de.mhus.vance.brain.tools.ContextToolsApi;
import de.mhus.vance.brain.tools.ToolErrorPayload;
import de.mhus.vance.shared.chat.ChatMessageDocument;
import de.mhus.vance.shared.chat.ChatMessageService;
import de.mhus.vance.shared.session.SessionDocument;
import de.mhus.vance.shared.session.SessionService;
import de.mhus.vance.shared.skill.ActiveSkillRefEmbedded;
import de.mhus.vance.shared.thinkprocess.ThinkProcessDocument;
import de.mhus.vance.shared.thinkprocess.ThinkProcessService;
import de.mhus.vance.toolpack.ToolException;
import dev.langchain4j.agent.tool.ToolExecutionRequest;
import dev.langchain4j.agent.tool.ToolSpecification;
import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.data.message.ChatMessage;
import dev.langchain4j.data.message.SystemMessage;
import dev.langchain4j.data.message.ToolExecutionResultMessage;
import dev.langchain4j.data.message.UserMessage;
import dev.langchain4j.model.chat.request.ChatRequest;
import dev.langchain4j.model.chat.response.ChatResponse;
import dev.langchain4j.model.chat.response.PartialThinking;
import dev.langchain4j.model.chat.response.StreamingChatResponseHandler;
import java.time.Instant;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.Consumer;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.jspecify.annotations.Nullable;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.stereotype.Component;
import tools.jackson.databind.ObjectMapper;

/**
 * Frankie — focused-worker engine. Pi-style loop: drain inbox →
 * LLM → execute tool calls → repeat until one of four stop paths
 * fires.
 *
 * <h2>Stop paths (hardcoded, no recipe config)</h2>
 * <ol>
 *   <li><b>Natural stop</b> — LLM responds with no tool calls; its
 *       text is the final answer, process closes {@code DONE}.</li>
 *   <li><b>Tool-driven terminate</b> — a tool result carries
 *       {@code "_terminate": true}; loop exits after the current
 *       batch, process closes {@code DONE}.</li>
 *   <li><b>External interrupt</b> — process status is set to
 *       {@code SUSPENDED} or {@code CLOSED} from outside (UI
 *       Stop button, Arthur's {@code ProcessStopTool}, session
 *       suspend cascade, lane-kill); the loop exits at the next
 *       turn boundary.</li>
 *   <li><b>Safety nets</b> — wallclock budget exceeded
 *       ({@code vance.frankie.maxWallclockMinutes}) or N
 *       consecutive identical tool-call batches detected
 *       ({@code vance.frankie.idleStuckThreshold}); process moves
 *       to {@code BLOCKED}.</li>
 * </ol>
 *
 * <p>No {@code maxIterations} cap — Frankie is endless-by-design.
 *
 * <p><b>This class is subclassed.</b>
 * {@link de.mhus.vance.brain.trillian.TrillianWorkerEngine} runs the
 * per-task workers of a Trillian on this loop and overrides exactly one
 * thing — {@link #onWorkerTerminate}, so a worker that asked a question
 * parks instead of closing. Two consequences for anyone changing this
 * file: the constructor is part of that subclass's compile (a new
 * dependency has to be threaded through there too, which the compiler
 * will say loudly), and the turn loop is shared, so a change to how
 * turns start, iterate or exit lands in Trillian's workers as well. If
 * you need a second point where the two should differ, add a protected
 * seam rather than a Trillian-shaped branch here — this engine knows
 * nothing about Trillian and should stay that way.
 *
 * <p>See {@code planning/archive/frankie-engine.md} and
 * {@code planning/archive/agent-stop-conditions.md}.
 */
@Component
@EnableConfigurationProperties(FrankieProperties.class)
@RequiredArgsConstructor
@Slf4j
public class FrankieEngine implements ThinkEngine {

    public static final String NAME = "frankie";
    public static final String VERSION = "0.5.0";

    /**
     * Safety-net ceiling for a single LLM streaming call. An untimed
     * {@code done.get()} would block the lane forever if the provider never
     * fires {@code onCompleteResponse}/{@code onError}, and none of the four
     * Frankie stop-paths (checked only at loop head) could interrupt it.
     * Generous — bounds only a stall (code-review Phase 2).
     */
    private static final long STREAM_TIMEOUT_MINUTES = 20;

    /**
     * Frankie's core: the shared worker core
     * ({@link de.mhus.vance.brain.thinkengine.WorkerEngineTools#CORE} — Frankie
     * is a worker like Ford) plus the plan tools only Frankie has. This is the
     * manifest; every other tool released for workers joins per turn through
     * {@link #toolPoolLabels()} as deferred. Without a core Frankie would put
     * the full tenant tool buffet (~130 schemas, ~35k input tokens) into
     * every turn.
     */
    private static final Set<String> ENGINE_DEFAULT_TOOLS;

    static {
        java.util.LinkedHashSet<String> base =
                new java.util.LinkedHashSet<>(de.mhus.vance.brain.thinkengine.WorkerEngineTools.CORE);
        // Plan-tracking (reduced Plan-Mode variant — see
        // specification/frankie-engine.md §9). CRUD over
        // ThinkProcessDocument.todos: server-assigned IDs on create,
        // per-item partial mutate on update (auto-clears when every
        // item is COMPLETED), id-list on remove. All three emit
        // todos-updated WebSocket notifications through the
        // PlanModeEventEmitter so Foot / Web-UI render the TodoList
        // engine-agnostically.
        base.add("todo_create");
        base.add("todo_update");
        base.add("todo_remove");
        ENGINE_DEFAULT_TOOLS = java.util.Collections.unmodifiableSet(base);
    }

    /**
     * Document cascade path for the engine-default system prompt.
     * Recipe param {@code promptDocument} can override the path; the
     * recipe's {@code promptPrefix} is then overlaid by
     * {@link SystemPromptComposer}.
     */
    private static final String DEFAULT_PROMPT_PATH = "_vance/prompts/frankie-prompt.md";

    /**
     * Surfaced as the assistant message when the LLM returns neither
     * text nor tool calls and the stream ended on its own terms — a
     * model-side collapse, not a clean natural stop. Without this
     * message the user just sees the turn stall silently and has no
     * clue the worker bailed. The output-cap variant is worded
     * separately, see
     * {@link StreamedReply#emptyReplyMessage(String, String)}.
     */
    private static final String MODEL_COLLAPSE_MESSAGE =
            "_The model returned an empty response (no text, no tool call) "
                    + "even after automatic retries — a transient provider "
                    + "glitch or a model-side collapse. Try again, or switch "
                    + "the model. The worker stays BLOCKED until the next "
                    + "input._";

    /**
     * Appended to the shared output-cap diagnosis so it carries the same
     * "where did my turn go" hint {@link #MODEL_COLLAPSE_MESSAGE} does.
     */
    private static final String WORKER_PARKED_NOTE = "The worker stays BLOCKED until the next input.";

    /**
     * Last-resort hardcoded system prompt — used only when neither the
     * document cascade nor a recipe-supplied prompt resolve. Keep tiny
     * on purpose so a misconfigured spawn still produces a coherent
     * (if generic) worker rather than an unprompted LLM.
     */
    private static final String ENGINE_FALLBACK_PROMPT =
            "You are Frankie, a focused worker. Drive the task in multiple turns "
                    + "using the available tools, then stop. When you have a final "
                    + "answer, reply with plain text and no tool call — that ends "
                    + "the loop. Use the recipe's task-complete tool (if any) for "
                    + "explicit structured completion.";

    private final ThinkProcessService thinkProcessService;
    private final FrankieProperties properties;
    private final EngineChatFactory engineChatFactory;
    private final LlmCallTracker llmCallTracker;
    private final StreamingProperties streamingProperties;
    private final ObjectMapper objectMapper;
    private final EnginePromptResolver enginePromptResolver;
    private final SystemPromptComposer systemPromptComposer;
    private final SkillResolver skillResolver;
    private final SkillPromptComposer skillPromptComposer;
    private final de.mhus.vance.brain.skill.SkillTurnSupport skillTurnSupport;
    private final SessionService sessionService;
    private final de.mhus.vance.brain.context.PromptDateContextResolver promptDateContextResolver;
    private final de.mhus.vance.brain.prompt.ScratchpadPromptContributor scratchpadPromptContributor;
    private final MemoryContextLoader memoryContextLoader;
    private final ModelCatalog modelCatalog;
    private final MemoryCompactionService memoryCompactionService;
    private final de.mhus.vance.brain.thinkengine.TurnContextHandlerRegistry turnContextHandlers;
    private final de.mhus.vance.brain.guard.ShootyGuardService guardService;
    private final AttachedUserMessageComposer attachedUserMessageComposer;
    private final ClientTurnContextResolver clientTurnContextResolver;
    /**
     * Word activation (skills.md §4g): skills on the {@code trigger} level
     * fire one-shot on the fresh user input, before the turn's skills are
     * resolved — same hook Ford and Arthur run.
     */
    private final de.mhus.vance.brain.skill.SkillTriggerMatcher skillTriggerMatcher;

    // ──────────────────── Metadata ────────────────────

    @Override
    public boolean supportsDeferredTools() {
        return true;
    }

    @Override
    public String name() {
        return NAME;
    }

    @Override
    public String title() {
        return "Frankie (Focused Worker)";
    }

    @Override
    public String description() {
        return "Pi-style focused worker — drain, LLM, tools, repeat until done. " + "First validating recipe: coding.";
    }

    @Override
    public String version() {
        return VERSION;
    }

    @Override
    public Set<String> allowedTools() {
        return ENGINE_DEFAULT_TOOLS;
    }

    /** Tools released for workers by label, deferred on top of the core. */
    @Override
    public Set<String> toolPoolLabels() {
        return de.mhus.vance.brain.thinkengine.WorkerEngineTools.POOL_LABELS;
    }

    // ──────────────────── Lifecycle ────────────────────

    @Override
    public void start(ThinkProcessDocument process, ThinkEngineContext ctx) {
        log.info(
                "Frankie.start tenant='{}' session='{}' id='{}'",
                process.getTenantId(),
                process.getSessionId(),
                process.getId());
        thinkProcessService.updateStatus(process.getId(), ThinkProcessStatus.IDLE);
    }

    @Override
    public void resume(ThinkProcessDocument process, ThinkEngineContext ctx) {
        log.debug("Frankie.resume id='{}'", process.getId());
        thinkProcessService.updateStatus(process.getId(), ThinkProcessStatus.IDLE);
    }

    @Override
    public void suspend(ThinkProcessDocument process, ThinkEngineContext ctx) {
        log.debug("Frankie.suspend id='{}'", process.getId());
        thinkProcessService.updateStatus(process.getId(), ThinkProcessStatus.SUSPENDED);
    }

    @Override
    public void steer(ThinkProcessDocument process, ThinkEngineContext ctx, SteerMessage message) {
        // Defer to runTurn — it will drain whatever else is in the inbox.
        runTurn(process, ctx);
    }

    @Override
    public void stop(ThinkProcessDocument process, ThinkEngineContext ctx) {
        log.info("Frankie.stop id='{}'", process.getId());
        thinkProcessService.closeProcess(process.getId(), CloseReason.STOPPED);
    }

    // ──────────────────── Loop ────────────────────

    /**
     * Pi-style loop. Wakes whenever the inbox gets fresh material;
     * iterates LLM → tools → LLM until one of the stop paths fires.
     * Each iteration checks for an external interrupt first so a
     * STOP request from outside is honoured promptly.
     *
     * <p>Lifecycle matrix:
     * <pre>
     *   Stop path                | Worker (has parent)     | Session-primary
     *   -------------------------+-------------------------+----------------
     *   Natural stop             | IDLE  (await steer)     | IDLE (await user)
     *   Tool-terminate           | CLOSED + DONE           | IDLE (signal, no close)
     *   External interrupt       | already set externally  | same
     *   Wallclock / idle-stuck   | BLOCKED                 | same
     * </pre>
     * The single branching point is {@code _terminate}: workers close
     * out so the parent's delegation pointer can release; session-
     * primary processes stay alive because the user is still talking
     * to them.
     */
    /** Recipe param narrowing the per-turn wallclock budget. */
    public static final String PARAM_MAX_WALLCLOCK_MINUTES = "maxWallclockMinutes";

    @Override
    public void runTurn(ThinkProcessDocument process, ThinkEngineContext ctx) {
        // Wallclock budget is per-turn, not per-process-lifetime. Resuming
        // a session that's been idle for a day must not trip the safety
        // net on its first re-steer just because the process was created
        // long ago — the FrankieEngine.runTurn invocation is the unit we
        // want to bound.
        long startMs = System.currentTimeMillis();
        long deadlineMs = startMs + (long) wallclockMinutes(process) * 60_000L;
        boolean isWorker = process.getParentProcessId() != null
                && !process.getParentProcessId().isBlank();

        // Every inbox append schedules its own lane-turn, but one turn drains
        // the whole queue — the turns queued behind it find nothing. Running
        // the LLM anyway replays the transcript ending on our own reply, and
        // the model answers itself ("standing by…") once per stale wake-up.
        // Nothing new → no turn, status untouched (same contract as Ford).
        List<SteerMessage> drained = ctx.drainPending();
        if (drained.isEmpty()) {
            log.debug("Frankie id='{}' woken with empty inbox — no turn", process.getId());
            return;
        }

        thinkProcessService.updateStatus(process.getId(), ThinkProcessStatus.RUNNING);
        // Exit status to write in finally — null means "leave alone"
        // (status already set externally, or the engine has closed
        // the process itself).
        ThinkProcessStatus exitStatus = ThinkProcessStatus.IDLE;
        try {
            // 1) Persist user input from inbox, collect non-UCI items as turn-local extras.
            ChatMessageService chatLog = ctx.chatMessageService();
            // START-point guards fire per genuine user turn, before prompt
            // assembly — a start guard that activates a skill puts it into
            // this very turn. The combined anchor resets the guard
            // budget/loop scratch first (shooty.md §2.2); fail-open,
            // guard-injected turns fire nothing.
            guardService.guardsOnTurnStart(process, drained);
            List<SteerMessage> extras = persistUserInputAndCollectExtras(process, chatLog, drained);
            // Word activation on the combined fresh user input — before the
            // active skills are resolved, so a triggered skill counts for
            // this very turn (same hook as Ford/Arthur).
            String userInput = drained.stream()
                    .filter(m -> m instanceof SteerMessage.UserChatInput)
                    .map(m -> ((SteerMessage.UserChatInput) m).content())
                    .filter(c -> c != null && !c.isBlank())
                    .collect(java.util.stream.Collectors.joining("\n"));
            if (!userInput.isBlank()) {
                skillTriggerMatcher.detectAndActivate(process, userInput);
            }

            // 2) Build the LLM bundle + initial message list.
            EngineChatFactory.EngineChatBundle bundle = engineChatFactory.forProcess(process, ctx, NAME);
            String modelAlias = bundle.primaryConfig().provider() + ":"
                    + bundle.primaryConfig().modelName();

            // Resolve recipe-pinned / Foot-activated skills (Layer 1+2)
            // through the user/project/tenant/bundled cascade. Skills add
            // both a prompt block (composed by SkillPromptComposer) and
            // tool entries (merged into the per-turn allow-set). No
            // auto-trigger was matched above, before this resolve. See
            // specification/skills.md §4g.
            List<ResolvedSkill> activeSkills = resolveActiveSkills(process);
            ContextToolsApi tools = ctx.tools().withAdditional(skillTurnSupport.turnTools(process, activeSkills));
            List<ToolSpecification> toolSpecs = tools.primaryAsLc4j();

            // Resolve model info before assembling the prompt — needed
            // for compaction triggers AND for tier-aware Pebble vars +
            // the current-date block in buildPromptMessages.
            ModelInfo modelInfo = modelCatalog.lookupOrDefault(
                    process.getTenantId(),
                    process.getProjectId(),
                    bundle.primaryConfig().providerInstance(),
                    bundle.primaryConfig().provider(),
                    bundle.primaryConfig().modelName());
            // Attachment context for this turn — the bound model decides
            // which content blocks an attachment may become (a model
            // without VISION cannot take an image). Built only when this
            // turn actually carries an attachment: resolving the wire
            // name throws for a provider outside the enum, and a turn
            // without attachments must not depend on that.
            AttachedUserMessageComposer.Context attachmentContext = anyAttachment(drained)
                    ? new AttachedUserMessageComposer.Context(
                            process.getTenantId(),
                            process.getProjectId(),
                            process.getId(),
                            bundle.primaryConfig().fullName(),
                            de.mhus.vance.brain.ai.ProviderType.requireWireName(
                                    bundle.primaryConfig().provider()),
                            modelInfo.capabilities())
                    : null;
            List<ChatMessage> messages = buildPromptMessages(
                    process,
                    chatLog,
                    extras,
                    drained,
                    activeSkills,
                    modelInfo,
                    attachmentContext,
                    tools,
                    java.util.Set.of());

            // Turn-start compaction: identical to Arthur/Eddie/Ford.
            // Trigger ratio uses outgoing prompt vs model context window;
            // SOFT/HARD/EMERGENCY thresholds from PrakProperties. Compacts
            // older chat history into an ARCHIVED_CHAT memory and rebuilds
            // the prompt when something was archived.
            CompactionResult cr0 =
                    memoryCompactionService.compactIfNeeded(process, bundle.primaryConfig(), messages, modelInfo);
            if (cr0.compacted()) {
                log.info(
                        "Frankie.turn id='{}' compaction (turn-start) ok: {} msgs → {} chars (memory='{}')",
                        process.getId(),
                        cr0.messagesCompacted(),
                        cr0.summaryChars(),
                        cr0.memoryId());
                messages = buildPromptMessages(
                        process,
                        chatLog,
                        extras,
                        drained,
                        activeSkills,
                        modelInfo,
                        attachmentContext,
                        tools,
                        java.util.Set.of());
            }

            // Context-scaled streaming timeout: rebuild the chat model with
            // the per-turn input-token estimate so a large coding context
            // gets a proportionally longer streaming budget instead of the
            // fixed 300s floor (which slow providers exceed on big prompts).
            // Floored at 300s in ModelInfo#scaledStreamTimeoutSeconds, so
            // this can only lengthen the budget. See planning/archive/shooty.md.
            int estInputTokens = memoryCompactionService.estimateTokens(messages);
            AiChat aiChat = engineChatFactory
                    .forProcess(
                            process,
                            ctx,
                            NAME,
                            de.mhus.vance.brain.ai.AiChatOptions.builder()
                                    .estInputTokens(estInputTokens)
                                    .build())
                    .chat();
            log.trace("Frankie id='{}' scaled stream timeout for est={} tokens", process.getId(), estInputTokens);
            // Anchor = index where the persisted-history prefix ends. The
            // Pi-style loop appends AiMessage replies + tool results past
            // this boundary in-memory only (Frankie persists only the
            // final assistant text on natural stop). Mid-loop compaction
            // rebuilds the anchored prefix from chatLog and re-attaches
            // the in-flight tail untouched, so open tool-call/result pairs
            // stay intact.
            int anchorSize = messages.size();
            // Input taken up mid-turn: turn-long view of the inbox, and the chat
            // entries that live in the in-flight tail instead of the prefix.
            List<SteerMessage> turnInbox = new ArrayList<>(drained);
            java.util.Set<String> midTurnHistoryIds = new java.util.HashSet<>();

            // 3) Pi-style loop — no max-iters, only natural / terminate / external / safety stops.
            Deque<String> recentToolHashes = new ArrayDeque<>(properties.getIdleStuckThreshold());

            // Track every tool the LLM actually invoked this turn. At
            // persist-time we check whether the whole set is mechanical
            // (todo_*, tool_list, manual_*, …) and stamp META_PRAK_SKIP
            // on the assistant message so the side-channel analyser
            // doesn't burn an LLM call on a no-content turn. The
            // collector lives outside the loop so it accumulates across
            // tool-call iterations, not just the last batch.
            java.util.Set<String> toolsThisTurn = new java.util.LinkedHashSet<>();

            // Progressive poll-throttle: consecutive status-only batches
            // back off (step, 2·step, … capped). Resets on real work.
            int consecutivePolls = 0;

            while (true) {
                // External interrupt — graceful exit between turns.
                // PAUSED is treated the same as SUSPENDED here: the
                // ProcessPauseHandler has flipped the status because
                // the user (or an upstream) pressed ESC / /pause, and
                // we want the lane to stop *before* the next LLM call
                // / tool batch instead of grinding through one more
                // round. The user's "I'm reconsidering" intent is the
                // whole point of the pause.
                ThinkProcessStatus current = readCurrentStatus(process);
                if (current == ThinkProcessStatus.SUSPENDED
                        || current == ThinkProcessStatus.PAUSED
                        || current == ThinkProcessStatus.CLOSED) {
                    log.info("Frankie id='{}' external interrupt (status={}) — exiting loop", process.getId(), current);
                    exitStatus = null;
                    return;
                }

                // Halt flag (ESC / stop). Some interrupt paths set the
                // out-of-band haltRequested flag without flipping the
                // status — checking status alone would then let a runaway
                // tool-loop grind on. Honour the flag here so ESC always
                // breaks the loop: clear it and park PAUSED so the user's
                // next message auto-resumes (ProcessSteerHandler).
                if (thinkProcessService.isHaltRequested(process.getId())) {
                    log.info("Frankie id='{}' halt requested — exiting loop (PAUSED)", process.getId());
                    thinkProcessService.clearHalt(process.getId());
                    exitStatus = ThinkProcessStatus.PAUSED;
                    return;
                }

                // Wallclock safety net. Strict ">" left a 1-ms window
                // where a hot-JVM iteration could beat the timer (visible
                // as a JIT-warmup flake of `wallclockExceeded_setsBlocked`
                // — the maxWallclockMinutes=0 boundary case trips at
                // currentTimeMillis == deadlineMs, not strictly after).
                // ">=" closes that window without changing semantics in
                // the normal non-zero-minute case.
                if (System.currentTimeMillis() >= deadlineMs) {
                    log.warn(
                            "Frankie id='{}' wallclock exceeded ({} min) — BLOCKED",
                            process.getId(),
                            properties.getMaxWallclockMinutes());
                    exitStatus = ThinkProcessStatus.BLOCKED;
                    return;
                }

                // Mid-loop compaction. As the LLM appends tool calls +
                // results past `anchorSize`, the prompt grows turn-local
                // without touching chatLog. The trigger runs on the full
                // outgoing list, so in-flight bloat counts towards the
                // ratio; the compactor itself archives only persisted
                // chat history. Detach the in-flight tail before the
                // rebuild and re-attach it afterwards so open tool-call
                // / tool-result pairs survive intact.
                CompactionResult cr =
                        memoryCompactionService.compactIfNeeded(process, bundle.primaryConfig(), messages, modelInfo);
                if (cr.compacted()) {
                    log.info(
                            "Frankie.turn id='{}' compaction (mid-loop) ok: {} msgs → {} chars (memory='{}')",
                            process.getId(),
                            cr.messagesCompacted(),
                            cr.summaryChars(),
                            cr.memoryId());
                    List<ChatMessage> inflightTail = new ArrayList<>(messages.subList(anchorSize, messages.size()));
                    messages = buildPromptMessages(
                            process,
                            chatLog,
                            extras,
                            drained,
                            activeSkills,
                            modelInfo,
                            attachmentContext,
                            tools,
                            midTurnHistoryIds);
                    anchorSize = messages.size();
                    messages.addAll(inflightTail);
                }

                // Active message queue: read before every model call. What
                // arrived is appended behind the anchor, so it survives a
                // compaction rebuild like the tool results do.
                if (MidTurnPickup.enabled(process) && ctx.hasPending()) {
                    messages.addAll(takeUpPending(
                            process, ctx, turnInbox, midTurnHistoryIds, bundle.primaryConfig(), modelInfo));
                    // A taken-up message may have activated a skill with tools.
                    ThinkProcessDocument fresh =
                            thinkProcessService.findById(process.getId()).orElse(process);
                    tools = ctx.tools()
                            .withAdditional(skillTurnSupport.turnTools(fresh, skillTurnSupport.resolveActive(fresh)));
                    toolSpecs = tools.primaryAsLc4j();
                }

                ChatRequest.Builder req =
                        ChatRequest.builder().messages(turnContextHandlers.apply(messages, ctx, process));
                if (!toolSpecs.isEmpty()) {
                    req.toolSpecifications(toolSpecs);
                }
                StreamedReply streamed = streamOneIteration(aiChat, req.build(), ctx, process, modelAlias, modelInfo);
                AiMessage reply = streamed.message();

                // Accumulate the model's reasoning across the turn's
                // iterations so persistAssistantReply can snapshot it into
                // the assistant message's `thinking` field (surfaced by
                // the client as "thoughts"). Only genuine reasoning —
                // reply.thinking() (reasoning_content) or <think> blocks —
                // never the free-text answer (see ReasoningExtractor).
                if (ctx.reasoning() != null) {
                    String captured = ReasoningExtractor.extract(reply);
                    if (!captured.isBlank()) {
                        ctx.reasoning().append(captured);
                    }
                }

                // Stop path: natural stop (no tool calls). Always
                // transition to IDLE — context stays alive for a
                // follow-up turn (parent's process_steer in worker
                // mode, user's next chat message in session-primary
                // mode). Explicit "done forever" only happens via
                // tool-terminate below.
                //
                // Edge case: empty LLM response. When the model returns
                // neither text nor tool calls the standard natural-stop path
                // would silently drop the turn (nothing persisted, user
                // sees no reply). Two distinct causes reach here:
                //
                //  * finish=LENGTH — the model burned its whole output-token
                //    budget before emitting anything visible, typically a
                //    reasoning model whose reasoning_content ate max_tokens.
                //    Deterministic; ResilientStreamingChatModel deliberately
                //    skips retries for it.
                //  * anything else — a transient provider glitch (notably
                //    Gemini returning a successful empty completion) or a
                //    model-side collapse, already retried upstream.
                //
                // Either way treat it as a stall: surface an assistant
                // message that names the actual cause so the user knows what
                // to change, and park BLOCKED so the attention is on the
                // broken state rather than looking ready for the next input.
                if (!reply.hasToolExecutionRequests()) {
                    String finalText = reply.text() == null ? "" : reply.text();
                    if (finalText.isBlank()) {
                        log.warn(
                                "Frankie id='{}' empty LLM response (no text, no tool calls) "
                                        + "finish={} maxOutputTokens={} — BLOCKED",
                                process.getId(),
                                streamed.finishReason(),
                                streamed.maxOutputTokens());
                        persistAssistantReply(
                                process,
                                chatLog,
                                ctx,
                                streamed.emptyReplyMessage(MODEL_COLLAPSE_MESSAGE, WORKER_PARKED_NOTE),
                                turnInbox,
                                tools,
                                toolsThisTurn);
                        exitStatus = ThinkProcessStatus.BLOCKED;
                        return;
                    }
                    persistAssistantReply(process, chatLog, ctx, finalText, turnInbox, tools, toolsThisTurn);
                    log.info(
                            "Frankie id='{}' natural stop — awaiting follow-up ({} chars)",
                            process.getId(),
                            finalText.length());
                    onNaturalStop(process, finalText);
                    // Judge the completion and, on fire, inject a
                    // follow-up prompt + schedule a turn so the worker
                    // continues. See planning/archive/shooty.md.
                    boolean guardFired = guardService
                            .evaluate(process, finalText, /*naturalStop*/ true)
                            .fired();
                    if (guardFired) {
                        log.info("Frankie id='{}' natural stop — completion guard fired, continuing", process.getId());
                    }
                    exitStatus = ThinkProcessStatus.IDLE;
                    return;
                }

                // Idle-stuck safety net (over consecutive batches).
                // Exempt status-polling batches: repeatedly polling
                // exec_status while a long background job (build / test
                // suite) is RUNNING is legitimate progress-waiting, not a
                // stuck loop — otherwise a normal poll cadence trips the
                // net and BLOCKs the worker mid-build. The wallclock net
                // (above) and the halt check still bound a genuinely
                // hung poll loop.
                if (!isPollingOnlyBatch(reply.toolExecutionRequests())) {
                    String batchHash = hashToolCalls(reply.toolExecutionRequests());
                    if (isIdleStuck(recentToolHashes, batchHash)) {
                        log.warn("Frankie id='{}' idle-stuck on '{}' — BLOCKED", process.getId(), batchHash);
                        exitStatus = ThinkProcessStatus.BLOCKED;
                        return;
                    }
                }

                // Track every tool name the LLM asked for in this batch
                // so the prak-skip stamper (see persistAssistantReply)
                // can judge whether the full turn touched only mechanical
                // tools.
                for (ToolExecutionRequest ter : reply.toolExecutionRequests()) {
                    if (ter.name() != null) toolsThisTurn.add(ter.name());
                }

                // Live working-log: when the LLM emits narrative text
                // alongside its tool batch, persist it as an interim
                // ChatMessage so the user sees the worker's reasoning
                // appear at the right point in time (between tool
                // batches) instead of one big concatenated block at
                // turn-end. Interim messages carry meta.kind=interim;
                // every LLM-replay / compaction / Prak / RAG path
                // filters them out via ChatMessageService.activeHistory.
                // Only the UI-scrollback path (activeHistoryWithInterim)
                // keeps them visible. Blank narrative (LLM only emitted
                // tool calls) is silently skipped — there's nothing to
                // narrate.
                persistInterimAssistantReply(process, chatLog, ctx, reply.text());

                // Execute tools, append results, watch for _terminate.
                messages.add(reply);
                boolean terminate = executeToolBatch(reply.toolExecutionRequests(), tools, messages, process.getId());

                if (terminate) {
                    // Completion guard first (only guards with trigger
                    // terminate/both apply here): if it fires, it injected
                    // a follow-up + scheduled a turn — stay IDLE and let
                    // the worker address it instead of closing.
                    if (guardService
                            .evaluate(process, /*finalOutput*/ "", /*naturalStop*/ false)
                            .fired()) {
                        log.info(
                                "Frankie id='{}' tool-terminate — completion guard fired, staying IDLE",
                                process.getId());
                        exitStatus = ThinkProcessStatus.IDLE;
                        return;
                    }
                    if (isWorker) {
                        exitStatus = onWorkerTerminate(process);
                    } else {
                        // Session-primary: the recipe's task-complete
                        // tool signals "this task is finished" but the
                        // session keeps going — the user can ask the
                        // next thing. Stay IDLE.
                        log.info("Frankie id='{}' session-primary tool-terminate — IDLE", process.getId());
                        exitStatus = ThinkProcessStatus.IDLE;
                    }
                    return;
                }

                // Poll-throttle: when this batch only polled a running
                // background job, pause before the next LLM round so
                // Frankie doesn't hammer exec_status in a tight loop (each
                // poll is a full model call — tokens + latency). The model
                // never asked for it; it just experiences time passing
                // between polls. The loop head re-checks halt/status right
                // after, so ESC latency stays bounded by the interval.
                if (isPollingOnlyBatch(reply.toolExecutionRequests())) {
                    consecutivePolls++;
                    throttlePoll(process, consecutivePolls);
                } else {
                    consecutivePolls = 0;
                }

                // Tool-produced images: a screenshot the batch just took is
                // now a document, and this is the only place it can be
                // handed to the model — a tool result is text in the
                // OpenAI-compatible API, so the picture rides on its own
                // user message before the next call. Drained, so it is
                // shown once and does not re-enter every later iteration.
                showToolAttachments(ctx, messages, process, bundle, modelInfo);

                // Refresh the tool view after the batch. A tool_description
                // call in it activates a deferred tool, and the specs the
                // model gets are built from this snapshot — without the
                // rebuild the activation stays invisible for the rest of
                // the turn, so the model is told "activated: true" for a
                // tool it then cannot call. It re-describes, gives up, and
                // reports the tool as unavailable. Cheap: this is one
                // point-read next to a full streaming LLM call, and
                // DefaultThinkEngineContext.tools() re-reads
                // activatedDeferredTools from Mongo per call. Same reason
                // StructuredActionEngine rebuilds after its read-tool
                // dispatch.
                // A skill activated in this batch brings its tools: into this
                // turn (its instructions came back as the tool result) — re-read
                // the active skills only then; otherwise the turn-start list.
                List<ResolvedSkill> toolSkills = activeSkills;
                ThinkProcessDocument toolProcess = process;
                if (reply.toolExecutionRequests().stream()
                        .anyMatch(c -> de.mhus.vance.brain.skill.SkillTurnSupport.ACTIVATE_TOOL.equals(c.name()))) {
                    toolProcess = thinkProcessService.findById(process.getId()).orElse(process);
                    toolSkills = skillTurnSupport.resolveActive(toolProcess);
                }
                tools = ctx.tools().withAdditional(skillTurnSupport.turnTools(toolProcess, toolSkills));
                toolSpecs = tools.primaryAsLc4j();

                // Loop continues: next iteration's LLM call will see the tool results.
            }
        } catch (RuntimeException ex) {
            log.warn("Frankie id='{}' turn aborted: {}", process.getId(), ex.toString());
            exitStatus = ThinkProcessStatus.BLOCKED;
            throw ex;
        } finally {
            // Drain one-shot skills (Ford-compatible behaviour): they
            // only apply to the turn that activated them.
            dropOneShotSkills(process);
            if (exitStatus != null) {
                thinkProcessService.updateStatus(process.getId(), exitStatus);
            }
        }
    }

    // ──────────────────── Inbox handling ────────────────────

    /**
     * Append {@code UserChatInput} entries to chat history (so future
     * turns see them) and collect non-UCI items (ProcessEvents,
     * ToolResults, ExternalCommands) as turn-local extras that get
     * rendered as user-role messages in this turn only.
     */
    protected List<SteerMessage> persistUserInputAndCollectExtras(
            ThinkProcessDocument process, ChatMessageService chatLog, List<SteerMessage> inbox) {
        return persistUserInputAndCollectExtras(process, saved -> {}, chatLog, inbox);
    }

    private List<SteerMessage> persistUserInputAndCollectExtras(
            ThinkProcessDocument process,
            java.util.function.Consumer<ChatMessageDocument> onSaved,
            ChatMessageService chatLog,
            List<SteerMessage> inbox) {
        List<SteerMessage> extras = new ArrayList<>();
        for (SteerMessage m : inbox) {
            if (m instanceof SteerMessage.UserChatInput uci
                    && uci.content() != null
                    && !uci.content().isBlank()) {
                ChatMessageDocument saved = chatLog.append(ChatMessageDocument.builder()
                        .tenantId(process.getTenantId())
                        .sessionId(process.getSessionId())
                        .thinkProcessId(process.getId())
                        .role(ChatRole.USER)
                        .content(uci.content())
                        .build());
                if (saved != null) onSaved.accept(saved);
            } else if (!(m instanceof SteerMessage.UserChatInput)) {
                extras.add(m);
            }
        }
        return extras;
    }

    /**
     * Takes up what arrived while this turn runs. User input is persisted like at
     * turn start and its chat id remembered in {@code tailHistoryIds}, so a prefix
     * rebuild does not add it a second time.
     */
    private List<ChatMessage> takeUpPending(
            ThinkProcessDocument process,
            ThinkEngineContext ctx,
            List<SteerMessage> turnInbox,
            java.util.Set<String> tailHistoryIds,
            AiChatConfig config,
            ModelInfo modelInfo) {
        List<SteerMessage> fresh = ctx.drainPending();
        if (fresh.isEmpty()) {
            return List.of();
        }
        turnInbox.addAll(fresh);
        java.util.Set<String> activeBefore = skillTurnSupport.resolveActive(process).stream()
                .map(ResolvedSkill::name)
                .collect(java.util.stream.Collectors.toSet());
        guardService.guardsOnTurnStart(process, fresh);
        ChatMessageService chatLog = ctx.chatMessageService();
        List<SteerMessage> extras = persistUserInputAndCollectExtras(
                process,
                saved -> {
                    if (saved.getId() != null) tailHistoryIds.add(saved.getId());
                },
                chatLog,
                fresh);
        List<ChatMessage> arrived = new ArrayList<>();
        StringBuilder userText = new StringBuilder();
        for (SteerMessage.UserChatInput uci : userChatInputs(fresh)) {
            if (uci.content() != null && !uci.content().isBlank()) {
                userText.append(uci.content()).append('\n');
            }
            if (uci.attachments() != null && !uci.attachments().isEmpty()) {
                AttachedUserMessageComposer.Context attachments = new AttachedUserMessageComposer.Context(
                        process.getTenantId(),
                        process.getProjectId(),
                        process.getId(),
                        config.fullName(),
                        de.mhus.vance.brain.ai.ProviderType.requireWireName(config.provider()),
                        modelInfo.capabilities());
                arrived.add(attachedUserMessageComposer.compose(attachments, uci.content(), uci.attachments()));
            } else if (uci.content() != null && !uci.content().isBlank()) {
                arrived.add(UserMessage.from(uci.content()));
            }
        }
        for (SteerMessage m : extras) {
            String wrapped = renderForLlm(m);
            if (wrapped != null) arrived.add(UserMessage.from(wrapped));
        }
        if (!userText.isEmpty()) {
            skillTriggerMatcher.detectAndActivate(process, userText.toString().strip());
        }
        List<ResolvedSkill> added = skillTurnSupport.resolveActive(process).stream()
                .filter(skill -> !activeBefore.contains(skill.name()))
                .toList();
        if (!added.isEmpty()) {
            String section = skillTurnSupport.composeSection(
                    process,
                    added,
                    de.mhus.vance.brain.prompt.PromptContextBuilder.forProcess(process, modelInfo)
                            .engine(name())
                            .build());
            if (section != null && !section.isBlank()) {
                arrived.add(SystemMessage.from(section));
            }
        }
        log.info("Frankie id='{}' took up queued input ({} item(s))", process.getId(), fresh.size());
        return arrived;
    }

    /**
     * Persists an intermediate working-log assistant message and
     * live-emits it to the session's clients. Used between tool batches
     * inside the loop so the user sees the worker's narration appear at
     * the right point in time rather than as one concatenated block at
     * turn-end. The message carries
     * {@link ChatMessageDocument#META_KIND}{@code =}{@link
     * ChatMessageDocument#KIND_INTERIM}, which filters it out of every
     * LLM-replay / compaction / Prak / RAG path (only the
     * UI-scrollback variant keeps interims). No parent-inbox routing —
     * interim replies are pure UI signal.
     *
     * <p>Blank text is silently skipped (no narration → no point).
     */
    /**
     * Document-cascade path of the engine-default system prompt; the recipe
     * param {@code promptDocument} still overrides it per spawn. A fork
     * whose loop is Frankie's but whose job is not a worker's (the
     * Trillian conversation head) names its own prompt here — Frankie's
     * "you are a focused worker, not a chat partner" would contradict it,
     * and a recipe {@code promptPrefix} can only append, not take that
     * back.
     */
    protected String defaultPromptPath() {
        return DEFAULT_PROMPT_PATH;
    }

    /**
     * The prompt used when neither the document cascade nor the recipe
     * resolve one — paired with {@link #defaultPromptPath()}, so a fork with
     * its own prompt does not fall back to the worker wording.
     */
    protected String engineFallbackPrompt() {
        return ENGINE_FALLBACK_PROMPT;
    }

    /**
     * Process-specific text appended to the engine-default prompt, before
     * the recipe overlay composes around it — what a fork knows about the
     * process that no recipe can (the Trillian head: the shared persona read
     * off its loop, the Nature's head addendum). Frankie has none.
     */
    protected @Nullable String systemPromptAddendum(ThinkProcessDocument process) {
        return null;
    }

    /**
     * The turn ended on its own terms with {@code finalText} — the model
     * replied without a tool call. Called after the reply is persisted,
     * before the completion guard.
     *
     * <p>Frankie's reply is read where it is — in the chat, by the parent
     * or the user — so the default does nothing. {@link
     * de.mhus.vance.brain.trillian.TrillianHeadEngine} overrides it: a
     * head's counterpart reads the thread, not the chat, and an answer that
     * stays in the chat reaches nobody.
     */
    protected void onNaturalStop(ThinkProcessDocument process, String finalText) {
        // Frankie's reply already sits where its reader looks.
    }

    /**
     * What a terminating tool call means for a <em>worker</em> process.
     *
     * <p>Frankie closes it: an explicit "done forever" has to release the
     * parent's delegation pointer. No additional assistant text — the
     * terminating tool's summary is the canonical outcome and lives in
     * tool-result history, and {@code
     * ParentNotificationListener.enrichWithLastReply} attaches the last
     * assistant message to the DONE event for the parent.
     *
     * <p>The seam exists because "leave the loop" and "end the process"
     * are two different statements that the {@code _terminate} protocol
     * says with one word. {@link
     * de.mhus.vance.brain.trillian.TrillianWorkerEngine} overrides this
     * to keep a worker alive when it exited by asking a question rather
     * than by finishing. Frankie itself does not have that case and
     * behaves exactly as before.
     *
     * @return the status to write on exit, or {@code null} to leave it
     *         alone (which is what closing does — the close already
     *         wrote CLOSED)
     */
    protected @Nullable ThinkProcessStatus onWorkerTerminate(ThinkProcessDocument process) {
        log.info("Frankie id='{}' worker tool-terminate — CLOSED (DONE)", process.getId());
        thinkProcessService.closeProcess(process.getId(), CloseReason.DONE);
        return null;
    }

    private void persistInterimAssistantReply(
            ThinkProcessDocument process, ChatMessageService chatLog, ThinkEngineContext ctx, @Nullable String text) {
        if (text == null || text.isBlank()) return;
        java.util.Map<String, Object> meta = new java.util.LinkedHashMap<>();
        meta.put(ChatMessageDocument.META_KIND, ChatMessageDocument.KIND_INTERIM);
        // Always persist (audit/scrollback). Only the live UI-emit is
        // suppressed for hidden processes.
        chatLog.append(ChatMessageDocument.builder()
                .tenantId(process.getTenantId())
                .sessionId(process.getSessionId())
                .thinkProcessId(process.getId())
                .role(ChatRole.ASSISTANT)
                .content(text)
                .meta(meta)
                .build());
        if (process.isHiddenFromUi()) {
            return;
        }
        ctx.emitInterimReply(text, null);
    }

    private void persistAssistantReply(
            ThinkProcessDocument process,
            ChatMessageService chatLog,
            ThinkEngineContext ctx,
            String finalText,
            List<SteerMessage> originalInbox,
            ContextToolsApi tools,
            java.util.Set<String> toolsThisTurn) {
        if (finalText.isBlank()) return;
        // Stamp META_PRAK_SKIP when every tool invoked in this turn is
        // mechanical (todo_*, tool_list, manual_*, work_target_*, …).
        // PrakPeriodicListener sees the flag and drops the LLM-driven
        // side-channel analyser for this message — no point burning a
        // round-trip on "I called todo_write, plan ready". 0-tool turns
        // bypass the stamp entirely (CheapPathFilter decides on content).
        // Independently: union the per-tool prakLabels() so Prak's
        // promotion step can tag insights from this span with the
        // touched domains (e.g. "imap", "shell", "documents") without
        // the analyser having to invent them.
        java.util.Map<String, Object> meta = new java.util.LinkedHashMap<>();
        if (tools.allNonPrak(toolsThisTurn)) {
            meta.put(ChatMessageDocument.META_PRAK_SKIP, Boolean.TRUE);
        }
        java.util.Set<String> toolLabels = tools.unionPrakLabels(toolsThisTurn);
        if (!toolLabels.isEmpty()) {
            meta.put(ChatMessageDocument.META_PRAK_TOOL_LABELS, java.util.List.copyOf(toolLabels));
        }
        // Always persist to Mongo so peer_read_chat_memory can read
        // the worker's transcript later — only the live UI-emit is
        // suppressed for hidden processes.
        ChatMessageDocument saved = chatLog.append(ChatMessageDocument.builder()
                .tenantId(process.getTenantId())
                .sessionId(process.getSessionId())
                .thinkProcessId(process.getId())
                .role(ChatRole.ASSISTANT)
                .content(finalText)
                .thinking(ctx.reasoning() == null ? null : ctx.reasoning().snapshot())
                .meta(meta)
                .build());
        if (saved != null && saved.getId() != null) {
            ctx.historyTagSink().flushTo(saved.getId(), chatLog);
        }
        if (process.isHiddenFromUi()) {
            return;
        }
        Instant inResponseToAt = lastUserInputAt(originalInbox);
        ctx.emitReply(finalText, inResponseToAt, null);
    }

    // ──────────────────── Prompt assembly ────────────────────

    /**
     * Builds the message list for one LLM iteration: composed system
     * prompt (engine-default from the document cascade + recipe
     * overlay rendered by {@link SystemPromptComposer}), an optional
     * skills system block (when the process has active skills),
     * persisted chat history, then turn-local extras as user-role
     * messages.
     *
     * <p>{@code turnUserInputs} are this turn's {@code UserChatInput}
     * items. Their text is already in the persisted history, but the
     * history carries text only — so the trailing entries that
     * correspond to them are re-rendered from the inbox instead, which
     * is what lets an attachment ride along as a content block. Same
     * shape Arthur uses; without it an image attached to a Frankie
     * session is silently dropped. It is also the batch the client
     * context is read from — the last user input in it decides what the
     * reader is looking at.
     */
    private List<ChatMessage> buildPromptMessages(
            ThinkProcessDocument process,
            ChatMessageService chatLog,
            List<SteerMessage> inboxExtras,
            List<SteerMessage> turnUserInputs,
            List<ResolvedSkill> activeSkills,
            @Nullable ModelInfo modelInfo,
            AttachedUserMessageComposer.@Nullable Context attachmentContext,
            ContextToolsApi tools,
            java.util.Set<String> tailHistoryIds) {
        List<ChatMessage> messages = new ArrayList<>();
        // Per-turn client context: which app the reader has open, the
        // bound document and selection, voice mode, inbox thread, collab.
        // Frankie is a worker engine but also a session-primary one — the
        // app-builder recipe runs a chat on it, and without this the
        // builder of an app cannot see which app is open. See
        // ClientTurnContextResolver.
        PromptContextBuilder ctxBuilder = clientTurnContextResolver
                .resolve(process, turnUserInputs)
                .applyTo(PromptContextBuilder.forProcess(process, modelInfo).engine(NAME));
        String basePath = paramString(process, "promptDocument", defaultPromptPath());
        String engineDefault = enginePromptResolver.resolve(process, basePath, engineFallbackPrompt());
        String addendum = systemPromptAddendum(process);
        if (addendum != null && !addendum.isBlank()) {
            engineDefault = engineDefault + "\n\n" + addendum;
        }
        String base = systemPromptComposer.compose(process, engineDefault, ctxBuilder);
        // Project memory: language hints, memory.* settings, project
        // agent.md from the document cascade, foot-uploaded agent.md /
        // CLAUDE.md (when recipe profile sets useClientAgentDoc:true),
        // RAG auto-inject. Same block other LLM-driven engines append
        // (Ford / Arthur / Eddie) — no engine-specific shape.
        String memoryBlock = memoryContextLoader.composeBlock(process);
        if (memoryBlock != null && !memoryBlock.isBlank()) {
            base = base + "\n\n" + memoryBlock;
        }
        // Deferred-tool discovery (the §14 contract): what is held back from the manifest is named here, so
        // the worker knows what it can activate.
        String discoveryBlock = tools.discoveryBlockMarkdown();
        if (!discoveryBlock.isBlank()) {
            base = base + discoveryBlock;
        }
        messages.add(SystemMessage.from(base));
        // Budget-demoted half is dynamic, so a changed ranking does not bust the cached prefix.
        String demotedBlock = tools.demotedDiscoveryBlockMarkdown();
        if (!demotedBlock.isBlank()) {
            messages.add(de.mhus.vance.brain.ai.VanceSystemMessage.dynamic(demotedBlock));
        }
        String skillSection = skillPromptComposer.compose(
                activeSkills, ctxBuilder.build(), de.mhus.vance.brain.skill.SkillTurnSupport.rawArgsByName(process));
        if (skillSection != null && !skillSection.isBlank()) {
            messages.add(SystemMessage.from(skillSection));
        }

        // Agent advertising — one card per 'agent'-mode skill, directly
        // behind the active-skills section (same cache reasoning as the
        // other engines). Null (no message) when nothing is advertised.
        String advertisedSkills = skillTurnSupport.advertiseSection(process, activeSkills);
        if (advertisedSkills != null) {
            messages.add(SystemMessage.from(advertisedSkills));
        }
        // Current-date block (recipe-param promptDateGranularity:
        // auto/day/hour). DYNAMIC so date rollover doesn't bust the
        // cached static prefix. See PromptDateBlock.
        promptDateContextResolver.appendDynamicMessage(messages, process, modelInfo == null ? null : modelInfo.size());
        // Client environment (os/shell/cwd/sandbox) — tells the LLM which
        // command dialect its client_exec_run calls run on. DYNAMIC, no-op
        // when no CLIENT connection is bound. See PromptEnvironmentBlock.
        promptDateContextResolver.appendClientEnvMessage(messages, process);
        // Scratchpad slot inventory — DYNAMIC, no-op for a process that
        // took no notes. Unlike the TodoList block below it stays silent on
        // an empty inventory. See ScratchpadPromptBlock.
        scratchpadPromptContributor.appendDynamicMessage(messages, process);
        // Reduced Plan-Mode TodoList (see §9.2). Marked DYNAMIC so the
        // Anthropic mapper places cache_control before this block —
        // plan-state churn (PENDING → IN_PROGRESS → COMPLETED) doesn't
        // invalidate the cached system+skills prefix. The mapper lifts
        // it into the top-level system array; other providers see it
        // as a plain SystemMessage. See
        // specification/prompt-caching.md §5a.
        String todoBlock = buildTodoListBlock(process);
        if (!todoBlock.isBlank()) {
            messages.add(VanceSystemMessage.dynamic(todoBlock));
        }
        List<ChatMessageDocument> history =
                chatLog.activeHistory(process.getTenantId(), process.getSessionId(), process.getId()).stream()
                        .filter(m -> m.getId() == null || !tailHistoryIds.contains(m.getId()))
                        .toList();
        // Attachment-free turns — the overwhelming majority — render
        // exactly as before: straight from the persisted history.
        List<SteerMessage.UserChatInput> rebuild =
                attachmentContext == null ? List.of() : userChatInputs(turnUserInputs);
        // With attachments in play, drop the trailing history entries
        // that belong to this turn's user input and re-render them from
        // the inbox — text-only ones come out identical, the one
        // carrying the image gains its content blocks. All of them are
        // rebuilt, not just the carrier: the trailing entries and the
        // inbox items have to stay aligned one-to-one, or the rebuilt
        // message lands after the wrong history entry.
        int plainHistorySize = Math.max(0, history.size() - rebuild.size());
        for (int i = 0; i < plainHistorySize; i++) {
            messages.add(toLangchain(history.get(i)));
        }
        for (SteerMessage.UserChatInput uci : rebuild) {
            messages.add(attachedUserMessageComposer.compose(attachmentContext, uci.content(), uci.attachments()));
        }
        for (SteerMessage m : inboxExtras) {
            String wrapped = renderForLlm(m);
            if (wrapped != null) {
                messages.add(UserMessage.from(wrapped));
            }
        }
        return messages;
    }

    // ──────────────────── TodoList prompt block (§9.2) ────────────────────

    /**
     * Per-turn TodoList prompt block. Two shapes:
     *
     * <ul>
     *   <li><b>Empty list</b> — one-line hint that introduces
     *       {@code todo_create}. The LLM doesn't need anything else;
     *       full semantics live in {@code manual_read('frankie-plan')}.</li>
     *   <li><b>Non-empty list</b> — only non-{@code COMPLETED} items
     *       are rendered, each with its server-assigned id and
     *       status marker. One short trailing line points at
     *       {@code todo_update} / {@code todo_create} /
     *       {@code todo_remove}. Auto-clear in
     *       {@link de.mhus.vance.brain.frankie.tools.TodoUpdateTool}
     *       drops the list entirely once every item is COMPLETED,
     *       so the all-done case folds back into the empty-list
     *       shape rather than carrying a dead plan around.</li>
     * </ul>
     *
     * <p>Status markers: {@code [ ]} PENDING, {@code [~]} IN_PROGRESS.
     * {@code COMPLETED} items are hidden — the plan shrinks visibly as
     * the worker progresses, which is the whole point of the reduced
     * variant. See {@code specification/frankie-engine.md §9}.
     */
    String buildTodoListBlock(ThinkProcessDocument process) {
        List<TodoItem> todos = process.getTodos();
        if (todos == null || todos.isEmpty()) {
            return "No active plan. Use `todo_create({\"items\":[{\"content\":\"...\"}, ...]})` "
                    + "to start one when the task needs structure.\n";
        }
        StringBuilder sb = new StringBuilder();
        sb.append("## Plan\n\n");
        int visible = 0;
        for (TodoItem t : todos) {
            TodoStatus s = t.getStatus() == null ? TodoStatus.PENDING : t.getStatus();
            if (s == TodoStatus.COMPLETED) {
                continue;
            }
            String marker = s == TodoStatus.IN_PROGRESS ? "[~]" : "[ ]";
            String label = t.getContent() == null ? "" : t.getContent();
            if (s == TodoStatus.IN_PROGRESS
                    && t.getActiveForm() != null
                    && !t.getActiveForm().isBlank()) {
                label = t.getActiveForm();
            }
            sb.append(marker)
                    .append(' ')
                    .append("(id=")
                    .append(t.getId() == null ? "" : t.getId())
                    .append(") ")
                    .append(label)
                    .append('\n');
            visible++;
        }
        // Defensive: if every item is COMPLETED the auto-clear in
        // TodoUpdateTool should already have wiped the list. If for
        // any reason we got here with a fully-done list (e.g. a
        // direct service write), behave like empty.
        if (visible == 0) {
            return "No active plan. Use `todo_create({\"items\":[{\"content\":\"...\"}, ...]})` "
                    + "to start one when the task needs structure.\n";
        }
        sb.append('\n');
        sb.append("Use `todo_update` to mark progress, `todo_create` to add steps, " + "`todo_remove` to drop them.\n");
        return sb.toString();
    }

    // ──────────────────── Skills (Layer 1+2) ────────────────────

    /**
     * Resolves the process's persisted {@link ActiveSkillRefEmbedded}s
     * into ready-to-use {@link ResolvedSkill}s through the user/project/
     * tenant/bundled cascade. Mirrors {@code Ford.resolveActiveSkills}:
     * skills that no longer resolve (e.g. a user deleted a private
     * skill mid-session) are skipped with a warning rather than
     * failing the turn.
     */
    private List<ResolvedSkill> resolveActiveSkills(ThinkProcessDocument process) {
        List<ActiveSkillRefEmbedded> active = process.getActiveSkills();
        if (active == null || active.isEmpty()) {
            return List.of();
        }
        SkillScopeContext scope = scopeFor(process);
        List<ResolvedSkill> out = new ArrayList<>(active.size());
        for (ActiveSkillRefEmbedded ref : active) {
            try {
                skillResolver
                        .resolve(scope, ref.getName())
                        .ifPresentOrElse(
                                out::add,
                                () -> log.warn(
                                        "Frankie id='{}' active skill '{}' no longer resolves — skipping",
                                        process.getId(),
                                        ref.getName()));
            } catch (UnknownSkillException e) {
                log.warn("Frankie id='{}' active skill '{}' unknown — skipping", process.getId(), ref.getName());
            }
        }
        return out;
    }

    private SkillScopeContext scopeFor(ThinkProcessDocument process) {
        SessionDocument session =
                sessionService.findBySessionId(process.getSessionId()).orElse(null);
        String userId = session != null
                        && session.getUserId() != null
                        && !session.getUserId().isBlank()
                ? session.getUserId()
                : null;
        String projectId = session != null
                        && session.getProjectId() != null
                        && !session.getProjectId().isBlank()
                ? session.getProjectId()
                : null;
        return SkillScopeContext.of(process.getTenantId(), userId, projectId);
    }

    private void dropOneShotSkills(ThinkProcessDocument process) {
        // Atomic and on the stored list: a skill activated mid-turn (agent
        // skill_activate) is not in this turn-start snapshot.
        thinkProcessService.dropOneShotSkills(process.getId());
        java.util.List<de.mhus.vance.shared.skill.ActiveSkillRefEmbedded> active = process.getActiveSkills();
        if (active != null) {
            process.setActiveSkills(new java.util.ArrayList<>(
                    active.stream().filter(r -> !r.isOneShot()).toList()));
        }
    }

    /**
     * Per-turn wallclock budget, in minutes.
     *
     * <p>Defaults to {@code vance.frankie.maxWallclockMinutes} and can be
     * narrowed (or widened) per recipe via {@code params.maxWallclockMinutes}.
     * One number cannot fit both a coding worker chewing through a
     * refactor and a worker asked to list documents: the first needs an
     * hour, the second is stuck if it takes ten minutes.
     *
     * <p>{@code 0} is a legitimate value and means "already exceeded" —
     * used by tests to trip the net deterministically. A negative or
     * non-numeric value is a typo, not an intention, so it falls back to
     * the property with a warning rather than disabling the safety net.
     */
    private int wallclockMinutes(ThinkProcessDocument process) {
        Map<String, Object> params = process.getEngineParams();
        Object raw = params == null ? null : params.get(PARAM_MAX_WALLCLOCK_MINUTES);
        if (raw == null) {
            return properties.getMaxWallclockMinutes();
        }
        Integer parsed = null;
        if (raw instanceof Number n) {
            parsed = n.intValue();
        } else if (raw instanceof String str) {
            try {
                parsed = Integer.valueOf(str.strip());
            } catch (NumberFormatException ignored) {
                // handled below
            }
        }
        if (parsed == null || parsed < 0) {
            log.warn(
                    "Frankie id='{}' ignoring {}='{}' — not a non-negative number",
                    process.getId(),
                    PARAM_MAX_WALLCLOCK_MINUTES,
                    raw);
            return properties.getMaxWallclockMinutes();
        }
        return parsed;
    }

    private static @Nullable String paramString(ThinkProcessDocument process, String key, @Nullable String fallback) {
        Map<String, Object> params = process.getEngineParams();
        if (params == null) return fallback;
        Object v = params.get(key);
        return v instanceof String s && !s.isBlank() ? s : fallback;
    }

    private static ChatMessage toLangchain(ChatMessageDocument msg) {
        return de.mhus.vance.brain.chat.ChatHistoryRenderer.toLangchain(msg);
    }

    /**
     * Appends one user message carrying whatever the last tool batch
     * produced as visual content. No-op when the sink is empty (the
     * normal case) or when the model has no vision capability — the
     * composer drops blocks it cannot send, and an empty result then
     * degrades to a bare text note rather than a broken request.
     */
    private void showToolAttachments(
            ThinkEngineContext ctx,
            List<ChatMessage> messages,
            ThinkProcessDocument process,
            EngineChatFactory.EngineChatBundle bundle,
            @Nullable ModelInfo modelInfo) {
        if (!ctx.attachmentSink().hasPending()) {
            return;
        }
        List<de.mhus.vance.api.attachment.AttachmentRef> refs =
                ctx.attachmentSink().drain();
        try {
            AttachedUserMessageComposer.Context attachmentContext = new AttachedUserMessageComposer.Context(
                    process.getTenantId(),
                    process.getProjectId(),
                    process.getId(),
                    bundle.primaryConfig().fullName(),
                    de.mhus.vance.brain.ai.ProviderType.requireWireName(
                            bundle.primaryConfig().provider()),
                    modelInfo == null ? Set.of() : modelInfo.capabilities());
            messages.add(
                    attachedUserMessageComposer.compose(attachmentContext, "Output of the tool call above:", refs));
        } catch (RuntimeException e) {
            // Unknown provider wire-name, resolver trouble — the turn
            // continues without the picture rather than dying over it.
            log.warn(
                    "Frankie id='{}' cannot show {} tool attachment(s): {}",
                    process.getId(),
                    refs.size(),
                    e.toString());
        }
    }

    /** This turn's user-chat items, in inbox order. */
    private static List<SteerMessage.UserChatInput> userChatInputs(List<SteerMessage> drained) {
        List<SteerMessage.UserChatInput> out = new ArrayList<>();
        for (SteerMessage m : drained) {
            if (m instanceof SteerMessage.UserChatInput uci) out.add(uci);
        }
        return out;
    }

    /** Whether any of them carries an attachment — the trigger for the rebuild. */
    private static boolean anyAttachment(List<SteerMessage> drained) {
        for (SteerMessage m : drained) {
            if (m instanceof SteerMessage.UserChatInput uci
                    && !uci.attachments().isEmpty()) {
                return true;
            }
        }
        return false;
    }

    protected @Nullable String renderForLlm(SteerMessage m) {
        if (m instanceof SteerMessage.UserChatInput) return null;
        if (m instanceof SteerMessage.ProcessEvent pe) {
            StringBuilder sb = new StringBuilder();
            sb.append("<process-event sourceProcessId=\"")
                    .append(escapeAttr(pe.sourceProcessId()))
                    .append("\" type=\"")
                    .append(pe.type().name().toLowerCase(java.util.Locale.ROOT))
                    .append("\">");
            if (pe.humanSummary() != null) {
                sb.append(escapeText(pe.humanSummary()));
            }
            sb.append("</process-event>");
            return sb.toString();
        }
        if (m instanceof SteerMessage.ToolResult tr) {
            StringBuilder sb = new StringBuilder();
            sb.append("<tool-result toolCallId=\"")
                    .append(escapeAttr(tr.toolCallId()))
                    .append("\" toolName=\"")
                    .append(escapeAttr(tr.toolName()))
                    .append("\" status=\"")
                    .append(tr.status().name().toLowerCase(java.util.Locale.ROOT))
                    .append("\">");
            if (tr.error() != null) {
                sb.append("error: ").append(escapeText(tr.error()));
            } else if (tr.result() != null) {
                sb.append(escapeText(tr.result().toString()));
            }
            sb.append("</tool-result>");
            return sb.toString();
        }
        if (m instanceof SteerMessage.ExternalCommand ec) {
            return "<external-command command=\""
                    + escapeAttr(ec.command()) + "\">"
                    + escapeText(ec.params() == null ? "" : ec.params().toString())
                    + "</external-command>";
        }
        return null;
    }

    // ──────────────────── LLM call ────────────────────

    private StreamedReply streamOneIteration(
            AiChat aiChat,
            ChatRequest request,
            ThinkEngineContext ctx,
            ThinkProcessDocument process,
            String modelAlias,
            @Nullable ModelInfo modelInfo) {
        CompletableFuture<ChatResponse> done = new CompletableFuture<>();
        ClientEventPublisher events = ctx.events();
        String sessionId = process.getSessionId();
        long startMs = System.currentTimeMillis();

        // Hidden processes (e.g. Trillian-User) don't push streaming
        // chunks to the session chat-panel — their text output is
        // internal-only. See ThinkProcessDocument.hiddenFromUi.
        boolean hidden = process.isHiddenFromUi();
        ChunkBatcher batcher = new ChunkBatcher(
                streamingProperties.getChunkCharThreshold(), streamingProperties.getChunkFlushMs(), chunk -> {
                    if (hidden) return;
                    ChatMessageChunkData data = ChatMessageChunkData.builder()
                            .thinkProcessId(process.getId())
                            .processName(process.getName())
                            .role(ChatRole.ASSISTANT)
                            .chunk(chunk)
                            .build();
                    events.publish(sessionId, MessageType.CHAT_MESSAGE_STREAM_CHUNK, data);
                });
        // Reasoning side-channel — GLM/DeepSeek stream reasoning_content
        // via onPartialThinking; inline models put <think> in the answer
        // stream (split out below). Published as CHAT_MESSAGE_THINKING_CHUNK
        // so foot + web render live "thoughts".
        ChunkBatcher thinkingBatcher = new ChunkBatcher(
                streamingProperties.getChunkCharThreshold(), streamingProperties.getChunkFlushMs(), chunk -> {
                    if (hidden) return;
                    log.trace(
                            "Frankie thinking-chunk publish id='{}' chars={}",
                            process.getId(),
                            chunk == null ? 0 : chunk.length());
                    ChatMessageChunkData data = ChatMessageChunkData.builder()
                            .thinkProcessId(process.getId())
                            .processName(process.getName())
                            .role(ChatRole.ASSISTANT)
                            .chunk(chunk)
                            .build();
                    events.publish(sessionId, MessageType.CHAT_MESSAGE_THINKING_CHUNK, data);
                });
        ThinkStreamSplitter splitter = new ThinkStreamSplitter();
        Consumer<String> answerOut = answer -> {
            if (answer.isEmpty()) return;
            thinkingBatcher.flush();
            try {
                batcher.accept(answer);
            } catch (RuntimeException e) {
                log.warn("Frankie chunk-publish threw: {}", e.toString());
            }
        };
        Consumer<String> thinkOut = think -> {
            if (think.isEmpty()) return;
            try {
                thinkingBatcher.accept(think);
            } catch (RuntimeException e) {
                log.warn("Frankie thinking-chunk-publish threw: {}", e.toString());
            }
        };

        aiChat.streamingChatModel().chat(request, new StreamingChatResponseHandler() {
            @Override
            public void onPartialThinking(PartialThinking partialThinking) {
                if (partialThinking == null) return;
                String delta = partialThinking.text();
                if (delta == null || delta.isEmpty()) return;
                thinkOut.accept(delta);
            }

            @Override
            public void onPartialResponse(String partial) {
                if (partial == null || partial.isEmpty()) return;
                splitter.accept(partial, answerOut, thinkOut);
            }

            @Override
            public void onCompleteResponse(ChatResponse complete) {
                splitter.flush(answerOut, thinkOut);
                thinkingBatcher.flush();
                batcher.flush();
                done.complete(complete);
            }

            @Override
            public void onError(Throwable error) {
                splitter.flush(answerOut, thinkOut);
                thinkingBatcher.flush();
                batcher.flush();
                done.completeExceptionally(error);
            }
        });

        try {
            ChatResponse response = done.get(STREAM_TIMEOUT_MINUTES, TimeUnit.MINUTES);
            llmCallTracker.record(
                    process, request, response, System.currentTimeMillis() - startMs, modelAlias, modelInfo);
            return StreamedReply.of(response, request);
        } catch (TimeoutException e) {
            done.cancel(true);
            throw new AiChatException("Frankie streaming timed out after " + STREAM_TIMEOUT_MINUTES + "m", e);
        } catch (ExecutionException e) {
            Throwable cause = e.getCause() != null ? e.getCause() : e;
            throw new AiChatException("Frankie streaming failed: " + cause.getMessage(), cause);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new AiChatException("Frankie streaming interrupted", e);
        }
    }

    // ──────────────────── Tool dispatch ────────────────────

    /**
     * Executes every tool call in the batch. Returns {@code true} iff
     * at least one tool result carried
     * {@link FrankieTermination#RESULT_TERMINATE_KEY} = true — the
     * caller treats this as a terminal signal and closes the process
     * with {@code DONE}.
     */
    private boolean executeToolBatch(
            List<ToolExecutionRequest> calls, ContextToolsApi tools, List<ChatMessage> messages, String processId) {
        boolean terminate = false;
        for (ToolExecutionRequest call : calls) {
            ToolInvocationResult invoked = invokeOne(tools, call, processId);
            messages.add(ToolExecutionResultMessage.from(call, invoked.serialized));
            if (invoked.terminate) {
                terminate = true;
            }
        }
        return terminate;
    }

    private record ToolInvocationResult(String serialized, boolean terminate) {}

    private ToolInvocationResult invokeOne(ContextToolsApi tools, ToolExecutionRequest call, String processId) {
        Map<String, Object> params;
        try {
            params = parseArgs(call.arguments());
        } catch (RuntimeException e) {
            log.warn("Frankie id='{}' tool='{}' bad arguments: {}", processId, call.name(), e.getMessage());
            return new ToolInvocationResult(errorJson("Invalid tool arguments: " + e.getMessage()), false);
        }
        try {
            Map<String, Object> result = tools.invoke(call.name(), params);
            boolean terminate = isTruthy(result.get(FrankieTermination.RESULT_TERMINATE_KEY));
            return new ToolInvocationResult(objectMapper.writeValueAsString(result), terminate);
        } catch (ToolException e) {
            log.info("Frankie id='{}' tool='{}' returned error: {}", processId, call.name(), e.getMessage());
            return new ToolInvocationResult(errorJson(e), false);
        } catch (RuntimeException e) {
            log.warn("Frankie id='{}' tool='{}' unexpected failure: {}", processId, call.name(), e.toString());
            return new ToolInvocationResult(errorJson("Tool failed: " + e.getMessage()), false);
        }
    }

    @SuppressWarnings("unchecked")
    private Map<String, Object> parseArgs(@Nullable String raw) {
        if (raw == null || raw.isBlank()) return new LinkedHashMap<>();
        return objectMapper.readValue(raw, Map.class);
    }

    /**
     * Renders a tool failure for the model. Delegates to
     * {@link ToolErrorPayload} so every engine reports failures in the
     * same, unmistakable shape.
     */
    private String errorJson(String message) {
        return ToolErrorPayload.json(objectMapper, message);
    }

    /** Same, keeping the failing tool's troubleshooting hint. */
    private String errorJson(ToolException e) {
        return ToolErrorPayload.json(objectMapper, e);
    }

    // ──────────────────── Safety / interrupt helpers ────────────────────

    private ThinkProcessStatus readCurrentStatus(ThinkProcessDocument process) {
        return thinkProcessService
                .findById(process.getId())
                .map(ThinkProcessDocument::getStatus)
                .orElse(process.getStatus());
    }

    /**
     * Maintains a sliding window of the last N tool-call batch hashes.
     * Returns true iff the window is full and every entry equals the
     * incoming batch hash — i.e. the LLM is calling the same tools
     * with the same arguments N times in a row.
     */
    private boolean isIdleStuck(Deque<String> recentHashes, String batchHash) {
        int threshold = properties.getIdleStuckThreshold();
        if (threshold <= 0) return false;
        recentHashes.addLast(batchHash);
        while (recentHashes.size() > threshold) {
            recentHashes.removeFirst();
        }
        if (recentHashes.size() < threshold) return false;
        for (String h : recentHashes) {
            if (!h.equals(batchHash)) return false;
        }
        return true;
    }

    /**
     * Tool names that merely poll the status of a running background job.
     * Batches made up only of these are exempt from the idle-stuck net —
     * polling a long exec is legitimate waiting, not a stuck loop.
     */
    private static final java.util.Set<String> POLLING_TOOLS =
            java.util.Set.of("exec_status", "client_exec_status", "work_exec_status");

    private static boolean isPollingOnlyBatch(List<ToolExecutionRequest> calls) {
        if (calls == null || calls.isEmpty()) {
            return false;
        }
        for (ToolExecutionRequest c : calls) {
            if (!POLLING_TOOLS.contains(c.name())) {
                return false;
            }
        }
        return true;
    }

    /**
     * Server-side throttle between status polls (see {@code
     * pollThrottleStepMs} / {@code pollThrottleMaxMs}). The wait grows with
     * the number of consecutive status-only batches and is capped, so a
     * fast job is noticed quickly while a long build backs off. The sleep
     * is chunked and bails on a halt request so ESC latency stays ~1s.
     */
    private void throttlePoll(ThinkProcessDocument process, int consecutivePolls) {
        long step = properties.getPollThrottleStepMs();
        if (step <= 0) {
            return;
        }
        long max = Math.max(step, properties.getPollThrottleMaxMs());
        long ms = Math.min(step * consecutivePolls, max);
        log.trace("Frankie id='{}' poll throttle #{} — sleeping {}ms", process.getId(), consecutivePolls, ms);
        long slept = 0;
        while (slept < ms) {
            if (thinkProcessService.isHaltRequested(process.getId())) {
                return; // loop head will pick up the halt and park
            }
            long chunk = Math.min(1000, ms - slept);
            try {
                Thread.sleep(chunk);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return;
            }
            slept += chunk;
        }
    }

    private String hashToolCalls(List<ToolExecutionRequest> calls) {
        StringBuilder sb = new StringBuilder();
        for (ToolExecutionRequest c : calls) {
            sb.append(c.name())
                    .append('(')
                    .append(c.arguments() == null ? "" : c.arguments())
                    .append(")|");
        }
        return Integer.toHexString(sb.toString().hashCode());
    }

    private boolean isTruthy(@Nullable Object o) {
        if (o == null) return false;
        if (o instanceof Boolean b) return b;
        if (o instanceof String s) return s.equalsIgnoreCase("true");
        return false;
    }

    private static @Nullable Instant lastUserInputAt(List<SteerMessage> inbox) {
        Instant best = null;
        for (SteerMessage m : inbox) {
            if (m instanceof SteerMessage.UserChatInput uci) {
                Instant at = uci.at();
                if (at != null && (best == null || at.isAfter(best))) {
                    best = at;
                }
            }
        }
        return best;
    }

    private static String escapeAttr(@Nullable String s) {
        if (s == null) return "";
        return s.replace("&", "&amp;").replace("\"", "&quot;").replace("<", "&lt;");
    }

    private static String escapeText(@Nullable String s) {
        if (s == null) return "";
        return s.replace("&", "&amp;").replace("<", "&lt;");
    }
}
