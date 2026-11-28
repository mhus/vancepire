package de.mhus.vance.brain.ursascheduler;

import de.mhus.vance.api.action.TriggerAction;
import de.mhus.vance.api.action.TriggerKind;
import de.mhus.vance.api.inbox.Criticality;
import de.mhus.vance.api.inbox.MaximegalonType;
import de.mhus.vance.api.ursascheduler.OverlapPolicy;
import de.mhus.vance.api.ursascheduler.SchedulerGranularity;
import de.mhus.vance.api.ursascheduler.SchedulerSource;
import de.mhus.vance.brain.action.ActionExecutorRegistry;
import de.mhus.vance.brain.action.ActionOutcome;
import de.mhus.vance.brain.action.ActionResult;
import de.mhus.vance.brain.action.TriggerContext;
import de.mhus.vance.brain.enginemessage.EngineMessageRouter;
import de.mhus.vance.brain.project.ProjectActivityTracker;
import de.mhus.vance.brain.recipe.RecipeResolver;
import de.mhus.vance.brain.scheduling.LaneScheduler;
import de.mhus.vance.brain.thinkengine.ThinkEngineService;
import de.mhus.vance.brain.ursa.UrsaQuotaService;
import de.mhus.vance.brain.ursa.UrsaSkipNotices;
import de.mhus.vance.shared.document.DocumentService;
import de.mhus.vance.shared.inbox.MaximegalonDocument;
import de.mhus.vance.shared.inbox.MaximegalonService;
import de.mhus.vance.shared.session.SessionDocument;
import de.mhus.vance.shared.thinkprocess.ThinkProcessDocument;
import de.mhus.vance.shared.thinkprocess.ThinkProcessService;
import de.mhus.vance.shared.ursascheduler.CronGranularityPolicy;
import de.mhus.vance.shared.ursascheduler.ResolvedUrsaScheduler;
import de.mhus.vance.shared.ursascheduler.SchedulerWakeupDocument;
import de.mhus.vance.shared.ursascheduler.SchedulerWakeupService;
import de.mhus.vance.shared.ursascheduler.UrsaOneShotFireService;
import de.mhus.vance.shared.ursascheduler.UrsaSchedulerLoader;
import jakarta.annotation.PostConstruct;
import java.time.Instant;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledFuture;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.jspecify.annotations.Nullable;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.TaskScheduler;
import org.springframework.scheduling.support.CronExpression;
import org.springframework.scheduling.support.CronTrigger;
import org.springframework.stereotype.Service;

/**
 * Runtime owner of the scheduler subsystem — see
 * {@code specification/public/scheduler.md}.
 *
 * <p>Holds the in-memory map of registered cron triggers per active
 * project, fires the executor on every tick, and re-fires the pending
 * tick (overlap-{@code QUEUE}) when a previous run terminates.
 *
 * <p>This service is the single mutation point for the cron registry:
 * the project-lifecycle listener calls {@link #bootstrapProject} /
 * {@link #unloadProject} on activation/suspend; the REST and tool
 * layers call {@link #refresh} / {@link #refreshOne} after the user
 * edits a scheduler document; the process-termination listener calls
 * {@link #onProcessTerminated} for queue-policy re-fire.
 *
 * <p>Concurrency model: per-registration lock guarding the overlap
 * decision; the cron-trigger thread only stamps the tick and queues the run
 * on the {@link UrsaFireExecutor} — the run itself (overlap decision, spawn,
 * and for single-shot engines the whole LLM call inside {@code start()})
 * never occupies a {@code TaskScheduler} thread.
 */
@Service
@RequiredArgsConstructor
@Slf4j
public class UrsaSchedulerService {

    private final UrsaSchedulerLoader loader;
    private final UrsaQuotaService quotaService;
    /** Throttles the feed notice for ticks the count quota turned away — one per scheduler and hour. */
    private final UrsaSkipNotices quotaNotices = new UrsaSkipNotices();

    private final TaskScheduler taskScheduler;
    /** Runs execute here, never on the ticking thread — see {@link UrsaFireExecutor}. */
    private final UrsaFireExecutor fireExecutor;

    private final SystemSessionResolver systemSessionResolver;
    private final RecipeResolver recipeResolver;
    private final ThinkProcessService thinkProcessService;
    private final LaneScheduler laneScheduler;
    private final DocumentService documentService;
    private final ActionExecutorRegistry actionExecutorRegistry;
    /**
     * Lazy so the bean graph doesn't loop: {@code ThinkEngineService} →
     * tool registry → us. Mirror the trick used in {@code ProcessCreateTool}.
     */
    private final ObjectProvider<ThinkEngineService> thinkEngineServiceProvider;

    private final ObjectProvider<EngineMessageRouter> messageRouterProvider;
    /** Lazy-resolved — only used when a scheduler entry sets {@code workflow:}. May be absent when Magrathea is disabled. */
    private final ObjectProvider<de.mhus.vance.brain.magrathea.MagratheaWorkflowService> workflowServiceProvider;

    private final de.mhus.vance.shared.metric.MetricService metricService;
    /** LLM-facing materialised log of every run — see {@link SchedulerLogService}. */
    private final SchedulerLogService schedulerLogService;

    private final UrsaFireClaimService fireClaimService;
    /** Durable "already fired" state for {@code at:} schedulers. */
    private final UrsaOneShotFireService oneShotFireService;
    /** The "next fire" index, advanced after every tick — see {@link SchedulerWakeupService}. */
    private final SchedulerWakeupService wakeupService;
    /** A run is activity: the idle unload counts from its end. */
    private final ProjectActivityTracker activityTracker;
    /** Coarse activity feed for the project owner — see MegadodoService. */
    private final de.mhus.vance.shared.megadodo.MegadodoService megadodoService;

    private final de.mhus.vance.shared.project.ProjectService projectService;
    /** For auto-disable notifications — see {@link #autoDisableScheduler}. */
    private final MaximegalonService inboxItemService;

    /**
     * Finest cadence cron schedulers keep, see {@link SchedulerGranularity}.
     * Default {@code minutes}: the seconds field is clamped to {@code 0}.
     * {@code hours} additionally replaces the minute with a stable
     * per-scheduler offset (cloud: load protection); {@code seconds} keeps
     * the cron as written. Operators set {@code vance.scheduler.granularity}.
     *
     * <p>Field injection (not constructor) so the Lombok-generated
     * required-args constructor stays untouched; read on every cron
     * registration, which always runs after Spring's field injection.
     */
    @Value("${vance.scheduler.granularity:minutes}")
    private String granularityRaw;

    /**
     * Whether the wakeup is on: a project may then have been asleep through a
     * tick, so registration looks at the index for a missed one
     * ({@link #catchUpMissed}). Without it a scheduler lives exactly as long as
     * its project's server, and a tick lost to a server restart is simply lost.
     */
    @Value("${vance.project.wakeup.enabled:false}")
    private boolean wakeupEnabled;

