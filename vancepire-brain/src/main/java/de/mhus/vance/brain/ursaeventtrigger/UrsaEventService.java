package de.mhus.vance.brain.ursaeventtrigger;

import de.mhus.vance.api.action.TriggerAction;
import de.mhus.vance.api.action.TriggerKind;
import de.mhus.vance.api.ursaevents.EventSource;
import de.mhus.vance.brain.action.ActionExecutorRegistry;
import de.mhus.vance.brain.action.ActionOutcome;
import de.mhus.vance.brain.action.ActionResult;
import de.mhus.vance.brain.action.TriggerContext;
import de.mhus.vance.brain.magrathea.MagratheaWorkflowService;
import de.mhus.vance.brain.ursa.UrsaQuotaService;
import de.mhus.vance.brain.ursa.UrsaRateLimiter;
import de.mhus.vance.brain.ursascheduler.SystemSessionResolver;
import de.mhus.vance.shared.metric.MetricService;
import de.mhus.vance.shared.project.ProjectService;
import de.mhus.vance.shared.session.SessionDocument;
import de.mhus.vance.shared.settings.SettingService;
import de.mhus.vance.shared.ursaevents.ResolvedUrsaEvent;
import de.mhus.vance.shared.ursaevents.UrsaEventLoader;
import jakarta.annotation.PreDestroy;
import java.time.Duration;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import lombok.extern.slf4j.Slf4j;
import org.jspecify.annotations.Nullable;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.web.server.ResponseStatusException;

/**
 * Runtime side of the events subsystem: resolves the event in the
 * cascade, checks the HTTP method, performs bearer-token authentication
 * (literal or via setting cascade), and delegates the workflow spawn
 * to {@link MagratheaWorkflowService}.
 *
 * <p>Lives in {@code vance-brain} because (a) it depends on
 * {@code MagratheaWorkflowService} which is brain-only and (b) the brain
 * is the only deployment surface that exposes the {@code /brain/...}
 * REST endpoints.
 */
@Service
@Slf4j
public class UrsaEventService {

    /** Reserved param key under which the request payload is exposed to the workflow. */
    public static final String PAYLOAD_PARAM_KEY = "payload";

    /** Micrometer counter for trigger calls. Tags: {@code event}, {@code outcome}. */
    private static final String METRIC_TRIGGERS = "vance.ursaevents.triggers";

    /** Micrometer timer for successful trigger latency. Tag: {@code event}. */
    private static final String METRIC_TRIGGER_DURATION = "vance.ursaevents.trigger.duration";

    /**
     * Default ceiling for concurrent async script events. High enough that a
     * legitimate burst of webhooks is not throttled, low enough that a flood
     * meets a wall instead of the heap.
     */
    private static final String DEFAULT_ASYNC_MAX_CONCURRENT = "32";

    /** Longest delivery id accepted — real ones are UUIDs or short counters. */
    static final int MAX_DELIVERY_ID_LENGTH = 256;

    private final UrsaEventLoader eventLoader;
    private final SettingService settingService;
    private final MetricService metricService;
    /** Optional — Magrathea is feature-flagged; when off, workflow-events return 503. */
    private final ObjectProvider<MagratheaWorkflowService> workflowServiceProvider;

    private final ActionExecutorRegistry actionExecutorRegistry;
    private final SystemSessionResolver systemSessionResolver;
    /** LLM-facing materialised per-trigger log — see {@link UrsaEventLogService}. */
    private final UrsaEventLogService eventLogService;
    /**
     * Lazy — the locator pulls in the lifecycle and cluster services, and an
     * event trigger must not drag that whole graph into this service's
     * construction.
     */
    private final ObjectProvider<de.mhus.vance.brain.project.ProjectLifecycleService> lifecycleProvider;

    private final ProjectService projectService;
    private final UrsaRateLimiter rateLimiter;
    private final UrsaQuotaService quotaService;
    private final UrsaEventDeliveryCache deliveries;

    /** Calls per minute an event accepts that states no {@code rateLimit}; {@code 0} is no limit. */
    private final int defaultRateLimitPerMinute;

    /**
     * Runs {@code async: true} script events off the request thread.
     *
     * <p>Virtual threads: these tasks are dominated by whatever the script
     * waits on (an LLM call, a document write), so a thread-pool size would
     * cap concurrency without saving anything. The script's own
     * {@code timeoutSeconds} bounds each task.
     */
    private final ExecutorService asyncScriptExecutor = Executors.newThreadPerTaskExecutor(
            Thread.ofVirtual().name("event-async-", 0).factory());

    /**
     * How many async script events may be in flight at once.
     *
     * <p>The thread cost is not the reason — see {@link #asyncScriptExecutor}
     * — the reason is that {@code /brain/{tenant}/event/**} is the one
     * {@code /brain} route without a JWT and, by design, without a rate limit.
     * While the script ran on the request thread the servlet pool was an
     * implicit ceiling; answering immediately removed it, so an
     * {@code auth.public: true} script event with {@code async: true} would
     * otherwise let a caller start work as fast as it can open connections.
     * {@code timeoutSeconds} bounds how long one run takes, never how many
     * there are.
     *
     * <p>{@code null} when {@code vance.events.async.max-concurrent} is
     * {@code 0} — the documented escape hatch for a deployment that puts its
     * own limiter in front.
     */
    private final @Nullable Semaphore asyncScriptSlots;

    /** Configured value behind {@link #asyncScriptSlots}, kept for log messages. */
    private final int asyncMaxConcurrent;

