package de.mhus.vance.aitest;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import de.mhus.vance.brain.ai.AiChat;
import de.mhus.vance.brain.ai.AiChatConfig;
import de.mhus.vance.brain.ai.AiChatOptions;
import de.mhus.vance.brain.ai.CacheAwareTokenUsage;
import de.mhus.vance.brain.ai.LlmResponseSanitizer;
import de.mhus.vance.brain.ai.ModelCatalog;
import de.mhus.vance.brain.ai.ModelQuirks;
import de.mhus.vance.brain.ai.UsageGate;
import de.mhus.vance.brain.ai.UsageSink;
import de.mhus.vance.brain.ai.VanceSystemMessage;
import de.mhus.vance.brain.ai.anthropic.AnthropicProvider;
import de.mhus.vance.brain.ai.parser.MessageParserRegistry;
import de.mhus.vance.shared.document.DocumentDocument;
import de.mhus.vance.shared.document.DocumentService;
import de.mhus.vance.shared.llmusage.CallAttribution;
import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.data.message.SystemMessage;
import dev.langchain4j.data.message.UserMessage;
import dev.langchain4j.model.chat.ChatModel;
import dev.langchain4j.model.chat.request.ChatRequest;
import dev.langchain4j.model.chat.response.ChatResponse;
import dev.langchain4j.model.output.TokenUsage;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Locale;
import java.util.UUID;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

/**
 * Live acceptance for the prompt-cache history breakpoint (spec
 * {@code prompt-caching.md} §5.0 / §10.6) through an Anthropic-wire gateway.
 *
 * <p>The history breakpoint ({@code CacheBoundary.SYSTEM_AND_TOOLS_AND_TAIL}) marks the
 * conversation history's last content block, and relocates the dynamic system blocks
 * (working memory, skills, todo) to trailing {@code {role: "system"}} messages behind that
 * marker. This test drives the real product path — {@link AnthropicProvider#createChat}
 * with an {@code AiChatConfig} whose {@code baseUrl} points at the gateway — over two
 * turns, and asserts the three promises of that layout against the live wire:
 *
 * <ol>
 *   <li><b>The shape is accepted.</b> The request carries mid-conversation system
 *       messages; a provider that rejects them fails turn 1 loudly.</li>
 *   <li><b>The history is written once and read afterwards.</b> Turn 1 books a cache
 *       write over the static system + history; turn 2 (history grown, dynamic tail
 *       mutated) must read that write back. This is also the discriminator for the
 *       relocation: with the dynamic block still mutating inside {@code system}, the
 *       provider invalidates the message cache every turn and turn 2 reads ~0.</li>
 *   <li><b>The dynamic tail still reaches the model.</b> Relocating the block behind
 *       the marker must not demote it to dead weight — a nonce instruction in the tail
 *       has to show up in the answer.</li>
 * </ol>
 *
 * <p><b>Lane:</b> {@code @Tag("manual")} — like every live-LLM acceptance here it is
 * model-specific (only models with {@code mid-conversation-system} support run the tail
 * layout; others demote and the assertions would measure the wrong thing) and it spends
 * real tokens. It runs in NO automatic lane ({@code scripts/qa.sh} filters {@code groups=it},
 * {@code scripts/qa.sh all} excludes {@code manual}). Start it explicitly:
 * {@code scripts/qa.sh PromptCacheAcceptanceE2ETest}.
 *
 * <p><b>Configuration:</b> the key is read from {@code OPENROUTER_API_KEY} or from
 * {@code confidential/openrouter-key.txt} (searched upwards from the working directory,
 * so it works from the module dir and from the workbench root). Defaults target
 * {@code https://openrouter.ai/api} with {@code anthropic/claude-sonnet-5.5}; override
 * with {@code VANCE_OPENROUTER_BASE_URL} / {@code VANCE_OPENROUTER_MODEL} — the model
 * must be one whose model catalog entry declares {@code mid-conversation-system}
 * (Claude Opus 4.8+, Sonnet 5.5, Fable/Mythos 5 — see the ai-model-catalog manual).
 */
@Tag("manual")
class PromptCacheAcceptanceE2ETest {

    private static final String TENANT = "acceptance";
    private static final String PROJECT = "prompt-cache";
    private static final String PROVIDER_INSTANCE = "openrouter-anthropic";

    private static final String DEFAULT_BASE_URL = "https://openrouter.ai/api";
    private static final String DEFAULT_MODEL = "anthropic/claude-sonnet-5.5";

