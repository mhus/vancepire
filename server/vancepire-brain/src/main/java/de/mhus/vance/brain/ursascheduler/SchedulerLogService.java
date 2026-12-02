package de.mhus.vance.brain.ursascheduler;

import de.mhus.vance.shared.document.DocumentDocument;
import de.mhus.vance.shared.document.DocumentService;
import de.mhus.vance.shared.settings.SettingService;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import lombok.extern.slf4j.Slf4j;
import org.jspecify.annotations.Nullable;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

/**
 * Writes a human-readable per-run summary document for every scheduler
 * fire — see {@code specification/public/scheduler.md} (Scheduler-Log Documents).
 *
 * <p>The document lives at
 * {@code _vance/logs/scheduler/<schedulerName>/<isoStamp>-<correlationId>.md}
 * inside the firing project, with markdown body and YAML front matter
 * carrying {@code kind: scheduler-log}, the run's identifiers and the
 * final outcome. Mongo's TTL index (see
 * {@link DocumentDocument#getExpiresAt()}) garbage-collects entries
 * after the configured retention (default 7d).
 *
 * <p>This is a <em>materialised view</em> on top of
 * {@link de.mhus.vance.shared.eventlog.EventLogService}: the event log
 * remains the source of truth (atomic appends, metric coupling, REST
 * surface). The document is purely the LLM-/user-readable shape that
 * the {@code doc_read} tool can pick up — no new tool surface
 * needed for the model to inspect a scheduler run.
 *
 * <p>State model: an in-memory map keyed by {@code correlationId}
 * accumulates events; every update re-renders the markdown and upserts
 * the document. Terminal events ({@link #onTerminated},
 * {@link #onFailed}, {@link #onSkipped}, {@link #onCancelled}) drop the
 * entry from the map. A Brain crash between {@code STARTED} and the
 * termination listener leaves the entry stuck on {@code outcome:
 * pending}; the TTL still reaps it after the retention window, and the
 * event log retains the authoritative timeline.
 *
 * <p>Concurrency: every run owns its {@link RunState}; updates of one
 * run (state change, re-render, document write) are serialised on that
 * state, so the writes of one run land in order. Different runs never
 * wait for each other: the service itself is not a lock. A scheduler
 * server fires thousands of runs per minute and each event writes a
 * document, so a service-wide lock around the Mongo write capped a server
 * at ~2 000 runs/min and, because every scheduler thread queued on it,
 * starved the cluster heartbeat (Hetzner load test, see
 * {@code planning/archive/scheduler-wakeup.md} W12).
 */
@Service
@Slf4j
public class SchedulerLogService {

    /** Project-relative folder all scheduler-log documents live under. */
    public static final String LOG_FOLDER_PREFIX = "_vance/logs/scheduler/";

    /** Document kind value — picked up by the LLM via document-list filters. */
    public static final String DOCUMENT_KIND = "scheduler-log";

    /**
     * Filename timestamp formatter — ISO-8601 in UTC with second
     * precision, colons replaced with dashes so document paths stay
     * filename-safe across the storage / REST / web-ui surfaces.
     */
    private static final DateTimeFormatter STAMP_FMT =
            DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH-mm-ss'Z'").withZone(ZoneOffset.UTC);

    /**
     * Setting key for the per-tenant retention override (project cascade:
     * project → {@code _tenant} → {@code application.yml} default).
     * Integer days, tri-state:
     * <ul>
     *   <li>{@code > 0} — document is written with
     *       {@code expiresAt = firedAt + days}, clamped to
     *       {@code <= MAX_RETENTION_DAYS}.</li>
     *   <li>{@code 0} — document is written but {@code expiresAt} is
     *       left {@code null}; MongoDB's TTL monitor never reaps it
     *       (effectively infinite retention).</li>
     *   <li>{@code < 0} — logging disabled for the scope; no document
     *       is written at all.</li>
     * </ul>
     */
    public static final String SETTING_RETENTION_DAYS = "scheduler.log.retentionDays";

    private static final int MAX_RETENTION_DAYS = 365;

