package de.mhus.vance.brain.ai;

import de.mhus.vance.shared.settings.SettingService;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.jspecify.annotations.Nullable;
import org.springframework.stereotype.Service;

/**
 * Translates a model spec — direct {@code provider:model} or alias
 * {@code namespace:key} — into a concrete (provider, model) pair.
 *
 * <h2>Why aliases</h2>
 * Recipes ship in the brain JAR and can't be edited per-deployment.
 * If they hard-coded {@code anthropic:claude-sonnet-4-5}, every
 * tenant would need an Anthropic key, and the recipe would break the
 * day Anthropic deprecates the model. By indirecting through
 * <em>aliases</em> stored in settings, recipes reference a logical
 * name like {@code default:analyze}; tenants point that at whatever
 * provider/model they actually have access to today.
 *
 * <h2>Resolution rules</h2>
 * Given input {@code <prefix>:<rest>}:
 * <ol>
 *   <li>If {@code prefix} is a known protocol ({@link ProviderType}
 *       wire-name), return {@code (prefix, prefix, rest)} directly —
 *       instance equals the protocol wire-name. Lets callers keep using
 *       {@code anthropic:claude-sonnet-4-5} when they really mean
 *       it.</li>
 *   <li>Otherwise if {@code ai.provider.<prefix>.type} is set, treat
 *       {@code prefix} as a <em>named provider instance</em>: return
 *       {@code (type, prefix, rest)}. The same protocol can back
 *       multiple instances with different credentials / base URLs
 *       (e.g. a {@code deepseek-direct} instance on top of the
 *       OpenAI wire). Unknown {@code type} fails fast.</li>
 *   <li>Otherwise if the provider sidecar
 *       {@code _vance/model/<prefix>/_provider.yaml} declares
 *       {@code wireType}, use that — same binding, declared by the
 *       catalog instead of by a setting. Adding a model directory is
 *       already a statement about which protocol the endpoint speaks;
 *       the setting stays the per-tenant override for the cases where
 *       the two must differ. Unknown {@code wireType} fails fast.</li>
 *   <li>Otherwise look up
 *       {@code ai.alias.<prefix>.<rest>} in the tenant's settings
 *       and recurse with that value.</li>
 *   <li>If the alias is unknown and {@code prefix} equals
 *       {@code "default"}, fall back to the tenant's
 *       {@code ai.default.provider}/{@code ai.default.model} pair —
 *       so out-of-the-box recipes work even when no aliases are
 *       configured yet.</li>
 *   <li>Otherwise throw — better than silently picking a model
 *       the operator didn't intend.</li>
 * </ol>
 *
 * <p><b>Modality-neutral.</b> The resolver binds names to protocols; it
 * does not ask whether an adapter exists. Chat, audio and image each keep
 * their own adapter registry and refuse a protocol they cannot serve at
 * dispatch ({@code AiModelService#createChat} names the missing adapter).
 * Requiring a <em>chat</em> adapter here made {@code local:} (the offline
 * whisper backend) and {@code systemone:} unresolvable for every modality.
 *
 * <p>Cycle-protected: a chain like {@code default:foo → cheap:foo →
 * default:foo} is detected and reported.
 *
 * <h2>Comma-cascade</h2>
 * Any spec string accepted by this resolver may be a
 * <em>comma-separated cascade</em> of elements: the first element
 * whose alias/instance/provider is <em>configured</em> wins. Example:
 * {@code default:arthur,default:chat} — uses an engine-specific alias
 * when defined, otherwise falls through to the generic chat alias. A
 * single-element spec (no comma) behaves identically to the pre-cascade
 * version.
 *
 * <p>The {@code default:}-safety-net (rule 4 above) only fires for the
 * <strong>last</strong> element of the cascade — non-last elements that
 * are undefined simply skip to the next. Runtime failures (provider
 * down, quota exhausted) are <em>not</em> cascade triggers; they still
 * propagate as hard errors. Quota-/disable-driven runtime selection
 * lives in {@code ChatBehaviorBuilder}'s {@code params.fallbackModels}
 * chain (orthogonal mechanism).
 *
 * <p>Cascade syntax also applies inside alias <em>target</em> values:
 * {@code ai.alias.default.chat = anthropic:claude-haiku-4-5,openai:gpt-4o-mini}
 * is valid. Cycle-detection and depth-limit hold across cascade levels.
 *
 * <h2>Example settings</h2>
 * <pre>{@code
 * ai.alias.default.fast    = gemini:gemini-2.5-flash
 * ai.alias.default.analyze = anthropic:claude-sonnet-4-5
 * ai.alias.default.deep    = anthropic:claude-opus-4-7
 * ai.alias.cheap.lookup    = gemini:gemini-2.5-flash
 * }</pre>
 */
