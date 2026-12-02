package de.mhus.vance.brain.ai.openai;

import de.mhus.vance.brain.ai.AbstractChatProvider;
import de.mhus.vance.brain.ai.AiChatConfig;
import de.mhus.vance.brain.ai.AiChatOptions;
import de.mhus.vance.brain.ai.CacheBoundary;
import de.mhus.vance.brain.ai.CacheTtl;
import de.mhus.vance.brain.ai.DiscoveredModelInfo;
import de.mhus.vance.brain.ai.EmptyResponseEvidenceStore;
import de.mhus.vance.brain.ai.LlmResponseSanitizer;
import de.mhus.vance.brain.ai.ModelCapability;
import de.mhus.vance.brain.ai.ModelCatalog;
import de.mhus.vance.brain.ai.ModelInfo;
import de.mhus.vance.brain.ai.OutputTokenParam;
import de.mhus.vance.brain.ai.ProviderListingHttp;
import de.mhus.vance.brain.ai.ProviderListingRequest;
import de.mhus.vance.brain.ai.ProviderType;
import de.mhus.vance.brain.ai.ThinkingLevel;
import de.mhus.vance.brain.ai.TlsInsecure;
import de.mhus.vance.brain.ai.UsageGate;
import de.mhus.vance.brain.ai.UsageSink;
import de.mhus.vance.brain.ai.parser.MessageParserRegistry;
import dev.langchain4j.http.client.HttpClientBuilder;
import dev.langchain4j.http.client.HttpClientBuilderLoader;
import dev.langchain4j.http.client.jdk.JdkHttpClientBuilder;
import dev.langchain4j.model.openai.OpenAiChatModel;
import dev.langchain4j.model.openai.OpenAiChatRequestParameters;
import dev.langchain4j.model.openai.OpenAiStreamingChatModel;
import java.net.URI;
import java.net.http.HttpRequest;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import lombok.extern.slf4j.Slf4j;
import org.apache.commons.lang3.StringUtils;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import tools.jackson.databind.JsonNode;

/**
 * OpenAI backend.
 *
 * <p>Builds {@link OpenAiChatModel} (sync) + {@link OpenAiStreamingChatModel}
 * (streaming). The base URL is configurable via {@code vance.ai.openai.base-url}
 * so the same provider can target OpenAI proper or any OpenAI-compatible
 * gateway. Note: LM Studio has its own provider; this one is reserved
 * for OpenAI-proper and explicit OpenAI-protocol bridges (not a generic
 * "anything-OpenAI-shaped" catch-all).
 *
 * <p><b>Prompt caching.</b> OpenAI does prefix-hash caching server-side
 * for {@code gpt-4o}/{@code gpt-4o-mini} and newer (no client marker
 * required, unlike Anthropic). This provider opts into the two
 * client-side levers that materially improve hit rate:
 * <ul>
 *   <li>{@code prompt_cache_key} — a stable string derived from
 *       {@code apiKey + modelName} so all requests for one
 *       tenant-and-model land on the same backend server (sticky
 *       routing). Mitigates cache-miss spikes once a tenant exceeds
 *       ~15 req/min.</li>
 *   <li>{@code prompt_cache_retention} — mapped from
 *       {@link AiChatOptions#getCacheTtl()}: {@link CacheTtl#LONG_1H}
 *       requests {@code "24h"} (extended caching, paid GPU-local KV
 *       storage); {@link CacheTtl#DEFAULT_5MIN} leaves the field
 *       unset so OpenAI uses its 5–10 min in-memory default.</li>
 * </ul>
 * Both fields are dropped when {@link AiChatOptions#getCacheBoundary()}
 * is {@link CacheBoundary#NONE} or the global
 * {@code vance.ai.cache.enabled} switch is {@code false} — that's the
 * symmetric kill-switch with the Anthropic provider.
 *
 * <p>Cross-cutting orchestration lives in {@link AbstractChatProvider}.
 */
@Component
@Slf4j
public class OpenAiProvider extends AbstractChatProvider {

    /** OpenAI proper — used whenever nothing else is configured. */
    public static final String OPENAI_BASE_URL = "https://api.openai.com/v1";

    private final String defaultBaseUrl;
    private final boolean cacheEnabled;
    private final EmptyResponseEvidenceStore emptyResponseEvidenceStore;