    /** How far back a missed tick is still run, once. Older ones are only recorded. */
    @Value("${vance.scheduler.catch-up-window:PT5M}")
    private java.time.Duration catchUpWindow = java.time.Duration.ofMinutes(5);

    /** A typo in the property stops the start instead of failing every single registration later. */
    @PostConstruct
    void validateGranularity() {
        granularity();
    }

    /** Counter for scheduler fires. Tags: {@code scheduler}, {@code outcome}. */
    private static final String METRIC_FIRES = "vance.ursascheduler.fires";

    /** Timer for successful spawn latency. Tag: {@code scheduler}. */
    private static final String METRIC_SPAWN_DURATION = "vance.ursascheduler.spawn.duration";

    /** Concurrent registry, keyed by {@code tenant|project|name}. */
    private final Map<String, Registration> registry = new ConcurrentHashMap<>();

    // ───────────────────────── Public lifecycle API ─────────────────────────

    /**
     * Register every scheduler visible to the project. Called from the
     * project-lifecycle listener after engines have started. Idempotent
     * — if the project is already registered, the in-memory state is
     * replaced atomically (per-scheduler cancel + re-register).
     *
     * @return number of schedulers successfully registered (excludes
     *         entries skipped due to parse / cron-validation failure)
     */
    public int bootstrapProject(String tenantId, String projectId) {
        unloadProject(tenantId, projectId);
        if (projectService.isEphemeral(tenantId, projectId)) {
            log.debug("Scheduler bootstrap skipped for EPHEMERAL project '{}/{}'", tenantId, projectId);
            return 0;
        }
        List<ResolvedUrsaScheduler> entries = loader.listAll(tenantId, projectId);
        int ok = 0;
        for (ResolvedUrsaScheduler entry : entries) {
            if (registerOne(tenantId, projectId, entry)) {
                ok++;
            }
        }
        log.info(
                "Scheduler bootstrap project='{}/{}' registered {}/{} entries",
                tenantId,
                projectId,
                ok,
                entries.size());
        return ok;
    }

    /**
     * Cancel every registered scheduler of {@code (tenant, project)}.
     * Running processes are not touched — they keep going inside their
     * system session, and their terminal events still log normally.
     */
    public void unloadProject(String tenantId, String projectId) {
        String prefix = registryKey(tenantId, projectId, "");
        int cancelled = 0;
        for (Map.Entry<String, Registration> e : new HashMap<>(registry).entrySet()) {
            if (!e.getKey().startsWith(prefix)) continue;
            cancelRegistration(e.getValue(), "project-unload");
            registry.remove(e.getKey());
            cancelled++;
        }
        if (cancelled > 0) {
            log.info("Scheduler unload project='{}/{}' cancelled {} entries", tenantId, projectId, cancelled);
        }
    }

    /** Full project refresh — re-runs {@link #bootstrapProject}. */
    public int refresh(String tenantId, String projectId) {
        return bootstrapProject(tenantId, projectId);
    }

    /**
     * Refresh exactly one scheduler. Cancels the prior registration (if
     * any) and re-registers from the current document. If the document
     * has been deleted, the entry is simply removed.
     *
     * @return {@code true} on a live re-registration; {@code false} when
     *         the doc is gone or the new config failed to register
     */
    public boolean refreshOne(String tenantId, String projectId, String name) {
        String key = registryKey(tenantId, projectId, name);
        Registration prior = registry.remove(key);
        if (prior != null) cancelRegistration(prior, "refresh");
        if (projectService.isEphemeral(tenantId, projectId)) {
            return false;
        }
        Optional<ResolvedUrsaScheduler> reloaded;
        try {
            reloaded = loader.load(tenantId, projectId, name);
        } catch (UrsaSchedulerLoader.SchedulerParseException ex) {
            log.warn("Scheduler refreshOne parse failed '{}/{}/{}': {}", tenantId, projectId, name, ex.getMessage());
            return false;
        }
        if (reloaded.isEmpty()) {
            log.info("Scheduler refreshOne — '{}/{}/{}' is gone after refresh", tenantId, projectId, name);
            return false;
        }
        return registerOne(tenantId, projectId, reloaded.get());
    }

    // ───────────────────────── Termination hook ─────────────────────────

    /**
     * Notify the service that a scheduler-spawned process terminated.
     * Used to re-fire pending ticks under overlap-{@code QUEUE}; for the
     * other policies it's a no-op.
     */
    public void onProcessTerminated(String tenantId, String projectId, String processId) {
        for (Registration reg : registry.values()) {
            if (!tenantId.equals(reg.tenantId) || !projectId.equals(reg.projectId)) continue;
            synchronized (reg.lock) {
                if (processId.equals(reg.currentProcessId)) {
                    reg.currentProcessId = null;
                    if (reg.pendingQueued) {
                        reg.pendingQueued = false;
                        log.info(
                                "Scheduler queued re-fire '{}' after process '{}' terminated",
                                reg.config.name(),
                                processId);
                        // Fire DIRECTLY (bypass the per-second cross-process claim) —
                        // a QUEUE re-fire is a in-memory decision, not a cron
                        // tick. Routing it through safeFire()'s claim meant that
                        // if the prior run terminated in the same wall-clock
                        // second as the tick that queued it, the re-fire's slot
                        // was already claimed → DuplicateKey → the queued run was
                        // silently lost. Same rationale as fireNow.
                        Registration fReg = reg;
                        String correlationId = "run_" + UUID.randomUUID();
                        Instant firedAt = Instant.now();
                        submitRun(fReg, "queued re-fire", () -> {
                            try {
                                fire(fReg, "queued", correlationId, firedAt);
                            } catch (RuntimeException ex) {
                                log.error(
                                        "Scheduler '{}/{}/{}' queued re-fire failed: {}",
                                        fReg.tenantId,
                                        fReg.projectId,
                                        fReg.config.name(),
                                        ex.toString(),
                                        ex);
                            }
                        });
                    }
                }
            }
        }
    }

    // ───────────────────────── Read-side helpers ─────────────────────────

    /**
     * Whether the cascade currently has a live registration under
     * {@code (tenantId, projectId, name)}. Cheap O(1) lookup against the
     * in-memory registry — used by the {@code scheduler_set} tool to
     * derive its {@code registered} response field without re-running a
     * full {@link #refreshOne} (the {@code DocumentChangedEvent} →
     * {@link UrsaSchedulerDocumentListener} chain has already done that).
     */
    public boolean isRegistered(String tenantId, String projectId, String name) {
        return registry.containsKey(registryKey(tenantId, projectId, name));
    }

