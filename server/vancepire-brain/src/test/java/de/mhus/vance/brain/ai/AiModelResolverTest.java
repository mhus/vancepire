package de.mhus.vance.brain.ai;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import de.mhus.vance.shared.settings.SettingService;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * Tests for the alias-cascade resolution logic. Covers each branch of
 * the documented {@code <prefix>:<rest>}-rule:
 * <ol>
 *   <li>Direct provider:model — short-circuit.</li>
 *   <li>Configured alias — recursion.</li>
 *   <li>Unconfigured "default:" — falls back to tenant defaults.</li>
 *   <li>Unconfigured non-"default:" alias — throws.</li>
 * </ol>
 * Plus cycle detection and depth-limit (the safety net).
 */
class AiModelResolverTest {

    private SettingService settingService;
    private ModelCatalog modelCatalog;
    private AiModelResolver resolver;

    @BeforeEach
    void setUp() {
        settingService = mock(SettingService.class);
        modelCatalog = mock(ModelCatalog.class);
        resolver = new AiModelResolver(settingService, modelCatalog);
    }

    // ──── Direct provider:model ──────────────────────────────────────────

    @Test
    void resolve_directProviderModel_shortCircuits() {
        AiModelResolver.Resolved r = resolver.resolve("anthropic:claude-sonnet-4-5", "acme", "proj", null);

        assertThat(r.provider()).isEqualTo("anthropic");
        assertThat(r.modelName()).isEqualTo("claude-sonnet-4-5");
    }

    @Test
    void resolve_trimsWhitespace() {
        AiModelResolver.Resolved r = resolver.resolve("  anthropic:claude-sonnet-4-5  ", "acme", "proj", null);

        assertThat(r.provider()).isEqualTo("anthropic");
        assertThat(r.modelName()).isEqualTo("claude-sonnet-4-5");
    }

    // ──── Alias cascade ──────────────────────────────────────────────────

    @Test
    void resolve_aliasNamespace_recursesIntoConfiguredValue() {
        when(settingService.getStringValueCascade("acme", "proj", null, "ai.alias.default.fast"))
                .thenReturn("gemini:gemini-2.5-flash");

        AiModelResolver.Resolved r = resolver.resolve("default:fast", "acme", "proj", null);

        assertThat(r.provider()).isEqualTo("gemini");
        assertThat(r.modelName()).isEqualTo("gemini-2.5-flash");
    }

    @Test
    void resolve_aliasChain_recursesMultipleHops() {
        // default:tier1 → cheap:lookup → gemini:gemini-2.5-flash
        when(settingService.getStringValueCascade(any(), any(), any(), eq("ai.alias.default.tier1")))
                .thenReturn("cheap:lookup");
        when(settingService.getStringValueCascade(any(), any(), any(), eq("ai.alias.cheap.lookup")))
                .thenReturn("gemini:gemini-2.5-flash");

        AiModelResolver.Resolved r = resolver.resolve("default:tier1", "acme", null, null);

        assertThat(r.provider()).isEqualTo("gemini");
        assertThat(r.modelName()).isEqualTo("gemini-2.5-flash");
    }

    @Test
    void resolve_unknownDefaultAlias_fallsBackToTenantDefaults() {
        // Alias is not configured; key starts with "default:" → tenant fallback.
        when(settingService.getStringValueCascade(any(), any(), any(), eq("ai.alias.default.unknown")))
                .thenReturn(null);
        when(settingService.getStringValueCascade(any(), any(), any(), eq("ai.default.provider")))
                .thenReturn("anthropic");
        when(settingService.getStringValueCascade(any(), any(), any(), eq("ai.default.model")))
                .thenReturn("claude-sonnet-4-5");

        AiModelResolver.Resolved r = resolver.resolve("default:unknown", "acme", null, null);

        assertThat(r.provider()).isEqualTo("anthropic");
        assertThat(r.modelName()).isEqualTo("claude-sonnet-4-5");
    }

