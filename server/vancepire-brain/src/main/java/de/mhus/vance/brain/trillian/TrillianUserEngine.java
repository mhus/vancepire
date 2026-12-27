package de.mhus.vance.brain.trillian;

import de.mhus.vance.api.chat.ChatRole;
import de.mhus.vance.api.thinkprocess.CloseReason;
import de.mhus.vance.api.thinkprocess.ProcessEventType;
import de.mhus.vance.api.thinkprocess.ThinkProcessStatus;
import de.mhus.vance.brain.ai.AiChat;
import de.mhus.vance.brain.ai.AiChatException;
import de.mhus.vance.brain.ai.EngineChatFactory;
import de.mhus.vance.brain.ai.ModelCatalog;
import de.mhus.vance.brain.ai.ModelInfo;
import de.mhus.vance.brain.ai.StreamedReply;
import de.mhus.vance.brain.events.ChunkBatcher;
import de.mhus.vance.brain.events.StreamingProperties;
import de.mhus.vance.brain.memory.CompactionResult;
import de.mhus.vance.brain.memory.MemoryCompactionService;
import de.mhus.vance.brain.memory.MemoryContextLoader;
import de.mhus.vance.brain.progress.LlmCallTracker;
import de.mhus.vance.brain.prompt.ForeignPromptText;
import de.mhus.vance.brain.prompt.PromptContextBuilder;
import de.mhus.vance.brain.thinkengine.EnginePromptResolver;
import de.mhus.vance.brain.thinkengine.OrchestratorInterrupt;
import de.mhus.vance.brain.thinkengine.SteerMessage;
import de.mhus.vance.brain.thinkengine.SystemPromptComposer;
import de.mhus.vance.brain.thinkengine.ThinkEngine;
import de.mhus.vance.brain.thinkengine.ThinkEngineContext;
import de.mhus.vance.brain.tools.ContextToolsApi;
import de.mhus.vance.brain.tools.ToolErrorPayload;
import de.mhus.vance.brain.trillian.nature.TrillianNature;
import de.mhus.vance.brain.trillian.nature.TrillianNatureRegistry;
import de.mhus.vance.shared.chat.ChatMessageDocument;
import de.mhus.vance.shared.chat.ChatMessageService;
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
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.jspecify.annotations.Nullable;
import org.springframework.stereotype.Component;
import tools.jackson.databind.ObjectMapper;

/**
 * Trillian-User — the agentic user-loop in Nature void.
 *
 * <p>Lives in its own session owned by a {@code _trillian-<nature>-<instance>}
 * service-account. Wakes on {@code task_request} ProcessEvents
 * dispatched from a paired Trillian-Control. Drains the inbox,
 * decides what to do, spawns worker processes via
 * {@code process_create}, observes them, validates, reports back
 * via {@code task_complete} / {@code task_failed} /
 * {@code task_needs_input} — all of which dispatch ProcessEvents
 * back to Control (cross-session via
 * {@link de.mhus.vance.brain.enginemessage.EngineMessageRouter}).
 *
 * <p>Loop shape: <b>endless-but-sleepy</b>. Natural-stop replies
 * (text, no tool calls) transition to IDLE; the worker waits for
 * the next inbox event (a new task or a child-status notification).
 * Empty LLM responses go IDLE too — there is no BLOCKED collapse
 * here, the Trillian-User isn't a chat-host and its quiet turns are
 * fine.
 *
 * <p><b>What Trillian-User cannot do directly</b> (by design — its
 * tool set excludes file/exec/client tools): write files, run
 * shells, touch the foot client's filesystem. All of that goes
 * through spawned workers in dedicated worker processes which carry
 * those tools. The Trillian-User is the orchestrator, not the doer.
 *
 * <p><b>Cross-project capability</b>: declares
 * {@link #allowsCrossProjectSpawn()} {@code = true} so Vance routes
 * worker spawns / ProcessEvents across project boundaries. Nature void
 * doesn't expose a {@code cross_process_create} tool yet — the
 * default {@code process_create} spawns workers in Trillian-User's
 * own project. True cross-project is a Nature-A+ extension.
 *
 * <p>See {@code planning/archive/trillian-engine.md} §2, §6, §9.
 */
@Component
@RequiredArgsConstructor
@Slf4j
public class TrillianUserEngine implements ThinkEngine {

    public static final String NAME = "trillian-user";
    public static final String VERSION = "0.1.0";
    public static final String ROLE_TRILLIAN_USER = "trillian-user";

    /**
     * Engine-default tool set. Deliberately excludes file_*, exec_*,
     * client_*, work_file_*, work_exec_* — Trillian-User must
     * delegate that work to spawned workers.
     */
    private static final Set<String> ENGINE_DEFAULT_TOOLS;

    static {
        java.util.LinkedHashSet<String> base = new java.util.LinkedHashSet<>();
        // Basics
        base.add("current_time");
        base.add("whoami");
        base.add("manual_read");
        base.add("manual_list");
        base.add("tool_list");
        base.add("tool_description");
        base.add("recipe_describe");
        base.add("how_do_i");
        base.add("vance_notify");
        // No thread_* tools here. An inbox life follows from being woken by
        // unread threads, and that is a *Nature's* behaviour — adam has it,
        // void does not. Giving the whole engine the family would hand void
        // an inbox it is never told about. The tools come in through
        // trillian-user-adam.yaml.
        // Project visibility (read-only). Note: doc_*-tools are NOT
        // listed — they hardcode ctx.projectId() and silently ignore a
        // projectId parameter the LLM might pass. Trillian-User must
        // not call them directly; cross-project document work goes
        // through spawned workers via cross_process_create instead.
        base.add("project_list");
        // Looking at another project needs no worker: the read-only foreign_doc_*
        // tools name their project and check READ on it.
        base.add("foreign_doc_list");
        base.add("foreign_doc_read");
        base.add("foreign_doc_search");
        // Worker spawn + observation
        base.add("process_spawn"); // same-project (caller's home)
        base.add("cross_process_create"); // cross-project (NEW, role-gated)
        base.add("process_status");
        // Self-wakeup: the loop can ask to be woken later instead of
        // ending a turn with nothing to do. Note the registry is
        // in-memory — a brain restart discards pending wakeups, so this
        // is for minutes-to-hours polling, not for standing agendas.
        base.add("wakeup_in");
        base.add("wakeup_cancel");
        base.add("process_steer");
        base.add("process_history_text");
        base.add("process_list");
        base.add("process_observe");
        // Trillian-User-specific (gated on ROLE_TRILLIAN_USER)
        base.add("task_complete");
        base.add("task_failed");
        base.add("task_needs_input");
        // Offered only when the recipe says controlReport, see runTurnLeased.
        base.add("control_report");
        base.add("peer_read_chat_memory");
        // Durable appointments in the own hub (A4) — role-gated, so they
        // must be in the base set to be visible at all.
        base.add("schedule_add");
        base.add("schedule_list");
        base.add("schedule_update");
        base.add("schedule_remove");
        // Outgoing sessions under the own identity (A6) — same reason.
        base.add("session_open");
        base.add("session_send");
        base.add("session_read");
        base.add("session_list");
        base.add("session_close");
        ENGINE_DEFAULT_TOOLS = java.util.Collections.unmodifiableSet(base);
    }