@Service
@RequiredArgsConstructor
@Slf4j
public class AiModelResolver {

    private static final String ALIAS_KEY_PREFIX = "ai.alias.";
    private static final String PROVIDER_TYPE_KEY_FMT = "ai.provider.%s.type";
    private static final String DEFAULT_PROVIDER_KEY = "ai.default.provider";
    private static final String DEFAULT_MODEL_KEY = "ai.default.model";
    private static final String DEFAULT_NAMESPACE = "default";
    private static final int MAX_DEPTH = 8;

    private final SettingService settingService;
    private final ModelCatalog modelCatalog;

    /**
     * Materialised endpoint of the resolution.
     *
     * @param provider         protocol wire-name ({@link ProviderType#wireName()}) —
     *                         drives adapter dispatch in {@link AiModelService}.
     * @param providerInstance instance label — used by {@code ChatBehaviorBuilder}
     *                         to read {@code ai.provider.<instance>.apiKey}/
     *                         {@code .baseUrl}, and by {@code ModelCatalog} to
     *                         look up metadata. Equals {@code provider} for direct
     *                         ProviderType specs; differs only when the spec
     *                         referenced a {@link Resolved named instance}
     *                         configured via {@code ai.provider.<instance>.type}.
     * @param modelName        wire model name handed to the provider API.
     * @param insecureTls    whether the instance's sidecar declared
     *                         {@code tlsInsecure: true} — chat and listing
     *                         calls for this instance skip TLS validation
     *                         (private-CA gateways). False for direct specs
     *                         and instances without the flag.
     * @param declaredBaseUrl  {@code baseUrl} of the instance's sidecar, or null. Only a
     *                         default: the setting {@code ai.provider.<instance>.baseUrl}
     *                         wins (see {@code ChatBehaviorBuilder.resolveBaseUrl}).
     */
    public record Resolved(
            String provider,
            String providerInstance,
            String modelName,
            boolean insecureTls,
            @Nullable String declaredBaseUrl) {
        /** Back-compat for callers that know no sidecar base URL. */
        public Resolved(String provider, String providerInstance, String modelName, boolean insecureTls) {
            this(provider, providerInstance, modelName, insecureTls, null);
        }

        /**
         * Back-compat factory for direct ProviderType specs where instance == provider
         * and no TLS relaxation is declared.
         */
        public static Resolved direct(String provider, String modelName) {
            return new Resolved(provider, provider, modelName, false);
        }

        /**
         * Back-compat for callers with no TLS statement — validated, as every
         * instance was before {@code tlsInsecure} existed.
         */
        public Resolved(String provider, String providerInstance, String modelName) {
            this(provider, providerInstance, modelName, false);
        }
    }

    /**
     * Resolves a non-null model spec. Falls through to the tenant
     * default when the value is the literal string {@code "default"}
     * with no rest.
     *
     * <p>{@code projectId}/{@code processId} drive the project cascade
     * for alias and default lookups; pass {@code null} to read from
     * {@code _tenant} only.
     */
    public Resolved resolve(String input, String tenantId, @Nullable String projectId, @Nullable String processId) {
        if (input == null || input.isBlank()) {
            return tenantDefault(tenantId, projectId, processId, "<missing input>");
        }
        return resolveCascade(input.trim(), tenantId, projectId, processId, new LinkedHashSet<>(), null);
    }