    @Test
    void resolve_unknownNonDefaultAlias_throws() {
        // Non-"default" namespace with no alias configured must NOT fall back —
        // surface the misconfiguration loudly.
        when(settingService.getStringValueCascade(any(), any(), any(), eq("ai.alias.cheap.unknown")))
                .thenReturn(null);

        assertThatThrownBy(() -> resolver.resolve("cheap:unknown", "acme", null, null))
                .isInstanceOf(AiModelResolver.UnknownModelException.class)
                .hasMessageContaining("cheap:unknown")
                .hasMessageContaining("ai.alias.cheap.unknown");
    }

    @Test
    void resolveOrDefault_blankInput_usesTenantDefaults() {
        when(settingService.getStringValueCascade(any(), any(), any(), eq("ai.default.provider")))
                .thenReturn("openai");
        when(settingService.getStringValueCascade(any(), any(), any(), eq("ai.default.model")))
                .thenReturn("gpt-4o-mini");

        AiModelResolver.Resolved r = resolver.resolveOrDefault(null, "acme", null, null);

        assertThat(r.provider()).isEqualTo("openai");
        assertThat(r.modelName()).isEqualTo("gpt-4o-mini");

        // And empty string treated the same.
        AiModelResolver.Resolved r2 = resolver.resolveOrDefault("  ", "acme", null, null);
        assertThat(r2.provider()).isEqualTo("openai");
    }

    @Test
    void tenantDefault_throws_whenSettingsMissing() {
        when(settingService.getStringValueCascade(any(), any(), any(), eq("ai.default.provider")))
                .thenReturn(null);
        when(settingService.getStringValueCascade(any(), any(), any(), eq("ai.default.model")))
                .thenReturn(null);

        assertThatThrownBy(() -> resolver.resolveOrDefault(null, "acme", null, null))
                .isInstanceOf(AiModelResolver.UnknownModelException.class)
                .hasMessageContaining("ai.default.provider");
    }

    // ──── Cycle and depth protection ─────────────────────────────────────

    @Test
    void resolve_cyclicAlias_throws() {
        when(settingService.getStringValueCascade(any(), any(), any(), eq("ai.alias.default.a")))
                .thenReturn("default:b");
        when(settingService.getStringValueCascade(any(), any(), any(), eq("ai.alias.default.b")))
                .thenReturn("default:a");

        assertThatThrownBy(() -> resolver.resolve("default:a", "acme", null, null))
                .isInstanceOf(AiModelResolver.UnknownModelException.class)
                .hasMessageContaining("cycle");
    }

    // ──── Named Provider Instances ───────────────────────────────────────

    @Test
    void resolve_namedInstance_resolvesViaInstanceType() {
        // `deepseek-direct` is not a ProviderType, but settings declare it
        // as an instance of the openai protocol.
        when(settingService.getStringValueCascade(any(), any(), any(), eq("ai.provider.deepseek-direct.type")))
                .thenReturn("openai");

        AiModelResolver.Resolved r = resolver.resolve("deepseek-direct:deepseek-v4-flash", "acme", "proj", null);

        assertThat(r.provider()).isEqualTo("openai");
        assertThat(r.providerInstance()).isEqualTo("deepseek-direct");
        assertThat(r.modelName()).isEqualTo("deepseek-v4-flash");
    }

    @Test
    void tenantDefault_namedProviderInstance_resolvesViaInstanceType() {
        // The tenant default pair goes through the same prefix binding as
        // an explicit '<instance>:<model>' spec — an 'ai.default.provider'
        // value that is a named instance must not leak into the wire-name
        // position (AiChatConfig would reject it as unknown provider).
        when(settingService.getStringValueCascade(any(), any(), any(), eq("ai.default.provider")))
                .thenReturn("acme-coding");
        when(settingService.getStringValueCascade(any(), any(), any(), eq("ai.default.model")))
                .thenReturn("acme-coding-pro");
        when(settingService.getStringValueCascade(any(), any(), any(), eq("ai.provider.acme-coding.type")))
                .thenReturn("openai");

        AiModelResolver.Resolved r = resolver.resolveOrDefault(null, "acme", null, null);

        assertThat(r.provider()).isEqualTo("openai");
        assertThat(r.providerInstance()).isEqualTo("acme-coding");
        assertThat(r.modelName()).isEqualTo("acme-coding-pro");
    }