    private static final String DEFAULT_PROMPT_PATH = "_vance/prompts/trillian-user-prompt.md";

    /**
     * How long a turn may hold the cluster-wide turn lease before another
     * server may take it over — far above a real turn, so only a holder that
     * died is ever overtaken.
     */
    private static final java.time.Duration TURN_LEASE_TTL = java.time.Duration.ofMinutes(30);

    private static final String ENGINE_FALLBACK_PROMPT = "You are Trillian-User. You receive task_request events from "
            + "your paired Trillian-Control. For each task you spawn a "
            + "worker via process_create, observe it, validate the result, "
            + "and report back with task_complete / task_failed / "
            + "task_needs_input. You do not execute work yourself.";

    /** Cap on tool-loop iterations within one turn. */
    private static final int MAX_TOOL_LOOP_ITERATIONS = 24;

    private final ThinkProcessService thinkProcessService;
    private final de.mhus.vance.brain.context.PromptDateContextResolver promptDateContextResolver;
    private final de.mhus.vance.brain.prompt.ScratchpadPromptContributor scratchpadPromptContributor;
    private final EngineChatFactory engineChatFactory;
    private final LlmCallTracker llmCallTracker;
    private final StreamingProperties streamingProperties;
    private final ObjectMapper objectMapper;
    private final EnginePromptResolver enginePromptResolver;
    private final SystemPromptComposer systemPromptComposer;
    private final TrillianNatureRegistry natureRegistry;
    private final TrillianControlReports controlReports;
    private final TrillianWakeupService wakeupService;
    private final TrillianWakeupClaimService claimService;

    /** Lazy: the emitter sits on the engine-service chain that resolves this engine. */
    private final org.springframework.beans.factory.ObjectProvider<de.mhus.vance.brain.thinkengine.ProcessEventEmitter>
            eventEmitterProvider;

    private final TrillianInternalApi trillianApi;
    private final ModelCatalog modelCatalog;
    private final MemoryContextLoader memoryContextLoader;
    private final MemoryCompactionService memoryCompactionService;

    // ──────────────────── Metadata ────────────────────

    @Override
    public String name() {
        return NAME;
    }

    @Override
    public String title() {
        return "Trillian User (Nature void)";
    }

    @Override
    public String description() {
        return "Agentic user-loop. Receives task_request events, "
                + "spawns workers, observes, validates, reports back "
                + "via task_complete events. Owns its session as the "
                + "_trillian-<nature>-<instance> service-account.";
    }

    @Override
    public String version() {
        return VERSION;
    }

    @Override
    public Set<String> roles() {
        return Set.of(ROLE_TRILLIAN_USER);
    }

    @Override
    public Set<String> allowedTools() {
        return ENGINE_DEFAULT_TOOLS;
    }

    @Override
    public boolean allowsCrossProjectSpawn() {
        // Architecturally prepared: workers in foreign projects can
        // be spawned (when a cross_process_create-style tool ships
        // in Nature-A+). For Nature void we don't expose such a tool yet,
        // but the flag lets routed events flow correctly when we do.
        return true;
    }

    @Override
    public boolean asyncSteer() {
        // Treat Trillian-User like a worker w.r.t. process_steer: a
        // caller (Control) shouldn't block on it. It drains its inbox
        // asynchronously and reports back via events.
        return true;
    }

    @Override
    public boolean producesUserFacingOutput() {
        // Trillian-User terminal events carry orchestrator-level
        // summaries (e.g. "all 3 sub-tasks done") — Control relays
        // them verbatim to the human as the natural-language reply.
        return true;
    }

    // ──────────────────── Lifecycle ────────────────────

    @Override
    public void start(ThinkProcessDocument process, ThinkEngineContext ctx) {
        log.info(
                "TrillianUser.start tenant='{}' session='{}' id='{}'",
                process.getTenantId(),
                process.getSessionId(),
                process.getId());
        thinkProcessService.updateStatus(process.getId(), ThinkProcessStatus.IDLE);
    }

    @Override
    public void resume(ThinkProcessDocument process, ThinkEngineContext ctx) {
        log.debug("TrillianUser.resume id='{}'", process.getId());
        thinkProcessService.updateStatus(process.getId(), ThinkProcessStatus.IDLE);
    }

    @Override
    public void suspend(ThinkProcessDocument process, ThinkEngineContext ctx) {
        log.debug("TrillianUser.suspend id='{}'", process.getId());
        thinkProcessService.updateStatus(process.getId(), ThinkProcessStatus.SUSPENDED);
    }

    @Override
    public void steer(ThinkProcessDocument process, ThinkEngineContext ctx, SteerMessage message) {
        runTurn(process, ctx);
    }

    @Override
    public void stop(ThinkProcessDocument process, ThinkEngineContext ctx) {
        log.info("TrillianUser.stop id='{}'", process.getId());
        thinkProcessService.closeProcess(process.getId(), CloseReason.STOPPED);
    }

    // ──────────────────── Turn loop ────────────────────