    public OpenAiProvider(
            ModelCatalog modelCatalog,
            LlmResponseSanitizer responseSanitizer,
            MessageParserRegistry messageParserRegistry,
            UsageSink usageSink,
            UsageGate usageGate,
            EmptyResponseEvidenceStore emptyResponseEvidenceStore,
            @Value("${vance.ai.openai.base-url:}") String baseUrl,
            @Value("${vance.ai.cache.enabled:true}") boolean cacheEnabled) {
        super(modelCatalog, responseSanitizer, messageParserRegistry, usageSink, usageGate);
        // Blank means "not configured" — same as absent. A property-default
        // alone is not enough: an environment variable that exists but is
        // empty (VANCE_AI_OPENAI_BASE_URL="", as surefire passes it through
        // when the developer's shell doesn't set it) satisfies the
        // placeholder and would otherwise hand langchain4j an empty base URL,
        // which it rejects outright.
        this.defaultBaseUrl = StringUtils.isBlank(baseUrl) ? OPENAI_BASE_URL : baseUrl.trim();
        this.cacheEnabled = cacheEnabled;
        this.emptyResponseEvidenceStore = emptyResponseEvidenceStore;
        if (!cacheEnabled) {
            log.info("OpenAI prompt-cache hints DISABLED via vance.ai.cache.enabled=false "
                    + "— server-side prefix caching still applies but won't be optimised");
        }
    }

    @Override
    public ProviderType getType() {
        return ProviderType.OPENAI;
    }

    @Override
    protected BuiltChat buildModels(AiChatConfig config, AiChatOptions options, ModelInfo modelInfo) {
        Duration timeout = Duration.ofSeconds(modelInfo.effectiveTimeoutSeconds(options.getTimeoutSeconds()));
        // Streaming gets a generous total-request budget — a healthy
        // streamed generation runs far longer than a single sync
        // response and must not be cut off at the sync timeout.
        Duration streamTimeout = Duration.ofSeconds(
                modelInfo.scaledStreamTimeoutSeconds(options.getTimeoutSeconds(), options.getEstInputTokens()));
        Map<String, Object> cacheParams = buildCacheParameters(config, options, cacheEnabled);
        Integer seed = options.getSeed() == null ? null : options.getSeed().intValue();
        // Per-tenant override (cortecs / OpenRouter / vLLM) wins over the Spring
        // boot-time default. Empty / unset falls back to vance.ai.openai.base-url.
        String baseUrl = config.baseUrl() != null ? config.baseUrl() : defaultBaseUrl;
        // Reasoning models (o-series, gpt-5+) reject 'max_tokens' with
        // an HTTP 400 and demand 'max_completion_tokens'; every other
        // OpenAI-wire endpoint only understands the historic field.
        // Which one applies is a catalog fact — see OutputTokenParam.
        boolean useCompletionTokens = modelInfo.outputTokenParam() == OutputTokenParam.MAX_COMPLETION_TOKENS;
        Integer maxTokens = useCompletionTokens ? null : options.getMaxTokens();
        Integer maxCompletionTokens = useCompletionTokens ? options.getMaxTokens() : null;
        OpenAiChatModel.OpenAiChatModelBuilder syncBuilder = OpenAiChatModel.builder()
                .baseUrl(baseUrl)
                .apiKey(config.apiKey())
                .modelName(config.modelName())
                .temperature(options.getTemperature())
                .maxTokens(maxTokens)
                .maxCompletionTokens(maxCompletionTokens)
                .topP(options.getTopP())
                .frequencyPenalty(options.getFrequencyPenalty())
                .presencePenalty(options.getPresencePenalty())
                .seed(seed)
                .stop(options.getStopSequences())
                .timeout(timeout)
                // Strip assistant tool-call `content: null` so strict
                // OpenAI-compatible gateways (GLM/Zhipu) don't 400 on it.
                // See ToolCallContentHttpClient. The underlying client swaps
                // to trust-all TLS when the instance's sidecar declared
                // tlsInsecure (private-CA gateways).
                .httpClientBuilder(httpClientBuilder(config, baseUrl))
                // Bound the retry storm on a persistent failure. The sync
                // model backs LightLlm helpers (follow-up, judge,
                // discovery) — a timeout is a persistent condition, so
                // langchain4j's default retries just re-issue the same
                // slow request and multiply the wait. One retry still
                // covers a genuine transient blip (429 / 5xx).
                .maxRetries(0) // ResilientChatModel retries above; provider-level would multiply.
                .logRequests(options.getLogRequests())
                .logResponses(options.getLogRequests());
        OpenAiStreamingChatModel.OpenAiStreamingChatModelBuilder streamBuilder = OpenAiStreamingChatModel.builder()
                .baseUrl(baseUrl)
                .apiKey(config.apiKey())
                .modelName(config.modelName())
                .temperature(options.getTemperature())
                .maxTokens(maxTokens)
                .maxCompletionTokens(maxCompletionTokens)
                .topP(options.getTopP())
                .frequencyPenalty(options.getFrequencyPenalty())
                .presencePenalty(options.getPresencePenalty())
                .seed(seed)
                .stop(options.getStopSequences())
                .timeout(streamTimeout)
                .httpClientBuilder(httpClientBuilder(config, baseUrl))
                .logRequests(options.getLogRequests())
                .logResponses(options.getLogRequests());
        if (!cacheParams.isEmpty()) {
            syncBuilder.customParameters(cacheParams);
            streamBuilder.customParameters(cacheParams);
        }
        // Capture the model's reasoning. DeepSeek-style OpenAI gateways
        // (GLM/Zhipu, cortecs, …) return the chain-of-thought in a
        // separate `reasoning_content` field, never in the content
        // stream. Without returnThinking, langchain4j only tallies the
        // reasoning tokens from the usage block and drops the text, so
        // AiMessage.thinking() stays null and Foot's "💭 thoughts" block
        // never fills. Harmless for non-reasoning models — the parser
        // just finds no such field. Client-side only, not a wire param.
        syncBuilder.returnThinking(true);
        streamBuilder.returnThinking(true);
        ThinkingLevel effectiveLevel = gateThinkingLevel(options.getThinkingLevel(), modelInfo);
        String reasoningEffort = mapReasoningEffort(effectiveLevel);
        if (reasoningEffort == null) {
            // "No reasoning" is normally the absence of the field. A
            // reasoning-native model reasons anyway and then rejects the
            // combination with function tools — it needs an explicit
            // off-value. See ModelInfo.reasoningEffortWhenOff().
            reasoningEffort = modelInfo.reasoningEffortWhenOff();
        }
        if (reasoningEffort != null) {
            OpenAiChatRequestParameters defaults = OpenAiChatRequestParameters.builder()
                    .reasoningEffort(reasoningEffort)
                    .build();
            syncBuilder.defaultRequestParameters(defaults);
            streamBuilder.defaultRequestParameters(defaults);
        }
        log.debug(
                "Built OpenAI chat pair: model='{}', baseUrl='{}', {}={}, "
                        + "temperature={}, cacheParams={}, reasoningEffort={}",
                config.modelName(),
                baseUrl,
                modelInfo.outputTokenParam().wireName(),
                options.getMaxTokens(),
                options.getTemperature(),
                cacheParams.keySet(),
                reasoningEffort);
        return new BuiltChat(syncBuilder.build(), streamBuilder.build());
    }