    @Test
    void tenantDefault_namedProviderInstance_resolvesViaProviderSidecar() {
        when(settingService.getStringValueCascade(any(), any(), any(), eq("ai.default.provider")))
                .thenReturn("cortecs");
        when(settingService.getStringValueCascade(any(), any(), any(), eq("ai.default.model")))
                .thenReturn("llama-3.3-70b");
        when(modelCatalog.lookupProvider(any(), any(), eq("cortecs")))
                .thenReturn(Optional.of(Map.of("wireType", "openai")));

        AiModelResolver.Resolved r = resolver.resolveOrDefault(null, "acme", "proj", null);

        assertThat(r.provider()).isEqualTo("openai");
        assertThat(r.providerInstance()).isEqualTo("cortecs");
        assertThat(r.modelName()).isEqualTo("llama-3.3-70b");
    }

    @Test
    void tenantDefault_unknownProviderValue_throwsNamingTheSetting() {
        when(settingService.getStringValueCascade(any(), any(), any(), eq("ai.default.provider")))
                .thenReturn("no-such-provider");
        when(settingService.getStringValueCascade(any(), any(), any(), eq("ai.default.model")))
                .thenReturn("some-model");

        assertThatThrownBy(() -> resolver.resolveOrDefault(null, "acme", null, null))
                .isInstanceOf(AiModelResolver.UnknownModelException.class)
                .hasMessageContaining("ai.default.provider")
                .hasMessageContaining("no-such-provider")
                .hasMessageContaining("ai.provider.no-such-provider.type");
    }

    @Test
    void resolve_directProviderModel_instanceEqualsProvider() {
        // Backward-compat: direct ProviderType spec yields instance == provider.
        AiModelResolver.Resolved r = resolver.resolve("openai:gpt-4o-mini", "acme", null, null);

        assertThat(r.provider()).isEqualTo("openai");
        assertThat(r.providerInstance()).isEqualTo("openai");
        assertThat(r.modelName()).isEqualTo("gpt-4o-mini");
    }

    @Test
    void resolve_namedInstance_unknownType_throws() {
        when(settingService.getStringValueCascade(any(), any(), any(), eq("ai.provider.bogus-instance.type")))
                .thenReturn("not-a-real-provider");

        assertThatThrownBy(() -> resolver.resolve("bogus-instance:some-model", "acme", null, null))
                .isInstanceOf(AiModelResolver.UnknownModelException.class)
                .hasMessageContaining("bogus-instance")
                .hasMessageContaining("not-a-real-provider");
    }

    @Test
    void resolve_namedInstance_winsOverAliasLookup() {
        // If a prefix has BOTH ai.provider.<prefix>.type AND
        // ai.alias.<prefix>.<rest>, the instance binding wins — that's the
        // documented order: ProviderType → instance → alias.
        when(settingService.getStringValueCascade(any(), any(), any(), eq("ai.provider.deepseek-direct.type")))
                .thenReturn("openai");
        // Alias setting still being stubbed shouldn't be consulted.
        when(settingService.getStringValueCascade(
                        any(), any(), any(), eq("ai.alias.deepseek-direct.deepseek-v4-flash")))
                .thenReturn("gemini:should-not-be-used");

        AiModelResolver.Resolved r = resolver.resolve("deepseek-direct:deepseek-v4-flash", "acme", null, null);

        assertThat(r.provider()).isEqualTo("openai");
        assertThat(r.providerInstance()).isEqualTo("deepseek-direct");
        assertThat(r.modelName()).isEqualTo("deepseek-v4-flash");
    }

    // ──── Instance declared by the provider sidecar (_provider.yaml) ─────

    @Test
    void resolve_namedInstance_resolvesViaProviderSidecarWireType() {
        // No `ai.provider.cortecs.type` setting anywhere — the protocol is
        // declared once by the catalog, which is the fact an operator
        // already stated when adding the model directory.
        when(modelCatalog.lookupProvider("acme", "proj", "cortecs"))
                .thenReturn(Optional.of(Map.of("wireType", "openai")));

        AiModelResolver.Resolved r = resolver.resolve("cortecs:llama-3.3-70b", "acme", "proj", null);

        assertThat(r.provider()).isEqualTo("openai");
        assertThat(r.providerInstance()).isEqualTo("cortecs");
        assertThat(r.modelName()).isEqualTo("llama-3.3-70b");
    }

