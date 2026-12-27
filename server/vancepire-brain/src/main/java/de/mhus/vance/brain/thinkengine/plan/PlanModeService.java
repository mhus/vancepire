package de.mhus.vance.brain.thinkengine.plan;

import de.mhus.vance.api.chat.ChatRole;
import de.mhus.vance.api.inbox.Criticality;
import de.mhus.vance.api.inbox.MaximegalonType;
import de.mhus.vance.api.thinkprocess.ProcessMode;
import de.mhus.vance.api.thinkprocess.TodoItem;
import de.mhus.vance.api.thinkprocess.TodoStatus;
import de.mhus.vance.brain.arthur.PlanModeEventEmitter;
import de.mhus.vance.brain.memory.RecompactionTags;
import de.mhus.vance.brain.thinkengine.ThinkEngineContext;
import de.mhus.vance.brain.thinkengine.action.EngineAction;
import de.mhus.vance.brain.thinkengine.action.StructuredActionEngine.ActionTurnOutcome;
import de.mhus.vance.shared.chat.ChatMessageDocument;
import de.mhus.vance.shared.chat.ChatMessageService;
import de.mhus.vance.shared.inbox.MaximegalonDocument;
import de.mhus.vance.shared.inbox.MaximegalonService;
import de.mhus.vance.shared.metric.MetricService;
import de.mhus.vance.shared.thinkprocess.ThinkProcessDocument;
import de.mhus.vance.shared.thinkprocess.ThinkProcessService;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.jspecify.annotations.Nullable;
import org.springframework.stereotype.Service;

/**
 * Engine-agnostic dispatcher and handlers for the four Plan-Mode
 * actions (START_PLAN / PROPOSE_PLAN / START_EXECUTION / TODO_UPDATE).
 * Engines that support Plan-Mode call {@link #dispatch} at the start of
 * their action-loop; when the action is Plan-Mode the service returns
 * the {@link ActionTurnOutcome}, otherwise {@code null} and the engine
 * handles it itself.
 *
 * <p>The logic in here was originally inline in {@code ArthurEngine};
 * the extraction (see {@code planning/archive/plan-mode-shared.md}) leaves
 * Arthur identical externally but lets Eddie (and future engines)
 * reuse the handlers without copy-paste.
 *
 * <p>Cross-package dependency: {@link PlanModeEventEmitter} still lives
 * under {@code de.mhus.vance.brain.arthur} for historical reasons but
 * is logically engine-agnostic. A later cleanup may move it into this
 * package.
 *
 * <p>History-tag emission (v2): the handlers push {@code MODE:plan},
 * {@code MODE:execute}, {@code PLAN_STEP_STARTED:<id>} and
 * {@code PLAN_STEP_DONE:<id>} into {@link ThinkEngineContext#historyTagSink()},
 * exactly like the inline Arthur implementation did before. Engines
 * keep their per-turn flush mechanic; no change needed there.
 */
@Service
@RequiredArgsConstructor
@Slf4j
public class PlanModeService {

    /**
     * Minimum count of {@code USER}-role turns before the
     * {@code MODE:plan} marker for the recompaction-offer hook to fire.
     * Below that, the plan WAS the conversation — folding it away would
     * empty the chat. See {@code planning/archive/topic-recompaction.md} §7.
     */
    private static final int MIN_PRE_PLAN_USER_TURNS = 2;

    private final ThinkProcessService thinkProcessService;
    private final PlanModeEventEmitter planModeEventEmitter;
    private final ChatMessageService chatMessageService;
    private final MaximegalonService inboxItemService;
    private final MetricService metricService;

    /**
     * Engine entry point. Returns the outcome when {@code action} is a
     * Plan-Mode action; otherwise {@code null} so the engine can fall
     * through to its own switch.
     */
    public @Nullable ActionTurnOutcome dispatch(
            EngineAction action, ThinkProcessDocument process, ThinkEngineContext ctx) {
        if (action == null || !PlanModeActionSchema.isPlanModeAction(action.type())) {
            return null;
        }
        // Per-action-type counter, scoped by engine (arthur/eddie/...)
        // so dashboards can see plan-mode usage split between hub and
        // worker chats.
        metricService
                .counter("vance.planmode.actions", "type", action.type(), "engine", engineName(process))
                .increment();
        return switch (action.type()) {
            case PlanModeActionSchema.TYPE_START_PLAN -> handleStartPlan(action, process, ctx);
            case PlanModeActionSchema.TYPE_PROPOSE_PLAN -> handleProposePlan(action, process, ctx);
            case PlanModeActionSchema.TYPE_START_EXECUTION -> handleStartExecution(action, process, ctx);
            case PlanModeActionSchema.TYPE_TODO_UPDATE -> handleTodoUpdate(action, process, ctx);
            default -> null; // unreachable thanks to isPlanModeAction filter
        };
    }