    private final DocumentService documentService;
    private final SettingService settingService;
    /** System-wide fallback when no tenant/project setting is present.
     *  Tri-state: {@code > 0} = retention days, {@code 0} = infinite,
     *  {@code < 0} = disabled. */
    private final int defaultRetentionDays;

    private final Map<String, RunState> runs = new ConcurrentHashMap<>();

    public SchedulerLogService(
            DocumentService documentService,
            SettingService settingService,
            @Value("${vance.scheduler.log.retention-days:7}") int defaultRetentionDays) {
        this.documentService = documentService;
        this.settingService = settingService;
        // Clamp only the upper bound — 0 means "infinite, no TTL",
        // negative means "disabled", neither should be silently
        // rewritten to a positive retention.
        this.defaultRetentionDays = Math.min(MAX_RETENTION_DAYS, defaultRetentionDays);
        if (this.defaultRetentionDays < 0) {
            log.info(
                    "SchedulerLogService initialised — DISABLED by default (retention-days={}); "
                            + "tenants may opt back in via setting '{}'",
                    this.defaultRetentionDays,
                    SETTING_RETENTION_DAYS);
        } else if (this.defaultRetentionDays == 0) {
            log.info(
                    "SchedulerLogService initialised — INFINITE retention by default; "
                            + "documents stay until manually deleted (setting '{}' to override)",
                    SETTING_RETENTION_DAYS);
        } else {
            log.info(
                    "SchedulerLogService initialised — default retention={}d (overridable per tenant via setting '{}'; "
                            + "0 = infinite, negative = disabled)",
                    this.defaultRetentionDays,
                    SETTING_RETENTION_DAYS);
        }
    }

    /**
     * Resolve the effective retention days for {@code (tenant, project)}
     * via the settings cascade — project beats tenant beats
     * {@code application.yml} default. Return value uses the same
     * tri-state convention as the setting itself:
     * <ul>
     *   <li>{@code > 0} — actual retention, MAX-clamped.</li>
     *   <li>{@code 0} — infinite retention; caller writes the doc
     *       without an {@code expiresAt}.</li>
     *   <li>{@code < 0} — disabled; caller skips the write.</li>
     * </ul>
     */
    private int retentionDaysFor(String tenantId, @Nullable String projectId) {
        String raw = settingService.getStringValueCascade(
                tenantId, projectId, /*thinkProcessId*/ null, SETTING_RETENTION_DAYS);
        int days = defaultRetentionDays;
        if (raw != null && !raw.isBlank()) {
            try {
                days = Integer.parseInt(raw.trim());
            } catch (NumberFormatException ex) {
                log.warn(
                        "SchedulerLogService — setting '{}' is not an integer ('{}'), falling back to default {}d",
                        SETTING_RETENTION_DAYS,
                        raw,
                        defaultRetentionDays);
            }
        }
        if (days <= 0) return days; // disabled (<0) or infinite (=0) — preserve the signal
        return Math.min(MAX_RETENTION_DAYS, days);
    }

    // ─── Public hooks (called from UrsaSchedulerService / termination listener) ───

    /**
     * Record the initial {@code TRIGGERED} event. Creates the document
     * with {@code outcome: pending} so the run is visible the moment
     * the scheduler fires, even before spawn completes.
     *
     * <p>{@code firedAt} is passed in (not captured here) so the caller
     * — and any caller that returns a precomputed {@link #pathFor}
     * link to the client (REST / agent tool) — uses the exact same
     * second-precision timestamp the document is written under.
     * Otherwise the path the client receives can diverge from the path
     * the writer chose whenever the two {@code Instant.now()} calls
     * fall in different seconds (see the bug fix in
     * {@code specification/public/scheduler.md} §9a).
     */
    public void onTriggered(
            String tenantId,
            String projectId,
            String schedulerName,
            String correlationId,
            String trigger,
            String runAs,
            Instant firedAt) {
        RunState state = runs.computeIfAbsent(correlationId, id -> new RunState());
        synchronized (state) {
            state.tenantId = tenantId;
            state.projectId = projectId;
            state.schedulerName = schedulerName;
            state.trigger = trigger;
            state.runAs = runAs;
            state.firedAt = firedAt;
            state.outcome = "pending";
            state.timeline.add(formatTimelineEntry(state.firedAt, "TRIGGERED", "source=" + sourceFor(schedulerName)));
            upsert(state, correlationId);
        }
    }

