package de.mhus.vance.brain.eddie;

import de.mhus.vance.api.chat.ChatRole;
import de.mhus.vance.api.thinkprocess.CloseReason;
import de.mhus.vance.api.thinkprocess.ProcessEventType;
import de.mhus.vance.api.thinkprocess.ThinkProcessStatus;
import de.mhus.vance.brain.ai.AiChat;
import de.mhus.vance.brain.ai.AiChatConfig;
import de.mhus.vance.brain.ai.EngineChatFactory;
import de.mhus.vance.brain.ai.ModelCatalog;
import de.mhus.vance.brain.ai.ModelInfo;
import de.mhus.vance.brain.ai.ModelSize;
import de.mhus.vance.brain.ai.VanceSystemMessage;
import de.mhus.vance.brain.eddie.activity.EddieActivityService;
import de.mhus.vance.brain.enginemessage.EngineMessageRouter;
import de.mhus.vance.brain.events.StreamingProperties;
import de.mhus.vance.brain.memory.MemoryContextLoader;
import de.mhus.vance.brain.progress.LlmCallTracker;
import de.mhus.vance.brain.thinkengine.EnginePromptResolver;
import de.mhus.vance.brain.thinkengine.ParentReport;
import de.mhus.vance.brain.thinkengine.SteerMessage;
import de.mhus.vance.brain.thinkengine.ThinkEngineContext;
import de.mhus.vance.brain.thinkengine.action.AskUserQuestions;
import de.mhus.vance.brain.thinkengine.action.EngineAction;
import de.mhus.vance.brain.thinkengine.action.StructuredActionEngine;
import de.mhus.vance.brain.thinkengine.action.StructuredActionEngine.ActionLoopResult;
import de.mhus.vance.brain.tools.ContextToolsApi;
import de.mhus.vance.brain.tools.runner.RunnerSurface;
import de.mhus.vance.brain.usermemory.UserMemoryService;
import de.mhus.vance.shared.activity.EddieActivityEntry;
import de.mhus.vance.shared.chat.ChatMessageDocument;
import de.mhus.vance.shared.chat.ChatMessageService;
import de.mhus.vance.shared.home.HomeBootstrapService;
import de.mhus.vance.shared.session.SessionDocument;
import de.mhus.vance.shared.thinkprocess.ThinkProcessDocument;
import de.mhus.vance.shared.thinkprocess.ThinkProcessService;
import de.mhus.vance.toolpack.ToolException;
import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.data.message.ChatMessage;
import dev.langchain4j.data.message.SystemMessage;
import dev.langchain4j.data.message.UserMessage;
import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;
import lombok.extern.slf4j.Slf4j;
import org.jspecify.annotations.Nullable;
import org.springframework.core.io.ClassPathResource;
import org.springframework.stereotype.Component;
import tools.jackson.databind.ObjectMapper;

/**
 * Vance — the per-user personal hub engine, running in the user's
 * Home project.
 *
 * <p>Eddie is a structured-action engine ({@link
 * StructuredActionEngine}): she emits one {@link EddieActionSchema}
 * action per turn instead of free-form tool-calls. The vocabulary
 * differs from Arthur's because Eddie has two extra concerns —
 * <b>cross-project orchestration</b> ({@code DELEGATE_PROJECT} +
 * {@code STEER_PROJECT}) and <b>output routing between voice and
 * inbox</b> ({@code RELAY} vs {@code RELAY_INBOX}). Common actions
 * ({@code ANSWER}, {@code ASK_USER}, {@code WAIT}, {@code REJECT})
 * are shared with Arthur.
 *
 * <p>Eddie reads aloud. Her chat-replies are voice-friendly — full
 * sentences, no Markdown lists or headers. Long structured outputs
 * from worker projects (recipes, plans, analyses) go through
 * {@code RELAY_INBOX}: the worker's content lands in the user's
 * inbox, and Eddie speaks a one-line announcement. The decision
 * "speak vs save" is semantic — Eddie judges based on the user's
 * intent and the situation, not a hard size threshold.
 *
 * <p>Hub-specific machinery (Activity-Log writes, peer-recap on
 * resume, peer-event handling) hooks around the action layer.
 * Activity-Log entries are written by the underlying tools
 * ({@code project_create}, {@code project_chat_send}, …) when
 * Eddie's action handlers invoke them — no separate wiring needed.
 *
 * <p>See {@code specification/eddie-engine.md}.
 */
@Component
@Slf4j
public class EddieEngine extends StructuredActionEngine {

    public static final String NAME = "eddie";
    public static final String VERSION = "0.2.0";

    public static final String GREETING = "Hi, I'm Eddie. What can I take off your plate?";

    /**
     * Eddie's engine-base allow-set is intentionally <b>empty</b>
     * (unrestricted). The recipe cascade in {@code eddie.yaml} drives
     * primary / deferred / removed classification via
     * {@link de.mhus.vance.brain.tools.ContextToolsApi#classify} —
     * when {@code base.isEmpty()} that function expands the pool to
     * every dispatchable tool and applies the recipe's
     * Add/Remove/Defer overlays.
     *
     * <p>Same pattern as Arthur. The previous static
     * {@code ALLOWED_TOOLS} / {@code LLM_VISIBLE_TOOLS} pair carried
     * the per-tool maintenance burden of remembering every new write
     * tool — that's now label-driven (recipe defers
     * {@code @write}/{@code @executive}/{@code @side-effect}) plus a
     * small handful of explicit destructive excludes in the recipe.
     * Action-internal tools ({@code project_create},
     * {@code project_chat_send}, {@code inbox_post}) are reached via
     * {@code invokeInternal}; they ride the dispatch pool same as
     * everything else.
     */
    private static final Set<String> ALLOWED_TOOLS = Set.of();

    private static final String PROMPT_PATH = "_vance/prompts/eddie-prompt.md";
    private static final String PROMPT_RESOURCE = "vance-defaults/_vance/prompts/eddie-prompt.md";

    /**
     * Cached bytes of the bundled Eddie prompt. Populated once on first
     * successful {@link #loadResource(String)} read and reused for every
     * turn thereafter. The classpath lookup itself has been observed to
     * fail intermittently under virtual-thread contention with Spring
     * Boot's nested-JAR loader; caching the contents removes the per-
     * turn hit on that path entirely.
     */
    private static volatile @Nullable String cachedPromptResource;

    /**
     * Fallback for {@code maxIterations} when the recipe doesn't pin it —
     * mirrors {@code eddie.yaml}'s default. Recipe is the source of truth;
     * this is just the last resort. Keep the two in sync.
     *
     * <p>Sized like Arthur's budget, for the same reason: the action-loop
     * judge extends without a ceiling, so this value does not cap a turn,
     * it only decides how early a long turn starts paying for judge
     * round-trips. Eddie's self-work path (web_search → web_fetch →
     * doc_write → ANSWER) already eats 4 iterations before Plan-Mode
     * actions and the occasional discovery pre-amble (tool_list /
     * tool_description); the typical hub-turn is 1-2 iterations and never
     * comes near this, so a generous value costs nothing in the common
     * case and rescues the long flows.
     *
     * <p>Raised 6 -> 20 on 2026-08-06 together with Arthur, which the
     * previous value was explicitly aligned to.
     */
    private static final int DEFAULT_MAX_ITERATIONS = 20;

    /**
     * Most-recent {@code UserChatInput.at()} in the drained inbox —
     * used as the {@code inResponseToAt} attribution on the
     * {@code ProgressEmitter.emitReply} call so the parent (if any)
     * can distinguish a fresh reply from a stale one across
     * interleaved delegations.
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

    /**
     * Max number of {@link de.mhus.vance.shared.thinkprocess.WorkerLinkSnapshot}
     * entries Eddie surfaces in the {@code <delegated_workers>} prompt
     * block. Older / DONE entries beyond this cap stay in Mongo for
     * audit but get clipped from the render so the prompt can't grow
     * unbounded when a session spawns many short-lived workers.
     */
    private static final int DELEGATED_WORKERS_MAX_RENDER = 10;

    /**
     * Cap on the auto-suffix loop in {@link #handleDelegateProject}. If
     * {@code <name>}, {@code <name>-2}, …, {@code <name>-N} are all
     * taken, give up — usually means something else is going on
     * (Mongo write blocked, tenant pre-seeded with conflicting test
     * fixtures, etc.) and continuing to loop won't help.
     */
    private static final int MAX_PROJECT_NAME_TRIES = 10;

    /**
     * Action types Eddie is forbidden from emitting on a turn that was
     * triggered without any USER_CHAT_INPUT. These spawn / push new
     * work that an event-only turn has no business doing —
     * DELEGATE_PROJECT creates new projects + Arthur chats,
     * STEER_PROJECT keeps prodding a child Arthur. Everything else
     * (ANSWER, ASK_USER, RELAY, RELAY_INBOX, LEARN, MEDIATE, WAIT,
     * REJECT) is fine on an event turn: those report state, ask a
     * direct chat question (no inbox detour — ASK_USER is just a
     * spoken/chat question that pauses for the user's reply),
     * absorb context, or yield. Mirrors the Arthur
     * {@code SPAWN_ACTIONS_FORBIDDEN_ON_EVENT_TURNS} gate; ASK_USER
     * was originally listed here but removed once we confirmed that
     * Eddie's ASK_USER is a plain conversational question, not a
     * spawn that could cascade.
     */
    private static final Set<String> SPAWN_ACTIONS_FORBIDDEN_ON_EVENT_TURNS =
            Set.of(EddieActionSchema.TYPE_DELEGATE_PROJECT, EddieActionSchema.TYPE_STEER_PROJECT);

    // ──────────────────── Dependencies ────────────────────

    private final ModelCatalog modelCatalog;
    private final EngineChatFactory engineChatFactory;
    /**
     * Active-skill resolution + prompt composition + tool contribution.
     * Eddie shares the skill surface with Arthur — a skill activated in
     * the hub session has to reach the model there too. See
     * {@code specification/skills.md} §5.
     */
    private final de.mhus.vance.brain.skill.SkillTurnSupport skillTurnSupport;

    private final EnginePromptResolver enginePromptResolver;
    private final MemoryContextLoader memoryContextLoader;
    private final EddieActivityService activityService;
    private final de.mhus.vance.shared.session.SessionService sessionService;
    private final de.mhus.vance.brain.context.PromptDateContextResolver promptDateContextResolver;
    private final de.mhus.vance.brain.prompt.ScratchpadPromptContributor scratchpadPromptContributor;
    private final EngineMessageRouter messageRouter;
    private final UserMemoryService userMemoryService;
    private final de.mhus.vance.brain.eddie.connection.EddieWorkerConnectionPool workerConnectionPool;
    private final de.mhus.vance.brain.eddie.connection.EddieFrameRouter workerFrameRouter;
    private final de.mhus.vance.shared.jwt.JwtService jwtService;
    private final de.mhus.vance.shared.access.ProfileRegistry profileRegistry;
    private final de.mhus.vance.brain.thinkengine.plan.PlanModeService planModeService;
    private final RunnerSurface runnerSurface;
    private final de.mhus.vance.brain.prak.HistoryStrengthFilter historyStrengthFilter;
    private final de.mhus.vance.brain.memory.MemoryCompactionService memoryCompactionService;
    private final de.mhus.vance.brain.discovery.DiscoveryService discoveryService;
    private final de.mhus.vance.brain.prompt.ClientTurnContextResolver clientTurnContextResolver;
    private final ObjectMapper objectMapper;
    private final de.mhus.vance.brain.notification.NotificationService notificationService;
    /**
     * Word activation (skills.md §4g): skills on the {@code trigger} level
     * fire one-shot on the fresh user input, before the turn's skills are
     * resolved — same hook as Arthur, Ford and Frankie.
     */
    private final de.mhus.vance.brain.skill.SkillTriggerMatcher skillTriggerMatcher;

    /**
     * Per-process flag tracking whether the in-flight turn was
     * triggered by fresh USER_CHAT_INPUT (vs. purely by a
     * parent-notification / tool-result / external-command). Populated
     * at the start of {@link #runTurnFor} and consulted by
     * {@link #handleAction} to gate spawn-actions — same pattern as
     * Arthur, see {@code SPAWN_ACTIONS_FORBIDDEN_ON_EVENT_TURNS}.
     */
    private final ConcurrentMap<String, Boolean> currentTurnHadUserInput = new ConcurrentHashMap<>();

    /**
     * Per-process map of {@code eventId → SteerMessage.ProcessEvent}
     * built fresh at the start of each {@link #runTurnFor} from the
     * drained inbox — same Fix 1/2 pattern as Arthur. The RELAY and
     * RELAY_INBOX handlers look up the LLM-supplied {@code eventRef}
     * here and reject anything outside the current drain. See
     * {@code planning/archive/arthur-process-event-attribution.md}.
     */
    private final ConcurrentMap<String, Map<String, SteerMessage.ProcessEvent>> currentTurnEventsByRef =
            new ConcurrentHashMap<>();

    public EddieEngine(
            StreamingProperties streamingProperties,
            LlmCallTracker llmCallTracker,
            ObjectMapper objectMapper,
            ThinkProcessService thinkProcessService,
            ModelCatalog modelCatalog,
            EngineChatFactory engineChatFactory,
            de.mhus.vance.brain.skill.SkillTurnSupport skillTurnSupport,
            EnginePromptResolver enginePromptResolver,
            MemoryContextLoader memoryContextLoader,
            EddieActivityService activityService,
            de.mhus.vance.shared.session.SessionService sessionService,
            EngineMessageRouter messageRouter,
            UserMemoryService userMemoryService,
            de.mhus.vance.brain.eddie.connection.EddieWorkerConnectionPool workerConnectionPool,
            de.mhus.vance.brain.eddie.connection.EddieFrameRouter workerFrameRouter,
            de.mhus.vance.shared.jwt.JwtService jwtService,
            de.mhus.vance.shared.access.ProfileRegistry profileRegistry,
            de.mhus.vance.brain.thinkengine.plan.PlanModeService planModeService,
            de.mhus.vance.brain.thinkengine.SystemPromptComposer composer,
            RunnerSurface runnerSurface,
            de.mhus.vance.brain.prak.HistoryStrengthFilter historyStrengthFilter,
            de.mhus.vance.brain.memory.MemoryCompactionService memoryCompactionService,
            @org.springframework.context.annotation.Lazy
                    de.mhus.vance.brain.discovery.DiscoveryService discoveryService,
            de.mhus.vance.brain.prompt.ClientTurnContextResolver clientTurnContextResolver,
            de.mhus.vance.brain.thinkengine.action.ActionLoopJudgeService actionLoopJudgeService,
            de.mhus.vance.brain.context.PromptDateContextResolver promptDateContextResolver,
            de.mhus.vance.brain.prompt.ScratchpadPromptContributor scratchpadPromptContributor,
            de.mhus.vance.brain.notification.NotificationService notificationService,
            de.mhus.vance.brain.guard.ShootyGuardService completionGuardService,
            de.mhus.vance.brain.thinkengine.TurnContextHandlerRegistry turnContextHandlers,
            de.mhus.vance.brain.ai.attachment.AttachedUserMessageComposer attachedUserMessageComposer,
            de.mhus.vance.brain.skill.SkillTriggerMatcher skillTriggerMatcher) {
        super(
                streamingProperties,
                llmCallTracker,
                objectMapper,
                composer,
                completionGuardService,
                actionLoopJudgeService,
                thinkProcessService,
                turnContextHandlers,
                attachedUserMessageComposer);
        this.modelCatalog = modelCatalog;
        this.engineChatFactory = engineChatFactory;
        this.skillTurnSupport = skillTurnSupport;
        this.enginePromptResolver = enginePromptResolver;
        this.memoryContextLoader = memoryContextLoader;
        this.activityService = activityService;
        this.sessionService = sessionService;
        this.messageRouter = messageRouter;
        this.userMemoryService = userMemoryService;
        this.workerConnectionPool = workerConnectionPool;
        this.workerFrameRouter = workerFrameRouter;
        this.jwtService = jwtService;
        this.profileRegistry = profileRegistry;
        this.planModeService = planModeService;
        this.runnerSurface = runnerSurface;
        this.historyStrengthFilter = historyStrengthFilter;
        this.memoryCompactionService = memoryCompactionService;
        this.discoveryService = discoveryService;
        this.clientTurnContextResolver = clientTurnContextResolver;
        this.objectMapper = objectMapper;
        this.promptDateContextResolver = promptDateContextResolver;
        this.scratchpadPromptContributor = scratchpadPromptContributor;
        this.notificationService = notificationService;
        this.skillTriggerMatcher = skillTriggerMatcher;
    }

    // ──────────────────── Metadata ────────────────────

    @Override
    public boolean supportsDeferredTools() {
        return true;
    }

    @Override
    public String name() {
        return NAME;
    }

    /**
     * Eddie's RELAY / RELAY_INBOX pass a child's terminal output
     * through to the user verbatim — the user-hub twin of Arthur's
     * RELAY, so child events run through the engine-output-translator.
     * See {@link de.mhus.vance.brain.thinkengine.ThinkEngine#relaysChildOutputVerbatim()}.
     */
    @Override
    public boolean relaysChildOutputVerbatim() {
        return true;
    }

    @Override
    public String title() {
        return "Eddie (Personal Hub)";
    }

    @Override
    public String description() {
        return "Personal hub agent. Lives in the per-user Home project; "
                + "creates, observes, and steers regular projects on the "
                + "user's behalf. Speaks; does not do content work itself.";
    }

    @Override
    public String version() {
        return VERSION;
    }

    @Override
    public Set<String> allowedTools() {
        return ALLOWED_TOOLS;
    }

