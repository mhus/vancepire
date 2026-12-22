package de.mhus.vance.addon.brain.nutrimat;

import de.mhus.vance.api.chat.ChatMessageChunkData;
import de.mhus.vance.api.chat.ChatRole;
import de.mhus.vance.api.notification.NotificationSeverity;
import de.mhus.vance.api.thinkprocess.CloseReason;
import de.mhus.vance.api.thinkprocess.ThinkProcessStatus;
import de.mhus.vance.api.ws.MessageType;
import de.mhus.vance.brain.ai.AiChat;
import de.mhus.vance.brain.ai.AiChatConfig;
import de.mhus.vance.brain.ai.AiChatException;
import de.mhus.vance.brain.ai.EngineChatFactory;
import de.mhus.vance.brain.ai.ModelCatalog;
import de.mhus.vance.brain.ai.ModelInfo;
import de.mhus.vance.brain.ai.ModelSize;
import de.mhus.vance.brain.ai.VanceSystemMessage;
import de.mhus.vance.brain.context.PromptDateContextResolver;
import de.mhus.vance.brain.events.ChunkBatcher;
import de.mhus.vance.brain.events.ClientEventPublisher;
import de.mhus.vance.brain.events.StreamingProperties;
import de.mhus.vance.brain.guard.ShootyGuardService;
import de.mhus.vance.brain.memory.CompactionResult;
import de.mhus.vance.brain.memory.MemoryCompactionService;
import de.mhus.vance.brain.memory.MemoryContextLoader;
import de.mhus.vance.brain.notification.NotificationService;
import de.mhus.vance.brain.prak.HistoryStrengthFilter;
import de.mhus.vance.brain.progress.LlmCallTracker;
import de.mhus.vance.brain.prompt.ClientTurnContextResolver;
import de.mhus.vance.brain.prompt.PromptContextBuilder;
import de.mhus.vance.brain.prompt.ScratchpadPromptContributor;
import de.mhus.vance.brain.skill.ResolvedSkill;
import de.mhus.vance.brain.skill.SkillPromptComposer;
import de.mhus.vance.brain.skill.SkillResolver;
import de.mhus.vance.brain.skill.SkillScopeContext;
import de.mhus.vance.brain.skill.SkillTriggerMatcher;
import de.mhus.vance.brain.skill.SkillTurnSupport;
import de.mhus.vance.brain.skill.UnknownSkillException;
import de.mhus.vance.brain.thinkengine.EnginePromptResolver;
import de.mhus.vance.brain.thinkengine.SteerMessage;
import de.mhus.vance.brain.thinkengine.SystemPromptComposer;
import de.mhus.vance.brain.thinkengine.ThinkEngine;
import de.mhus.vance.brain.thinkengine.ThinkEngineContext;
import de.mhus.vance.brain.thinkengine.TurnContextHandlerRegistry;
import de.mhus.vance.brain.tools.ContextToolsApi;
import de.mhus.vance.brain.tools.ToolErrorPayload;
import de.mhus.vance.brain.tools.runner.RunnerSurface;
import de.mhus.vance.shared.chat.ChatMessageDocument;
import de.mhus.vance.shared.chat.ChatMessageService;
import de.mhus.vance.shared.memory.MemoryDocument;
import de.mhus.vance.shared.memory.MemoryKind;
import de.mhus.vance.shared.memory.MemoryService;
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
import dev.langchain4j.model.chat.response.StreamingChatResponseHandler;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.UnaryOperator;
import lombok.extern.slf4j.Slf4j;
import org.jspecify.annotations.Nullable;
import tools.jackson.databind.ObjectMapper;

/**
 * Nutrimat — the turn shell and loop laboratory base. Every loop nature
 * ({@code janx}, {@code redbull}, {@code clubmate}, {@code salitos}, …) extends
 * this class and is registered as its own {@link ThinkEngine} bean under the
 * name {@code nutrimat-<nature>}.
 *
 * <p><b>Closed on the outside, open on the inside.</b> The lifecycle methods
 * ({@code start}/{@code steer}/{@code runTurn}/{@code resume}/{@code
 * suspend}/{@code stop}) are {@code final} and implement the Ford-style worker
 * contract every orchestrator already speaks: {@code asyncSteer=false}, one
 * reply per turn, a hard failure closes a worker {@code INCOMPLETE}. The
 * nature cannot break that contract.
 *
 * <p><b>The base owns the frame and the mechanics, the nature owns the
 * loop.</b> Every nature implements {@link #runLoop} itself and builds it
 * from the primitives: {@link #round} (one model call; it checks the
 * interrupt first, so ESC works in every loop a nature builds),
 * {@link #dispatchTools}, {@link #appendInterimRoundText},
 * {@link #narrate}/{@link #narrateRound}, {@link #report} (the accounting
 * channel — recorded in the loop state, notified to the client) and
 * {@link #jsonObjectOf} (a loop that asks the model for a JSON verdict).
 * Stop policy, budget, nets and exits are the nature's own; duplicated code
 * between natures is fine — they are independent experiments, and a property
 * of one never leaks into another through this base. {@code janx} is the
 * reference: the Ford worker loop.
 *
 * <p><b>Independence.</b> The mechanics here are adapted from the productive
 * engine strand (Ford's natural-stop loop), deliberately not linked against it:
 * Nutrimat conserves its own loop states, even broken ones. Shared is
 * infrastructure only (AiChat, chat log, memory compaction, guards). See
 * {@code planning/archive/nutrimat-engine.md}.
 */
@Slf4j
public abstract class AbstractNutrimat implements ThinkEngine {

    /** Engine-name prefix; the full name is {@code nutrimat-<nature>}. */
    public static final String NAME_PREFIX = "nutrimat-";

    /**
     * Bare-minimum fallback when no recipe supplies a real prompt. Kept tiny
     * on purpose — normally never used because the bundled {@code
     * nutrimat-*} recipes always carry a prompt.
     */
    private static final String SYSTEM_PROMPT = "You are a Nutrimat loop-lab worker. Use tools to gather "
            + "concrete data; paste the relevant data into your reply.";

    /**
     * Shared engine-default prompt base for all Nutrimat natures. One base
     * prompt for every nature on purpose — a loop comparison is only honest
     * when the prompt does not vary with the loop. Nature-specific wording
     * rides in the recipe's {@code promptPrefix}; tenants override this file
     * in their {@code _tenant} project.
     */
    private static final String DEFAULT_PROMPT_PATH = "_vance/prompts/nutrimat-prompt.md";

    /** Wall-clock safety-net for a single streaming LLM call. */
    private static final long STREAM_TIMEOUT_MINUTES = 20;

    /**
     * Cap on the persisted round-report list ({@code nutrimatState.roundReports})
     * — appended per stop candidate, so a long-lived run must not grow the
     * document without bound. Newest reports win.
     */
    private static final int MAX_ROUND_REPORTS = 50;

    /**
     * Notify texts are short attention pings (≤120 chars recommended, see
     * {@code specification/user-notification-channel.md} §3) — the
     * recorded round report keeps the full text.
     */
    private static final int NOTIFY_TEXT_LIMIT = 120;

    // ──────────────────── Engine-default tools ────────────────────

    /**
     * Engine-default tool baseline — the same curated set the Ford worker
     * contract carries (discovery, sub-worker spawn, read-side documents,
     * research, settings read, the work-target layer). A non-empty baseline
     * is exclusive: a tool missing here is excluded outright, so recipes
     * pull domain tools in via {@code allowedToolsAdd}.
     */
    protected static final Set<String> ENGINE_DEFAULT_TOOLS;

