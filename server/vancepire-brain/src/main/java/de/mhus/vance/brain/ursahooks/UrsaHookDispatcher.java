package de.mhus.vance.brain.ursahooks;

import de.mhus.vance.api.action.TriggerAction;
import de.mhus.vance.api.action.TriggerKind;
import de.mhus.vance.api.ursahooks.UrsaHookSource;
import de.mhus.vance.api.ws.Profiles;
import de.mhus.vance.brain.action.ActionExecutorRegistry;
import de.mhus.vance.brain.action.ActionOutcome;
import de.mhus.vance.brain.action.ActionResult;
import de.mhus.vance.brain.action.TriggerContext;
import de.mhus.vance.brain.project.ProjectActivityTracker;
import de.mhus.vance.brain.ursa.UrsaQuotaService;
import de.mhus.vance.shared.session.SessionDocument;
import de.mhus.vance.shared.session.SessionService;
import java.time.Duration;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicLong;
import lombok.extern.slf4j.Slf4j;
import org.jspecify.annotations.Nullable;
import org.springframework.beans.factory.DisposableBean;
import org.springframework.stereotype.Component;

/**
 * Subscribes to {@link UrsaHookFireableEvent} and fans every fire-able
 * event out to all matching hooks in the project. Each hook's
 * {@link UrsaHookDef#action()} is dispatched through the central
 * {@link ActionExecutorRegistry} — same pipeline as scheduler ticks
 * and HTTP events. Hooks gain the full {@code TriggerAction}
 * vocabulary (Recipe / Script / Workflow); the dispatcher's job
 * shrinks to "find matching hooks, write event-log rows, run on a
 * bounded thread-pool".
 *
 * <p>The Brain-internal lifecycle payload (event-shape per
 * {@code UrsaHookEventName}) is merged into the action params under the
 * {@code event} key — scripts read it as {@code vance.params.event},
 * recipes / workflows see it under {@code params.event}.
 */
@Component
@Slf4j
public class UrsaHookDispatcher implements DisposableBean {

    private final UrsaHookRegistry registry;
    private final ActionExecutorRegistry actionRegistry;
    private final SessionService sessionService;
    private final de.mhus.vance.shared.megadodo.MegadodoService megadodoService;
    private final ProjectActivityTracker activityTracker;
    private final UrsaHookLimits limits;
    private final UrsaQuotaService quotaService;
    private final ExecutorService runnerPool;
    /**
     * Separate (unbounded, cached) pool for the per-hook timeout ceiling. Kept
     * distinct from runnerPool: a runOne task blocking on Future.get() while the
     * bounded action ran on the SAME fixed pool would exhaust it under concurrent
     * hook load (all 4 threads waiting on a 5th task) — a cached pool grows on
     * demand instead.
     */
    private final ExecutorService timeoutPool;

    public UrsaHookDispatcher(
            UrsaHookRegistry registry,
            ActionExecutorRegistry actionRegistry,
            SessionService sessionService,
            de.mhus.vance.shared.megadodo.MegadodoService megadodoService,
            ProjectActivityTracker activityTracker,
            UrsaHookLimits limits,
            UrsaQuotaService quotaService) {
        this.registry = registry;
        this.actionRegistry = actionRegistry;
        this.sessionService = sessionService;
        this.megadodoService = megadodoService;
        this.activityTracker = activityTracker;
        this.limits = limits;
        this.quotaService = quotaService;
        AtomicLong tid = new AtomicLong();
        ThreadFactory tf = r -> {
            Thread t = new Thread(r, "vance-hook-runner-" + tid.incrementAndGet());
            t.setDaemon(true);
            return t;
        };
        this.runnerPool = Executors.newFixedThreadPool(4, tf);
        this.timeoutPool = Executors.newCachedThreadPool(r -> {
            Thread t = new Thread(r, "vance-hook-timeout-" + tid.incrementAndGet());
            t.setDaemon(true);
            return t;
        });
    }

    /** Entry point — exposed for direct invocation in tests. */
    public void dispatch(UrsaHookFireableEvent event) {
        List<UrsaHookDef> defs = registry.hooksFor(event.tenantId(), event.projectId(), event.event());
        if (defs.isEmpty()) return;
        activityTracker.touch(event.tenantId(), event.projectId());

        for (UrsaHookDef def : defs) {
            if (!def.enabled()) continue;
            if (overQuota(event, def)) {
                reportSkip(
                        event,
                        def,
                        "the project has more active hooks than its quota of "
                                + quotaService.maxActive(event.tenantId(), UrsaQuotaService.Kind.HOOK));
                continue;
            }
            // Before anything is built for the run — no session, no merged params — so a hook that is turned
            // away costs next to nothing. The slot taken here is handed back when the run ends.
            Optional<String> refusal = limits.tryAcquire(event.tenantId(), event.projectId(), def);
            if (refusal.isPresent()) {
                reportSkip(event, def, refusal.get());
                continue;
            }
            try {
                runnerPool.submit(() -> {
                    try {
                        runOne(def, event);
                    } finally {
                        limits.release(event.tenantId(), event.projectId(), def);
                    }
                });
            } catch (RuntimeException ex) {
                limits.release(event.tenantId(), event.projectId(), def);
                throw ex;
            }
        }
    }