    @Override
    public boolean allowsCrossProjectSpawn() {
        return true;
    }

    // Eddie deliberately does NOT override bundledConfig() — chat
    // spawn falls through to RecipeResolver.applyDefaulting("eddie",
    // …) which loads eddie.yaml from the cascade
    // (project → _tenant → classpath:vance-defaults/recipes/). That
    // lets a user override their personal Eddie's params (model,
    // RAG injection, manual paths, …) by dropping their own
    // recipes/eddie.yaml into their user project — same mechanism
    // that already works for Arthur. The default ThinkEngine impl
    // returns Optional.empty() which is what we want.
    //
    // The Eddie system prompt is resolved lazily at turn time via
    // engineDefaultPrompt(process) below; same cascade
    // (project → _tenant → classpath:prompts/eddie-prompt.md).

    /**
     * Resolves Eddie's system prompt through the document cascade so
     * a user can drop {@code prompts/eddie-prompt.md} into their own
     * project to customise their hub assistant. Falls back to the
     * bundled classpath resource — never returns blank.
     */
    private String engineDefaultPrompt(ThinkProcessDocument process) {
        String basePath = paramString(process, "promptDocument", PROMPT_PATH);
        return enginePromptResolver.resolveForTenant(
                process.getTenantId(), process.getProjectId(), basePath, loadResource(PROMPT_RESOURCE));
    }

    private static String loadResource(String path) {
        String cached = cachedPromptResource;
        if (cached != null) {
            return cached;
        }
        return loadResourceIntoCache(path);
    }

    private static synchronized String loadResourceIntoCache(String path) {
        String cached = cachedPromptResource;
        if (cached != null) {
            return cached;
        }
        ClassPathResource resource = new ClassPathResource(path);
        try (InputStream in = resource.getInputStream()) {
            String content = new String(in.readAllBytes(), StandardCharsets.UTF_8);
            cachedPromptResource = content;
            return content;
        } catch (IOException e) {
            throw new UncheckedIOException("Failed to load Eddie prompt resource: " + path, e);
        }
    }

    @jakarta.annotation.PostConstruct
    void warmPromptResourceCache() {
        // Eager load on the boot thread — sidesteps the intermittent
        // ClassPathResource miss observed when virtual threads /
        // Langchain4j workers race the nested-JAR loader at first hit.
        try {
            loadResource(PROMPT_RESOURCE);
        } catch (RuntimeException e) {
            log.warn("EddieEngine: prompt-resource warmup failed — first turn will retry: {}", e.toString());
        }
    }

    /**
     * Recognise the typed
     * {@link de.mhus.vance.shared.project.ProjectService.ProjectAlreadyExistsException}
     * regardless of whether {@code project_create} surfaced it directly
     * or wrapped it in a {@link ToolException}. Used by the
     * DELEGATE_PROJECT handler to decide between "internal-name retry"
     * and "real failure → propagate to user". Falls back to message
     * matching when the cause chain is empty — defensive against a
     * future refactor that drops the wrapped cause.
     */
    private static boolean isProjectNameTaken(RuntimeException e) {
        Throwable t = e;
        while (t != null) {
            if (t instanceof de.mhus.vance.shared.project.ProjectService.ProjectAlreadyExistsException) {
                return true;
            }
            t = t.getCause();
        }
        String msg = e.getMessage();
        return msg != null && msg.contains("already exists in tenant");
    }

    // ──────────────────── Lifecycle ────────────────────

    @Override
    public void start(ThinkProcessDocument process, ThinkEngineContext ctx) {
        log.info(
                "Eddie.start tenant='{}' session='{}' id='{}'",
                process.getTenantId(),
                process.getSessionId(),
                process.getId());
        String greeting = composeGreetingWithRecap(process);
        ctx.chatMessageService()
                .append(ChatMessageDocument.builder()
                        .tenantId(process.getTenantId())
                        .sessionId(process.getSessionId())
                        .thinkProcessId(process.getId())
                        .role(ChatRole.ASSISTANT)
                        .content(greeting)
                        .build());
        thinkProcessService.updateStatus(process.getId(), ThinkProcessStatus.IDLE);
    }

    @Override
    public void resume(ThinkProcessDocument process, ThinkEngineContext ctx) {
        log.debug("Eddie.resume id='{}'", process.getId());
        String recap = buildPeerRecap(process);
        if (recap != null) {
            ctx.chatMessageService()
                    .append(ChatMessageDocument.builder()
                            .tenantId(process.getTenantId())
                            .sessionId(process.getSessionId())
                            .thinkProcessId(process.getId())
                            .role(ChatRole.ASSISTANT)
                            .content(recap)
                            .build());
        }
        // Re-open Working-WS for every persisted worker link. Pool is
        // in-memory — this rebuild is what makes Eddie's observation
        // channels survive a Mongo-only state transfer to a new server.
        // Failures are logged and skipped: the worker can still be
        // re-observed via process_observe later if the user prompts it.
        reconnectWorkerLinks(process);
        thinkProcessService.updateStatus(process.getId(), ThinkProcessStatus.IDLE);
    }

    @Override
    public void suspend(ThinkProcessDocument process, ThinkEngineContext ctx) {
        log.debug("Eddie.suspend id='{}'", process.getId());
        // Tear down the in-memory Working-WS pool slice for this Eddie
        // process. The persisted WorkerLinkSnapshots stay — resume
        // rebuilds the connections from there.
        try {
            workerConnectionPool.closeAll(process.getId());
        } catch (RuntimeException e) {
            log.debug("Eddie.suspend pool close failed for id='{}': {}", process.getId(), e.toString());
        }
        thinkProcessService.updateStatus(process.getId(), ThinkProcessStatus.SUSPENDED);
    }

    /**
     * Walks {@link ThinkProcessDocument#getWorkerLinks()} and
     * re-establishes a Working-WS for each entry through
     * {@code workerConnectionPool}. Issues a fresh short-lived JWT for
     * the user via {@link de.mhus.vance.shared.jwt.JwtService} so the
     * worker server can validate the connection just like a direct user
     * connect.
     *
     * <p>Best-effort: a connection failure on one link doesn't stop
     * the others. The link itself stays persisted, so a future call
     * (auto-observe, manual {@code process_observe}, or another resume)
     * can retry.
     */
    private void reconnectWorkerLinks(ThinkProcessDocument process) {
        var links = process.getWorkerLinks();
        if (links == null || links.isEmpty()) return;
        String tenantId = process.getTenantId();
        // The reconnect JWT subject is the session owner — resolved from the
        // session, exactly like resolveUserId() and every other identity read
        // in this engine. Deriving it by string-parsing projectId collapsed to
        // tenantId whenever Eddie sat in the tenant hub (_tenant) or any
        // non-_user_ project — a principal with no grants for the worker
        // session — silently losing live worker observation after a server move
        // (user-projects have no server). See MEMORY user_memory_project_resolution.
        String resolvedUserId = resolveUserId(process);
        String userId = resolvedUserId != null ? resolvedUserId : tenantId;
        java.time.Instant exp = java.time.Instant.now().plus(java.time.Duration.ofMinutes(15));
        String jwt;
        try {
            jwt = jwtService.createToken(tenantId, userId, exp);
        } catch (RuntimeException e) {
            log.warn(
                    "Eddie.resume: cannot issue JWT for reconnect (tenant='{}' user='{}'): {}",
                    tenantId,
                    userId,
                    e.toString());
            return;
        }
        for (var link : links) {
            try {
                workerConnectionPool.openOrReuse(process.getId(), link, jwt, workerFrameRouter);
            } catch (RuntimeException e) {
                log.debug("Eddie.resume: reconnect to worker={} failed: {}", link.getWorkerProcessId(), e.toString());
            }
        }
    }

    @Override
    public void stop(ThinkProcessDocument process, ThinkEngineContext ctx) {
        log.info("Eddie.stop id='{}'", process.getId());
        thinkProcessService.closeProcess(process.getId(), CloseReason.STOPPED);
    }

    @Override
    public void steer(ThinkProcessDocument process, ThinkEngineContext ctx, SteerMessage message) {
        runTurnFor(process, ctx, List.of(message));
    }

    /**
     * Messages queued while a turn runs join it at the next loop head, see
     * {@link de.mhus.vance.brain.thinkengine.MidTurnPickup}.
     */
    @Override
    protected boolean pickupPendingMidLoop(ThinkProcessDocument process) {
        return de.mhus.vance.brain.thinkengine.MidTurnPickup.enabled(process);
    }

    @Override
    public void runTurn(ThinkProcessDocument process, ThinkEngineContext ctx) {
        // Plan-Mode self-continuation — mirrors ArthurEngine.runTurn.
        // While in EXPLORING / PLANNING / EXECUTING, an IDLE status
        // after a turn means "Eddie wants to keep working" (the user
        // accepted the plan via START_EXECUTION and didn't say anything
        // else), so we re-fire runTurnFor with an empty inbox and let
        // the LLM emit the next todo step. NORMAL-mode IDLE genuinely
        // means "waiting for the next user message" — no continuation.
        //
        // Budget bounds runaway action loops (model emitting the same
        // idempotent transition repeatedly). At budget exhaustion the
        // process moves to BLOCKED so the user sees the engine paused
        // instead of leaving it silently IDLE.
        //
        // The silent-turn-in-a-row guard is the sharper circuit
        // breaker: if 3 turns in a row produce no chat and no tool
        // use, abort early — the model is stuck.
        final int continuationBudget = 8;
        final int silentTurnsLimit = 3;
        int continuationsRemaining = continuationBudget;
        int silentTurnsInARow = 0;
        boolean continueWithEmptyInbox = false;
        while (true) {
            if (thinkProcessService.isHaltRequested(process.getId())) {
                log.info("Eddie.runTurn id='{}' — halt requested, yielding", process.getId());
                return;
            }
            List<SteerMessage> drained = ctx.drainPending();
            if (drained.isEmpty()) {
                if (!continueWithEmptyInbox) {
                    return;
                }
                continueWithEmptyInbox = false;
                continuationsRemaining--;
                if (continuationsRemaining < 0) {
                    log.warn(
                            "Eddie.runTurn id='{}' — continuation budget "
                                    + "({}) exhausted; transitioning to BLOCKED so the "
                                    + "user can intervene",
                            process.getId(),
                            continuationBudget);
                    thinkProcessService.updateStatus(process.getId(), ThinkProcessStatus.BLOCKED);
                    return;
                }
            }

            de.mhus.vance.api.thinkprocess.ProcessMode modeBefore = process.getMode();
            TurnSignal signal = runTurnFor(process, ctx, drained);
            if (signal.madeProgress()) {
                silentTurnsInARow = 0;
            } else {
                silentTurnsInARow++;
                if (silentTurnsInARow >= silentTurnsLimit) {
                    log.warn(
                            "Eddie.runTurn id='{}' — {} silent turns in a row "
                                    + "(LLM stuck — no chat, no tool calls); transitioning "
                                    + "to BLOCKED so the user can intervene",
                            process.getId(),
                            silentTurnsLimit);
                    thinkProcessService.updateStatus(process.getId(), ThinkProcessStatus.BLOCKED);
                    return;
                }
            }

            ThinkProcessStatus currentStatus = thinkProcessService
                    .findById(process.getId())
                    .map(ThinkProcessDocument::getStatus)
                    .orElse(ThinkProcessStatus.SUSPENDED);
            de.mhus.vance.api.thinkprocess.ProcessMode currentMode = process.getMode();
            boolean activeMode =
                    currentMode != null && currentMode != de.mhus.vance.api.thinkprocess.ProcessMode.NORMAL;
            // Continue if (a) mode changed (entered new plan-mode phase),
            // OR (b) we're in any active plan-mode and the engine isn't
            // waiting on user input. PROPOSE_PLAN / ANSWER / ASK_USER set
            // awaiting=true → BLOCKED → no continuation, the user's next
            // message reactivates via the regular pending pipeline.
            if (currentStatus == ThinkProcessStatus.IDLE && (currentMode != modeBefore || activeMode)) {
                continueWithEmptyInbox = true;
            }
        }
    }

    /**
     * Per-turn signal returned by {@link #runTurnFor}. {@link #runTurn}
     * uses {@link #madeProgress()} to break the plan-mode self-
     * continuation loop early when the LLM produced neither chat nor
     * tool calls — the silent-loop circuit-breaker.
     */
    private record TurnSignal(boolean appendedChat, boolean toolUsed) {
        boolean madeProgress() {
            return appendedChat || toolUsed;
        }
    }

    /**
     * Renders the live plan-mode state for the system prompt. When
     * Plan-Mode is active (EXPLORING / PLANNING / EXECUTING) the
     * block carries the current mode plus mode-specific guidance.
     * In EXECUTING (or anytime todos exist) it includes the live
     * TodoList with status markers ({@code [ ]}/{@code [~]}/{@code [✓]}).
     * In NORMAL with no todos → empty string (block is skipped).
     *
     * <p>The same guidance loop matters in EXPLORING too: without a
     * mode marker the LLM emits {@code START_PLAN} idempotently turn
     * after turn instead of actually exploring or proposing a plan.
     * Same fix as the EXECUTING re-emit loop — tell the LLM where
     * it is and what to do next.
     */
    private String buildTodoListBlock(ThinkProcessDocument process) {
        java.util.List<de.mhus.vance.api.thinkprocess.TodoItem> todos = process.getTodos();
        de.mhus.vance.api.thinkprocess.ProcessMode mode = process.getMode();
        boolean activeMode = mode != null && mode != de.mhus.vance.api.thinkprocess.ProcessMode.NORMAL;
        boolean hasTodos = todos != null && !todos.isEmpty();
        if (!activeMode && !hasTodos) {
            return "";
        }
        StringBuilder sb = new StringBuilder();
        sb.append("\n\n## Current TodoList (mode=")
                .append(mode == null ? "NORMAL" : mode.name())
                .append(")\n\n");

        // Mode-specific guidance for the no-todos cases (EXPLORING
        // straight after START_PLAN, PLANNING straight after a fresh
        // PROPOSE_PLAN where todos haven't persisted yet). Without
        // this the LLM falls into a re-emit loop on the just-emitted
        // transition action.
        if (!hasTodos) {
            String modeGuidance =
                    switch (mode) {
                        case EXPLORING ->
                            "Current mode: **EXPLORING** — you just "
                                    + "entered this via START_PLAN. NEVER emit START_PLAN "
                                    + "again, you're already in it. Now actually explore: "
                                    + "`web_search`, `doc_read`, `doc_list`, `manual_read`, "
                                    + "or any read-only tool to gather what you need. "
                                    + "Once you have enough information, emit `PROPOSE_PLAN` "
                                    + "with a structured plan + todos.";
                        case PLANNING ->
                            "Current mode: **PLANNING** — plan proposed, "
                                    + "awaiting user. The user's next message will either "
                                    + "accept (emit START_EXECUTION) or revise (emit a "
                                    + "fresh PROPOSE_PLAN). Do not re-emit PROPOSE_PLAN "
                                    + "from your own initiative — wait for the user.";
                        case EXECUTING ->
                            "Current mode: **EXECUTING** — but the "
                                    + "TodoList is empty. This is a degenerate state — "
                                    + "emit ANSWER explaining what was done (if anything) "
                                    + "and the plan is complete.";
                        default -> null;
                    };
            if (modeGuidance != null) {
                sb.append(modeGuidance).append("\n");
                return sb.toString();
            }
        }
        for (de.mhus.vance.api.thinkprocess.TodoItem t : todos) {
            de.mhus.vance.api.thinkprocess.TodoStatus s =
                    t.getStatus() == null ? de.mhus.vance.api.thinkprocess.TodoStatus.PENDING : t.getStatus();
            String marker =
                    switch (s) {
                        case PENDING -> "[ ]";
                        case IN_PROGRESS -> "[~]";
                        case COMPLETED -> "[✓]";
                    };
            sb.append(marker)
                    .append(' ')
                    .append("(id=")
                    .append(t.getId() == null ? "" : t.getId())
                    .append(") ");
            String content = t.getContent() == null ? "" : t.getContent();
            if (s == de.mhus.vance.api.thinkprocess.TodoStatus.IN_PROGRESS
                    && t.getActiveForm() != null
                    && !t.getActiveForm().isBlank()) {
                content = t.getActiveForm();
            }
            sb.append(content).append('\n');
        }
        sb.append("\nGuidance: pick the first item that is **not [✓] "
                + "COMPLETED**. If it's [ ] PENDING, your next TODO_UPDATE "
                + "should set it IN_PROGRESS. If it's [~] IN_PROGRESS, do "
                + "the actual work for that step now — typically "
                + "`web_search` for research items, `doc_write` / "
                + "`doc_edit` to persist results, `DELEGATE_PROJECT` / "
                + "`STEER_PROJECT` for substantial worker hand-off — "
                + "then TODO_UPDATE it to COMPLETED in the same turn "
                + "or the next.\n\n"
                + "**Hard rules — never regress state:**\n"
                + "- NEVER emit TODO_UPDATE that downgrades an item: "
                + "[✓] COMPLETED stays COMPLETED forever; [~] IN_PROGRESS "
                + "must not go back to [ ] PENDING.\n"
                + "- NEVER emit START_EXECUTION again — the mode header "
                + "above already says EXECUTING. Emitting it a second "
                + "time is a no-op that wastes a turn; do real work or "
                + "TODO_UPDATE instead.\n"
                + "- If you see [✓] COMPLETED items above, that work is "
                + "**already done in a previous turn** — DO NOT redo it. "
                + "Skip past them to the first non-COMPLETED row.\n"
                + "- If everything is [✓] COMPLETED, emit ANSWER with a "
                + "brief summary of what was done. Do not look for "
                + "additional work the plan didn't list.\n");
        return sb.toString();
    }

