package de.mhus.vance.shared.llmusage;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.within;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;

import de.mhus.vance.shared.metric.MetricService;
import de.mhus.vance.shared.settings.RetentionSettingCache;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.time.Instant;
import org.bson.Document;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.data.mongodb.core.MongoTemplate;
import org.springframework.data.mongodb.core.query.Query;
import org.springframework.data.mongodb.core.query.Update;

/**
 * Cost derivation and the pricing-coverage predicate — the two pieces the
 * invoice depends on. Both are pure transforms, so they are pinned without
 * a Mongo in sight.
 */
class LlmUsageServiceTest {

    @Test
    void build_computesCostsFromTokensAndRates() {
        LlmUsageService.UsageWrite w = baseBuilder()
                .tokensIn(10_000)
                .tokensOut(2_500)
                .priceInputPerMTok(3.00)
                .priceOutputPerMTok(15.00)
                .currency("USD")
                .build();

        LlmUsageDocument d = LlmUsageService.build(w);

        // 10_000 / 1_000_000 × 3.00 = 0.03
        assertThat(d.getCostInput()).isCloseTo(0.03, within(1e-9));
        // 2_500 / 1_000_000 × 15.00 = 0.0375
        assertThat(d.getCostOutput()).isCloseTo(0.0375, within(1e-9));
        assertThat(d.getCostCacheRead()).isZero();
        assertThat(d.getCostCacheWrite()).isZero();
        assertThat(d.getCostTotal()).isCloseTo(0.0675, within(1e-9));
        assertThat(d.getCurrency()).isEqualTo("USD");
    }

    @Test
    void build_includesCacheCostsWhenRatesProvided() {
        LlmUsageService.UsageWrite w = baseBuilder()
                .tokensIn(5_000)
                .tokensOut(1_000)
                .cacheReadTokens(20_000)
                .cacheWriteTokens(8_000)
                .priceInputPerMTok(3.00)
                .priceOutputPerMTok(15.00)
                .priceCacheReadPerMTok(0.30)
                .priceCacheWritePerMTok(3.75)
                .currency("USD")
                .build();

        LlmUsageDocument d = LlmUsageService.build(w);

        assertThat(d.getCostInput()).isCloseTo(0.015, within(1e-9));
        assertThat(d.getCostOutput()).isCloseTo(0.015, within(1e-9));
        assertThat(d.getCostCacheRead()).isCloseTo(20_000 / 1_000_000.0 * 0.30, within(1e-9));
        assertThat(d.getCostCacheWrite()).isCloseTo(8_000 / 1_000_000.0 * 3.75, within(1e-9));
        assertThat(d.getCostTotal())
                .isCloseTo(
                        d.getCostInput() + d.getCostOutput() + d.getCostCacheRead() + d.getCostCacheWrite(),
                        within(1e-9));
    }

    @Test
    void build_zerosCostWhenRateMissingForBucket() {
        LlmUsageService.UsageWrite w = baseBuilder()
                .tokensIn(10_000)
                .tokensOut(5_000)
                .cacheReadTokens(50_000)
                .priceInputPerMTok(3.00)
                .priceOutputPerMTok(15.00)
                // cacheReadPerMTok intentionally null → cacheRead cost stays 0
                .currency("USD")
                .build();

        LlmUsageDocument d = LlmUsageService.build(w);
        assertThat(d.getCostInput()).isGreaterThan(0.0);
        assertThat(d.getCostOutput()).isGreaterThan(0.0);
        assertThat(d.getCostCacheRead()).isZero();
        // Total still reflects the priced buckets only.
        assertThat(d.getCostTotal()).isCloseTo(d.getCostInput() + d.getCostOutput(), within(1e-9));
    }

