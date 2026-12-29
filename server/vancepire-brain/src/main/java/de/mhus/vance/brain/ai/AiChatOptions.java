package de.mhus.vance.brain.ai;

import de.mhus.vance.shared.metric.MetricService;
import java.time.Duration;
import java.util.List;
import java.util.function.Consumer;
import lombok.Builder;
import lombok.Data;
import org.jspecify.annotations.Nullable;

/**
 * Runtime parameters for a single chat call. Decoupled from
 * {@link AiChatConfig} (which identifies <i>which</i> model to use): options
 * say <i>how</i> it should behave on this invocation.
 *
 * <p>v1 deliberately has no tool / JSON-schema fields — those arrive with
 * Arthur and DeepThink.
 */
@Data
@Builder(toBuilder = true)
public class AiChatOptions {

    /** Sampling temperature, typically 0.0–2.0. Never sent to Anthropic, whose API rejects it. */
    @Builder.Default
    private Double temperature = 0.7;

    /** When {@code true}, {@code EngineChatFactory.applySamplingParams}
     *  leaves every sampling field on this options object alone —
     *  the caller has explicitly set what they want and engineParams
     *  should not override. Used by callers (e.g. content-validating
     *  judge) that need a different temperature than the process-level
     *  recipe default. */
    @Builder.Default
    private @Nullable Boolean lockSampling = null;

    /** Hard cap on generated tokens. {@code null} means provider default. */
    private @Nullable Integer maxTokens;

    /**
     * Nucleus-sampling cutoff (0..1). {@code null} → provider default.
     * Honored by every provider that exposes a sampling control
     * (OpenAI, Gemini, Ollama, LM Studio). Not sent to Anthropic, whose API
     * rejects it. Recipes set this via {@code params.topP}.
     */
    private @Nullable Double topP;

    /**
     * Top-K sampling cutoff. {@code null} → provider default. Supported
     * by Gemini and Ollama. Not sent to Anthropic, whose API rejects it.
     * OpenAI / LM Studio ignore it
     * silently because the Chat-Completions wire protocol has no
     * matching field. Recipes set this via {@code params.topK}.
     */
    private @Nullable Integer topK;

    /**
     * Sequences that stop generation as soon as the model emits them.
     * Empty / {@code null} → no client-side stop conditions. Honored
     * across providers (OpenAI {@code stop}, Anthropic
     * {@code stop_sequences}, Gemini {@code stopSequences}, Ollama
     * {@code stop}). Recipes set this via {@code params.stopSequences}.
     */
    private @Nullable List<String> stopSequences;

    /**
     * Deterministic-sampling seed. {@code null} → provider default
     * (non-deterministic). Honored by OpenAI, Gemini, and Ollama for
     * replay / QA reproducibility. Anthropic ignores it silently — its
     * API has no equivalent today. Recipes set this via
     * {@code params.seed}.
     */
    private @Nullable Long seed;

    /**
     * Penalty applied to tokens by how often they have appeared
     * (OpenAI's {@code frequency_penalty}, also maps to Ollama's
     * {@code repeat_penalty}). {@code null} → provider default.
     * Anthropic / Gemini ignore it silently. Recipes set this via
     * {@code params.frequencyPenalty}.
     */
    private @Nullable Double frequencyPenalty;

    /**
     * Penalty applied to tokens that already appeared at least once
     * (OpenAI's {@code presence_penalty}). {@code null} → provider
     * default. Providers without an equivalent field ignore it
     * silently. Recipes set this via {@code params.presencePenalty}.
     */
    private @Nullable Double presencePenalty;

    /**
     * Per-call timeout in seconds. {@code null} (default) means: use
     * the resolved {@link ModelInfo#timeoutSeconds() model-level
     * timeout} from {@code ai-models.yaml}. An explicit value here
     * overrides the catalog — escape hatch for code paths that
     * intentionally need a different budget (LLM hook runner, eager
     * health-check pings).
     */
    private @Nullable Integer timeoutSeconds;

