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
 * Aggregated cache-hit-rate sanity check across multiple Eddie turns.
 * Eddie is the heavier persona engine — its prompt has the engine
 * default + recipe overlay + user-context as STATIC blocks (cached)
 * and persona / facts / memory as DYNAMIC blocks (outside the cache
 * hash). After turn 1 writes the prefix, turns 2–5 should read from
 * cache, pushing the aggregate hit-rate well above 70%.
 *
 * <p>Spec: {@code specification/public/prompt-caching.md} §10.4 — drives the
 * regression-safety net for the layout migration.
 *
 * <p>Requires a real {@code ANTHROPIC_API_KEY} (configured via the
 * aitest profile). Triggered via {@code scripts/qa.sh
 * -Dtest=CacheHitRateTest}.
 */
@Tag("llm")
class CacheHitRateTest extends AbstractAiTest {

    /**
     * Hub project the AbstractAiTest's foot subprocess connects to.
     * Username comes from {@code foot-application-aitest.yaml}
     * ({@code wile.coyote}); the per-user hub project is named
     * {@code _user_<login>} by {@code HomeBootstrapService}.
     */
    private static final String HUB_PROJECT = "_user_wile.coyote";

    /** Aggregate hit-rate threshold for a five-turn Eddie session. */
    private static final double MIN_HIT_RATE = 0.70;

    @Test
    void cacheHitRate_acrossFiveEddieTurns_isAtLeast70Percent() throws Exception {
        // Hit-rate semantics are Anthropic-specific (cache_control
        // markers). Gemini and OpenAI emit no cache_creation /
        // cache_read counters today; running the assertion against
        // those providers would fail with a misleading "caching is
        // off" message. Skip cleanly instead.
        assumeAnthropicConfigured();

        String eddieId = connectAndCreateSession(HUB_PROJECT);

        // Five short prompts. Eddie's static prefix is large enough on
        // Sonnet to clear the cache threshold; the persona/facts blocks
        // ride in the DYNAMIC tail and don't break the hash.
        List<String> prompts = List.of(
                "Hi Eddie, please remember my favorite color is blue.",
                "What's two plus two?",
                "Tell me a one-sentence joke.",
                "What do you remember about me?",
                "Thanks, that's all for now.");
        for (String prompt : prompts) {
            // foot.chat() blocks until brain returns the assistant
            // response (timeout 150s in FootProcess) — by the time it
            // returns, the OUTPUT row should be persisted.
            foot.chat(prompt);
        }

        // Belt-and-braces: poll until at least five OUTPUT rows landed
        // (Eddie may run a LEARN consolidation pass which adds extra
        // rounds; we want the user-facing turns settled).
        boolean enoughOutputs = pollUntil(Duration.ofSeconds(60), () -> {
            List<Document> outputs = findAll("llm_traces",
                    Filters.and(
                            Filters.eq("processId", eddieId),
                            Filters.eq("direction", "OUTPUT")));
            return outputs.size() >= 5;
        });
        assertThat(enoughOutputs)
                .as("at least 5 OUTPUT trace rows should land within 60s — "
                        + "check target/ai-test/brain.log for provider errors")
                .isTrue();

        // Aggregate: every OUTPUT row's cache + standard token counts.
        long inputTokens = 0;
        long outputTokens = 0;
        long cacheCreate = 0;
        long cacheRead = 0;
        int rounds = 0;
        for (Document row : findAll("llm_traces",
                Filters.and(
                        Filters.eq("processId", eddieId),
                        Filters.eq("direction", "OUTPUT")))) {
            rounds++;
            inputTokens += longOrZero(row, "tokensIn");
            outputTokens += longOrZero(row, "tokensOut");
            cacheCreate += longOrZero(row, "cacheCreationInputTokens");
            cacheRead += longOrZero(row, "cacheReadInputTokens");
        }

        long totalInput = inputTokens + cacheCreate + cacheRead;
        double hitRate = totalInput == 0 ? 0.0 : (double) cacheRead / totalInput;
        String summary = String.format(
                "rounds=%d input=%d output=%d cacheCreate=%d cacheRead=%d "
                        + "totalInput=%d hitRate=%.3f",
                rounds, inputTokens, outputTokens, cacheCreate, cacheRead,
                totalInput, hitRate);

        // Some cache_creation must have happened — without it the
        // boundary is unset and the test isn't actually exercising
        // caching. This catches "config drift switched caching off".
        assertThat(cacheCreate)
                .as("at least one turn should have written to cache (%s) — "
                        + "if zero, AnthropicProvider's cache may be disabled "
                        + "or the prefix is too small", summary)
                .isGreaterThan(0L);

        assertThat(hitRate)
                .as("aggregate cache-hit-rate over 5 Eddie turns should be "
                        + "≥%.0f%% — actual: %s", MIN_HIT_RATE * 100, summary)
                .isGreaterThanOrEqualTo(MIN_HIT_RATE);
    }

    private static long longOrZero(Document doc, String key) {
        Object v = doc.get(key);
        return v instanceof Number n ? n.longValue() : 0L;
    }

    /**
     * JUnit-{@code assumeTrue} the active default provider is Anthropic
     * and an apiKey is configured; otherwise abort the test. Reads the
     * tenant-scoped settings collection directly — the bootstrap path
     * (init-settings.yaml) lands them under {@code reference:
     * "tenant:<tenantId>"} as plain string values.
     */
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
