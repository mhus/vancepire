package de.mhus.vance.brain.ai;

import de.mhus.vance.api.action.TriggerKind;
import de.mhus.vance.api.progress.StatusTag;
import de.mhus.vance.brain.progress.ProgressEmitter;
import de.mhus.vance.brain.thinkengine.ThinkEngineContext;
import de.mhus.vance.shared.audit.AuditService;
import de.mhus.vance.shared.llmusage.CallAttribution;
import de.mhus.vance.shared.metric.MetricService;
import de.mhus.vance.shared.settings.SettingService;
import de.mhus.vance.shared.thinkprocess.ThinkProcessDocument;
import de.mhus.vance.shared.thinkprocess.TriggerOrigin;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.jspecify.annotations.Nullable;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

/**
 * One-stop shop for engines spawning an {@link AiChat} for the current
 * process. Bundles three concerns that every engine duplicated before:
 *
 * <ol>
 *   <li>Recipe-driven {@link ChatBehavior} resolution via
 *       {@link ChatBehaviorBuilder#fromProcess}.</li>
 *   <li>Default {@code userNotifier} that surfaces resilience events
 *       (retry / chain-advance) to the user via the
 *       {@link de.mhus.vance.api.progress.StatusTag#PROVIDER} side-channel.</li>
 *   <li>Default {@code llmTraceWriter} that persists every round-trip
 *       to {@link de.mhus.vance.shared.llmtrace.LlmTraceService} when
 *       {@link ThinkEngineContext#traceLlm()} is enabled — only attached
 *       when tracing is on, so engines pay no overhead otherwise.</li>
 * </ol>
 *
 * <p>Engines call {@link #forProcess(ThinkProcessDocument, ThinkEngineContext, String)}
 * — one line replaces the boilerplate that used to sit at the top of
 * every engine's chat-spawn path. When an engine needs to override one
 * of the defaults (different notifier tag, custom trace path), it
 * passes a pre-built {@link AiChatOptions} through the four-arg overload;
 * fields the caller set are kept verbatim, only unset fields get the
 * defaults.
 */
@Service
@RequiredArgsConstructor
@Slf4j
public class EngineChatFactory {

    /**
     * Cascade-Setting key (process → project → _tenant) carrying a
     * comma-separated list of recipe names that may use Anthropic's
     * 1h cache TTL. Default empty: every recipe uses 5min — the
     * cheap, no-overhead variant. Operators add a recipe to this list
     * when its cached prefix should survive long idle gaps
     * (overnight assistants, scheduled agents) at the cost of ~2×
     * write-token price up front.
     */
    static final String SETTING_CACHE_TTL_LONG_RECIPES = "ai.cacheTtl.long";

    private final AiModelResolver aiModelResolver;
    private final ProgressEmitter progressEmitter;
    private final MetricService metricService;
    private final AuditService auditService;
    private final de.mhus.vance.brain.tools.budget.ObservedToolLimitRegistry observedToolLimits;
    private final EmptyResponseDiagnosticService emptyResponseDiagnostics;
    private final de.mhus.vance.brain.progress.LlmCallTracker llmCallTracker;

    /**
     * Wall-clock budget for one synchronous LLM call of a process nobody is
     * waiting on (scheduler, event, workflow, hook). Without it the default
     * {@link RetryPolicy} keeps a thread asleep for minutes against a backend
     * that is down. A retry only starts when the remaining budget exceeds its
     * backoff (5/10/20/40 s), so 60 s allows four attempts (~35 s); anything
     * above 75 s would change nothing for a backend that fails fast — and those threads belong to the server's shared fire
     * executor. {@code PT0S} switches it off. See
     * {@code planning/archive/llm-unattended-resilience.md}.
     *
     * <p>Field injection so the Lombok-generated constructor stays as it is.
     */
    @Value("${vance.llm.unattended-deadline:PT60S}")
    private Duration unattendedDeadline = DEFAULT_UNATTENDED_DEADLINE;