    @Test
    void resolve_sidecarTlsInsecure_flowsIntoResolved() {
        // Same sidecar, same lookup as wireType: an instance behind a
        // private CA declares tlsInsecure once, and chat + listing pick
        // it up from the resolution.
        when(modelCatalog.lookupProvider(any(), any(), eq("coding-proxy")))
                .thenReturn(Optional.of(Map.of("wireType", "openai", "tlsInsecure", true)));

        AiModelResolver.Resolved r = resolver.resolve("coding-proxy:gpt-5.5-codex", "acme", "proj", null);

        assertThat(r.provider()).isEqualTo("openai");
        assertThat(r.providerInstance()).isEqualTo("coding-proxy");
        assertThat(r.insecureTls()).isTrue();
    }

    @Test
    void resolve_sidecarWithoutTlsFlag_staysValidated() {
        when(modelCatalog.lookupProvider(any(), any(), eq("cortecs")))
                .thenReturn(Optional.of(Map.of("wireType", "openai")));

        AiModelResolver.Resolved r = resolver.resolve("cortecs:llama-3.3-70b", "acme", "proj", null);

        assertThat(r.insecureTls()).isFalse();
    }

    @Test
    void tenantDefault_honoursSidecarTlsInsecure() {
        // The default pair resolves through the same sidecar as an explicit
        // spec: a tlsInsecure flag on the default provider's sidecar must
        // not be dropped just because no alias was configured.
        when(settingService.getStringValueCascade(any(), any(), any(), eq("ai.default.provider")))
                .thenReturn("openai");
        when(settingService.getStringValueCascade(any(), any(), any(), eq("ai.default.model")))
                .thenReturn("gpt-4o-mini");
        when(modelCatalog.lookupProvider(any(), any(), eq("openai")))
                .thenReturn(Optional.of(Map.of("tlsInsecure", true)));

        AiModelResolver.Resolved r = resolver.resolveOrDefault(null, "acme", "proj", null);

        assertThat(r.provider()).isEqualTo("openai");
        assertThat(r.modelName()).isEqualTo("gpt-4o-mini");
        assertThat(r.insecureTls()).isTrue();
    }

    @Test
    void resolve_instanceTypeSetting_winsOverProviderSidecar() {
        // The setting is the per-tenant override; the sidecar is the shipped
        // default. A tenant that repoints an instance must not be silently
        // pulled back by a document.
        when(settingService.getStringValueCascade(any(), any(), any(), eq("ai.provider.cortecs.type")))
                .thenReturn("openai-experimental");
        when(modelCatalog.lookupProvider(any(), any(), eq("cortecs")))
                .thenReturn(Optional.of(Map.of("wireType", "openai")));

        AiModelResolver.Resolved r = resolver.resolve("cortecs:llama-3.3-70b", "acme", "proj", null);

        assertThat(r.provider()).isEqualTo("openai-experimental");
        assertThat(r.providerInstance()).isEqualTo("cortecs");
    }

    @Test
    void resolve_providerSidecarWithUnknownWireType_throwsNamingTheDocument() {
        // Falling through to the alias branch would report "alias not
        // configured" and name neither the bad value nor the file it is in.
        when(modelCatalog.lookupProvider(any(), any(), eq("cortecs")))
                .thenReturn(Optional.of(Map.of("wireType", "not-a-real-provider")));

        assertThatThrownBy(() -> resolver.resolve("cortecs:llama-3.3-70b", "acme", null, null))
                .isInstanceOf(AiModelResolver.UnknownModelException.class)
                .hasMessageContaining("not-a-real-provider")
                .hasMessageContaining("_vance/model/cortecs/_provider.yaml");
    }