    /**
     * Endless-but-sleepy worker loop. Drain pending → render
     * messages → LLM → execute tool batch → loop until the LLM
     * produces a natural-stop reply (text + no tool calls, or
     * empty). Then go IDLE and wait for the next inbox event.
     *
     * <p>Unlike Frankie, there is no {@code _terminate} stop path
     * and no BLOCKED-on-empty quirk. Trillian-User stays alive for
     * its session's whole lifetime; quiet turns are normal.
     */
    @Override
    public void runTurn(ThinkProcessDocument process, ThinkEngineContext ctx) {
        // The hub's server wakes the loop, but a turn can still start
        // elsewhere: the bootstrap starts the loop on the control session's
        // server, and a message routed while the hub is between holders is
        // delivered where it arrives. The lane serialises per server only; the
        // lease makes it one turn at a time cluster-wide. A server that does
        // not get it leaves its inbox to the running turn, which drains it.
        String lease = turnLeaseKey(process);
        String leaseToken = claimService.acquireLease(lease, TURN_LEASE_TTL);
        if (leaseToken == null) {
            log.debug("TrillianUser id='{}' is turning on another server — leaving the inbox to it", process.getId());
            return;
        }
        boolean completed = false;
        try {
            runTurnLeased(process, ctx);
            completed = true;
        } finally {
            claimService.releaseLease(lease, leaseToken);
            // Something may have arrived after the last drain while another
            // server skipped its turn on this lease; nobody else will look.
            // Only after a turn that completed — a failing turn would
            // otherwise reschedule itself forever.
            try {
                if (completed && thinkProcessService.hasPending(process.getId())) {
                    eventEmitterProvider.getObject().scheduleTurn(process.getId());
                }
            } catch (RuntimeException e) {
                log.warn("TrillianUser id='{}' could not re-check its inbox: {}", process.getId(), e.toString());
            }
        }
    }

    private static String turnLeaseKey(ThinkProcessDocument process) {
        return "turn/" + process.getTenantId() + "/" + process.getId();
    }