    public UrsaEventService(
            UrsaEventLoader eventLoader,
            SettingService settingService,
            MetricService metricService,
            ObjectProvider<MagratheaWorkflowService> workflowServiceProvider,
            ActionExecutorRegistry actionExecutorRegistry,
            SystemSessionResolver systemSessionResolver,
            UrsaEventLogService eventLogService,
            ObjectProvider<de.mhus.vance.brain.project.ProjectLifecycleService> lifecycleProvider,
            ProjectService projectService,
            UrsaRateLimiter rateLimiter,
            UrsaEventDeliveryCache deliveries,
            UrsaQuotaService quotaService,
            @org.springframework.beans.factory.annotation.Value(
                            "${vance.events.async.max-concurrent:" + DEFAULT_ASYNC_MAX_CONCURRENT + "}")
                    int asyncMaxConcurrent,
            @org.springframework.beans.factory.annotation.Value("${vance.events.rate-limit-per-minute:120}")
                    int defaultRateLimitPerMinute) {
        this.rateLimiter = rateLimiter;
        this.quotaService = quotaService;
        this.deliveries = deliveries;
        this.defaultRateLimitPerMinute = defaultRateLimitPerMinute;
        // The default lives in DEFAULT_ASYNC_MAX_CONCURRENT so the number is
        // stated once; 0 disables the ceiling.
        this.eventLoader = eventLoader;
        this.settingService = settingService;
        this.metricService = metricService;
        this.workflowServiceProvider = workflowServiceProvider;
        this.actionExecutorRegistry = actionExecutorRegistry;
        this.systemSessionResolver = systemSessionResolver;
        this.eventLogService = eventLogService;
        this.lifecycleProvider = lifecycleProvider;
        this.projectService = projectService;
        this.asyncMaxConcurrent = asyncMaxConcurrent;
        this.asyncScriptSlots = asyncMaxConcurrent > 0 ? new Semaphore(asyncMaxConcurrent) : null;
        if (this.asyncScriptSlots == null) {
            log.warn(
                    "vance.events.async.max-concurrent={} — async script events are unbounded; "
                            + "the event endpoint carries no JWT and no rate limit",
                    asyncMaxConcurrent);
        }
    }

    /**
     * Cap on the output rendered into the per-trigger log document.
     * A script may return arbitrarily much; the log is a diagnostic, not
     * a data sink.
     */
    private static final int LOG_OUTPUT_MAX_CHARS = 2000;

    /**
     * Outcome of a successful event trigger. For backwards-compat the
     * field names carry the workflow nomenclature but apply to any
     * trigger variant: {@code workflowName} is the workflow/recipe name
     * or a {@code script:<path>} sentinel; {@code workflowRunId} is the
     * workflowRunId, processId, or {@code null} for script-runs.
     *
     * <p>{@code correlationId} is the {@code evt_<uuid>} identifier
     * minted by the trigger entry-point and used as the suffix of the
     * matching {@link UrsaEventLogService} document. Callers (tools,
     * controller) can echo it back so the model / UI can read the
     * per-trigger log without listing the folder.
     *
     * <p>{@code output} carries what the action produced when it ran to
     * completion — today that is a script's return value, mapped by
     * {@code ScriptOutcomeMapper}. It is {@code null} for spawns and for
     * {@code async: true} runs, where by definition nothing has been
     * produced yet. Exactly one of {@code workflowRunId} and
     * {@code output} is meaningful per trigger, mirroring
     * {@code ActionResult.scheduled} vs {@code ActionResult.success}.
     */
    public record UrsaEventTriggerResult(
            String workflowName,
            @Nullable String workflowRunId,
            @Nullable Map<String, Object> output,
            String correlationId,
            Instant firedAt) {}

    /**
     * Trigger flow:
     * <ol>
     *   <li>resolve event via cascade ({@code project → _tenant}) → 404</li>
     *   <li>{@code enabled: false} or method-not-allowed → 404 (don't leak existence)</li>
     *   <li>bearer auth check (when {@code auth:} block configured) → 401</li>
     *   <li>{@link MagratheaWorkflowService#start} (start fails → 502 / 400)</li>
     * </ol>
     *
     * <p>{@code payload} is nested under {@link #PAYLOAD_PARAM_KEY} in
     * the params handed to the workflow — see {@code specification/public/events.md} §4.
     */
    public UrsaEventTriggerResult trigger(
            String tenantId,
            String projectId,
            String eventName,
            String httpMethod,
            @Nullable String bearerToken,
            @Nullable Object payload) {
        return trigger(tenantId, projectId, eventName, httpMethod, bearerToken, payload, /*webhook*/ null);
    }

    /**
     * The request as it came in, for the checks that need the bytes and not the parsed payload: a provider's
     * signature covers the body exactly as sent.
     *
     * @param body   the raw request body ({@code GET}: empty)
     * @param header reads a request header, {@code null} when absent
     */
    public record WebhookRequest(byte[] body, java.util.function.Function<String, @Nullable String> header) {}

    /**
     * Whether {@code event} is one of the project's events that do not fit into the tenant's count quota. Only
     * the project's own events count and can be over it; events inherited from {@code _tenant} always run.
     */
    private boolean overQuota(String tenantId, String projectId, ResolvedUrsaEvent event) {
        if (event.source() != EventSource.PROJECT) return false;
        return quotaService.isOverQuota(
                tenantId,
                projectId,
                UrsaQuotaService.Kind.EVENT,
                event.name(),
                () -> quotaCandidates(eventLoader.listAll(tenantId, projectId)));
    }

    /** The project's own, enabled events — what counts toward the quota. */
    public static List<UrsaQuotaService.Candidate> quotaCandidates(List<ResolvedUrsaEvent> events) {
        return events.stream()
                .filter(ev -> ev.enabled() && ev.source() == EventSource.PROJECT)
                .map(ev -> new UrsaQuotaService.Candidate(ev.name(), ev.createdAt()))
                .toList();
    }