    /** Process spawn succeeded — update with session/process ids. */
    public void onStarted(
            String correlationId, @Nullable String sessionId, @Nullable String processId, @Nullable String details) {
        RunState state = runs.get(correlationId);
        if (state == null) return;
        synchronized (state) {
            if (state.closed) return;
            state.sessionId = sessionId;
            state.processId = processId;
            // Note we don't transition outcome to a terminal value here —
            // for recipe triggers the run is still in flight until
            // onTerminated lands; for sync scripts onTerminated is emitted
            // right after.
            String entry = "STARTED"
                    + (processId != null ? " process=" + processId : "")
                    + (sessionId != null ? " session=" + sessionId : "")
                    + (details != null && !details.isBlank() ? " " + details : "");
            state.timeline.add(formatTimelineEntry(Instant.now(), entry, null));
            upsert(state, correlationId);
        }
    }

    /** Spawn or executor failed before producing a process. */
    public void onFailed(String correlationId, String phase, @Nullable String error) {
        RunState state = runs.get(correlationId);
        if (state == null) return;
        synchronized (state) {
            if (state.closed) return;
            state.outcome = "failed";
            state.error = error;
            state.completedAt = Instant.now();
            state.timeline.add(formatTimelineEntry(
                    state.completedAt,
                    "FAILED",
                    "phase=" + phase + (error != null ? " error=" + truncate(error, 200) : "")));
            upsert(state, correlationId);
            state.closed = true;
        }
        runs.remove(correlationId, state);
    }

    /** Overlap policy skipped or queued this tick. */
    public void onSkipped(String correlationId, String reason) {
        RunState state = runs.get(correlationId);
        if (state == null) return;
        synchronized (state) {
            if (state.closed) return;
            state.outcome = "skipped_" + reason.toLowerCase().replace(' ', '_');
            state.completedAt = Instant.now();
            state.timeline.add(formatTimelineEntry(state.completedAt, "SKIPPED", "reason=" + reason));
            upsert(state, correlationId);
            state.closed = true;
        }
        runs.remove(correlationId, state);
    }

    /**
     * Non-terminal pause: the spawned process transitioned to
     * {@code BLOCKED} — engine asked the user something via the inbox
     * and is waiting for an answer. For scheduler-spawned processes with
     * a system run-as user this is effectively a stall (nobody is
     * watching that inbox), but we keep the outcome on {@code pending}
     * because the process is technically still alive and could be
     * unblocked via the inbox at any time.
     *
     * <p>Idempotent on repeated BLOCKED→RUNNING→BLOCKED bounces: each
     * transition just appends another timeline entry. The runState
     * survives until a terminal event arrives ({@link #onTerminated},
     * {@link #onFailed}).
     */
    public void onBlocked(String correlationId, @Nullable String details) {
        RunState state = runs.get(correlationId);
        if (state == null) return;
        synchronized (state) {
            if (state.closed) return;
            state.timeline.add(formatTimelineEntry(
                    Instant.now(), "BLOCKED", details != null && !details.isBlank() ? details : "awaiting input"));
            upsert(state, correlationId);
        }
    }

    /** Overlap policy {@code CANCEL_PREVIOUS} stopped a prior run. */
    public void onCancelled(String correlationId, @Nullable String victimProcessId) {
        RunState state = runs.get(correlationId);
        if (state == null) return;
        synchronized (state) {
            if (state.closed) return;
            state.timeline.add(formatTimelineEntry(
                    Instant.now(), "CANCELLED", victimProcessId != null ? "victim=" + victimProcessId : null));
            upsert(state, correlationId);
            // Don't close — the cancel is a pre-spawn step; the new spawn
            // continues and emits its own STARTED next.
        }
    }