    @Test
    void build_preservesRateSnapshotForAuditTrail() {
        LlmUsageService.UsageWrite w = baseBuilder()
                .tokensIn(1)
                .tokensOut(1)
                .priceInputPerMTok(0.355)
                .priceOutputPerMTok(1.775)
                .currency("EUR")
                .build();

        LlmUsageDocument d = LlmUsageService.build(w);
        assertThat(d.getPriceInputPerMTok()).isEqualTo(0.355);
        assertThat(d.getPriceOutputPerMTok()).isEqualTo(1.775);
        assertThat(d.getCurrency()).isEqualTo("EUR");
    }

    @Test
    void build_carriesAttributionAndCallKind() {
        LlmUsageService.UsageWrite w = baseBuilder()
                .tokensIn(10)
                .tokensOut(5)
                .outcome(UsageOutcome.FAILED)
                .attempt(3)
                .build();

        LlmUsageDocument d = LlmUsageService.build(w);
        assertThat(d.getTenantId()).isEqualTo("acme");
        assertThat(d.getProjectId()).isEqualTo("demo");
        assertThat(d.getEngineName()).isEqualTo("frankie");
        assertThat(d.getRecipeName()).isEqualTo("coding");
        assertThat(d.getKind()).isEqualTo(UsageKind.CHAT);
        assertThat(d.getOutcome()).isEqualTo(UsageOutcome.FAILED);
        assertThat(d.getAttempt()).isEqualTo(3);
    }

    @Test
    void imageCall_isPricedPerImageNotPerToken() {
        LlmUsageService.UsageWrite w = LlmUsageService.UsageWrite.builder()
                .attribution(CallAttribution.ofService("acme", "demo", LlmUsageService.CALLER_FENCHURCH))
                .kind(UsageKind.IMAGE)
                .images(1)
                .imageCost(0.039)
                .currency("USD")
                .createdAt(Instant.parse("2026-06-24T12:00:00Z"))
                .build();

        LlmUsageDocument d = LlmUsageService.build(w);
        assertThat(d.getCostTotal()).isCloseTo(0.039, within(1e-9));
        assertThat(d.getImages()).isEqualTo(1);
        assertThat(w.priced()).isTrue();
    }

    @Test
    void audioCall_booksTheFlatAmountAndCountsAsPriced() {
        // Hotblack knows the cost of a TTS/STT/music call (vendor-reported or
        // catalog estimate). The ledger used to price only IMAGE flat and
        // booked audio as cost 0 + unpriced although the amount was known.
        LlmUsageService.UsageWrite w = audioBuilder().imageCost(0.0123).build();

        LlmUsageDocument d = LlmUsageService.build(w);
        assertThat(d.getCostInput()).isCloseTo(0.0123, within(1e-9));
        assertThat(d.getCostTotal()).isCloseTo(0.0123, within(1e-9));
        assertThat(d.getCurrency()).isEqualTo("USD");
        assertThat(w.priced()).isTrue();
    }

    @Test
    void audioCall_withoutAnAmountIsUnpriced() {
        LlmUsageService.UsageWrite w = audioBuilder().build();

        assertThat(LlmUsageService.build(w).getCostTotal()).isZero();
        assertThat(w.priced()).isFalse();
    }

    @Test
    void audioCall_dayBucketCarriesTheAmountAndNoUnpricedCount() {
        MongoTemplate mongo = mock(MongoTemplate.class);
        ArgumentCaptor<Update> update = ArgumentCaptor.forClass(Update.class);
        LlmUsageService service = new LlmUsageService(mongo, mock(RetentionSettingCache.class), 0, 60, 14);

        service.record(audioBuilder().imageCost(0.25).build());

        verify(mongo).upsert(any(), update.capture(), eq(LlmUsageDailyDocument.class));
        Document inc = update.getValue().getUpdateObject().get("$inc", Document.class);
        assertThat(inc.get("costTotalMicros")).isEqualTo(250_000L);
        assertThat(inc.get("costInputMicros")).isEqualTo(250_000L);
        assertThat(inc.get("images")).isEqualTo(1);
        assertThat(inc).doesNotContainKey("unpricedCalls");
        Document setOnInsert = update.getValue().getUpdateObject().get("$setOnInsert", Document.class);
        assertThat(setOnInsert.get("currency")).isEqualTo("USD");
    }