    /**
     * A call the event's rate limit turned away. A {@code 429} carrying {@code Retry-After}, so a provider that
     * honours it backs off instead of hammering.
     */
    static final class RateLimitedException extends ResponseStatusException {
        private final Duration retryAfter;

        RateLimitedException(String reason, Duration retryAfter) {
            super(HttpStatus.TOO_MANY_REQUESTS, reason);
            this.retryAfter = retryAfter;
        }

        @Override
        public org.springframework.http.HttpHeaders getHeaders() {
            org.springframework.http.HttpHeaders headers = new org.springframework.http.HttpHeaders();
            headers.set(org.springframework.http.HttpHeaders.RETRY_AFTER, Long.toString(retryAfter.toSeconds()));
            return headers;
        }
    }

    /**
     * @param webhook the request as received, for signature and delivery-id checks; {@code null} when the caller
     *        has no such request (a test) — an event that demands a signature then refuses it
     */
    public UrsaEventTriggerResult trigger(
            String tenantId,
            String projectId,
            String eventName,
            String httpMethod,
            @Nullable String bearerToken,
            @Nullable Object payload,
            @Nullable WebhookRequest webhook) {
        long startNanos = System.nanoTime();
        Instant firedAt = Instant.now();
        String correlationId = UrsaEventLogService.TriggerOutcome.mintCorrelationId();
        // Tracking state for the per-trigger log document — set in
        // each branch, written to a document in the finally block
        // unless the event is unknown (skipLog) to avoid arbitrary-
        // webhook-spam pollution of the document layer.
        String outcome = "incomplete";
        String runAs = null;
        String targetName = null;
        String spawnedId = null;
        String outputSummary = null;
        String errorMessage = null;
        boolean skipLog = false;
        // A delivery id this request claimed; released if the request fails, so a retry is a fresh try.
        String claimedDelivery = null;
        UrsaEventDeliveryCache.Claim deliveryClaim = null;
        boolean delivered = false;

        try {
            ResolvedUrsaEvent event;
            try {
                event = eventLoader.load(tenantId, projectId, eventName).orElse(null);
            } catch (RuntimeException ex) {
                countOutcome(eventName, "bad_payload");
                outcome = "bad_payload";
                errorMessage = ex.getMessage();
                throw ex;
            }
            if (event == null) {
                countOutcome(eventName, "not_found");
                outcome = "not_found";
                skipLog = true;
                throw new ResponseStatusException(HttpStatus.NOT_FOUND, "Event '" + eventName + "' not found");
            }
            runAs = event.effectiveRunAs();

            if (!event.enabled()) {
                // Treat disabled events as 404 — don't leak that the event
                // exists. Caller can flip `enabled: true` in the YAML to re-enable.
                log.debug("Event '{}/{}/{}' disabled — returning 404", tenantId, projectId, eventName);
                countOutcome(eventName, "disabled");
                outcome = "disabled";
                throw new ResponseStatusException(HttpStatus.NOT_FOUND, "Event '" + eventName + "' not found");
            }

            if (overQuota(tenantId, projectId, event)) {
                // Like a disabled event: not run, and not announced to a caller that has not proved who it is.
                // The config stays enabled in its document; it is only past the tenant's count quota.
                log.debug(
                        "Event '{}/{}/{}' over the project's event quota — returning 404",
                        tenantId,
                        projectId,
                        eventName);
                countOutcome(eventName, "over_quota");
                outcome = "over_quota";
                errorMessage = "the project has more active events than its quota of "
                        + quotaService.maxActive(tenantId, UrsaQuotaService.Kind.EVENT);
                throw new ResponseStatusException(HttpStatus.NOT_FOUND, "Event '" + eventName + "' not found");
            }

            if (!event.acceptsMethod(httpMethod)) {
                countOutcome(eventName, "method_not_allowed");
                outcome = "method_not_allowed";
                errorMessage = "method " + httpMethod + " not in " + event.methods();
                throw new ResponseStatusException(
                        HttpStatus.METHOD_NOT_ALLOWED, "Event '" + eventName + "' does not accept " + httpMethod);
            }

            if (event.signature() != null) {
                // The provider's signature is the authentication.
                String secret = resolveSignatureSecret(tenantId, projectId, event);
                if (secret == null || secret.isBlank()) {
                    countOutcome(eventName, "auth_misconfigured");
                    outcome = "auth_misconfigured";
                    errorMessage = "secretSetting '" + event.signature().secretSettingKey() + "' unresolved";
                    throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "Event auth is misconfigured");
                }
                java.util.Optional<String> refusal = webhook == null
                        ? java.util.Optional.of("no request body to check")
                        : WebhookSignatureVerifier.refusal(
                                event.signature(), secret, webhook.body(), webhook.header(), Instant.now());
                if (refusal.isPresent()) {
                    RateLimitedException flood = refusedFlood(tenantId, projectId, event);
                    if (flood != null) {
                        countOutcome(eventName, "rate_limited");
                        outcome = "rate_limited";
                        skipLog = true;
                        errorMessage = "too many refused calls";
                        throw flood;
                    }
                    countOutcome(eventName, "unauthorized");
                    outcome = "unauthorized";
                    errorMessage = "signature refused: " + refusal.get();
                    throw new ResponseStatusException(HttpStatus.UNAUTHORIZED, "Invalid or missing signature");
                }
            }

            if (event.requiresAuth()) {
                String expected = resolveExpectedToken(tenantId, projectId, event);
                if (expected == null || expected.isBlank()) {
                    log.warn(
                            "Event '{}/{}/{}' requires auth but token is unresolved " + "(setting '{}' empty)",
                            tenantId,
                            projectId,
                            eventName,
                            event.tokenSettingKey());
                    countOutcome(eventName, "auth_misconfigured");
                    outcome = "auth_misconfigured";
                    errorMessage = "tokenSettingKey '" + event.tokenSettingKey() + "' unresolved";
                    throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "Event auth is misconfigured");
                }
                if (!constantTimeEquals(expected, bearerToken)) {
                    RateLimitedException flood = refusedFlood(tenantId, projectId, event);
                    if (flood != null) {
                        countOutcome(eventName, "rate_limited");
                        outcome = "rate_limited";
                        skipLog = true;
                        errorMessage = "too many refused calls";
                        throw flood;
                    }
                    countOutcome(eventName, "unauthorized");
                    outcome = "unauthorized";
                    errorMessage = "bearer token mismatch";
                    throw new ResponseStatusException(HttpStatus.UNAUTHORIZED, "Invalid or missing bearer token");
                }
            }

