package de.mhus.vance.aitest;

import static org.assertj.core.api.Assertions.assertThat;

import de.mhus.vance.api.insights.UsageBucketDto;
import de.mhus.vance.api.insights.UsageReportDto;
import de.mhus.vance.brain.VanceBrainApplication;
import de.mhus.vance.brain.usage.LlmUsageReportService;
import de.mhus.vance.shared.llmusage.CallAttribution;
import de.mhus.vance.shared.llmusage.LlmUsageDailyDocument;
import de.mhus.vance.shared.llmusage.LlmUsageDocument;
import de.mhus.vance.shared.llmusage.LlmUsageService;
import de.mhus.vance.shared.llmusage.UsageKind;
import de.mhus.vance.shared.llmusage.UsageOutcome;
import java.time.Instant;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.data.mongodb.core.MongoTemplate;
import org.springframework.data.mongodb.core.query.Criteria;
import org.springframework.data.mongodb.core.query.Query;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

/**
 * Verifies the usage ledger against a real MongoDB, because the two things
 * that can go wrong here cannot be mocked away.
 *
 * <ol>
 *   <li><b>The day bucket is the invoice.</b> It is written with an atomic
 *       {@code $inc} upsert, and whether concurrent writers merge or clobber
 *       each other is a property of MongoDB, not of our code. A Mockito test
 *       would pass either way.</li>
 *   <li><b>Detail and bucket must agree.</b> This is the only check that can
 *       verify the pre-aggregation at all, and it only works while the
 *       per-call rows still exist — they expire after weeks. Written down
 *       now rather than discovered later against rows that are gone.</li>
 * </ol>
 *
 * <p>Deterministic: no LLM, no foot. Drives {@link LlmUsageService} directly
 * and reads back through {@link LlmUsageReportService}, i.e. the same path
 * the Insights tab uses.
 */
@SpringBootTest(
        classes = VanceBrainApplication.class,
        webEnvironment = SpringBootTest.WebEnvironment.DEFINED_PORT)
@ActiveProfiles("aitest")
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@Tag("it")
class LlmUsageLedgerE2ETest {

    private static final String TENANT = "acme";
    private static final String PROJECT = "instant-hole-usage";
    private static final Instant AT = Instant.parse("2026-06-24T10:15:00Z");
    private static final String DAY = "2026-06-24";

    @Autowired private LlmUsageService usageService;
    @Autowired private LlmUsageReportService reportService;
    @Autowired private MongoTemplate mongoTemplate;

    @DynamicPropertySource
    static void mongoProperties(DynamicPropertyRegistry registry) {
        AbstractAiTest.wipeAiTestArtifacts();
        MongoFixture.start();
        registry.add("spring.mongodb.uri", MongoFixture::uri);
        registry.add("spring.mongodb.database", () -> MongoFixture.DATABASE);
    }

    @BeforeAll
    void clean() {
        mongoTemplate.remove(
                Query.query(Criteria.where("tenantId").is(TENANT)),
                LlmUsageDailyDocument.class);
        mongoTemplate.remove(
                Query.query(Criteria.where("tenantId").is(TENANT)),
                LlmUsageDocument.class);
    }

    @Test
    void concurrentWritersMergeIntoOneBucketWithoutLosingAnAttempt() throws Exception {
        int threads = 8;
        int perThread = 25;
        ExecutorService pool = Executors.newFixedThreadPool(threads);
        CountDownLatch start = new CountDownLatch(1);
        CountDownLatch done = new CountDownLatch(threads);

        for (int t = 0; t < threads; t++) {
            pool.submit(() -> {
                try {
                    start.await();
                    for (int i = 0; i < perThread; i++) {
                        usageService.record(write("concurrent")
                                .tokensIn(100).tokensOut(10).build());
                    }
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                } finally {
                    done.countDown();
                }
            });
        }
        start.countDown();
        assertThat(done.await(60, TimeUnit.SECONDS)).isTrue();
        pool.shutdownNow();

        LlmUsageDailyDocument bucket = bucket("concurrent");
        assertThat(bucket).isNotNull();
        // The whole point: 200 concurrent $inc operations, none lost.
        assertThat(bucket.getCalls()).isEqualTo((long) threads * perThread);
        assertThat(bucket.getTokensIn()).isEqualTo((long) threads * perThread * 100);
        assertThat(bucket.getTokensOut()).isEqualTo((long) threads * perThread * 10);
    }