    // ──────────────────── Action handlers ────────────────────

    /**
     * {@code START_PLAN} — flip the process into EXPLORING. Read-only
     * tool filter activates via the recipe-driven mode-cascade on the
     * next per-call context build.
     *
     * <p>Recipe property {@code planMode: disabled} blocks this action.
     * {@code planMode: auto} (default) and {@code planMode: required}
     * allow it.
     */
    ActionTurnOutcome handleStartPlan(EngineAction action, ThinkProcessDocument process, ThinkEngineContext ctx) {
        String planMode =
                paramString(process, PlanModeActionSchema.ENGINE_PARAM_PLAN_MODE, PlanModeActionSchema.PLAN_MODE_AUTO);
        if (PlanModeActionSchema.PLAN_MODE_DISABLED.equalsIgnoreCase(planMode)) {
            log.info("{}.START_PLAN id='{}' rejected — planMode=disabled", engineName(process), process.getId());
            return new ActionTurnOutcome(
                    "(plan mode is disabled for this recipe — pick a different "
                            + "action: ANSWER, DELEGATE, ASK_USER, …)",
                    /*awaitingUserInput*/ false);
        }
        ProcessMode prior = process.getMode();
        boolean ok = thinkProcessService.updateMode(process.getId(), ProcessMode.EXPLORING);
        if (!ok) {
            log.warn("{}.START_PLAN id='{}' failed — process not found", engineName(process), process.getId());
            return new ActionTurnOutcome("(internal: failed to enter plan mode)", true);
        }
        process.setMode(ProcessMode.EXPLORING);
        planModeEventEmitter.emitModeChanged(process, prior, ProcessMode.EXPLORING);
        log.info(
                "{}.START_PLAN id='{}' entered EXPLORING — reason='{}'",
                engineName(process),
                process.getId(),
                action.reason());
        return new ActionTurnOutcome(null, /*awaitingUserInput*/ false);
    }

    /**
     * {@code PROPOSE_PLAN} — submit plan + TodoList for user approval.
     * Persists the TodoList atomically, switches mode to PLANNING,
     * emits the plan text as a normal assistant chat message.
     */
    ActionTurnOutcome handleProposePlan(EngineAction action, ThinkProcessDocument process, ThinkEngineContext ctx) {
        String plan = action.stringParam(PlanModeActionSchema.PARAM_PLAN);
        String summary = action.stringParam(PlanModeActionSchema.PARAM_SUMMARY);
        List<TodoItem> todos = parseTodos(action.params().get(PlanModeActionSchema.PARAM_TODOS));
        if (todos.isEmpty()) {
            log.warn(
                    "{}.PROPOSE_PLAN id='{}' missing todos — reason='{}'",
                    engineName(process),
                    process.getId(),
                    action.reason());
            return new ActionTurnOutcome("(internal: PROPOSE_PLAN must include 3–8 todos — re-emit)", false);
        }
        if (plan == null || plan.isBlank()) {
            // The model sent summary + todos but left the prose out. The turn ends after a
            // rejection, so it would never get to re-emit; the user still needs something to
            // approve, and the two fields hold the whole plan.
            plan = renderPlanFromTodos(summary, todos);
            log.info(
                    "{}.PROPOSE_PLAN id='{}' without plan text — rendered from summary and {} todo(s)",
                    engineName(process),
                    process.getId(),
                    todos.size());
        }
        ProcessMode prior = process.getMode();
        thinkProcessService.setTodos(process.getId(), todos);
        thinkProcessService.updateMode(process.getId(), ProcessMode.PLANNING);
        process.setTodos(todos);
        process.setMode(ProcessMode.PLANNING);
        planModeEventEmitter.emitTodosUpdated(process, todos);
        planModeEventEmitter.emitPlanProposed(process, summary, /*planVersion*/ 1);
        if (prior != ProcessMode.PLANNING) {
            planModeEventEmitter.emitModeChanged(process, prior, ProcessMode.PLANNING);
            ctx.historyTagSink().emit(Set.of("MODE:plan"));
        }
        log.info(
                "{}.PROPOSE_PLAN id='{}' summary='{}' todos.size={} reason='{}'",
                engineName(process),
                process.getId(),
                summary,
                todos.size(),
                action.reason());
        return new ActionTurnOutcome(plan, /*awaitingUserInput*/ true);
    }