    /**
     * Snapshot of every scheduler currently registered for the project,
     * regardless of source. Used by the REST list endpoint and the
     * {@code scheduler_list} agent tool.
     */
    public List<ResolvedUrsaScheduler> listRegistered(String tenantId, String projectId) {
        List<ResolvedUrsaScheduler> out = new ArrayList<>();
        for (Map.Entry<String, Registration> e : registry.entrySet()) {
            if (!e.getKey().startsWith(registryKey(tenantId, projectId, ""))) continue;
            out.add(e.getValue().config);
        }
        return out;
    }

    /**
     * Next-fire timestamp — for {@code cron:} schedulers computed live
     * from the expression, for {@code at:} one-shots the {@code at}
     * value itself (or {@code null} once consumed).
     */
    public @Nullable Instant nextFireFor(String tenantId, String projectId, String name) {
        Registration reg = registry.get(registryKey(tenantId, projectId, name));
        if (reg == null) return null;
        ResolvedUrsaScheduler cfg = reg.config;
        if (cfg.isOneShot()) {
            if (!cfg.enabled()) return null;
            Instant at = cfg.at();
            if (at == null) return null;
            // Once the fire marker is set, the one-shot is considered
            // consumed regardless of what the YAML still says.
            boolean fired = oneShotFireService.hasFired(reg.tenantId, reg.projectId, cfg.name(), at);
            return fired ? null : at;
        }
        String cron = cfg.cron();
        if (cron == null) return null;
        try {
            CronExpression expr = CronExpression.parse(effectiveCron(tenantId, projectId, name, cron));
            java.time.ZonedDateTime next = expr.next(java.time.ZonedDateTime.now(reg.zoneId));
            return next == null ? null : next.toInstant();
        } catch (RuntimeException ex) {
            return null;
        }
    }

    // ───────────────────────── Registration internals ─────────────────────────

    private boolean registerOne(String tenantId, String projectId, ResolvedUrsaScheduler config) {
        if (!config.enabled()) {
            log.info("Scheduler '{}/{}/{}' is disabled — registration skipped", tenantId, projectId, config.name());
            // Still keep an entry so refresh detects the row exists,
            // but with future=null so no ticks fire.
            registry.put(
                    registryKey(tenantId, projectId, config.name()),
                    new Registration(tenantId, projectId, config, ZoneId.of("UTC"), null));
            return false;
        }
        ZoneId zone;
        try {
            zone = resolveZone(config.timezone());
        } catch (RuntimeException ex) {
            log.warn(
                    "Scheduler '{}/{}/{}' has invalid timezone '{}': {} — registration skipped",
                    tenantId,
                    projectId,
                    config.name(),
                    config.timezone(),
                    ex.getMessage());
            return false;
        }
        if (config.effectiveRunAs() == null) {
            log.warn(
                    "Scheduler '{}/{}/{}' has no runAs (no `runAs:` field and document has no createdBy) — registration skipped",
                    tenantId,
                    projectId,
                    config.name());
            return false;
        }
        if (config.isOneShot()) {
            return registerOneShot(tenantId, projectId, config, zone);
        }
        return registerCron(tenantId, projectId, config, zone);
    }

    private boolean registerCron(String tenantId, String projectId, ResolvedUrsaScheduler config, ZoneId zone) {
        String cron = config.cron();
        if (cron == null || !CronExpression.isValidExpression(cron)) {
            log.warn(
                    "Scheduler '{}/{}/{}' has invalid cron '{}' — registration skipped",
                    tenantId,
                    projectId,
                    config.name(),
                    cron);
            return false;
        }
        String effectiveCron = effectiveCron(tenantId, projectId, config.name(), cron);
        if (!effectiveCron.equals(cron)) {
            log.info(
                    "Scheduler '{}/{}/{}' normalised to granularity {} — cron '{}' → '{}' "
                            + "(vance.scheduler.granularity)",
                    tenantId,
                    projectId,
                    config.name(),
                    granularity(),
                    cron,
                    effectiveCron);
        }
        Registration reg = new Registration(tenantId, projectId, config, zone, null);
        CronTrigger trigger = new CronTrigger(effectiveCron, java.util.TimeZone.getTimeZone(zone));
        ScheduledFuture<?> future = taskScheduler.schedule(() -> dispatchTick(reg), trigger);
        reg.future = future;
        registry.put(registryKey(tenantId, projectId, config.name()), reg);
        log.info(
                "Scheduler '{}/{}/{}' registered cron='{}' tz={} runAs='{}'",
                tenantId,
                projectId,
                config.name(),
                effectiveCron,
                zone,
                config.effectiveRunAs());
        if (wakeupEnabled) {
            catchUpMissed(reg);
        }
        return true;
    }

    /** What registration does about a tick that fell while nobody held the project. */
    enum CatchUp {
        /** Nothing was due. */
        NONE,
        /** Due within the window: run it once. */
        FIRE,
        /** Due, but too long ago to still be useful: record it. */
        MISSED
    }

    /**
     * Pure decision for {@link #catchUpMissed}: the index row holds the time the
     * scheduler was next due when it was last written, so a value in the past
     * is a tick nobody ran.
     */
    static CatchUp decideCatchUp(@Nullable Instant expected, Instant now, java.time.Duration window) {
        if (expected == null || expected.isAfter(now)) return CatchUp.NONE;
        return java.time.Duration.between(expected, now).compareTo(window) <= 0 ? CatchUp.FIRE : CatchUp.MISSED;
    }

    /**
     * Runs a missed tick once, or records that it was missed, then moves the
     * index past it. The run goes through the ordinary fire claim with the
     * missed time as its slot, so a tick that did run on a server that died before
     * updating the index is not run twice.
     */
    private void catchUpMissed(Registration reg) {
        try {
            if (reg.config.source() != SchedulerSource.PROJECT) return;
            SchedulerWakeupDocument row = wakeupService.find(reg.tenantId, reg.projectId, reg.config.name());
            Instant expected = row == null ? null : row.getNextFireAt();
            Instant now = Instant.now();
            switch (decideCatchUp(expected, now, catchUpWindow)) {
                case FIRE -> {
                    log.info(
                            "Scheduler '{}/{}/{}' missed its tick at {} — running it once",
                            reg.tenantId,
                            reg.projectId,
                            reg.config.name(),
                            expected);
                    Instant slot = expected;
                    // The run moves the index itself when it is done (safeFire). A run the queue
                    // refused leaves the row overdue, so the next check tries again.
                    submitRun(reg, "catch-up", () -> safeFire(reg, slot, "catch-up"));
                    return;
                }
                case MISSED -> recordMissed(reg, expected);
                case NONE -> {
                    return;
                }
            }
            advanceWakeup(reg);
        } catch (RuntimeException ex) {
            log.warn(
                    "Scheduler '{}/{}/{}': catch-up check failed: {}",
                    reg.tenantId,
                    reg.projectId,
                    reg.config.name(),
                    ex.toString());
        }
    }