    @Override
    public ParentReport summarizeForParent(ThinkProcessDocument process, ProcessEventType eventType) {
        // Default: generic summary. The Activity-Log captures detail
        // for cross-Eddie sync; parents (rarely a thing for Eddie since
        // she lives at the top of the scope tree) get the same one-line
        // marker as any other engine.
        return ParentReport.of("Eddie process " + process.getId() + " status="
                + eventType.name().toLowerCase());
    }

    /**
     * Mid-turn take-up: what arrived while this turn was running joins it, in
     * arrival order of the user messages, followed by the events.
     */
    private TakenUp takeUpPending(
            ThinkProcessDocument process,
            ThinkEngineContext ctx,
            ModelInfo modelInfo,
            ModelSize modelSize,
            List<SteerMessage> turnInbox,
            java.util.Set<String> turnTools,
            int iterationBudget) {
        List<SteerMessage> fresh = ctx.drainPending();
        turnInbox.addAll(fresh);
        registerTurnInput(process, fresh);
        // Before the guards: a START guard may activate a skill as well.
        java.util.Set<String> activeBefore = fresh.isEmpty()
                ? java.util.Set.of()
                : skillTurnSupport.resolveActive(process).stream()
                        .map(de.mhus.vance.brain.skill.ResolvedSkill::name)
                        .collect(java.util.stream.Collectors.toSet());
        guardsOnTurnStart(process, fresh);
        List<ChatMessage> arrived = new ArrayList<>();
        StringBuilder userText = new StringBuilder();
        boolean collabActive = false;
        if (fresh.stream().anyMatch(SteerMessage.UserChatInput.class::isInstance)) {
            // Also resolves the multi-user flag.
            collabActive = clientTurnContextResolver.resolve(process, fresh).collabActive();
        }
        for (SteerMessage m : fresh) {
            if (m instanceof SteerMessage.UserChatInput uci) {
                arrived.add(toLangchain(appendUserInput(ctx.chatMessageService(), process, uci), collabActive));
                if (uci.content() != null && !uci.content().isBlank()) {
                    userText.append(uci.content()).append('\n');
                }
            }
        }
        if (userText.length() > 0) {
            skillTriggerMatcher.detectAndActivate(process, userText.toString());
        }
        // A skill woken by a queued message applies to this turn: its body joins the
        // conversation and its tools the turn's surface — the one-shot would
        // otherwise be dropped unseen at turn end.
        if (userText.length() > 0) {
            List<de.mhus.vance.brain.skill.ResolvedSkill> active = skillTurnSupport.resolveActive(process);
            List<de.mhus.vance.brain.skill.ResolvedSkill> added = active.stream()
                    .filter(skill -> !activeBefore.contains(skill.name()))
                    .toList();
            if (!added.isEmpty()) {
                turnTools.addAll(skillTurnSupport.turnTools(process, active));
                String section = skillTurnSupport.composeSection(
                        process,
                        added,
                        de.mhus.vance.brain.prompt.PromptContextBuilder.forProcess(process, modelInfo)
                                .tier(modelSize)
                                .engine(NAME)
                                .build());
                if (section != null && !section.isBlank()) {
                    arrived.add(SystemMessage.from(section));
                }
            }
        }
        appendInboxItems(arrived, process, fresh);
        return new TakenUp(arrived, userText.length() > 0 ? iterationBudget : 0);
    }

    /**
     * Books one drain batch on the running turn: whether a user spoke, and the
     * short tokens under which its events can be relayed. Additive — input
     * taken up mid-turn joins what the turn already knows.
     */
    private void registerTurnInput(ThinkProcessDocument process, List<SteerMessage> inbox) {
        // Same RELAY-attribution map as Arthur — see ArthurEngine.runTurnFor.
        // Keys are short stable tokens (ev1, ev2, ...) so the LLM
        // doesn't have to copy a 36-char UUID.
        boolean hadUserInput = currentTurnHadUserInput.getOrDefault(process.getId(), false);
        Map<String, SteerMessage.ProcessEvent> eventsByRef =
                new LinkedHashMap<>(currentTurnEventsByRef.getOrDefault(process.getId(), Map.of()));
        int eventCounter = eventsByRef.size();
        for (SteerMessage m : inbox) {
            if (m instanceof SteerMessage.UserChatInput uci
                    && uci.content() != null
                    && !uci.content().isBlank()) {
                hadUserInput = true;
            }
            if (m instanceof SteerMessage.ProcessEvent pe
                    && pe.eventId() != null
                    && !pe.eventId().isBlank()) {
                String token = "ev" + (++eventCounter);
                eventsByRef.put(token, pe);
            }
            // REPLY-channel: synthesize a ProcessEvent for every
            // Reply so handleRelay's eventRef machinery resolves it
            // identically to a legacy BLOCKED ProcessEvent — see
            // ArthurEngine for the same pattern and
            // planning/archive/process-engine-reply-channel.md.
            if (m instanceof SteerMessage.Reply r
                    && r.content() != null
                    && !r.content().isBlank()) {
                String token = "ev" + (++eventCounter);
                String wrapped = "Child reply from "
                        + (r.sourceProcessName() == null ? r.sourceProcessId() : r.sourceProcessName())
                        + "\n\nLast assistant reply from this child (verbatim):\n"
                        + "--- BEGIN CHILD REPLY ---\n"
                        + r.content()
                        + "\n--- END CHILD REPLY ---";
                SteerMessage.ProcessEvent synthetic = new SteerMessage.ProcessEvent(
                        r.at(),
                        r.idempotencyKey(),
                        r.sourceProcessId(),
                        de.mhus.vance.api.thinkprocess.ProcessEventType.BLOCKED,
                        wrapped,
                        r.payload(),
                        de.mhus.vance.brain.thinkengine.ChildReply.eventId(r),
                        r.inResponseToAt());
                eventsByRef.put(token, synthetic);
            }
        }
        currentTurnHadUserInput.put(process.getId(), hadUserInput);
        currentTurnEventsByRef.put(process.getId(), eventsByRef);
    }

    /** Writes one user message into the chat log. */
    private ChatMessageDocument appendUserInput(
            ChatMessageService chatLog, ThinkProcessDocument process, SteerMessage.UserChatInput uci) {
        return chatLog.append(ChatMessageDocument.builder()
                .tenantId(process.getTenantId())
                .sessionId(process.getSessionId())
                .thinkProcessId(process.getId())
                .role(ChatRole.USER)
                .content(uci.content())
                .senderUserId(uci.fromUser())
                .senderDisplayName(uci.fromUserDisplayName())
                .build());
    }

    /**
     * Appends the non-user items of a drain batch (process events, replies,
     * tool results, commands) as XML-wrapped user-role messages.
     */
    private void appendInboxItems(List<ChatMessage> messages, ThinkProcessDocument process, List<SteerMessage> inbox) {
        // Short-token map for the renderer — only events present in
        // THIS drain map (built in runTurnFor) get a multi-drain
        // eventRef rendered.
        Map<String, String> eventIdToToken =
                invertToShortTokens(currentTurnEventsByRef.getOrDefault(process.getId(), Map.of()));
        // REPLY-channel dedup (process-engine-reply-channel migration):
        // when a worker emits an explicit Reply the legacy lifecycle
        // listener still queues a ProcessEvent for the same content
        // — skip the redundant ProcessEvent so the LLM sees the body
        // once. Symmetric to ArthurEngine.
        java.util.Set<String> sourcesWithReplyInDrain = new java.util.HashSet<>();
        for (SteerMessage m : inbox) {
            if (m instanceof SteerMessage.Reply r && r.sourceProcessId() != null) {
                sourcesWithReplyInDrain.add(r.sourceProcessId());
            }
        }
        for (SteerMessage m : inbox) {
            if (m instanceof SteerMessage.ProcessEvent pe
                    && sourcesWithReplyInDrain.contains(pe.sourceProcessId())
                    && (pe.type() == de.mhus.vance.api.thinkprocess.ProcessEventType.BLOCKED
                            || pe.type() == de.mhus.vance.api.thinkprocess.ProcessEventType.DONE
                            || pe.type() == de.mhus.vance.api.thinkprocess.ProcessEventType.FAILED)) {
                continue;
            }
            String wrapped = renderForLlm(m, eventIdToToken);
            if (wrapped != null) {
                messages.add(UserMessage.from(wrapped));
            }
        }
    }

    /**
     * Initial greeting plus, if there's recent peer activity, a
     * one-line recap.
     */
    private String composeGreetingWithRecap(ThinkProcessDocument process) {
        String recap = buildPeerRecap(process);
        if (recap == null) return GREETING;
        return GREETING + " " + recap;
    }

    private @Nullable String buildPeerRecap(ThinkProcessDocument process) {
        var sessionOpt = sessionService.findBySessionId(process.getSessionId());
        if (sessionOpt.isEmpty()) return null;
        String userId = sessionOpt.get().getUserId();
        if (userId == null || userId.isBlank()) return null;

        List<EddieActivityEntry> peers = activityService.readPeerRecap(process.getTenantId(), userId, process.getId());
        if (peers.isEmpty()) return null;
        if (peers.size() == 1) {
            return "Quick status: " + peers.get(0).getSummary() + ".";
        }
        int top = Math.min(3, peers.size());
        StringBuilder sb = new StringBuilder("Quick status: ");
        for (int i = 0; i < top; i++) {
            if (i > 0) sb.append(i == top - 1 ? " and " : ", ");
            sb.append(peers.get(i).getSummary());
        }
        if (peers.size() > top) {
            sb.append(" — plus ").append(peers.size() - top).append(" more");
        }
        sb.append(".");
        return sb.toString();
    }

    // ──────────────────── One turn ────────────────────

    private TurnSignal runTurnFor(ThinkProcessDocument process, ThinkEngineContext ctx, List<SteerMessage> inbox) {

        thinkProcessService.updateStatus(process.getId(), ThinkProcessStatus.RUNNING);
        currentTurnHadUserInput.put(process.getId(), false);
        currentTurnEventsByRef.put(process.getId(), new LinkedHashMap<>());
        registerTurnInput(process, inbox);
        // Genuine user input restarts the guard budget and runs the START-point guards (see
        // StructuredActionEngine#guardsOnTurnStart) — the
        // guard's own follow-up injections don't.
        guardsOnTurnStart(process, inbox);
        // The batch this turn answers, growing with whatever is taken up
        // mid-turn — the reply correlates to the latest user message.
        List<SteerMessage> turnInbox = new ArrayList<>(inbox);
        boolean awaitingUserInput = false;
        // Set when the action loop bailed on a mid-loop interrupt (ESC /
        // /pause): no fake reply, and the finally leaves the interrupt
        // status as-is (or parks PAUSED for the halt-flag path).
        boolean interrupted = false;
        boolean interruptForcePause = false;
        try {
            ChatMessageService chatLog = ctx.chatMessageService();

            // Persist user-typed messages into the chat log so future
            // turns see them in history. Other inbox kinds are
            // turn-local context.
            StringBuilder userTextForTriggers = new StringBuilder();
            for (SteerMessage m : inbox) {
                if (m instanceof SteerMessage.UserChatInput uci) {
                    if (uci.content() != null && !uci.content().isBlank()) {
                        if (userTextForTriggers.length() > 0) userTextForTriggers.append('\n');
                        userTextForTriggers.append(uci.content());
                    }
                    appendUserInput(chatLog, process, uci);
                }
            }

            // Word activation on the joined fresh user input — before the
            // active skills are resolved below, so a triggered skill counts
            // for this very turn (same hook as Arthur/Ford/Frankie).
            if (userTextForTriggers.length() > 0) {
                skillTriggerMatcher.detectAndActivate(process, userTextForTriggers.toString());
            }

            EngineChatFactory.EngineChatBundle chatBundle = engineChatFactory.forProcess(process, ctx, NAME);
            AiChat aiChat = chatBundle.chat();
            AiChatConfig config = chatBundle.primaryConfig();
            ModelInfo modelInfo = modelCatalog.lookupOrDefault(
                    process.getTenantId(),
                    process.getProjectId(),
                    config.providerInstance(),
                    config.provider(),
                    config.modelName());
            ModelSize effectiveSize = ModelSize.parseOrAuto(paramString(process, "modelSize", null), modelInfo.size());

            // Active skills — body into the prompt, tools: entries onto
            // the loop's surface (add-only).
            List<de.mhus.vance.brain.skill.ResolvedSkill> activeSkills = skillTurnSupport.resolveActive(process);
            // Mutable: a skill woken by input taken up mid-turn adds its tools.
            java.util.Set<String> skillTools =
                    new java.util.LinkedHashSet<>(skillTurnSupport.turnTools(process, activeSkills));

            List<ChatMessage> messages =
                    buildPromptMessages(process, chatLog, inbox, modelInfo, effectiveSize, ctx, activeSkills);
            // Strength-aware compaction trigger: SOFT/HARD/EMERGENCY
            // based on est-tokens vs context window. Compacts via
            // MemoryCompactionService and rebuilds the prompt if so.
            de.mhus.vance.brain.memory.CompactionResult cr =
                    memoryCompactionService.compactIfNeeded(process, config, messages, modelInfo);
            if (cr.compacted()) {
                log.info(
                        "Eddie.turn id='{}' compaction ok: {} msgs → {} chars (memory='{}')",
                        process.getId(),
                        cr.messagesCompacted(),
                        cr.summaryChars(),
                        cr.memoryId());
                messages = buildPromptMessages(process, chatLog, inbox, modelInfo, effectiveSize, ctx, activeSkills);
            }
            int maxIters = paramInt(process, "maxIterations", DEFAULT_MAX_ITERATIONS);
            log.debug(
                    "Eddie.turn id='{}' inbox={} historyMsgs={} model={} maxIters={}",
                    process.getId(),
                    inbox.size(),
                    messages.size(),
                    config.modelName(),
                    maxIters);

            String modelAlias = config.providerInstance() + ":" + config.modelName();

            // Recipe-driven manifest: read-only stays primary,
            // @write/@executive/@side-effect drop to the discovery
            // block (auto-activate on direct call). Action-internal
            // tools like project_create / project_chat_send /
            // inbox_post are reached from action handlers via
            // tools.invokeInternal() — same dispatch pool, just
            // bypassing the LLM-visibility gate.
            int turnBudget = maxIters;
            ActionLoopResult loopResult = runActionLoopWithJudge(
                    aiChat,
                    ContextToolsApi::primaryAsLc4j,
                    messages,
                    ctx,
                    process,
                    maxIters,
                    modelAlias,
                    modelInfo.actionLoopCorrections(),
                    inbox,
                    skillTools,
                    // Lets a tool-produced image (MCP screenshot) reach
                    // the model between iterations.
                    new de.mhus.vance.brain.ai.attachment.AttachedUserMessageComposer.Context(
                            process.getTenantId(),
                            process.getProjectId(),
                            process.getId(),
                            config.fullName(),
                            de.mhus.vance.brain.ai.ProviderType.requireWireName(config.provider()),
                            modelInfo.capabilities()),
                    () -> takeUpPending(process, ctx, modelInfo, effectiveSize, turnInbox, skillTools, turnBudget));

            // Mid-loop interrupt (ESC / /pause): stop before a terminal
            // action, surface no answer, drop buffered history tags, and
            // let the finally honour the interrupt status.
            if (loopResult.isInterrupted()) {
                interrupted = true;
                interruptForcePause = loopResult.interruptForcesPause();
                ctx.historyTagSink().discard();
                log.info(
                        "Eddie.turn id='{}' interrupted (forcePause={}) — parking, no answer surfaced",
                        process.getId(),
                        interruptForcePause);
                return new TurnSignal(false, loopResult.madeProgress());
            }

            ActionTurnOutcome outcome;
            // actionType is non-null only when the LLM produced a parseable
            // action (success path). Free-text fallbacks below leave it
            // null; the Web-UI then renders them as plain Markdown.
            String actionType = null;
            if (loopResult.isAction()) {
                actionType = loopResult.action().type();
                outcome = withDroppedProse(handleAction(loopResult.action(), process, ctx), loopResult);
                // Post-LEARN consolidation: a small LLM pass within
                // Eddie's lane that resolves contradictions and trims
                // the just-updated persona / facts file. Runs ONLY
                // after a successful LEARN — other actions don't need
                // it. Failures are logged and left non-fatal: the raw
                // (un-consolidated) content stays on disk and the
                // user-facing turn is unaffected.
                if (EddieActionSchema.TYPE_LEARN.equals(loopResult.action().type())) {
                    runLearnConsolidation(loopResult.action(), aiChat, process, ctx, modelAlias);
                }
            } else if ("max-iters".equals(loopResult.fallbackReason())
                    && loopResult.madeProgress()
                    && (process.getMode() == de.mhus.vance.api.thinkprocess.ProcessMode.EXECUTING
                            || process.getMode() == de.mhus.vance.api.thinkprocess.ProcessMode.EXPLORING
                            || process.getMode() == de.mhus.vance.api.thinkprocess.ProcessMode.PLANNING)) {
                // Plan-mode mid-execution pause: the LLM was actively
                // calling tools (web search, doc writes, …) and just
                // hit the per-turn cap before reaching a terminal
                // action. Don't BLOCK the user — yield non-awaiting
                // and let the outer self-continuation pick up the
                // next turn with a fresh iter budget. Persist any
                // free-text narration so the next turn's prompt
                // carries cross-turn memory of in-turn work.
                String narration = loopResult.fallbackText();
                String chatNote = (narration == null || narration.isBlank()) ? null : narration;
                log.info(
                        "Eddie.turn id='{}' max-iters with progress "
                                + "({} tool invocations, narration={} chars) — "
                                + "yielding for outer continuation",
                        process.getId(),
                        loopResult.toolInvocations(),
                        narration == null ? 0 : narration.length());
                outcome = new ActionTurnOutcome(chatNote, /*awaiting*/ false);
            } else {
                String text = loopResult.fallbackText();
                if (text != null && !text.isBlank()) {
                    // LLM emitted free text but no action — surface it
                    // as the user-facing reply rather than the internal
                    // diagnostic. The validator gave it 2 chances; this
                    // is the best we can do.
                    outcome = new ActionTurnOutcome(text, true);
                } else if (process.getMode() == de.mhus.vance.api.thinkprocess.ProcessMode.EXECUTING
                        && allTodosCompleted(process)) {
                    // Graceful plan-completion close: the LLM emitted
                    // tool calls until everything in the plan was done,
                    // then went silent (Gemini 2.5 Pro occasionally
                    // returns empty STOP after many tool calls). Don't
                    // leak the "internal: action loop ..." string —
                    // synthesise a brief summary from the TodoList so
                    // the user sees a real reply.
                    outcome = new ActionTurnOutcome(renderPlanCompletionSummary(process), true);
                } else {
                    // Genuine stuck path — LLM gave nothing usable, no
                    // plan to fall back on. Keep the diagnostic but
                    // mark it clearly as a system hint, not a "user
                    // visible answer" pretending to be Eddie's voice.
                    outcome = new ActionTurnOutcome(
                            "_I just lost track of things " + "— tell me briefly where we should pick up._", true);
                    log.warn(
                            "Eddie id='{}' action-loop fallback with no usable "
                                    + "text (reason={}) — posting placeholder reply",
                            process.getId(),
                            loopResult.fallbackReason());
                }
            }
            awaitingUserInput = outcome.awaitingUserInput();

            String chatMessage = outcome.chatMessage();
            boolean appendedChat = chatMessage != null && !chatMessage.isBlank();
            if (appendedChat) {
                ChatMessageDocument.ChatMessageDocumentBuilder builder = ChatMessageDocument.builder()
                        .tenantId(process.getTenantId())
                        .sessionId(process.getSessionId())
                        .thinkProcessId(process.getId())
                        .role(ChatRole.ASSISTANT)
                        .content(chatMessage)
                        .thinking(
                                ctx.reasoning() == null ? null : ctx.reasoning().snapshot());
                Map<String, Object> outcomeMeta = outcome.chatMessageMeta();
                Map<String, Object> mergedMeta = null;
                if (outcomeMeta != null && !outcomeMeta.isEmpty()) {
                    mergedMeta = new LinkedHashMap<>(outcomeMeta);
                }
                if (actionType != null) {
                    if (mergedMeta == null) mergedMeta = new LinkedHashMap<>();
                    mergedMeta.put(ChatMessageDocument.META_ACTION_TYPE, actionType);
                }
                if (mergedMeta != null) builder.meta(mergedMeta);
                ChatMessageDocument saved = chatLog.append(builder.build());
                // Flush buffered history tags (TOOL_CALL/RESOURCE/FILE_EDIT
                // from the dispatcher hook) onto the assistant turn.
                if (saved != null && saved.getId() != null) {
                    ctx.historyTagSink().flushTo(saved.getId(), chatLog);
                }
                // REPLY-channel: notify the parent (if any) with the
                // assistant message via the explicit Reply pathway,
                // independent of the BLOCKED/IDLE lane-status that
                // follows. Eddie usually is the root engine (no
                // parent), but peer-of-peer setups can chain her.
                if (process.getParentProcessId() != null
                        && !process.getParentProcessId().isBlank()) {
                    ctx.emitReply(chatMessage, lastUserInputAt(turnInbox), null);
                }
                String preview = chatMessage.length() > 120 ? chatMessage.substring(0, 120) + "…" : chatMessage;
                log.info("Eddie.turn id='{}' awaiting={} -> '{}'", process.getId(), awaitingUserInput, preview);
            } else {
                // No assistant turn this round — drop buffered tags
                // rather than letting them leak onto the next turn.
                ctx.historyTagSink().discard();
                log.info(
                        "Eddie.turn id='{}' awaiting={} (silent — no chat append)", process.getId(), awaitingUserInput);
            }
            // Completion guard: at a natural chat completion (produced a
            // reply, not waiting on the user) let any recipe/skill-configured
            // guard judge whether the task is really done; on fire it injects
            // a follow-up prompt + schedules a turn so Eddie continues.
            // No-op unless a guard is configured. See completion-guard.md.
            runCompletionGuard(process, chatMessage, appendedChat, awaitingUserInput);
            return new TurnSignal(appendedChat, loopResult.madeProgress());
        } finally {
            // Drain one-shot skills — they only apply to the turn that
            // activated them (shared StructuredActionEngine helper).
            dropOneShotSkills(process);
            currentTurnHadUserInput.remove(process.getId());
            currentTurnEventsByRef.remove(process.getId());
            if (interrupted) {
                // ESC / /pause bailed the loop. Halt-flag path parks
                // PAUSED (user's next message auto-resumes); status-flip
                // path leaves the terminal status the pause handler set.
                if (interruptForcePause) {
                    thinkProcessService.updateStatus(process.getId(), ThinkProcessStatus.PAUSED);
                }
            } else {
                ThinkProcessStatus exitStatus =
                        awaitingUserInput ? ThinkProcessStatus.BLOCKED : ThinkProcessStatus.IDLE;
                thinkProcessService.updateStatus(process.getId(), exitStatus);
            }
        }
    }