    /** Plan markdown made of the summary and the todos, for a proposal that came without its own text. */
    static String renderPlanFromTodos(@Nullable String summary, List<TodoItem> todos) {
        StringBuilder out = new StringBuilder();
        if (summary != null && !summary.isBlank()) {
            out.append(summary.strip()).append("\n\n");
        }
        int n = 1;
        for (TodoItem todo : todos) {
            out.append(n++).append(". ").append(todo.getContent()).append('\n');
        }
        return out.toString().stripTrailing();
    }

    /**
     * {@code START_EXECUTION} — user accepted the plan, begin work.
     * Switches mode to EXECUTING. Tool filter relaxes back to the
     * engine's full pool.
     */
    ActionTurnOutcome handleStartExecution(EngineAction action, ThinkProcessDocument process, ThinkEngineContext ctx) {
        String notes = action.stringParam(PlanModeActionSchema.PARAM_NOTES);
        ProcessMode prior = process.getMode();
        thinkProcessService.updateMode(process.getId(), ProcessMode.EXECUTING);
        process.setMode(ProcessMode.EXECUTING);
        planModeEventEmitter.emitModeChanged(process, prior, ProcessMode.EXECUTING);
        ctx.historyTagSink().emit(Set.of("MODE:execute"));
        log.info(
                "{}.START_EXECUTION id='{}' entered EXECUTING — notes='{}' reason='{}'",
                engineName(process),
                process.getId(),
                notes,
                action.reason());
        return new ActionTurnOutcome(null, /*awaitingUserInput*/ false);
    }

    /**
     * {@code TODO_UPDATE} — mark TodoList items as IN_PROGRESS or
     * COMPLETED during execution. No chat message.
     *
     * <p>Auto-promotes {@code PLANNING → EXECUTING} when the LLM
     * skipped {@code START_EXECUTION} and jumped straight to a
     * {@code TODO_UPDATE} after the user accepted the plan. Gemini
     * 2.5 Pro does this occasionally — sees "ok" + the plan in
     * history, starts the work directly, never emits the mode
     * transition. Without the auto-promote the process stays in
     * PLANNING forever (UI keeps the approval-banner up, plan-mode
     * tool filters stay restricted). The promote fires the same
     * {@code MODE_CHANGED} event {@link #handleStartExecution}
     * would — UI clears the banner, plan-mode-aware code paths see
     * EXECUTING.
     */
    ActionTurnOutcome handleTodoUpdate(EngineAction action, ThinkProcessDocument process, ThinkEngineContext ctx) {
        Object updatesRaw = action.params().get(PlanModeActionSchema.PARAM_UPDATES);
        Map<String, TodoStatus> updates = parseTodoUpdates(updatesRaw);
        if (updates.isEmpty()) {
            log.warn(
                    "{}.TODO_UPDATE id='{}' empty — reason='{}'",
                    engineName(process),
                    process.getId(),
                    action.reason());
            return new ActionTurnOutcome(null, /*awaitingUserInput*/ false);
        }
        if (process.getMode() == ProcessMode.PLANNING) {
            ProcessMode prior = process.getMode();
            thinkProcessService.updateMode(process.getId(), ProcessMode.EXECUTING);
            process.setMode(ProcessMode.EXECUTING);
            planModeEventEmitter.emitModeChanged(process, prior, ProcessMode.EXECUTING);
            ctx.historyTagSink().emit(Set.of("MODE:execute"));
            log.info(
                    "{}.TODO_UPDATE id='{}' auto-promoted PLANNING → EXECUTING " + "(LLM skipped START_EXECUTION)",
                    engineName(process),
                    process.getId());
        }
        boolean ok = thinkProcessService.updateTodoStatuses(process.getId(), updates);
        log.info(
                "{}.TODO_UPDATE id='{}' applied={} count={} reason='{}'",
                engineName(process),
                process.getId(),
                ok,
                updates.size(),
                action.reason());
        if (ok) {
            // Reload to read the persisted list, then publish the full set —
            // clients replace verbatim (no diff/patch protocol).
            thinkProcessService.findById(process.getId()).ifPresent(refreshed -> {
                process.setTodos(refreshed.getTodos());
                planModeEventEmitter.emitTodosUpdated(refreshed, refreshed.getTodos());
                maybeOfferRecompaction(refreshed);
            });
            // History markers: one tag per transition the LLM commanded.
            // Tags accumulate in the per-turn sink and flush onto the
            // eventual assistant message (often several action loops later,
            // when an ANSWER action emits a chat message).
            Set<String> tags = new LinkedHashSet<>();
            for (Map.Entry<String, TodoStatus> e : updates.entrySet()) {
                switch (e.getValue()) {
                    case IN_PROGRESS -> tags.add("PLAN_STEP_STARTED:" + e.getKey());
                    case COMPLETED -> tags.add("PLAN_STEP_DONE:" + e.getKey());
                    default -> {
                        /* PENDING / CANCELLED — no marker */
                    }
                }
            }
            if (!tags.isEmpty()) ctx.historyTagSink().emit(tags);
        }
        return new ActionTurnOutcome(null, /*awaitingUserInput*/ false);
    }

