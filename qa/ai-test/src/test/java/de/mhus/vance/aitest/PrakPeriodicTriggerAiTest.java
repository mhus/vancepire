package de.mhus.vance.aitest;

import static org.assertj.core.api.Assertions.assertThat;

import com.mongodb.client.model.Filters;
import com.mongodb.client.model.Sorts;
import de.mhus.vance.brain.VanceBrainApplication;
import de.mhus.vance.shared.settings.LanguageResolver;
import de.mhus.vance.shared.settings.SettingService;
import java.time.Duration;
import org.bson.Document;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.data.mongodb.core.MongoTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

/**
 * Periodic Prak end-to-end happy-path: after a few substantive
 * USER turns in an Arthur chat, the
 * {@code de.mhus.vance.brain.prak.PrakPeriodicListener} should fire
 * the side-channel via {@code PrakPeriodicTrigger.maybeFire}, the
 * runner should call the real {@code _prak} recipe through
 * {@code LightLlmService}, and the result should land in three
 * persistence layers:
 *
 * <ol>
 *   <li>{@code prak_runs} — at least one row with
 *       {@code trigger="periodic"} appears.</li>
 *   <li>{@code memories} — at least one {@code kind=INSIGHT}
 *       document carries {@code metadata.generatedBy="prak"}.</li>
 *   <li>{@code chat_messages.tags} — at least one row has a
 *       {@code STRENGTH:*} tag, proving the {@code SpanStrengthDeriver}
 *       persisted overrides.</li>
 * </ol>
 *
 * <p>Assertions are <em>structural</em> only — counts, presence of
 * fields. The LLM's specific extracted items vary across runs; the
 * test cares whether the wiring works end-to-end, not whether item
 * #3 happens to be classified as INSTRUCTION today.
 *
 * <p>Configuration twist for the test: the periodic-trigger
 * {@code turns} threshold is lowered to 3 so 4-5 USER messages
 * suffice to cross it, instead of the production default of 25.
 * Costs ~$0.01-0.05 per run on {@code default:fast} (Haiku/Flash).
 */
@SpringBootTest(classes = VanceBrainApplication.class, webEnvironment = SpringBootTest.WebEnvironment.DEFINED_PORT)
@ActiveProfiles("aitest")
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@Tag("llm")
class PrakPeriodicTriggerAiTest {

    private static final FootProcess foot = new FootProcess();

    private static final String TENANT = "acme";
    private static final String SEED_PROJECT = "instant-hole";

    @Autowired
    private MongoTemplate mongo;

    @Autowired
    private SettingService settingService;

    @DynamicPropertySource
    static void testProperties(DynamicPropertyRegistry registry) {
        MongoFixture.start();
        registry.add("spring.mongodb.uri", MongoFixture::uri);
        registry.add("spring.mongodb.database", () -> MongoFixture.DATABASE);

        // Enable the side-channel and lower the trigger threshold so a
        // 4-message test can cross it in a reasonable time-budget.
        // Production defaults (25 turns) would make this test ~5x
        // longer and ~5x more expensive in LLM tokens for no extra
        // coverage.
        registry.add("vance.prak.sideChannelEnabled", () -> "true");
        registry.add("vance.prak.periodicTriggerTurns", () -> "3");
        // Disable the token-budget trigger (irrelevant for this test;
        // we want the count trigger to fire deterministically).
        registry.add("vance.prak.periodicTriggerTokenBudget", () -> "0");
        registry.add("vance.prak.periodicTriggerTokenFraction", () -> "0");
        // Don't run inline-Prak from compaction — the periodic
        // listener should be enough on its own.
        registry.add("vance.prak.inlineOnCompaction", () -> "false");
    }

    @BeforeAll
    void startFoot() throws Exception {
        foot.start("foot-application-aitest.yaml");
        boolean up = foot.waitForHealth(Duration.ofSeconds(60));
        assertThat(up)
                .as("foot should expose /debug/health within 60s — see "
                        + foot.workdir().resolve("foot.log"))
                .isTrue();
    }

    @AfterAll
    void stopFoot() {
        foot.stop();
    }