    private void recordMissed(Registration reg, @Nullable Instant expected) {
        log.warn(
                "Scheduler '{}/{}/{}' missed its tick at {} — too long ago to catch up (window {})",
                reg.tenantId,
                reg.projectId,
                reg.config.name(),
                expected,
                catchUpWindow);
        countFire(reg.config.name(), "missed");
        String runAs = reg.config.effectiveRunAs();
        if (expected == null || runAs == null) return;
        String correlationId = "run_" + UUID.randomUUID();
        schedulerLogService.onTriggered(
                reg.tenantId, reg.projectId, reg.config.name(), correlationId, "missed", runAs, expected);
        schedulerLogService.onSkipped(
                correlationId,
                "missed: the project was not running at " + expected + " and the tick is older than " + catchUpWindow);
    }

    /** The granularity this brain lets cron schedulers keep. */
    public SchedulerGranularity granularity() {
        return CronGranularityPolicy.parse(granularityRaw);
    }

    /**
     * The cron the trigger really runs: {@code cron} as written, normalised to
     * {@link #granularity()}. The YAML keeps the original.
     */
    String effectiveCron(String tenantId, String projectId, String name, String cron) {
        return CronGranularityPolicy.apply(
                cron, granularity(), CronGranularityPolicy.spreadKey(tenantId, projectId, name));
    }

    /**
     * One-shot ({@code at:}) registration. The fire marker held by
     * {@link UrsaOneShotFireService} is the source of truth for "already
     * fired" — a brain that crashes between fire and doc-disable still
     * won't re-fire on restart. Past-due at-values fire immediately
     * (catch-up); future ones go through Spring's
     * {@code schedule(Runnable, Instant)} which is automatically a
     * one-shot. See {@code specification/public/scheduler.md} §10a.
     */
    private boolean registerOneShot(String tenantId, String projectId, ResolvedUrsaScheduler config, ZoneId zone) {
        Instant at = config.at();
        if (at == null) {
            log.warn(
                    "Scheduler '{}/{}/{}' missing 'at' on one-shot — registration skipped",
                    tenantId,
                    projectId,
                    config.name());
            return false;
        }
        boolean alreadyFired = oneShotFireService.hasFired(tenantId, projectId, config.name(), at);
        Registration reg = new Registration(tenantId, projectId, config, zone, null);
        registry.put(registryKey(tenantId, projectId, config.name()), reg);
        if (alreadyFired) {
            // Self-heal: if a previous run completed but the trash
            // step never landed (crash between fire and move), push
            // the doc into _bin now so the next bootstrap doesn't see
            // it at the scheduler prefix anymore.
            log.info(
                    "Scheduler '{}/{}/{}' one-shot already consumed — self-healing to trash",
                    tenantId,
                    projectId,
                    config.name());
            trashAfterFire(reg);
            return false;
        }
        Instant now = Instant.now();
        if (!at.isAfter(now)) {
            log.info(
                    "Scheduler '{}/{}/{}' one-shot is past-due ({}); firing immediately for catch-up",
                    tenantId,
                    projectId,
                    config.name(),
                    at);
            dispatchTick(reg);
        } else {
            ScheduledFuture<?> future = taskScheduler.schedule(() -> dispatchTick(reg), at);
            reg.future = future;
            log.info(
                    "Scheduler '{}/{}/{}' registered one-shot at={} tz={} runAs='{}'",
                    tenantId,
                    projectId,
                    config.name(),
                    at,
                    zone,
                    config.effectiveRunAs());
        }
        return true;
    }

    private void cancelRegistration(Registration reg, String reason) {
        ScheduledFuture<?> f = reg.future;
        if (f != null) f.cancel(false);
        log.debug("Scheduler '{}/{}/{}' cancelled — {}", reg.tenantId, reg.projectId, reg.config.name(), reason);
    }

    private static ZoneId resolveZone(@Nullable String tz) {
        if (tz == null || tz.isBlank()) return ZoneId.of("UTC");
        try {
            return ZoneId.of(tz);
        } catch (java.time.DateTimeException ex) {
            // ZoneRulesException is a subclass of DateTimeException — covered.
            throw new IllegalArgumentException("unknown timezone '" + tz + "'", ex);
        }
    }

    private static String registryKey(String tenantId, String projectId, String name) {
        return tenantId + "|" + projectId + "|" + name;
    }

    /**
     * Called on the ticking thread: stamps the tick and queues the run. The
     * stamp is taken <em>here</em>, not when the run gets a thread — the
     * cross-process claim below is per second slot, and a run that waited in the
     * queue must still claim the slot of the tick it belongs to, or two servers
     * ticking together would claim different slots and both fire.
     */
    private void dispatchTick(Registration reg) {
        Instant tickAt = Instant.now();
        submitRun(reg, "tick", () -> safeFire(reg, tickAt));
    }

    /**
     * Queues a run on the {@link UrsaFireExecutor}. Returns {@code false} and
     * records a {@code rejected} fire when its threads and queue are full — the
     * run is dropped, never executed on the calling (ticking) thread.
     */
    private boolean submitRun(Registration reg, String what, Runnable run) {
        try {
            fireExecutor.execute(run);
            return true;
        } catch (RejectedExecutionException ex) {
            countFire(reg.config.name(), "rejected");
            log.error(
                    "Scheduler '{}/{}/{}' {} dropped: fire queue is full "
                            + "(vance.scheduler.fire.pool-size / .queue-capacity)",
                    reg.tenantId,
                    reg.projectId,
                    reg.config.name(),
                    what);
            return false;
        }
    }

    /**
     * Moves the scheduler's row in the wakeup index past the tick that just ran.
     * Best effort: the reconcile corrects a missed update, and a failing index
     * write must never turn a successful run into an error.
     */
    private void advanceWakeup(Registration reg) {
        if (reg.config.source() != SchedulerSource.PROJECT) return;
        try {
            wakeupService.advance(reg.tenantId, reg.projectId, reg.config);
        } catch (RuntimeException ex) {
            log.warn(
                    "Scheduler '{}/{}/{}': could not advance the wakeup index: {}",
                    reg.tenantId,
                    reg.projectId,
                    reg.config.name(),
                    ex.toString());
        }
    }

    /** Crash-safe wrapper around {@link #fire} for a queued tick. */
    private void safeFire(Registration reg, Instant now) {
        safeFire(reg, now, "cron");
    }