    static final Duration DEFAULT_UNATTENDED_DEADLINE = Duration.ofSeconds(60);

    /**
     * Build the {@link EngineChatBundle} the engine should drive its
     * turn against. Defaults the notifier and (conditionally) the
     * trace-writer.
     */
    public EngineChatBundle forProcess(ThinkProcessDocument process, ThinkEngineContext ctx, String engineName) {
        return forProcess(process, ctx, engineName, AiChatOptions.builder().build());
    }

    /**
     * Variant for callers that want to keep one of the default hooks
     * but customise something else (e.g. provide their own
     * {@code systemMessage} / {@code temperature}). Default lambdas are
     * only attached when the corresponding fields are still
     * {@code null} on {@code baseOptions}.
     */
    public EngineChatBundle forProcess(
            ThinkProcessDocument process, ThinkEngineContext ctx, String engineName, AiChatOptions baseOptions) {
        ChatBehavior behavior = ChatBehaviorBuilder.fromProcess(process, ctx.settingService(), aiModelResolver);
        AiChatOptions options = applyDefaults(baseOptions, process, ctx, engineName);
        // Billing attribution comes from the process, not from the options:
        // a tenant-pinned process leaves options.projectId unset so the
        // catalog resolves at the tenant layer, but the tokens still belong
        // to the project that spent them.
        CallAttribution attribution = CallAttribution.ofProcess(process, engineName);
        AiChat chat = ctx.aiModelService().createChat(behavior, options, attribution);
        return new EngineChatBundle(chat, behavior);
    }

    /**
     * A chat for an explicit model {@code spec} next to the process's
     * primary — for an engine that drives two models within one turn. Same
     * defaults (notifier, trace/audit, tool-limit learner, metrics,
     * empty-response diagnostics) and billing attribution as
     * {@link #forProcess}; the behaviour is the single resolved spec
     * without a fallback chain (see {@link ChatBehaviorBuilder#forSpec}).
     */
    public EngineChatBundle forModelSpec(
            ThinkProcessDocument process, ThinkEngineContext ctx, String engineName, String modelSpec) {
        ChatBehavior behavior = ChatBehaviorBuilder.forSpec(process, modelSpec, ctx.settingService(), aiModelResolver);
        AiChatOptions options = applyDefaults(AiChatOptions.builder().build(), process, ctx, engineName);
        CallAttribution attribution = CallAttribution.ofProcess(process, engineName);
        AiChat chat = ctx.aiModelService().createChat(behavior, options, attribution);
        return new EngineChatBundle(chat, behavior);
    }

    /**
     * Pair of resolved chat and the underlying behavior chain — engines
     * need both because the {@code ModelCatalog} lookup (size tier,
     * context window) keys off the primary {@link AiChatConfig} that
     * lives inside {@link ChatBehavior}.
     */
    public record EngineChatBundle(AiChat chat, ChatBehavior behavior) {
        /** Convenience: the {@link AiChatConfig} of the primary entry. */
        public AiChatConfig primaryConfig() {
            return behavior.entries().get(0).config();
        }
    }