    @Test
    void bucketTotalsMatchTheDetailRowsTheyAggregate() {
        String caller = "reconcile";
        usageService.record(write(caller).tokensIn(1_000).tokensOut(200)
                .priceInputPerMTok(3.0).priceOutputPerMTok(15.0).currency("USD").build());
        usageService.record(write(caller).tokensIn(2_500).tokensOut(400)
                .priceInputPerMTok(3.0).priceOutputPerMTok(15.0).currency("USD").build());
        usageService.record(write(caller).tokensIn(300).tokensOut(0)
                .outcome(UsageOutcome.FAILED).attempt(2)
                .priceInputPerMTok(3.0).priceOutputPerMTok(15.0).currency("USD").build());

        List<LlmUsageDocument> detail = mongoTemplate.find(
                Query.query(Criteria.where("tenantId").is(TENANT)
                        .and("engineName").is(caller)),
                LlmUsageDocument.class);
        assertThat(detail).hasSize(3);

        LlmUsageDailyDocument bucket = bucket(caller);
        assertThat(bucket).isNotNull();

        long detailTokensIn = detail.stream()
                .filter(d -> d.getOutcome() != UsageOutcome.FAILED)
                .mapToLong(LlmUsageDocument::getTokensIn).sum();
        double detailCost = detail.stream()
                .filter(d -> d.getOutcome() != UsageOutcome.FAILED)
                .mapToDouble(LlmUsageDocument::getCostTotal).sum();

        assertThat(bucket.getCalls()).isEqualTo(2);
        assertThat(bucket.getTokensIn()).isEqualTo(detailTokensIn);
        // The bucket carries integer micro-units; the per-call rows still carry
        // doubles, because nothing accumulates those. Compared at the bucket's
        // resolution, which is the point of storing it that way.
        assertThat(bucket.getCostTotalMicros())
                .isEqualTo(LlmUsageService.toMicros(detailCost));

        // Failures ride along as their own counters — never folded into the
        // amount, or the fix would make the invoice worse instead of better.
        assertThat(bucket.getCallsFailed()).isEqualTo(1);
        assertThat(bucket.getTokensInFailed()).isEqualTo(300);
        assertThat(bucket.getCostTotalMicros())
                .isLessThan(bucket.getCostTotalMicros() + bucket.getCostFailedMicros());
    }

    @Test
    void unpricedVolumeIsCountedSoTheReportCanStateItsCoverage() {
        usageService.record(write("priced").tokensIn(1_000).tokensOut(100)
                .priceInputPerMTok(3.0).priceOutputPerMTok(15.0).currency("USD").build());
        // No rate at all: the row is real, the amount is unknown. Adding a
        // silent zero into the total is what this counter exists to prevent.
        usageService.record(write("unpriced").tokensIn(5_000).tokensOut(500).build());

        assertThat(bucket("priced").getUnpricedCalls()).isZero();
        LlmUsageDailyDocument unpriced = bucket("unpriced");
        assertThat(unpriced.getUnpricedCalls()).isEqualTo(1);
        assertThat(unpriced.getUnpricedTokensIn()).isEqualTo(5_000);
        assertThat(unpriced.getCostTotalMicros()).isZero();
    }

    @Test
    void reportReadsTheBucketsAndSeparatesCallers() {
        usageService.record(write("report-a").tokensIn(1_000).tokensOut(100)
                .priceInputPerMTok(3.0).priceOutputPerMTok(15.0).currency("USD").build());
        usageService.record(write("report-b").tokensIn(4_000).tokensOut(400)
                .priceInputPerMTok(3.0).priceOutputPerMTok(15.0).currency("USD").build());

        UsageReportDto byCaller = reportService.byCaller(
                TENANT, AT.minusSeconds(86_400), AT.plusSeconds(86_400));

        UsageBucketDto a = row(byCaller, "report-a");
        UsageBucketDto b = row(byCaller, "report-b");
        assertThat(a).isNotNull();
        assertThat(b).isNotNull();
        assertThat(a.getTokensIn()).isEqualTo(1_000);
        assertThat(b.getTokensIn()).isEqualTo(4_000);
        assertThat(b.getCostTotal()).isGreaterThan(a.getCostTotal());

        // Detail rows still exist, so the report can offer a drill-down and
        // says from when.
        assertThat(byCaller.getDetailHorizon()).isNotNull();
    }

    @Test
    void imageCallsLandInTheSameLedgerPricedPerImage() {
        usageService.record(LlmUsageService.UsageWrite.builder()
                .attribution(CallAttribution.ofService(
                        TENANT, PROJECT, LlmUsageService.CALLER_FENCHURCH))
                .kind(UsageKind.IMAGE)
                .providerInstance("gemini")
                .providerType("gemini")
                .providerModel("gemini-2.5-flash-image")
                .images(1)
                .imageCost(0.039)
                .currency("USD")
                .createdAt(AT)
                .build());

        Query q = Query.query(Criteria.where("tenantId").is(TENANT)
                .and("caller").is(LlmUsageService.CALLER_FENCHURCH)
                .and("kind").is(UsageKind.IMAGE.name()));
        LlmUsageDailyDocument bucket =
                mongoTemplate.findOne(q, LlmUsageDailyDocument.class);
        assertThat(bucket).isNotNull();
        assertThat(bucket.getImages()).isEqualTo(1);
        assertThat(bucket.getCostTotalMicros())
                .isEqualTo(LlmUsageService.toMicros(0.039));
        // Same collection as chat — one reader for the whole invoice, which
        // is exactly what image_call_records never had.
        assertThat(bucket.getKind()).isEqualTo(UsageKind.IMAGE);
    }

    // ──────────────────── helpers ────────────────────

    private LlmUsageService.UsageWrite.UsageWriteBuilder write(String caller) {
        return LlmUsageService.UsageWrite.builder()
                .attribution(new CallAttribution(
                        TENANT, PROJECT, "sess-1", "proc-1", caller, "some-recipe"))
                .providerInstance("cortecs")
                .providerType("openai")
                .providerModel("kimi-k3")
                .modelAlias("cortecs:kimi-k3")
                .durationMs(120)
                .createdAt(AT);
    }

    private LlmUsageDailyDocument bucket(String caller) {
        return mongoTemplate.findOne(
                Query.query(Criteria.where("tenantId").is(TENANT)
                        .and("day").is(DAY)
                        .and("caller").is(caller)),
                LlmUsageDailyDocument.class);
    }

    private static UsageBucketDto row(UsageReportDto report, String key) {
        return report.getBuckets().stream()
                .filter(b -> key.equals(b.getKey()))
                .findFirst()
                .orElse(null);
    }
}