    static {
        java.util.LinkedHashSet<String> base = new java.util.LinkedHashSet<>();
        base.add("tool_list");
        base.add("tool_description");
        base.add("how_do_i");
        base.add("manual_read");
        base.add("manual_list");
        base.add("recipe_describe");
        base.add("tool_result_read");
        base.add("process_spawn");
        base.add("process_status");
        base.add("vance_notify");
        base.add("current_time");
        base.add("whoami");
        base.add("scratchpad_set");
        base.add("scratchpad_get");
        base.add("scratchpad_list");
        base.add("scratchpad_delete");
        base.add("doc_read");
        base.add("doc_read_lines");
        base.add("doc_info");
        base.add("doc_summary");
        base.add("doc_list");
        base.add("doc_list_folders");
        base.add("doc_list_in_folder");
        base.add("doc_list_by_tag");
        base.add("doc_find");
        base.add("doc_grep");
        base.add("doc_grep_path");
        base.add("doc_link");
        base.add("web_fetch");
        base.add("web_search");
        base.add("research_search");
        base.add("research_investigate");
        base.add("research_rich");
        base.add("research_providers");
        base.add("memory_search");
        base.add("setting_get");
        base.addAll(de.mhus.vance.brain.tools.worktarget.BaseEngineTools.WORK_TARGET);
        ENGINE_DEFAULT_TOOLS = java.util.Collections.unmodifiableSet(base);
    }

    // ──────────────────── Dependencies ────────────────────

    private final ThinkProcessService thinkProcessService;
    private final ObjectMapper objectMapper;
    private final StreamingProperties streamingProperties;
    private final ModelCatalog modelCatalog;
    private final LlmCallTracker llmCallTracker;
    private final MemoryContextLoader memoryContextLoader;
    private final EnginePromptResolver enginePromptResolver;
    private final SystemPromptComposer composer;
    private final EngineChatFactory engineChatFactory;
    private final MemoryService memoryService;
    private final MemoryCompactionService memoryCompactionService;
    private final SkillResolver skillResolver;
    private final SkillPromptComposer skillPromptComposer;
    private final SkillTriggerMatcher skillTriggerMatcher;
    private final SessionService sessionService;
    private final PromptDateContextResolver promptDateContextResolver;
    private final ScratchpadPromptContributor scratchpadPromptContributor;
    private final RunnerSurface runnerSurface;
    private final HistoryStrengthFilter historyStrengthFilter;
    private final ClientTurnContextResolver clientTurnContextResolver;
    private final TurnContextHandlerRegistry turnContextHandlers;
    private final ShootyGuardService guardService;
    private final NotificationService notifications;
    /** Available-skills section and the turn's skill tool set (skills.md §4g). */
    private final SkillTurnSupport skillTurnSupport;

    protected AbstractNutrimat(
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
        this.thinkProcessService = thinkProcessService;
        this.objectMapper = objectMapper;
        this.streamingProperties = streamingProperties;
        this.modelCatalog = modelCatalog;
        this.llmCallTracker = llmCallTracker;
        this.memoryContextLoader = memoryContextLoader;
        this.enginePromptResolver = enginePromptResolver;
        this.composer = composer;
        this.engineChatFactory = engineChatFactory;
        this.memoryService = memoryService;
        this.memoryCompactionService = memoryCompactionService;
        this.skillResolver = skillResolver;
        this.skillPromptComposer = skillPromptComposer;
        this.skillTriggerMatcher = skillTriggerMatcher;
        this.sessionService = sessionService;
        this.promptDateContextResolver = promptDateContextResolver;
        this.scratchpadPromptContributor = scratchpadPromptContributor;
        this.runnerSurface = runnerSurface;
        this.historyStrengthFilter = historyStrengthFilter;
        this.clientTurnContextResolver = clientTurnContextResolver;
        this.turnContextHandlers = turnContextHandlers;
        this.skillTurnSupport = skillTurnSupport;
        this.guardService = guardService;
        this.notifications = notifications;
    }

    // ──────────────────── Nature identity ────────────────────

    /**
     * The nature's short id ({@code janx}, {@code redbull}, …). Must match
     * {@code [a-z0-9]+}: the engine name {@code nutrimat-<nature>} is split on
     * exactly one dash, and the id lands in recipe names.
     */
    protected abstract String natureId();

    /**
     * Loop-type one-liner for {@link #description()} — what this nature
     * actually explores (e.g. "natural stop", "hard budget with exhausted
     * error"). English, user-facing.
     */
    protected abstract String loopType();

    private static void requireUsableNatureId(@Nullable String id) {
        if (id == null || !id.matches("[a-z0-9]+")) {
            throw new IllegalStateException(
                    "Nutrimat nature id must match [a-z0-9]+ (it is split out of 'nutrimat-<nature>' "
                            + "and lands in recipe names), got: "
                            + id);
        }
    }

    @Override
    public final String name() {
        // Validated here, not in the constructor: the id comes from an
        // overridable accessor, and the engine registry indexes every bean
        // by name() at startup — so an unusable id still fails at boot.
        String id = natureId();
        requireUsableNatureId(id);
        return NAME_PREFIX + id;
    }

    @Override
    public String title() {
        return "Nutrimat " + natureId() + " (loop lab)";
    }

    @Override
    public String description() {
        return "Experimental Nutrimat loop nature '" + natureId() + "' — " + loopType()
                + ". See specification/nutrimat-engine.md.";
    }

    @Override
    public String version() {
        return "0.1.0";
    }

    /** Every nature names the deferred tools in its prompt and reloads its surface after an activation. */
    @Override
    public boolean supportsDeferredTools() {
        return true;
    }

    @Override
    public Set<String> allowedTools() {
        return ENGINE_DEFAULT_TOOLS;
    }

    // ──────────────────── Lifecycle ────────────────────

    @Override
    public final void start(ThinkProcessDocument process, ThinkEngineContext ctx) {
        log.info(
                "Nutrimat[{}].start tenant='{}' session='{}' id='{}'",
                natureId(),
                process.getTenantId(),
                process.getSessionId(),
                process.getId());
        // No greeting on start — same reasoning as Ford: workers spawned
        // with steerContent drain that input immediately, and an interactive
        // process's first /process-steer drives the engine.
        thinkProcessService.updateStatus(process.getId(), ThinkProcessStatus.IDLE);
    }

    @Override
    public final void resume(ThinkProcessDocument process, ThinkEngineContext ctx) {
        log.debug("Nutrimat[{}].resume id='{}'", natureId(), process.getId());
        thinkProcessService.updateStatus(process.getId(), ThinkProcessStatus.IDLE);
    }

    @Override
    public final void suspend(ThinkProcessDocument process, ThinkEngineContext ctx) {
        log.debug("Nutrimat[{}].suspend id='{}'", natureId(), process.getId());
        thinkProcessService.updateStatus(process.getId(), ThinkProcessStatus.SUSPENDED);
    }

    @Override
    public final void steer(ThinkProcessDocument process, ThinkEngineContext ctx, SteerMessage message) {
        // Single-message entry — wrap in a one-element inbox and route
        // through the same drain-aware path the default runTurn uses.
        runTurnFor(process, ctx, List.of(message));
    }

    /**
     * Drain the whole inbox once per pass and fold it into a single LLM
     * round-trip — the auto-wakeup loop. Without this override the framework
     * would call {@link #steer} per drained message, burning an LLM call per
     * ProcessEvent and preventing the model from seeing UserChatInput +
     * worker reply in the same turn.
     */
    @Override
    public final void runTurn(ThinkProcessDocument process, ThinkEngineContext ctx) {
        while (true) {
            List<SteerMessage> drained = ctx.drainPending();
            if (drained.isEmpty()) return;
            TurnOutcome outcome = runTurnFor(process, ctx, drained);
            // Stop draining after a turn that closed or parked the
            // process. A hard-failure turn (exhausted error, LLM collapse)
            // closes a worker terminally INCOMPLETE — any messages that a
            // mid-turn child worker pushed into the inbox while it was
            // running must NOT spin another turn on the closed process
            // (observed live: redbull exhausted at 40, children replied
            // mid-turn, the drain loop kept the dead worker working). The
            // same applies to an interrupted turn (ESC / /pause parks the
            // process, the pending queue stays for the resume) and to a
            // terminal state anyone else set.
            ThinkProcessStatus status = thinkProcessService
                    .findById(process.getId())
                    .map(ThinkProcessDocument::getStatus)
                    .orElse(ThinkProcessStatus.CLOSED);
            if (status == ThinkProcessStatus.CLOSED
                    || status == ThinkProcessStatus.PAUSED
                    || status == ThinkProcessStatus.SUSPENDED
                    || outcome.interrupted()) {
                log.info(
                        "Nutrimat[{}].runTurn id='{}' stopping drain loop (status={}, interrupted={}) — "
                                + "pending messages stay in the queue",
                        natureId(),
                        process.getId(),
                        status,
                        outcome.interrupted());
                return;
            }
        }
    }

