package de.mhus.vance.aitest;

import static org.assertj.core.api.Assertions.assertThat;

import com.mongodb.client.model.Filters;
import com.mongodb.client.model.Sorts;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.bson.Document;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.jspecify.annotations.Nullable;

/**
 * End-to-end test: Arthur picks up an adversarial decision question
 * and delegates it to the {@code debate-pro-contra} Zaphod recipe —
 * a multi-round debate with a between-round LightLlm consensus
 * check and a synthesis turn at the end.
 *
 * <p>What is verified (beyond the council case in
 * {@link ArthurZaphodRecipeTest}):
 * <ul>
 *   <li>{@code zaphodState.pattern == "DEBATE"}.</li>
 *   <li>{@code zaphodState.maxRounds == 3}.</li>
 *   <li>Each surviving head produced at least one reply per round
 *       run, i.e. {@code head.replies.size() >= 1} and matches the
 *       final {@code currentRound + 1}.</li>
 *   <li>{@code consensusReached} is a definite boolean (the LLM may
 *       converge after one round or exhaust the budget — both are
 *       valid outcomes) and {@code consensusReason} is non-empty.</li>
 *   <li>Synthesis substantively addresses the topic.</li>
 *   <li>Debate-specific round drafts at
 *       {@code _zaphod-drafts/<processId>/<head>-round-<N>.md} exist
 *       for at least one head and at least one round.</li>
 * </ul>
 *
 * <p>LLM-driven; tune the user message or the recipe description if
 * Arthur picks the wrong path.
 */
@Tag("llm")
class ArthurZaphodDebateRecipeTest extends AbstractAiTest {

    /**
     * Topic markers for the "ship now vs. wait for the security audit"
     * question. The synthesis must mention at least one — the LLM
     * may lean on shipping-vocabulary or audit-vocabulary.
     */
    private static final List<String> TOPIC_MARKERS = List.of(
            "ship", "release", "deploy", "launch",
            "audit", "security", "review", "delay",
            "risk", "compliance", "vulnerab",
            "pro", "contra", "argument");