    /**
     * Whether {@code def} is one of the project's hooks that do not fit into the tenant's count quota. Only the
     * project's own hooks count and can be over it; hooks inherited from {@code _tenant} always run.
     */
    private boolean overQuota(UrsaHookFireableEvent event, UrsaHookDef def) {
        if (def.source() != UrsaHookSource.PROJECT) return false;
        return quotaService.isOverQuota(
                event.tenantId(),
                event.projectId(),
                UrsaQuotaService.Kind.HOOK,
                def.sourceKey(),
                () -> quotaCandidates(registry.allFor(event.tenantId(), event.projectId())));
    }

    /** The project's own, enabled hooks — what counts toward the quota. */
    public static List<UrsaQuotaService.Candidate> quotaCandidates(List<UrsaHookDef> hooks) {
        return hooks.stream()
                .filter(h -> h.enabled() && h.source() == UrsaHookSource.PROJECT)
                .map(h -> new UrsaQuotaService.Candidate(h.sourceKey(), h.createdAt()))
                .toList();
    }

    /**
     * A skipped run is neither queued nor retried. It is counted, and one notice per hook and hour reaches the
     * activity feed so the owner can see that — and why — the hook did not run.
     */
    private void reportSkip(UrsaHookFireableEvent event, UrsaHookDef def, String reason) {
        log.trace("hook '{}' skipped: {}", def.sourceKey(), reason);
        limits.skipNotice(event.tenantId(), event.projectId(), def, reason).ifPresent(cause -> {
            log.info("hook '{}' skipped: {}", def.sourceKey(), cause);
            megadodoService.hookRunSkipped(
                    event.tenantId(), event.projectId(), def.name(), "hook_" + UUID.randomUUID(), cause);
        });
    }

    private void runOne(UrsaHookDef def, UrsaHookFireableEvent event) {
        String correlationId = "hook_" + UUID.randomUUID();

        megadodoService.hookRunStarted(
                event.tenantId(),
                event.projectId(),
                def.name(),
                correlationId,
                def.event().wireName());

        // Merge the lifecycle-event payload into the action's params
        // under "event". Subscribers read it via vance.params.event in
        // scripts, or as params.event in recipes/workflows.
        TriggerAction action = withEventInParams(def.action(), event.payload());
        String runAs = effectiveRunAs(def);
        // Recipe-actions need a session to spawn the ThinkProcess into.
        // Resolve (or lazily create) a per-hook system session — same
        // pattern Scheduler uses, with the hook source-key as the
        // display name so re-fires reuse the same session. Script and
        // workflow actions don't need a session — Standalone context.
        TriggerContext ctx;
        if (action instanceof TriggerAction.Recipe) {
            String parentSessionId = resolveSystemSession(event, def, runAs);
            ctx = TriggerContext.sessioned(
                    event.tenantId(),
                    event.projectId(),
                    runAs,
                    correlationId,
                    def.sourceKey(),
                    parentSessionId, /*parentProcessId*/
                    null);
        } else {
            ctx = TriggerContext.standalone(
                    event.tenantId(),
                    event.projectId(),
                    runAs,
                    correlationId,
                    def.sourceKey(),
                    /*parentProcessId*/ null);
        }

        Instant start = Instant.now();
        ActionResult result;
        try {
            result = executeBounded(action, ctx, def);
        } catch (RuntimeException ex) {
            log.warn(
                    "hook '{}' raised an unexpected exception during dispatch: {}", def.sourceKey(), ex.toString(), ex);
            result = ActionResult.failure(
                    ActionOutcome.TECHNICAL_ERROR,
                    ex.getMessage() == null ? ex.getClass().getSimpleName() : ex.getMessage(),
                    null);
        }
        Duration duration = Duration.between(start, Instant.now());

        ActionOutcome outcome = result.outcome();
        boolean succeeded = outcome == ActionOutcome.SCHEDULED || outcome == ActionOutcome.SUCCESS;

        megadodoService.hookRunFinished(
                event.tenantId(),
                event.projectId(),
                def.name(),
                correlationId,
                succeeded,
                result.errorMessage() == null ? outcome.name().toLowerCase() : result.errorMessage());

        if (!succeeded) {
            log.info("hook '{}' FAILED outcome={} error={}", def.sourceKey(), outcome, result.errorMessage());
        } else {
            log.debug(
                    "hook '{}' {} durationMs={}{}",
                    def.sourceKey(),
                    outcome,
                    duration.toMillis(),
                    result.spawnedId() == null ? "" : " spawnedId=" + result.spawnedId());
        }
    }