    /**
     * Plan-completion hook: when the last {@code TODO_UPDATE} brings
     * every todo into {@code COMPLETED} and there is substantial
     * pre-plan history, posts a {@code RECOMPACTION_OFFER} inbox-item
     * so the user can roll the plan-segment into a memory summary.
     *
     * <p>Pre-plan-context-check counts {@code USER}-role messages with
     * {@code createdAt &lt;} the latest {@code MODE:plan} marker; below
     * {@link #MIN_PRE_PLAN_USER_TURNS} the hook stays quiet. Without a
     * pre-plan thread there is no "topic A" to protect, so the offer
     * would only add noise.
     *
     * <p>Idempotency: posting the same offer twice is cheap (one
     * extra inbox row) but visually redundant. We rely on the user to
     * dismiss duplicates; a stricter dedup (skip if a pending
     * {@code RECOMPACTION_OFFER} for this process already exists)
     * may be added if we see real duplicates in practice.
     *
     * <p>See {@code planning/archive/topic-recompaction.md} §4.
     */
    public void maybeOfferRecompaction(ThinkProcessDocument refreshed) {
        List<TodoItem> todos = refreshed.getTodos();
        if (todos == null || todos.isEmpty()) return;
        boolean allCompleted = todos.stream().allMatch(t -> t.getStatus() == TodoStatus.COMPLETED);
        if (!allCompleted) return;

        Optional<Instant> planStartOpt = chatMessageService.findLatestCreatedAtForTag(
                refreshed.getTenantId(), Set.of(refreshed.getId()), "MODE:plan");
        if (planStartOpt.isEmpty()) return;
        Instant planStart = planStartOpt.get();

        List<ChatMessageDocument> prePlan = chatMessageService.findActiveInRange(
                refreshed.getTenantId(), refreshed.getId(), /*from*/ null, planStart.minusMillis(1));
        long userTurnsBefore =
                prePlan.stream().filter(m -> m.getRole() == ChatRole.USER).count();
        if (userTurnsBefore < MIN_PRE_PLAN_USER_TURNS) {
            log.debug(
                    "PlanMode recompaction hook skipped for process='{}' — "
                            + "only {} pre-plan USER turn(s) (need {})",
                    refreshed.getId(),
                    userTurnsBefore,
                    MIN_PRE_PLAN_USER_TURNS);
            return;
        }

        String topicLabel = "plan-" + refreshed.getId() + "-" + planStart.toEpochMilli();
        Instant now = Instant.now();
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put(RecompactionTags.PAYLOAD_RANGE_START_AT, planStart.toString());
        payload.put(RecompactionTags.PAYLOAD_RANGE_END_AT, now.toString());
        payload.put(RecompactionTags.PAYLOAD_TOPIC_LABEL, topicLabel);
        payload.put(RecompactionTags.PAYLOAD_TODO_COUNT, todos.size());

        MaximegalonDocument offer = MaximegalonDocument.builder()
                .tenantId(refreshed.getTenantId())
                .originatorUserId("plan-mode:" + refreshed.getId())
                .assignedToUserId("") // unassigned — anyone with access can answer
                .originProcessId(refreshed.getId())
                .originSessionId(refreshed.getSessionId())
                .type(MaximegalonType.APPROVAL)
                .criticality(Criticality.NORMAL)
                .tags(new ArrayList<>(List.of(RecompactionTags.TAG_INBOX_OFFER)))
                .title("Plan complete — roll the topic into memory?")
                .body("The plan is done. Should I condense the "
                        + todos.size() + " todo turns into a summary? "
                        + "The thread to the previous topic "
                        + "stays clear — the originals remain available via "
                        + "history_search.")
                .payload(payload)
                .requiresAction(true)
                .build();
        MaximegalonDocument saved = inboxItemService.create(offer);
        log.info(
                "PlanMode recompaction offer posted process='{}' inboxItem='{}' "
                        + "topicLabel='{}' todoCount={} userTurnsBefore={}",
                refreshed.getId(),
                saved.getId(),
                topicLabel,
                todos.size(),
                userTurnsBefore);
    }