    private AiChatOptions applyDefaults(
            AiChatOptions base, ThinkProcessDocument process, ThinkEngineContext ctx, String engineName) {
        // Thread the process's scope into the options so the per-call
        // provider (Anthropic/Gemini/OpenAI/…) consults ModelCatalog
        // with the same tenant/project view that the engine sees. Any
        // value the caller set explicitly wins.
        if (base.getTenantId() == null) {
            base.setTenantId(process.getTenantId());
        }
        // A tenant-pinned process (params.aiScope: tenant) keeps projectId
        // unset on purpose: ChatBehaviorBuilder resolved the endpoint from
        // the _tenant layer, so the catalog must be read with the same view.
        // A project-scoped catalog lookup on a tenant-scoped endpoint is the
        // very layer-mixing the pinning exists to prevent.
        if (base.getProjectId() == null && ChatBehaviorBuilder.readAiConfigScope(process) == AiConfigScope.CASCADE) {
            base.setProjectId(process.getProjectId());
        }
        // Unattended runs get a retry budget; interactive ones keep waiting.
        // A deadline the caller set explicitly wins.
        if (base.getSyncCallDeadline() == null) {
            base.setSyncCallDeadline(unattendedDeadlineFor(process, unattendedDeadline));
        }
        // Default user-notifier — only fires for resilience events
        // (retry, chain-advance). Caller's notifier always wins. The engine
        // name leads the line: a bare provider retry notice reads like a
        // fatal error, and "who is still working on what" is the question the
        // user actually has (observed 2026-09-28: a council user read the
        // bare "transient failure" notices as "system error").
        if (base.getUserNotifier() == null) {
            base.setUserNotifier(
                    msg -> progressEmitter.emitStatus(process, StatusTag.PROVIDER, engineName + " · " + msg));
        }
        // Trace-writer is attached unconditionally so audit always fires.
        // The DB-write leg gates on ctx.traceLlm() inside the lambda —
        // when tracing is off, only audit runs. Caller-supplied writer
        // still wins, in which case audit responsibility moves to that
        // caller (kept consistent with the original "their lambda, their
        // rules" behaviour for tests / engines with custom persistence).
        if (base.getLlmTraceWriter() == null) {
            base.setLlmTraceWriter((chatName, req, resp, ms) -> {
                if (ctx.traceLlm()) {
                    LlmTraceRecorder.record(ctx.llmTraceService(), process, engineName, chatName, req, resp, ms);
                }
                Integer tokensIn = null;
                Integer tokensOut = null;
                if (resp != null && resp.tokenUsage() != null) {
                    tokensIn = resp.tokenUsage().inputTokenCount();
                    tokensOut = resp.tokenUsage().outputTokenCount();
                }
                String modelAlias =
                        (req.parameters() == null) ? null : req.parameters().modelName();
                auditService.llmEngineCall(
                        process.getTenantId(),
                        process.getProjectId(),
                        process.getSessionId(),
                        process.getId(),
                        engineName,
                        modelAlias,
                        tokensIn,
                        tokensOut,
                        ms,
                        resp != null,
                        null);
            });
        }
        // Learn the endpoint's real tools-array cap from its own
        // rejection. Without this a stale/missing `maxTools:` keeps
        // failing every turn; with it the next turn's surface fits.
        if (base.getToolLimitLearner() == null) {
            base.setToolLimitLearner(
                    (label, errorText, requested) -> observedToolLimits.learnFrom(label, errorText, requested));
        }
        // Default metric-service — always set so every engine-spawned
        // chat pushes char-length distribution summaries to Prometheus.
        // Caller's explicit MetricService wins (tests pass null/mock).
        if (base.getMetricService() == null) {
            base.setMetricService(metricService);
        }
        // Default empty-response diagnostics — fires once per chat call
        // when the resilient layer exhausts its empty-completion budget,
        // with the full request (messages + tools array) as evidence. The
        // service decides phantom tool call vs. genuine blank and
        // escalates accordingly (Megadodo always, Fook gated). Caller's
        // sink wins — tests and engines with their own reporting keep
        // control.
        if (base.getEmptyResponseDiagnosticSink() == null) {
            base.setEmptyResponseDiagnosticSink(
                    (req, modelLabel, attempts) -> emptyResponseDiagnostics.onEmptyResponseExhausted(
                            new EmptyResponseDiagnosticService.DiagnosticCall(
                                    process.getTenantId(),
                                    process.getProjectId(),
                                    process.getSessionId(),
                                    process.getId(),
                                    engineName),
                            req,
                            modelLabel,
                            attempts));
        }
        // An empty reply that is retried or handed to the fallback never reaches the engine, so the
        // engine cannot count it — the progress total would claim less than the turn really sent.
        if (base.getDiscardedResponseSink() == null) {
            base.setDiscardedResponseSink((modelLabel, request, response) ->
                    llmCallTracker.record(process, request, response, 0, modelLabel));
        }
        // Recipe-level cache kill — `params.disableCache: true` on the
        // applied recipe lands on the spawned process's engineParams.
        // Honored on top of the global vance.ai.cache.enabled flag,
        // which the AnthropicProvider enforces on its own. This second
        // level lets a single recipe opt out without disabling caching
        // for the whole tenant.
        if (recipeDisablesCache(process)) {
            base.setCacheBoundary(CacheBoundary.NONE);
        } else if (recipeAllowsLongTtl(process, ctx.settingService())) {
            // 1h TTL only when caching is still on — pointless otherwise.
            base.setCacheTtl(CacheTtl.LONG_1H);
        }
        // Recipe-level reasoning intensity. Caller's explicit
        // thinkingLevel always wins; we only fill in OFF defaults.
        if (base.getThinkingLevel() == ThinkingLevel.OFF) {
            ThinkingLevel level = readThinkingLevel(process);
            if (level != ThinkingLevel.OFF) {
                base.setThinkingLevel(level);
            }
        }
        applySamplingParams(base, process);
        return base;
    }