            {
                // Charged only after the caller has proved who it is: the shared bucket is the provider's own
                // budget, so a stranger's junk (which never gets this far) cannot use it up. Counted on the server
                // that received the request — which protects that server and spares the forward — and again on the
                // owning server: a project has one owner, so there the limit is exact whatever number of servers the
                // requests came in through. Keyed on the event's normalised name, not the URL's spelling.
                int limit = event.rateLimitPerMinute() != null ? event.rateLimitPerMinute() : defaultRateLimitPerMinute;
                java.util.Optional<Duration> wait = rateLimiter.refusal(eventKey(tenantId, projectId, event), limit);
                if (wait.isPresent()) {
                    countOutcome(eventName, "rate_limited");
                    outcome = "rate_limited";
                    skipLog = true;
                    errorMessage = "more than " + limit + " calls per minute";
                    throw new RateLimitedException("Event '" + eventName + "' is called too often", wait.get());
                }
            }

            // The delivery id is looked at only now, after the caller has proved who it is (bearer, signature or an
            // event that is deliberately open) and passed the rate limit: a stranger cannot make us remember ids.
            String deliveryId = deliveryIdOf(event, webhook);
            if (deliveryId != null && deliveryId.length() > MAX_DELIVERY_ID_LENGTH) {
                // A caller picks the id, so a huge one would be memory it gets us to hold.
                countOutcome(eventName, "bad_delivery_id");
                outcome = "bad_delivery_id";
                skipLog = true;
                throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Delivery id is too long");
            }
            if (deliveryId != null && !deliveryId.isBlank()) {
                String trimmedDeliveryId = deliveryId.trim();
                String key = eventKey(tenantId, projectId, event) + "/" + trimmedDeliveryId;
                UrsaEventDeliveryCache.Claim claim = deliveries.claim(key);
                if (!claim.first()) {
                    if (claim.inFlight()) {
                        countOutcome(eventName, "duplicate_in_flight");
                        outcome = "duplicate_in_flight";
                        skipLog = true;
                        throw new ResponseStatusException(
                                HttpStatus.CONFLICT, "Delivery '" + trimmedDeliveryId + "' is being handled");
                    }
                    // Seen and answered: same answer, no second run.
                    countOutcome(eventName, "duplicate");
                    outcome = "duplicate";
                    skipLog = true;
                    return claim.delivery().result();
                }
                claimedDelivery = key;
                // Remembered at the two places the request ends in success, below.
                deliveryClaim = claim;
            }

            if (!projectWantsToRun(tenantId, projectId)) {
                // An event is a machine trigger: it never starts a project. An idle
                // project is idle because its users stayed away, a suspended one
                // because somebody stopped it, and only a person opening it ends
                // that. Answered after the authentication above, so a stranger
                // learns nothing about the project's state.
                countOutcome(eventName, "project_stopped");
                outcome = "project_stopped";
                errorMessage = "project is not running";
                throw new ResponseStatusException(
                        HttpStatus.SERVICE_UNAVAILABLE, "Project '" + projectId + "' is not running");
            }
            bringUp(tenantId, projectId, eventName);

            LogIdentity logIdentity =
                    new LogIdentity(UrsaEventLogService.TriggerSource.PUBLIC, httpMethod, /*triggeredBy*/ null);
            // An async script dispatch writes its own log when it finishes,
            // with this same correlationId — writing here too would race it.
            skipLog = asyncDispatch(event);