    private void runTurnLeased(ThinkProcessDocument process, ThinkEngineContext ctx) {
        thinkProcessService.updateStatus(process.getId(), ThinkProcessStatus.RUNNING);
        TrillianNature nature = natureRegistry.resolve(readNature(process));
        ThinkProcessStatus exitStatus = ThinkProcessStatus.IDLE;
        long turnStartMs = System.currentTimeMillis();
        // What this turn received and which tasks it reported itself — the
        // task-worker bookkeeping at the end reads both.
        List<SteerMessage> drained = List.of();
        Set<String> reportedThisTurn = new HashSet<>();
        // This turn sees whatever an owed wake was about (the unread thread
        // is in the inbox it reads); a contribution from now on requests
        // anew, and the yield point keeps that one due.
        wakeupService.clearWakeRequest(process.getId());
        try {
            nature.beforeUserTurn(process, ctx);
            ChatMessageService chatLog = ctx.chatMessageService();
            drained = ctx.drainPending();
            List<SteerMessage> extras = persistUserInputAndCollectExtras(process, chatLog, drained);
            recordReplyAddresses(process, drained);
            // A wake-up or a new task opens a round: one unasked report is allowed again.
            if (drained.stream().anyMatch(m -> isSelfCheck(m) || isTaskRequest(m))) {
                controlReports.newRound(process);
            }

            log.debug(
                    "TrillianUser.runTurn id='{}' drained={} (uci={}, extras={})",
                    process.getId(),
                    drained.size(),
                    drained.size() - extras.size(),
                    extras.size());

            // Anything that is not a self-check means the world moved:
            // back to the shortest cadence. Without this a Trillian that
            // drifted to the two-hour step during a quiet night would
            // stay there through the next busy afternoon.
            if (drained.stream().anyMatch(m -> !isSelfCheck(m))) {
                wakeupService.resetCadence(process.getId());
            }

            EngineChatFactory.EngineChatBundle bundle = engineChatFactory.forProcess(process, ctx, NAME);
            AiChat aiChat = bundle.chat();
            String modelAlias = bundle.primaryConfig().provider() + ":"
                    + bundle.primaryConfig().modelName();

            ContextToolsApi tools = ctx.tools();
            List<ToolSpecification> toolSpecs = offeredTools(tools, process);
            ModelInfo modelInfo = modelCatalog.lookupOrDefault(
                    process.getTenantId(),
                    process.getProjectId(),
                    bundle.primaryConfig().providerInstance(),
                    bundle.primaryConfig().provider(),
                    bundle.primaryConfig().modelName());
            List<ChatMessage> messages = buildPromptMessages(process, chatLog, extras, nature, modelInfo);

            // Turn-start compaction: identical hook to Arthur/Eddie/Ford/Frankie.
            // Without this the Nature void user-loop accumulates chat
            // history unboundedly — the Trillian-User runs autonomously
            // for many turns under its `_trillian-<nature>-<instance>` service-account
            // and would otherwise hit the context-window limit or
            // bill-shock the operator. See planning/archive/memory-compaction.md §7.
            CompactionResult cr =
                    memoryCompactionService.compactIfNeeded(process, bundle.primaryConfig(), messages, modelInfo);
            if (cr.compacted()) {
                log.info(
                        "TrillianUser.runTurn id='{}' compaction (turn-start) ok: {} msgs → {} chars (memory='{}')",
                        process.getId(),
                        cr.messagesCompacted(),
                        cr.summaryChars(),
                        cr.memoryId());
                messages = buildPromptMessages(process, chatLog, extras, nature, modelInfo);
            }

            log.debug(
                    "TrillianUser id='{}' model='{}' tools={} historyMsgs={}",
                    process.getId(),
                    modelAlias,
                    toolSpecs.size(),
                    messages.size());

            // What this turn owes an answer for. Tracked so the iteration
            // cap below can say so instead of dropping the task: the human
            // saw "Queued (taskId=…)" and would otherwise never hear
            // anything again.
            List<String> openTasks = new ArrayList<>(openTaskIds(drained));
            // A turn that holds a task and ends without a single tool call has
            // done nothing for it — live, the model wrote "Worker spawned,
            // awaiting result." without calling process_spawn. One nudge, then
            // the task is reported as not taken up.
            boolean calledAnyTool = false;
            boolean nudged = false;

            for (int iter = 0; iter < MAX_TOOL_LOOP_ITERATIONS; iter++) {
                // Both interrupt channels, same as every other engine: the
                // status flip queues behind this very turn on the lane, so
                // the out-of-band halt flag is the only one that arrives
                // while the loop is still running. `//trillian stop` and the
                // session pause cascade both set it.
                OrchestratorInterrupt.Kind interrupt =
                        OrchestratorInterrupt.probe(thinkProcessService, process.getId());
                if (interrupt == OrchestratorInterrupt.Kind.HALT) {
                    log.info("TrillianUser id='{}' halt requested — exiting turn (PAUSED)", process.getId());
                    thinkProcessService.clearHalt(process.getId());
                    exitStatus = ThinkProcessStatus.PAUSED;
                    return;
                }
                if (interrupt == OrchestratorInterrupt.Kind.STATUS) {
                    log.info(
                            "TrillianUser id='{}' external interrupt (status={}) — exiting",
                            process.getId(),
                            readCurrentStatus(process));
                    exitStatus = null;
                    return;
                }

                ChatRequest.Builder req = ChatRequest.builder().messages(messages);
                if (!toolSpecs.isEmpty()) {
                    req.toolSpecifications(toolSpecs);
                }
                log.trace(
                        "TrillianUser id='{}' iter={} ▶ LLM call (model='{}', messages={}, toolSpecs={})",
                        process.getId(),
                        iter,
                        modelAlias,
                        messages.size(),
                        toolSpecs.size());
                long callStartMs = System.currentTimeMillis();
                StreamedReply streamed = streamOneIteration(aiChat, req.build(), process, modelAlias);
                AiMessage reply = streamed.message();
                if (log.isTraceEnabled()) {
                    int textLen = reply.text() == null ? 0 : reply.text().length();
                    int toolCalls = reply.hasToolExecutionRequests()
                            ? reply.toolExecutionRequests().size()
                            : 0;
                    log.trace(
                            "TrillianUser id='{}' iter={} ◀ LLM reply in {}ms text={}chars toolCalls={}",
                            process.getId(),
                            iter,
                            System.currentTimeMillis() - callStartMs,
                            textLen,
                            toolCalls);
                }

                if (!reply.hasToolExecutionRequests() && !calledAnyTool && !openTasks.isEmpty()) {
                    if (!nudged) {
                        nudged = true;
                        log.info(
                                "TrillianUser id='{}' ended a turn holding {} task(s) without a tool call — nudging",
                                process.getId(),
                                openTasks.size());
                        messages.add(reply);
                        messages.add(UserMessage.from(untakenTaskNudge(openTasks)));
                        continue;
                    }
                    reportUntakenTasks(process, openTasks);
                    openTasks.clear();
                }
                if (!reply.hasToolExecutionRequests()) {
                    String finalText = reply.text() == null ? "" : reply.text();
                    if (!finalText.isBlank()) {
                        persistAssistantReply(process, chatLog, finalText);
                    } else if (streamed.atOutputCap()) {
                        // Headless worker — a quiet turn is normal and there
                        // is no user to message. But an output-cap truncation
                        // is a config problem masquerading as a quiet turn, so
                        // leave a trace that isn't at TRACE level.
                        log.warn(
                                "TrillianUser id='{}' turn produced nothing: hit the "
                                        + "output-token cap (finish=LENGTH, maxOutputTokens={}, "
                                        + "model='{}')",
                                process.getId(),
                                streamed.maxOutputTokens(),
                                modelAlias);
                    }
                    log.info(
                            "TrillianUser id='{}' natural stop ({} chars, {}ms) — IDLE",
                            process.getId(),
                            finalText.length(),
                            System.currentTimeMillis() - turnStartMs);
                    exitStatus = ThinkProcessStatus.IDLE;
                    return;
                }

                messages.add(reply);
                calledAnyTool = true;
                for (ToolExecutionRequest call : reply.toolExecutionRequests()) {
                    if (log.isTraceEnabled()) {
                        log.trace(
                                "TrillianUser id='{}' iter={} ▶ tool '{}' args={}",
                                process.getId(),
                                iter,
                                call.name(),
                                shortenArgs(call.arguments()));
                    }
                    // The loop reported this one itself — whatever the
                    // outcome, Control has heard about it and the iteration
                    // cap must not send a second, contradicting verdict.
                    String reported = reportedTaskId(call);
                    if (reported != null) {
                        openTasks.remove(reported);
                        if (!"task_needs_input".equals(call.name())) {
                            reportedThisTurn.add(reported);
                        }
                    }
                }
                executeToolBatch(reply.toolExecutionRequests(), tools, messages, process.getId());
                // Again after every batch: tool_description may have activated a
                // deferred tool, and the next call must be able to use it.
                tools = ctx.tools();
                toolSpecs = offeredTools(tools, process);
            }
            log.warn(
                    "TrillianUser id='{}' exceeded {} tool-loop iterations — surfacing IDLE "
                            + "({} unreported task(s))",
                    process.getId(),
                    MAX_TOOL_LOOP_ITERATIONS,
                    openTasks.size());
            reportStalledTasks(process, openTasks);
            exitStatus = ThinkProcessStatus.IDLE;
        } catch (RuntimeException ex) {
            log.warn("TrillianUser id='{}' turn aborted: {}", process.getId(), ex.toString());
            exitStatus = ThinkProcessStatus.BLOCKED;
            throw ex;
        } finally {
            settleTaskWorkers(process, drained, reportedThisTurn, Instant.ofEpochMilli(turnStartMs));
            try {
                nature.afterUserTurn(process, ctx);
            } catch (RuntimeException natureEx) {
                log.warn("TrillianUser id='{}' nature.afterUserTurn failed: {}", process.getId(), natureEx.toString());
            }
            if (exitStatus != null) {
                thinkProcessService.updateStatus(process.getId(), exitStatus);
            }
            // Arm the next self-check from the freshest state: the status
            // was just written, and children may have terminated during
            // the turn. A stale copy would arm on what was true a minute
            // ago.
            try {
                thinkProcessService
                        .findById(process.getId())
                        .ifPresent(fresh -> wakeupService.arm(fresh, java.time.ZoneId.systemDefault()));
            } catch (RuntimeException wakeupEx) {
                log.warn("TrillianUser id='{}' could not arm self-check: {}", process.getId(), wakeupEx.toString());
            }
        }
    }

    /**
     * Tools through which the loop reports a task's outcome. A call to
     * one of them means Control has been told, so the iteration cap owes
     * that task nothing.
     */
    private static final Set<String> TASK_CONCLUDING_TOOLS = Set.of("task_complete", "task_failed", "task_needs_input");