    private void safeFire(Registration reg, Instant now, String trigger) {
        try {
            // Before the claim and before any run log or session: a scheduler over the project's count quota
            // is not run, and a tick that is not run must cost next to nothing. The wakeup index still moves
            // on, or the next registration would take the tick for one that was missed. Manual fireNow does
            // not come through here — an operator testing a scheduler is not held to the quota.
            if (overQuota(reg)) {
                skipForQuota(reg);
                return;
            }
            // Cross-process claim before firing: during a project handover two servers
            // can briefly both hold this scheduler and both tick. The atomic
            // per-(scheduler, second-slot) claim lets exactly one fire; the
            // loser skips. Manual fireNow bypasses this (calls fire directly).
            Instant slot = now.truncatedTo(java.time.temporal.ChronoUnit.SECONDS);
            if (!fireClaimService.claim(reg.tenantId, reg.projectId, reg.config.name(), slot)) {
                log.debug(
                        "Scheduler '{}/{}/{}' tick slot {} already claimed by " + "another server — skipping",
                        reg.tenantId,
                        reg.projectId,
                        reg.config.name(),
                        slot);
                return;
            }
            try {
                fire(reg, trigger, "run_" + UUID.randomUUID(), now);
            } finally {
                advanceWakeup(reg);
                activityTracker.touch(reg.tenantId, reg.projectId);
            }
        } catch (RuntimeException ex) {
            log.error(
                    "Scheduler '{}/{}/{}' tick failed: {}",
                    reg.tenantId,
                    reg.projectId,
                    reg.config.name(),
                    ex.toString(),
                    ex);
        }
    }

    /**
     * Whether {@code reg} is one of the project's schedulers that do not fit into the tenant's count quota.
     * Only the project's own schedulers count and can be over it; those inherited from {@code _tenant} run.
     */
    private boolean overQuota(Registration reg) {
        if (reg.config.source() != SchedulerSource.PROJECT) return false;
        return quotaService.isOverQuota(
                reg.tenantId,
                reg.projectId,
                UrsaQuotaService.Kind.SCHEDULER,
                reg.config.name(),
                () -> quotaCandidates(reg.tenantId, reg.projectId));
    }

    /** The project's own, enabled schedulers — what counts toward the quota. */
    private List<UrsaQuotaService.Candidate> quotaCandidates(String tenantId, String projectId) {
        return quotaCandidates(listRegistered(tenantId, projectId));
    }

    public static List<UrsaQuotaService.Candidate> quotaCandidates(List<ResolvedUrsaScheduler> schedulers) {
        return schedulers.stream()
                .filter(c -> c.enabled() && c.source() == SchedulerSource.PROJECT)
                .map(c -> new UrsaQuotaService.Candidate(c.name(), c.createdAt()))
                .toList();
    }

    private void skipForQuota(Registration reg) {
        String name = reg.config.name();
        countFire(name, "skipped_quota");
        log.trace(
                "Scheduler '{}/{}/{}' tick skipped — over the project's scheduler quota",
                reg.tenantId,
                reg.projectId,
                name);
        quotaNotices
                .note(
                        reg.tenantId + '/' + reg.projectId + '/' + name,
                        "the project has more active schedulers than its quota of "
                                + quotaService.maxActive(reg.tenantId, UrsaQuotaService.Kind.SCHEDULER))
                .ifPresent(cause -> megadodoService.schedulerQuotaSkipped(
                        reg.tenantId, reg.projectId, name, "run_" + UUID.randomUUID(), cause));
        advanceWakeup(reg);
        activityTracker.touch(reg.tenantId, reg.projectId);
    }

    /**
     * Trigger a registered scheduler immediately, bypassing the cron
     * schedule. Used by the {@code ursascheduler_fire} agent tool and
     * the {@code POST /scheduler/{name}/fire} REST endpoint so the
     * model and operators can verify a scheduler end-to-end without
     * waiting for its next natural tick.
     *
     * <p>Goes through the exact same code path as a cron tick —
     * overlap policy applies, event-log + scheduler-log + metrics fire
     * identically — only the {@code trigger} marker on the
     * scheduler-log document differs ({@code manual} vs. {@code cron}).
     *
     * @return the {@code correlationId} of the freshly created run plus
     *         the {@code firedAt} stamp used for path computation so the
     *         caller can locate the matching scheduler-log document
     *         deterministically — see {@link FireOutcome}.
     * @throws IllegalArgumentException when no scheduler with that name
     *         is currently registered for {@code (tenantId, projectId)}.
     */
    public FireOutcome fireNow(String tenantId, String projectId, String name) {
        Registration found = registry.get(registryKey(tenantId, projectId, name));
        // Not in the runtime registry — happens when the YAML has
        // `enabled: false` (cron path skipped) or after a refresh
        // race. Manual fire must still work because it's an
        // explicit user act, so fall back to a fresh loader lookup
        // and build an ad-hoc Registration (not added to the
        // registry — the cron stays off).
        final Registration reg = found != null ? found : loadAdHoc(tenantId, projectId, name);
        // The cron path runs on a TaskScheduler thread; for a manual
        // fire we still want the same isolation — submit on the
        // scheduler pool and return the correlationId synchronously so
        // the caller can immediately read the (pending) log document.
        //
        // firedAt is captured *here* and passed through to fire() so
        // the path the caller computes via SchedulerLogService.pathFor
        // matches what the runnable actually writes. Without this, the
        // runnable's own Instant.now() inside the TaskScheduler thread
        // can fall on a different second, causing the LLM to read a
        // path that doesn't exist (see ticket mhus/vance#1).
        String correlationId = "run_" + UUID.randomUUID();
        Instant firedAt = Instant.now();
        if (!submitRun(reg, "manual fire", () -> {
            try {
                fire(reg, "manual", correlationId, firedAt);
            } catch (RuntimeException ex) {
                log.error(
                        "Scheduler '{}/{}/{}' manual fire failed: {}",
                        reg.tenantId,
                        reg.projectId,
                        reg.config.name(),
                        ex.toString(),
                        ex);
            }
        })) {
            throw new IllegalStateException(
                    "Scheduler '" + name + "' not fired: the run queue is full, try again later.");
        }
        return new FireOutcome(correlationId, firedAt);
    }

    /**
     * Load the scheduler YAML directly and build a Registration that is
     * NOT added to the registry — used by {@link #fireNow} when the
     * runtime registry doesn't carry an entry for the requested name
     * (typically {@code enabled: false}, where the cron path is
     * intentionally skipped). Manual fire is a deliberate user act and
     * must not be blocked by the cron-enabled flag.
     *
     * <p>Validation kept parallel to {@link #registerOne}: missing
     * {@code runAs} or a missing doc throw {@link IllegalArgumentException}
     * — which the REST layer maps to 404 with a clear message.
     */
    private Registration loadAdHoc(String tenantId, String projectId, String name) {
        Optional<ResolvedUrsaScheduler> loaded;
        try {
            loaded = loader.load(tenantId, projectId, name);
        } catch (UrsaSchedulerLoader.SchedulerParseException ex) {
            throw new IllegalArgumentException("Scheduler '" + name + "' could not be parsed: " + ex.getMessage(), ex);
        }
        if (loaded.isEmpty()) {
            throw new IllegalArgumentException(
                    "Scheduler '" + name + "' not found for project '" + tenantId + "/" + projectId + "'.");
        }
        ResolvedUrsaScheduler cfg = loaded.get();
        if (cfg.effectiveRunAs() == null) {
            throw new IllegalArgumentException("Scheduler '" + name + "' has no runAs configured "
                    + "(set `runAs:` in the document or rely on `createdBy`).");
        }
        ZoneId zone;
        try {
            zone = resolveZone(cfg.timezone());
        } catch (RuntimeException ex) {
            // Timezone is only used by the cron path — for an ad-hoc fire
            // we don't care; fall back to UTC and log.
            log.debug(
                    "Scheduler '{}/{}/{}' ad-hoc fire — invalid timezone '{}', " + "falling back to UTC: {}",
                    tenantId,
                    projectId,
                    name,
                    cfg.timezone(),
                    ex.getMessage());
            zone = ZoneId.of("UTC");
        }
        return new Registration(tenantId, projectId, cfg, zone, null);
    }