    @Override
    public final void stop(ThinkProcessDocument process, ThinkEngineContext ctx) {
        log.info("Nutrimat[{}].stop id='{}'", natureId(), process.getId());
        thinkProcessService.closeProcess(process.getId(), CloseReason.STOPPED);
    }

    // ──────────────────── One turn (the shell) ────────────────────

    private TurnOutcome runTurnFor(ThinkProcessDocument process, ThinkEngineContext ctx, List<SteerMessage> inbox) {

        thinkProcessService.updateStatus(process.getId(), ThinkProcessStatus.RUNNING);
        // START-point guards fire per genuine user turn, before prompt
        // assembly (skill-trigger matching, active-skill resolution).
        // Fail-open; guard-injected turns fire nothing.
        guardService.guardsOnTurnStart(process, inbox);
        boolean awaitingUserInput = false;

        // Exhausted hard-stop semantics (redbull): once a PRIMARY hit its
        // hard budget, the loop's work is OVER — background events that pile
        // up afterwards (exec_finished & friends) must not spin another
        // loop. Only an explicit user message (e.g. "continue") starts the
        // next loop run. See the awaitingUserContinue flag in nutrimatState.
        if (exhaustedStopsUntilUserInput()
                && process.getParentProcessId() == null
                && awaitingUserContinue(process)
                && inbox.stream().noneMatch(m -> m instanceof SteerMessage.UserChatInput)) {
            narrate(
                    ctx,
                    process,
                    "loop closed after exhausted — discarded " + inbox.size()
                            + " background event(s); send a message ('continue') to start the next loop");
            // Park the process: work is over until the user speaks. This
            // return path is outside the try/finally below — set the status
            // explicitly (the outcome's awaitingUserInput=true mirrors it).
            thinkProcessService.updateStatus(process.getId(), ThinkProcessStatus.BLOCKED);
            return TurnOutcome.terminal("", true);
        }
        // The mirror case of the gate above: a user kick onto the closed
        // gate REOPENS the loop and starts a new run. Persist the fresh
        // run state now — not at turn end — so //nutrimat status mid-run
        // shows the open run instead of the stale closed one, and the
        // run's turn counter starts from zero again. The iteration budget
        // is fresh per turn anyway (runLoop counts locally); only the
        // persisted run observability needed the reset.
        if (exhaustedStopsUntilUserInput()
                && process.getParentProcessId() == null
                && awaitingUserContinue(process)
                && inbox.stream().anyMatch(m -> m instanceof SteerMessage.UserChatInput)) {
            narrate(ctx, process, "loop reopened by user input — starting the next loop run");
            persistRunStart(process);
        }
        // True iff this turn exited via a hard-failure path (budget
        // exhausted / LLM collapse / exhausted exception). For sub-process
        // workers this triggers a terminal close — a worker that cannot make
        // further progress on its own must not pin the parent's delegation
        // pointer to a dead-end.
        boolean hardFailure = false;
        boolean interrupted = false;
        boolean interruptForcePause = false;
        try {
            ChatMessageService chatLog = ctx.chatMessageService();
            // Persist UserChatInput entries to chat history so future turns
            // see them; collect the joined text for skill-trigger matching.
            // Non-UCI items (ProcessEvent, ToolResult, …) are turn-local.
            StringBuilder userTextForTriggers = new StringBuilder();
            List<SteerMessage> extras = new ArrayList<>();
            for (SteerMessage m : inbox) {
                if (m instanceof SteerMessage.UserChatInput uci
                        && uci.content() != null
                        && !uci.content().isBlank()) {
                    chatLog.append(ChatMessageDocument.builder()
                            .tenantId(process.getTenantId())
                            .sessionId(process.getSessionId())
                            .thinkProcessId(process.getId())
                            .role(ChatRole.USER)
                            .content(uci.content())
                            .build());
                    if (userTextForTriggers.length() > 0) userTextForTriggers.append('\n');
                    userTextForTriggers.append(uci.content());
                } else if (!(m instanceof SteerMessage.UserChatInput)) {
                    extras.add(m);
                }
            }
            String userInput = userTextForTriggers.toString();
            if (!userInput.isBlank()) {
                skillTriggerMatcher.detectAndActivate(process, userInput);
            }

            EngineChatFactory.EngineChatBundle chatBundle = engineChatFactory.forProcess(process, ctx, name());
            AiChat aiChat = chatBundle.chat();
            AiChatConfig config = chatBundle.primaryConfig();

            List<ResolvedSkill> activeSkills = resolveActiveSkills(process);

            ContextToolsApi tools = ctx.tools().withAdditional(skillTurnSupport.turnTools(process, activeSkills));
            ToolSurface toolSurface = new ToolSurface(tools, () -> reloadTools(process, ctx));
            ModelInfo modelInfo = modelCatalog.lookupOrDefault(
                    process.getTenantId(),
                    process.getProjectId(),
                    config.providerInstance(),
                    config.provider(),
                    config.modelName());

            ModelSize effectiveSize = ModelSize.parseOrAuto(paramString(process, "modelSize", null), modelInfo.size());
            List<ChatMessage> messages =
                    buildPromptMessages(process, chatLog, extras, modelInfo, effectiveSize, activeSkills, tools);
            CompactionResult compactResult =
                    memoryCompactionService.compactIfNeeded(process, config, messages, modelInfo);
            if (compactResult.compacted()) {
                log.info(
                        "Nutrimat[{}].turn id='{}' compaction ok: {} msgs → {} chars (memory='{}')",
                        natureId(),
                        process.getId(),
                        compactResult.messagesCompacted(),
                        compactResult.summaryChars(),
                        compactResult.memoryId());
                // Rebuild the prompt: the active-history shrunk and a new
                // ARCHIVED_CHAT memory pinned the summary at top.
                messages = buildPromptMessages(process, chatLog, extras, modelInfo, effectiveSize, activeSkills, tools);
            }

            LoopInputs in = new LoopInputs(
                    aiChat,
                    toolSurface,
                    UnaryOperator.identity(),
                    messages,
                    paramBool(process, "validation", false),
                    config.providerInstance() + ":" + config.modelName(),
                    userInput);
            LoopStats stats = new LoopStats();
            TurnOutcome outcome;
            try {
                outcome = runLoop(process, ctx, in, stats);
            } catch (NutrimatInterruptedException e) {
                // round() saw ESC / pause before the next model call — from
                // the default kernel or from a nature's own loop alike.
                outcome = TurnOutcome.interrupted(e.forcePause());
            } catch (NutrimatExhaustedException e) {
                // The nature's exhausted policy is a hard failure: the error
                // IS the turn outcome. No best-free-text rescue — a rescued
                // partial would disguise the failure the nature deliberately
                // reports (redbull).
                log.warn("Nutrimat[{}] id='{}' exhausted: {}", natureId(), process.getId(), e.getMessage());
                outcome = TurnOutcome.failed("⚠️ TASK FAILED — " + e.getMessage());
            }
            if (outcome.interrupted()) {
                interrupted = true;
                interruptForcePause = outcome.interruptForcePause();
                ctx.historyTagSink().discard();
                log.info(
                        "Nutrimat[{}].turn id='{}' interrupted (forcePause={}) — parking, no answer surfaced",
                        natureId(),
                        process.getId(),
                        interruptForcePause);
                persistNutrimatState(process, stats, outcome);
                return outcome;
            }
            if (outcome.recovered()) {
                hardFailure = true;
            }
            awaitingUserInput = outcome.awaitingUserInput();
            persistNutrimatState(process, stats, outcome);
            String finalText = outcome.finalText();

            // Hard-failure worker: the reply is the parent's ONLY signal about
            // the worker's fate (a parent watching over the Working WS does not
            // get the FAILED ProcessEvent rendered) — spell out that this is a
            // force-abort and the text below is partial-not-answer.
            if (hardFailure && outcome.wrapPartial() && process.getParentProcessId() != null) {
                finalText = "⚠️ TASK FAILED — this worker was "
                        + "force-stopped after " + stats.iterationsConsumed
                        + " processing steps (budget or wallclock net). "
                        + "It is now CLOSED and cannot be resumed. The task is UNFINISHED: "
                        + "the text below is PARTIAL progress only, NOT an answer — do not "
                        + "treat it as done, and do not assume the remaining steps ran. To "
                        + "carry the task further, start a fresh worker (tighter scope or a "
                        + "higher step limit).\n\nPartial progress:\n\n" + finalText;
            }
            // Primary continue-gate hint: tell the user how the closed loop
            // reopens — background events are being discarded until they speak.
            if (hardFailure && process.getParentProcessId() == null && exhaustedStopsUntilUserInput()) {
                finalText = finalText
                        + "\n\nThe loop is closed — background events are ignored from here. "
                        + "Send a message (e.g. 'continue') to start the next loop run.";
            }

            ChatMessageDocument saved = chatLog.append(ChatMessageDocument.builder()
                    .tenantId(process.getTenantId())
                    .sessionId(process.getSessionId())
                    .thinkProcessId(process.getId())
                    .role(ChatRole.ASSISTANT)
                    .content(finalText)
                    .build());
            if (saved != null && saved.getId() != null) {
                ctx.historyTagSink().flushTo(saved.getId(), chatLog);
            }

            // Emit the semantic reply on the explicit channel — parent inbox
            // + session clients — independent of the lane-status below.
            if (finalText != null && !finalText.isBlank()) {
                Instant inResponseToAt = lastUserInputAt(inbox);
                ctx.emitReply(finalText, inResponseToAt, null);
            }

            String preview = finalText.length() > 120 ? finalText.substring(0, 120) + "…" : finalText;
            log.info(
                    "Nutrimat[{}].steer id='{}' awaiting={} -> '{}'",
                    natureId(),
                    process.getId(),
                    awaitingUserInput,
                    preview);
            return outcome;
        } finally {
            dropOneShotSkills(process);
            if (interrupted) {
                if (interruptForcePause) {
                    thinkProcessService.updateStatus(process.getId(), ThinkProcessStatus.PAUSED);
                }
            } else if (hardFailure && process.getParentProcessId() != null) {
                // Sub-process worker hit its hard limit. The reply has already
                // been appended and emitted; close terminally so the parent's
                // delegation pointer releases and the parent learns the task
                // did not finish (CLOSED+INCOMPLETE → FAILED ProcessEvent).
                log.info(
                        "Nutrimat[{}] id='{}' worker hard-failure — closing INCOMPLETE so parent '{}' "
                                + "releases delegation pointer and learns the task did not finish",
                        natureId(),
                        process.getId(),
                        process.getParentProcessId());
                thinkProcessService.closeProcess(process.getId(), CloseReason.INCOMPLETE);
            } else {
                ThinkProcessStatus exitStatus =
                        awaitingUserInput ? ThinkProcessStatus.BLOCKED : ThinkProcessStatus.IDLE;
                thinkProcessService.updateStatus(process.getId(), exitStatus);
            }
        }
    }