    /**
     * Neutral context carried by the (relocated) dynamic system block — a fact to look
     * up, not an imperative. Models scrutinise content that arrives after the user turn:
     * a synthetic "answer X when asked Y" tail was flagged as a prompt-injection attempt
     * and ignored (observed with Sonnet 5.5 through the gateway), which would measure
     * model caution, not whether the relocated block reaches the model at all.
     */
    private static final String TAIL_CONTEXT = "Session context: the project codename for this session is WOMBAT.";

    /** Model-doc for the catalog stub: the capability gates the tail layout. */
    private static final String MODEL_DOC_YAML = """
            wireName: "%s"
            contextWindowTokens: 200000
            defaultMaxOutputTokens: 512
            size: LARGE
            capabilities: [mid-conversation-system]
            minCacheableInputTokens: 1024
            """;

    @Test
    void historyBreakpoint_writesOnce_thenReads_despiteTheMutatingDynamicTail() {
        String apiKey = resolveApiKey();
        String baseUrl = envOr("VANCE_OPENROUTER_BASE_URL", DEFAULT_BASE_URL);
        String model = envOr("VANCE_OPENROUTER_MODEL", DEFAULT_MODEL);

        // The static preamble must clear the model's minimum cacheable prompt
        // (1024 tokens for the Sonnet family, 4096 for Opus/Haiku) — below that
        // the provider silently books nothing and the assertions measure noise.
        String staticPreamble = staticPreamble();
        ChatModel chat = liveChat(apiKey, baseUrl, model);

        // ── turn 1: static system + relocated dynamic tail + first user turn ──
        ChatResponse turn1 = chat.chat(ChatRequest.builder()
                .messages(
                        SystemMessage.from(staticPreamble),
                        VanceSystemMessage.dynamic("working memory: acceptance round one. " + TAIL_CONTEXT),
                        UserMessage.from("Say READY and nothing else."))
                .build());
        CacheAwareTokenUsage usage1 = cacheUsage(turn1);
        report("turn 1 (write)", turn1.tokenUsage(), usage1, turn1.aiMessage().text());

        assertThat(turn1.aiMessage().text()).contains("READY");
        assertThat(usage1.cacheCreationInputTokens())
                .as("static system + history written into the prompt cache — the ~6k-token "
                        + "preamble must be in the write; a request that lost the `system` "
                        + "array would book only the few message tokens")
                .isGreaterThan(3_000L);
        assertThat(usage1.cacheReadInputTokens())
                .as("nothing to read on the first turn")
                .isZero();
        assertThat(usage1.cacheCreation1hInputTokens())
                .as("default TTL is 5m — nothing may be booked as a 1h write")
                .isZero();

        // ── turn 2: history grows, dynamic tail mutates ──
        ChatResponse turn2 = chat.chat(ChatRequest.builder()
                .messages(
                        SystemMessage.from(staticPreamble),
                        VanceSystemMessage.dynamic("working memory: acceptance round two. " + TAIL_CONTEXT),
                        UserMessage.from("Say READY and nothing else."),
                        AiMessage.from(turn1.aiMessage().text()),
                        UserMessage.from("What is the project codename? One word only."))
                .build());
        CacheAwareTokenUsage usage2 = cacheUsage(turn2);
        report("turn 2 (read)", turn2.tokenUsage(), usage2, turn2.aiMessage().text());

        assertThat(usage2.cacheReadInputTokens())
                .as("the whole turn-1 prefix is served from the cache although the "
                        + "dynamic tail changed — a mutation inside `system` would have "
                        + "invalidated the message cache and left this at ~0")
                .isGreaterThanOrEqualTo((long) (usage1.cacheCreationInputTokens() * 0.9));
        assertThat(turn2.aiMessage().text())
                .as("the relocated {role:\"system\"} tail must still reach the model")
                .contains("WOMBAT");
    }

    /** The real product path: provider → option gates → mapper → wire. */
    private static ChatModel liveChat(String apiKey, String baseUrl, String model) {
        ModelCatalog catalog = catalogDeclaring(model);
        AnthropicProvider provider = new AnthropicProvider(
                catalog,
                new LlmResponseSanitizer(),
                new MessageParserRegistry(List.of()),
                UsageSink.NOOP,
                UsageGate.OPEN,
                /*cacheEnabled*/ true);
        AiChatConfig config =
                new AiChatConfig("anthropic", PROVIDER_INSTANCE, model, apiKey, baseUrl, /*insecureTls*/ false);
        AiChatOptions options = AiChatOptions.builder()
                .tenantId(TENANT)
                .projectId(PROJECT)
                // Generous cap: hybrid reasoning models think by default and burn the
                // budget on thinking tokens before text lands (observed: 64/64 thinking
                // tokens, empty answer at maxTokens=64).
                .maxTokens(512)
                .build();
        CallAttribution attribution = new CallAttribution(TENANT, PROJECT, null, null, "prompt-cache-acceptance", null);
        AiChat chat = provider.createChat(config, options, attribution);
        return chat.chatModel();
    }