    /**
     * The retry budget for {@code process}, or {@code null} when it is not
     * unattended or the budget is switched off.
     *
     * <p>Unattended means a trigger started it ({@code SCHEDULER}, {@code EVENT},
     * {@code WORKFLOW}, {@code HOOK}). {@code USER} and {@code TOOL} have a person
     * or a person's chat behind them, and a process without an origin is a
     * regular session process — all of those keep the unbounded default.
     * Only the process the trigger spawned carries the origin; workers it
     * spawns in turn do not inherit it.
     */
    static @Nullable Duration unattendedDeadlineFor(ThinkProcessDocument process, @Nullable Duration configured) {
        if (configured == null || configured.isZero() || configured.isNegative()) {
            return null;
        }
        TriggerOrigin origin = process.getTriggerOrigin();
        TriggerKind kind = origin == null ? null : origin.getKind();
        if (kind == null) {
            return null;
        }
        return switch (kind) {
            case SCHEDULER, EVENT, WORKFLOW, HOOK -> configured;
            case USER, TOOL -> null;
        };
    }

    /**
     * Thread the sampling-control recipe params
     * (temperature, maxTokens, topP, topK, stopSequences, seed,
     * frequencyPenalty, presencePenalty) from {@code engineParams} into
     * the options. Type-tolerant — recipes load from YAML so numeric
     * values arrive as Integer/Long/Double/String depending on the parser
     * path.
     *
     * <p>Override semantics are deliberately asymmetric:
     * <ul>
     *   <li>Fields whose default is {@code null} (everything except
     *       temperature) only get written when the recipe explicitly
     *       provides a value and the caller hasn't pre-set the field.
     *       That preserves the "caller wins" rule for non-default
     *       AiChatOptions.</li>
     *   <li>{@code temperature} has a non-null default (0.7), so the
     *       caller's pre-set value is indistinguishable from the
     *       default. Here the recipe wins when set — the engine's spawn
     *       defaults already go through this path and recipes are the
     *       source of truth for engine behaviour.</li>
     * </ul>
     */
    static void applySamplingParams(AiChatOptions base, ThinkProcessDocument process) {
        if (Boolean.TRUE.equals(base.getLockSampling())) {
            // Caller has full ownership of sampling — leave the
            // options alone. Used by sub-callers (judges,
            // validators) that need a deterministic temperature
            // without flipping the entire recipe.
            return;
        }
        Map<String, Object> params = effectiveParams(process);
        if (params.isEmpty()) {
            return;
        }
        Double temperature = readDouble(params, "temperature");
        if (temperature != null) {
            base.setTemperature(temperature);
        }
        if (base.getMaxTokens() == null) {
            Integer maxTokens = readInteger(params, "maxTokens");
            if (maxTokens != null) {
                base.setMaxTokens(maxTokens);
            }
        }
        if (base.getTopP() == null) {
            base.setTopP(readDouble(params, "topP"));
        }
        if (base.getTopK() == null) {
            base.setTopK(readInteger(params, "topK"));
        }
        if (base.getStopSequences() == null) {
            List<String> stops = readStringList(params, "stopSequences");
            if (stops != null) {
                base.setStopSequences(stops);
            }
        }
        if (base.getSeed() == null) {
            base.setSeed(readLong(params, "seed"));
        }
        if (base.getFrequencyPenalty() == null) {
            base.setFrequencyPenalty(readDouble(params, "frequencyPenalty"));
        }
        if (base.getPresencePenalty() == null) {
            base.setPresencePenalty(readDouble(params, "presencePenalty"));
        }
    }