    // ──────────────────── The nature's loop ────────────────────

    /**
     * The loop of one turn — owned entirely by the nature. Build it from the
     * primitives: {@link #round} (one model call; it checks the interrupt
     * first, so ESC works in every loop), {@link #dispatchTools},
     * {@link #appendInterimRoundText}, {@link #narrate} / {@link #narrateRound},
     * {@link #report}, {@link #jsonObjectOf}; return a {@link TurnOutcome}.
     * The shell around it — persistence, reply, status, the worker close —
     * stays the base's, so no nature can break the worker contract. Fill
     * {@code stats} for {@code //nutrimat status}.
     *
     * <p>Natures are independent experiments: copying loop code between them
     * is fine, and a property of one nature never leaks into another through
     * this base. {@code janx} is the reference (the Ford worker loop).
     */
    protected abstract TurnOutcome runLoop(
            ThinkProcessDocument process, ThinkEngineContext ctx, LoopInputs in, LoopStats stats);

    // ──────────────────── Loop primitives (for natures that own their loop) ────────────────────

    /**
     * One model call: checks the interrupt first — ESC / {@code /pause} /
     * a status flip throws {@link NutrimatInterruptedException}, which the
     * shell turns into a parked, answer-less turn — then streams one request
     * over the turn's messages (turn-context handlers applied, tool specs
     * attached). Stream failures surface as {@link RuntimeException}; what a
     * failure means is the nature's call.
     */
    protected final AiMessage round(ThinkProcessDocument process, ThinkEngineContext ctx, LoopInputs in) {
        InterruptKind kind = checkInterrupt(process);
        if (kind != InterruptKind.NONE) {
            throw new NutrimatInterruptedException(kind == InterruptKind.FORCE_PAUSE);
        }
        ChatRequest.Builder req =
                ChatRequest.builder().messages(turnContextHandlers.apply(in.messages(), ctx, process));
        if (!in.toolSpecs().isEmpty()) {
            req.toolSpecifications(in.toolSpecs());
        }
        return streamOneIteration(in.aiChat(), req.build(), ctx, process, in.modelAlias())
                .message();
    }

    /**
     * Appends the assistant message and dispatches all of its tool calls,
     * each result appended as a tool-result message. Tool failures are
     * stringified for the model, never thrown. A batch that activated a
     * deferred tool reloads the surface, so the next round offers it.
     * Returns the total result size in chars (the data-relay heuristic's
     * input).
     */
    protected final int dispatchTools(ThinkProcessDocument process, LoopInputs in, AiMessage reply) {
        in.messages().add(reply);
        int chars = 0;
        for (ToolExecutionRequest call : reply.toolExecutionRequests()) {
            String result = invokeOne(in.tools(), call, process.getId());
            if (result != null) chars += result.length();
            in.messages().add(ToolExecutionResultMessage.from(call, result));
        }
        if (ContextToolsApi.activatesTools(reply.toolExecutionRequests())) {
            in.surface().reload();
        }
        return chars;
    }

    /**
     * Dispatches a single tool call and returns its result for the model —
     * for a loop that handles some calls itself (a loop-control tool of its
     * own) and dispatches the rest. Unlike {@link #dispatchTools} it appends
     * nothing: the nature adds the assistant message and every
     * {@code ToolExecutionResultMessage} itself. Failures are stringified,
     * never thrown. A call that activated a deferred tool reloads the surface.
     */
    protected final String invokeTool(ThinkProcessDocument process, LoopInputs in, ToolExecutionRequest call) {
        String result = invokeOne(in.tools(), call, process.getId());
        if (ContextToolsApi.activatesTools(List.of(call))) {
            in.surface().reload();
        }
        return result == null ? "" : result;
    }

    /**
     * The same turn inputs driven by a second model — for a loop that runs
     * two models in one turn (a cheap tool worker plus a strong answer
     * model, or the reverse). Shares the message list, tools and goal with
     * {@code in}; only the chat and the tracked model alias differ.
     * {@code modelSpec} is a model alias or spec as recipes write it
     * ({@code default:analyze}, {@code provider:model}). Resolution failures
     * surface as {@link RuntimeException} — what that means is the nature's
     * call.
     */
    protected final LoopInputs withModel(
            ThinkProcessDocument process, ThinkEngineContext ctx, LoopInputs in, String modelSpec) {
        EngineChatFactory.EngineChatBundle bundle = engineChatFactory.forModelSpec(process, ctx, name(), modelSpec);
        AiChatConfig config = bundle.primaryConfig();
        return new LoopInputs(
                bundle.chat(),
                in.surface(),
                in.toolView(),
                in.messages(),
                in.validation(),
                config.providerInstance() + ":" + config.modelName(),
                in.userGoal());
    }

    /** Whether ESC / stop raised the out-of-band halt flag — for waits a nature does between rounds. */
    protected final boolean haltRequested(ThinkProcessDocument process) {
        return thinkProcessService.isHaltRequested(process.getId());
    }

    /**
     * The JSON object in a model reply, for loops that ask the model for a
     * structured verdict at its stop. Tolerates a Markdown code fence and
     * prose around the object (the outermost {@code { … }} is taken).
     * {@code null} when there is no parseable object — the nature decides
     * how to correct the model.
     */
    protected final @Nullable Map<String, Object> jsonObjectOf(@Nullable String text) {
        if (text == null) return null;
        int start = text.indexOf('{');
        int end = text.lastIndexOf('}');
        if (start < 0 || end <= start) return null;
        try {
            Object parsed = objectMapper.readValue(text.substring(start, end + 1), Map.class);
            if (!(parsed instanceof Map<?, ?> raw)) return null;
            Map<String, Object> out = new java.util.LinkedHashMap<>();
            for (Map.Entry<?, ?> e : raw.entrySet()) {
                if (e.getKey() instanceof String k) out.put(k, e.getValue());
            }
            return out;
        } catch (RuntimeException e) {
            return null;
        }
    }