    // ──────────────────── Structured-action contract ────────────────────

    @Override
    protected String actionToolName() {
        return EddieActionSchema.TOOL_NAME;
    }

    @Override
    protected String actionToolDescription() {
        return EddieActionSchema.TOOL_DESCRIPTION;
    }

    @Override
    protected Map<String, Object> actionToolSchema() {
        return EddieActionSchema.schema();
    }

    @Override
    protected Set<String> supportedActionTypes() {
        return EddieActionSchema.SUPPORTED_TYPES;
    }

    /**
     * Deliver a model's plain prose reply (no {@code eddie_action} wrapper)
     * as a spoken {@code ANSWER} instead of the gave-up free-text fallback.
     * See {@link de.mhus.vance.brain.thinkengine.action.StructuredActionEngine#answerActionFromText}.
     */
    @Override
    protected de.mhus.vance.brain.thinkengine.action.@Nullable EngineAction answerActionFromText(String text) {
        if (text == null || text.isBlank()) {
            return null;
        }
        return new de.mhus.vance.brain.thinkengine.action.EngineAction(
                EddieActionSchema.TYPE_ANSWER,
                "Model replied in prose without the action wrapper; " + "delivering it as ANSWER.",
                java.util.Map.of(EddieActionSchema.PARAM_MESSAGE, text));
    }

    /**
     * Plan-mode actions that mutate state but don't end the turn —
     * the LLM should chain real work (read tools, write tools,
     * delegation) immediately after. Without in-loop chaining the
     * LLM emits the same idempotent transition over and over, sees
     * no record of having done it (silent action, no chat append),
     * and burns the silent-turn budget.
     *
     * <p>Mirrors Arthur's CONTINUING_ACTIONS set but covers the
     * mode transitions too. Arthur deliberately keeps mode flips
     * terminal because its tool-set is mode-aware via recipe-modes
     * blocks (EXPLORING / PLANNING strip @write); Eddie's recipe
     * doesn't define mode-specific tool blocks today so the tool
     * manifest stays the same across modes — in-loop chaining is
     * safe.
     */
    private static final Set<String> CONTINUING_ACTIONS = Set.of(
            de.mhus.vance.brain.thinkengine.plan.PlanModeActionSchema.TYPE_START_PLAN,
            de.mhus.vance.brain.thinkengine.plan.PlanModeActionSchema.TYPE_START_EXECUTION,
            de.mhus.vance.brain.thinkengine.plan.PlanModeActionSchema.TYPE_TODO_UPDATE,
            EddieActionSchema.TYPE_DISCOVER);

    @Override
    protected boolean isTerminalAction(EngineAction action) {
        return !CONTINUING_ACTIONS.contains(action.type());
    }

    @Override
    protected String applyContinuingAction(EngineAction action, ThinkProcessDocument process, ThinkEngineContext ctx) {
        // DISCOVER short-circuits the standard dispatch — synchronous
        // lookup, JSON feedback into the next action-loop iteration.
        // Mirror of Arthur's DISCOVER handler.
        if (EddieActionSchema.TYPE_DISCOVER.equals(action.type())) {
            return handleDiscover(action, process, ctx);
        }
        // Reuse the same dispatch as terminal actions — the plan-mode
        // handlers are idempotent and persist new state. Discard the
        // ActionTurnOutcome (chatMessage / awaiting) since continuing
        // actions don't produce chat messages directly. We add a small
        // user-visible chat note for TODO_UPDATE COMPLETED transitions
        // (below) so the user sees plan progress live instead of a
        // 2-minute silent run.
        java.util.List<de.mhus.vance.api.thinkprocess.TodoItem> todosBefore = snapshotTodos(process);
        ActionTurnOutcome ignored = handleAction(action, process, ctx);
        String type = action.type();
        if (de.mhus.vance.brain.thinkengine.plan.PlanModeActionSchema.TYPE_START_EXECUTION.equals(type)) {
            return renderStartExecutionFeedback(process);
        }
        if (de.mhus.vance.brain.thinkengine.plan.PlanModeActionSchema.TYPE_TODO_UPDATE.equals(type)) {
            appendProgressChatForCompletions(process, ctx, todosBefore);
            return renderTodoListFeedback(process, "TODO_UPDATE applied");
        }
        if (de.mhus.vance.brain.thinkengine.plan.PlanModeActionSchema.TYPE_START_PLAN.equals(type)) {
            return "START_PLAN applied — mode is now EXPLORING. NEVER emit "
                    + "START_PLAN again. Use read-only tools (web_search, "
                    + "doc_read, doc_list, manual_read) to gather what you "
                    + "need. Once you have enough information, emit "
                    + "PROPOSE_PLAN with a structured plan + todos.";
        }
        return "Action " + type + " applied.";
    }

    /**
     * True when the process has at least one todo and every entry is
     * {@code COMPLETED}. Used by the action-loop-fallback branch to
     * decide whether a graceful plan-completion summary is the right
     * stand-in for a missing terminal action.
     */
    private static boolean allTodosCompleted(ThinkProcessDocument process) {
        java.util.List<de.mhus.vance.api.thinkprocess.TodoItem> todos = process.getTodos();
        if (todos == null || todos.isEmpty()) return false;
        for (de.mhus.vance.api.thinkprocess.TodoItem t : todos) {
            if (t.getStatus() != de.mhus.vance.api.thinkprocess.TodoStatus.COMPLETED) {
                return false;
            }
        }
        return true;
    }

    /**
     * Builds the user-facing summary when Plan-Mode reaches
     * all-COMPLETED but the LLM didn't emit a terminal {@code ANSWER}.
     * Lists the todo titles so the user sees what got done; the
     * exact artifact paths show up via the per-step
     * {@link #appendProgressChatForCompletions} notes already.
     */
    private static String renderPlanCompletionSummary(ThinkProcessDocument process) {
        java.util.List<de.mhus.vance.api.thinkprocess.TodoItem> todos = process.getTodos();
        if (todos == null || todos.isEmpty()) {
            return "Plan complete.";
        }
        StringBuilder sb = new StringBuilder("Plan complete — all steps done:");
        for (de.mhus.vance.api.thinkprocess.TodoItem t : todos) {
            sb.append("\n- ");
            String label = t.getContent();
            if (label == null || label.isBlank()) label = t.getId();
            sb.append(label == null ? "" : label);
        }
        sb.append("\n\nCheck your documents — the results are stored there.");
        return sb.toString();
    }

    /**
     * Snapshot of the process's todos used to detect transitions
     * inside {@link #applyContinuingAction}. Returns an empty list
     * when no todos are persisted yet.
     */
    private static java.util.List<de.mhus.vance.api.thinkprocess.TodoItem> snapshotTodos(ThinkProcessDocument process) {
        java.util.List<de.mhus.vance.api.thinkprocess.TodoItem> todos = process.getTodos();
        if (todos == null) return java.util.List.of();
        return new java.util.ArrayList<>(todos);
    }

    /**
     * Appends a brief assistant chat message for every todo that just
     * transitioned to COMPLETED. Without this the user stares at a
     * silent chat for the entire plan execution — even though Eddie
     * is actively making progress, the only visible signal is the end-
     * of-plan ANSWER. Posting one short line per step closes the
     * feedback gap.
     *
     * <p>Idempotent: only NEW completions trigger a message; if the
     * LLM re-emits TODO_UPDATE for an already-COMPLETED item nothing
     * new is appended.
     */
    private void appendProgressChatForCompletions(
            ThinkProcessDocument process,
            ThinkEngineContext ctx,
            java.util.List<de.mhus.vance.api.thinkprocess.TodoItem> before) {
        java.util.Map<String, de.mhus.vance.api.thinkprocess.TodoStatus> prior = new java.util.HashMap<>();
        for (de.mhus.vance.api.thinkprocess.TodoItem t : before) {
            if (t.getId() != null) prior.put(t.getId(), t.getStatus());
        }
        java.util.List<de.mhus.vance.api.thinkprocess.TodoItem> now = process.getTodos();
        if (now == null) return;
        java.util.List<String> completedTitles = new java.util.ArrayList<>();
        for (de.mhus.vance.api.thinkprocess.TodoItem t : now) {
            if (t.getStatus() != de.mhus.vance.api.thinkprocess.TodoStatus.COMPLETED) continue;
            de.mhus.vance.api.thinkprocess.TodoStatus previously = prior.get(t.getId());
            if (previously == de.mhus.vance.api.thinkprocess.TodoStatus.COMPLETED) continue;
            String label = t.getContent();
            if (label == null || label.isBlank()) label = t.getId();
            completedTitles.add(label);
        }
        if (completedTitles.isEmpty()) return;
        StringBuilder msg = new StringBuilder();
        for (int i = 0; i < completedTitles.size(); i++) {
            if (i > 0) msg.append('\n');
            msg.append("✓ ").append(completedTitles.get(i));
        }
        try {
            ctx.chatMessageService()
                    .append(de.mhus.vance.shared.chat.ChatMessageDocument.builder()
                            .tenantId(process.getTenantId())
                            .sessionId(process.getSessionId())
                            .thinkProcessId(process.getId())
                            .role(de.mhus.vance.api.chat.ChatRole.ASSISTANT)
                            .content(msg.toString())
                            .build());
        } catch (RuntimeException e) {
            log.warn("Eddie id='{}' failed to append plan-progress chat note: {}", process.getId(), e.toString());
        }
    }

    /**
     * In-loop feedback for {@code START_EXECUTION}: renders the live
     * TodoList and tells the LLM what to do next. Without this the
     * model re-emits {@code START_EXECUTION} every turn because the
     * silent transition leaves no record in the chat history.
     */
    private String renderStartExecutionFeedback(ThinkProcessDocument process) {
        return renderTodoListFeedback(process, "START_EXECUTION applied — mode is now EXECUTING");
    }

    /**
     * Shared feedback renderer: header + TodoList with status markers +
     * guidance pointing the LLM at the first non-COMPLETED item. Used
     * for both START_EXECUTION (initial entry into EXECUTING) and
     * TODO_UPDATE (status changes during execution).
     */
    private String renderTodoListFeedback(ThinkProcessDocument process, String header) {
        StringBuilder sb = new StringBuilder(header).append(". Current TodoList:\n");
        java.util.List<de.mhus.vance.api.thinkprocess.TodoItem> todos = process.getTodos();
        if (todos == null) todos = java.util.List.of();
        de.mhus.vance.api.thinkprocess.TodoItem firstActive = null;
        for (de.mhus.vance.api.thinkprocess.TodoItem t : todos) {
            de.mhus.vance.api.thinkprocess.TodoStatus s =
                    t.getStatus() == null ? de.mhus.vance.api.thinkprocess.TodoStatus.PENDING : t.getStatus();
            String marker =
                    switch (s) {
                        case PENDING -> "[ ]";
                        case IN_PROGRESS -> "[~]";
                        case COMPLETED -> "[✓]";
                    };
            sb.append(marker)
                    .append(" (id=")
                    .append(t.getId() == null ? "" : t.getId())
                    .append(") ")
                    .append(t.getContent() == null ? "" : t.getContent())
                    .append('\n');
            if (firstActive == null && s != de.mhus.vance.api.thinkprocess.TodoStatus.COMPLETED) {
                firstActive = t;
            }
        }
        sb.append('\n');
        if (firstActive == null) {
            sb.append("All todos COMPLETED. Emit ANSWER with a brief summary " + "so the user sees the final result.");
        } else if (firstActive.getStatus() == de.mhus.vance.api.thinkprocess.TodoStatus.IN_PROGRESS) {
            sb.append("The first active item (id=")
                    .append(firstActive.getId())
                    .append(") is already IN_PROGRESS. Do NOT emit TODO_UPDATE "
                            + "for it again — that's a no-op. Instead, call read/write "
                            + "tools (web_search, doc_read, doc_write, doc_edit, "
                            + "etc.) or DELEGATE_PROJECT / STEER_PROJECT to make real "
                            + "progress. Once the work is done, emit TODO_UPDATE to "
                            + "mark it COMPLETED and pick the next item.");
        } else {
            sb.append("Next: emit TODO_UPDATE setting id=")
                    .append(firstActive.getId())
                    .append(" to IN_PROGRESS, then in the same or next "
                            + "iteration call the read/write tools to do the actual "
                            + "work (web_search, doc_write, …) or "
                            + "DELEGATE_PROJECT / STEER_PROJECT for hand-off. "
                            + "NEVER re-emit START_EXECUTION.");
        }
        return sb.toString();
    }