    /**
     * OpenAI's {@code GET /v1/models} returns
     * {@code {"data":[{"id":"gpt-4o","object":"model","owned_by":"openai"},...]}}.
     * The endpoint is shared by OpenAI proper and any OpenAI-wire
     * gateway (cortecs, OpenRouter, vLLM, …) reachable through this
     * provider — they all return the same shape with their own model
     * names. OpenAI proper returns only {@code id}/{@code owned_by};
     * OpenAI-compatible gateways (cortecs, OpenRouter, vLLM, coding-proxy, …)
     * extend the shape with context/output limits, which
     * {@link OpenAiModelListing#parse} normalises into observations.
     * {@code kind} stays unknown because the OpenAI listing lumps
     * chat + image + embedding models together without a structural
     * discriminator.
     */
    @Override
    public List<DiscoveredModelInfo> listAvailableModels(ProviderListingRequest req) {
        String baseUrl = req.baseUrl() != null ? req.baseUrl() : defaultBaseUrl;
        String modelsUrl = baseUrl.endsWith("/v1") ? baseUrl + "/models" : baseUrl + "/v1/models";
        HttpRequest http = HttpRequest.newBuilder()
                .uri(URI.create(modelsUrl))
                .header("Authorization", "Bearer " + req.apiKey())
                .header("Accept", "application/json")
                .timeout(Duration.ofSeconds(30))
                .GET()
                .build();
        JsonNode root = ProviderListingHttp.fetchJson(http, req.insecureTls());
        JsonNode data = root.path("data");
        if (!data.isArray()) {
            throw new RuntimeException("OpenAI listing response missing 'data' array: " + root);
        }
        List<DiscoveredModelInfo> out = new ArrayList<>(data.size());
        for (JsonNode entry : data) {
            DiscoveredModelInfo info = parseListingEntry(entry);
            if (info != null) {
                out.add(info);
            }
        }
        return out;
    }