    /**
     * Estimated input-token count for this call. When set, providers use
     * {@link ModelInfo#scaledStreamTimeoutSeconds} so a large prompt gets
     * a proportionally longer streaming budget. {@code null} → the
     * unscaled 300s floor (backward-compatible). Engines set this from
     * their per-turn context estimate.
     */
    private @Nullable Integer estInputTokens;

    /** Prepended as a system message if non-null/blank. */
    private @Nullable String systemMessage;

    /** If {@code true}, the underlying provider logs requests + responses. */
    @Builder.Default
    private Boolean logRequests = false;

    /**
     * Optional callback fired by {@link ResilientStreamingChatModel} on
     * every retry and chain-advance, with a human-readable explanation.
     * Engines wire this to {@code ProgressEmitter.emitStatus(process,
     * StatusTag.PROVIDER, msg)} so the user sees why a turn is taking
     * longer than usual. {@code null} disables resilience feedback.
     */
    private @Nullable Consumer<String> userNotifier;

    /**
     * Optional hook fired by {@link ResilientStreamingChatModel} when the
     * endpoint rejects the request for carrying too many tool schemas.
     * Wired by {@code EngineChatFactory} to
     * {@code ObservedToolLimitRegistry} so the next turn's tool-surface
     * budget knows the real cap even when the model catalog doesn't.
     * {@code null} disables learning — the rejection is then only logged.
     */
    private @Nullable ToolLimitLearner toolLimitLearner;

    /**
     * Wall-clock budget for a synchronous call, spanning every retry and
     * chain-advance {@link ResilientChatModel} performs. {@code null}
     * (default) leaves it unbounded, which is right for an engine turn
     * nobody is timing.
     *
     * <p>Set it wherever an external caller has already committed to a
     * deadline — a synchronous HTTP event, a UI request. Without it the
     * default policy can legitimately spend minutes retrying an answer
     * that stopped being useful when the caller timed out.
     *
     * <p>Bounds how long we keep <em>trying</em>; a request already in
     * flight runs to its own HTTP timeout.
     *
     * <p><b>One budget, however many layers.</b> A multi-entry chain
     * stacks two {@link ResilientChatModel}s and both receive this same
     * duration; the decorator turns it into one absolute end-of-budget per
     * call, which a nested instance inherits rather than restarting.
     */
    private @Nullable Duration syncCallDeadline;

    /**
     * Fired with the label of the chain entry that produced a synchronous
     * response — {@code "instance:modelName"}. The decorator is the only
     * place that knows it: after a fallback the answering model is not the
     * one the caller asked for, and the response itself does not carry the
     * name in a provider-independent way.
     *
     * <p>For callers that record what they got, {@code LightLlmService}
     * being the first. {@code null} skips the reporting.
     */
    private @Nullable Consumer<String> syncAnsweredBy;

    /**
     * Optional hook fired by {@link LoggingChatModel} /
     * {@link LoggingStreamingChatModel} after each LLM round-trip.
     * Engines pass a Lambda closing over their {@code process},
     * {@code engineName} and {@code turnId} to persist the raw I/O
     * via {@code LlmTraceService} when the tenant has
     * {@code tracing.llm} enabled. {@code null} disables persistence
     * (log-level trace continues regardless).
     */
    private @Nullable LlmTraceWriter llmTraceWriter;

    /**
     * Optional {@link MetricService} used by
     * {@link LoggingChatModel} / {@link LoggingStreamingChatModel} to
     * push per-call character-length distribution summaries
     * ({@code vance.llm.chars.input}, {@code vance.llm.chars.output},
     * tagged by {@code model}). Independent of the
     * {@link #llmTraceWriter} (persistence) and of the static
     * trace log under {@code de.mhus.vance.brain.ai.stats}. {@code null}
     * skips the metric push entirely; the stats trace line is emitted
     * regardless when its logger is at TRACE.
     *
     * <p>{@link EngineChatFactory} fills this from the injected bean by
     * default, so engine-spawned chats always emit char metrics. Direct
     * {@code AiModelService.createChat} callers that bypass the factory
     * (e.g. {@code RecipeSelectorService}) can pass it explicitly.
     */
    private @Nullable MetricService metricService;