    /**
     * Resolution with its trail, for diagnostics (Insights). Same semantics
     * as {@link #resolve} — and the same {@link UnknownModelException} —
     * plus the alias specs that were expanded on the way, in order.
     *
     * @param chain            alias specs expanded before the final
     *                         {@code provider:model}; empty for a direct spec
     * @param viaTenantDefault the last alias was undefined in the
     *                         {@code default:} namespace and fell back to
     *                         {@code ai.default.provider}/{@code ai.default.model}
     */
    public record Traced(Resolved resolved, List<String> chain, boolean viaTenantDefault) {}

    public Traced resolveTraced(String input, String tenantId, @Nullable String projectId) {
        Trail trail = new Trail();
        Resolved resolved = input == null || input.isBlank()
                ? tenantDefault(tenantId, projectId, null, "<missing input>")
                : resolveCascade(input.trim(), tenantId, projectId, null, new LinkedHashSet<>(), trail);
        return new Traced(resolved, List.copyOf(trail.steps), trail.viaTenantDefault);
    }

    /** Mutable collector behind {@link #resolveTraced}; {@code null} on the hot path. */
    private static final class Trail {
        final List<String> steps = new ArrayList<>();
        boolean viaTenantDefault;
    }

    /**
     * Resolves an optional model spec. When {@code input} is
     * {@code null} or blank, returns the project-cascade default
     * ({@code ai.default.provider}/{@code ai.default.model}, looked up
     * via {@code getStringValueCascade}). Used by engines whose
     * {@code params.model} may or may not be set.
     *
     * <p>{@code projectId}/{@code processId} may be {@code null} —
     * the corresponding cascade layers are skipped.
     */
    public Resolved resolveOrDefault(
            @Nullable String input, String tenantId, @Nullable String projectId, @Nullable String processId) {
        if (input == null || input.isBlank()) {
            return tenantDefault(tenantId, projectId, processId, "<no override>");
        }
        return resolveCascade(input.trim(), tenantId, projectId, processId, new LinkedHashSet<>(), null);
    }

    /**
     * Splits the input on commas and resolves elements left-to-right.
     * Non-last elements whose alias/instance/provider is undefined return
     * {@code null} from {@link #resolveElement} and we move on; the last
     * element resolves with full single-element semantics, including the
     * {@code default:}-safety-net.
     *
     * <p>Each cascade element starts from a copy of the inherited
     * {@code seen} set so independent alias-chains don't pollute each
     * other's cycle detection.
     */
    private Resolved resolveCascade(
            String input,
            String tenantId,
            @Nullable String projectId,
            @Nullable String processId,
            Set<String> seen,
            @Nullable Trail trail) {
        List<String> elements = splitCascade(input);
        if (elements.isEmpty()) {
            throw new UnknownModelException("Model spec '" + input + "' has no usable elements");
        }
        int lastIdx = elements.size() - 1;
        for (int i = 0; i < lastIdx; i++) {
            @Nullable
            Resolved r = resolveElement(
                    elements.get(i), tenantId, projectId, processId, new LinkedHashSet<>(seen), false, trail);
            if (r != null) {
                return r;
            }
        }
        @Nullable
        Resolved last = resolveElement(
                elements.get(lastIdx), tenantId, projectId, processId, new LinkedHashSet<>(seen), true, trail);
        if (last == null) {
            // resolveElement with lastInCascade=true never returns null —
            // it either resolves, falls back to tenantDefault, or throws.
            throw new UnknownModelException("Cascade '" + input + "' exhausted with no resolution");
        }
        return last;
    }

