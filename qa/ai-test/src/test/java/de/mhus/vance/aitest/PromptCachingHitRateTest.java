package de.mhus.vance.aitest;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import com.mongodb.client.model.Filters;
import java.time.Duration;
import java.util.List;
import org.bson.Document;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

/**
 * End-to-end check that Anthropic prompt caching round-trips through the
 * full Brain + Foot path: system / tools markers go out, the response
 * carries cache-aware token counts, and {@code LlmTraceRecorder}
 * persists them on the OUTPUT row of {@code llm_traces}.
 *
 * <p>What the test claims:
 * <ul>
 *   <li>Turn 1 (cold): the resulting OUTPUT row has
 *       {@code cacheCreationInputTokens > 0} — Anthropic wrote our
 *       prefix to its cache.</li>
 *   <li>Turn 2 (warm): the resulting OUTPUT row has
 *       {@code cacheReadInputTokens > 0} — Anthropic served the
 *       prefix from cache.</li>
 * </ul>
 *
 * <p>Requires a real {@code ANTHROPIC_API_KEY} (configured by the aitest
 * profile via {@code confidential/init-settings.yaml}). The other ai-tests
 * already need this; the test is opt-in by being part of the {@code scripts/qa.sh}
 * suite, not the default {@code mvn install}.
 *
 * <p>Caching's token threshold is model-dependent (1024–4096 tokens of
 * stable prefix). Arthur's default prompt + tool catalogue easily clears
 * that on Sonnet 4.5/4.7 — the recipe is left at default so we don't
 * accidentally land on a model that disables caching.
 */
@Tag("llm")
class PromptCachingHitRateTest extends AbstractAiTest {

    @Test
    void cacheCreationThenRead_observedAcrossTwoTurns() throws Exception {
        // cache_control markers are Anthropic-specific. Skip cleanly
        // when the tenant default points at Gemini / OpenAI / no
        // anthropic apiKey — see CacheHitRateTest for the same gate.
        assumeAnthropicConfigured();

        String arthurId = connectAndCreateSession("instant-hole");

        // ── Turn 1 (cold) — Anthropic writes the prefix to cache ──
        foot.chat("Hi, just say hello back so I can verify the channel.");

        Document firstOutput = pollForOne(
                "llm_traces",
                Filters.and(
                        Filters.eq("processId", arthurId),
                        Filters.eq("direction", "OUTPUT")),
                Duration.ofSeconds(60));
        assertThat(firstOutput)
                .as("first OUTPUT trace should land within 60s — check "
                        + "target/ai-test/brain.log for provider errors")
                .isNotNull();

        Long firstCreate = readLong(firstOutput, "cacheCreationInputTokens");
        assertThat(firstCreate)
                .as("turn 1 should create the cache prefix; got "
                        + firstOutput.get("cacheCreationInputTokens")
                        + " — verify the model meets Anthropic's "
                        + "minimum-token threshold for caching, and that the "
                        + "AnthropicProvider is the active one")
                .isNotNull()
                .isGreaterThan(0);

        // ── Turn 2 (warm) — cache hit on the static prefix ──
        foot.chat("And one more question: what's 2+2?");

        boolean cacheReadObserved = pollUntil(Duration.ofSeconds(90), () -> {
            List<Document> outputs = findAll("llm_traces",
                    Filters.and(
                            Filters.eq("processId", arthurId),
                            Filters.eq("direction", "OUTPUT"),
                            Filters.gt("cacheReadInputTokens", 0)));
            return !outputs.isEmpty();
        });
        assertThat(cacheReadObserved)
                .as("turn 2 should produce an OUTPUT row with "
                        + "cacheReadInputTokens > 0 — cache prefix hash drifted "
                        + "between turns, or AnthropicResponseMapper isn't "
                        + "extracting the counters")
                .isTrue();
    }

    /**
     * Mongo stores the field as a 32-bit Integer; Java unboxing to
     * {@code long} via {@link Document#getLong(Object)} would NPE on
     * a missing field. This pulls the raw value and accepts either
     * Integer or Long.
     */
    private static @org.jspecify.annotations.Nullable Long readLong(Document doc, String key) {
        Object v = doc.get(key);
        if (v == null) return null;
        if (v instanceof Number n) return n.longValue();
        return null;
    }

    /** See {@code CacheHitRateTest#assumeAnthropicConfigured} — same gate. */
    private void assumeAnthropicConfigured() {
        Document providerSetting = findOne("settings", Filters.and(
                Filters.eq("tenantId", TENANT),
                Filters.eq("key", "ai.default.provider")));
        String provider = providerSetting == null
                ? null
                : providerSetting.getString("value");
        assumeTrue("anthropic".equals(provider),
                "Test requires ai.default.provider=anthropic — found '"
                        + provider + "'. Switch the tenant default in "
                        + "confidential/init-settings.yaml to run this test.");

        Document apiKey = findOne("settings", Filters.and(
                Filters.eq("tenantId", TENANT),
                Filters.eq("key", "ai.provider.anthropic.apiKey")));
        String enc = apiKey == null ? null : apiKey.getString("value");
        assumeTrue(enc != null && !enc.isBlank(),
                "Test requires ai.provider.anthropic.apiKey to be set in "
                        + "confidential/init-settings.yaml.");
    }
}