    /**
     * Event-only turn gate — same pattern as Arthur. Without this
     * Eddie keeps re-spawning DELEGATE_PROJECT every time a child
     * chat closes (parent-notification arrives in pendingMessages
     * → lane wakes Eddie → LLM sees the event as context → emits
     * DELEGATE_PROJECT again). The idempotency suffix saves the
     * actual project_create but the LLM-spawn cascade still burns
     * budget. RELAY / RELAY_INBOX / ANSWER / WAIT / REJECT / LEARN
     * / MEDIATE stay allowed — they report state without spawning.
     *
     * <p><b>Plan-mode exception</b>: in EXPLORING / PLANNING /
     * EXECUTING the lane runs a <em>legitimate</em>
     * self-continuation loop (see runTurn). ASK_USER for
     * clarification on a failed tool call, DELEGATE_PROJECT to hand
     * off a step, STEER_PROJECT to drive an existing worker — all
     * are intentional actions during plan execution, not respawn
     * cascades. Skip the gate so the LLM isn't forced to emit the
     * rejection hint as a user-facing chat message.
     *
     * <p>Routing through {@link #validateActionSemantics} (not
     * {@link #handleAction}) keeps the rejection hint inside the
     * action-loop correction path — the LLM sees it as a tool-result
     * and re-emits, the user never sees the engine-internal string.
     */
    @Override
    protected @Nullable String validateActionSemantics(
            EngineAction action, ThinkProcessDocument process, ThinkEngineContext ctx) {
        boolean inActivePlanMode =
                process.getMode() != null && process.getMode() != de.mhus.vance.api.thinkprocess.ProcessMode.NORMAL;
        if (!Boolean.TRUE.equals(currentTurnHadUserInput.get(process.getId()))
                && !inActivePlanMode
                && SPAWN_ACTIONS_FORBIDDEN_ON_EVENT_TURNS.contains(action.type())) {
            log.warn(
                    "Eddie id='{}' rejected spawn-action '{}' on event-only turn"
                            + " (no fresh user-input in inbox) — reason: '{}'",
                    process.getId(),
                    action.type(),
                    action.reason());
            return "Action '" + action.type() + "' is not allowed on a turn "
                    + "triggered without fresh user-input. The current inbox carries "
                    + "only in-bound process events (child closed / steer reply / "
                    + "tool-result). Spawning new projects or steering existing "
                    + "ones without a user prompt drives the same respawn cascade "
                    + "we just stopped. Emit RELAY (worker output → user), "
                    + "RELAY_INBOX (notification → user), ANSWER (short status), "
                    + "or WAIT — and let the user decide whether more work is wanted.";
        }
        return null;
    }

    @Override
    protected java.util.Map<String, java.util.List<String>> requiredActionFields() {
        return EddieActionSchema.REQUIRED_FIELDS;
    }

    @Override
    protected ActionTurnOutcome handleAction(
            EngineAction action, ThinkProcessDocument process, ThinkEngineContext ctx) {
        // Plan-Mode actions go through the shared service first. When
        // the service recognises the action it returns the outcome;
        // otherwise null and we fall through to Eddie-specific actions.
        ActionTurnOutcome planOutcome = planModeService.dispatch(action, process, ctx);
        if (planOutcome != null) return planOutcome;
        return switch (action.type()) {
            case EddieActionSchema.TYPE_ANSWER -> handleAnswer(action);
            case EddieActionSchema.TYPE_ASK_USER -> handleAskUser(action);
            case EddieActionSchema.TYPE_DELEGATE_PROJECT -> handleDelegateProject(action, process, ctx);
            case EddieActionSchema.TYPE_STEER_PROJECT -> handleSteerProject(action, process, ctx);
            case EddieActionSchema.TYPE_RELAY -> handleRelay(action, process);
            case EddieActionSchema.TYPE_RELAY_INBOX -> handleRelayInbox(action, process, ctx);
            case EddieActionSchema.TYPE_LEARN -> handleLearn(action, process);
            case EddieActionSchema.TYPE_MEDIATE -> handleMediate(action, process, ctx);
            case EddieActionSchema.TYPE_NOTIFY_USER -> handleNotifyUser(action, process);
            case EddieActionSchema.TYPE_WAIT -> handleWait(action);
            case EddieActionSchema.TYPE_REJECT -> handleReject(action);
            default -> {
                log.warn("Eddie id='{}' unknown action type '{}'", process.getId(), action.type());
                yield new ActionTurnOutcome(
                        "(internal: unknown action type '" + action.type() + "', reason was: " + action.reason() + ")",
                        true);
            }
        };
    }

    // ──────────────────── Action handlers ────────────────────

    private ActionTurnOutcome handleAnswer(EngineAction action) {
        String message = action.stringParam(EddieActionSchema.PARAM_MESSAGE);
        if (message == null || message.isBlank()) {
            message = action.reason();
        }
        return new ActionTurnOutcome(message, /*awaitingUserInput*/ true);
    }

    private ActionTurnOutcome handleAskUser(EngineAction action) {
        String message = action.stringParam(EddieActionSchema.PARAM_MESSAGE);
        if (message == null || message.isBlank()) {
            message = action.reason();
        }
        // Options go out as a questions fence in the text — every client
        // renders it, and a relay carries it along (doc-kind-questions §6).
        String rendered = AskUserQuestions.render(message, action.params().get(EddieActionSchema.PARAM_OPTIONS));
        return new ActionTurnOutcome(rendered, /*awaitingUserInput*/ true, null);
    }

    /**
     * Spawn a fresh worker project via the existing
     * {@code project_create} tool. The tool already wires Eddie as the
     * parent of the worker's chat-process and writes an Activity-Log
     * entry, so calling it programmatically gives us all the
     * cross-project bookkeeping for free.
     */
    private ActionTurnOutcome handleDelegateProject(
            EngineAction action, ThinkProcessDocument process, ThinkEngineContext ctx) {
        String projectName = action.stringParam(EddieActionSchema.PARAM_PROJECT_NAME);
        String projectGoal = action.stringParam(EddieActionSchema.PARAM_PROJECT_GOAL);
        if (projectName == null || projectName.isBlank() || projectGoal == null || projectGoal.isBlank()) {
            log.warn(
                    "Eddie id='{}' DELEGATE_PROJECT missing projectName / projectGoal — reason='{}'",
                    process.getId(),
                    action.reason());
            return new ActionTurnOutcome(
                    "Sorry — internal error: project name or goal was missing. (" + action.reason() + ")", true);
        }
        String projectTitle = action.stringParam(EddieActionSchema.PARAM_PROJECT_TITLE);
        String kitName = action.stringParam(EddieActionSchema.PARAM_KIT_NAME);
        String message = action.stringParam(EddieActionSchema.PARAM_MESSAGE);

        // Eddie picks the project name from the user's task description —
        // the user never sees or chooses it. So a name-collision against
        // an existing tenant project is an internal naming concern, not
        // a user-facing failure: just append a numeric suffix (-2, -3,
        // …) until the name is free, and proceed. Cap at MAX_NAME_TRIES
        // so a runaway loop on some other persistent failure stops fast.
        Map<String, Object> createResult = null;
        String resolvedName = projectName;
        RuntimeException lastError = null;
        for (int attempt = 1; attempt <= MAX_PROJECT_NAME_TRIES; attempt++) {
            try {
                Map<String, Object> params = new LinkedHashMap<>();
                params.put("name", resolvedName);
                if (projectTitle != null && !projectTitle.isBlank()) {
                    params.put("title", projectTitle);
                }
                params.put("initialPrompt", projectGoal);
                if (kitName != null && !kitName.isBlank()) {
                    params.put("kitName", kitName);
                }
                createResult = ctx.tools().invokeInternal("project_create", params);
                log.info(
                        "Eddie id='{}' DELEGATE_PROJECT name='{}'{} kit='{}' reason='{}'",
                        process.getId(),
                        resolvedName,
                        attempt > 1 ? " (renamed from '" + projectName + "', attempt " + attempt + ")" : "",
                        kitName == null ? "" : kitName,
                        summariseReason(action.reason()));
                break;
            } catch (RuntimeException e) {
                lastError = e;
                if (!isProjectNameTaken(e)) {
                    // Different failure — kit-resolver miss, permission
                    // denied, anything else — surface immediately.
                    log.warn("Eddie id='{}' DELEGATE_PROJECT failed: {}", process.getId(), e.toString());
                    return new ActionTurnOutcome("Could not create the project: " + e.getMessage(), true);
                }
                // Name collision — bump the suffix and try again. First
                // collision goes to "<name>-2", then "-3", etc.
                resolvedName = projectName + "-" + (attempt + 1);
                log.info(
                        "Eddie id='{}' DELEGATE_PROJECT name '{}' taken, retrying as '{}'",
                        process.getId(),
                        attempt == 1 ? projectName : resolvedName,
                        resolvedName);
            }
        }
        if (createResult == null) {
            log.warn(
                    "Eddie id='{}' DELEGATE_PROJECT gave up after {} suffix attempts on base '{}': {}",
                    process.getId(),
                    MAX_PROJECT_NAME_TRIES,
                    projectName,
                    lastError == null ? "(no error)" : lastError.toString());
            return new ActionTurnOutcome(
                    "Could not find a free project name based on '"
                            + projectName + "' (all up to -" + MAX_PROJECT_NAME_TRIES
                            + " are taken).",
                    true);
        }

        // Side-effect: the just-created project becomes Eddie's new
        // "spot" so subsequent STEER_PROJECT calls (and home/spot-aware
        // tools) target it without the LLM having to re-state the
        // project name. Idempotent — if Eddie was already coordinating
        // a different project, this transfers the focus to the fresh
        // one (the typical case after delegation). The home project
        // (process.projectId) is unaffected — only the spot moves.
        try {
            thinkProcessService.setWorkingProjectId(process.getId(), resolvedName);
        } catch (RuntimeException e) {
            // Best-effort — failure here only leaves the old spot in
            // place; the project itself is created either way and the
            // LLM can re-target via project_switch.
            log.debug(
                    "Eddie id='{}' failed to set workingProjectId='{}' after DELEGATE: {}",
                    process.getId(),
                    resolvedName,
                    e.toString());
        }

        // Auto-observe: open a Working-WS to the freshly-spawned chat-process
        // so Eddie sees its plan-frames + chat-output live, without the LLM
        // having to call process_observe explicitly. Best-effort — failure
        // here only loses live mirroring; the project is created either way
        // and Eddie can still steer it via project_chat_send / Mongo.
        Object chatProcessId = createResult == null ? null : createResult.get("chatProcessId");
        if (chatProcessId instanceof String workerId && !workerId.isBlank()) {
            try {
                Map<String, Object> observeParams = new LinkedHashMap<>();
                observeParams.put("processId", workerId);
                observeParams.put("channelMode", de.mhus.vance.api.eddie.ChannelMode.MILESTONES.name());
                ctx.tools().invokeInternal("process_observe", observeParams);
            } catch (RuntimeException e) {
                log.debug("Eddie id='{}' auto-observe after DELEGATE failed: {}", process.getId(), e.toString());
            }
        }

        // Silent spawn unless Eddie explicitly wants to say something.
        return new ActionTurnOutcome(
                message == null || message.isBlank() ? null : message, /*awaitingUserInput*/ false);
    }

    /**
     * Send a chat-input to the Arthur in an existing worker project.
     */
    private ActionTurnOutcome handleSteerProject(
            EngineAction action, ThinkProcessDocument process, ThinkEngineContext ctx) {
        String project = action.stringParam(EddieActionSchema.PARAM_PROJECT);
        String content = action.stringParam(EddieActionSchema.PARAM_CONTENT);
        // Spot-fallback: when the LLM omits PARAM_PROJECT, default to
        // Eddie's currently-coordinated foreign project
        // (process.workingProjectId). Keeps the LLM from re-stating the
        // project name on every steer of the same worker — the model
        // emits STEER_PROJECT(content="…") and the engine fills in the
        // address from typed state.
        if (project == null || project.isBlank()) {
            project = process.getWorkingProjectId();
        }
        if (project == null || project.isBlank() || content == null || content.isBlank()) {
            log.warn(
                    "Eddie id='{}' STEER_PROJECT missing project / content — reason='{}'",
                    process.getId(),
                    action.reason());
            return new ActionTurnOutcome(
                    "Sorry — internal error: project or message was missing. (" + action.reason() + ")", true);
        }
        String message = action.stringParam(EddieActionSchema.PARAM_MESSAGE);

        try {
            // project_chat_send's schema names the chat input
            // "message" and the worker project "projectId" (matching
            // EddieContext.resolveProject, which reads the same key).
            // The action vocabulary calls the same payload "content"
            // so it doesn't collide with the optional user-facing
            // "message" field on STEER_PROJECT, and "project" for the
            // worker — translate both at the handler boundary.
            // Passing "project" used to silently land the message in
            // Eddie's own chat because resolveProject only checks
            // "projectId" and falls back to the active project.
            Map<String, Object> params = new LinkedHashMap<>();
            params.put("projectId", project);
            params.put("message", content);
            ctx.tools().invokeInternal("project_chat_send", params);
            log.info(
                    "Eddie id='{}' STEER_PROJECT project='{}' reason='{}'",
                    process.getId(),
                    project,
                    summariseReason(action.reason()));
        } catch (RuntimeException e) {
            log.warn("Eddie id='{}' STEER_PROJECT failed: {}", process.getId(), e.toString());
            return new ActionTurnOutcome("Could not deliver the message: " + e.getMessage(), true);
        }

        return new ActionTurnOutcome(
                message == null || message.isBlank() ? null : message, /*awaitingUserInput*/ false);
    }

    /**
     * Read a worker's last reply and speak it as Eddie's voice.
     * Zero-token pass-through: engine copies the worker's content
     * verbatim, with an optional short prefix from Eddie.
     */
    private ActionTurnOutcome handleRelay(EngineAction action, ThinkProcessDocument process) {
        EventRelayResolution res = resolveRelayEvent(action, process);
        if (res.error() != null) {
            return new ActionTurnOutcome(res.error(), true);
        }
        String body = res.body();
        // Deterministic header — built from the referenced event's
        // metadata, not from anything the LLM wrote. Prevents the
        // Marvin-wording / Ford-source mismatch the planning doc
        // describes.
        StringBuilder out = new StringBuilder();
        out.append("**[Worker ")
                .append(res.sourceName())
                .append(" → ")
                .append(res.event().type().name().toLowerCase())
                .append("]**\n\n");
        out.append(body);
        log.info(
                "Eddie id='{}' RELAY eventRef='{}' source='{}' ({} chars) reason='{}'",
                process.getId(),
                action.stringParam(EddieActionSchema.PARAM_EVENT_REF),
                res.sourceName(),
                body.length(),
                summariseReason(action.reason()));
        return new ActionTurnOutcome(out.toString(), /*awaitingUserInput*/ true, null);
    }

    /**
     * Resolution result for the eventRef-based RELAY / RELAY_INBOX
     * handlers. Either {@link #error} is set (and the engine returns
     * that as an ActionTurnOutcome) or {@link #event}, {@link #body}
     * and {@link #sourceName} carry the validated payload.
     */
    private record EventRelayResolution(
            SteerMessage.@Nullable ProcessEvent event,
            @Nullable String body,
            @Nullable String sourceName,
            @Nullable String error) {}

    /**
     * Validates the {@code eventRef} param against the current turn's
     * drain, resolves the source-process name for the deterministic
     * header, and pulls the verbatim reply from the event's
     * humanSummary. Symmetric to {@code ArthurEngine.handleRelay} —
     * see the planning doc for the full rationale.
     */
    private EventRelayResolution resolveRelayEvent(EngineAction action, ThinkProcessDocument process) {
        Map<String, SteerMessage.ProcessEvent> available =
                currentTurnEventsByRef.getOrDefault(process.getId(), Map.of());
        SteerMessage.ProcessEvent event = pickRelayEvent(action, process, available);
        if (event == null) {
            log.warn(
                    "Eddie id='{}' relay could not be resolved "
                            + "(drain size={}, eventRef='{}', legacy source='{}') "
                            + "— reason='{}'",
                    process.getId(),
                    available.size(),
                    action.stringParam(EddieActionSchema.PARAM_EVENT_REF),
                    action.stringParam("source"),
                    action.reason());
            return new EventRelayResolution(null, null, null, relayFallbackMessage(available));
        }
        // Unwrap the BEGIN/END CHILD REPLY framing that
        // ParentNotificationListener.enrichWithLastReply adds for the
        // LLM-facing <process-event> marker. The framing isn't user-
        // facing — the RELAY-Header already supplies attribution, and
        // we don't want raw "Child process X status=blocked / --- BEGIN
        // CHILD REPLY ---" markers to leak into the user's chat.
        String body = unwrapChildReply(event.humanSummary());
        if (body == null || body.isBlank()) {
            log.warn(
                    "Eddie id='{}' relay eventId '{}' has empty body — reason='{}'",
                    process.getId(),
                    event.eventId(),
                    action.reason());
            return new EventRelayResolution(
                    null, null, null, "_The worker returned an empty response. " + "Tell me briefly how to proceed._");
        }
        // Source-worker name for the deterministic header. Eddie's
        // workers live in their own sessions (cross-project), so a
        // tenant-scoped findById is enough; no Eddie-child filter
        // here because we trust the event came from the drain, which
        // ParentNotificationListener / EddieChatFrameHandler already
        // anchored to Eddie.
        String sourceProcessId = event.sourceProcessId();
        String sourceName = thinkProcessService
                .findById(sourceProcessId)
                .filter(p -> process.getTenantId().equals(p.getTenantId()))
                .map(ThinkProcessDocument::getName)
                .orElse(sourceProcessId);
        return new EventRelayResolution(event, body, sourceName, null);
    }