    /**
     * Resolves a single cascade element. Returns {@code null} when
     * {@code lastInCascade=false} and the element is undefined (signals
     * the caller to try the next cascade element). When
     * {@code lastInCascade=true}, applies the documented single-element
     * semantics: {@code default:}-safety-net for unknown aliases, throws
     * for other namespaces.
     */
    private @Nullable Resolved resolveElement(
            String input,
            String tenantId,
            @Nullable String projectId,
            @Nullable String processId,
            Set<String> seen,
            boolean lastInCascade,
            @Nullable Trail trail) {
        if (!seen.add(input)) {
            throw new UnknownModelException("Alias cycle detected: " + String.join(" → ", seen) + " → " + input);
        }
        if (seen.size() > MAX_DEPTH) {
            throw new UnknownModelException(
                    "Alias resolution exceeded depth " + MAX_DEPTH + ": " + String.join(" → ", seen));
        }
        int colon = input.indexOf(':');
        if (colon <= 0 || colon == input.length() - 1) {
            throw new UnknownModelException(
                    "Model spec '" + input + "' must be '<provider>:<model>' or " + "'<alias-namespace>:<key>'");
        }
        String prefix = input.substring(0, colon).trim();
        String rest = input.substring(colon + 1).trim();
        if (prefix.isEmpty() || rest.isEmpty()) {
            throw new UnknownModelException("Model spec '" + input + "' has empty prefix or suffix");
        }

        // Direct provider, named provider instance, or instance declared by the
        // catalog sidecar — done. All three branches share the sidecar TLS
        // lookup, so tlsInsecure semantics stay identical across direct and
        // named-instance specs.
        @Nullable ProviderBinding binding = resolveProviderBinding(prefix, tenantId, projectId, processId);
        if (binding != null) {
            return new Resolved(
                    binding.wireName(),
                    binding.instance(),
                    rest,
                    declaredInsecureTls(tenantId, projectId, binding.instance()),
                    declaredBaseUrl(tenantId, projectId, binding.instance()));
        }

        // Alias lookup — project cascade. Alias target may itself be a
        // comma-cascade, so route through resolveCascade rather than
        // resolveElement directly.
        String settingKey = ALIAS_KEY_PREFIX + prefix + "." + rest;
        @Nullable String aliased = settingService.getStringValueCascade(tenantId, projectId, processId, settingKey);
        if (aliased != null && !aliased.isBlank()) {
            log.debug("AiModelResolver: alias '{}' → '{}'", input, aliased);
            if (trail != null) {
                trail.steps.add(input);
            }
            return resolveCascade(aliased.trim(), tenantId, projectId, processId, seen, trail);
        }

        // Alias undefined — non-last cascade elements skip to the next.
        if (!lastInCascade) {
            return null;
        }

        // Last element: safety net for `default:` namespace, else throw.
        if (DEFAULT_NAMESPACE.equals(prefix)) {
            log.debug("AiModelResolver: alias '{}' not configured, falling back to tenant default", input);
            if (trail != null) {
                trail.steps.add(input);
                trail.viaTenantDefault = true;
            }
            return tenantDefault(tenantId, projectId, processId, input);
        }

        throw new UnknownModelException("Unknown model spec '" + input + "' — neither a known "
                + "provider nor a configured alias. Known providers: "
                + knownProtocols()
                + "; expected setting: '" + settingKey + "'");
    }

    /**
     * Reads {@code wireType} off the provider sidecar for {@code instance},
     * or {@code null} when there is no sidecar / no such field. Blank is
     * treated as absent: a sidecar that only carries {@code maxTools} must
     * not turn into a resolution error.
     *
     * <p>Reads the catalog <em>snapshot</em>, so a sidecar written at
     * runtime becomes visible on the next refresh (30 min, or
     * {@code POST /brain/{tenant}/admin/ai-models/refresh}) — same latency
     * as for a newly added model document. A setting takes effect at once,
     * which is the second reason it stays the override.
     */
    private @Nullable String declaredWireType(String tenantId, @Nullable String projectId, String instance) {
        Object raw = modelCatalog
                .lookupProvider(tenantId, projectId, instance)
                .map(spec -> spec.get("wireType"))
                .orElse(null);
        if (!(raw instanceof String s) || s.isBlank()) {
            return null;
        }
        return s.trim();
    }

    /**
     * Whether the tenant's own {@code ai.provider.<instance>.baseUrl} settings count. Locked
     * tenants run on the endpoints of the bundled catalog only.
     */
    public boolean ownEndpointsAllowed(String tenantId) {
        return modelCatalog.ownModelsAllowed(tenantId);
    }

    /**
     * The endpoint a chat call on provider instance {@code instance} would use for
     * {@code tenantId}: the tenant's own {@code ai.provider.<instance>.baseUrl} when own
     * endpoints are allowed, otherwise the one the instance's sidecar declares (the Iris
     * catalog states it once for every tenant). {@code null} when neither exists.
     */
    public @Nullable String instanceBaseUrl(String tenantId, @Nullable String projectId, String instance) {
        Resolved probe = new Resolved(instance, instance, "", false, declaredBaseUrl(tenantId, projectId, instance));
        return ChatBehaviorBuilder.resolveBaseUrl(
                probe, tenantId, projectId, null, settingService, ownEndpointsAllowed(tenantId));
    }