    @Test
    void userBucket_isItsOwnBucket_andCarriesTheUser() {
        MongoTemplate mongo = mock(MongoTemplate.class);
        ArgumentCaptor<Query> query = ArgumentCaptor.forClass(Query.class);
        ArgumentCaptor<Update> update = ArgumentCaptor.forClass(Update.class);
        LlmUsageService service = new LlmUsageService(mongo, mock(RetentionSettingCache.class), 0, 60, 14);
        LlmUsageService.UsageWrite anonymous = audioBuilder().imageCost(0.25).build();
        LlmUsageService.UsageWrite owned = audioBuilder()
                .attribution(anonymous.attribution().withUserId("road.runner"))
                .imageCost(0.25)
                .build();

        service.record(anonymous);
        service.record(owned);

        verify(mongo, times(2)).upsert(query.capture(), update.capture(), eq(LlmUsageDailyDocument.class));
        assertThat(query.getAllValues().get(0).getQueryObject().get("_id"))
                .isNotEqualTo(query.getAllValues().get(1).getQueryObject().get("_id"));
        Document setOnInsert = update.getAllValues().get(1).getUpdateObject().get("$setOnInsert", Document.class);
        assertThat(setOnInsert.get("userId")).isEqualTo("road.runner");
        assertThat(update.getAllValues()
                        .get(0)
                        .getUpdateObject()
                        .get("$setOnInsert", Document.class)
                        .get("userId"))
                .isEqualTo(LlmUsageDailyDocument.NONE);
    }

    @Test
    void bucketId_ofARowWithoutUser_isTheSameAsBeforeUsersWereBooked() {
        String legacy =
                LlmUsageDailyDocument.bucketId("acme", "2026-11-20", "p", "arthur", "r", "m", "USD", UsageKind.CHAT);

        assertThat(LlmUsageDailyDocument.bucketId(
                        "acme",
                        "2026-11-20",
                        "p",
                        LlmUsageDailyDocument.NONE,
                        "arthur",
                        "r",
                        "m",
                        "USD",
                        UsageKind.CHAT))
                .isEqualTo(legacy);
        assertThat(LlmUsageDailyDocument.bucketId(
                        "acme", "2026-11-20", "p", "road.runner", "arthur", "r", "m", "USD", UsageKind.CHAT))
                .isNotEqualTo(legacy);
    }

    @Test
    void flatAmount_isIgnoredForTokenPricedKinds() {
        // DECISION (Zem) is token-priced like EMBEDDING: a stray flat amount
        // must neither replace the token cost nor make an unpriced call priced.
        for (UsageKind kind : new UsageKind[] {UsageKind.CHAT, UsageKind.EMBEDDING, UsageKind.DECISION}) {
            LlmUsageService.UsageWrite priced = baseBuilder()
                    .kind(kind)
                    .tokensIn(10_000)
                    .priceInputPerMTok(3.00)
                    .imageCost(9.99)
                    .currency("USD")
                    .build();
            assertThat(LlmUsageService.build(priced).getCostTotal())
                    .as(kind.name())
                    .isCloseTo(0.03, within(1e-9));
            assertThat(priced.priced()).as(kind.name()).isTrue();

            LlmUsageService.UsageWrite unpriced =
                    baseBuilder().kind(kind).tokensIn(10_000).imageCost(9.99).build();
            assertThat(LlmUsageService.build(unpriced).getCostTotal())
                    .as(kind.name())
                    .isZero();
            assertThat(unpriced.priced()).as(kind.name()).isFalse();
        }
    }

    @Test
    void flatPriced_coversExactlyImageAndAudio() {
        assertThat(UsageKind.IMAGE.flatPriced()).isTrue();
        assertThat(UsageKind.AUDIO.flatPriced()).isTrue();
        assertThat(UsageKind.CHAT.flatPriced()).isFalse();
        assertThat(UsageKind.EMBEDDING.flatPriced()).isFalse();
        assertThat(UsageKind.DECISION.flatPriced()).isFalse();
    }