    /**
     * Process terminated — write final outcome and durationMs, then drop
     * the in-memory state. Called from
     * {@link UrsaSchedulerProcessTerminationListener} for recipe runs
     * and inline from {@link UrsaSchedulerService} for sync scripts.
     */
    public void onTerminated(String correlationId, String outcome, @Nullable Instant terminatedAt) {
        RunState state = runs.get(correlationId);
        if (state == null) return;
        synchronized (state) {
            if (state.closed) return;
            state.outcome = outcome;
            state.completedAt = terminatedAt != null ? terminatedAt : Instant.now();
            state.timeline.add(formatTimelineEntry(state.completedAt, "TERMINATED", "outcome=" + outcome));
            upsert(state, correlationId);
            state.closed = true;
        }
        runs.remove(correlationId, state);
    }

    /**
     * Path the document was (or will be) written to, given the
     * correlationId. Stable input → stable output, so callers (e.g. the
     * {@code ursascheduler_fire} tool) can include it in their response
     * without consulting the service.
     */
    public static String pathFor(String schedulerName, Instant firedAt, String correlationId) {
        return LOG_FOLDER_PREFIX + schedulerName + "/" + STAMP_FMT.format(firedAt) + "-" + correlationId + ".md";
    }

    // ─── Internals ───

    private void upsert(RunState state, String correlationId) {
        if (state.tenantId == null || state.projectId == null || state.schedulerName == null || state.firedAt == null) {
            log.debug("SchedulerLogService upsert skipped — incomplete state for correlationId={}", correlationId);
            return;
        }
        // Resolve retention per-write (rather than caching on the
        // RunState) so a setting change between TRIGGERED and the
        // termination update takes effect on the same run's final
        // upsert. The cost is one settings cascade lookup per upsert
        // (4 events typically); Mongo lookups are sub-ms and indexed.
        int retentionDays = retentionDaysFor(state.tenantId, state.projectId);
        if (retentionDays < 0) {
            // Logging disabled for this scope — skip the document
            // write entirely. The event-log + metrics still capture
            // the run; the document layer just stays clean.
            log.trace(
                    "SchedulerLogService — write skipped (retention<0) for '{}/{}/{}' run={}",
                    state.tenantId,
                    state.projectId,
                    state.schedulerName,
                    correlationId);
            return;
        }
        String path = pathFor(state.schedulerName, state.firedAt, correlationId);
        String body = renderMarkdown(state, correlationId);
        // retentionDays == 0 → leave expiresAt null so Mongo's TTL
        // monitor never reaps the doc (infinite retention).
        Instant expiresAt = retentionDays == 0
                ? null
                : state.firedAt.plusSeconds(Duration.ofDays(retentionDays).toSeconds());
        try {
            documentService.upsertEphemeralText(
                    state.tenantId,
                    state.projectId,
                    path,
                    /*title*/ "Scheduler '" + state.schedulerName + "' — " + correlationId,
                    List.of("scheduler-log", state.schedulerName),
                    body,
                    /*createdBy*/ "ursascheduler",
                    expiresAt,
                    de.mhus.vance.shared.permission.WriteActor.SYSTEM);
        } catch (RuntimeException ex) {
            // Log upsert never blocks the scheduler — diagnostics shouldn't
            // jeopardise the run itself. The event log retains the
            // authoritative trace if the document write fails.
            log.warn(
                    "SchedulerLogService upsert failed for '{}/{}/{}' run={}: {}",
                    state.tenantId,
                    state.projectId,
                    state.schedulerName,
                    correlationId,
                    ex.toString());
        }
    }