    @Test
    void resolve_providerSidecarWithoutWireType_fallsThroughToAlias() {
        // A sidecar may exist only to state an endpoint fact such as
        // maxTools. That must not turn the prefix into a provider instance,
        // and must not become a resolution error either.
        when(modelCatalog.lookupProvider(any(), any(), eq("cheap"))).thenReturn(Optional.of(Map.of("maxTools", 128)));
        when(settingService.getStringValueCascade(any(), any(), any(), eq("ai.alias.cheap.lookup")))
                .thenReturn("gemini:gemini-2.5-flash");

        AiModelResolver.Resolved r = resolver.resolve("cheap:lookup", "acme", null, null);

        assertThat(r.provider()).isEqualTo("gemini");
        assertThat(r.providerInstance()).isEqualTo("gemini");
        assertThat(r.modelName()).isEqualTo("gemini-2.5-flash");
    }

    @Test
    void resolve_aliasInto_namedInstance() {
        // default:analyze → deepseek-direct:deepseek-v4-flash, where
        // deepseek-direct is a named instance of openai.
        when(settingService.getStringValueCascade(any(), any(), any(), eq("ai.alias.default.analyze")))
                .thenReturn("deepseek-direct:deepseek-v4-flash");
        when(settingService.getStringValueCascade(any(), any(), any(), eq("ai.provider.deepseek-direct.type")))
                .thenReturn("openai");

        AiModelResolver.Resolved r = resolver.resolve("default:analyze", "acme", null, null);

        assertThat(r.provider()).isEqualTo("openai");
        assertThat(r.providerInstance()).isEqualTo("deepseek-direct");
        assertThat(r.modelName()).isEqualTo("deepseek-v4-flash");
    }

    // ──── Validation ─────────────────────────────────────────────────────

    @Test
    void resolve_malformedSpec_throws() {
        // No colon
        assertThatThrownBy(() -> resolver.resolve("just-a-name", "acme", null, null))
                .isInstanceOf(AiModelResolver.UnknownModelException.class);

        // Empty prefix
        assertThatThrownBy(() -> resolver.resolve(":model", "acme", null, null))
                .isInstanceOf(AiModelResolver.UnknownModelException.class);

        // Empty suffix
        assertThatThrownBy(() -> resolver.resolve("provider:", "acme", null, null))
                .isInstanceOf(AiModelResolver.UnknownModelException.class);
    }

    // ──── Comma-cascade ─────────────────────────────────────────────────

    @Test
    void cascade_firstElementDefined_winsImmediately() {
        // default:arthur is configured → cascade stops at element 1.
        when(settingService.getStringValueCascade(any(), any(), any(), eq("ai.alias.default.arthur")))
                .thenReturn("anthropic:claude-opus-4");

        AiModelResolver.Resolved r = resolver.resolve("default:arthur,default:chat", "acme", "proj", null);

        assertThat(r.provider()).isEqualTo("anthropic");
        assertThat(r.modelName()).isEqualTo("claude-opus-4");
    }

    @Test
    void cascade_firstElementUndefined_fallsToSecond() {
        // default:arthur is NOT configured (returns null);
        // default:chat is configured → second wins.
        when(settingService.getStringValueCascade(any(), any(), any(), eq("ai.alias.default.arthur")))
                .thenReturn(null);
        when(settingService.getStringValueCascade(any(), any(), any(), eq("ai.alias.default.chat")))
                .thenReturn("gemini:gemini-2.5-flash");

        AiModelResolver.Resolved r = resolver.resolve("default:arthur,default:chat", "acme", "proj", null);

        assertThat(r.provider()).isEqualTo("gemini");
        assertThat(r.modelName()).isEqualTo("gemini-2.5-flash");
    }

    @Test
    void cascade_allDefaultElementsUndefined_lastFallsToTenantDefault() {
        // Neither alias configured; last element is "default:" → safety net.
        when(settingService.getStringValueCascade(any(), any(), any(), eq("ai.alias.default.arthur")))
                .thenReturn(null);
        when(settingService.getStringValueCascade(any(), any(), any(), eq("ai.alias.default.chat")))
                .thenReturn(null);
        when(settingService.getStringValueCascade(any(), any(), any(), eq("ai.default.provider")))
                .thenReturn("anthropic");
        when(settingService.getStringValueCascade(any(), any(), any(), eq("ai.default.model")))
                .thenReturn("claude-haiku-4-5");

        AiModelResolver.Resolved r = resolver.resolve("default:arthur,default:chat", "acme", null, null);

        assertThat(r.provider()).isEqualTo("anthropic");
        assertThat(r.modelName()).isEqualTo("claude-haiku-4-5");
    }