    /**
     * Outcome of a manual fire: carries both the {@code correlationId}
     * the caller needs for tracking AND the {@code firedAt} stamp used
     * by the writer, so REST / agent-tool layers can compute the log
     * document path that will actually exist on disk.
     */
    public record FireOutcome(String correlationId, Instant firedAt) {}

    // ───────────────────────── Fire (one tick) ─────────────────────────

    private void fire(Registration reg, String trigger, String correlationId, Instant firedAt) {
        ResolvedUrsaScheduler cfg = reg.config;
        String source = UrsaSchedulerSourceKeys.sourceFor(cfg.name());
        String runAs = cfg.effectiveRunAs();
        if (runAs == null) {
            log.warn("Scheduler '{}' fired without runAs — should have been filtered at register", cfg.name());
            return;
        }
        schedulerLogService.onTriggered(
                reg.tenantId, reg.projectId, cfg.name(), correlationId, trigger, runAs, firedAt);
        // Feed START. Emitted on the tick, not after the spawn: the reader
        // wants to see that something began, and the detail-log path is
        // only computable here where firedAt lives.
        megadodoService.schedulerRunStarted(
                reg.tenantId,
                reg.projectId,
                cfg.name(),
                correlationId,
                runAs,
                SchedulerLogService.pathFor(cfg.name(), firedAt, correlationId));
        countFire(cfg.name(), "triggered");

        synchronized (reg.lock) {
            if (reg.currentProcessId != null) {
                if (handleOverlap(reg, correlationId)) {
                    return; // SKIP/QUEUE handled, no spawn
                }
                // CANCEL_PREVIOUS — fall through after cancelling the prior run
            }
            long spawnStartNanos = System.nanoTime();
            spawn(reg, cfg, source, correlationId, runAs);
            // STARTED+FAILED counters fire inside spawn(); the
            // spawn-duration timer here covers the time from the
            // tick acknowledgement to either STARTED or FAILED.
            metricService
                    .timer(METRIC_SPAWN_DURATION, "scheduler", cfg.name())
                    .record(java.time.Duration.ofNanos(System.nanoTime() - spawnStartNanos));
        }
    }

    /** Increments {@link #METRIC_FIRES} with one of the canonical outcomes. */
    private void countFire(String schedulerName, String outcome) {
        metricService
                .counter(METRIC_FIRES, "scheduler", schedulerName, "outcome", outcome)
                .increment();
    }

    /**
     * Apply the configured overlap policy when a previous run is still
     * active. Returns {@code true} if the policy already handled the
     * tick (SKIP / QUEUE) and the caller should not spawn; {@code false}
     * when CANCEL_PREVIOUS has just stopped the prior run and the
     * caller should proceed.
     *
     * <p>Must be called while holding {@code reg.lock}.
     */
    private boolean handleOverlap(Registration reg, String correlationId) {
        OverlapPolicy policy = reg.config.overlap() == null ? OverlapPolicy.SKIP : reg.config.overlap();
        switch (policy) {
            case SKIP -> {
                schedulerLogService.onSkipped(correlationId, "overlap");
                megadodoService.schedulerRunSkipped(
                        reg.tenantId, reg.projectId, reg.config.name(), correlationId, "previous run still active");
                countFire(reg.config.name(), "skipped_overlap");
                log.info(
                        "Scheduler '{}/{}/{}' tick skipped — prior run still active",
                        reg.tenantId,
                        reg.projectId,
                        reg.config.name());
                return true;
            }
            case QUEUE -> {
                reg.pendingQueued = true;
                schedulerLogService.onSkipped(correlationId, "overlap_queued");
                megadodoService.schedulerRunSkipped(
                        reg.tenantId,
                        reg.projectId,
                        reg.config.name(),
                        correlationId,
                        "previous run still active, this tick queued");
                countFire(reg.config.name(), "queued_overlap");
                log.info(
                        "Scheduler '{}/{}/{}' tick queued — prior run still active",
                        reg.tenantId,
                        reg.projectId,
                        reg.config.name());
                return true;
            }
            case CANCEL_PREVIOUS -> {
                cancelPriorRun(reg, correlationId);
                countFire(reg.config.name(), "cancelled_previous");
                return false;
            }
        }
        return false;
    }

    private void cancelPriorRun(Registration reg, String correlationId) {
        String victimId = reg.currentProcessId;
        if (victimId == null) return;
        Optional<ThinkProcessDocument> victimOpt = thinkProcessService.findById(victimId);
        if (victimOpt.isEmpty()) {
            reg.currentProcessId = null;
            return;
        }
        ThinkProcessDocument victim = victimOpt.get();
        try {
            laneScheduler
                    .submit(victim.getId(), () -> {
                        thinkEngineServiceProvider.getObject().stop(victim);
                        return null;
                    })
                    .get();
        } catch (Exception ex) {
            log.warn("Scheduler cancelPrevious failed for process '{}': {}", victimId, ex.toString());
        }
        schedulerLogService.onCancelled(correlationId, victimId);
        reg.currentProcessId = null;
    }