    /**
     * Records the return address of every task request this turn drained
     * that carries one: {@code taskId → replyTo} on the loop's own
     * {@code engineParams} ({@link TrillianInternalApi#PARAM_TASK_REPLIES}),
     * so the reporting tool can route the conclusion to the conversation
     * head that asked instead of to the human's Control.
     *
     * <p>At drain time, one atomic entry per task
     * ({@link TrillianInternalApi#recordReplyTo}) — Control writes the
     * attributes of this same process from its own lane. A request without
     * a {@code replyTo} is Control's task and needs no entry: the reporting
     * tool falls back to the peer, which is where Control's results have
     * always gone. Entries are consumed on report and pruned when their
     * head closes; a loop rebuilt with a lost inbox simply loses the
     * addresses with it — their tasks are gone with the same inbox.
     */
    private void recordReplyAddresses(ThinkProcessDocument process, List<SteerMessage> drained) {
        Map<String, String> collected = null;
        for (SteerMessage m : drained) {
            if (!(m instanceof SteerMessage.ProcessEvent pe) || pe.payload() == null) {
                continue;
            }
            if (!TrillianInternalApi.TASK_EVENT_REQUEST.equals(
                    pe.payload().get(TrillianInternalApi.PAYLOAD_KEY_TASK_EVENT))) {
                continue;
            }
            Object taskId = pe.payload().get(TrillianInternalApi.PAYLOAD_KEY_TASK_ID);
            Object replyTo = pe.payload().get(TrillianInternalApi.PAYLOAD_KEY_REPLY_TO);
            if (!(taskId instanceof String id)
                    || id.isBlank()
                    || !(replyTo instanceof String target)
                    || target.isBlank()) {
                continue;
            }
            if (collected == null) {
                collected = new LinkedHashMap<>();
            }
            collected.put(id, target);
        }
        if (collected == null || collected.isEmpty()) {
            return;
        }
        int failed = trillianApi.recordReplyTo(process.getId(), collected);
        if (failed > 0) {
            log.warn("TrillianUser id='{}' could not record {} task reply address(es)", process.getId(), failed);
        }
    }

    /**
     * The task ids this turn was woken for — every {@code task_request}
     * among the drained events.
     *
     * <p>Only this turn's: a request drained two turns ago lives in chat
     * history, not in a field, and guessing which of those are still open
     * would produce false failures for work that finished long ago.
     */
    static List<String> openTaskIds(List<SteerMessage> drained) {
        List<String> ids = new ArrayList<>();
        for (SteerMessage m : drained) {
            if (!(m instanceof SteerMessage.ProcessEvent pe)) {
                continue;
            }
            Map<String, Object> payload = pe.payload();
            if (payload == null) {
                continue;
            }
            if (!TrillianInternalApi.TASK_EVENT_REQUEST.equals(
                    payload.get(TrillianInternalApi.PAYLOAD_KEY_TASK_EVENT))) {
                continue;
            }
            Object id = payload.get(TrillianInternalApi.PAYLOAD_KEY_TASK_ID);
            if (id instanceof String s && !s.isBlank() && !ids.contains(s)) {
                ids.add(s);
            }
        }
        return ids;
    }

    /** The task id a reporting tool call names, or {@code null}. */
    private @Nullable String reportedTaskId(ToolExecutionRequest call) {
        if (!TASK_CONCLUDING_TOOLS.contains(call.name())) {
            return null;
        }
        try {
            Object v = parseArgs(call.arguments()).get("taskId");
            return v instanceof String s && !s.isBlank() ? s : null;
        } catch (RuntimeException e) {
            return null;
        }
    }

    /**
     * Tells Control that a task died with the turn.
     *
     * <p>Falling out of the iteration cap used to be a log line and an
     * IDLE status: the human had seen "Queued (taskId=…)" and never heard
     * anything again, while the self-check could not fill the gap either
     * — its findings are derived from spawned workers, and a task that
     * never got one produces none.
     *
     * <p>Best-effort per task: a dispatch that fails must not cost the
     * remaining ones their report.
     */
    private void reportStalledTasks(ThinkProcessDocument process, List<String> taskIds) {
        if (taskIds.isEmpty()) {
            return;
        }
        ThinkProcessDocument peer = trillianApi.findPeer(process.getId()).orElse(null);
        if (peer == null) {
            log.warn(
                    "TrillianUser id='{}' stalled with {} open task(s) and no Control peer " + "to report to",
                    process.getId(),
                    taskIds.size());
            return;
        }
        String reason = "The user-loop ran out of its " + MAX_TOOL_LOOP_ITERATIONS
                + " tool iterations before reaching a conclusion. Nothing was carried out for "
                + "this task — raise it again if it still matters.";
        for (String taskId : taskIds) {
            try {
                trillianApi.dispatchTaskEvent(
                        process.getId(),
                        peer.getId(),
                        TrillianInternalApi.TASK_EVENT_FAILED,
                        taskId,
                        "Task failed: the user-loop stalled before it concluded",
                        Map.of(TrillianInternalApi.PAYLOAD_KEY_REASON, reason));
            } catch (RuntimeException e) {
                log.warn(
                        "TrillianUser id='{}' could not report stalled task '{}': {}",
                        process.getId(),
                        taskId,
                        e.toString());
            }
        }
    }

    /**
     * The mechanical safety net behind the reporting tools: a task whose
     * worker finished reaches its requester even when the loop forgets
     * {@code task_complete}. Observed live — the loop answered a worker's
     * DONE with "Task … done, awaiting more." and no tool call; the result
     * never left the loop, and a conversation head waited for it forever.
     *
     * <ol>
     *   <li>A task reported this turn drops its worker mapping.</li>
     *   <li>A drained DONE/FAILED of a mapped worker whose task this turn did
     *       not report is reported here — DONE as the result, FAILED as the
     *       reason, with the worker's summary as text — through the same
     *       path as the tools ({@link TrillianInternalApi#concludeTask}).</li>
     *   <li>A turn that received exactly one task and spawned exactly one
     *       worker records {@code worker → task}. Anything else is
     *       ambiguous and stays the model's to report.</li>
     * </ol>
     *
     * <p>Independent of who asked: Control's tasks and a head's tasks take
     * the same path. Best-effort — bookkeeping must not fail the turn.
     */
    private void settleTaskWorkers(
            ThinkProcessDocument process, List<SteerMessage> drained, Set<String> reportedThisTurn, Instant turnStart) {
        try {
            for (String taskId : reportedThisTurn) {
                trillianApi.forgetTaskWorkers(process.getId(), taskId);
            }
            ThinkProcessDocument fresh =
                    thinkProcessService.findById(process.getId()).orElse(process);
            for (SteerMessage m : drained) {
                if (!(m instanceof SteerMessage.ProcessEvent pe)
                        || (pe.type() != ProcessEventType.DONE && pe.type() != ProcessEventType.FAILED)) {
                    continue;
                }
                String taskId =
                        trillianApi.taskOfWorker(fresh, pe.sourceProcessId()).orElse(null);
                if (taskId == null || reportedThisTurn.contains(taskId)) {
                    continue;
                }
                boolean done = pe.type() == ProcessEventType.DONE;
                String text = pe.humanSummary() == null || pe.humanSummary().isBlank()
                        ? (done ? "The worker finished." : "The worker failed.")
                        : pe.humanSummary();
                trillianApi.concludeTask(process.getId(), taskId, done, text);
                log.info(
                        "TrillianUser id='{}' reported task '{}' for its finished worker '{}' — the turn did not",
                        process.getId(),
                        taskId,
                        pe.sourceProcessId());
            }
            List<String> received = openTaskIds(drained);
            if (received.size() == 1 && !reportedThisTurn.contains(received.get(0))) {
                List<ThinkProcessDocument> spawned = thinkProcessService.findByParentProcessId(process.getId()).stream()
                        .filter(c ->
                                c.getCreatedAt() != null && !c.getCreatedAt().isBefore(turnStart))
                        .toList();
                if (spawned.size() == 1) {
                    trillianApi.recordTaskWorker(process.getId(), spawned.get(0).getId(), received.get(0));
                }
            }
        } catch (RuntimeException e) {
            log.warn("TrillianUser id='{}' task-worker bookkeeping failed: {}", process.getId(), e.toString());
        }
    }