    // ──────────────────── Control-plane queries and shell policy ────────────────────

    /**
     * The nature's round budget, as a control-plane query — what
     * {@code //nutrimat status} shows and whether {@code //nutrimat set
     * maxturns} applies; {@code 0} = the nature has no budget. The base
     * never enforces it: a budget nature ({@code redbull}, {@code clubmate})
     * reads it in its own loop.
     */
    protected int iterationBudget(ThinkProcessDocument process) {
        return 0;
    }

    /**
     * Whether a hard-failure turn (exhausted / collapse) ends the process's
     * work for good on a <b>primary</b>: background events that arrive
     * afterwards (exec_finished & friends) are discarded instead of spinning
     * another loop, and only an explicit user message — e.g. "continue" —
     * starts the next loop run (which then runs until it exhausts again).
     *
     * <p>Default {@code false} (Ford-like: a primary hard failure parks
     * BLOCKED and every pending message wakes it). {@code redbull} overrides
     * to {@code true} — its "Hard stop by design" promise must survive the
     * wake-up mechanics. {@code clubmate} keeps the default: its exhausted path
     * is judge-mediated (extend or synthesize), not a hard stop.
     */
    protected boolean exhaustedStopsUntilUserInput() {
        return false;
    }

    /**
     * Whether the process is parked in the continue-gate: the last
     * hard-failure turn set {@code nutrimatState.awaitingUserContinue}.
     */
    static boolean awaitingUserContinue(ThinkProcessDocument process) {
        return process.getEngineParams() != null
                && process.getEngineParams().get("nutrimatState") instanceof Map<?, ?> state
                && Boolean.TRUE.equals(state.get("awaitingUserContinue"));
    }

    // ──────────────────── Loop narration ────────────────────

    /** Narration knob: nothing, round counters only, or rounds + decisions. */
    private static final String NARRATION_OFF = "off";

    private static final String NARRATION_ROUNDS = "rounds";

    /**
     * Narration for a loop <b>decision</b> (stop verdict, exhausted policy,
     * continue-gate) — shown in {@code all} mode only: the {@code rounds}
     * mode is the "no decision noise" setting and suppresses exactly these.
     */
    protected final void narrate(ThinkEngineContext ctx, ThinkProcessDocument process, String text) {
        if (text == null || text.isBlank()) return;
        String mode = narrationMode(process);
        if (NARRATION_OFF.equals(mode) || NARRATION_ROUNDS.equals(mode)) return;
        emitNarration(ctx, process, text);
    }

    /**
     * Narration for one loop round (the nature's wording — "round 3/40",
     * the model's own words, …) — shown in {@code all} and {@code rounds}
     * modes.
     */
    protected final void narrateRound(ThinkEngineContext ctx, ThinkProcessDocument process, String text) {
        if (text == null || text.isBlank()) return;
        if (NARRATION_OFF.equals(narrationMode(process))) return;
        emitNarration(ctx, process, text);
    }

    private String narrationMode(ThinkProcessDocument process) {
        return paramString(process, "loopNarration", "all").toLowerCase(java.util.Locale.ROOT);
    }

    /**
     * Emits one dimmed interim note ({@code KIND_INTERIM}) on the user-
     * progress channel — visible in the chat transcript, never part of the
     * LLM context, never routed to the parent's inbox (see
     * {@code ProgressEmitter.emitInterimReply}). Recipe knob
     * {@code params.loopNarration}: {@code all} (default — rounds and every
     * loop decision), {@code rounds} (round notes only), {@code off}.
     */
    private void emitNarration(ThinkEngineContext ctx, ThinkProcessDocument process, String text) {
        // Persist as an interim-kind assistant note (audit/scrollback) — the
        // interim marker filters it out of every LLM-replay / compaction /
        // Prak / RAG path, so the narration never becomes model context.
        // Then live-emit on the user-progress channel (dimmed in the UI).
        // Same shape as Frankie's between-batch narration.
        Map<String, Object> meta = new java.util.LinkedHashMap<>();
        meta.put(ChatMessageDocument.META_KIND, ChatMessageDocument.KIND_INTERIM);
        ctx.chatMessageService()
                .append(ChatMessageDocument.builder()
                        .tenantId(process.getTenantId())
                        .sessionId(process.getSessionId())
                        .thinkProcessId(process.getId())
                        .role(ChatRole.ASSISTANT)
                        .content("[" + natureId() + "] " + text)
                        .meta(meta)
                        .build());
        if (!process.isHiddenFromUi()) {
            ctx.emitInterimReply("[" + natureId() + "] " + text, null);
        }
    }

    /**
     * The report channel — base mechanics, nature-owned timing: a nature
     * calls this whenever an account is due ({@code absint} at every natural
     * stop, {@code salitos} with its judge verdict). The text is appended to
     * the persisted loop state ({@code nutrimatState.roundReports}, capped,
     * live — visible in {@code //nutrimat status} mid-turn) and pushed to the
     * client as a notification. Never blocks the turn.
     */
    protected final void report(ThinkProcessDocument process, String text) {
        if (text == null || text.isBlank()) return;
        appendRoundReport(process, text);
        notifyRoundReport(process, text);
    }

    /** Appends one report to the persisted round-report list — observability,
     *  never business logic: a persist failure is logged and swallowed. */
    private void appendRoundReport(ThinkProcessDocument process, String text) {
        try {
            Map<String, Object> params = new java.util.LinkedHashMap<>();
            if (process.getEngineParams() != null) {
                params.putAll(process.getEngineParams());
            }
            Map<String, Object> state = new java.util.LinkedHashMap<>();
            if (params.get("nutrimatState") instanceof Map<?, ?> prev) {
                for (Map.Entry<?, ?> e : prev.entrySet()) {
                    if (e.getKey() instanceof String k) state.put(k, e.getValue());
                }
            }
            List<String> reports = new ArrayList<>();
            if (state.get("roundReports") instanceof List<?> prevReports) {
                for (Object r : prevReports) {
                    if (r instanceof String s && !s.isBlank()) reports.add(s);
                }
            }
            reports.add(text);
            if (reports.size() > MAX_ROUND_REPORTS) {
                reports = new ArrayList<>(reports.subList(reports.size() - MAX_ROUND_REPORTS, reports.size()));
            }
            state.put("roundReports", reports);
            writeNutrimatState(process, state);
        } catch (RuntimeException e) {
            log.debug(
                    "Nutrimat[{}] id='{}' round-report persist failed: {}", natureId(), process.getId(), e.toString());
        }
    }

    /**
     * Pushes a report on the notify side-channel — session-bound, transient,
     * no replay (see
     * {@code specification/user-notification-channel.md}). Same audience
     * guard as the narration: a process hidden from the UI records its
     * reports but stays silent.
     */
    private void notifyRoundReport(ThinkProcessDocument process, String report) {
        if (process.isHiddenFromUi()) return;
        String text = report.length() > NOTIFY_TEXT_LIMIT ? report.substring(0, NOTIFY_TEXT_LIMIT) + "…" : report;
        notifications.publish(process, text, NotificationSeverity.INFO);
    }

    /**
     * Persists one intermediate round's text as an interim working-log
     * message — fired exactly when the loop is known to go on (tool calls
     * dispatched, judge pushed back), so the text can never become the
     * turn reply. It is the experiment's observable: what the model actually
     * said each round, at the right point in time. {@code kind=interim}
     * keeps it out of every LLM-replay/compaction/Prak/RAG path
     * ({@code ChatMessageService.activeHistory} filters it); the UI
     * scrollback keeps it (dimmed), and the live client supersedes its
     * streaming draft with the appended frame. Blank rounds (tool calls
     * only, no text) are silently skipped. Same shape as Frankie's
     * {@code persistInterimAssistantReply}.
     */
    protected final void appendInterimRoundText(ThinkEngineContext ctx, ThinkProcessDocument process, String text) {
        if (text == null || text.isBlank()) return;
        Map<String, Object> meta = new java.util.LinkedHashMap<>();
        meta.put(ChatMessageDocument.META_KIND, ChatMessageDocument.KIND_INTERIM);
        ctx.chatMessageService()
                .append(ChatMessageDocument.builder()
                        .tenantId(process.getTenantId())
                        .sessionId(process.getSessionId())
                        .thinkProcessId(process.getId())
                        .role(ChatRole.ASSISTANT)
                        .content(text)
                        .meta(meta)
                        .build());
        if (!process.isHiddenFromUi()) {
            ctx.emitInterimReply(text, null);
        }
    }