    @Test
    void periodicPrakRunsEndToEndAndWritesAllPersistenceLayers() throws Exception {
        // ── 1. Connect, open session in instant-hole (Arthur). ──
        FootProcess.CommandResult connect = foot.command("/connect");
        assertThat(connect.matched()).isTrue();
        boolean opened = pollUntil(
                Duration.ofSeconds(30), () -> Boolean.TRUE.equals(foot.state().get("connectionOpen")));
        assertThat(opened).isTrue();

        FootProcess.CommandResult create = foot.command("/session-create " + SEED_PROJECT);
        assertThat(create.matched()).as("/session-create should resolve").isTrue();

        boolean arthurAppeared = pollUntil(Duration.ofSeconds(15), () -> {
            Document p = mongo.getCollection("think_processes")
                    .find(Filters.and(Filters.eq("tenantId", TENANT), Filters.eq("thinkEngine", "arthur")))
                    .first();
            return p != null;
        });
        assertThat(arthurAppeared)
                .as("Arthur chat-process should appear in instant-hole within 15s")
                .isTrue();

        Document arthur = mongo.getCollection("think_processes")
                .find(Filters.and(Filters.eq("tenantId", TENANT), Filters.eq("thinkEngine", "arthur")))
                .sort(Sorts.descending("_id"))
                .first();
        assertThat(arthur).isNotNull();
        String arthurId = arthur.getObjectId("_id").toHexString();

        // The prompts below are German; the hot-path markers are language-aware
        // (HotPathMarkerDetector), so the chat language must say so — otherwise
        // the cheap-path filter finds no marker and skips the span as no-substance.
        settingService.setStringValue(
                TENANT, SettingService.SCOPE_PROJECT, SEED_PROJECT, LanguageResolver.Keys.CHAT_LANGUAGE, "de");

        // ── 2. Push four substantive turns. Each prompt is crafted to
        //       produce promotable items: preferences, instructions,
        //       and a factual statement. With periodicTriggerTurns=3,
        //       the trigger fires after the 3rd assistant message. ──
        String[] prompts = {
            "Ich heisse Mike und arbeite hauptsächlich an Java-Projekten " + "mit Maven und Spring Boot.",
            "Bitte merk dir: ab jetzt nur kurze, präzise Antworten ohne " + "ausufernde Erklärungen.",
            "Vergiss nie: in diesem Projekt verwenden wir ausschliesslich "
                    + "JSpecify für Null-Safety, nicht javax.annotation.",
            "Erzähl mir kurz wo ich anfangen sollte wenn ich ein Spring-"
                    + "Boot-Profil für Production-Deployment einrichte."
        };
        for (String p : prompts) {
            FootProcess.InputResult turn = foot.chat(p);
            assertThat(turn.ok())
                    .as("/debug/chat should succeed for: %s; error: %s", p, turn.error())
                    .isTrue();
        }

        // ── 3. Wait until at least one prak_runs row appears with
        //       trigger="periodic". 90s upper bound: each Arthur turn
        //       can take 20-30s under the default model, plus the
        //       Prak side-channel itself adds 5-10s with default:fast. ──
        boolean prakFired = pollUntil(Duration.ofSeconds(180), () -> {
            long count = mongo.getCollection("prak_runs")
                    .countDocuments(Filters.and(
                            Filters.eq("tenantId", TENANT),
                            Filters.eq("processId", arthurId),
                            Filters.eq("trigger", "periodic")));
            return count >= 1;
        });
        assertThat(prakFired)
                .as("Periodic Prak should produce >= 1 prak_runs row within 180s")
                .isTrue();

        // ── 4. Inspect the audit row. ──
        Document run = mongo.getCollection("prak_runs")
                .find(Filters.and(
                        Filters.eq("tenantId", TENANT),
                        Filters.eq("processId", arthurId),
                        Filters.eq("trigger", "periodic")))
                .sort(Sorts.descending("_id"))
                .first();
        assertThat(run).isNotNull();
        assertThat(run.getInteger("windowMessages"))
                .as("Window should cover >= 3 unrated messages (threshold)")
                .isGreaterThanOrEqualTo(3);
        assertThat(run.getLong("durationMs"))
                .as("Side-channel duration should be positive and < 60s")
                .isBetween(1L, 60_000L);
        assertThat(run.getString("runId"))
                .as("runId should be set and correlate with the periodic prefix")
                .startsWith("periodic-");

        // ── 5. At least one Prak-generated INSIGHT should be persisted.
        //       Content varies per LLM run; we only assert presence. ──
        long prakInsights = mongo.getCollection("memories")
                .countDocuments(Filters.and(
                        Filters.eq("tenantId", TENANT),
                        Filters.eq("kind", "INSIGHT"),
                        Filters.eq("metadata.generatedBy", "prak")));
        assertThat(prakInsights)
                .as("At least one INSIGHT memory with metadata.generatedBy=prak "
                        + "should exist after the periodic run")
                .isGreaterThanOrEqualTo(1);

        // ── 6. SpanStrengthDeriver should have written STRENGTH:* tags.
        //       At least one of the four user messages should be tagged.
        //       Default mode writes WEAK / STRONG only; NORMAL is implicit.
        //       We accept any STRENGTH:* presence as proof of wiring. ──
        long taggedMessages = mongo.getCollection("chat_messages")
                .countDocuments(Filters.and(
                        Filters.eq("tenantId", TENANT),
                        Filters.eq("thinkProcessId", arthurId),
                        Filters.regex("tags", "^STRENGTH:")));
        assertThat(taggedMessages)
                .as("At least one chat message should carry a STRENGTH:* tag "
                        + "(proof that SpanStrengthDeriver persisted overrides)")
                .isGreaterThanOrEqualTo(1);
    }

    // ── helpers (kept private — same shape as the other ai-tests) ──

    private interface BoolSupplier {
        boolean getAsBoolean() throws Exception;
    }

    private static boolean pollUntil(Duration timeout, BoolSupplier check) throws Exception {
        long deadline = System.nanoTime() + timeout.toNanos();
        while (System.nanoTime() < deadline) {
            if (check.getAsBoolean()) {
                return true;
            }
            Thread.sleep(500);
        }
        return false;
    }
}