    /** The in-turn correction for a turn that holds tasks and called no tool. */
    static String untakenTaskNudge(List<String> taskIds) {
        return "You received task " + String.join(", ", taskIds) + " and ended your turn without a tool call. "
                + "Writing that a worker was spawned does nothing — spawning means calling process_spawn "
                + "(or cross_process_create). Act on the task now with a tool call, or report it with "
                + "task_complete, task_failed or task_needs_input.";
    }

    /**
     * Reports tasks the loop did not take up — no tool call even after the
     * nudge — as failed, so the requester (Control or a conversation head)
     * is not left waiting for a worker that was never started.
     */
    private void reportUntakenTasks(ThinkProcessDocument process, List<String> taskIds) {
        for (String taskId : taskIds) {
            try {
                trillianApi.concludeTask(
                        process.getId(),
                        taskId,
                        false,
                        "The user-loop did not take this task up — it ended its turn without starting a "
                                + "worker or reporting. Raise it again if it still matters.");
                log.warn("TrillianUser id='{}' reported task '{}' as not taken up", process.getId(), taskId);
            } catch (RuntimeException e) {
                log.warn(
                        "TrillianUser id='{}' could not report untaken task '{}': {}",
                        process.getId(),
                        taskId,
                        e.toString());
            }
        }
    }

    /** Whether this message is the heartbeat's self-check, not real input. */
    /** The manifest of the next model call; control_report only where the recipe allows it. */
    private static List<ToolSpecification> offeredTools(ContextToolsApi tools, ThinkProcessDocument process) {
        List<ToolSpecification> specs = tools.primaryAsLc4j();
        if (TrillianControlReports.isEnabled(process)) {
            return specs;
        }
        return specs.stream()
                .filter(spec -> !"control_report".equals(spec.name()))
                .toList();
    }

    private static boolean isTaskRequest(SteerMessage m) {
        return m instanceof SteerMessage.ProcessEvent pe
                && pe.payload() != null
                && TrillianInternalApi.TASK_EVENT_REQUEST.equals(
                        pe.payload().get(TrillianInternalApi.PAYLOAD_KEY_TASK_EVENT));
    }

    private static boolean isSelfCheck(SteerMessage m) {
        return m instanceof SteerMessage.ExternalCommand ec
                && TrillianWakeupService.COMMAND_SELF_CHECK.equals(ec.command());
    }

    /**
     * Reads {@code engineParams.nature} (the Nature pin from the
     * recipe).
     */
    private static String readNature(ThinkProcessDocument process) {
        if (process.getEngineParams() == null) {
            return TrillianSessionBootstrapper.DEFAULT_NATURE;
        }
        Object raw = process.getEngineParams().get(TrillianSessionBootstrapper.PARAM_NATURE);
        if (raw instanceof String s && !s.isBlank()) {
            return s.trim();
        }
        return TrillianSessionBootstrapper.DEFAULT_NATURE;
    }

    // ──────────────────── Inbox + history ────────────────────

    private List<SteerMessage> persistUserInputAndCollectExtras(
            ThinkProcessDocument process, ChatMessageService chatLog, List<SteerMessage> inbox) {
        for (SteerMessage m : inbox) {
            if (m instanceof SteerMessage.UserChatInput uci) {
                if (uci.content() != null && !uci.content().isBlank()) {
                    chatLog.append(ChatMessageDocument.builder()
                            .tenantId(process.getTenantId())
                            .sessionId(process.getSessionId())
                            .thinkProcessId(process.getId())
                            .role(ChatRole.USER)
                            .content(uci.content())
                            .build());
                }
                continue;
            }
            // Persist non-UserChatInput messages (ProcessEvents,
            // Replies, ToolResults, ExternalCommands) in chatLog as
            // USER-role with their rendered XML — otherwise they only
            // live for the current turn's extras list and get lost on
            // the next wake-up. Critical for Trillian-User which has
            // to correlate task_request (turn N) with worker-reply
            // (turn N+1) by taskId.
            String rendered = renderForLlm(m);
            if (rendered != null) {
                chatLog.append(ChatMessageDocument.builder()
                        .tenantId(process.getTenantId())
                        .sessionId(process.getSessionId())
                        .thinkProcessId(process.getId())
                        .role(ChatRole.USER)
                        .content(rendered)
                        .build());
            }
        }
        // Returning empty extras now — everything has been persisted
        // and will reach the LLM via activeHistory in buildPromptMessages.
        return List.of();
    }

    /**
     * Persists the worker's text to Mongo (for peer_read_chat_memory
     * introspection later). No client-side emit — the Trillian-User
     * session is headless and has no foot/web connection to push to.
     */
    private void persistAssistantReply(ThinkProcessDocument process, ChatMessageService chatLog, String finalText) {
        chatLog.append(ChatMessageDocument.builder()
                .tenantId(process.getTenantId())
                .sessionId(process.getSessionId())
                .thinkProcessId(process.getId())
                .role(ChatRole.ASSISTANT)
                .content(finalText)
                .build());
    }