    // ──────────────────── Loop statistics ────────────────────

    /** Mutable per-turn loop statistics — filled by the kernel, persisted by the shell. */
    public static final class LoopStats {
        public int iterationsConsumed;
        public int stopCandidates;
        public int extensions;
    }

    /**
     * Persists the turn's loop statistics under {@code engineParams.nutrimatState}
     * so {@code //nutrimat status} can show what the last turn actually did.
     * {@code turns} counts turns of the <em>current run</em>: a run start
     * (user kick reopening the continue-gate, {@link #persistRunStart})
     * zeroes it, this method increments it. Never fails the turn — this is
     * observability, not business logic.
     */
    private void persistNutrimatState(ThinkProcessDocument process, LoopStats stats, TurnOutcome outcome) {
        try {
            Map<String, Object> params = new java.util.LinkedHashMap<>();
            if (process.getEngineParams() != null) {
                params.putAll(process.getEngineParams());
            }
            int turns = 1;
            if (params.get("nutrimatState") instanceof Map<?, ?> prev && prev.get("turns") instanceof Number n) {
                turns = n.intValue() + 1;
            }
            String lastOutcome = "terminal";
            if (outcome.recovered()) {
                lastOutcome = "hardFailure";
            } else if (outcome.interrupted()) {
                lastOutcome = "interrupted";
            }
            Map<String, Object> state = new java.util.LinkedHashMap<>();
            state.put("nature", natureId());
            state.put("lastTurnAt", Instant.now().toString());
            state.put("lastOutcome", lastOutcome);
            state.put("iterationsConsumed", stats.iterationsConsumed);
            state.put("stopCandidates", stats.stopCandidates);
            state.put("extensions", stats.extensions);
            state.put("turns", turns);
            // Round reports were persisted live by report() (nature-timed
            // accounting) — carry the run's list over into the fresh turn
            // state, capped to the newest MAX_ROUND_REPORTS entries.
            if (params.get("nutrimatState") instanceof Map<?, ?> prev
                    && prev.get("roundReports") instanceof List<?> prevReports) {
                List<String> reports = new ArrayList<>();
                for (Object r : prevReports) {
                    if (r instanceof String s && !s.isBlank()) reports.add(s);
                }
                if (reports.size() > MAX_ROUND_REPORTS) {
                    reports = new ArrayList<>(reports.subList(reports.size() - MAX_ROUND_REPORTS, reports.size()));
                }
                if (!reports.isEmpty()) {
                    state.put("roundReports", reports);
                }
            }
            // redbull's continue-gate: a hard-failure turn on a primary parks the
            // process "awaiting user input" — background events are discarded
            // until an explicit user message starts the next loop run.
            state.put(
                    "awaitingUserContinue",
                    exhaustedStopsUntilUserInput() && process.getParentProcessId() == null && outcome.recovered());
            writeNutrimatState(process, state);
        } catch (RuntimeException e) {
            log.debug("Nutrimat[{}] id='{}' state persist failed: {}", natureId(), process.getId(), e.toString());
        }
    }

    /**
     * Run-start state for the continue-gate: the user's kick just
     * reopened a closed loop. Writes the fresh run <em>immediately</em>
     * (not at turn end) so the state never claims a closed loop while
     * the new run is already working, and the per-run {@code turns}
     * counter starts from zero again. Never fails the turn —
     * observability, not business logic.
     */
    private void persistRunStart(ThinkProcessDocument process) {
        try {
            Map<String, Object> state = new java.util.LinkedHashMap<>();
            state.put("nature", natureId());
            state.put("lastTurnAt", Instant.now().toString());
            state.put("lastOutcome", "running");
            state.put("iterationsConsumed", 0);
            state.put("stopCandidates", 0);
            state.put("extensions", 0);
            state.put("turns", 0);
            state.put("awaitingUserContinue", false);
            writeNutrimatState(process, state);
        } catch (RuntimeException e) {
            log.debug("Nutrimat[{}] id='{}' run-start persist failed: {}", natureId(), process.getId(), e.toString());
        }
    }

    /** Merges {@code state} under {@code engineParams.nutrimatState} and persists it. */
    private void writeNutrimatState(ThinkProcessDocument process, Map<String, Object> state) {
        Map<String, Object> params = new java.util.LinkedHashMap<>();
        if (process.getEngineParams() != null) {
            params.putAll(process.getEngineParams());
        }
        params.put("nutrimatState", state);
        process.setEngineParams(params);
        thinkProcessService.replaceEngineParams(process.getId(), params);
    }
    // ──────────────────── Loop vocabulary ────────────────────

    /**
     * Everything the loop mechanics need. Fixed per turn except the tool
     * surface, which grows when a deferred tool is activated: {@link #toolSpecs()}
     * and {@link #tools()} read it live, so a nature asks for them per round
     * instead of keeping them.
     *
     * @param surface the turn's tools, shared by every copy of these inputs
     * @param toolView what a round offers of the surface's specs
     */
    public record LoopInputs(
            AiChat aiChat,
            ToolSurface surface,
            UnaryOperator<List<ToolSpecification>> toolView,
            List<ChatMessage> messages,
            boolean validation,
            String modelAlias,
            String userGoal) {

        /** Inputs over a surface that stays as given — nothing to reload it from. */
        public LoopInputs(
                AiChat aiChat,
                List<ToolSpecification> toolSpecs,
                ContextToolsApi tools,
                List<ChatMessage> messages,
                boolean validation,
                String modelAlias,
                String userGoal) {
            this(aiChat, ToolSurface.fixed(tools), ignored -> toolSpecs, messages, validation, modelAlias, userGoal);
        }

        /** The specs the next model call offers. */
        public List<ToolSpecification> toolSpecs() {
            return toolView.apply(surface.specs());
        }

        /** The dispatcher behind the current surface. */
        public ContextToolsApi tools() {
            return surface.tools();
        }

        /**
         * The same inputs offering exactly {@code specs} — e.g. {@code List.of()}
         * for a tool-less planning or reflection round. Shares messages and
         * surface.
         */
        public LoopInputs withToolSpecs(List<ToolSpecification> specs) {
            return withView(ignored -> specs);
        }

        /**
         * The same inputs offering a derivation of the current specs — e.g.
         * plus a loop-control tool of the nature's own. Applied on every read,
         * so a later activation shows up too.
         */
        public LoopInputs withDerivedToolSpecs(UnaryOperator<List<ToolSpecification>> derivation) {
            UnaryOperator<List<ToolSpecification>> current = toolView;
            return withView(base -> derivation.apply(current.apply(base)));
        }

        private LoopInputs withView(UnaryOperator<List<ToolSpecification>> view) {
            return new LoopInputs(aiChat, surface, view, messages, validation, modelAlias, userGoal);
        }
    }

    /** Mid-loop interrupt kinds. */
    protected enum InterruptKind {
        NONE,
        /** Bail, leave the status as-is. */
        BAIL,
        /** Out-of-band halt flag — clear it and park PAUSED. */
        FORCE_PAUSE
    }

    private InterruptKind checkInterrupt(ThinkProcessDocument process) {
        ThinkProcessStatus liveStatus = thinkProcessService
                .findById(process.getId())
                .map(ThinkProcessDocument::getStatus)
                .orElse(process.getStatus());
        if (liveStatus == ThinkProcessStatus.SUSPENDED
                || liveStatus == ThinkProcessStatus.PAUSED
                || liveStatus == ThinkProcessStatus.CLOSED) {
            log.info(
                    "Nutrimat[{}] id='{}' tool-loop interrupt (status={}) — exiting",
                    natureId(),
                    process.getId(),
                    liveStatus);
            return InterruptKind.BAIL;
        }
        if (thinkProcessService.isHaltRequested(process.getId())) {
            log.info("Nutrimat[{}] id='{}' tool-loop halt requested — exiting (PAUSED)", natureId(), process.getId());
            thinkProcessService.clearHalt(process.getId());
            return InterruptKind.FORCE_PAUSE;
        }
        return InterruptKind.NONE;
    }