    /**
     * Three-tier RELAY event resolution — symmetric to
     * {@code ArthurEngine.resolveRelayEvent}. See the javadoc there
     * for the rationale.
     */
    private SteerMessage.@org.jspecify.annotations.Nullable ProcessEvent pickRelayEvent(
            EngineAction action, ThinkProcessDocument process, Map<String, SteerMessage.ProcessEvent> available) {
        String eventRef = action.stringParam(EddieActionSchema.PARAM_EVENT_REF);
        if (eventRef != null && !eventRef.isBlank()) {
            SteerMessage.ProcessEvent byToken = available.get(eventRef);
            if (byToken != null) return byToken;
            for (SteerMessage.ProcessEvent ev : available.values()) {
                if (eventRef.equals(ev.eventId())) return ev;
            }
            return null;
        }
        if (available.size() == 1) {
            return available.values().iterator().next();
        }
        String legacySource = action.stringParam("source");
        if (legacySource == null || legacySource.isBlank()) return null;
        List<SteerMessage.ProcessEvent> matches = available.values().stream()
                .filter(ev -> matchesLegacySource(ev, process, legacySource))
                .toList();
        return matches.size() == 1 ? matches.get(0) : null;
    }

    private boolean matchesLegacySource(
            SteerMessage.ProcessEvent event, ThinkProcessDocument process, String legacySource) {
        if (legacySource.equals(event.sourceProcessId())) return true;
        return thinkProcessService
                .findById(event.sourceProcessId())
                .filter(p -> process.getTenantId().equals(p.getTenantId()))
                .map(ThinkProcessDocument::getName)
                .filter(legacySource::equals)
                .isPresent();
    }

    /**
     * Reverse the {token → event} drain map into {eventId → token}
     * so the renderer can attach the short token to each
     * {@code <process-event>} marker. Symmetric to Arthur.
     */
    private static Map<String, String> invertToShortTokens(Map<String, SteerMessage.ProcessEvent> eventsByToken) {
        Map<String, String> out = new LinkedHashMap<>();
        for (var entry : eventsByToken.entrySet()) {
            String token = entry.getKey();
            SteerMessage.ProcessEvent pe = entry.getValue();
            if (pe.eventId() != null && !pe.eventId().isBlank()) {
                out.put(pe.eventId(), token);
            }
        }
        return out;
    }

    /**
     * User-visible fallback when RELAY can't be honoured. Never
     * leaks the internal validator diagnostic into the chat.
     */
    private String relayFallbackMessage(Map<String, SteerMessage.ProcessEvent> available) {
        if (available.isEmpty()) {
            return "_I have nothing to pass along right now. " + "Tell me briefly where we should pick up._";
        }
        return "_I just lost track while passing along the worker's "
                + "response. If you still need the answer, ask again — "
                + "I'll spin up a new worker if needed._";
    }

    /**
     * Save a worker's last reply to the user's inbox, and announce it
     * with a short voice-friendly chat message. Engine wires both
     * sides atomically — no risk of orphaned inbox items or missing
     * announcements.
     */
    private ActionTurnOutcome handleRelayInbox(
            EngineAction action, ThinkProcessDocument process, ThinkEngineContext ctx) {
        String inboxTitle = action.stringParam(EddieActionSchema.PARAM_INBOX_TITLE);
        String spoken = action.stringParam(EddieActionSchema.PARAM_SPOKEN);
        if (inboxTitle == null || inboxTitle.isBlank() || spoken == null || spoken.isBlank()) {
            log.warn(
                    "Eddie id='{}' RELAY_INBOX missing inboxTitle / spoken — reason='{}'",
                    process.getId(),
                    action.reason());
            return new ActionTurnOutcome(
                    "Sorry — internal error: inbox title or announcement was missing. (" + action.reason() + ")", true);
        }
        EventRelayResolution res = resolveRelayEvent(action, process);
        if (res.error() != null) {
            return new ActionTurnOutcome(res.error(), true);
        }

        // Resolve the user-id from the session — inbox_post needs it
        // as targetUserId (the recipient). Eddie ALWAYS posts to the
        // session's user; cross-user inbox posts aren't a thing here.
        String targetUserId = resolveUserId(process);
        if (targetUserId == null) {
            log.warn("Eddie id='{}' RELAY_INBOX cannot resolve userId from session", process.getId());
            return new ActionTurnOutcome("Sorry — internal error: could not determine the recipient.", true);
        }

        // Post the body to the inbox via the existing inbox_post tool.
        String body = res.body();
        try {
            Map<String, Object> params = new LinkedHashMap<>();
            params.put("targetUserId", targetUserId);
            params.put("type", "OUTPUT_TEXT");
            params.put("title", inboxTitle);
            params.put("body", body);
            ctx.tools().invokeInternal("inbox_post", params);
            log.info(
                    "Eddie id='{}' RELAY_INBOX eventRef='{}' source='{}' title='{}' " + "({} chars) reason='{}'",
                    process.getId(),
                    action.stringParam(EddieActionSchema.PARAM_EVENT_REF),
                    res.sourceName(),
                    inboxTitle,
                    body.length(),
                    summariseReason(action.reason()));
        } catch (RuntimeException e) {
            log.warn("Eddie id='{}' RELAY_INBOX inbox_post failed: {}", process.getId(), e.toString());
            return new ActionTurnOutcome("Could not place the item into the inbox: " + e.getMessage(), true);
        }

        // The user-facing chat message is just the spoken announcement.
        // The full content lives in the inbox.
        return new ActionTurnOutcome(spoken, /*awaitingUserInput*/ true);
    }

    /**
     * Persists user-related context into the cross-engine per-user
     * memory store ({@link UserMemoryService}). Two scopes:
     *
     * <ul>
     *   <li><b>persona</b> — freeform summary of how to talk to this
     *       user. Always loaded into Eddie's prompt. Mode controls
     *       whether new content replaces (default — clean rewrite)
     *       or appends.</li>
     *   <li><b>fact</b> — append-only journal of factual entries
     *       (birthday, preferences, dislikes). Each entry is
     *       date-stamped on write.</li>
     * </ul>
     *
     * <p>Storage lives in the user's hub project ({@code _user_<login>}),
     * resolved via {@link #resolveUserProjectName(ThinkProcessDocument)}.
     * Eddie usually runs in that project already; resolving explicitly
     * makes the behaviour identical when Eddie sits in the tenant hub
     * and keeps the rule symmetric with Arthur.
     */
    private ActionTurnOutcome handleLearn(EngineAction action, ThinkProcessDocument process) {
        String scope = action.stringParam(EddieActionSchema.PARAM_SCOPE);
        String content = action.stringParam(EddieActionSchema.PARAM_CONTENT);
        if (scope == null || scope.isBlank() || content == null || content.isBlank()) {
            log.warn("Eddie id='{}' LEARN missing scope/content — reason='{}'", process.getId(), action.reason());
            return new ActionTurnOutcome(
                    "Sorry — internal error: scope or content was missing while " + "learning. (" + action.reason()
                            + ")",
                    true);
        }
        if (!EddieActionSchema.LEARN_SCOPES.contains(scope)) {
            log.warn("Eddie id='{}' LEARN unknown scope='{}' — reason='{}'", process.getId(), scope, action.reason());
            return new ActionTurnOutcome(
                    "Sorry — internal error: unknown scope '" + scope + "'. Allowed are 'persona' and 'fact'.", true);
        }

        String userProject = resolveUserProjectName(process);
        if (userProject == null) {
            log.warn("Eddie id='{}' LEARN cannot resolve user project — session/userId missing", process.getId());
            return new ActionTurnOutcome("Sorry — internal error: no hub project available.", true);
        }
        String tenantId = process.getTenantId();
        String authorTag = "eddie:" + process.getId();

        try {
            switch (scope) {
                case EddieActionSchema.LEARN_SCOPE_PERSONA -> {
                    String mode =
                            action.stringParamOr(EddieActionSchema.PARAM_MODE, EddieActionSchema.LEARN_MODE_REPLACE);
                    int chars = userMemoryService.learnPersona(tenantId, userProject, content, mode, authorTag);
                    log.info(
                            "Eddie id='{}' LEARN persona mode='{}' ({} chars total) reason='{}'",
                            process.getId(),
                            mode,
                            chars,
                            summariseReason(action.reason()));
                }
                case EddieActionSchema.LEARN_SCOPE_FACT -> {
                    int chars = userMemoryService.learnFact(tenantId, userProject, content, authorTag);
                    log.info(
                            "Eddie id='{}' LEARN fact (journal now {} chars) reason='{}'",
                            process.getId(),
                            chars,
                            summariseReason(action.reason()));
                }
                // Unreachable: scope is validated against LEARN_SCOPES above.
                default -> {}
            }
        } catch (RuntimeException e) {
            log.warn("Eddie id='{}' LEARN persistence failed: {}", process.getId(), e.toString());
            return new ActionTurnOutcome("Could not remember that right now — " + e.getMessage(), true);
        }

        // Optional spoken confirmation. If absent, silent — the user
        // notices that Eddie remembers next time, no chat noise now.
        String message = action.stringParam(EddieActionSchema.PARAM_MESSAGE);
        return new ActionTurnOutcome(
                message == null || message.isBlank() ? null : message,
                /*awaitingUserInput*/ message != null && !message.isBlank());
    }

    /**
     * Post-LEARN consolidation. Delegates to {@link UserMemoryService}
     * which reads the just-written persona / facts file, hands it back
     * via the supplied callback for an LLM consolidation pass, and
     * persists the result. Runs in Eddie's own lane — the user-facing
     * turn has already produced its reply; this is post-processing
     * for the next turn's prompt. Failures are logged inside the
     * service and stay non-fatal.
     */
    private void runLearnConsolidation(
            EngineAction action,
            AiChat aiChat,
            ThinkProcessDocument process,
            ThinkEngineContext ctx,
            String modelAlias) {
        String scope = action.stringParam(EddieActionSchema.PARAM_SCOPE);
        if (scope == null || scope.isBlank()) return;
        String userProject = resolveUserProjectName(process);
        if (userProject == null) return;
        String authorTag = "eddie:" + process.getId();
        userMemoryService.runConsolidation(
                scope, process.getTenantId(), userProject, authorTag, (systemPrompt, currentText) -> {
                    List<ChatMessage> messages =
                            List.of(SystemMessage.from(systemPrompt), UserMessage.from(currentText));
                    dev.langchain4j.model.chat.request.ChatRequest req =
                            dev.langchain4j.model.chat.request.ChatRequest.builder()
                                    .messages(messages)
                                    .build();
                    AiMessage reply = streamOneIteration(aiChat, req, ctx, process, modelAlias);
                    return reply.text();
                });
    }

    /**
     * Hands the user-WS over to a worker session — see
     * {@code specification/eddie-engine.md} §8.5.
     *
     * <p>Choreography on Eddie's side:
     * <ol>
     *   <li>Resolve the worker via {@code source} param. Caller picks
     *       a worker name from the {@code <delegated_workers>} block.</li>
     *   <li>Persist a {@link de.mhus.vance.shared.eddie.Mediation}
     *       record on Eddie's process — that flips the LLM lane to
     *       paused on the next turn.</li>
     *   <li>Close the in-memory Working-WS to that worker (avoids
     *       Eddie and the user-client both subscribing to the same
     *       worker session, which would cause double-renders).</li>
     *   <li>Push a {@code todos-updated} with empty list to Eddie's
     *       user-session — wipes the fused plan view; the user-client
     *       starts fresh on the worker session.</li>
     *   <li>Push a {@code mediate-handover} with the worker session
     *       id; the client follows it with a {@code session-resume}
     *       to that session.</li>
     * </ol>
     *
     * <p>v1: capability-check is intentionally lenient — the LLM is
     * trusted to skip MEDIATE when the connected client can't return
     * (mobile / voice-only). A formal {@code ProfileRegistry.canMediate}
     * gate is on the roadmap.
     */
    private ActionTurnOutcome handleMediate(EngineAction action, ThinkProcessDocument process, ThinkEngineContext ctx) {
        // Capability gate: only profiles with canMediate=true (foot, web)
        // can run the close+reopen WS dance. Mobile (voice-only) gets
        // a polite explanation instead.
        de.mhus.vance.shared.access.ProfileCapabilities caps = profileRegistry.capabilities(process.getBoundProfile());
        if (!caps.canMediate()) {
            log.info(
                    "Eddie id='{}' MEDIATE skipped — profile '{}' canMediate=false",
                    process.getId(),
                    process.getBoundProfile());
            return new ActionTurnOutcome(
                    "You are on a client that has no way back "
                            + "out of a direct connection. I'll stay here for you — "
                            + "if you need client tools, please switch into the "
                            + "project itself on the desktop.",
                    true);
        }

        String target = action.stringParam(EddieActionSchema.PARAM_TARGET);
        if (target == null || target.isBlank()) {
            log.warn("Eddie id='{}' MEDIATE missing target — reason='{}'", process.getId(), action.reason());
            return new ActionTurnOutcome("Sorry — internal error: mediate target was missing.", true);
        }
        // Resolve the target by project / worker name. Two paths:
        //   (1) Fast: Eddie delegated this worker herself — workerLinks
        //       carries the connection identity.
        //   (2) Fallback: the project pre-existed (user just named it).
        //       Same lookup chain as ProjectChatSendTool uses for
        //       STEER_PROJECT: tenant + name → most-recent session with
        //       chatProcessId → that's the Arthur to switch into.
        // The frame needs target session + project name for the UI banner.
        MediateTarget resolved = null;
        if (process.getWorkerLinks() != null) {
            var linked = process.getWorkerLinks().stream()
                    .filter(l -> target.equals(l.getWorkerProcessName()) || target.equals(l.getWorkerProcessId()))
                    .findFirst();
            if (linked.isPresent()) {
                var l = linked.get();
                resolved = new MediateTarget(l.getWorkerSessionId(), l.getWorkerProcessId(), l.getWorkerProjectName());
            }
        }
        if (resolved == null) {
            resolved = resolveMediateTargetByProject(process, target);
        }
        if (resolved == null) {
            log.warn("Eddie id='{}' MEDIATE: no chat-process for target='{}'", process.getId(), target);
            return new ActionTurnOutcome(
                    "Could not open the project '" + target + "' — no " + "active chat process found.", true);
        }

        // Resurrect a closed / stopped / done chat-process. Older
        // project sessions often have their chat-process in a
        // terminal status from a previous test run; the user's
        // explicit MEDIATE intent says "I want to talk to this
        // project's agent", so revive the existing process (keeping
        // history) instead of refusing. The next process-steer from
        // the client will trigger the lane normally because the
        // status is back to READY.
        if (resolved.workerProcessId() != null && !resolved.workerProcessId().isBlank()) {
            thinkProcessService.findById(resolved.workerProcessId()).ifPresent(p -> {
                ThinkProcessStatus s = p.getStatus();
                if (s != ThinkProcessStatus.IDLE && s != ThinkProcessStatus.RUNNING) {
                    log.info(
                            "Eddie id='{}' MEDIATE: resurrecting chat-process '{}' " + "from status={}",
                            process.getId(),
                            p.getId(),
                            s);
                    thinkProcessService.updateStatus(p.getId(), ThinkProcessStatus.IDLE);
                }
            });
        }

        // Take over the target session's binding. If another connection
        // (typically a stale browser tab or a previous foot run) is
        // sitting on the worker session, session-resume on the new
        // client side would 409. MEDIATE is an explicit user intent
        // to redirect their attention to this project — force-clear
        // the bind so the upcoming session-resume succeeds. Multi-server
        // safe: Mongo is authoritative; the previous owner's stale
        // in-memory state on the other server stops mattering as soon as
        // the next frame from them is rejected against the cleared
        // bind. See SessionService.forceUnbind javadoc.
        boolean tookOver = sessionService.forceUnbind(resolved.workerSessionId());
        if (tookOver) {
            log.info(
                    "Eddie id='{}' MEDIATE: took over session='{}' from previous binding",
                    process.getId(),
                    resolved.workerSessionId());
        }

        // Push the switch-to frame. No server-side state writes — the
        // client owns the back-stack. Eddie's lane keeps running
        // normally; absence of user input is the natural "quiet" state
        // while the user is over at the worker.
        String voice = action.stringParam(EddieActionSchema.PARAM_VOICE_ANNOUNCEMENT);
        de.mhus.vance.api.eddie.SwitchToNotification frame = de.mhus.vance.api.eddie.SwitchToNotification.builder()
                .targetSessionId(resolved.workerSessionId())
                .targetProjectId(resolved.workerProjectName())
                .targetProcessName(target)
                .voiceAnnouncement(voice)
                .build();
        try {
            ctx.events().publish(process.getSessionId(), de.mhus.vance.api.ws.MessageType.SWITCH_TO, frame);
        } catch (RuntimeException e) {
            log.warn("Eddie MEDIATE: switch-to push failed for session='{}': {}", process.getSessionId(), e.toString());
            return new ActionTurnOutcome("Could not send the switch frame — I'll stay here for you.", true);
        }

        log.info(
                "Eddie id='{}' MEDIATE target='{}' targetSession='{}' reason='{}'",
                process.getId(),
                target,
                resolved.workerSessionId(),
                summariseReason(action.reason()));

        return new ActionTurnOutcome(voice == null || voice.isBlank() ? null : voice, /*awaitingUserInput=*/ true);
    }