    private void spawn(Registration reg, ResolvedUrsaScheduler cfg, String source, String correlationId, String runAs) {
        TriggerAction action;
        try {
            action = cfg.toTriggerAction();
        } catch (RuntimeException ex) {
            log.warn(
                    "Scheduler '{}/{}/{}' action build failed: {}",
                    reg.tenantId,
                    reg.projectId,
                    cfg.name(),
                    ex.toString());
            schedulerLogService.onFailed(correlationId, "action_build", ex.getMessage());
            megadodoService.schedulerRunFinished(
                    reg.tenantId,
                    reg.projectId,
                    cfg.name(),
                    correlationId,
                    false,
                    "invalid action definition: " + ex.getMessage(),
                    null);
            countFire(cfg.name(), "failed");
            return;
        }

        // Recipe triggers need a system session up front; the executor
        // requires a TriggerContext.Sessioned for that path. Script and
        // workflow actions don't need a session — they get a Standalone
        // context. parentSessionId is kept as a local for the
        // subsequent event-log rows that thread the session id through.
        String parentSessionId = null;
        if (action instanceof TriggerAction.Recipe) {
            SessionDocument session = systemSessionResolver.resolve(reg.tenantId, reg.projectId, cfg.name(), runAs);
            parentSessionId = session.getSessionId();
        }
        TriggerContext context = parentSessionId != null
                ? TriggerContext.sessioned(
                        reg.tenantId,
                        reg.projectId,
                        runAs,
                        correlationId,
                        source,
                        parentSessionId, /*parentProcessId*/
                        null)
                : TriggerContext.standalone(
                        reg.tenantId, reg.projectId, runAs, correlationId, source, /*parentProcessId*/ null);

        ActionResult result;
        try {
            result = actionExecutorRegistry.execute(action, context, TriggerKind.SCHEDULER);
        } catch (RuntimeException ex) {
            log.warn(
                    "Scheduler '{}/{}/{}' executor dispatch failed: {}",
                    reg.tenantId,
                    reg.projectId,
                    cfg.name(),
                    ex.toString());
            schedulerLogService.onFailed(correlationId, "dispatch", ex.getMessage());
            megadodoService.schedulerRunFinished(
                    reg.tenantId, reg.projectId, cfg.name(), correlationId, false, ex.getMessage(), null);
            countFire(cfg.name(), "failed");
            return;
        }

        if (result.outcome().isFailure()) {
            schedulerLogService.onFailed(correlationId, "execute", result.errorMessage());
            megadodoService.schedulerRunFinished(
                    reg.tenantId, reg.projectId, cfg.name(), correlationId, false, result.errorMessage(), null);
            countFire(cfg.name(), "failed");

            // Recipe-resolution failures (typically a hallucinated or
            // deleted recipe-name in the YAML) would otherwise repeat at
            // every cron tick. Disable the scheduler and notify the
            // runAs user via the inbox — they need to fix the recipe
            // reference before re-enabling. See specification/public/scheduler.md.
            if (isRecipeResolutionFailure(result.errorMessage())) {
                autoDisableScheduler(
                        reg, correlationId, result.errorMessage() == null ? "recipe missing" : result.errorMessage());
            }
            return;
        }

        // STARTED. For recipe-triggers the processId travels in the
        // dedicated event-log column so the termination listener can find
        // the run; workflow / script keep their identifiers in the
        // payload.
        Map<String, Object> startedPayload = new LinkedHashMap<>();
        String spawnedProcessId = null;
        if (action instanceof TriggerAction.Workflow w) {
            startedPayload.put("workflowName", w.workflow());
            if (result.spawnedId() != null) {
                startedPayload.put("workflowRunId", result.spawnedId());
            }
        } else if (action instanceof TriggerAction.Recipe) {
            spawnedProcessId = result.spawnedId();
            reg.currentProcessId = spawnedProcessId;
        } else if (action instanceof TriggerAction.Script s) {
            startedPayload.put("scriptSource", s.source().name());
            startedPayload.put("scriptPath", s.path());
        }
        // One-shot anchor. Written here — after a successful spawn, before
        // trashAfterFire() at the end of this method — so a crash in the
        // window between the two self-heals on the next bootstrap instead
        // of re-firing. A failed spawn returns earlier and stays re-armed.
        Instant oneShotAt = cfg.isOneShot() ? cfg.at() : null;
        if (oneShotAt != null) {
            oneShotFireService.markFired(reg.tenantId, reg.projectId, cfg.name(), oneShotAt, correlationId);
        }
        String startedDetails = startedPayload.isEmpty()
                ? null
                : startedPayload.entrySet().stream()
                        .map(e -> e.getKey() + "=" + e.getValue())
                        .reduce((a, b) -> a + " " + b)
                        .orElse(null);
        schedulerLogService.onStarted(correlationId, parentSessionId, spawnedProcessId, startedDetails);
        countFire(cfg.name(), "started");
        log.info(
                "Scheduler '{}/{}/{}' fired {} outcome='{}' spawnedId='{}'",
                reg.tenantId,
                reg.projectId,
                cfg.name(),
                action.getClass().getSimpleName(),
                result.outcome(),
                result.spawnedId());

        // Script runs synchronously — emit a matching COMPLETED row so
        // operators see the lifecycle end without waiting for an
        // external listener (there is none for scripts).
        if (action instanceof TriggerAction.Script && result.outcome() == ActionOutcome.SUCCESS) {
            schedulerLogService.onTerminated(correlationId, "completed", Instant.now());
            megadodoService.schedulerRunFinished(
                    reg.tenantId, reg.projectId, cfg.name(), correlationId, true, null, null);
            countFire(cfg.name(), "completed");
        }

        if (cfg.isOneShot()) {
            trashAfterFire(reg);
        }
    }

    // ───────────────────────── Doc cleanup ─────────────────────────

    /**
     * Move a fired one-shot's YAML into the project trash via
     * {@link DocumentService#trash} — see
     * {@code specification/public/scheduler.md} §10a.
     *
     * <p>Trash (not hard-delete) keeps the YAML restorable from
     * {@code _vance/trash/} for audit and re-arming use cases, and matches the
     * convention used by all other LLM/agent-facing destructive
     * operations on documents.
     *
     * <p>No-op when the registration has no backing {@code documentId}
     * — e.g. for entries that exist only through a cascade lookup
     * without a row in this project's store. The one-shot semantics
     * still hold via the fire marker checked on bootstrap
     * ({@link UrsaOneShotFireService}).
     */
    private void trashAfterFire(Registration reg) {
        String docId = reg.config.documentId();
        if (docId == null) {
            log.debug(
                    "Scheduler '{}/{}/{}' has no documentId — skipping trash step",
                    reg.tenantId,
                    reg.projectId,
                    reg.config.name());
            return;
        }
        try {
            documentService.trash(docId, de.mhus.vance.shared.permission.WriteActor.SYSTEM);
            log.info(
                    "Scheduler '{}/{}/{}' moved to trash after one-shot fire",
                    reg.tenantId,
                    reg.projectId,
                    reg.config.name());
        } catch (RuntimeException ex) {
            log.warn(
                    "Scheduler '{}/{}/{}' failed to trash document '{}': {}",
                    reg.tenantId,
                    reg.projectId,
                    reg.config.name(),
                    docId,
                    ex.toString());
        }
    }

    // ───────────────────────── Auto-disable on recipe-miss ─────────────────────────