            UrsaEventTriggerResult result;
            try {
                result = executeAction(
                        tenantId, projectId, eventName, event, payload, correlationId, firedAt, logIdentity);
            } catch (ResponseStatusException ex) {
                // executeAction already tagged the metric outcome; copy
                // it into our log tracking so the document mirrors the
                // metric vocab. The failure happened before dispatch, so
                // this side owns the log again — except for a throttled
                // dispatch, where a document per rejection would make the
                // flood control an amplifier (same reasoning as not_found).
                skipLog = isThrottled(ex);
                outcome = mapResponseStatusToOutcome(ex);
                errorMessage = ex.getReason();
                throw ex;
            }
            countOutcome(eventName, "success");
            metricService
                    .timer(METRIC_TRIGGER_DURATION, "event", eventName)
                    .record(Duration.ofNanos(System.nanoTime() - startNanos));
            log.info(
                    "Event '{}/{}/{}' fired target='{}' spawnedId='{}'",
                    tenantId,
                    projectId,
                    eventName,
                    result.workflowName(),
                    result.workflowRunId());
            outcome = "success";
            targetName = result.workflowName();
            spawnedId = result.workflowRunId();
            outputSummary = summariseOutput(result.output(), event.outputVisibleToAgents());
            // Same rule as triggerAdmin, same reason: the caller did not authenticate. `auth.public: true` plus
            // `runAs:` is exactly that combination on the webhook surface — withholding from the agent in the
            // project while handing the privileged script's return value to an anonymous caller would have the
            // control backwards. An authenticated webhook is unaffected, as specification/public/events.md §8b
            // states. Redacted before it is remembered, so a repeated delivery gets the same answer, not more.
            UrsaEventTriggerResult answer = !event.authenticated() && !event.outputVisibleToAgents()
                    ? new UrsaEventTriggerResult(
                            result.workflowName(),
                            result.workflowRunId(),
                            /*output*/ null,
                            result.correlationId(),
                            result.firedAt())
                    : result;
            if (deliveryClaim != null) {
                deliveries.complete(deliveryClaim, answer);
                delivered = true;
            }
            return answer;
        } finally {
            if (claimedDelivery != null && !delivered) {
                deliveries.release(claimedDelivery);
            }
            if (!skipLog) {
                long durationMs =
                        Duration.ofNanos(System.nanoTime() - startNanos).toMillis();
                eventLogService.record(
                        correlationId,
                        new UrsaEventLogService.TriggerOutcome(
                                tenantId,
                                projectId,
                                eventName,
                                UrsaEventLogService.TriggerSource.PUBLIC,
                                httpMethod, /*triggeredBy*/
                                null,
                                firedAt,
                                durationMs,
                                outcome,
                                targetName,
                                spawnedId,
                                runAs,
                                /*payloadContentType*/ null,
                                /*payloadSizeBytes*/ -1,
                                outputSummary,
                                errorMessage));
            }
        }
    }

    /**
     * Build the {@link TriggerAction}, route it via
     * {@link ActionExecutorRegistry}, and translate the result to a
     * {@link UrsaEventTriggerResult} or an {@link HttpStatus} error. Used by
     * both {@link #trigger} and {@link #triggerAdmin}.
     */
    private UrsaEventTriggerResult executeAction(
            String tenantId,
            String projectId,
            String eventName,
            ResolvedUrsaEvent event,
            @Nullable Object payload,
            String correlationId,
            Instant firedAt,
            LogIdentity logIdentity) {

        Map<String, Object> mergedParams = new LinkedHashMap<>(event.params());
        if (payload != null) {
            mergedParams.put(PAYLOAD_PARAM_KEY, payload);
        }

        TriggerAction action;
        try {
            action = event.toTriggerAction(mergedParams);
        } catch (RuntimeException ex) {
            log.warn("Event '{}/{}/{}' action build failed: {}", tenantId, projectId, eventName, ex.toString());
            countOutcome(eventName, "bad_payload");
            throw new ResponseStatusException(
                    HttpStatus.INTERNAL_SERVER_ERROR, "Event action build failed: " + ex.getMessage(), ex);
        }

        // Workflow-trigger requires Magrathea — keep the 503 semantics.
        if (action instanceof TriggerAction.Workflow && workflowServiceProvider.getIfAvailable() == null) {
            log.warn(
                    "Event '{}/{}/{}' wants workflow '{}' but Magrathea is not active "
                            + "(vance.services.magrathea=false)",
                    tenantId,
                    projectId,
                    eventName,
                    event.workflow());
            countOutcome(eventName, "magrathea_unavailable");
            throw new ResponseStatusException(
                    HttpStatus.SERVICE_UNAVAILABLE, "Magrathea workflow subsystem is not active");
        }

        // Recipe-trigger needs a system session — same pattern as the
        // scheduler. The session resolver tags it with the event name.
        TriggerContext context;
        if (action instanceof TriggerAction.Recipe) {
            String runAs = event.effectiveRunAs();
            if (runAs == null) {
                countOutcome(eventName, "bad_payload");
                throw new ResponseStatusException(
                        HttpStatus.INTERNAL_SERVER_ERROR,
                        "Event '" + eventName + "' has no runAs (set 'runAs:' or document createdBy)");
            }
            SessionDocument session = systemSessionResolver.resolve(tenantId, projectId, "event_" + eventName, runAs);
            context = TriggerContext.sessioned(
                    tenantId,
                    projectId,
                    event.effectiveRunAs(),
                    correlationId,
                    "event:" + eventName,
                    session.getSessionId(),
                    /*parentProcessId*/ null);
        } else {
            context = TriggerContext.standalone(
                    tenantId,
                    projectId,
                    event.effectiveRunAs(),
                    correlationId,
                    "event:" + eventName,
                    /*parentProcessId*/ null);
        }

        if (asyncDispatch(event)) {
            dispatchAsync(
                    tenantId,
                    projectId,
                    eventName,
                    action,
                    context,
                    correlationId,
                    firedAt,
                    logIdentity,
                    event.effectiveRunAs(),
                    event.outputVisibleToAgents());
            return new UrsaEventTriggerResult(
                    targetNameOf(action, eventName), /*spawnedId*/ null, /*output*/ null, correlationId, firedAt);
        }

        ActionResult result;
        try {
            result = actionExecutorRegistry.execute(action, context, TriggerKind.EVENT);
        } catch (RuntimeException ex) {
            log.warn("Event '{}/{}/{}' executor dispatch failed: {}", tenantId, projectId, eventName, ex.toString());
            countOutcome(eventName, "spawn_failed");
            throw new ResponseStatusException(HttpStatus.BAD_GATEWAY, "Event dispatch failed: " + ex.getMessage(), ex);
        }
        if (result.outcome().isFailure()) {
            HttpStatus mapped =
                    result.outcome() == ActionOutcome.PERMISSION_ERROR ? HttpStatus.FORBIDDEN : HttpStatus.BAD_GATEWAY;
            countOutcome(eventName, "spawn_failed");
            throw new ResponseStatusException(
                    mapped,
                    "Event execution failed: "
                            + (result.errorMessage() == null ? result.outcome().name() : result.errorMessage()));
        }

        String targetName = targetNameOf(action, eventName);
        return new UrsaEventTriggerResult(targetName, result.spawnedId(), result.output(), correlationId, firedAt);
    }

    /**
     * The fixed answer the event declares for its caller ({@code reply:}), if any. Read on the server that took the
     * request, not on the owning server: it is static configuration that every server sees, and answering here keeps
     * a forwarded request and a replayed delivery on the same footing. Call it only after {@code trigger}
     * succeeded — an unknown event has been refused by then.
     */
    public java.util.Optional<de.mhus.vance.shared.ursaevents.WebhookReplySpec> replyOf(
            String tenantId, String projectId, String eventName) {
        return eventLoader.load(tenantId, projectId, eventName).map(ResolvedUrsaEvent::reply);
    }

    private static String targetNameOf(TriggerAction action, String eventName) {
        if (action instanceof TriggerAction.Recipe r) return r.recipe();
        if (action instanceof TriggerAction.Workflow w) return w.workflow();
        if (action instanceof TriggerAction.Script s) return "script:" + s.path();
        return eventName;
    }

    /**
     * {@code true} when this event is dispatched off-thread and therefore
     * owns its own log write.
     *
     * <p>Only scripts qualify: a recipe or workflow spawn already returns
     * immediately and its log is written by the caller's {@code finally}
     * as before. Nothing about those changes.
     */
    static boolean asyncDispatch(ResolvedUrsaEvent event) {
        return event.script() != null && event.resolvedAsync();
    }

    /**
     * Runs a script event off-thread and writes the log when it finishes.
     *
     * <p>The caller returns immediately without an output and skips its own
     * log write, so the single log document is written once, by this task,
     * with the same correlationId — the {@code logPath} the caller was
     * handed stays correct, it just materialises a moment later.
     *
     * <p>Safe to move off the request thread because everything the
     * executor needs travels in its arguments: identity is in the
     * {@link TriggerContext}, not in a thread-bound holder.
     *
     * <p>Admission first: a slot is taken on the calling thread and released
     * by the task. No slot means the trigger is <b>rejected</b> with 429
     * rather than queued — a queue behind an unauthenticated endpoint only
     * moves the flood from the CPU to the heap, and a webhook caller that is
     * told "not now" can retry, while one that is silently enqueued cannot
     * tell an accepted run from a dropped one. See {@link #asyncScriptSlots}.
     */
    private void dispatchAsync(
            String tenantId,
            String projectId,
            String eventName,
            TriggerAction action,
            TriggerContext context,
            String correlationId,
            Instant firedAt,
            LogIdentity logIdentity,
            @Nullable String runAs,
            boolean outputVisible) {

        Semaphore slots = asyncScriptSlots;
        if (slots != null && !slots.tryAcquire()) {
            log.warn(
                    "Async event '{}/{}/{}' rejected — all {} async slots are in use",
                    tenantId,
                    projectId,
                    eventName,
                    asyncMaxConcurrent);
            countOutcome(eventName, "throttled");
            throw new ResponseStatusException(
                    HttpStatus.TOO_MANY_REQUESTS, "Too many async event scripts are already running");
        }

        long startNanos = System.nanoTime();
        try {
            asyncScriptExecutor.submit(() -> {
                try {
                    runAsyncAction(
                            tenantId,
                            projectId,
                            eventName,
                            action,
                            context,
                            correlationId,
                            firedAt,
                            logIdentity,
                            runAs,
                            outputVisible,
                            startNanos);
                } finally {
                    if (slots != null) slots.release();
                }
            });
        } catch (RuntimeException | Error ex) {
            // submit() never ran the task, so nothing will release the slot.
            if (slots != null) slots.release();
            throw ex;
        }
    }

    /** Body of an async dispatch — see {@link #dispatchAsync}. */
    private void runAsyncAction(
            String tenantId,
            String projectId,
            String eventName,
            TriggerAction action,
            TriggerContext context,
            String correlationId,
            Instant firedAt,
            LogIdentity logIdentity,
            @Nullable String runAs,
            boolean outputVisible,
            long startNanos) {
        String outcome;
        String errorMessage = null;
        Map<String, Object> output = null;
        try {
            ActionResult result = actionExecutorRegistry.execute(action, context, TriggerKind.EVENT);
            if (result.outcome().isFailure()) {
                outcome = "spawn_failed";
                errorMessage = result.errorMessage() == null ? result.outcome().name() : result.errorMessage();
            } else {
                outcome = "success";
                output = result.output();
            }
        } catch (RuntimeException ex) {
            outcome = "spawn_failed";
            errorMessage = ex.toString();
            log.warn("Async event '{}/{}/{}' failed: {}", tenantId, projectId, eventName, ex.toString());
        }
        // Deliberately no metric here: the dispatch was already counted
        // as a success by the caller, and counting again would make the
        // per-event totals mean two different things at once.
        long durationMs = Duration.ofNanos(System.nanoTime() - startNanos).toMillis();
        eventLogService.record(
                correlationId,
                new UrsaEventLogService.TriggerOutcome(
                        tenantId,
                        projectId,
                        eventName,
                        logIdentity.source(),
                        logIdentity.httpMethod(),
                        logIdentity.triggeredBy(),
                        firedAt,
                        durationMs,
                        outcome,
                        targetNameOf(action, eventName), /*spawnedId*/
                        null,
                        runAs,
                        /*payloadContentType*/ null, /*payloadSizeBytes*/
                        -1,
                        summariseOutput(output, outputVisible),
                        errorMessage));
    }

    /** Which trigger surface a log entry belongs to. */
    private record LogIdentity(
            UrsaEventLogService.TriggerSource source,
            @Nullable String httpMethod,
            @Nullable String triggeredBy) {}

    /**
     * Admin/UI variant of {@link #trigger}: skips the bearer-token and
     * HTTP-method check, but still enforces existence + {@code enabled:}.
     *
     * <p>Intended for the JWT-authenticated REST surface used by the
     * insights editor — the caller already proved tenant/project
     * privilege via the {@code BrainAccessFilter}, so demanding the
     * event's bearer token would just force operators to copy secrets
     * into the UI. {@code methods:} is intentionally ignored here: an
     * event with {@code methods: [POST]} can still be "test-fired" from
     * the admin UI without manual reconfiguration.
     */
    public UrsaEventTriggerResult triggerAdmin(
            String tenantId,
            String projectId,
            String eventName,
            @Nullable Object payload,
            @Nullable String triggeredBy) {
        long startNanos = System.nanoTime();
        Instant firedAt = Instant.now();
        String correlationId = UrsaEventLogService.TriggerOutcome.mintCorrelationId();
        // Same tracking pattern as the public trigger() above — set in
        // every branch, written once in the finally.
        String outcome = "incomplete";
        String runAs = null;
        String targetName = null;
        String spawnedId = null;
        String outputSummary = null;
        String errorMessage = null;
        boolean skipLog = false;

        try {
            ResolvedUrsaEvent event =
                    eventLoader.load(tenantId, projectId, eventName).orElse(null);
            if (event == null) {
                countOutcomeAdmin(eventName, "not_found");
                outcome = "not_found";
                skipLog = true;
                throw new ResponseStatusException(HttpStatus.NOT_FOUND, "Event '" + eventName + "' not found");
            }
            runAs = event.effectiveRunAs();

            if (!event.enabled()) {
                countOutcomeAdmin(eventName, "disabled");
                outcome = "disabled";
                errorMessage = "event is disabled";
                throw new ResponseStatusException(
                        HttpStatus.CONFLICT, "Event '" + eventName + "' is disabled — flip enabled: true to trigger");
            }

            LogIdentity logIdentity =
                    new LogIdentity(UrsaEventLogService.TriggerSource.ADMIN, /*httpMethod*/ null, triggeredBy);
            skipLog = asyncDispatch(event);

            UrsaEventTriggerResult result;
            try {
                result = executeAction(
                        tenantId, projectId, eventName, event, payload, correlationId, firedAt, logIdentity);
            } catch (ResponseStatusException ex) {
                // Re-tag the metric outcome under the admin source.
                skipLog = isThrottled(ex);
                countOutcomeAdmin(eventName, mapResponseStatusToOutcome(ex));
                outcome = mapResponseStatusToOutcome(ex);
                errorMessage = ex.getReason();
                throw ex;
            }
            countOutcomeAdmin(eventName, "success");
            metricService
                    .timer(METRIC_TRIGGER_DURATION, "event", eventName)
                    .record(Duration.ofNanos(System.nanoTime() - startNanos));
            log.info(
                    "Admin event '{}/{}/{}' fired target='{}' spawnedId='{}' triggeredBy='{}'",
                    tenantId,
                    projectId,
                    eventName,
                    result.workflowName(),
                    result.workflowRunId(),
                    triggeredBy);
            outcome = "success";
            targetName = result.workflowName();
            spawnedId = result.workflowRunId();
            outputSummary = summariseOutput(result.output(), event.outputVisibleToAgents());
            if (!event.outputVisibleToAgents()) {
                // This is the surface that skips the bearer check — the
                // caller never proved anything. Withholding happens here
                // rather than in the tool so the admin REST test-fire is
                // covered by the same rule.
                return new UrsaEventTriggerResult(
                        result.workflowName(),
                        result.workflowRunId(),
                        /*output*/ null,
                        result.correlationId(),
                        result.firedAt());
            }
            return result;
        } finally {
            if (!skipLog) {
                long durationMs =
                        Duration.ofNanos(System.nanoTime() - startNanos).toMillis();
                eventLogService.record(
                        correlationId,
                        new UrsaEventLogService.TriggerOutcome(
                                tenantId,
                                projectId,
                                eventName,
                                UrsaEventLogService.TriggerSource.ADMIN,
                                /*httpMethod*/ null,
                                triggeredBy,
                                firedAt,
                                durationMs,
                                outcome,
                                targetName,
                                spawnedId,
                                runAs,
                                /*payloadContentType*/ null,
                                /*payloadSizeBytes*/ -1,
                                outputSummary,
                                errorMessage));
            }
        }
    }

    /**
     * Renders an action's output for the log document, truncated.
     *
     * <p>Truncation is marked rather than silent — a log entry that looks
     * complete but is not is worse than one that says where it stopped.
     */
    static @Nullable String summariseOutput(@Nullable Map<String, Object> output, boolean visible) {
        if (output == null || output.isEmpty()) {
            return null;
        }
        if (!visible) {
            // The log document lives in the project's document layer, so
            // its audience is every agent that can read documents there —
            // not the caller who triggered it. Writing the output here
            // while withholding it from event_fire would make that control
            // decorative: the same agent would just read the log instead.
            // Record that something was produced, not what.
            return "[withheld — outputToAgents: false]";
        }
        String rendered = String.valueOf(output);
        if (rendered.length() <= LOG_OUTPUT_MAX_CHARS) {
            return rendered;
        }
        return rendered.substring(0, LOG_OUTPUT_MAX_CHARS) + "… [truncated, " + rendered.length() + " chars total]";
    }

    @PreDestroy
    void shutdown() {
        asyncScriptExecutor.shutdown();
        try {
            if (!asyncScriptExecutor.awaitTermination(10, TimeUnit.SECONDS)) {
                asyncScriptExecutor.shutdownNow();
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            asyncScriptExecutor.shutdownNow();
        }
    }

    /** A rejected async dispatch — see the {@code skipLog} handling above. */
    private static boolean isThrottled(ResponseStatusException ex) {
        return ex.getStatusCode().value() == HttpStatus.TOO_MANY_REQUESTS.value();
    }

    private static String mapResponseStatusToOutcome(ResponseStatusException ex) {
        int code = ex.getStatusCode().value();
        if (code == 429) return "throttled";
        if (code == 503) return "magrathea_unavailable";
        if (code == 502) return "spawn_failed";
        if (code == 403) return "permission_denied";
        if (code == 500) return "bad_payload";
        return "failed";
    }

    /**
     * Increments {@link #METRIC_TRIGGERS} with the public-trigger
     * source tag — distinguishes external webhook calls from admin
     * triggers in the same counter family.
     */
    private static String eventKey(String tenantId, String projectId, ResolvedUrsaEvent event) {
        return tenantId + "/" + projectId + "/" + event.name();
    }

    /**
     * A refused call (wrong token or signature) draws on its own bucket, so a flood of them is turned away with
     * {@code 429} without ever touching the bucket the provider's genuine deliveries use.
     *
     * @return the exception to throw when the flood limit is reached, otherwise {@code null}
     */
    private @Nullable RateLimitedException refusedFlood(String tenantId, String projectId, ResolvedUrsaEvent event) {
        int limit = event.rateLimitPerMinute() != null ? event.rateLimitPerMinute() : defaultRateLimitPerMinute;
        java.util.Optional<Duration> wait =
                rateLimiter.refusal(eventKey(tenantId, projectId, event) + "/refused", limit);
        return wait.map(w -> new RateLimitedException("Event '" + event.name() + "' is called too often", w))
                .orElse(null);
    }

    private void countOutcome(String eventName, String outcome) {
        metricService
                .counter(METRIC_TRIGGERS, "event", eventName, "source", "public", "outcome", outcome)
                .increment();
    }

    /** Admin-trigger variant of {@link #countOutcome}. */
    private void countOutcomeAdmin(String eventName, String outcome) {
        metricService
                .counter(METRIC_TRIGGERS, "event", eventName, "source", "admin", "outcome", outcome)
                .increment();
    }

    /** The provider's delivery id for this request: the header the event names. */
    private static @Nullable String deliveryIdOf(ResolvedUrsaEvent event, @Nullable WebhookRequest webhook) {
        if (event.idempotencyHeader() == null || webhook == null) return null;
        return webhook.header().apply(event.idempotencyHeader());
    }

    /** The shared secret of the provider's signature: a password setting, else a plain one, cascade project → tenant. */
    private @Nullable String resolveSignatureSecret(String tenantId, String projectId, ResolvedUrsaEvent event) {
        String key = event.signature().secretSettingKey();
        String secret = settingService.getDecryptedPasswordCascade(tenantId, projectId, /*thinkProcessId*/ null, key);
        if (secret != null && !secret.isBlank()) return secret;
        return settingService.getStringValueCascade(tenantId, projectId, /*thinkProcessId*/ null, key);
    }

    private @Nullable String resolveExpectedToken(String tenantId, String projectId, ResolvedUrsaEvent event) {
        if (event.tokenLiteral() != null) return event.tokenLiteral();
        if (event.tokenSettingKey() != null) {
            // Setting cascade: project → _tenant. No think-process scope
            // here — events fire ahead of any process and aren't
            // process-scoped. A token kept as a password setting is stored
            // encrypted and has to be decrypted to be compared; one kept as
            // plain text is read as it is — the same order the signature
            // secret is resolved in.
            String key = event.tokenSettingKey();
            String secret =
                    settingService.getDecryptedPasswordCascade(tenantId, projectId, /*thinkProcessId*/ null, key);
            if (secret != null && !secret.isBlank()) return secret;
            return settingService.getStringValueCascade(tenantId, projectId, /*thinkProcessId*/ null, key);
        }
        return null;
    }

    /**
     * Length-independent constant-time comparison. Protects against
     * timing attacks on the bearer-token check.
     */
    /**
     * Whether the project's desired state is one an event may run in: it wants to
     * run. The homeless tenant project and an unknown project answer {@code true}
     * — they have no state to respect, and the existing paths report them.
     */
    private boolean projectWantsToRun(String tenantId, String projectId) {
        if (ProjectService.isHomeless(projectId)) return true;
        return projectService
                .findByTenantAndName(tenantId, projectId)
                .map(project -> ProjectService.wantsToRun(project.getStatus()))
                .orElse(true);
    }

    /**
     * Brings the project up before the event runs, so it does not spawn onto a project that is not
     * there yet. Fail-open: if that does not succeed we still run — a half-available project is a
     * better answer to a webhook than a 500.
     */
    private void bringUp(String tenantId, String projectId, String eventName) {
        de.mhus.vance.brain.project.ProjectLifecycleService lifecycle = lifecycleProvider.getIfAvailable();
        if (lifecycle == null) return;
        try {
            lifecycle.bringIfWanted(tenantId, projectId);
        } catch (RuntimeException e) {
            log.warn(
                    "Event '{}/{}/{}': could not bring the project up, running anyway: {}",
                    tenantId,
                    projectId,
                    eventName,
                    e.toString());
        }
    }

    private static boolean constantTimeEquals(String expected, @Nullable String actual) {
        if (actual == null) return false;
        byte[] e = expected.getBytes(java.nio.charset.StandardCharsets.UTF_8);
        byte[] a = actual.getBytes(java.nio.charset.StandardCharsets.UTF_8);
        return java.security.MessageDigest.isEqual(e, a);
    }
}