    private static @Nullable Double readDouble(Map<String, Object> params, String key) {
        Object v = params.get(key);
        if (v == null) {
            return null;
        }
        if (v instanceof Number n) {
            return n.doubleValue();
        }
        if (v instanceof String s && !s.isBlank()) {
            try {
                return Double.parseDouble(s.trim());
            } catch (NumberFormatException e) {
                log.warn("Recipe param '{}' is not a number: '{}' — ignoring", key, s);
            }
        } else if (!(v instanceof String)) {
            log.warn(
                    "Recipe param '{}' has unexpected type {} — ignoring",
                    key,
                    v.getClass().getSimpleName());
        }
        return null;
    }

    private static @Nullable Integer readInteger(Map<String, Object> params, String key) {
        Object v = params.get(key);
        if (v == null) {
            return null;
        }
        if (v instanceof Number n) {
            return n.intValue();
        }
        if (v instanceof String s && !s.isBlank()) {
            try {
                return Integer.parseInt(s.trim());
            } catch (NumberFormatException e) {
                log.warn("Recipe param '{}' is not an integer: '{}' — ignoring", key, s);
            }
        } else if (!(v instanceof String)) {
            log.warn(
                    "Recipe param '{}' has unexpected type {} — ignoring",
                    key,
                    v.getClass().getSimpleName());
        }
        return null;
    }

    private static @Nullable Long readLong(Map<String, Object> params, String key) {
        Object v = params.get(key);
        if (v == null) {
            return null;
        }
        if (v instanceof Number n) {
            return n.longValue();
        }
        if (v instanceof String s && !s.isBlank()) {
            try {
                return Long.parseLong(s.trim());
            } catch (NumberFormatException e) {
                log.warn("Recipe param '{}' is not a long: '{}' — ignoring", key, s);
            }
        } else if (!(v instanceof String)) {
            log.warn(
                    "Recipe param '{}' has unexpected type {} — ignoring",
                    key,
                    v.getClass().getSimpleName());
        }
        return null;
    }

    private static @Nullable List<String> readStringList(Map<String, Object> params, String key) {
        Object v = params.get(key);
        if (v == null) {
            return null;
        }
        if (v instanceof List<?> list) {
            List<String> out = new ArrayList<>(list.size());
            for (Object o : list) {
                if (o instanceof String s && !s.isEmpty()) {
                    out.add(s);
                }
            }
            return out.isEmpty() ? null : List.copyOf(out);
        }
        if (v instanceof String s && !s.isEmpty()) {
            return List.of(s);
        }
        log.warn(
                "Recipe param '{}' has unexpected type {} — ignoring",
                key,
                v.getClass().getSimpleName());
        return null;
    }