    @Test
    void cascade_nonDefaultLastElementUndefined_throws() {
        // Last element prefix is "cheap" (not "default") and unconfigured —
        // no safety net applies, must throw.
        when(settingService.getStringValueCascade(any(), any(), any(), eq("ai.alias.default.arthur")))
                .thenReturn(null);
        when(settingService.getStringValueCascade(any(), any(), any(), eq("ai.alias.cheap.lookup")))
                .thenReturn(null);

        assertThatThrownBy(() -> resolver.resolve("default:arthur,cheap:lookup", "acme", null, null))
                .isInstanceOf(AiModelResolver.UnknownModelException.class)
                .hasMessageContaining("cheap:lookup");
    }

    @Test
    void cascade_directProviderAsElement_winsRegardlessOfPosition() {
        // First element undefined, second is a direct provider:model → second wins.
        when(settingService.getStringValueCascade(any(), any(), any(), eq("ai.alias.default.arthur")))
                .thenReturn(null);

        AiModelResolver.Resolved r = resolver.resolve("default:arthur,openai:gpt-4o-mini", "acme", null, null);

        assertThat(r.provider()).isEqualTo("openai");
        assertThat(r.modelName()).isEqualTo("gpt-4o-mini");
    }

    @Test
    void cascade_namedInstanceAsElement_winsViaInstanceType() {
        // First element undefined, second is a named instance → second wins.
        when(settingService.getStringValueCascade(any(), any(), any(), eq("ai.alias.default.arthur")))
                .thenReturn(null);
        when(settingService.getStringValueCascade(any(), any(), any(), eq("ai.provider.deepseek-direct.type")))
                .thenReturn("openai");

        AiModelResolver.Resolved r =
                resolver.resolve("default:arthur,deepseek-direct:deepseek-v4-flash", "acme", null, null);

        assertThat(r.provider()).isEqualTo("openai");
        assertThat(r.providerInstance()).isEqualTo("deepseek-direct");
        assertThat(r.modelName()).isEqualTo("deepseek-v4-flash");
    }

    @Test
    void cascade_whitespaceAroundCommas_isTrimmed() {
        when(settingService.getStringValueCascade(any(), any(), any(), eq("ai.alias.default.arthur")))
                .thenReturn(null);
        when(settingService.getStringValueCascade(any(), any(), any(), eq("ai.alias.default.chat")))
                .thenReturn("gemini:gemini-2.5-flash");

        AiModelResolver.Resolved r = resolver.resolve("  default:arthur ,  default:chat  ", "acme", null, null);

        assertThat(r.provider()).isEqualTo("gemini");
        assertThat(r.modelName()).isEqualTo("gemini-2.5-flash");
    }

    @Test
    void cascade_emptyElementsBetweenCommas_areSkipped() {
        when(settingService.getStringValueCascade(any(), any(), any(), eq("ai.alias.default.arthur")))
                .thenReturn(null);
        when(settingService.getStringValueCascade(any(), any(), any(), eq("ai.alias.default.chat")))
                .thenReturn("gemini:gemini-2.5-flash");

        AiModelResolver.Resolved r = resolver.resolve("default:arthur,,default:chat", "acme", null, null);

        assertThat(r.provider()).isEqualTo("gemini");
        assertThat(r.modelName()).isEqualTo("gemini-2.5-flash");
    }

    @Test
    void cascade_singleElement_behavesIdenticallyToPreCascade() {
        // No comma → identical to before: configured alias resolves normally.
        when(settingService.getStringValueCascade(any(), any(), any(), eq("ai.alias.default.fast")))
                .thenReturn("gemini:gemini-2.5-flash");

        AiModelResolver.Resolved r = resolver.resolve("default:fast", "acme", null, null);

        assertThat(r.provider()).isEqualTo("gemini");
        assertThat(r.modelName()).isEqualTo("gemini-2.5-flash");
    }