    @Test
    void priced_isFalseWhenTheModelHasNoRateAtAll() {
        // The distinction that keeps the invoice honest: a model with no
        // `pricing:` block is unknown, not free. The report has to say so
        // instead of adding a silent zero into the total.
        LlmUsageService.UsageWrite unpriced =
                baseBuilder().tokensIn(10_000).tokensOut(5_000).build();
        assertThat(unpriced.priced()).isFalse();

        // A local model declares zero explicitly, which counts as priced.
        LlmUsageService.UsageWrite explicitlyFree = baseBuilder()
                .tokensIn(10_000)
                .tokensOut(5_000)
                .priceInputPerMTok(0.0)
                .priceOutputPerMTok(0.0)
                .currency("EUR")
                .build();
        assertThat(explicitlyFree.priced()).isTrue();
        assertThat(LlmUsageService.build(explicitlyFree).getCostTotal()).isZero();
    }

    @Test
    void bucketId_isStableAndSeparatesAdjacentKeyFields() {
        String a = LlmUsageDailyDocument.bucketId(
                "acme", "2026-06-24", "demo", "arthur", "chat", "gpt-5", "USD", UsageKind.CHAT);
        String b = LlmUsageDailyDocument.bucketId(
                "acme", "2026-06-24", "demo", "arthur", "chat", "gpt-5", "USD", UsageKind.CHAT);
        assertThat(a).isEqualTo(b).startsWith("usage_");

        // Without the \0 separator these two would hash identically.
        String left = LlmUsageDailyDocument.bucketId(
                "acme", "2026-06-24", "de", "moarthur", "chat", "gpt-5", "USD", UsageKind.CHAT);
        assertThat(left).isNotEqualTo(a);

        // Kind is part of the key — same model, different unit.
        String image = LlmUsageDailyDocument.bucketId(
                "acme", "2026-06-24", "demo", "arthur", "chat", "gpt-5", "USD", UsageKind.IMAGE);
        assertThat(image).isNotEqualTo(a);
    }

    @Test
    void dayBucket_isUtcAndExpiryAnchorsOnTheDayNotTheWrite() {
        // 00:30 in UTC+2 is still the previous UTC day — the bucket has to
        // follow UTC, or a late-evening call lands in tomorrow's invoice.
        assertThat(LlmUsageDailyDocument.dayOf(Instant.parse("2026-06-24T22:30:00Z")))
                .isEqualTo("2026-06-24");
        assertThat(LlmUsageDailyDocument.dayStart("2026-06-24")).isEqualTo(Instant.parse("2026-06-24T00:00:00Z"));
    }

    @Test
    void build_prices1hCacheWritesAtTwiceTheWriteRate() {
        // Anthropic bills 5m writes at 1.25× and 1h writes at 2× the input
        // rate. The split arrives in `usage.cache_creation`; the ledger must
        // price the two shares separately or long-TTL recipes are
        // under-costed by half.
        LlmUsageService.UsageWrite w = baseBuilder()
                .cacheWriteTokens(8_000)
                .cacheWrite1hTokens(3_000)
                .priceCacheWritePerMTok(3.75)
                .currency("USD")
                .build();

        LlmUsageDocument d = LlmUsageService.build(w);

        // (5_000 × 3.75 + 3_000 × 7.50) / 1e6 = 0.04125
        assertThat(d.getCostCacheWrite()).isCloseTo(0.04125, within(1e-9));
        assertThat(d.getCacheWriteTokens()).isEqualTo(8_000);
        assertThat(d.getCacheWrite1hTokens()).isEqualTo(3_000);
    }