    /**
     * One {@code data[]} entry of the model listing. A gateway whose endpoint owns
     * its model list (Iris) overrides this to read more than observations.
     */
    protected @org.jspecify.annotations.Nullable DiscoveredModelInfo parseListingEntry(JsonNode entry) {
        return OpenAiModelListing.parse(entry);
    }

    /**
     * The HTTP client builder for both sync and streaming models: the
     * tool-call-content wrapper around either the classpath default or,
     * for instances whose sidecar declared {@code tlsInsecure: true}
     * (private-CA gateways), a JDK client with the trust-all TLS context.
     * Fresh per call — langchain4j mutates the builder's timeout fields, so
     * instances must not be shared across concurrently built models.
     */
    protected HttpClientBuilder httpClientBuilder(AiChatConfig config, String baseUrl) {
        HttpClientBuilder base = config.insecureTls()
                ? new JdkHttpClientBuilder().httpClientBuilder(TlsInsecure.jdkClientBuilder())
                : HttpClientBuilderLoader.loadHttpClientBuilder();
        // The empty-response wire recorder rides along on every OpenAI-wire
        // client: blank completions are rare, the capture is bounded, and
        // the post-mortem needs frames from the very occurrence — wiring it
        // here means no provider consumer can forget it.
        return ToolCallContentHttpClientBuilder.wrapping(base)
                .evidenceRecording(new ToolCallContentHttpClientBuilder.EvidenceSpec(
                        emptyResponseEvidenceStore, baseUrl, config.modelName()));
    }

    /**
     * Build the {@code prompt_cache_key} + {@code prompt_cache_retention}
     * pair. Empty when caching is disabled by the global switch or by the
     * per-call boundary. Package-private + static so unit tests can
     * pin the mapping without standing the bean up.
     */
    static Map<String, Object> buildCacheParameters(AiChatConfig config, AiChatOptions options, boolean cacheEnabled) {
        if (!cacheEnabled || options.getCacheBoundary() == CacheBoundary.NONE) {
            return Map.of();
        }
        Map<String, Object> params = new LinkedHashMap<>();
        params.put("prompt_cache_key", deriveCacheKey(config));
        if (options.getCacheTtl() == CacheTtl.LONG_1H) {
            params.put("prompt_cache_retention", "24h");
        }
        return params;
    }

    /**
     * Drop the requested thinking level to {@link ThinkingLevel#OFF}
     * when the resolved model does not advertise
     * {@link ModelCapability#THINKING} in {@code ai-models.yaml}. The
     * non-reasoning OpenAI / open-weight gateway models reject
     * {@code reasoning_effort} with an API error; the gate keeps recipe
     * authors out of "which gpt-* model is a reasoning model" trivia.
     */
    public static ThinkingLevel gateThinkingLevel(
            @org.jspecify.annotations.Nullable ThinkingLevel requested, ModelInfo modelInfo) {
        if (requested == null || requested == ThinkingLevel.OFF) {
            return ThinkingLevel.OFF;
        }
        if (modelInfo.supports(ModelCapability.THINKING)) {
            return requested;
        }
        log.debug(
                "OpenAI model '{}/{}' lacks THINKING capability — "
                        + "downgrading requested level {} → OFF for this call",
                modelInfo.provider(),
                modelInfo.modelName(),
                requested);
        return ThinkingLevel.OFF;
    }

    /**
     * Map a {@link ThinkingLevel} to OpenAI's {@code reasoning_effort}
     * wire value, or {@code null} when no field should be set on the
     * request (the default for {@link ThinkingLevel#OFF}). Reasoning
     * models like o1/o3/gpt-5 honor "minimal", "low", "medium", "high";
     * non-reasoning models reject the field with an API error — that's
     * a recipe/model mismatch and should fail loudly.
     */
    public static @org.jspecify.annotations.Nullable String mapReasoningEffort(ThinkingLevel level) {
        if (level == null || level == ThinkingLevel.OFF) {
            return null;
        }
        return level.wireName();
    }

    /**
     * Derive a stable per-tenant-and-model cache key. Hashing rather
     * than passing the API key directly so the value can appear in
     * logs / traces without leaking the credential.
     */
    public static String deriveCacheKey(AiChatConfig config) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            md.update(config.modelName().getBytes(StandardCharsets.UTF_8));
            md.update((byte) 0);
            md.update(config.apiKey().getBytes(StandardCharsets.UTF_8));
            byte[] digest = md.digest();
            return "vance-" + HexFormat.of().formatHex(digest, 0, 8);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 unavailable", e);
        }
    }
}