    private String renderMarkdown(RunState state, String correlationId) {
        StringBuilder sb = new StringBuilder();
        sb.append("---\n");
        sb.append("kind: ").append(DOCUMENT_KIND).append('\n');
        sb.append("scheduler: ").append(yamlScalar(state.schedulerName)).append('\n');
        sb.append("correlationId: ").append(correlationId).append('\n');
        sb.append("trigger: ")
                .append(state.trigger == null ? "cron" : state.trigger)
                .append('\n');
        if (state.runAs != null)
            sb.append("runAs: ").append(yamlScalar(state.runAs)).append('\n');
        if (state.sessionId != null)
            sb.append("sessionId: ").append(state.sessionId).append('\n');
        if (state.processId != null)
            sb.append("processId: ").append(state.processId).append('\n');
        sb.append("firedAt: ").append(state.firedAt).append('\n');
        if (state.completedAt != null) {
            sb.append("completedAt: ").append(state.completedAt).append('\n');
            long durationMs = state.firedAt == null
                    ? 0
                    : Duration.between(state.firedAt, state.completedAt).toMillis();
            sb.append("durationMs: ").append(durationMs).append('\n');
        }
        sb.append("outcome: ")
                .append(state.outcome == null ? "pending" : state.outcome)
                .append('\n');
        sb.append("---\n\n");

        sb.append("# Scheduler '")
                .append(state.schedulerName)
                .append("' — ")
                .append(correlationId)
                .append("\n\n");
        sb.append("- **Fired:** ")
                .append(state.firedAt)
                .append(" (")
                .append(state.trigger == null ? "cron" : state.trigger)
                .append(")\n");
        sb.append("- **Outcome:** ").append(state.outcome == null ? "pending" : state.outcome);
        if (state.completedAt != null && state.firedAt != null) {
            long durationMs = Duration.between(state.firedAt, state.completedAt).toMillis();
            sb.append(" (").append(durationMs).append(" ms)");
        }
        sb.append('\n');
        if (state.runAs != null) sb.append("- **RunAs:** ").append(state.runAs).append('\n');
        if (state.processId != null)
            sb.append("- **Process:** ").append(state.processId).append('\n');
        if (state.sessionId != null)
            sb.append("- **Session:** ").append(state.sessionId).append('\n');

        sb.append("\n## Timeline\n\n");
        for (String entry : state.timeline) {
            sb.append("- ").append(entry).append('\n');
        }

        if (state.error != null) {
            sb.append("\n## Error\n\n```\n").append(state.error).append("\n```\n");
        }

        return sb.toString();
    }

    /**
     * Bare-minimum YAML scalar escape — sufficient for the values we
     * actually write (scheduler names, run-as identifiers). Quotes the
     * string when it contains anything that could trip a YAML parser,
     * doubles existing single quotes, otherwise emits as-is.
     */
    private static String yamlScalar(@Nullable String value) {
        if (value == null) return "";
        boolean needsQuote = value.isEmpty()
                || value.contains(":")
                || value.contains("#")
                || value.contains("'")
                || value.contains("\"")
                || value.startsWith(" ")
                || value.endsWith(" ");
        if (!needsQuote) return value;
        return "'" + value.replace("'", "''") + "'";
    }

    private static String formatTimelineEntry(Instant at, String event, @Nullable String details) {
        StringBuilder sb = new StringBuilder();
        sb.append(at).append("  ").append(event);
        if (details != null && !details.isBlank()) sb.append("  ").append(details);
        return sb.toString();
    }

    private static String truncate(String s, int max) {
        if (s.length() <= max) return s;
        return s.substring(0, max - 1) + "…";
    }

    private static String sourceFor(String schedulerName) {
        return UrsaSchedulerSourceKeys.sourceFor(schedulerName);
    }

    // ─── Per-run state holder (in-memory only) ───

    /** Mutable scratch state per correlationId — accumulated by the hook callbacks. */
    private static final class RunState {
        /** Set under the state's monitor by a terminal event; later events of the same run are ignored. */
        boolean closed;

        @Nullable
        String tenantId;

        @Nullable
        String projectId;

        @Nullable
        String schedulerName;

        @Nullable
        String trigger;

        @Nullable
        String runAs;

        @Nullable
        String sessionId;

        @Nullable
        String processId;

        @Nullable
        Instant firedAt;

        @Nullable
        Instant completedAt;

        @Nullable
        String outcome;

        @Nullable
        String error;

        final List<String> timeline = new ArrayList<>();
    }
}