    /**
     * {@code baseUrl} off the provider sidecar, or null. A sidecar published centrally
     * (the Iris catalog) states the endpoint once for every tenant; the setting
     * stays the override.
     */
    private @Nullable String declaredBaseUrl(String tenantId, @Nullable String projectId, String instance) {
        Object raw = modelCatalog
                .lookupProvider(tenantId, projectId, instance)
                .map(spec -> spec.get("baseUrl"))
                .orElse(null);
        return raw instanceof String s && !s.isBlank() ? s.trim() : null;
    }

    /**
     * Whether the instance's sidecar declares {@code tlsInsecure: true} —
     * same lookup and same snapshot latency as {@link #declaredWireType()},
     * so a sidecar written at runtime becomes visible on the next catalog
     * refresh. Absent / blank / non-boolean all mean "validated TLS" —
     * fail-closed on anything ambiguous.
     */
    private boolean declaredInsecureTls(String tenantId, @Nullable String projectId, String instance) {
        return modelCatalog
                .lookupProvider(tenantId, projectId, instance)
                .map(TlsInsecure::flagOf)
                .orElse(false);
    }

    /**
     * Normalises {@code params.model} / {@code params.provider} from an
     * engine-params map into a spec string suitable for
     * {@link #resolve} / {@link #resolveOrDefault}. Returns {@code null}
     * when no model is configured — caller should fall through to
     * tenant default.
     *
     * <p>Accepted shapes (single source of truth for both
     * {@code ChatBehaviorBuilder.readModelSpec} and
     * {@code LightLlmServiceImpl}):
     * <ul>
     *   <li>{@code params.model = "provider:model"} or
     *       {@code "alias:key"} — returned as-is, including comma-cascade
     *       forms like {@code "default:a,default:b"}.</li>
     *   <li>{@code params.model} + {@code params.provider} (legacy
     *       split-params) → {@code "provider:model"}.</li>
     *   <li>{@code params.model = "shortname"} (no colon, no provider) →
     *       {@code "default:shortname"}.</li>
     *   <li>Missing/blank/non-string {@code params.model} → {@code null}.</li>
     * </ul>
     */
    public static @Nullable String parseModelSpec(@Nullable Map<String, Object> params) {
        if (params == null) {
            return null;
        }
        String model = stringValue(params.get("model"));
        String provider = stringValue(params.get("provider"));
        if (model == null) {
            return null;
        }
        if (model.contains(":")) {
            return model;
        }
        if (provider != null) {
            return provider + ":" + model;
        }
        return "default:" + model;
    }

    private static @Nullable String stringValue(@Nullable Object v) {
        return (v instanceof String s && !s.isBlank()) ? s.trim() : null;
    }

    /**
     * Parses a comma-separated cascade spec into its trimmed,
     * non-empty elements. Tolerates incidental whitespace
     * ({@code "a , b"} ≡ {@code "a,b"}) and empty entries
     * ({@code "a,,b"} → {@code [a, b]}).
     */
    private static List<String> splitCascade(String input) {
        String[] parts = input.split(",");
        List<String> out = new ArrayList<>(parts.length);
        for (String p : parts) {
            String trimmed = p.trim();
            if (!trimmed.isEmpty()) {
                out.add(trimmed);
            }
        }
        return out;
    }

    /**
     * Protocol binding of a provider prefix: the concrete
     * {@link ProviderType} wire-name plus the instance label the settings
     * cascade addresses it by ({@code ai.provider.<instance>.*}). Both
     * equal the prefix for direct provider specs; they differ only for
     * named instances.
     */
    private record ProviderBinding(String wireName, String instance) {}