    // ──────────────────── Helpers ────────────────────

    /**
     * Parses the {@code todos} param of a {@code PROPOSE_PLAN} action
     * into a list of {@link TodoItem}s. Skips entries with missing
     * {@code id} or {@code content}; the LLM's bad input does not
     * crash the turn.
     */
    @SuppressWarnings("unchecked")
    static List<TodoItem> parseTodos(@Nullable Object raw) {
        if (!(raw instanceof List<?> list)) {
            return List.of();
        }
        List<TodoItem> out = new ArrayList<>();
        for (Object o : list) {
            if (!(o instanceof Map<?, ?> mapRaw)) continue;
            Map<String, Object> m = (Map<String, Object>) mapRaw;
            String id = strOrNull(m.get("id"));
            String content = strOrNull(m.get("content"));
            String activeForm = strOrNull(m.get("activeForm"));
            if (id == null || id.isBlank() || content == null || content.isBlank()) {
                continue;
            }
            out.add(TodoItem.builder()
                    .id(id)
                    .status(TodoStatus.PENDING)
                    .content(content)
                    .activeForm(activeForm)
                    .build());
        }
        return out;
    }

    /**
     * Parses the {@code updates} param of a {@code TODO_UPDATE} action
     * into an id→status map. Unknown statuses are silently dropped
     * (validator handles re-prompting).
     */
    @SuppressWarnings("unchecked")
    static Map<String, TodoStatus> parseTodoUpdates(@Nullable Object raw) {
        Map<String, TodoStatus> out = new LinkedHashMap<>();
        if (!(raw instanceof List<?> list)) return out;
        for (Object o : list) {
            if (!(o instanceof Map<?, ?> mapRaw)) continue;
            Map<String, Object> m = (Map<String, Object>) mapRaw;
            String id = strOrNull(m.get("id"));
            String statusStr = strOrNull(m.get("status"));
            if (id == null || id.isBlank() || statusStr == null) continue;
            try {
                out.put(id, TodoStatus.valueOf(statusStr));
            } catch (IllegalArgumentException ignored) {
                // unknown status — skip, validator catches it via re-prompt
            }
        }
        return out;
    }

    private static @Nullable String strOrNull(@Nullable Object o) {
        return o instanceof String s ? s : null;
    }

    private static @Nullable String paramString(ThinkProcessDocument process, String key, @Nullable String fallback) {
        Map<String, Object> params = process.getEngineParams();
        if (params == null) return fallback;
        Object v = params.get(key);
        return v instanceof String s && !s.isBlank() ? s : fallback;
    }

    /** Log-context helper — returns the engine name or {@code ?} on a
     *  malformed process record so log lines stay readable. */
    private static String engineName(ThinkProcessDocument process) {
        String e = process == null ? null : process.getThinkEngine();
        return e == null || e.isBlank() ? "?" : e;
    }
}