    /**
     * Detects the two error-message shapes produced by
     * {@code SpawnActionExecutor} when the recipe-name doesn't resolve:
     * the prefixed {@code "resolution: …"} and the bare
     * {@code "unknown recipe '…'"}. Non-recipe failures (engine
     * resolution, process-create) are left to surface as transient
     * errors — only recipe-misses get the auto-disable treatment because
     * they're guaranteed to repeat at every tick.
     */
    private static boolean isRecipeResolutionFailure(@Nullable String error) {
        if (error == null) return false;
        return error.startsWith("resolution:") || error.startsWith("unknown recipe ");
    }

    /**
     * Flip the scheduler's YAML to {@code enabled: false}, re-register
     * (which turns the cron trigger off), and create an inbox item for
     * the run-as user. Idempotent: a second failure after disable is
     * caught at register-time (where {@code enabled=false} short-circuits
     * before {@code registerCron}) and won't reach this method.
     */
    private void autoDisableScheduler(Registration reg, String correlationId, String reason) {
        String tenantId = reg.tenantId;
        String projectId = reg.projectId;
        String name = reg.config.name();
        String docId = reg.config.documentId();

        if (docId == null) {
            // Cascade-resolved entries without a per-project document
            // can't be edited from here — the project owner would need
            // to override at their tier. Still notify the run-as user.
            log.warn(
                    "Scheduler '{}/{}/{}' auto-disable skipped: cascade entry, no documentId. Reason: {}",
                    tenantId,
                    projectId,
                    name,
                    reason);
            notifyAutoDisabled(reg, correlationId, reason, /*persisted=*/ false);
            return;
        }

        try {
            String mutated = disableInYaml(reg.config.yaml());
            documentService.update(
                    docId,
                    /*newTitle*/ null, /*newTags*/
                    null,
                    /*newInlineText*/ mutated, /*newPath*/
                    null,
                    de.mhus.vance.shared.permission.WriteActor.SYSTEM);
            refreshOne(tenantId, projectId, name);
            log.warn(
                    "Scheduler '{}/{}/{}' auto-disabled after recipe-resolution failure: {}",
                    tenantId,
                    projectId,
                    name,
                    reason);
            notifyAutoDisabled(reg, correlationId, reason, /*persisted=*/ true);
        } catch (RuntimeException ex) {
            log.error("Scheduler '{}/{}/{}' auto-disable failed: {}", tenantId, projectId, name, ex.toString(), ex);
        }
    }

    /**
     * In-place edit: replace the first {@code enabled:} line with
     * {@code enabled: false}, or append the field if missing. Keeps the
     * rest of the YAML — comments, ordering, formatting — untouched
     * (a full SnakeYAML round-trip would normalise away author intent).
     */
    static String disableInYaml(String yaml) {
        java.util.regex.Pattern p = java.util.regex.Pattern.compile(
                "^(\\s*enabled\\s*:\\s*)(true|false)(\\s*)$", java.util.regex.Pattern.MULTILINE);
        java.util.regex.Matcher m = p.matcher(yaml);
        if (m.find()) {
            return m.replaceFirst("$1false$3");
        }
        String suffix = yaml.endsWith("\n") ? "" : "\n";
        return yaml + suffix + "enabled: false\n";
    }

    /**
     * Inbox item announcing the auto-disable. Assigned to the scheduler's
     * effective run-as user (the human or service-account on whose behalf
     * the run was happening); they're the right person to decide whether
     * to fix the recipe and re-enable. {@code OUTPUT_TEXT} with
     * {@code requiresAction=true} so it surfaces in the assignee's inbox
     * but doesn't block the originating process (there is none).
     */
    private void notifyAutoDisabled(Registration reg, String correlationId, String reason, boolean persisted) {
        String assignee = reg.config.effectiveRunAs();
        if (assignee == null || assignee.isBlank()) {
            log.warn(
                    "Scheduler '{}/{}/{}' auto-disable: no runAs to notify",
                    reg.tenantId,
                    reg.projectId,
                    reg.config.name());
            return;
        }
        String logPath = SchedulerLogService.pathFor(reg.config.name(), Instant.now(), correlationId);
        StringBuilder body = new StringBuilder();
        body.append("The scheduler `").append(reg.config.name()).append("` was ");
        body.append(persisted ? "automatically disabled" : "marked failing (cascade entry — disable not persisted)");
        body.append(" because its configured recipe could not be resolved.\n\n");
        body.append("**Error:** ").append(reason).append("\n\n");
        if (reg.config.recipe() != null) {
            body.append("**Configured recipe:** `").append(reg.config.recipe()).append("`\n\n");
        }
        body.append("**Last run log:** `").append(logPath).append("`\n\n");
        body.append("To fix:\n");
        body.append("1. Create the missing recipe under `_vance/recipes/<name>.yaml`, "
                + "or update the scheduler's `recipe:` field to an existing recipe name.\n");
        body.append("2. Set `enabled: true` in `_vance/scheduler/")
                .append(reg.config.name())
                .append(".yaml` to re-arm the schedule.\n");

        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("schedulerName", reg.config.name());
        payload.put("projectId", reg.projectId);
        payload.put("correlationId", correlationId);
        payload.put("reason", reason);
        if (reg.config.recipe() != null) {
            payload.put("recipe", reg.config.recipe());
        }
        payload.put("logPath", logPath);
        payload.put("autoDisabled", persisted);

        try {
            inboxItemService.create(MaximegalonDocument.builder()
                    .tenantId(reg.tenantId)
                    .originatorUserId("ursascheduler:" + reg.config.name())
                    .assignedToUserId(assignee)
                    .type(MaximegalonType.OUTPUT_TEXT)
                    .criticality(Criticality.NORMAL)
                    .title("Scheduler '" + reg.config.name() + "' auto-disabled")
                    .body(body.toString())
                    .tags(List.of("scheduler", reg.config.name(), "auto-disabled", "recipe-missing"))
                    .payload(payload)
                    .requiresAction(true)
                    .build());
        } catch (RuntimeException ex) {
            log.error(
                    "Scheduler '{}/{}/{}' inbox notify failed: {}",
                    reg.tenantId,
                    reg.projectId,
                    reg.config.name(),
                    ex.toString(),
                    ex);
        }
    }

    // ───────────────────────── State holder ─────────────────────────

    /** Per-scheduler runtime state. Mutated under {@link #lock}. */
    static final class Registration {
        final String tenantId;
        final String projectId;
        final ResolvedUrsaScheduler config;
        final ZoneId zoneId;
        final Object lock = new Object();

        @Nullable
        volatile ScheduledFuture<?> future;

        @Nullable
        String currentProcessId;

        boolean pendingQueued;

        Registration(
                String tenantId,
                String projectId,
                ResolvedUrsaScheduler config,
                ZoneId zoneId,
                @Nullable ScheduledFuture<?> future) {
            this.tenantId = tenantId;
            this.projectId = projectId;
            this.config = config;
            this.zoneId = zoneId;
            this.future = future;
        }
    }
}