    /**
     * Resolves the per-hook system session, lazily creating it on
     * first fire. Display name uses the hook's source key so the
     * session is uniquely keyed per {@code (event, hookName)} pair
     * within the project. The session is owned by {@code runAs} —
     * its userId field; Inbox-routing and downstream notifications
     * resolve from there.
     */
    private String resolveSystemSession(UrsaHookFireableEvent event, UrsaHookDef def, @Nullable String runAs) {
        String displayName = "_hook_" + def.event().wireName() + "_" + def.name();
        return sessionService
                .findSystemSession(event.tenantId(), event.projectId(), displayName)
                .map(SessionDocument::getSessionId)
                .orElseGet(() -> {
                    SessionDocument created = sessionService.create(
                            event.tenantId(),
                            runAs,
                            event.projectId(),
                            displayName,
                            Profiles.HOOK,
                            /*clientVersion*/ "hook",
                            /*clientName*/ null,
                            /*system*/ true);
                    sessionService.markBootstrapped(created.getSessionId());
                    log.info(
                            "Hook system-session created project='{}' name='{}' sessionId='{}' runAs='{}'",
                            event.projectId(),
                            displayName,
                            created.getSessionId(),
                            runAs);
                    return created.getSessionId();
                });
    }

    /**
     * Impersonation gate for hook execution. An explicit
     * {@code action.runAs()} (a foreign identity) is honored only when
     * the hook's source document is {@code privileged}
     * ($meta.privileged) — a non-privileged hook cannot escalate to
     * another user. Otherwise the hook runs under its creator's own
     * identity ({@code createdByUserId}), which is not impersonation.
     * Mirrors the scheduler/event loaders; see
     * {@code planning/permission-system-concept.md} §4.3a.
     */
    static @Nullable String effectiveRunAs(UrsaHookDef def) {
        if (def.privileged() && def.action().runAs() != null) {
            return def.action().runAs();
        }
        return def.createdByUserId();
    }

    /**
     * Returns a copy of {@code action} with the lifecycle-event payload
     * merged into its params under the {@code event} key. Sealed
     * pattern-match — exhaustive over the three TriggerAction variants.
     */
    @SuppressWarnings("unchecked")
    private static TriggerAction withEventInParams(
            TriggerAction action, @Nullable Map<String, @Nullable Object> eventPayload) {
        Map<String, Object> merged = new LinkedHashMap<>();
        if (action.params() != null) merged.putAll(action.params());
        if (eventPayload != null && !eventPayload.isEmpty()) {
            merged.put("event", new LinkedHashMap<>(eventPayload));
        }
        return switch (action) {
            case TriggerAction.Recipe r ->
                new TriggerAction.Recipe(
                        r.recipe(),
                        r.processName(),
                        r.title(),
                        r.goal(),
                        r.inheritContextLevel(),
                        r.connectionProfile(),
                        r.initialMessage(),
                        merged,
                        r.runAs());
            case TriggerAction.Script s ->
                new TriggerAction.Script(s.source(), s.path(), s.timeoutSeconds(), merged, s.runAs());
            case TriggerAction.Workflow w -> new TriggerAction.Workflow(w.workflow(), merged, w.runAs());
        };
    }

    /**
     * Runs the action, enforcing the hook's optional {@code timeout} ceiling.
     * When a positive timeout is configured the action runs on the cached
     * timeout pool bounded by {@code Future.get(timeout)}; on overrun the future
     * is cancelled (best-effort interrupt) and a TECHNICAL_ERROR is returned, so
     * the parsed/validated ≤30s ceiling is real rather than decorative config
     * (it previously bounded nothing — only the script's own timeoutSeconds
     * applied). No timeout → run inline as before.
     */
    private ActionResult executeBounded(TriggerAction action, TriggerContext ctx, UrsaHookDef def) {
        Duration to = def.timeout();
        if (to == null || to.isZero() || to.isNegative()) {
            return actionRegistry.execute(action, ctx, TriggerKind.HOOK);
        }
        Future<ActionResult> fut = timeoutPool.submit(() -> actionRegistry.execute(action, ctx, TriggerKind.HOOK));
        try {
            return fut.get(to.toMillis(), TimeUnit.MILLISECONDS);
        } catch (TimeoutException te) {
            fut.cancel(true);
            return ActionResult.failure(
                    ActionOutcome.TECHNICAL_ERROR, "hook exceeded its timeout of " + to.toMillis() + "ms", null);
        } catch (ExecutionException ee) {
            Throwable c = ee.getCause() != null ? ee.getCause() : ee;
            return ActionResult.failure(
                    ActionOutcome.TECHNICAL_ERROR,
                    c.getMessage() == null ? c.getClass().getSimpleName() : c.getMessage(),
                    null);
        } catch (InterruptedException ie) {
            Thread.currentThread().interrupt();
            fut.cancel(true);
            return ActionResult.failure(ActionOutcome.TECHNICAL_ERROR, "hook interrupted", null);
        }
    }

    @Override
    public void destroy() {
        runnerPool.shutdownNow();
        timeoutPool.shutdownNow();
    }
}