    private List<ChatMessage> buildPromptMessages(
            ThinkProcessDocument process,
            ChatMessageService chatLog,
            List<SteerMessage> inboxExtras,
            TrillianNature nature,
            @Nullable ModelInfo modelInfo) {
        List<ChatMessage> messages = new ArrayList<>();
        // System prompt = engine-default + nature overlay + memory-context
        // (languages, agent-doc, ARCHIVED_CHAT summary, RAG auto-inject).
        // Same shape Arthur/Eddie/Ford/Frankie build via MemoryContextLoader.
        String systemPrompt = composeSystemPrompt(process, nature, modelInfo);
        String memoryBlock = memoryContextLoader.composeBlock(process);
        if (memoryBlock != null && !memoryBlock.isBlank()) {
            systemPrompt = systemPrompt + "\n\n" + memoryBlock;
        }
        messages.add(SystemMessage.from(systemPrompt));
        // Current-date block (recipe-param promptDateGranularity:
        // auto/day/hour). DYNAMIC — date rollover stays behind the
        // cache marker. See PromptDateBlock.
        promptDateContextResolver.appendDynamicMessage(messages, process, modelInfo == null ? null : modelInfo.size());
        // Client environment (os/shell/cwd/sandbox) — tells the LLM which
        // command dialect its client_exec_run calls run on. DYNAMIC, no-op
        // when no CLIENT connection is bound. See PromptEnvironmentBlock.
        promptDateContextResolver.appendClientEnvMessage(messages, process);
        // Scratchpad slot inventory — DYNAMIC, no-op for a process that
        // took no notes. See ScratchpadPromptBlock.
        scratchpadPromptContributor.appendDynamicMessage(messages, process);
        for (ChatMessageDocument msg :
                chatLog.activeHistory(process.getTenantId(), process.getSessionId(), process.getId())) {
            messages.add(toLangchain(msg));
        }
        for (SteerMessage m : inboxExtras) {
            String wrapped = renderForLlm(m);
            if (wrapped != null) {
                messages.add(UserMessage.from(wrapped));
            }
        }
        return messages;
    }

    private String composeSystemPrompt(
            ThinkProcessDocument process, TrillianNature nature, @Nullable ModelInfo modelInfo) {
        String basePath = paramString(process, "promptDocument", DEFAULT_PROMPT_PATH);
        String engineDefault = enginePromptResolver.resolve(process, basePath, ENGINE_FALLBACK_PROMPT);
        String addendum = nature.userPromptAddendum(process);
        if (addendum != null && !addendum.isBlank()) {
            engineDefault = engineDefault + "\n\n" + addendum;
        }
        PromptContextBuilder ctxBuilder =
                PromptContextBuilder.forProcess(process, modelInfo).engine(NAME);
        return systemPromptComposer.compose(process, engineDefault, ctxBuilder);
    }

    private static @Nullable String paramString(ThinkProcessDocument process, String key, @Nullable String fallback) {
        Map<String, Object> params = process.getEngineParams();
        if (params == null) return fallback;
        Object v = params.get(key);
        return v instanceof String s && !s.isBlank() ? s : fallback;
    }

    private static ChatMessage toLangchain(ChatMessageDocument msg) {
        return switch (msg.getRole()) {
            case USER -> UserMessage.from(msg.getContent());
            // Same failed-tool-call replay as every other engine —
            // see ChatHistoryRenderer.renderAssistant.
            case ASSISTANT -> AiMessage.from(de.mhus.vance.brain.chat.ChatHistoryRenderer.renderAssistant(msg));
            // DYNAMIC, not a plain SystemMessage: the mapper hoists every
            // SystemMessage into the system array and puts cache_control on
            // the LAST static one. A compaction marker (MemoryCompactionService
            // writes ChatRole.SYSTEM rows) would otherwise land behind the
            // date / client-env / scratchpad blocks and pull them inside the
            // cached prefix, so each of their changes re-bills the whole
            // system prompt. See specification/prompt-caching.md §5a.
            case SYSTEM -> de.mhus.vance.brain.ai.VanceSystemMessage.dynamic(msg.getContent());
        };
    }

    /**
     * A string value out of a process-event payload, or {@code null} when
     * absent. Payload keys are set by Trillian's own dispatch, so the
     * types are known; anything unexpected is treated as missing rather
     * than rendered as a Java toString.
     */
    private static @Nullable String payloadString(SteerMessage.ProcessEvent pe, String key) {
        Map<String, Object> payload = pe.payload();
        if (payload == null) {
            return null;
        }
        Object v = payload.get(key);
        return v instanceof String s && !s.isBlank() ? s : null;
    }