    // ──────────────────── Turn outcome ────────────────────

    /**
     * Outcome of one full tool-loop turn — what the shell needs to decide on
     * the persistent assistant message and the next process status.
     */
    public record TurnOutcome(
            String finalText,
            boolean awaitingUserInput,
            /**
             * {@code true} on a hard-failure path (budget exhausted / LLM
             * collapse / exhausted exception). A worker with a parent closes
             * terminal {@code INCOMPLETE} so the delegation pointer releases.
             */
            boolean recovered,
            /** {@code true} when a mid-loop interrupt bailed the loop. */
            boolean interrupted,
            /** Halt-flag interrupt → park PAUSED; status-flip → leave as-is. */
            boolean interruptForcePause,
            /**
             * {@code true} when {@code finalText} is partial-not-answer
             * material that must be framed as such toward a parent. Error
             * outcomes state their own failure and are never wrapped.
             */
            boolean wrapPartial) {

        public static TurnOutcome terminal(String text, boolean awaiting) {
            return new TurnOutcome(text, awaiting, false, false, false, false);
        }

        /** Ford-style recovery: partial work carried out of a failed loop. */
        public static TurnOutcome recovered(String text) {
            return new TurnOutcome(text, true, true, false, false, true);
        }

        /** Visible error outcome — the text IS the failure report. */
        public static TurnOutcome failed(String text) {
            return new TurnOutcome(text, true, true, false, false, false);
        }

        public static TurnOutcome interrupted(boolean forcePause) {
            return new TurnOutcome("", false, false, true, forcePause, false);
        }
    }

    // ──────────────────── Streaming + tool mechanics ────────────────────

    /** Reply message + its text, so callers don't call {@code text()} twice. */
    private record StreamResult(AiMessage message, String text) {}