    @Test
    void cascade_insideAliasTargetValue_isHonored() {
        // default:chat alias-value is itself a cascade. First sub-element
        // (cheap:lookup) undefined → second (gemini:...) wins.
        when(settingService.getStringValueCascade(any(), any(), any(), eq("ai.alias.default.chat")))
                .thenReturn("cheap:lookup,gemini:gemini-2.5-flash");
        when(settingService.getStringValueCascade(any(), any(), any(), eq("ai.alias.cheap.lookup")))
                .thenReturn(null);

        AiModelResolver.Resolved r = resolver.resolve("default:chat", "acme", null, null);

        assertThat(r.provider()).isEqualTo("gemini");
        assertThat(r.modelName()).isEqualTo("gemini-2.5-flash");
    }

    @Test
    void cascade_cycleAcrossAliasTargets_isDetected() {
        // default:a → "default:b" alias-value; default:b → "default:a" alias-value.
        // Each cascade-element starts with a fresh seen-set copy, so the
        // cycle is detected within an alias-chain.
        when(settingService.getStringValueCascade(any(), any(), any(), eq("ai.alias.default.a")))
                .thenReturn("default:b");
        when(settingService.getStringValueCascade(any(), any(), any(), eq("ai.alias.default.b")))
                .thenReturn("default:a");

        assertThatThrownBy(() -> resolver.resolve("default:a,default:c", "acme", null, null))
                .isInstanceOf(AiModelResolver.UnknownModelException.class)
                .hasMessageContaining("cycle");
    }

    @Test
    void cascade_undefinedFirstElement_doesNotFallToTenantDefault() {
        // The key cascade contract: a non-last "default:foo" alias-miss
        // must NOT trigger the tenant-default safety-net; it must skip
        // to the next cascade element instead.
        when(settingService.getStringValueCascade(any(), any(), any(), eq("ai.alias.default.arthur")))
                .thenReturn(null);
        when(settingService.getStringValueCascade(any(), any(), any(), eq("ai.alias.default.chat")))
                .thenReturn("openai:gpt-4o-mini");
        // ai.default.provider/model are configured — but should NOT win,
        // because the cascade has a second, defined element.
        when(settingService.getStringValueCascade(any(), any(), any(), eq("ai.default.provider")))
                .thenReturn("anthropic");
        when(settingService.getStringValueCascade(any(), any(), any(), eq("ai.default.model")))
                .thenReturn("claude-haiku-4-5");

        AiModelResolver.Resolved r = resolver.resolve("default:arthur,default:chat", "acme", null, null);

        // openai (cascade element wins), not anthropic (tenant default).
        assertThat(r.provider()).isEqualTo("openai");
        assertThat(r.modelName()).isEqualTo("gpt-4o-mini");
    }

    // ──── Traced resolution (Insights) ──────────────────────────────────

    @Test
    void resolveTraced_recordsEveryExpandedAlias_inOrder() {
        when(settingService.getStringValueCascade(any(), any(), any(), eq("ai.alias.default.tier1")))
                .thenReturn("cheap:lookup");
        when(settingService.getStringValueCascade(any(), any(), any(), eq("ai.alias.cheap.lookup")))
                .thenReturn("gemini:gemini-2.5-flash");

        AiModelResolver.Traced t = resolver.resolveTraced("default:tier1", "acme", "proj");

        assertThat(t.chain()).containsExactly("default:tier1", "cheap:lookup");
        assertThat(t.resolved().modelName()).isEqualTo("gemini-2.5-flash");
        assertThat(t.viaTenantDefault()).isFalse();
    }

    @Test
    void resolveTraced_skippedCascadeElements_stayOutOfTheChain() {
        // default:arthur undefined → next element default:chat is defined.
        when(settingService.getStringValueCascade(any(), any(), any(), eq("ai.alias.default.chat")))
                .thenReturn("anthropic:claude-haiku-4-5");

        AiModelResolver.Traced t = resolver.resolveTraced("default:arthur,default:chat", "acme", "proj");

        assertThat(t.chain()).containsExactly("default:chat");
        assertThat(t.resolved().modelName()).isEqualTo("claude-haiku-4-5");
    }