    /**
     * Binds a provider prefix to a protocol, in the documented order:
     * direct {@link ProviderType} wire-name → named instance via the
     * {@code ai.provider.<prefix>.type} setting → named instance via the
     * catalog sidecar's {@code wireType}. The setting wins over the
     * sidecar — it is the per-tenant override, the document is the
     * shipped default.
     *
     * <p>Returns {@code null} when the prefix is none of these — the
     * caller decides whether that means "try the alias namespace" (spec
     * resolution) or "misconfigured default" (tenant default).
     */
    private @Nullable ProviderBinding resolveProviderBinding(
            String prefix, String tenantId, @Nullable String projectId, @Nullable String processId) {
        if (isKnownProtocol(prefix)) {
            return new ProviderBinding(prefix, prefix);
        }

        String instanceTypeKey = String.format(PROVIDER_TYPE_KEY_FMT, prefix);
        @Nullable
        String instanceType = settingService.getStringValueCascade(tenantId, projectId, processId, instanceTypeKey);
        if (instanceType != null && !instanceType.isBlank()) {
            String typeWireName = instanceType.trim();
            if (!isKnownProtocol(typeWireName)) {
                throw new UnknownModelException("Provider instance '" + prefix + "' declares unknown type '"
                        + typeWireName + "' (setting '" + instanceTypeKey
                        + "). Known providers: " + knownProtocols());
            }
            log.debug("AiModelResolver: instance '{}' → type '{}'", prefix, typeWireName);
            return new ProviderBinding(typeWireName, prefix);
        }

        @Nullable String declaredType = declaredWireType(tenantId, projectId, prefix);
        if (declaredType != null) {
            if (!isKnownProtocol(declaredType)) {
                throw new UnknownModelException("Provider instance '" + prefix + "' declares unknown wireType '"
                        + declaredType + "' (document '"
                        + ModelCatalog.MODEL_PATH_PREFIX + prefix + "/_provider.yaml)'"
                        + ". Known providers: " + knownProtocols());
            }
            log.debug("AiModelResolver: instance '{}' → type '{}' (from _provider.yaml)", prefix, declaredType);
            return new ProviderBinding(declaredType, prefix);
        }
        return null;
    }

    /** A protocol this brain knows — see "Modality-neutral" in the class doc. */
    private static boolean isKnownProtocol(String wireName) {
        return ProviderType.fromWireName(wireName).isPresent();
    }

    private static List<String> knownProtocols() {
        return Arrays.stream(ProviderType.values()).map(ProviderType::wireName).toList();
    }

    private Resolved tenantDefault(
            String tenantId, @Nullable String projectId, @Nullable String processId, String triggeredBy) {
        @Nullable
        String provider = settingService.getStringValueCascade(tenantId, projectId, processId, DEFAULT_PROVIDER_KEY);
        @Nullable
        String model = settingService.getStringValueCascade(tenantId, projectId, processId, DEFAULT_MODEL_KEY);
        if (provider == null || provider.isBlank() || model == null || model.isBlank()) {
            throw new UnknownModelException("Cannot resolve '" + triggeredBy + "': tenant '" + tenantId
                    + "' has no '" + DEFAULT_PROVIDER_KEY + "' / '"
                    + DEFAULT_MODEL_KEY + "' settings");
        }
        String prefix = provider.trim();
        @Nullable ProviderBinding binding = resolveProviderBinding(prefix, tenantId, projectId, processId);
        if (binding == null) {
            throw new UnknownModelException("Cannot resolve '" + triggeredBy + "': '" + DEFAULT_PROVIDER_KEY
                    + "' value '" + provider + "' is neither a provider wire-name nor a configured named "
                    + "instance (no '" + String.format(PROVIDER_TYPE_KEY_FMT, prefix)
                    + "' setting, no " + ModelCatalog.MODEL_PATH_PREFIX + prefix
                    + "/_provider.yaml). Known providers: " + knownProtocols());
        }
        // Same sidecar TLS lookup as every direct spec — the default endpoint
        // must not silently re-enable validation that an explicit
        // 'provider:model' spec for the same instance skips.
        return new Resolved(
                binding.wireName(),
                binding.instance(),
                model.trim(),
                declaredInsecureTls(tenantId, projectId, binding.instance()),
                declaredBaseUrl(tenantId, projectId, binding.instance()));
    }

    /** Thrown when a model spec cannot be resolved. */
    public static class UnknownModelException extends RuntimeException {
        public UnknownModelException(String message) {
            super(message);
        }
    }
}