    /**
     * Runs a single streaming request and returns the complete assistant
     * message along with the accumulated text. Text partials are chunk-batched
     * and published as {@link MessageType#CHAT_MESSAGE_STREAM_CHUNK}.
     */
    private StreamResult streamOneIteration(
            AiChat aiChat,
            ChatRequest request,
            ThinkEngineContext ctx,
            ThinkProcessDocument process,
            String modelAlias) {
        CompletableFuture<ChatResponse> done = new CompletableFuture<>();
        ClientEventPublisher events = ctx.events();
        String sessionId = process.getSessionId();
        long startMs = System.currentTimeMillis();

        ChunkBatcher batcher = new ChunkBatcher(
                streamingProperties.getChunkCharThreshold(), streamingProperties.getChunkFlushMs(), chunk -> {
                    ChatMessageChunkData data = ChatMessageChunkData.builder()
                            .thinkProcessId(process.getId())
                            .processName(process.getName())
                            .role(ChatRole.ASSISTANT)
                            .chunk(chunk)
                            .build();
                    events.publish(sessionId, MessageType.CHAT_MESSAGE_STREAM_CHUNK, data);
                });

        aiChat.streamingChatModel().chat(request, new StreamingChatResponseHandler() {
            @Override
            public void onPartialResponse(String partial) {
                if (partial == null || partial.isEmpty()) return;
                try {
                    batcher.accept(partial);
                } catch (RuntimeException e) {
                    log.warn("Nutrimat chunk-publish threw: {}", e.toString());
                }
            }

            @Override
            public void onCompleteResponse(ChatResponse complete) {
                batcher.flush();
                done.complete(complete);
            }

            @Override
            public void onError(Throwable error) {
                batcher.flush();
                done.completeExceptionally(error);
            }
        });

        try {
            // Bound the wait — a provider stream that never fires its
            // callbacks would otherwise block the lane virtual-thread forever.
            ChatResponse response = done.get(STREAM_TIMEOUT_MINUTES, TimeUnit.MINUTES);
            llmCallTracker.record(process, request, response, System.currentTimeMillis() - startMs, modelAlias);
            AiMessage reply = response.aiMessage();
            return new StreamResult(reply, reply.text() == null ? "" : reply.text());
        } catch (TimeoutException e) {
            done.cancel(true);
            throw new AiChatException(name() + " streaming timed out after " + STREAM_TIMEOUT_MINUTES + "m", e);
        } catch (ExecutionException e) {
            Throwable cause = e.getCause() != null ? e.getCause() : e;
            throw new AiChatException(name() + " streaming failed: " + cause.getMessage(), e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new AiChatException(name() + " streaming interrupted", e);
        }
    }

    /**
     * The turn's tool surface as it is now: what {@code ctx.tools()} offers
     * after an activation, plus the tools of the process's active skills.
     */
    private ContextToolsApi reloadTools(ThinkProcessDocument process, ThinkEngineContext ctx) {
        ThinkProcessDocument fresh =
                thinkProcessService.findById(process.getId()).orElse(process);
        return ctx.tools().withAdditional(skillTurnSupport.turnTools(fresh, resolveActiveSkills(fresh)));
    }

    /**
     * Dispatches one tool call and returns the JSON-encoded result (or a
     * readable error string) for the LLM. All failures are stringified rather
     * than thrown — the model should see them and retry or give up gracefully.
     */
    private String invokeOne(ContextToolsApi tools, ToolExecutionRequest call, String processId) {
        Map<String, Object> params;
        try {
            params = parseArgs(call.arguments());
        } catch (RuntimeException e) {
            log.warn(
                    "Nutrimat[{}] id='{}' tool='{}' bad arguments: {}",
                    natureId(),
                    processId,
                    call.name(),
                    e.getMessage());
            return errorJson("Invalid tool arguments: " + e.getMessage());
        }
        try {
            Map<String, Object> result = tools.invoke(call.name(), params);
            return objectMapper.writeValueAsString(result);
        } catch (ToolException e) {
            log.info(
                    "Nutrimat[{}] id='{}' tool='{}' returned error: {}",
                    natureId(),
                    processId,
                    call.name(),
                    e.getMessage());
            return errorJson(e);
        } catch (RuntimeException e) {
            log.warn(
                    "Nutrimat[{}] id='{}' tool='{}' unexpected failure: {}",
                    natureId(),
                    processId,
                    call.name(),
                    e.toString());
            return errorJson("Tool failed: " + e.getMessage());
        }
    }

    @SuppressWarnings("unchecked")
    private Map<String, Object> parseArgs(String raw) {
        if (raw == null || raw.isBlank()) {
            return Map.of();
        }
        return objectMapper.readValue(raw, Map.class);
    }

    /** Renders a tool failure for the model in the shared, unmistakable shape. */
    private String errorJson(String message) {
        return ToolErrorPayload.json(objectMapper, message);
    }

    private String errorJson(ToolException e) {
        return ToolErrorPayload.json(objectMapper, e);
    }

    // ──────────────────── Prompt assembly ────────────────────

    private static ChatMessage toLangchain(ChatMessageDocument msg) {
        return de.mhus.vance.brain.chat.ChatHistoryRenderer.toLangchain(msg);
    }

    /**
     * Builds the prompt-message list for one turn: base system prompt,
     * optional skill-section, pinned compaction summary (if any), then active
     * chat history. Re-callable so the shell can rebuild after a mid-turn
     * compaction.
     */
    private List<ChatMessage> buildPromptMessages(
            ThinkProcessDocument process,
            ChatMessageService chatLog,
            List<SteerMessage> inboxExtras,
            ModelInfo modelInfo,
            ModelSize tier,
            List<ResolvedSkill> activeSkills,
            ContextToolsApi tools) {
        List<ChatMessage> messages = new ArrayList<>();
        PromptContextBuilder ctxBuilder =
                PromptContextBuilder.forProcess(process, modelInfo).tier(tier).engine(name());
        clientTurnContextResolver.resolve(process, inboxExtras).applyTo(ctxBuilder);
        ctxBuilder
                .withRunner(runnerSurface.available(process.getTenantId(), process.getProjectId()))
                .withAvailableTools(tools.primary());
        String base = composer.compose(process, engineDefaultPrompt(process), ctxBuilder);
        String memoryBlock = memoryContextLoader.composeBlock(process);
        if (memoryBlock != null && !memoryBlock.isBlank()) {
            base = base + "\n\n" + memoryBlock;
        }
        // Deferred tools are named here, so the model knows what it can activate.
        String discoveryBlock = tools.discoveryBlockMarkdown();
        if (!discoveryBlock.isBlank()) {
            base = base + discoveryBlock;
        }
        messages.add(SystemMessage.from(base));
        // Budget-demoted half is dynamic, so a changed ranking does not bust the cached prefix.
        String demotedBlock = tools.demotedDiscoveryBlockMarkdown();
        if (!demotedBlock.isBlank()) {
            messages.add(VanceSystemMessage.dynamic(demotedBlock));
        }
        // Pack-level tool usage notes — fires only when a reachable tool's
        // ServerToolConfig.promptHint is non-empty.
        List<String> hints = tools.activePromptHints();
        if (!hints.isEmpty()) {
            StringBuilder hb = new StringBuilder("## Tool usage notes\n\n");
            for (int i = 0; i < hints.size(); i++) {
                if (i > 0) hb.append("\n\n");
                hb.append(hints.get(i));
            }
            messages.add(SystemMessage.from(hb.toString()));
        }
        String skillSection =
                skillPromptComposer.compose(activeSkills, ctxBuilder.build(), SkillTurnSupport.rawArgsByName(process));
        if (skillSection != null && !skillSection.isBlank()) {
            messages.add(SystemMessage.from(skillSection));
        }
        // "Available skills" — directly behind the active-skills section, one
        // cache break instead of two (same placement as Ford/Frankie).
        String advertisedSkills = skillTurnSupport.advertiseSection(process, activeSkills);
        if (advertisedSkills != null) {
            messages.add(SystemMessage.from(advertisedSkills));
        }
        // Compaction summaries first — plain SystemMessages, so the cache
        // marker stays on the last static block (prompt-caching.md §5a).
        for (MemoryDocument m : memoryService.activeByProcessAndKind(
                process.getTenantId(), process.getId(), MemoryKind.ARCHIVED_CHAT)) {
            messages.add(SystemMessage.from("[Conversation summary from earlier turns]\n" + m.getContent()));
        }
        // Current-date block (recipe-param promptDateGranularity). DYNAMIC.
        promptDateContextResolver.appendDynamicMessage(messages, process, modelInfo == null ? null : modelInfo.size());
        // Client environment (os/shell/cwd/sandbox). DYNAMIC, no-op without
        // a bound CLIENT connection.
        promptDateContextResolver.appendClientEnvMessage(messages, process);
        // Scratchpad slot inventory. DYNAMIC, no-op when nothing was noted.
        scratchpadPromptContributor.appendDynamicMessage(messages, process);
        for (ChatMessageDocument msg : historyStrengthFilter.filter(
                chatLog.activeHistory(process.getTenantId(), process.getSessionId(), process.getId()))) {
            messages.add(toLangchain(msg));
        }
        // Non-UserChatInput inbox items wrapped in the <process-event> /
        // <tool-result> XML markers, with the reply-attribution attributes.
        if (inboxExtras != null) {
            for (SteerMessage m : inboxExtras) {
                String wrapped = renderForLlm(m);
                if (wrapped != null) {
                    messages.add(UserMessage.from(wrapped));
                }
            }
        }
        return messages;
    }

    /**
     * Wraps a non-UserChatInput inbox item in the XML marker the LLM is
     * trained on. Returns {@code null} for items that have no separate
     * rendering (UserChatInput is already in chat history).
     */
    private @Nullable String renderForLlm(SteerMessage m) {
        if (m instanceof SteerMessage.UserChatInput) return null;
        if (m instanceof SteerMessage.ProcessEvent pe) {
            StringBuilder sb = new StringBuilder();
            sb.append("<process-event sourceProcessId=\"")
                    .append(escapeAttr(pe.sourceProcessId()))
                    .append("\"");
            String sourceName = thinkProcessService
                    .findById(pe.sourceProcessId())
                    .map(ThinkProcessDocument::getName)
                    .orElse(null);
            if (sourceName != null && !sourceName.isBlank()) {
                sb.append(" sourceProcessName=\"")
                        .append(escapeAttr(sourceName))
                        .append("\"");
            }
            if (pe.eventId() != null && !pe.eventId().isBlank()) {
                sb.append(" eventId=\"").append(escapeAttr(pe.eventId())).append("\"");
            }
            if (pe.inResponseToAt() != null) {
                sb.append(" respondingToTurnAt=\"")
                        .append(escapeAttr(pe.inResponseToAt().toString()))
                        .append("\"");
            }
            sb.append(" type=\"")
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
            return "<external-command command=\"" + escapeAttr(ec.command()) + "\">"
                    + escapeText(ec.params() == null ? "" : ec.params().toString()) + "</external-command>";
        }
        return null;
    }

    private static String escapeAttr(@Nullable String s) {
        if (s == null) return "";
        return s.replace("&", "&amp;").replace("\"", "&quot;").replace("<", "&lt;");
    }

    private static String escapeText(@Nullable String s) {
        if (s == null) return "";
        return s.replace("&", "&amp;").replace("<", "&lt;");
    }

    /**
     * Resolves the engine-default prompt template for the current turn through
     * the document cascade. The recipe param {@code promptDocument} overrides
     * the shared base path. The returned text is a Pebble template;
     * {@link SystemPromptComposer} renders it with the per-turn context.
     */
    private String engineDefaultPrompt(ThinkProcessDocument process) {
        String basePath = paramString(process, "promptDocument", DEFAULT_PROMPT_PATH);
        return enginePromptResolver.resolve(process, basePath, SYSTEM_PROMPT);
    }

    // ──────────────────── Skills ────────────────────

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
                                        "Nutrimat[{}] id='{}' active skill '{}' no longer resolves — skipping",
                                        natureId(),
                                        process.getId(),
                                        ref.getName()));
            } catch (UnknownSkillException e) {
                log.warn(
                        "Nutrimat[{}] id='{}' active skill '{}' unknown — skipping",
                        natureId(),
                        process.getId(),
                        ref.getName());
            }
        }
        return out;
    }

    private SkillScopeContext scopeFor(ThinkProcessDocument process) {
        SessionDocument session =
                sessionService.findBySessionId(process.getSessionId()).orElse(null);
        String userId = session != null && !session.getUserId().isBlank() ? session.getUserId() : null;
        String projectId = session != null && !session.getProjectId().isBlank() ? session.getProjectId() : null;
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

    // ──────────────────── Helpers ────────────────────

    /**
     * Picks the timestamp of the most recent {@code UserChatInput} in the
     * inbox — used as {@code inResponseToAt} attribution on the emitted REPLY
     * so a parent can tell a fresh reply from a stale one when multiple
     * delegations interleave. {@code null} when the inbox carries no user
     * input.
     */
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

    private static @Nullable Object param(ThinkProcessDocument process, String key) {
        // Runtime overlay (engineParamOverrides) wins over the spawn-static
        // recipe params — the //nutrimat set writes live there.
        Map<String, Object> overrides = process.getEngineParamOverrides();
        if (overrides != null && overrides.containsKey(key)) {
            return overrides.get(key);
        }
        Map<String, Object> p = process.getEngineParams();
        return p == null ? null : p.get(key);
    }

    protected static @Nullable String paramString(ThinkProcessDocument process, String key, @Nullable String fallback) {
        Object v = param(process, key);
        return v instanceof String s && !s.isBlank() ? s : fallback;
    }

    protected static int paramInt(ThinkProcessDocument process, String key, int fallback) {
        Object v = param(process, key);
        if (v instanceof Number n) return n.intValue();
        if (v instanceof String s) {
            try {
                return Integer.parseInt(s.trim());
            } catch (NumberFormatException e) {
                return fallback;
            }
        }
        return fallback;
    }

    protected static boolean paramBool(ThinkProcessDocument process, String key, boolean fallback) {
        Object v = param(process, key);
        if (v instanceof Boolean b) return b;
        if (v instanceof String s) return Boolean.parseBoolean(s.trim());
        return fallback;
    }
}