    @Test
    void resolveTraced_undefinedDefaultAlias_marksTenantDefault() {
        when(settingService.getStringValueCascade(any(), any(), any(), eq("ai.default.provider")))
                .thenReturn("anthropic");
        when(settingService.getStringValueCascade(any(), any(), any(), eq("ai.default.model")))
                .thenReturn("claude-sonnet-4-5");

        AiModelResolver.Traced t = resolver.resolveTraced("default:unknown", "acme", "proj");

        assertThat(t.chain()).containsExactly("default:unknown");
        assertThat(t.viaTenantDefault()).isTrue();
        assertThat(t.resolved().modelName()).isEqualTo("claude-sonnet-4-5");
    }

    @Test
    void resolveTraced_directSpec_hasEmptyChain() {
        AiModelResolver.Traced t = resolver.resolveTraced("openai:gpt-4o-mini", "acme", "proj");

        assertThat(t.chain()).isEmpty();
        assertThat(t.resolved().providerInstance()).isEqualTo("openai");
    }

    // ──── Protocols without a chat adapter ──────────────────────────────

    /**
     * {@code local} (offline whisper) and {@code systemone} have no chat
     * adapter, but they are protocols: the resolver binds them, and the
     * modality that cannot serve them refuses at dispatch. Requiring a chat
     * adapter here broke {@code default:stt → local:faster-whisper-small}.
     */
    @Test
    void resolve_sidecarWireTypeWithoutChatAdapter_binds() {
        when(settingService.getStringValueCascade(any(), any(), any(), eq("ai.alias.default.stt")))
                .thenReturn("local:faster-whisper-small");
        when(modelCatalog.lookupProvider(any(), any(), eq("local")))
                .thenReturn(Optional.of(Map.of("wireType", "local")));

        AiModelResolver.Resolved r = resolver.resolve("default:stt", "acme", "proj", null);

        assertThat(r.provider()).isEqualTo("local");
        assertThat(r.providerInstance()).isEqualTo("local");
        assertThat(r.modelName()).isEqualTo("faster-whisper-small");
    }

    @Test
    void resolve_directSpecOfProtocolWithoutChatAdapter_binds() {
        AiModelResolver.Resolved r = resolver.resolve("systemone:jev-1", "acme", "proj", null);

        assertThat(r.provider()).isEqualTo("systemone");
        assertThat(r.modelName()).isEqualTo("jev-1");
    }

    @Test
    void resolve_unknownSidecarWireType_stillFailsFast() {
        when(modelCatalog.lookupProvider(any(), any(), eq("weird")))
                .thenReturn(Optional.of(Map.of("wireType", "carrier-pigeon")));

        assertThatThrownBy(() -> resolver.resolve("weird:x", "acme", "proj", null))
                .isInstanceOf(AiModelResolver.UnknownModelException.class)
                .hasMessageContaining("carrier-pigeon");
    }

    // ──── Effective endpoint of an instance ──────────────────────────────

    @Test
    void instanceBaseUrl_fallsBackToTheSidecarDeclaration() {
        when(modelCatalog.ownModelsAllowed("acme")).thenReturn(true);
        when(modelCatalog.lookupProvider("acme", null, "iris"))
                .thenReturn(Optional.of(Map.of("baseUrl", "https://93.184.216.34/v1")));

        assertThat(resolver.instanceBaseUrl("acme", null, "iris")).isEqualTo("https://93.184.216.34/v1");
    }

    @Test
    void instanceBaseUrl_tenantSettingOverridesTheSidecarWhenOwnEndpointsAreAllowed() {
        when(modelCatalog.ownModelsAllowed("acme")).thenReturn(true);
        when(modelCatalog.lookupProvider("acme", null, "iris"))
                .thenReturn(Optional.of(Map.of("baseUrl", "https://93.184.216.34/v1")));
        when(settingService.getStringValueCascade("acme", null, null, "ai.provider.iris.baseUrl"))
                .thenReturn("https://93.184.216.35/v1");

        assertThat(resolver.instanceBaseUrl("acme", null, "iris")).isEqualTo("https://93.184.216.35/v1");
    }

    @Test
    void instanceBaseUrl_isNullWithoutSettingOrSidecar() {
        when(modelCatalog.lookupProvider(any(), any(), eq("iris"))).thenReturn(Optional.empty());

        assertThat(resolver.instanceBaseUrl("acme", null, "iris")).isNull();
    }
}