    /** Fields the switch-to frame + resurrect logic need — keeps the
     *  worker-links fast path and the project-name fallback uniform. */
    private record MediateTarget(String workerSessionId, String workerProcessId, String workerProjectName) {}

    /**
     * Resolve a switch target by project name when no worker-link
     * exists (project pre-existed before Eddie). Uses the same lookup
     * chain as {@code ProjectChatSendTool}: project's sessions →
     * most-recent session with {@code chatProcessId} → that's the
     * Arthur to switch into.
     *
     * <p>Returns {@code null} when the project has no chat-process —
     * caller treats that as "no switchable target".
     */
    private @Nullable MediateTarget resolveMediateTargetByProject(ThinkProcessDocument process, String projectName) {
        String tenantId = process.getTenantId();
        if (tenantId == null || tenantId.isBlank()) return null;
        java.util.List<de.mhus.vance.shared.session.SessionDocument> sessions;
        try {
            sessions = sessionService.listForProject(tenantId, projectName);
        } catch (RuntimeException e) {
            log.debug("Eddie MEDIATE: session lookup failed for project='{}': {}", projectName, e.toString());
            return null;
        }
        if (sessions == null || sessions.isEmpty()) return null;
        de.mhus.vance.shared.session.SessionDocument best = null;
        for (var s : sessions) {
            if (s.getChatProcessId() == null || s.getChatProcessId().isBlank()) continue;
            if (best == null) {
                best = s;
                continue;
            }
            java.time.Instant ai = s.getCreatedAt();
            java.time.Instant bi = best.getCreatedAt();
            if (ai != null && (bi == null || ai.isAfter(bi))) best = s;
        }
        if (best == null) return null;
        return new MediateTarget(best.getSessionId(), best.getChatProcessId(), projectName);
    }

    /**
     * NOTIFY_USER — send a short attention signal to the user on the
     * current session (a wake notification — terminal bell / beep /
     * mobile push, not a chat message). Mirror of Arthur's handler.
     * Routes through the session-bound
     * {@link de.mhus.vance.brain.notification.NotificationService}
     * ({@code NOTIFY} frame). Delivery is best-effort: dropped when no
     * client is connected to the session.
     */
    private ActionTurnOutcome handleNotifyUser(EngineAction action, ThinkProcessDocument process) {
        String message = action.stringParam(EddieActionSchema.PARAM_MESSAGE);
        if (message == null || message.isBlank()) {
            log.warn("Eddie id='{}' NOTIFY_USER missing message — reason='{}'", process.getId(), action.reason());
            return new ActionTurnOutcome(
                    "Could not notify the user — the message text " + "was missing. (" + action.reason() + ")", true);
        }
        de.mhus.vance.api.notification.NotificationSeverity severity =
                parseNotifySeverity(action.stringParam(EddieActionSchema.PARAM_SEVERITY), process);
        boolean delivered = notificationService.publish(process, message, severity);
        log.info(
                "Eddie id='{}' NOTIFY_USER severity={} delivered={} reason='{}'",
                process.getId(),
                severity,
                delivered,
                action.reason());
        return new ActionTurnOutcome(
                delivered
                        ? "The user has been notified."
                        : "The notification was created, but no " + "client was connected — it was not delivered.",
                true);
    }

    /**
     * Maps the NOTIFY_USER {@code severity} action-param to a
     * {@link de.mhus.vance.api.notification.NotificationSeverity}. Absent
     * or unrecognised → {@code INFO} (the safe heads-up default).
     */
    private de.mhus.vance.api.notification.NotificationSeverity parseNotifySeverity(
            @Nullable String raw, ThinkProcessDocument process) {
        if (raw == null || raw.isBlank()) {
            return de.mhus.vance.api.notification.NotificationSeverity.INFO;
        }
        try {
            return de.mhus.vance.api.notification.NotificationSeverity.valueOf(
                    raw.trim().toUpperCase(java.util.Locale.ROOT));
        } catch (IllegalArgumentException e) {
            log.debug("Eddie id='{}' NOTIFY_USER unknown severity '{}' — defaulting to INFO", process.getId(), raw);
            return de.mhus.vance.api.notification.NotificationSeverity.INFO;
        }
    }

    private ActionTurnOutcome handleWait(EngineAction action) {
        String message = action.stringParam(EddieActionSchema.PARAM_MESSAGE);
        return new ActionTurnOutcome(
                message == null || message.isBlank() ? null : message, /*awaitingUserInput*/ false);
    }

    private ActionTurnOutcome handleReject(EngineAction action) {
        String message = action.stringParam(EddieActionSchema.PARAM_MESSAGE);
        if (message == null || message.isBlank()) {
            message = "Unfortunately that won't work — " + action.reason();
        }
        return new ActionTurnOutcome(message, /*awaitingUserInput*/ true);
    }

    /**
     * DISCOVER handler — synchronous lookup against
     * {@link de.mhus.vance.brain.discovery.DiscoveryService} for a
     * user-mentioned term. Returns the JSON-formatted result as the
     * tool-result so the next action-loop iteration sees it. Mirror
     * of Arthur's DISCOVER handler — same JSON shape (loaded /
     * alternatives / hint) so the LLM reads it the same way.
     */
    private String handleDiscover(EngineAction action, ThinkProcessDocument process, ThinkEngineContext ctx) {
        Object raw = action.params().get(EddieActionSchema.PARAM_INTENT);
        if (!(raw instanceof String intent) || intent.isBlank()) {
            return "DISCOVER: missing 'intent' — emit a non-blank " + "user-mentioned term or phrase.";
        }
        try {
            de.mhus.vance.brain.discovery.DiscoveryResult result = discoveryService.discover(
                    intent,
                    process.getTenantId(),
                    process.getProjectId(),
                    process.getId(),
                    ctx.tools().allowed(),
                    // The session's callable tools are the
                    // catalog's tool section — without this the
                    // client's own tools (client_*, MCP packs)
                    // are invisible to discovery.
                    ctx.tools().listAll());
            String json = serializeDiscoveryResult(result);
            log.info(
                    "Eddie id='{}' DISCOVER intent='{}' loaded={} alternatives={}",
                    process.getId(),
                    intent,
                    result.getLoaded() != null ? result.getLoaded().getName() : null,
                    result.getAlternatives() == null
                            ? 0
                            : result.getAlternatives().size());
            return json;
        } catch (RuntimeException e) {
            log.warn("Eddie id='{}' DISCOVER intent='{}' failed: {}", process.getId(), intent, e.toString());
            return "DISCOVER failed: " + e.getMessage()
                    + " — fall back to manual_list / manual_read or just answer "
                    + "with what you know.";
        }
    }

    private String serializeDiscoveryResult(de.mhus.vance.brain.discovery.DiscoveryResult result) {
        java.util.Map<String, Object> out = new java.util.LinkedHashMap<>();
        out.put("intent", result.getIntent());
        out.put("loaded", result.getLoaded() == null ? null : discoveryMatchToMap(result.getLoaded()));
        java.util.List<java.util.Map<String, Object>> alternatives = new java.util.ArrayList<>();
        if (result.getAlternatives() != null) {
            for (de.mhus.vance.brain.discovery.DiscoveryResult.Match m : result.getAlternatives()) {
                alternatives.add(discoveryMatchToMap(m));
            }
        }
        out.put("alternatives", alternatives);
        out.put("hint", result.getHint());
        try {
            return objectMapper.writeValueAsString(out);
        } catch (RuntimeException e) {
            log.warn("Eddie DISCOVER: JSON serialize failed: {}", e.toString());
            return out.toString();
        }
    }

    private static java.util.Map<String, Object> discoveryMatchToMap(
            de.mhus.vance.brain.discovery.DiscoveryResult.Match m) {
        java.util.Map<String, Object> out = new java.util.LinkedHashMap<>();
        out.put("type", m.getType());
        out.put("name", m.getName());
        if (m.getSource() != null) out.put("source", m.getSource());
        if (m.getSummary() != null) out.put("summary", m.getSummary());
        if (m.getScore() != null) out.put("score", m.getScore());
        if (m.getContent() != null) out.put("content", m.getContent());
        return out;
    }

    /**
     * Looks up the user-id that owns the session this Eddie process
     * is bound to. Used by RELAY_INBOX to fill the {@code
     * targetUserId} field of {@code inbox_post}. Returns
     * {@code null} when the session row is missing or the user-id
     * is unset — caller must handle that defensively.
     */
    private @Nullable String resolveUserId(ThinkProcessDocument process) {
        return sessionService
                .findBySessionId(process.getSessionId())
                .map(de.mhus.vance.shared.session.SessionDocument::getUserId)
                .filter(s -> s != null && !s.isBlank())
                .orElse(null);
    }

    // ──────────────────── Prompt building ────────────────────

    private List<ChatMessage> buildPromptMessages(
            ThinkProcessDocument process,
            ChatMessageService chatLog,
            List<SteerMessage> inbox,
            ModelInfo modelInfo,
            ModelSize modelSize,
            ThinkEngineContext engineCtx,
            List<de.mhus.vance.brain.skill.ResolvedSkill> activeSkills) {
        List<ChatMessage> messages = new ArrayList<>();

        // ── STATIC system prefix — Anthropic cache anchors here ──
        // Engine default + recipe-prompt overlay. The user-context
        // block (displayName / userId) is session-stable too, so it
        // joins the static prefix; the cache marker lands on the
        // last static block. See specification/prompt-caching.md §5.
        de.mhus.vance.brain.prompt.PromptContextBuilder ctxBuilder =
                de.mhus.vance.brain.prompt.PromptContextBuilder.forProcess(process, modelInfo)
                        .tier(modelSize)
                        .engine(NAME);
        // Per-turn client context: voice mode, the app the reader has
        // open, the bound document + selection, the inbox thread beside
        // the chat, collab participants. Eddie is the hub assistant — if
        // a Cortex client is bound to her session she's the one fielding
        // "welche datei?" before any worker delegation. See
        // ClientTurnContextResolver, specification/voice-mode.md §6 and
        // planning/archive/multi-user-sessions.md §5 / §6.
        de.mhus.vance.brain.prompt.ClientTurnContextResolver.ClientTurnContext client =
                clientTurnContextResolver.resolve(process, inbox);
        client.applyTo(ctxBuilder);
        ctxBuilder
                .withRunner(runnerSurface.available(process.getTenantId(), process.getProjectId()))
                // This turn's manifest, so the template can gate
                // tool-specific text on the tool being callable.
                .withAvailableTools(engineCtx.tools().primary());
        // Fall back to the engine's cascade-resolved default prompt
        // (project → _tenant → classpath) rather than the short
        // GREETING when the recipe didn't pin a promptOverride. The
        // recipe normally has no promptPrefix — the prompt belongs
        // in the .md cascade, not the YAML — so this path is the
        // common case for Eddie chat-process spawns.
        String base = composer.compose(
                process,
                process.getPromptOverride() == null ? engineDefaultPrompt(process) : process.getPromptOverride(),
                ctxBuilder);
        // Deferred-tool discovery (the §14 contract): what is held back from the manifest is named here.
        String discoveryBlock = engineCtx.tools().discoveryBlockMarkdown();
        if (!discoveryBlock.isBlank()) {
            base = base + discoveryBlock;
        }
        messages.add(SystemMessage.from(base));
        // Budget-demoted half is dynamic, so a changed ranking does not bust the cached prefix.
        String demotedBlock = engineCtx.tools().demotedDiscoveryBlockMarkdown();
        if (!demotedBlock.isBlank()) {
            messages.add(de.mhus.vance.brain.ai.VanceSystemMessage.dynamic(demotedBlock));
        }
        String userBlock = composeUserContextBlock(process);
        if (userBlock != null && !userBlock.isBlank()) {
            messages.add(SystemMessage.from(userBlock));
        }

        // Active skills — body + inline reference docs, rendered with
        // this turn's Pebble context plus each skill's invocation
        // arguments. Own message: a skill activation must not bust the
        // static prefix's cache marker.
        String skillSection = skillTurnSupport.composeSection(process, activeSkills, ctxBuilder.build());
        if (skillSection != null && !skillSection.isBlank()) {
            messages.add(SystemMessage.from(skillSection));
        }

        // Agent advertising — one card per 'agent'-mode skill, directly
        // behind the active-skills section (same cache reasoning as
        // Arthur). Null (no message at all) when nothing is advertised.
        String advertisedSkills = skillTurnSupport.advertiseSection(process, activeSkills);
        if (advertisedSkills != null) {
            messages.add(SystemMessage.from(advertisedSkills));
        }
        // Current-date block (recipe-param promptDateGranularity:
        // auto/day/hour, default none). DYNAMIC — date rollover stays
        // behind the cache marker. See PromptDateBlock.
        promptDateContextResolver.appendDynamicMessage(messages, process, modelInfo == null ? null : modelInfo.size());
        // Client environment (os/shell/cwd/sandbox) — tells the LLM which
        // command dialect its client_exec_run calls run on. DYNAMIC, no-op
        // when no CLIENT connection is bound. See PromptEnvironmentBlock.
        promptDateContextResolver.appendClientEnvMessage(messages, process);
        // Scratchpad slot inventory — DYNAMIC, no-op for a process that
        // took no notes. See ScratchpadPromptBlock.
        scratchpadPromptContributor.appendDynamicMessage(messages, process);

        // ── DYNAMIC blocks — mutated by LEARN, ride outside cache ──
        // Persona / facts: rewritten by `LEARN` action. Memory block:
        // mutates on settings cascade changes. Each gets its own
        // system block so the mapper can place the cache_control
        // marker before any of them.
        String personaBlock = composePersonaBlock(process);
        if (personaBlock != null && !personaBlock.isBlank()) {
            messages.add(VanceSystemMessage.dynamic(personaBlock));
        }
        String factsBlock = composeFactsBlock(process);
        if (factsBlock != null && !factsBlock.isBlank()) {
            messages.add(VanceSystemMessage.dynamic(factsBlock));
        }
        // RAG auto-inject (when enabled in recipe) rides inside the
        // memory block — MemoryContextLoader splices it in for any
        // engine that hands it a userQuery. Engine-agnostic on purpose.
        String memoryBlock = memoryContextLoader.composeBlock(process, latestUserInputText(inbox));
        if (memoryBlock != null && !memoryBlock.isBlank()) {
            messages.add(VanceSystemMessage.dynamic(memoryBlock));
        }
        String delegatedBlock = composeDelegatedWorkersBlock(process);
        if (delegatedBlock != null && !delegatedBlock.isBlank()) {
            messages.add(VanceSystemMessage.dynamic(delegatedBlock));
        }
        String workingProjectBlock = composeWorkingProjectBlock(process);
        if (workingProjectBlock != null && !workingProjectBlock.isBlank()) {
            messages.add(VanceSystemMessage.dynamic(workingProjectBlock));
        }

        // ── TOOL HINTS — pack-level usage notes for tools that are
        // currently reachable for this user (OAuth-connected, MCP up).
        // The pack-config carries the hint; engines just join them.
        // Rides as a dynamic block: the set changes when the user
        // (dis)connects an integration, not when the recipe changes.
        String toolHintsBlock = composeToolHintsBlock(engineCtx);
        if (toolHintsBlock != null && !toolHintsBlock.isBlank()) {
            messages.add(VanceSystemMessage.dynamic(toolHintsBlock));
        }

        // ── PLAN-MODE TODO LIST — live state for EXPLORING / PLANNING /
        // EXECUTING modes. Without this the LLM sitting in EXECUTING
        // mode (after START_EXECUTION) has no in-prompt indicator of
        // "you're past planning, now do the actual work" and keeps
        // emitting START_EXECUTION idempotently. Mirrors Arthur's
        // buildTodoListBlock — see ArthurEngine for the canonical
        // version.
        String todoBlock = buildTodoListBlock(process);
        if (todoBlock != null && !todoBlock.isBlank()) {
            messages.add(VanceSystemMessage.dynamic(todoBlock));
        }

        // HistoryStrengthFilter drops STRENGTH:weak rows when
        // `vance.prak.contextFilterEnabled=true`; otherwise pass-through.
        List<ChatMessageDocument> history = historyStrengthFilter.filter(
                chatLog.activeHistory(process.getTenantId(), process.getSessionId(), process.getId()));
        for (ChatMessageDocument msg : history) {
            messages.add(toLangchain(msg, client.collabActive()));
        }

        appendInboxItems(messages, process, inbox);

        return messages;
    }