    // Package-private and static: stateless string building, and the
    // taskId attribute is worth pinning in a test — a missing one is
    // invisible until an agent reports a correlation id it invented.
    static @Nullable String renderForLlm(SteerMessage m) {
        if (m instanceof SteerMessage.UserChatInput) return null;
        if (m instanceof SteerMessage.ProcessEvent pe) {
            StringBuilder sb = new StringBuilder();
            sb.append("<process-event sourceProcessId=\"")
                    .append(escapeAttr(pe.sourceProcessId()))
                    .append("\"");
            // The task id lives in the payload, and the prompt tells the
            // model to correlate on it. Without surfacing it here the
            // only identifier in view is sourceProcessId — which is what
            // the model then reports back, silently breaking correlation.
            String taskId = payloadString(pe, TrillianInternalApi.PAYLOAD_KEY_TASK_ID);
            if (taskId != null) {
                sb.append(" taskId=\"").append(escapeAttr(taskId)).append("\"");
            }
            sb.append(" type=\"")
                    .append(pe.type().name().toLowerCase(Locale.ROOT))
                    .append("\">");
            if (pe.humanSummary() != null) {
                sb.append(escapeText(pe.humanSummary()));
            }
            sb.append("</process-event>");
            return sb.toString();
        }
        if (m instanceof SteerMessage.Reply rep) {
            // Worker natural-stop replies arrive as Reply messages.
            // Surface them clearly so the LLM understands a spawned
            // worker has produced its final answer (even if the
            // worker didn't call trillian_done, this is its result).
            StringBuilder sb = new StringBuilder();
            sb.append("<worker-reply sourceProcessId=\"")
                    .append(escapeAttr(rep.sourceProcessId()))
                    .append("\"");
            if (rep.sourceProcessName() != null) {
                sb.append(" sourceProcessName=\"")
                        .append(escapeAttr(rep.sourceProcessName()))
                        .append("\"");
            }
            sb.append(">");
            if (rep.content() != null) {
                sb.append(escapeText(rep.content()));
            }
            sb.append("</worker-reply>");
            return sb.toString();
        }
        if (m instanceof SteerMessage.ToolResult tr) {
            StringBuilder sb = new StringBuilder();
            sb.append("<tool-result toolCallId=\"")
                    .append(escapeAttr(tr.toolCallId()))
                    .append("\" toolName=\"")
                    .append(escapeAttr(tr.toolName()))
                    .append("\" status=\"")
                    .append(tr.status().name().toLowerCase(Locale.ROOT))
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
            if (TrillianWakeupService.COMMAND_SELF_CHECK.equals(ec.command())) {
                // Named plainly, because the turn it should produce is
                // unlike any other: nobody asked anything. The findings
                // are why it was worth waking at all — the heartbeat does
                // not run a turn without them.
                StringBuilder sb = new StringBuilder("<self-check>\n");
                sb.append("Nobody asked you anything. You woke on your own clock, "
                        + "and these are the things that will not resolve themselves:\n");
                // A finding can carry somebody else's words — an inbox thread's
                // title is written by whoever opened it. The Nature delimits
                // those with «…»; this is the one sentence that says what the
                // delimiters mean, without which quoting marks nothing.
                sb.append(ForeignPromptText.PROVENANCE_NOTE).append('\n');
                Object findings = ec.params() == null ? null : ec.params().get(TrillianWakeupService.PARAM_FINDINGS);
                if (findings instanceof java.util.Collection<?> lines) {
                    for (Object line : lines) {
                        sb.append(escapeText(String.valueOf(line))).append('\n');
                    }
                }
                sb.append("</self-check>");
                return sb.toString();
            }
            if (TrillianSessionReplyListener.COMMAND_SESSION_REPLY.equals(ec.command())) {
                // Something was said in a session this Trillian opened —
                // the A6 flow-back. The payload names the session and
                // quotes one line; the whole conversation is one
                // session_read away.
                Object replySession =
                        ec.params() == null ? null : ec.params().get(TrillianSessionReplyListener.PARAM_SESSION_ID);
                Object preview =
                        ec.params() == null ? null : ec.params().get(TrillianSessionReplyListener.PARAM_PREVIEW);
                Object from = ec.params() == null ? null : ec.params().get(TrillianSessionReplyListener.PARAM_FROM);
                // The line was written by the project's engine or by a human
                // in a shared session — somebody else's words either way, so
                // they are quoted and the provenance is said once.
                return "<session-reply session=\"" + escapeAttr(String.valueOf(replySession)) + "\" from=\""
                        + escapeAttr(from == null ? "engine" : String.valueOf(from)) + "\">"
                        + ForeignPromptText.PROVENANCE_NOTE + " "
                        + escapeText(ForeignPromptText.quoted(preview == null ? null : String.valueOf(preview)))
                        + "</session-reply>";
            }
            return "<external-command command=\""
                    + escapeAttr(ec.command()) + "\">"
                    + escapeText(ec.params() == null ? "" : ec.params().toString())
                    + "</external-command>";
        }
        return null;
    }

    // ──────────────────── LLM call ────────────────────

    private StreamedReply streamOneIteration(
            AiChat aiChat, ChatRequest request, ThinkProcessDocument process, String modelAlias) {
        CompletableFuture<ChatResponse> done = new CompletableFuture<>();
        long startMs = System.currentTimeMillis();

        // Trillian-User session is headless — no client to stream to.
        // We still run the streaming chat for token-by-token tracking
        // but skip the publish entirely.
        ChunkBatcher batcher = new ChunkBatcher(
                streamingProperties.getChunkCharThreshold(), streamingProperties.getChunkFlushMs(), chunk -> {
                    // intentionally no-op: nothing to stream to a
                    // bound connection that doesn't exist
                });

        aiChat.streamingChatModel().chat(request, new StreamingChatResponseHandler() {
            @Override
            public void onPartialResponse(String partial) {
                if (partial == null || partial.isEmpty()) return;
                try {
                    batcher.accept(partial);
                } catch (RuntimeException e) {
                    log.warn("TrillianUser chunk-publish threw: {}", e.toString());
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
            ChatResponse response = done.get();
            llmCallTracker.record(process, request, response, System.currentTimeMillis() - startMs, modelAlias);
            return StreamedReply.of(response, request);
        } catch (ExecutionException e) {
            Throwable cause = e.getCause() != null ? e.getCause() : e;
            throw new AiChatException("TrillianUser streaming failed: " + cause.getMessage(), cause);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new AiChatException("TrillianUser streaming interrupted", e);
        }
    }

    // ──────────────────── Tool dispatch ────────────────────

    private void executeToolBatch(
            List<ToolExecutionRequest> calls, ContextToolsApi tools, List<ChatMessage> messages, String processId) {
        for (ToolExecutionRequest call : calls) {
            String serialized = invokeOne(tools, call, processId);
            messages.add(ToolExecutionResultMessage.from(call, serialized));
        }
    }

    private String invokeOne(ContextToolsApi tools, ToolExecutionRequest call, String processId) {
        Map<String, Object> params;
        try {
            params = parseArgs(call.arguments());
        } catch (RuntimeException e) {
            log.warn("TrillianUser id='{}' tool='{}' bad arguments: {}", processId, call.name(), e.getMessage());
            return errorJson("Invalid tool arguments: " + e.getMessage());
        }
        try {
            Map<String, Object> result = tools.invoke(call.name(), params);
            return objectMapper.writeValueAsString(result);
        } catch (ToolException e) {
            log.info("TrillianUser id='{}' tool='{}' returned error: {}", processId, call.name(), e.getMessage());
            return errorJson(e);
        } catch (RuntimeException e) {
            log.warn("TrillianUser id='{}' tool='{}' unexpected failure: {}", processId, call.name(), e.toString());
            return errorJson("Tool failed: " + e.getMessage());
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

    // ──────────────────── Helpers ────────────────────

    private ThinkProcessStatus readCurrentStatus(ThinkProcessDocument process) {
        return thinkProcessService
                .findById(process.getId())
                .map(ThinkProcessDocument::getStatus)
                .orElse(process.getStatus());
    }

    private static String shortenArgs(@Nullable String raw) {
        if (raw == null) return "";
        String trimmed = raw.replaceAll("\\s+", " ").trim();
        return trimmed.length() <= 200 ? trimmed : trimmed.substring(0, 199) + "…";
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