    @Test
    void arthurDelegatesAdversarialDecisionToDebate() throws Exception {
        String arthurId = connectAndCreateSession("instant-hole");

        // Phrase the request to land on debate (positions can shift)
        // rather than council (just collect perspectives).
        FootProcess.InputResult chat = foot.chat(
                "We have a backend release ready to ship today, but the "
                + "security audit is still outstanding (results in 2 weeks). "
                + "I want a pro/contra DEBATE — pro argues for shipping "
                + "now, contra argues for waiting. Run it with the "
                + "debate-pro-contra recipe so the two positions can "
                + "actually push back on each other.");
        assertThat(chat.kind()).isEqualTo("CHAT");

        Document zaphodWorker = pollForOne(
                "think_processes",
                Filters.and(
                        Filters.eq("tenantId", TENANT),
                        Filters.eq("thinkEngine", "zaphod"),
                        Filters.eq("parentProcessId", arthurId)),
                Duration.ofSeconds(150));
        assertThat(zaphodWorker)
                .as("Arthur should spawn a Zaphod-engine child within 150s — "
                        + "see " + foot.workdir().resolve("foot.log") + " on failure")
                .isNotNull();

        String recipe = zaphodWorker.getString("recipeName");
        assertThat(recipe)
                .as("Arthur should pick the debate-pro-contra recipe — got '%s'", recipe)
                .isEqualTo("debate-pro-contra");

        // ZaphodEngine.start populates engineParams.zaphodState with pattern=DEBATE.
        boolean zaphodStarted = pollUntil(Duration.ofSeconds(60), () -> {
            Document fresh = findOne("think_processes",
                    Filters.eq("_id", zaphodWorker.getObjectId("_id")));
            if (fresh == null) return false;
            Document params = fresh.get("engineParams", Document.class);
            if (params == null) return false;
            Object stateRaw = params.get("zaphodState");
            if (!(stateRaw instanceof Map)) return false;
            return "DEBATE".equals(((Map<?, ?>) stateRaw).get("pattern"));
        });
        assertThat(zaphodStarted)
                .as("ZaphodEngine.start should set zaphodState.pattern=DEBATE within 60s")
                .isTrue();

        // ─── At least two head sub-processes must be spawned. The
        //     debate recipe declares exactly 2 (pro, contra).
        String zaphodId = zaphodWorker.getObjectId("_id").toHexString();
        boolean headsSpawned = pollUntil(Duration.ofSeconds(120), () -> {
            long count = mongo.getCollection("think_processes")
                    .countDocuments(Filters.eq("parentProcessId", zaphodId));
            return count >= 2;
        });
        assertThat(headsSpawned)
                .as("Zaphod should spawn at least 2 head sub-processes (pro + contra) within 120s")
                .isTrue();

        // ─── Wait for the synthesis. Debate can run 1-3 rounds × 2 heads
        //     + N consensus checks + 1 synthesizer = up to ~7-9 LLM
        //     round-trips. 6-min budget covers worst case (3 rounds).
        boolean synthesised = pollUntil(Duration.ofSeconds(360), () -> {
            Document fresh = findOne("think_processes",
                    Filters.eq("_id", zaphodWorker.getObjectId("_id")));
            if (fresh == null) return false;
            Object epRaw = fresh.get("engineParams");
            if (!(epRaw instanceof Map)) return false;
            Object stateRaw = ((Map<?, ?>) epRaw).get("zaphodState");
            if (!(stateRaw instanceof Map)) return false;
            Object synthesis = ((Map<?, ?>) stateRaw).get("synthesis");
            return synthesis instanceof String s && !s.isBlank();
        });
        assertThat(synthesised)
                .as("Zaphod debate should produce a non-empty synthesis within 360s")
                .isTrue();

        Document fresh = findOne("think_processes",
                Filters.eq("_id", zaphodWorker.getObjectId("_id")));
        @SuppressWarnings("unchecked")
        Map<String, Object> ep = (Map<String, Object>) fresh.get("engineParams");
        @SuppressWarnings("unchecked")
        Map<String, Object> state = (Map<String, Object>) ep.get("zaphodState");
        String synthesis = (String) state.get("synthesis");
        Number maxRounds = (Number) state.get("maxRounds");
        Number currentRound = (Number) state.get("currentRound");
        Boolean consensusReached = (Boolean) state.get("consensusReached");
        String consensusReason = (String) state.get("consensusReason");

        // ─── Debate-specific state assertions.
        assertThat(maxRounds)
                .as("maxRounds must come from recipe (debate-pro-contra → 3)")
                .isNotNull();
        assertThat(maxRounds.intValue()).isEqualTo(3);
        assertThat(currentRound)
                .as("currentRound must be set by the engine — got null")
                .isNotNull();
        assertThat(currentRound.intValue())
                .as("currentRound must stay within [0, maxRounds-1]")
                .isGreaterThanOrEqualTo(0)
                .isLessThan(3);
        assertThat(consensusReached)
                .as("consensusReached is a definite boolean (either branch is valid)")
                .isNotNull();
        // consensusReason is only guaranteed when at least one check ran
        // (currentRound > 0 means a consensus check happened) OR
        // consensus was reached on round 1 (round 0 finished, check ran).
        if (currentRound.intValue() > 0 || (consensusReached != null && consensusReached)) {
            assertThat(consensusReason)
                    .as("consensusReason must be set after a consensus check ran")
                    .isNotBlank();
        }

        // ─── Per-head reply trace: every surviving head must have
        //     produced replies.size() == currentRound + 1 entries, and
        //     each entry must be a substantive string.
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> heads = (List<Map<String, Object>>) state.get("heads");
        assertThat(heads).isNotNull().hasSize(2);
        int substantiveHeads = 0;
        StringBuilder headTrace = new StringBuilder();
        for (Map<String, Object> h : heads) {
            String name = (String) h.get("name");
            String status = (String) h.get("status");
            @SuppressWarnings("unchecked")
            List<String> replies = (List<String>) h.get("replies");
            int replyCount = replies == null ? 0 : replies.size();
            int maxLen = 0;
            if (replies != null) {
                for (String r : replies) if (r != null && r.length() > maxLen) maxLen = r.length();
            }
            headTrace.append("\n  head ").append(name)
                    .append(" status=").append(status)
                    .append(" replies=").append(replyCount)
                    .append(" longestReplyChars=").append(maxLen);
            if (!"FAILED".equals(status)) {
                assertThat(replyCount)
                        .as("surviving head '%s' must have replied once per round run "
                                + "(currentRound+1 = %d); replies seen: %d",
                                name, currentRound.intValue() + 1, replyCount)
                        .isEqualTo(currentRound.intValue() + 1);
                // At least one reply ≥ 100 chars + non-refusal counts
                // as substantive. We don't pin the round it came from.
                boolean anySubstantive = false;
                if (replies != null) {
                    for (String r : replies) {
                        if (r != null && r.length() >= 100
                                && LlmReplyAssertions.refusalShortcoming(r) == null) {
                            anySubstantive = true;
                            break;
                        }
                    }
                }
                if (anySubstantive) substantiveHeads++;
            }
        }
        assertThat(substantiveHeads)
                .as("at least one head must have produced a substantive reply:" + headTrace)
                .isGreaterThanOrEqualTo(1);

        // ─── Synthesis substance: ≥ 50 words, non-refusal, mentions
        //     the topic.
        String synthShortcoming = LlmReplyAssertions.substantiveShortcoming(
                synthesis, 50);
        assertThat(synthShortcoming)
                .as("Synthesis must be substantive — got: %s\nSynthesis was:\n%s",
                        synthShortcoming, synthesis)
                .isNull();
        String topicMiss = LlmReplyAssertions.missingTopicShortcoming(
                synthesis, TOPIC_MARKERS);
        assertThat(topicMiss)
                .as("Synthesis must mention the ship-vs-audit topic. Synthesis was:\n%s",
                        synthesis)
                .isNull();

        // ─── Round drafts: at least one head produced a per-round draft
        //     document. Debate writes _zaphod-drafts/<id>/<head>-round-<N>.md.
        long roundDraftCount = mongo.getCollection("documents")
                .countDocuments(Filters.and(
                        Filters.eq("tenantId", TENANT),
                        Filters.regex("path",
                                "_zaphod-drafts/" + zaphodId + "/[^/]+-round-\\d+\\.md")));
        assertThat(roundDraftCount)
                .as("at least one round-draft document must exist under "
                        + "_zaphod-drafts/<id>/<head>-round-<N>.md")
                .isGreaterThanOrEqualTo(1);

        // ─── Head sub-processes for debug export.
        List<Document> headProcesses = new ArrayList<>();
        mongo.getCollection("think_processes")
                .find(Filters.eq("parentProcessId", zaphodId))
                .sort(Sorts.ascending("_id"))
                .into(headProcesses);

        exportResult(arthurId, zaphodId, recipe, synthesis, state, headProcesses);
    }