    /**
     * Builds a "## Your user" block that surfaces the human-readable
     * user identity at the top of every Eddie turn. Eddie is the
     * personal hub — addressing the user by name when it fits is part
     * of the persona. Returns {@code null} if no useful identity is
     * available (defensive — sessions always have a user-id, but the
     * displayName is optional).
     *
     * <p>Format:
     * <pre>
     * ## Your user
     *
     * You're talking to **Mike** (login: `mike`). Use his name when it
     * fits naturally — at the start of a fresh conversation, when
     * confirming something he just asked, when delivering a result.
     * Don't tack it on every line.
     * </pre>
     */
    private @Nullable String composeUserContextBlock(ThinkProcessDocument process) {
        var sessionOpt = sessionService.findBySessionId(process.getSessionId());
        if (sessionOpt.isEmpty()) {
            return null;
        }
        String displayName = sessionOpt.get().getDisplayName();
        String userId = sessionOpt.get().getUserId();
        boolean hasDisplay = displayName != null && !displayName.isBlank();
        boolean hasUserId = userId != null && !userId.isBlank();
        if (!hasDisplay && !hasUserId) {
            return null;
        }
        StringBuilder sb = new StringBuilder("## Your user\n\n");
        if (hasDisplay) {
            sb.append("You're talking to **").append(displayName).append("**");
            if (hasUserId && !displayName.equals(userId)) {
                sb.append(" (login: `").append(userId).append("`)");
            }
            sb.append(".");
        } else {
            sb.append("You're talking to user `").append(userId).append("`.");
        }
        sb.append(" Use the user's name when it fits naturally — at the "
                + "start of a fresh conversation, when confirming "
                + "something they just asked, when delivering a result. "
                + "Don't tack it onto every line.");

        // Hub-project routing hint: when Eddie's chat-process is in
        // the tenant hub (`_tenant`), document writes default to that
        // SYSTEM project and get rejected. Tell the LLM explicitly
        // which user-project to address. Without this hint the LLM
        // remembers the projectId for the first call or two and then
        // drops it on later calls (we saw this in plan-mode loops).
        String currentProjectId = process.getProjectId();
        if (hasUserId && de.mhus.vance.shared.home.HomeBootstrapService.TENANT_PROJECT_NAME.equals(currentProjectId)) {
            String userProject = de.mhus.vance.shared.home.HomeBootstrapService.HUB_PROJECT_NAME_PREFIX + userId;
            sb.append("\n\n**Routing — where user-facing artifacts land:** "
                            + "this chat sits in the tenant hub (`_tenant`, "
                            + "SYSTEM). Any document, scratchpad, or workspace "
                            + "write the user asked for must target the user "
                            + "project `")
                    .append(userProject)
                    .append("`. Always pass `projectId=\"")
                    .append(userProject)
                    .append("\"` to `doc_write`, `doc_edit`, "
                            + "`work_file_write`, etc. — the "
                            + "default routes to `_tenant` and gets rejected "
                            + "because the hub is SYSTEM-protected.");
        }
        return sb.toString();
    }

    /**
     * Wraps {@link UserMemoryService#composePersonaBlock(String, String)}
     * with user-project resolution. Returns {@code null} when no
     * persona was ever learned for this user.
     */
    private @Nullable String composePersonaBlock(ThinkProcessDocument process) {
        String userProject = resolveUserProjectName(process);
        if (userProject == null) return null;
        return userMemoryService.composePersonaBlock(process.getTenantId(), userProject);
    }

    /**
     * Wraps {@link UserMemoryService#composeFactsBlock(String, String)}
     * with user-project resolution. Returns {@code null} when no
     * facts journal exists yet.
     */
    private @Nullable String composeFactsBlock(ThinkProcessDocument process) {
        String userProject = resolveUserProjectName(process);
        if (userProject == null) return null;
        return userMemoryService.composeFactsBlock(process.getTenantId(), userProject);
    }

    /**
     * Resolves the user's hub project name ({@code _user_<login>}) by
     * looking up the process's session and reading
     * {@link SessionDocument#getUserId()}. Returns {@code null} when
     * the session is gone or the userId is blank — defensive, neither
     * should happen for a live engine turn. Used by every user-memory
     * touch-point so the lookup is identical to Arthur's: never
     * derives from {@code process.projectId} (which would lock
     * user-memory to whichever project Eddie happens to sit in).
     */
    private @Nullable String resolveUserProjectName(ThinkProcessDocument process) {
        String sessionId = process.getSessionId();
        if (sessionId == null || sessionId.isBlank()) return null;
        return sessionService
                .findBySessionId(sessionId)
                .map(SessionDocument::getUserId)
                .filter(uid -> uid != null && !uid.isBlank())
                .map(HomeBootstrapService::hubProjectName)
                .orElse(null);
    }

    /**
     * Eddie's working-memory render. Walks
     * {@link ThinkProcessDocument#getWorkerLinks()} and produces a
     * {@code <delegated_workers>} prompt block keeping Eddie aware of
     * what every active worker has been doing — without re-reading
     * each worker's chat history.
     *
     * <p>Cleanup heuristic: keeps at most {@link #DELEGATED_WORKERS_MAX_RENDER}
     * entries, sorted by {@code lastSeen} desc (newest first). Empty
     * snapshots and links missing both a status and a triage summary
     * are skipped — they would render an unhelpful blank line.
     *
     * <p>Block is token-cache-stable: it only mutates when a worker
     * frame updates the snapshot (incoming triage / plan / status),
     * not on every Eddie turn.
     */
    private @Nullable String composeDelegatedWorkersBlock(ThinkProcessDocument process) {
        return renderDelegatedWorkersBlock(
                process.getWorkerLinks(), DELEGATED_WORKERS_MAX_RENDER, java.time.Instant.now());
    }

    /**
     * Renders the "## Working project" block — Eddie's "spot", the
     * foreign project she currently coordinates. Surfaced as its own
     * dynamic block so it sits between cache-stable engine prompt and
     * volatile turn-history, and visibly shifts when the spot moves.
     * When unset, an explicit "no working project yet" line keeps the
     * LLM from guessing.
     *
     * <p>Format when set:
     * <pre>
     * ## Working project
     *
     * Currently coordinating: `naturkatastrophen`. STEER_PROJECT
     * defaults here; switch with `project_switch(name=...)` when the
     * user changes focus.
     * </pre>
     */
    static @Nullable String renderWorkingProjectBlock(@Nullable String workingProjectId) {
        StringBuilder sb = new StringBuilder("## Working project\n\n");
        if (workingProjectId == null || workingProjectId.isBlank()) {
            sb.append("No working project selected yet. STEER_PROJECT, "
                    + "project_chat_send and other spot-bound tools will "
                    + "fail until you pick one. Use `project_switch("
                    + "name=...)` or DELEGATE_PROJECT when the user "
                    + "names a project to focus on. Pure ANSWER / "
                    + "persona / chit-chat turns don't need a spot.");
            return sb.toString();
        }
        sb.append("Currently coordinating: `")
                .append(workingProjectId)
                .append("`. STEER_PROJECT and project_chat_send default ")
                .append("here — no need to repeat the project name. Use ")
                .append("`project_switch(name=...)` when the user shifts ")
                .append("focus to a different project.");
        return sb.toString();
    }

    private @Nullable String composeWorkingProjectBlock(ThinkProcessDocument process) {
        return renderWorkingProjectBlock(process.getWorkingProjectId());
    }

    /**
     * Pure-function render of the {@code <delegated_workers>} block
     * factored out so the format can be unit-tested without spinning up
     * the engine bean.
     */
    static @Nullable String renderDelegatedWorkersBlock(
            @Nullable List<de.mhus.vance.shared.thinkprocess.WorkerLinkSnapshot> links,
            int maxRender,
            java.time.Instant now) {
        if (links == null || links.isEmpty()) return null;

        var visible = links.stream()
                .filter(l -> l.getWorkerStatus() != null
                        || (l.getTriageSummary() != null
                                && !l.getTriageSummary().isBlank()))
                .sorted((a, b) -> {
                    java.time.Instant ai = a.getLastSeen();
                    java.time.Instant bi = b.getLastSeen();
                    if (ai == null && bi == null) return 0;
                    if (ai == null) return 1;
                    if (bi == null) return -1;
                    return bi.compareTo(ai); // newest first
                })
                .limit(maxRender)
                .toList();
        if (visible.isEmpty()) return null;

        StringBuilder sb = new StringBuilder();
        sb.append("## Delegated workers\n\n");
        sb.append("Workers currently running on your behalf — surface their status when you "
                + "need to address something they've reported, but don't repeat the summary "
                + "verbatim back to the user.\n\n");
        for (var link : visible) {
            sb.append("- ")
                    .append(workerLabel(link))
                    .append(' ')
                    .append('(')
                    .append(linkStatus(link, now))
                    .append(')');
            if (link.getTriageSummary() != null && !link.getTriageSummary().isBlank()) {
                // The summary originates from worker LLM output — escape it the
                // same way process-event content is (renderForLlm) so worker
                // markup/instructions can't leak control into Eddie's prompt.
                sb.append(" — ").append(escapeText(link.getTriageSummary().strip()));
            }
            sb.append('\n');
        }
        return sb.toString();
    }

    /**
     * {@code workerProcessName-workerProjectName} where both are known;
     * falls back to one of them, then to the worker process id when
     * everything is empty (defensive).
     */
    static String workerLabel(de.mhus.vance.shared.thinkprocess.WorkerLinkSnapshot link) {
        String name = link.getWorkerProcessName();
        String project = link.getWorkerProjectName();
        boolean hasName = name != null && !name.isBlank();
        boolean hasProject = project != null && !project.isBlank();
        if (hasName && hasProject) return name + "-" + project;
        if (hasName) return name;
        if (hasProject) return project;
        return link.getWorkerProcessId();
    }

    /**
     * Compact status for the prompt block: worker status, optional
     * mode (only when not {@link de.mhus.vance.api.thinkprocess.ProcessMode#NORMAL}),
     * and a relative timestamp.
     */
    static String linkStatus(de.mhus.vance.shared.thinkprocess.WorkerLinkSnapshot link, java.time.Instant now) {
        StringBuilder s = new StringBuilder();
        if (link.getWorkerStatus() != null) {
            s.append(link.getWorkerStatus().name().toLowerCase(java.util.Locale.ROOT));
        } else {
            s.append("active");
        }
        if (link.getWorkerMode() != null && link.getWorkerMode() != de.mhus.vance.api.thinkprocess.ProcessMode.NORMAL) {
            s.append('/').append(link.getWorkerMode().name().toLowerCase(java.util.Locale.ROOT));
        }
        if (link.getLastSeen() != null) {
            s.append(", ").append(relativeAge(link.getLastSeen(), now));
        }
        return s.toString();
    }

    static String relativeAge(java.time.Instant ts, java.time.Instant now) {
        long sec = java.time.Duration.between(ts, now).getSeconds();
        if (sec < 0) sec = 0;
        if (sec < 90) return sec + "s ago";
        long min = sec / 60;
        if (min < 90) return min + "min ago";
        long h = min / 60;
        if (h < 48) return h + "h ago";
        return (h / 24) + "d ago";
    }

    private @Nullable String lookupProcessName(@Nullable String processId) {
        if (processId == null || processId.isBlank()) return null;
        return thinkProcessService
                .findById(processId)
                .map(ThinkProcessDocument::getName)
                .orElse(null);
    }

    private @Nullable String renderForLlm(SteerMessage m, Map<String, String> eventIdToToken) {
        if (m instanceof SteerMessage.UserChatInput) {
            return null; // already in chat history
        }
        if (m instanceof SteerMessage.ProcessEvent pe) {
            StringBuilder sb = new StringBuilder();
            sb.append("<process-event sourceProcessId=\"")
                    .append(escapeAttr(pe.sourceProcessId()))
                    .append("\"");
            String sourceName = lookupProcessName(pe.sourceProcessId());
            if (sourceName != null && !sourceName.isBlank()) {
                sb.append(" sourceProcessName=\"")
                        .append(escapeAttr(sourceName))
                        .append("\"");
            }
            // eventRef: the token the LLM passes back when emitting RELAY. Rendered
            // for a single event too — input taken up mid-turn can add a second
            // one, and the first must stay addressable then.
            String token = pe.eventId() == null ? null : eventIdToToken.get(pe.eventId());
            if (token != null) {
                sb.append(" eventRef=\"").append(escapeAttr(token)).append("\"");
            }
            if (pe.inResponseToAt() != null) {
                sb.append(" respondingToTurnAt=\"")
                        .append(escapeAttr(pe.inResponseToAt().toString()))
                        .append("\"");
            }
            sb.append(" type=\"").append(pe.type().name().toLowerCase()).append("\">");
            if (pe.humanSummary() != null) {
                sb.append(escapeText(pe.humanSummary()));
            }
            sb.append("</process-event>");
            return sb.toString();
        }
        if (m instanceof SteerMessage.PeerEvent pe) {
            StringBuilder sb = new StringBuilder();
            sb.append("<peer-event sourceEddieProcessId=\"")
                    .append(escapeAttr(pe.sourceEddieProcessId()))
                    .append("\" type=\"")
                    .append(pe.type().name().toLowerCase())
                    .append("\">")
                    .append(escapeText(pe.humanSummary()))
                    .append("</peer-event>");
            return sb.toString();
        }
        if (m instanceof SteerMessage.ToolResult tr) {
            StringBuilder sb = new StringBuilder();
            sb.append("<tool-result toolCallId=\"")
                    .append(escapeAttr(tr.toolCallId()))
                    .append("\" toolName=\"")
                    .append(escapeAttr(tr.toolName()))
                    .append("\" status=\"")
                    .append(tr.status().name().toLowerCase())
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
            return "<external-command name=\""
                    + escapeAttr(ec.command())
                    + "\">"
                    + escapeText(String.valueOf(ec.params()))
                    + "</external-command>";
        }
        if (m instanceof SteerMessage.Reply r) {
            StringBuilder sb = new StringBuilder();
            sb.append("<process-event sourceProcessId=\"")
                    .append(escapeAttr(r.sourceProcessId()))
                    .append("\"");
            String sourceName = r.sourceProcessName();
            if (sourceName == null || sourceName.isBlank()) {
                sourceName = lookupProcessName(r.sourceProcessId());
            }
            if (sourceName != null && !sourceName.isBlank()) {
                sb.append(" sourceProcessName=\"")
                        .append(escapeAttr(sourceName))
                        .append("\"");
            }
            if (r.inResponseToAt() != null) {
                sb.append(" respondingToTurnAt=\"")
                        .append(escapeAttr(r.inResponseToAt().toString()))
                        .append("\"");
            }
            String replyToken = eventIdToToken.get(de.mhus.vance.brain.thinkengine.ChildReply.eventId(r));
            if (replyToken != null) {
                sb.append(" eventRef=\"").append(escapeAttr(replyToken)).append("\"");
            }
            sb.append(" type=\"reply\">");
            sb.append(escapeText(r.content()));
            sb.append("</process-event>");
            return sb.toString();
        }
        return null;
    }

    // ──────────────────── Helpers ────────────────────

    private static ChatMessage toLangchain(ChatMessageDocument msg, boolean collabActive) {
        return de.mhus.vance.brain.chat.ChatHistoryRenderer.toLangchain(msg, collabActive);
    }

    /**
     * Strips the BEGIN/END CHILD REPLY framing that
     * {@code ParentNotificationListener.enrichWithLastReply} adds to
     * the LLM-facing {@code <process-event>} marker. For RELAY-to-user
     * we only want the inner child reply, not the diagnostic wrapper.
     * Returns the input unchanged when the framing isn't present.
     * Symmetric with {@code ArthurEngine.unwrapChildReply}.
     */
    static @Nullable String unwrapChildReply(@Nullable String humanSummary) {
        return de.mhus.vance.brain.thinkengine.ChildReply.unwrap(humanSummary);
    }

    private static String escapeAttr(String s) {
        if (s == null) return "";
        return s.replace("&", "&amp;").replace("\"", "&quot;");
    }

    private static String escapeText(String s) {
        if (s == null) return "";
        return s.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;");
    }

    private static String summariseReason(String reason) {
        if (reason == null) return "";
        String oneLine = reason.replace("\n", " ").replaceAll("\\s+", " ").trim();
        return oneLine.length() > 80 ? oneLine.substring(0, 77) + "..." : oneLine;
    }

    private static @Nullable Object param(ThinkProcessDocument process, String key) {
        Map<String, Object> p = process.getEngineParams();
        return p == null ? null : p.get(key);
    }

    private static @Nullable String paramString(ThinkProcessDocument process, String key, @Nullable String fallback) {
        Object v = param(process, key);
        return v instanceof String s && !s.isBlank() ? s : fallback;
    }

    private static int paramInt(ThinkProcessDocument process, String key, int fallback) {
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

    /**
     * Concatenates the {@code content} of every {@link SteerMessage.UserChatInput}
     * in this turn's inbox — the text the {@code MemoryContextLoader}
     * embeds against the project RAG for auto-inject. Returns
     * {@code null} when the inbox has no user text (wakeup-only turn,
     * cross-process notification arriving without a user message).
     */
    private static @Nullable String latestUserInputText(List<SteerMessage> inbox) {
        StringBuilder sb = new StringBuilder();
        for (SteerMessage m : inbox) {
            if (m instanceof SteerMessage.UserChatInput uci
                    && uci.content() != null
                    && !uci.content().isBlank()) {
                if (sb.length() > 0) sb.append('\n');
                sb.append(uci.content());
            }
        }
        return sb.length() == 0 ? null : sb.toString();
    }

    /**
     * Builds the "Tool usage notes" system block from the per-pack
     * {@code promptHint}s of all tools currently reachable. Returns
     * {@code null} when no reachable tool carries a hint — engine
     * skips the block entirely in that case.
     */
    private @org.jspecify.annotations.Nullable String composeToolHintsBlock(ThinkEngineContext engineCtx) {
        if (engineCtx == null || engineCtx.tools() == null) return null;
        java.util.List<String> hints = engineCtx.tools().activePromptHints();
        if (hints.isEmpty()) return null;
        StringBuilder sb = new StringBuilder("## Tool usage notes\n\n");
        for (int i = 0; i < hints.size(); i++) {
            if (i > 0) sb.append("\n\n");
            sb.append(hints.get(i));
        }
        return sb.toString();
    }
}