    @Test
    void build_withoutASplitPricesEveryWriteAtThe5mRate() {
        // Documented fallback: a payload without `usage.cache_creation` keeps
        // the old behaviour instead of inventing a 1h share.
        LlmUsageService.UsageWrite w = baseBuilder()
                .cacheWriteTokens(8_000)
                .priceCacheWritePerMTok(3.75)
                .build();

        assertThat(LlmUsageService.build(w).getCostCacheWrite()).isCloseTo(0.03, within(1e-9));
    }

    @Test
    void dayBucket_incrementsTheWriteCountersAlongsideTheReadOnes() {
        // The day bucket used to skip `cacheWriteTokens` entirely — every
        // cached-write workload showed zero writes in the report while the
        // detail rows carried them.
        MongoTemplate mongo = mock(MongoTemplate.class);
        ArgumentCaptor<Update> update = ArgumentCaptor.forClass(Update.class);
        LlmUsageService service = new LlmUsageService(mongo, mock(RetentionSettingCache.class), 0, 60, 14);

        service.record(baseBuilder()
                .cacheWriteTokens(8_000)
                .cacheWrite1hTokens(3_000)
                .cacheReadTokens(20_000)
                .build());

        verify(mongo).upsert(any(), update.capture(), eq(LlmUsageDailyDocument.class));
        Document inc = update.getValue().getUpdateObject().get("$inc", Document.class);
        assertThat(inc.get("cacheWriteTokens")).isEqualTo(8_000);
        assertThat(inc.get("cacheWrite1hTokens")).isEqualTo(3_000);
        assertThat(inc.get("cacheReadTokens")).isEqualTo(20_000);
    }

    @Test
    void aBooking_isAlsoPublishedAsPrometheusCountersPerProviderInstance() {
        SimpleMeterRegistry registry = new SimpleMeterRegistry();
        LlmUsageService service = new LlmUsageService(
                mock(MongoTemplate.class), mock(RetentionSettingCache.class), 0, 60, 14, new MetricService(registry));

        service.record(baseBuilder()
                .kind(UsageKind.CHAT)
                .outcome(UsageOutcome.SUCCESS)
                .providerInstance("iris")
                .tokensIn(1_000_000)
                .tokensOut(2_000_000)
                .cacheReadTokens(500_000)
                .priceInputPerMTok(0.5)
                .priceOutputPerMTok(1.5)
                .priceCacheReadPerMTok(0.1)
                .currency("EUR")
                .build());

        assertThat(registry.get("vance.llm.usage.calls")
                        .tags("provider", "iris", "kind", "chat", "outcome", "success")
                        .counter()
                        .count())
                .isEqualTo(1.0);
        assertThat(registry.get("vance.llm.usage.tokens")
                        .tags("provider", "iris", "direction", "out")
                        .counter()
                        .count())
                .isEqualTo(2_000_000.0);
        assertThat(registry.get("vance.llm.usage.cost")
                        .tags("provider", "iris", "currency", "EUR")
                        .counter()
                        .count())
                .isCloseTo(0.5 + 3.0 + 0.05, within(1e-9));
    }

    private static LlmUsageService.UsageWrite.UsageWriteBuilder audioBuilder() {
        return LlmUsageService.UsageWrite.builder()
                .attribution(CallAttribution.ofService("acme", "demo", LlmUsageService.CALLER_HOTBLACK))
                .kind(UsageKind.AUDIO)
                .providerInstance("openrouter")
                .providerType("openrouter")
                .providerModel("tts-1")
                .images(1)
                .currency("USD")
                .createdAt(Instant.parse("2026-06-24T12:00:00Z"));
    }

    private static LlmUsageService.UsageWrite.UsageWriteBuilder baseBuilder() {
        return LlmUsageService.UsageWrite.builder()
                .attribution(new CallAttribution("acme", "demo", "sess-1", "proc-1", "frankie", "coding"))
                .providerInstance("openai")
                .providerType("openai")
                .providerModel("glm-5.2")
                .modelAlias("default:code")
                .durationMs(123)
                .contextWindowTokens(131_000)
                .createdAt(Instant.parse("2026-06-24T12:00:00Z"));
    }
}