    /**
     * The process's engine params with the live runtime overlay
     * ({@code engineParamOverrides}) merged in front. A present override
     * key wins over the recipe default; an absent one falls back. Read
     * fresh every turn, so a mid-conversation {@code //llm temperature 0.2}
     * or {@code //thinking high} takes effect on the next turn without a
     * respawn.
     *
     * <p>Public + static so both {@code applyDefaults} and the {@code //llm}
     * / {@code //thinking} engine commands read the same effective view.
     */
    public static Map<String, Object> effectiveParams(ThinkProcessDocument process) {
        Map<String, Object> base = process.getEngineParams();
        Map<String, Object> overrides = process.getEngineParamOverrides();
        if (overrides == null || overrides.isEmpty()) {
            return base == null ? Map.of() : base;
        }
        Map<String, Object> merged = new HashMap<>(base == null ? Map.of() : base);
        merged.putAll(overrides);
        return merged;
    }

    /**
     * Resolve the effective {@link ThinkingLevel} for this process from
     * {@link #effectiveParams} (override {@code thinking} wins over the
     * recipe {@code params.thinking}). Tolerant of casing and whitespace;
     * unknown values fall back to {@link ThinkingLevel#OFF} with a warning
     * rather than blowing up the spawn.
     */
    public static ThinkingLevel readThinkingLevel(ThinkProcessDocument process) {
        return parseThinkingLevel(effectiveParams(process).get("thinking"), process.getId());
    }

    /**
     * Type-tolerant reading of a {@code params.thinking} value: absent means
     * {@code off}, boolean {@code true} means {@code medium}, strings go through
     * {@link ThinkingLevel#fromString}; anything unknown falls back to {@code off}
     * with a warning naming {@code processId}.
     */
    public static ThinkingLevel parseThinkingLevel(@Nullable Object v, @Nullable String processId) {
        if (v == null) {
            return ThinkingLevel.OFF;
        }
        if (v instanceof Boolean b) {
            return b ? ThinkingLevel.MEDIUM : ThinkingLevel.OFF;
        }
        if (v instanceof String s) {
            return ThinkingLevel.fromString(s).orElseGet(() -> {
                log.warn("Unknown params.thinking='{}' on process '{}' — falling back to OFF", s, processId);
                return ThinkingLevel.OFF;
            });
        }
        log.warn(
                "params.thinking on process '{}' has unexpected type {} — ignoring",
                processId,
                v.getClass().getSimpleName());
        return ThinkingLevel.OFF;
    }

    private static boolean recipeDisablesCache(ThinkProcessDocument process) {
        Map<String, Object> params = effectiveParams(process);
        Object v = params.get("disableCache");
        if (v instanceof Boolean b) {
            return b;
        }
        if (v instanceof String s) {
            return "true".equalsIgnoreCase(s.trim());
        }
        return false;
    }

    /**
     * Is the process's recipe in the tenant's allowlist for the 1h
     * Anthropic cache TTL? Allowlist is a comma-separated string at
     * setting key {@link #SETTING_CACHE_TTL_LONG_RECIPES} (cascade
     * process → project → _tenant). Empty / missing → no recipe gets
     * 1h TTL.
     *
     * <p>Anthropic charges ~2× write tokens for the 1h TTL up front —
     * worthwhile only for prefixes that genuinely span long idle gaps
     * (overnight assistants, scheduled agents). Default 5min suits
     * interactive sessions.
     */
    private static boolean recipeAllowsLongTtl(ThinkProcessDocument process, SettingService settings) {
        String recipeName = process.getRecipeName();
        if (recipeName == null || recipeName.isBlank()) {
            return false;
        }
        String raw = settings.getStringValueCascade(
                process.getTenantId(), process.getProjectId(), process.getId(), SETTING_CACHE_TTL_LONG_RECIPES);
        Set<String> allowlist = parseRecipeList(raw);
        return allowlist.contains(recipeName);
    }

    private static Set<String> parseRecipeList(@Nullable String raw) {
        if (raw == null || raw.isBlank()) {
            return Set.of();
        }
        return Arrays.stream(raw.split(","))
                .map(String::trim)
                .filter(s -> !s.isEmpty())
                .collect(Collectors.toUnmodifiableSet());
    }
}