    /**
     * Optional diagnostic sink fired once per chat call when the
     * resilient retry layer exhausts its budget on empty completions
     * — the post-mortem evidence for the empty-response analysis
     * (phantom tool call vs. genuine blank provider reply). Receives
     * the full request, tools array included, because the tool name a
     * model hallucinated never arrives as data — the request text is
     * the only evidence.
     *
     * <p>{@link EngineChatFactory} fills this from the injected bean
     * by default, so engine-spawned chats always report; a fire-once
     * guard is applied at the composition point in
     * {@code AiModelService.createChat}. {@code null} disables the
     * diagnostics silently.
     */
    private @Nullable EmptyResponseDiagnosticSink emptyResponseDiagnosticSink;

    /**
     * Told about every empty reply the resilient layer replaces, so a running
     * token total can include it. {@link EngineChatFactory} wires it to the
     * progress counter; {@code null} for chats nobody watches.
     */
    private @Nullable DiscardedResponseSink discardedResponseSink;

    /**
     * Where to place the {@code cache_control} marker on the
     * outbound request. Default {@link CacheBoundary#SYSTEM_AND_TOOLS_AND_TAIL}
     * — system + tools cached, plus a marker on the conversation history where
     * the model can carry it (the Anthropic mapper demotes to
     * {@link CacheBoundary#SYSTEM_AND_TOOLS} for models without
     * {@link ModelCapability#MID_CONVERSATION_SYSTEM}). Set to
     * {@link CacheBoundary#NONE} to disable caching for a single call
     * (e.g. debugging cache-stability issues).
     *
     * <p>Providers without a cache concept (Gemini, embedding) ignore
     * this field. The Anthropic adapter is the only one that reads it
     * today.
     */
    @Builder.Default
    private CacheBoundary cacheBoundary = CacheBoundary.SYSTEM_AND_TOOLS_AND_TAIL;

    /**
     * Requested cache lifetime — 5 minutes by default. {@link
     * CacheTtl#LONG_1H} switches the adapter into the
     * {@code extended-cache-ttl-2025-04-11} beta and costs ~2× write
     * up-front. Ignored when {@link #cacheBoundary} is
     * {@link CacheBoundary#NONE}.
     */
    @Builder.Default
    private CacheTtl cacheTtl = CacheTtl.DEFAULT_5MIN;

    /**
     * Reasoning / "extended thinking" intensity. {@link ThinkingLevel#OFF}
     * by default — reasoning models cost more and respond slower, so
     * callers opt in explicitly. Recipe param {@code params.thinking}
     * (e.g. {@code high}) is parsed by
     * {@link EngineChatFactory} and lands here. Each provider maps the
     * level to its native parameter and, before applying it, gates the
     * request through {@link ModelInfo#supports(ModelCapability) the
     * model's THINKING capability}: when the resolved model isn't
     * advertised as thinking-capable in {@code ai-models.yaml}, the
     * provider downgrades the level to {@link ThinkingLevel#OFF} for the
     * call. That keeps recipe authors out of provider/SDK-version
     * compatibility questions — they ask for {@code thinking: high} and
     * the model catalog decides whether it can be honoured.
     */
    @Builder.Default
    private ThinkingLevel thinkingLevel = ThinkingLevel.OFF;

    /**
     * Scope hints used by {@link ModelCatalog} to apply cascade
     * overrides (bundled → system tenant {@code _vance/_tenant} →
     * the tenant's {@code _tenant} → project; innermost wins) on
     * {@code ai-models.yaml}. {@code null} on either field means
     * "no scope" → bundled-only catalog read. Engines populate both
     * from the spawning {@code ThinkProcessDocument} via
     * {@link EngineChatFactory}, so providers that consult
     * {@link ModelCatalog} for capability/size info honour any
     * tenant- or project-level model overrides automatically.
     */
    private @Nullable String tenantId;

    private @Nullable String projectId;

    public static AiChatOptions defaults() {
        return AiChatOptions.builder().build();
    }
}