    /**
     * Writes synthesis + per-head replies (one file per round) +
     * zaphodState JSON to {@code qa/results/ArthurZaphodDebateRecipeTest/<ts>/}.
     */
    private void exportResult(
            String arthurId, String zaphodId, @Nullable String recipe,
            @Nullable String synthesis,
            Map<String, Object> zaphodState,
            List<Document> headProcesses) {
        try {
            Path qa = Path.of("").toAbsolutePath();
            Path results = (qa.getFileName().toString().equals("ai-test")
                    ? qa.getParent() : qa.resolve("qa"))
                    .resolve("results")
                    .resolve("ArthurZaphodDebateRecipeTest")
                    .resolve(LocalDateTime.now().format(
                            DateTimeFormatter.ofPattern("yyyy-MM-dd_HH-mm-ss")));
            Files.createDirectories(results);

            Files.writeString(results.resolve("synthesis.md"),
                    "# Zaphod Debate Synthesis (recipe: " + recipe + ")\n\n"
                            + (synthesis == null ? "" : synthesis),
                    StandardCharsets.UTF_8);
            Files.writeString(results.resolve("zaphod-state.json"),
                    new Document(zaphodState).toJson(),
                    StandardCharsets.UTF_8);

            // Per-head, per-round dump from the embedded replies list
            // (more faithful than the chat_messages history because
            // it shows exactly what the engine fed to the synthesizer).
            @SuppressWarnings("unchecked")
            List<Map<String, Object>> heads =
                    (List<Map<String, Object>>) zaphodState.get("heads");
            if (heads != null) {
                int hi = 0;
                for (Map<String, Object> h : heads) {
                    String name = (String) h.get("name");
                    String status = (String) h.get("status");
                    @SuppressWarnings("unchecked")
                    List<String> replies = (List<String>) h.get("replies");
                    String safe = name == null ? "head"
                            : name.replaceAll("[^A-Za-z0-9]+", "-")
                                  .replaceAll("^-|-$", "");
                    if (safe.length() > 60) safe = safe.substring(0, 60);
                    if (replies != null) {
                        for (int r = 0; r < replies.size(); r++) {
                            String filename = String.format(
                                    "head-%02d-%s-round-%d.md", hi, safe, r + 1);
                            Files.writeString(results.resolve(filename),
                                    "# Head " + name + " — round " + (r + 1) + "\n\n"
                                            + "Status: " + status + "\n\n---\n\n"
                                            + (replies.get(r) == null ? "" : replies.get(r)),
                                    StandardCharsets.UTF_8);
                        }
                    }
                    hi++;
                }
            }

            Number currentRound = (Number) zaphodState.get("currentRound");
            Number maxRounds = (Number) zaphodState.get("maxRounds");
            Boolean consensusReached = (Boolean) zaphodState.get("consensusReached");
            String consensusReason = (String) zaphodState.get("consensusReason");

            StringBuilder summary = new StringBuilder();
            summary.append("Test:             ArthurZaphodDebateRecipeTest\n");
            summary.append("Tenant:           ").append(TENANT).append('\n');
            summary.append("Recipe:           ").append(recipe).append('\n');
            summary.append("Arthur:           ").append(arthurId).append('\n');
            summary.append("Zaphod:           ").append(zaphodId).append('\n');
            summary.append("Pattern:          DEBATE\n");
            summary.append("MaxRounds:        ").append(maxRounds).append('\n');
            summary.append("FinalRound:       ").append(currentRound).append(" (0-based)\n");
            summary.append("ConsensusReached: ").append(consensusReached).append('\n');
            summary.append("ConsensusReason:  ").append(consensusReason).append('\n');
            summary.append("Heads:            ").append(headProcesses.size()).append('\n');
            summary.append("\n── Per-head reply trace ──\n");
            if (heads != null) {
                for (Map<String, Object> h : heads) {
                    @SuppressWarnings("unchecked")
                    List<String> replies = (List<String>) h.get("replies");
                    summary.append(String.format(
                            "  %-20s status=%s replies=%d%n",
                            h.get("name"), h.get("status"),
                            replies == null ? 0 : replies.size()));
                }
            }
            summary.append("\n── Synthesis stats ──\n  ");
            summary.append("words=").append(LlmReplyAssertions.wordCount(synthesis))
                    .append(" chars=").append(synthesis == null ? 0 : synthesis.length())
                    .append('\n');
            Files.writeString(results.resolve("_summary.txt"),
                    summary.toString(), StandardCharsets.UTF_8);

            System.out.println("[ArthurZaphodDebateRecipeTest] result exported to "
                    + results.toAbsolutePath());
        } catch (IOException e) {
            System.err.println("[ArthurZaphodDebateRecipeTest] result export failed: " + e);
        }
    }
}
