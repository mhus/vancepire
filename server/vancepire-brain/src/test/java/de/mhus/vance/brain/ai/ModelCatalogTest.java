package de.mhus.vance.brain.ai;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import de.mhus.vance.api.insights.ModelCatalogLayer;
import de.mhus.vance.brain.ai.image.ImageModelInfo;
import de.mhus.vance.shared.document.DocumentDocument;
import de.mhus.vance.shared.document.DocumentService;
import de.mhus.vance.shared.home.HomeBootstrapService;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * Tests for the per-file model catalog with atomic-swap refresh.
 *
 * <p>Bundled layer is read from the real classpath under
 * {@code vance-defaults/_vance/model/**}; tenant/project layers are
 * faked by stubbing {@link DocumentService#findAllByPathPrefix} to
 * return mock {@link DocumentDocument}s with the path and YAML
 * content the test wants visible at that scope. Tests call
 * {@link ModelCatalog#refresh()} after stubbing so the snapshot
 * picks up the fixtures.
 */
class ModelCatalogTest {

    private static final String TENANT = "acme";
    private static final String PROJECT = "demo";
    private static final String VANCE_TENANT_PROJECT = HomeBootstrapService.TENANT_PROJECT_NAME;

    private DocumentService documentService;
    private ModelCatalog catalog;
    private List<DocumentDocument> overrideDocs;

    @BeforeEach
    void setUp() {
        documentService = mock(DocumentService.class);
        overrideDocs = new ArrayList<>();
        // Default: no override docs anywhere — the catalog falls back
        // to bundled-only.
        when(documentService.findAllByPathPrefix(ModelCatalog.MODEL_PATH_PREFIX))
                .thenReturn(overrideDocs);
        catalog = new ModelCatalog(documentService, new ModelQuirks());
    }

    // ──── Bundled-only behaviour (no scope) ────────────────────────────

    @Test
    void bundled_known_model_returns_canonical_metadata() {
        ModelInfo info = catalog.lookupOrDefault("anthropic", "claude-sonnet-4-5");

        assertThat(info.provider()).isEqualTo("anthropic");
        assertThat(info.modelName()).isEqualTo("claude-sonnet-4-5");
        assertThat(info.contextWindowTokens()).isEqualTo(200_000);
        assertThat(info.defaultMaxOutputTokens()).isEqualTo(8192);
        assertThat(info.size()).isEqualTo(ModelSize.LARGE);
        assertThat(info.capabilities())
                .containsExactlyInAnyOrder(ModelCapability.VISION, ModelCapability.PDF, ModelCapability.THINKING);
    }

    @Test
    void bundled_currentClaudeModels_thinkAdaptively_withRoomForIt() {
        for (String model : List.of("claude-opus-5-6", "claude-sonnet-5-6", "claude-fable-5-2", "claude-haiku-5-5")) {
            ModelInfo info = catalog.lookup("anthropic", model).orElseThrow();

            assertThat(info.contextWindowTokens()).as(model).isEqualTo(1_000_000);
            assertThat(info.defaultMaxOutputTokens()).as(model).isEqualTo(32_768);
            assertThat(info.thinkingMode()).as(model).isEqualTo(ThinkingMode.ADAPTIVE);
            assertThat(info.capabilities())
                    .as(model)
                    .contains(ModelCapability.VISION, ModelCapability.PDF, ModelCapability.THINKING);
            assertThat(info.pricing()).as(model).isNotNull();
        }
    }

    /** Haiku 5.5 may ignore a system message that follows a tool result. */
    @Test
    void bundled_haiku55_keepsSystemBlocksOutOfTheConversation() {
        assertThat(catalog.lookupOrDefault("anthropic", "claude-haiku-5-5").capabilities())
                .doesNotContain(ModelCapability.MID_CONVERSATION_SYSTEM);
        assertThat(catalog.lookupOrDefault("anthropic", "claude-opus-5-6").capabilities())
                .contains(ModelCapability.MID_CONVERSATION_SYSTEM);
    }

    @Test
    void bundled_unknown_model_returns_fallback_via_lookupOrDefault() {
        ModelInfo info = catalog.lookupOrDefault("nonexistent", "ghost-1");

        assertThat(info.provider()).isEqualTo("nonexistent");
        assertThat(info.modelName()).isEqualTo("ghost-1");
        assertThat(info.contextWindowTokens()).isEqualTo(8192);
        assertThat(info.capabilities()).isEmpty();
    }

    @Test
    void bundled_unknown_model_returns_empty_via_lookup() {
        assertThat(catalog.lookup("nonexistent", "ghost-1")).isEmpty();
    }

    /**
     * Every bundled provider directory declares its wire protocol. This is
     * no longer decorative metadata: {@code AiModelResolver} binds a
     * free-form instance name to a {@code ProviderType} through this field
     * when no {@code ai.provider.<instance>.type} setting exists. A sidecar
     * that loses its {@code wireType} makes its instance unresolvable, and
     * the failure surfaces as "alias not configured" at chat time.
     */
    @Test
    void bundled_providerSidecars_declareTheirWireType() {
        for (String instance :
                new String[] {"anthropic", "openai", "openai-experimental", "gemini", "ollama", "lmstudio", "cortecs"
                }) {
            assertThat(catalog.lookupProvider(null, null, instance))
                    .as("bundled _provider.yaml for instance '%s'", instance)
                    .hasValueSatisfying(spec -> assertThat(spec.get("wireType")).isInstanceOf(String.class));
        }
    }

    /**
     * `cortecs` is the bundled example of "gateway on a foreign wire":
     * a separate instance of the openai protocol, so its key and endpoint
     * stay separate from the real OpenAI ones. The bundled chat model
     * documents are the curated QA workhorses (they moved here from
     * `_vance/model/openai/` when cortecs became its own instance); the
     * rest of the catalogue comes from discovery. The one hand-written
     * image model doc (flux-2-klein-4b) exists because Cortecs'
     * /v1/models does not list image models.
     */
    @Test
    void bundled_cortecs_carriesCuratedChatModels_andDiscoveryDoesTheRest() {
        assertThat(catalog.lookupProvider(null, null, "cortecs"))
                .hasValueSatisfying(spec -> assertThat(spec.get("wireType")).isEqualTo("openai"));
        assertThat(catalog.listAll(null, null))
                .as("the curated workhorses ship bundled under the cortecs instance")
                .anyMatch(m -> "cortecs".equals(m.provider()) && "deepseek-v3.2".equals(m.modelName()));
        assertThat(catalog.listAllImages(null, null))
                .as("the one hand-written image model: not in /v1/models, so discovery cannot see it")
                .anyMatch(m -> "cortecs".equals(m.provider()) && "flux-2-klein-4b".equals(m.modelName()));
    }

    @Test
    void null_provider_or_model_returns_empty() {
        assertThat(catalog.lookup(null, null, null, "claude-sonnet-4-5")).isEmpty();
        assertThat(catalog.lookup(null, null, "anthropic", null)).isEmpty();
    }

    // ──── Wire-name encoded as nested directory (HF-style) ─────────────

    @Test
    void bundled_hf_style_wire_name_loaded_from_nested_directory() {
        // _vance/model/openrouter/anthropic/claude-haiku-4.5.yaml — wire name
        // recovered from the nested directory path. The document is generated
        // by `./wb models openrouter`: the context window follows the listing,
        // so the test only requires it to come from the file (not the 8K
        // fallback); the size is pinned by a family rule.
        ModelInfo info = catalog.lookupOrDefault("openrouter", "anthropic/claude-haiku-4.5");
        assertThat(info.contextWindowTokens()).isGreaterThan(8192);
        assertThat(info.size()).isEqualTo(ModelSize.SMALL);
    }

    @Test
    void bundled_explicit_wireName_field_carries_colon_tagged_name() {
        // _vance/model/ollama/qwen3-30b.yaml ships `wireName: "qwen3:30b"`
        // to encode the Ollama tag style without breaking filename safety.
        ModelInfo info = catalog.lookupOrDefault("ollama", "qwen3:30b");
        assertThat(info.contextWindowTokens()).isEqualTo(131_072);
        assertThat(info.stripThinkTags()).isTrue();
    }

    // ──── Project layer additive ───────────────────────────────────────

    @Test
    void project_adds_unknown_provider_model_combination() {
        stubModelDoc(TENANT, PROJECT, "openai/gpt-4o-acme.yaml", """
                contextWindowTokens: 128000
                defaultMaxOutputTokens: 4096
                size: LARGE
                capabilities: [vision]
                """);
        catalog.refresh();

        ModelInfo info = catalog.lookupOrDefault(TENANT, PROJECT, "openai", "gpt-4o-acme");

        assertThat(info.contextWindowTokens()).isEqualTo(128_000);
        assertThat(info.defaultMaxOutputTokens()).isEqualTo(4096);
        assertThat(info.size()).isEqualTo(ModelSize.LARGE);
        assertThat(info.capabilities()).containsExactly(ModelCapability.VISION);
    }

    // ──── Per-field override ───────────────────────────────────────────

    @Test
    void project_overrides_single_field_inherits_rest_from_bundled() {
        // Project caps output at 4K but says nothing else. Bundled
        // keeps contextWindow=200000, size=LARGE, capabilities=[vision,pdf,thinking].
        stubModelDoc(TENANT, PROJECT, "anthropic/claude-sonnet-4-5.yaml", """
                defaultMaxOutputTokens: 4096
                """);
        catalog.refresh();

        ModelInfo info = catalog.lookupOrDefault(TENANT, PROJECT, "anthropic", "claude-sonnet-4-5");

        assertThat(info.defaultMaxOutputTokens()).isEqualTo(4096);
        assertThat(info.contextWindowTokens()).isEqualTo(200_000);
        assertThat(info.size()).isEqualTo(ModelSize.LARGE);
        assertThat(info.capabilities())
                .containsExactlyInAnyOrder(ModelCapability.VISION, ModelCapability.PDF, ModelCapability.THINKING);
    }

    // ──── Three-layer merge (project beats tenant beats bundled) ───────

    @Test
    void three_layer_merge_project_beats_tenant_beats_bundled() {
        stubModelDoc(TENANT, VANCE_TENANT_PROJECT, "anthropic/claude-sonnet-4-5.yaml", """
                defaultMaxOutputTokens: 4096
                """);
        stubModelDoc(TENANT, PROJECT, "anthropic/claude-sonnet-4-5.yaml", """
                contextWindowTokens: 100000
                """);
        catalog.refresh();

        ModelInfo info = catalog.lookupOrDefault(TENANT, PROJECT, "anthropic", "claude-sonnet-4-5");

        assertThat(info.contextWindowTokens()).isEqualTo(100_000); // project
        assertThat(info.defaultMaxOutputTokens()).isEqualTo(4096); // tenant
        assertThat(info.size()).isEqualTo(ModelSize.LARGE); // bundled
    }

    // ──── Own-models lock (vancetope.model.custom) ─────────────────────

    @Test
    void lockedTenant_seesOnlyTheBundledCatalog_andIsReadAtLookupTime() {
        java.util.Set<String> locked = new java.util.HashSet<>();
        catalog = new ModelCatalog(documentService, new ModelQuirks(), tenantId -> !locked.contains(tenantId));
        stubModelDoc(TENANT, VANCE_TENANT_PROJECT, "own/my-model.yaml", "size: SMALL\n");
        stubModelDoc(TENANT, PROJECT, "anthropic/claude-sonnet-4-5.yaml", "contextWindowTokens: 100000\n");
        catalog.refresh();

        assertThat(catalog.lookup(TENANT, PROJECT, "own", "my-model")).isPresent();
        assertThat(catalog.lookupOrDefault(TENANT, PROJECT, "anthropic", "claude-sonnet-4-5")
                        .contextWindowTokens())
                .isEqualTo(100_000);

        locked.add(TENANT);

        assertThat(catalog.lookup(TENANT, PROJECT, "own", "my-model")).isEmpty();
        assertThat(catalog.lookupOrDefault(TENANT, PROJECT, "anthropic", "claude-sonnet-4-5")
                        .contextWindowTokens())
                .isEqualTo(200_000);
    }

    // ──── Capabilities list — replace, not concat ──────────────────────

    @Test
    void capability_midConversationSystem_parsesFromKebabCaseName() {
        // The YAML surface uses kebab-case; the enum value is the constant
        // name. Declaring it wrongly is a hard provider 400 on every call, so
        // the parse must be exact — see the ai-model-catalog manual.
        stubModelDoc(TENANT, PROJECT, "anthropic/claude-future.yaml", """
                contextWindowTokens: 200000
                size: LARGE
                capabilities: [mid-conversation-system]
                """);
        catalog.refresh();

        ModelInfo info = catalog.lookupOrDefault(TENANT, PROJECT, "anthropic", "claude-future");

        assertThat(info.capabilities()).containsExactly(ModelCapability.MID_CONVERSATION_SYSTEM);
    }

    @Test
    void thinkingMode_yamlWins_thenTheFamilyRule_thenAdaptive() {
        stubModelDoc(TENANT, PROJECT, "anthropic/claude-future.yaml", """
                contextWindowTokens: 200000
                """);
        stubModelDoc(TENANT, PROJECT, "anthropic/renamed-old-claude.yaml", """
                contextWindowTokens: 200000
                thinkingMode: budget
                """);
        catalog.refresh();

        assertThat(catalog.lookupOrDefault(TENANT, PROJECT, "anthropic", "claude-future")
                        .thinkingMode())
                .isEqualTo(ThinkingMode.ADAPTIVE);
        assertThat(catalog.lookupOrDefault(TENANT, PROJECT, "anthropic", "renamed-old-claude")
                        .thinkingMode())
                .isEqualTo(ThinkingMode.BUDGET);
        assertThat(catalog.lookupOrDefault(TENANT, PROJECT, "anthropic", "claude-sonnet-4-5")
                        .thinkingMode())
                .isEqualTo(ThinkingMode.BUDGET);
    }

    @Test
    void capabilities_are_replaced_not_concatenated() {
        // Bundled gives claude-sonnet-4-5 capabilities=[vision, pdf, thinking].
        // Project explicitly lists only [vision]. Final result: [vision].
        stubModelDoc(TENANT, PROJECT, "anthropic/claude-sonnet-4-5.yaml", """
                capabilities: [vision]
                """);
        catalog.refresh();

        ModelInfo info = catalog.lookupOrDefault(TENANT, PROJECT, "anthropic", "claude-sonnet-4-5");

        assertThat(info.capabilities()).containsExactly(ModelCapability.VISION);
    }

    // ──── System tenant layer (global before per-tenant) ───────────────

    @Test
    void systemTenant_overrides_bundled_for_all_tenants() {
        // System TENANT _vance, tenant-scope project _tenant — the global
        // maintainer layer that sits above every tenant's own overrides.
        stubModelDoc(ModelCatalog.SYSTEM_TENANT, VANCE_TENANT_PROJECT, "anthropic/claude-sonnet-4-5.yaml", """
                defaultMaxOutputTokens: 999
                """);
        catalog.refresh();

        // Tenant A sees the global override.
        ModelInfo info = catalog.lookupOrDefault("tenant-a", null, "anthropic", "claude-sonnet-4-5");
        assertThat(info.defaultMaxOutputTokens()).isEqualTo(999);

        // Tenant B sees the same global override.
        ModelInfo infoB = catalog.lookupOrDefault("tenant-b", null, "anthropic", "claude-sonnet-4-5");
        assertThat(infoB.defaultMaxOutputTokens()).isEqualTo(999);
    }

    // ──── Named provider instance fallback ─────────────────────────────

    @Test
    void namedInstance_withOwnSection_winsOverProtocolFallback() {
        // Tenant declares an instance "deepseek-direct" with its own metadata.
        stubModelDoc(TENANT, VANCE_TENANT_PROJECT, "deepseek-direct/deepseek-v4-flash.yaml", """
                contextWindowTokens: 1048576
                defaultMaxOutputTokens: 8192
                size: SMALL
                """);
        catalog.refresh();

        ModelInfo info = catalog.lookupOrDefault(TENANT, null, "deepseek-direct", "openai", "deepseek-v4-flash");

        assertThat(info.contextWindowTokens()).isEqualTo(1_048_576);
        assertThat(info.size()).isEqualTo(ModelSize.SMALL);
    }

    @Test
    void namedInstance_missingSection_fallsBackToProtocolType() {
        // No per-instance YAML — the lookup falls back to the protocol
        // type (openai) and finds the bundled entry for gpt-4o-mini.
        ModelInfo info = catalog.lookupOrDefault(TENANT, null, "my-openai-route", "openai", "gpt-4o-mini");

        assertThat(info.contextWindowTokens()).isEqualTo(128_000);
        assertThat(info.size()).isEqualTo(ModelSize.SMALL);
    }

    @Test
    void namedInstance_unknownEverywhere_returnsConservativeFallback() {
        ModelInfo info = catalog.lookupOrDefault(TENANT, null, "exotic-instance", "openai", "fictional-model");

        assertThat(info.contextWindowTokens()).isEqualTo(8192);
        assertThat(info.provider()).isEqualTo("exotic-instance");
    }

    // ──── kind discriminator (chat vs. image) ──────────────────────────

    @Test
    void chat_lookup_filters_image_kind_entries() {
        // Tenant adds an image-kind entry with the same wire name as a
        // chat entry. The chat lookup must skip it.
        stubModelDoc(TENANT, VANCE_TENANT_PROJECT, "openai/gpt-image-1.yaml", """
                kind: image
                supportedAspectRatios: ["1:1"]
                costPerImage:
                  standard: 0.04
                maxPromptChars: 4000
                """);
        catalog.refresh();

        assertThat(catalog.lookup(TENANT, null, "openai", "gpt-image-1")).isEmpty();
    }

    @Test
    void image_lookup_returns_bundled_gpt_image_1() {
        ImageModelInfo info =
                catalog.lookupImage(null, null, "openai", "gpt-image-1").orElseThrow();

        assertThat(info.provider()).isEqualTo("openai");
        assertThat(info.modelName()).isEqualTo("gpt-image-1");
        assertThat(info.maxPromptChars()).isEqualTo(4000);
        assertThat(info.timeoutSeconds()).isEqualTo(360);
        assertThat(info.supportedAspectRatios()).containsExactlyInAnyOrder("1:1", "16:9", "9:16", "4:3", "3:4");
        assertThat(info.costFor("standard")).isEqualTo(0.04);
        assertThat(info.costFor("hd")).isEqualTo(0.08);
    }

    @Test
    void image_lookup_returns_bundled_gemini_flash_image() {
        ImageModelInfo info = catalog.lookupImage(null, null, "gemini", "gemini-2.5-flash-image")
                .orElseThrow();

        assertThat(info.timeoutSeconds()).isEqualTo(90);
        assertThat(info.maxPromptChars()).isEqualTo(480);
        // $0.039 per image per Google's published rate (1290 output tokens).
        assertThat(info.costFor("standard")).isEqualTo(0.039);
        assertThat(info.costFor("hd")).isNull();
    }

    @Test
    void image_lookup_returns_bundled_cortecs_flux_klein() {
        ImageModelInfo info =
                catalog.lookupImage(null, null, "cortecs", "flux-2-klein-4b").orElseThrow();

        assertThat(info.provider()).isEqualTo("cortecs");
        assertThat(info.modelName()).isEqualTo("flux-2-klein-4b");
        assertThat(info.timeoutSeconds()).isEqualTo(90);
        assertThat(info.maxPromptChars()).isEqualTo(2000);
        // The OpenAiImageProvider size mapping is the source of the
        // ratio list — anything beyond these five would surface as
        // `size: auto`, which the FLUX endpoint has not been verified for.
        assertThat(info.supportedAspectRatios()).containsExactlyInAnyOrder("1:1", "16:9", "9:16", "4:3", "3:4");
        assertThat(info.costFor("standard")).isEqualTo(0.014);
        assertThat(info.costFor("hd")).isNull();
    }

    /**
     * Every Gemini 3 image wire name — stable, preview and the
     * nano-banana vendor alias — must classify as {@code image} and carry
     * a price. Without a bundled entry they default to chat and drop out
     * of the {@code ai-image-models} pickers entirely.
     */
    @Test
    void image_lookup_covers_the_whole_gemini_3_image_family() {
        List<String> proTier = List.of("gemini-3-pro-image", "gemini-3-pro-image-preview", "nano-banana-pro-preview");
        for (String model : proTier) {
            ImageModelInfo info = catalog.lookupImage(null, null, "gemini", model)
                    .orElseThrow(() -> new AssertionError("not an image model: " + model));
            assertThat(info.costFor("standard")).as(model).isEqualTo(0.134);
            assertThat(info.timeoutSeconds()).as(model).isEqualTo(360);
            assertThat(info.maxPromptChars()).as(model).isEqualTo(4000);
            assertThat(info.supportedAspectRatios()).as(model).contains("21:9", "4:5", "1:1");
        }

        List<String> flashTier = List.of("gemini-3.1-flash-image", "gemini-3.1-flash-image-preview");
        for (String model : flashTier) {
            ImageModelInfo info = catalog.lookupImage(null, null, "gemini", model)
                    .orElseThrow(() -> new AssertionError("not an image model: " + model));
            assertThat(info.costFor("standard")).as(model).isEqualTo(0.067);
            assertThat(info.timeoutSeconds()).as(model).isEqualTo(180);
        }
    }

    @Test
    void gemini_3_image_models_are_not_offered_as_chat_models() {
        // The mirror image of the bug that motivated these entries: a
        // kind:image model must not show up in the chat-model picker.
        assertThat(catalog.lookup(null, null, "gemini", "gemini-3-pro-image")).isEmpty();
        assertThat(catalog.lookup(null, null, "gemini", "gemini-3.1-flash-image"))
                .isEmpty();
    }

    @Test
    void every_bundled_image_model_carries_a_standard_price_or_vendor_cost() {
        // An empty costPerImage silently degrades ImageCallTracker to
        // counting-without-billing, so a bundled entry must always price —
        // EXCEPT models of the openrouter instance: their dedicated provider
        // books the real per-call cost from the response's usage.cost
        // (effectiveCostUsd prefers the vendor fact), and their billing is
        // token- or megapixel-based, which a flat costPerImage cannot
        // express. For those, maxInputReferences >= 0 is enough: the edit
        // gate and the cost header work without a flat estimate.
        assertThat(catalog.listAllImages(null, null))
                .isNotEmpty()
                .allSatisfy(info -> assertThat(info.costFor("standard") != null || "openrouter".equals(info.provider()))
                        .as(info.provider() + ":" + info.modelName())
                        .isTrue());
    }

    @Test
    void image_lookup_filters_chat_kind_entries() {
        assertThat(catalog.lookupImage(null, null, "anthropic", "claude-sonnet-4-5"))
                .isEmpty();
    }

    @Test
    void image_lookup_unknown_model_returns_empty() {
        assertThat(catalog.lookupImage(null, null, "openai", "ghost-image-9000"))
                .isEmpty();
    }

    @Test
    void listAll_excludes_image_kind_entries() {
        List<ModelInfo> chats = catalog.listAll(null, null);

        assertThat(chats).noneMatch(m -> "gpt-image-1".equals(m.modelName()));
        assertThat(chats).noneMatch(m -> "gemini-2.5-flash-image".equals(m.modelName()));
        assertThat(chats).anyMatch(m -> "claude-sonnet-4-5".equals(m.modelName()));
    }

    @Test
    void listAllImages_returns_only_image_kind_entries() {
        List<ImageModelInfo> images = catalog.listAllImages(null, null);

        assertThat(images).isNotEmpty();
        assertThat(images).anyMatch(m -> "gpt-image-1".equals(m.modelName()));
        assertThat(images).anyMatch(m -> "gemini-2.5-flash-image".equals(m.modelName()));
        assertThat(images).anyMatch(m -> "imagen-3.0-generate-002".equals(m.modelName()));
    }

    // ──── Pricing block parsing ────────────────────────────────────────

    /**
     * The cortecs rates are snapshots that {@code ./wb models cortecs}
     * rewrites from the live listing, so the test checks that the bundled
     * block parses into sane values — not what the rates currently are.
     */
    @Test
    void bundled_glm_5_2_has_cortecs_pricing() {
        ModelInfo info = catalog.lookupOrDefault("cortecs", "glm-5.2");
        assertThat(info.pricing()).isNotNull();
        assertThat(info.pricing().currency()).isEqualTo("EUR");
        assertThat(info.pricing().inputPerMTok()).isPositive();
        assertThat(info.pricing().outputPerMTok())
                .isGreaterThanOrEqualTo(info.pricing().inputPerMTok());
        assertThat(info.pricing().cacheReadPerMTok())
                .isNotNull()
                .isPositive()
                .isLessThan(info.pricing().inputPerMTok());
    }

    /**
     * Guards the fix for a report that showed every non-glm model as
     * unused: the usage ledger drops nothing, but a model with no
     * {@code pricing:} block still costs nothing, so the models we
     * actually run must carry rates.
     */
    @Test
    void bundled_cortecs_workhorses_are_priced() {
        for (String model : List.of("kimi-k3", "deepseek-v4-pro", "deepseek-v4-flash-0731", "glm-5.1", "glm-5.3")) {
            ModelInfo info = catalog.lookupOrDefault("cortecs", model);
            assertThat(info.pricing()).as("pricing for %s", model).isNotNull();
            assertThat(info.pricing().currency()).isEqualTo("EUR");
            assertThat(info.pricing().inputPerMTok()).isGreaterThan(0.0);
            assertThat(info.pricing().outputPerMTok()).isGreaterThan(0.0);
        }
    }

    @Test
    void bundled_sonnet_4_5_has_anthropic_pricing_including_cache() {
        ModelInfo info = catalog.lookupOrDefault("anthropic", "claude-sonnet-4-5");
        assertThat(info.pricing()).isNotNull();
        assertThat(info.pricing().currency()).isEqualTo("USD");
        assertThat(info.pricing().inputPerMTok()).isEqualTo(3.00);
        assertThat(info.pricing().outputPerMTok()).isEqualTo(15.00);
        assertThat(info.pricing().cacheReadPerMTok()).isEqualTo(0.30);
        assertThat(info.pricing().cacheWritePerMTok()).isEqualTo(3.75);
    }

    @Test
    void model_without_pricing_block_returns_null() {
        // Stubbed rather than pointing at a bundled entry: the bundled
        // catalog is being filled in over time (an unpriced model shows up
        // as a gap in the usage report's coverage), so naming a real one
        // here would make this test fail the day someone prices it.
        stubModelDoc(TENANT, PROJECT, "openai/priceless-1.yaml", """
                contextWindowTokens: 8192
                size: SMALL
                """);
        catalog.refresh();

        ModelInfo info = catalog.lookupOrDefault(TENANT, PROJECT, "openai", "priceless-1");
        assertThat(info.pricing()).isNull();
    }

    @Test
    void locallyHostedModelsDeclareAnExplicitZeroRate() {
        // "No pricing block" has to mean "price unknown" and nothing else —
        // it is what the usage report counts against its coverage. A model
        // that genuinely costs nothing says so, instead of being
        // indistinguishable from one whose price we simply never entered.
        // Keyed by wireName, like the neighbouring ollama test above.
        ModelInfo info = catalog.lookupOrDefault("ollama", "qwen3:8b");
        assertThat(info.pricing()).isNotNull();
        assertThat(info.pricing().inputPerMTok()).isZero();
        assertThat(info.pricing().outputPerMTok()).isZero();
    }

    @Test
    void project_pricing_overrides_bundled() {
        stubModelDoc(TENANT, PROJECT, "cortecs/glm-5.2.yaml", """
                pricing:
                  currency: USD
                  inputPerMTok: 0.50
                  outputPerMTok: 2.00
                """);
        catalog.refresh();

        ModelInfo info = catalog.lookupOrDefault(TENANT, PROJECT, "cortecs", "glm-5.2");
        assertThat(info.pricing()).isNotNull();
        assertThat(info.pricing().currency()).isEqualTo("USD");
        assertThat(info.pricing().inputPerMTok()).isEqualTo(0.50);
        assertThat(info.pricing().outputPerMTok()).isEqualTo(2.00);
    }

    // ──── outputTokenParam cascade (YAML → quirk pattern → default) ────

    @Test
    void outputTokenParam_defaults_to_maxTokens_for_ordinary_models() {
        ModelInfo info = catalog.lookupOrDefault("openai", "gpt-4o");
        assertThat(info.outputTokenParam()).isEqualTo(OutputTokenParam.MAX_TOKENS);
    }

    @Test
    void outputTokenParam_comes_from_quirk_pattern_for_reasoning_families() {
        // gpt-5.6-sol.yaml carries no outputTokenParam — the bundled
        // "gpt-5*" quirk rule supplies it.
        ModelInfo info = catalog.lookupOrDefault("openai", "gpt-5.6-sol");
        assertThat(info.outputTokenParam()).isEqualTo(OutputTokenParam.MAX_COMPLETION_TOKENS);
    }

    @Test
    void outputTokenParam_quirk_pattern_applies_to_uncatalogued_model() {
        // No YAML for this one at all — the family pattern still holds,
        // otherwise a not-yet-catalogued gpt-5 variant would 400.
        ModelInfo info = catalog.lookupOrDefault("openai", "gpt-5.9-ghost");
        assertThat(info.outputTokenParam()).isEqualTo(OutputTokenParam.MAX_COMPLETION_TOKENS);
    }

    @Test
    void outputTokenParam_explicit_yaml_beats_quirk_pattern() {
        // A gateway that proxies gpt-5 on the older wire dialect can
        // opt back out per model.
        stubModelDoc(TENANT, PROJECT, "openai/gpt-5.6-sol.yaml", """
                outputTokenParam: max_tokens
                """);
        catalog.refresh();

        ModelInfo info = catalog.lookupOrDefault(TENANT, PROJECT, "openai", "gpt-5.6-sol");
        assertThat(info.outputTokenParam()).isEqualTo(OutputTokenParam.MAX_TOKENS);
    }

    @Test
    void unsupportedParams_comeFromQuirkPattern_andCanBeClearedPerModel() {
        ModelInfo bundled = catalog.lookupOrDefault("openai", "gpt-5.6-sol");
        assertThat(bundled.unsupportedParams()).contains(SamplingParam.TEMPERATURE);

        // An empty list is a statement, not a no-op: "this deployment
        // accepts everything" has to be able to beat the pattern.
        stubModelDoc(TENANT, PROJECT, "openai/gpt-5.6-sol.yaml", """
                unsupportedParams: []
                """);
        catalog.refresh();

        ModelInfo overridden = catalog.lookupOrDefault(TENANT, PROJECT, "openai", "gpt-5.6-sol");
        assertThat(overridden.unsupportedParams()).isEmpty();
    }

    @Test
    void reasoningEffortWhenOff_comesFromQuirkPattern() {
        assertThat(catalog.lookupOrDefault("openai", "gpt-5.6-sol").reasoningEffortWhenOff())
                .isEqualTo("none");
        assertThat(catalog.lookupOrDefault("openai", "gpt-4o").reasoningEffortWhenOff())
                .isNull();
    }

    @Test
    void gpt56_doesNotAdvertiseThinking_soRecipesCannotReEnableReasoning() {
        // The catalog is what gates reasoning_effort; see the comment in
        // the model YAML. If someone re-adds the capability, tool-carrying
        // turns start failing with HTTP 400 again.
        assertThat(catalog.lookupOrDefault("openai", "gpt-5.6-sol").capabilities())
                .doesNotContain(ModelCapability.THINKING);
    }

    // ──── Atomic-swap refresh semantics ────────────────────────────────

    @Test
    void refresh_returns_counters_with_bundled_load() {
        ModelCatalog.RefreshResult result = catalog.refresh();
        assertThat(result.bundledModelsLoaded()).isGreaterThan(50);
        assertThat(result.bundledProvidersLoaded()).isGreaterThanOrEqualTo(5);
        assertThat(result.durationMs()).isGreaterThanOrEqualTo(0);
    }

    @Test
    void refresh_picks_up_newly_added_override_doc() {
        // Round 1: no overrides → bundled value.
        ModelInfo before = catalog.lookupOrDefault(TENANT, PROJECT, "anthropic", "claude-sonnet-4-5");
        assertThat(before.contextWindowTokens()).isEqualTo(200_000);

        // Round 2: add an override and re-refresh.
        stubModelDoc(TENANT, PROJECT, "anthropic/claude-sonnet-4-5.yaml", """
                contextWindowTokens: 50000
                """);
        catalog.refresh();

        ModelInfo after = catalog.lookupOrDefault(TENANT, PROJECT, "anthropic", "claude-sonnet-4-5");
        assertThat(after.contextWindowTokens()).isEqualTo(50_000);
    }

    // ──── Provider metadata (_provider.yaml) ───────────────────────────

    @Test
    void provider_metadata_loaded_from_bundled_provider_yaml() {
        // Bundled anthropic/_provider.yaml carries wireType=anthropic.
        var provider = catalog.lookupProvider(null, null, "anthropic").orElseThrow();
        assertThat(provider.get("wireType")).isEqualTo("anthropic");
        assertThat(provider.get("displayName")).isEqualTo("Anthropic");
    }

    @Test
    void provider_metadata_override_merges_per_field() {
        // Tenant overrides only the baseUrl of the openai provider for
        // their private vLLM endpoint.
        stubModelDoc(TENANT, VANCE_TENANT_PROJECT, "openai/_provider.yaml", """
                baseUrl: https://vllm.internal/v1
                """);
        catalog.refresh();

        var provider = catalog.lookupProvider(TENANT, null, "openai").orElseThrow();
        assertThat(provider.get("baseUrl")).isEqualTo("https://vllm.internal/v1");
        assertThat(provider.get("wireType")).isEqualTo("openai"); // inherited
    }

    // ──── Auto layer (_vance/model-auto/**) ────────────────────────────

    @Test
    void auto_doc_is_visible_in_lookup_without_manual() {
        // Discovery wrote a doc with just existence + context-window;
        // no manual override at this scope.
        stubAutoModelDoc(TENANT, VANCE_TENANT_PROJECT, "openai/gpt-5-turbo.yaml", """
                contextWindowTokens: 400000
                kind: chat
                discoveredBy: discovery-job
                """);
        catalog.refresh();

        ModelInfo info = catalog.lookupOrDefault(TENANT, null, "openai", "gpt-5-turbo");
        assertThat(info.contextWindowTokens()).isEqualTo(400_000);
    }

    @Test
    void manual_beats_auto_at_same_scope() {
        // Discovery says context-window=200000; operator manually pinned
        // it to 500000 in the manual layer. Manual wins.
        stubAutoModelDoc(TENANT, VANCE_TENANT_PROJECT, "openai/gpt-5.yaml", """
                contextWindowTokens: 200000
                """);
        stubModelDoc(TENANT, VANCE_TENANT_PROJECT, "openai/gpt-5.yaml", """
                contextWindowTokens: 500000
                """);
        catalog.refresh();

        ModelInfo info = catalog.lookupOrDefault(TENANT, null, "openai", "gpt-5");
        assertThat(info.contextWindowTokens()).isEqualTo(500_000);
    }

    @Test
    void auto_and_manual_merge_per_field_within_one_scope() {
        // Discovery writes only contextWindowTokens; pricing is in the
        // manual layer at the same scope. Final view has both.
        stubAutoModelDoc(TENANT, VANCE_TENANT_PROJECT, "openai/new-model.yaml", """
                contextWindowTokens: 128000
                kind: chat
                """);
        stubModelDoc(TENANT, VANCE_TENANT_PROJECT, "openai/new-model.yaml", """
                size: SMALL
                pricing:
                  currency: USD
                  inputPerMTok: 1.0
                  outputPerMTok: 4.0
                """);
        catalog.refresh();

        ModelInfo info = catalog.lookupOrDefault(TENANT, null, "openai", "new-model");
        assertThat(info.contextWindowTokens()).isEqualTo(128_000); // auto
        assertThat(info.size()).isEqualTo(ModelSize.SMALL); // manual
        assertThat(info.pricing()).isNotNull();
        assertThat(info.pricing().inputPerMTok()).isEqualTo(1.0); // manual
    }

    @Test
    void project_auto_beats_tenant_manual_for_innermost_wins() {
        // Cascade ordering: project-* beats tenant-* regardless of layer
        // kind. Bundled claude-sonnet-4-5 has contextWindow=200000;
        // tenant-manual sets it to 100000; project-auto sets to 50000.
        // Lookup at (tenant, project): project-auto wins.
        stubModelDoc(TENANT, VANCE_TENANT_PROJECT, "anthropic/claude-sonnet-4-5.yaml", """
                contextWindowTokens: 100000
                """);
        stubAutoModelDoc(TENANT, PROJECT, "anthropic/claude-sonnet-4-5.yaml", """
                contextWindowTokens: 50000
                """);
        catalog.refresh();

        ModelInfo info = catalog.lookupOrDefault(TENANT, PROJECT, "anthropic", "claude-sonnet-4-5");
        assertThat(info.contextWindowTokens()).isEqualTo(50_000);
    }

    // ──── LLM-friendly parsing tolerance ───────────────────────────────

    @Test
    void boolean_field_accepts_integer_one_as_true() {
        // LLM occasionally writes `stripThinkTags: 1` instead of `true`.
        stubModelDoc(TENANT, VANCE_TENANT_PROJECT, "openai/llm-quirk-model.yaml", """
                contextWindowTokens: 1000
                stripThinkTags: 1
                """);
        catalog.refresh();
        ModelInfo info = catalog.lookupOrDefault(TENANT, null, "openai", "llm-quirk-model");
        assertThat(info.stripThinkTags()).isTrue();
    }

    @Test
    void boolean_field_accepts_yes_no_on_off() {
        stubModelDoc(TENANT, VANCE_TENANT_PROJECT, "openai/llm-bool-yes.yaml", """
                contextWindowTokens: 1000
                stripThinkTags: yes
                """);
        stubModelDoc(TENANT, VANCE_TENANT_PROJECT, "openai/llm-bool-off.yaml", """
                contextWindowTokens: 1000
                stripThinkTags: off
                """);
        catalog.refresh();
        assertThat(catalog.lookupOrDefault(TENANT, null, "openai", "llm-bool-yes")
                        .stripThinkTags())
                .isTrue();
        assertThat(catalog.lookupOrDefault(TENANT, null, "openai", "llm-bool-off")
                        .stripThinkTags())
                .isFalse();
    }

    @Test
    void integer_field_accepts_underscore_and_comma_separators() {
        // YAML quotes the value because `200_000` would otherwise parse
        // as a string anyway; LLMs do this when reading a number off a
        // page that included thousand separators.
        stubModelDoc(TENANT, VANCE_TENANT_PROJECT, "openai/llm-int.yaml", """
                contextWindowTokens: "200_000"
                """);
        stubModelDoc(TENANT, VANCE_TENANT_PROJECT, "openai/llm-int-comma.yaml", """
                contextWindowTokens: "200,000"
                """);
        catalog.refresh();
        assertThat(catalog.lookupOrDefault(TENANT, null, "openai", "llm-int").contextWindowTokens())
                .isEqualTo(200_000);
        assertThat(catalog.lookupOrDefault(TENANT, null, "openai", "llm-int-comma")
                        .contextWindowTokens())
                .isEqualTo(200_000);
    }

    @Test
    void capabilities_accept_comma_separated_string() {
        // LLM forgets the `[ ]` and writes a bare string.
        stubModelDoc(TENANT, VANCE_TENANT_PROJECT, "openai/llm-caps.yaml", """
                contextWindowTokens: 1000
                capabilities: vision, pdf, thinking
                """);
        catalog.refresh();
        ModelInfo info = catalog.lookupOrDefault(TENANT, null, "openai", "llm-caps");
        assertThat(info.capabilities())
                .containsExactlyInAnyOrder(ModelCapability.VISION, ModelCapability.PDF, ModelCapability.THINKING);
    }

    @Test
    void pricing_accepts_synonym_field_names() {
        // LLM writes inputPerMillionTokens / outputPerMillionTokens —
        // the spelling-out variant. We translate to the canonical form.
        stubModelDoc(TENANT, VANCE_TENANT_PROJECT, "openai/llm-pricing-syn.yaml", """
                contextWindowTokens: 1000
                pricing:
                  currency: USD
                  inputPerMillionTokens: 2.50
                  outputPerMillionTokens: 10.00
                """);
        catalog.refresh();
        var pricing = catalog.lookupOrDefault(TENANT, null, "openai", "llm-pricing-syn")
                .pricing();
        assertThat(pricing).isNotNull();
        assertThat(pricing.inputPerMTok()).isEqualTo(2.50);
        assertThat(pricing.outputPerMTok()).isEqualTo(10.00);
    }

    @Test
    void pricing_accepts_currency_symbol_and_thousands_separators() {
        // LLM copies the price as written on a vendor's pricing page,
        // currency symbol attached. We strip it before parsing.
        stubModelDoc(TENANT, VANCE_TENANT_PROJECT, "openai/llm-pricing-fmt.yaml", """
                contextWindowTokens: 1000
                pricing:
                  currency: USD
                  inputPerMTok: "$3.00"
                  outputPerMTok: "15.00 USD"
                """);
        catalog.refresh();
        var pricing = catalog.lookupOrDefault(TENANT, null, "openai", "llm-pricing-fmt")
                .pricing();
        assertThat(pricing).isNotNull();
        assertThat(pricing.inputPerMTok()).isEqualTo(3.00);
        assertThat(pricing.outputPerMTok()).isEqualTo(15.00);
    }

    @Test
    void unknown_top_level_fields_are_skipped_not_fatal() {
        // LLM adds explanatory fields not in the schema — should be
        // ignored (with a WARN that the test doesn't assert on, but the
        // model itself must still load with its valid fields applied).
        stubModelDoc(TENANT, VANCE_TENANT_PROJECT, "openai/llm-extra-fields.yaml", """
                contextWindowTokens: 50000
                size: SMALL
                notes: "added 2026-06 from vendor pricing page"
                source: "https://openai.com/pricing"
                """);
        catalog.refresh();
        ModelInfo info = catalog.lookupOrDefault(TENANT, null, "openai", "llm-extra-fields");
        assertThat(info.contextWindowTokens()).isEqualTo(50_000);
        assertThat(info.size()).isEqualTo(ModelSize.SMALL);
    }

    @Test
    void unknown_pricing_fields_are_reported_but_dont_break_other_overrides() {
        // Pricing block typed wrong → entire pricing dropped; the
        // contextWindow override still applies.
        stubModelDoc(TENANT, VANCE_TENANT_PROJECT, "openai/llm-bad-pricing.yaml", """
                contextWindowTokens: 50000
                pricing:
                  priceIn: 1.0
                  priceOut: 2.0
                """);
        catalog.refresh();
        ModelInfo info = catalog.lookupOrDefault(TENANT, null, "openai", "llm-bad-pricing");
        assertThat(info.contextWindowTokens()).isEqualTo(50_000);
        assertThat(info.pricing()).isNull();
    }

    @Test
    void broken_yaml_in_one_file_does_not_kill_other_overrides() {
        // First doc has invalid YAML; second doc is fine. Catalog must
        // skip the bad one and load the good one without aborting refresh.
        stubModelDoc(TENANT, VANCE_TENANT_PROJECT, "openai/broken.yaml", "this is not: : valid yaml :::");
        stubModelDoc(TENANT, VANCE_TENANT_PROJECT, "openai/sound-model.yaml", """
                contextWindowTokens: 64000
                """);
        catalog.refresh();
        ModelInfo info = catalog.lookupOrDefault(TENANT, null, "openai", "sound-model");
        assertThat(info.contextWindowTokens()).isEqualTo(64_000);
    }

    // ──── Helpers ──────────────────────────────────────────────────────

    /**
     * Add a stub <b>manual</b> model document to the in-memory override
     * set. Pass {@code relPath} as the path under
     * {@code _vance/model/} — e.g. {@code "anthropic/claude-sonnet-4-5.yaml"}.
     * Call {@link ModelCatalog#refresh()} afterwards for the change to
     * take effect.
     */
    // ──── maxTools (tool-surface budget) ──────────────────────────────

    @Test
    void bundled_openAiProviderSidecar_suppliesTheToolCap() {
        // Endpoint property, stated once per provider instead of in every
        // one of the ~100 model documents behind the same gateway.
        ModelInfo info = catalog.lookupOrDefault(TENANT, PROJECT, "openai", "gpt-5.6-sol");

        assertThat(info.maxTools()).isEqualTo(128);
    }

    @Test
    void providerWithoutACap_leavesMaxToolsUnset() {
        ModelInfo info = catalog.lookupOrDefault(TENANT, PROJECT, "anthropic", "claude-sonnet-4-5");

        assertThat(info.maxTools()).isNull();
    }

    @Test
    void perModelMaxTools_overridesTheProviderDefault() {
        stubModelDoc(TENANT, PROJECT, "openai/gpt-5.6-sol.yaml", """
                maxTools: 64
                """);
        catalog.refresh();

        ModelInfo info = catalog.lookupOrDefault(TENANT, PROJECT, "openai", "gpt-5.6-sol");

        assertThat(info.maxTools()).isEqualTo(64);
    }

    @Test
    void explicitZeroMaxTools_meansNoCap_andSuppressesTheProviderDefault() {
        // Same convention as an empty `unsupportedParams` list: absent
        // falls through to the outer layer, present-but-empty is a
        // deliberate "this model has no cap".
        stubModelDoc(TENANT, PROJECT, "openai/gpt-5.6-sol.yaml", """
                maxTools: 0
                """);
        catalog.refresh();

        ModelInfo info = catalog.lookupOrDefault(TENANT, PROJECT, "openai", "gpt-5.6-sol");

        assertThat(info.maxTools()).isNull();
    }

    @Test
    void modelWithoutADocument_stillGetsTheProviderSidecarCap() {
        // A new release, an exotic gateway model, discovery not run — the
        // fallback path used to build a ModelInfo with "no known limit"
        // even though _vance/model/openai/_provider.yaml states 128. The
        // budget then went in blind and the endpoint answered 400.
        ModelInfo info = catalog.lookupOrDefault(TENANT, PROJECT, "openai", "gpt-does-not-exist-yet");

        assertThat(info.maxTools()).isEqualTo(128);
    }

    @Test
    void namedGatewayWithoutASidecar_getsNoCap_evenOnTheOpenAiProtocol() {
        // The sidecar is keyed by the *instance* directory, and the bundled
        // openai one says so explicitly: a gateway configured as
        // `ai.provider.my-gateway.type=openai` is a different endpoint and
        // may enforce a different number, or none.
        ModelInfo info = catalog.lookupOrDefault(TENANT, PROJECT, "my-gateway", "openai", "some-model");

        assertThat(info.maxTools()).isNull();
    }

    // ──── Field provenance (Insights) ─────────────────────────────────

    @Test
    void lookupEntry_recordsTheInnermostLayerPerField() {
        stubAutoModelDoc(TENANT, VANCE_TENANT_PROJECT, "anthropic/claude-sonnet-4-5.yaml", """
                contextWindowTokens: 190000
                timeoutSeconds: 90
                """);
        stubModelDoc(TENANT, PROJECT, "anthropic/claude-sonnet-4-5.yaml", """
                contextWindowTokens: 100000
                """);
        catalog.refresh();

        ModelCatalog.CatalogEntry entry = catalog.lookupEntry(TENANT, PROJECT, "anthropic", "claude-sonnet-4-5")
                .orElseThrow();

        assertThat(entry.kind()).isEqualTo("chat");
        assertThat(entry.spec().get("contextWindowTokens")).isEqualTo(100000);
        assertThat(entry.fieldSources())
                .containsEntry("contextWindowTokens", ModelCatalogLayer.PROJECT)
                .containsEntry("timeoutSeconds", ModelCatalogLayer.TENANT_AUTO)
                .containsEntry("pricing", ModelCatalogLayer.BUNDLED);
    }

    @Test
    void lookupEntry_otherProjectsDoNotSeeAProjectLayer() {
        stubModelDoc(TENANT, PROJECT, "anthropic/claude-sonnet-4-5.yaml", """
                contextWindowTokens: 100000
                """);
        catalog.refresh();

        ModelCatalog.CatalogEntry entry = catalog.lookupEntry(TENANT, "other", "anthropic", "claude-sonnet-4-5")
                .orElseThrow();

        assertThat(entry.fieldSources()).containsEntry("contextWindowTokens", ModelCatalogLayer.BUNDLED);
    }

    @Test
    void listEntries_coversEveryKind() {
        List<ModelCatalog.CatalogEntry> entries = catalog.listEntries(null, null);

        assertThat(entries)
                .anyMatch(e -> e.provider().equals("cortecs")
                        && e.modelName().equals("flux-2-klein-4b")
                        && e.kind().equals("image"))
                .anyMatch(e -> e.provider().equals("anthropic")
                        && e.modelName().equals("claude-sonnet-4-5")
                        && e.kind().equals("chat"));
    }

    @Test
    void providerFieldSources_attributeSidecarFields() {
        stubModelDoc(TENANT, VANCE_TENANT_PROJECT, "cortecs/_provider.yaml", """
                maxTools: 64
                """);
        catalog.refresh();

        assertThat(catalog.providerFieldSources(TENANT, PROJECT, "cortecs"))
                .containsEntry("wireType", ModelCatalogLayer.BUNDLED)
                .containsEntry("maxTools", ModelCatalogLayer.TENANT);
        assertThat(catalog.providerFieldSources(TENANT, PROJECT, "no-such-instance"))
                .isEmpty();
    }

    private void stubModelDoc(String tenantId, String projectId, String relPath, String yamlBody) {
        stubDocAtPrefix(ModelCatalog.MODEL_PATH_PREFIX, tenantId, projectId, relPath, yamlBody);
    }

    /**
     * Add a stub <b>auto</b> (discovery-written) model document. Same
     * shape as {@link #stubModelDoc} but the document path lives under
     * {@code _vance/model-auto/}.
     */
    private void stubAutoModelDoc(String tenantId, String projectId, String relPath, String yamlBody) {
        stubDocAtPrefix(ModelCatalog.AUTO_MODEL_PATH_PREFIX, tenantId, projectId, relPath, yamlBody);
    }

    private void stubDocAtPrefix(
            String pathPrefix, String tenantId, String projectId, String relPath, String yamlBody) {
        DocumentDocument doc = mock(DocumentDocument.class);
        lenient().when(doc.getTenantId()).thenReturn(tenantId);
        lenient().when(doc.getProjectId()).thenReturn(projectId);
        lenient().when(doc.getPath()).thenReturn(pathPrefix + relPath);
        lenient().when(documentService.readContent(eq(doc))).thenReturn(yamlBody);
        overrideDocs.add(doc);
        // findAllByPathPrefix gets called once per prefix in refresh();
        // returning the full mixed list is fine — the catalog itself
        // filters by path-prefix to assign each doc to the right layer.
        when(documentService.findAllByPathPrefix(any())).thenReturn(overrideDocs);
    }

    // ──── openai-experimental: Responses-API reasoning models ───────

    /**
     * {@code gpt-5.6-sol} under the {@code openai-experimental} provider
     * must surface the {@code THINKING} capability — the whole point of
     * the provider is that reasoning-native models finally reason on
     * agentic turns. The legacy {@code openai} entry deliberately omits
     * it (the chat-completions endpoint 400s on the combination), so
     * the two entries for the same wire-name diverge here by design.
     */
    @Test
    void bundled_openai_experimental_gpt56sol_has_thinking_capability() {
        ModelInfo info = catalog.lookupOrDefault("openai-experimental", "gpt-5.6-sol");

        assertThat(info.capabilities())
                .as("openai-experimental/gpt-5.6-sol must surface THINKING")
                .contains(ModelCapability.THINKING)
                .contains(ModelCapability.VISION);
    }

    /**
     * The {@code gpt-5*} quirk rule strips {@code temperature} and
     * {@code top_p} (chat-completions rejects them for the gpt-5 family).
     * The Responses endpoint accepts both, so the {@code openai-experimental}
     * YAML overrides {@code unsupportedParams} explicitly and keeps only
     * the knobs the Responses API actually refuses. If the override were
     * missing or wrong, a recipe with {@code temperature: 0.7} would have
     * its sampling silently dropped — a loss of control the endpoint
     * does not require.
     */
    @Test
    void bundled_openai_experimental_gpt56sol_overrides_quirk_unsupported_params() {
        ModelInfo info = catalog.lookupOrDefault("openai-experimental", "gpt-5.6-sol");

        assertThat(info.unsupportedParams())
                .as("Responses endpoint supports temperature + top_p; the YAML "
                        + "must override the gpt-5* quirk rule that would strip them")
                .containsExactlyInAnyOrder(
                        SamplingParam.FREQUENCY_PENALTY,
                        SamplingParam.PRESENCE_PENALTY,
                        SamplingParam.STOP_SEQUENCES,
                        SamplingParam.SEED)
                .doesNotContain(SamplingParam.TEMPERATURE)
                .doesNotContain(SamplingParam.TOP_P);
    }

    /**
     * The {@code gpt-5*} quirk rule supplies {@code reasoningEffortWhenOff: "none"}
     * so a recipe without a {@code thinking: ...} param still sends an
     * explicit off-value (a reasoning-native model reasons unless told
     * off). The YAML omits the field on purpose — the quirk rule is the
     * single source for the off-value, and {@code "none"} is a valid
     * value on the Responses endpoint (no 400). If the quirk rule stopped
     * matching, this would fall back to {@code null} and the model would
     * default-reason against the user's wish.
     */
    @Test
    void bundled_openai_experimental_gpt56sol_carries_quirk_reasoning_effort_when_off() {
        ModelInfo info = catalog.lookupOrDefault("openai-experimental", "gpt-5.6-sol");

        assertThat(info.reasoningEffortWhenOff())
                .as("gpt-5* quirk rule must supply the off-value even under " + "openai-experimental")
                .isEqualTo("none");
    }
}