    /**
     * Catalog stub over a mocked {@link DocumentService} — the same fixture style as
     * {@code ModelCatalogTest}. One manual model doc carries the capability that gates
     * the tail layout; without it the mapper demotes and this test would measure the
     * old system+tools-only layout.
     */
    private static ModelCatalog catalogDeclaring(String wireName) {
        DocumentService documentService = mock(DocumentService.class);
        DocumentDocument doc = mock(DocumentDocument.class);
        String yaml = MODEL_DOC_YAML.formatted(wireName);
        lenient().when(doc.getTenantId()).thenReturn(TENANT);
        lenient().when(doc.getProjectId()).thenReturn(PROJECT);
        lenient().when(doc.getPath()).thenReturn(ModelCatalog.MODEL_PATH_PREFIX + PROVIDER_INSTANCE + "/live.yaml");
        lenient().when(documentService.readContent(doc)).thenReturn(yaml);
        when(documentService.findAllByPathPrefix(ModelCatalog.MODEL_PATH_PREFIX))
                .thenReturn(List.of(doc));
        ModelCatalog catalog = new ModelCatalog(documentService, new ModelQuirks());
        catalog.refresh();
        return catalog;
    }

    /**
     * ~6k tokens of stable prose — well past every Anthropic family minimum. The run id
     * makes the prefix unique per run: without it, turn 1 of a re-run hits the cache entry
     * of the previous run (within the TTL) and books a read instead of the write the
     * acceptance wants to see. Identical across both turns of one run — exactly the
     * property the history breakpoint relies on.
     */
    private static String staticPreamble() {
        String runId = UUID.randomUUID().toString().substring(0, 8);
        StringBuilder sb = new StringBuilder();
        sb.append("Vance prompt-cache acceptance preamble (run ").append(runId).append("). ");
        for (int i = 0; i < 120; i++) {
            sb.append("The quick brown fox jumps over the lazy dog while the cache ")
                    .append("prefix keeps growing steadily and stays byte-identical. ");
        }
        return sb.toString();
    }

    private static CacheAwareTokenUsage cacheUsage(ChatResponse response) {
        assertThat(response.tokenUsage())
                .as("the Anthropic wire reports cache counters — the usage must expose them")
                .isInstanceOf(CacheAwareTokenUsage.class);
        return (CacheAwareTokenUsage) response.tokenUsage();
    }

    /** The measured numbers are the acceptance evidence — print them with the run. */
    private static void report(String label, TokenUsage usage, CacheAwareTokenUsage cache, String answer) {
        System.out.printf(
                Locale.ROOT,
                "[prompt-cache] %s: input=%d output=%d cacheCreate=%d (1h=%d) cacheRead=%d "
                        + "implicit=%d answer='%s'%n",
                label,
                usage.inputTokenCount(),
                usage.outputTokenCount(),
                cache.cacheCreationInputTokens(),
                cache.cacheCreation1hInputTokens(),
                cache.cacheReadInputTokens(),
                cache.implicitCacheReadTokens(),
                answer.strip());
    }

    private static String resolveApiKey() {
        String env = System.getenv("OPENROUTER_API_KEY");
        if (env != null && !env.isBlank()) {
            return env.trim();
        }
        for (Path dir = Path.of(System.getProperty("user.dir")).toAbsolutePath(); dir != null; dir = dir.getParent()) {
            Path keyFile = dir.resolve("confidential").resolve("openrouter-key.txt");
            if (Files.isRegularFile(keyFile)) {
                try {
                    String key = Files.readString(keyFile).trim();
                    if (!key.isEmpty()) {
                        return key;
                    }
                } catch (IOException e) {
                    throw new IllegalStateException("Cannot read " + keyFile, e);
                }
            }
        }
        throw new IllegalStateException(
                "No OpenRouter API key: set OPENROUTER_API_KEY or create " + "confidential/openrouter-key.txt");
    }

    private static String envOr(String name, String fallback) {
        String value = System.getenv(name);
        return value == null || value.isBlank() ? fallback : value.trim();
    }
}
