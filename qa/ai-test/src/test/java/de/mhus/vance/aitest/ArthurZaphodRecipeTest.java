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
 * End-to-end test: Arthur picks up a multi-perspective decision question
 * and delegates it to a Zaphod-engine council recipe
 * ({@code council-three-perspectives} or {@code council-bmad-build}).
 *
 * <p>What is verified:
 * <ul>
 *   <li>{@code /session-create} brings up an Arthur chat-process.</li>
 *   <li>Arthur's tool call lands a child process with
 *       {@code thinkEngine = "zaphod"} and {@code parentProcessId = arthur.id}.</li>
 *   <li>The recipe is a Zaphod-family one — {@code zaphod},
 *       {@code council-three-perspectives}, or {@code council-bmad-build}.</li>
 *   <li>{@code ZaphodEngine.start} writes the {@code zaphodState} into
 *       {@code engineParams} (with the head list).</li>
 * </ul>
 *
 * <p>LLM-driven; tune the user message or the recipe description if Arthur
 * picks the wrong path.
 */
@Tag("llm")
class ArthurZaphodRecipeTest extends AbstractAiTest {

    /**
     * Topic markers for the "event sourcing for the order service"
     * question. The synthesis must mention at least one — the LLM
     * choice between event-sourcing-vocabulary and the
     * three-perspectives vocabulary is acceptable.
     */
    private static final List<String> TOPIC_MARKERS = List.of(
            "event sourc", "event-sourc", "eventsourc",
            "order", "service", "architectur",
            "cqrs", "immutab", "replay", "log", "kafka", "eventstore",
            "perspective", "optimist", "skeptic", "pragmati");

    @Test
    void arthurDelegatesDecisionToCouncil() throws Exception {
        String arthurId = connectAndCreateSession("instant-hole");

        // Phrase the request so Arthur should reach for a council recipe:
        // a decision with multiple sensible perspectives.
        FootProcess.InputResult chat = foot.chat(
                "I am torn between two architectures and want a multi-perspective "
                + "consultation. Please run a council with optimist, skeptic and "
                + "pragmatist perspectives on the question 'should we adopt "
                + "event sourcing for the order service?'. "
                + "Use the council-three-perspectives recipe.");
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
                .as("Arthur should pick a Zaphod-family recipe — got '%s'", recipe)
                .isIn("council-three-perspectives", "council-bmad-build", "zaphod");

        // ZaphodEngine.start populates engineParams.zaphodState with the
        // head list parsed from the recipe. Don't pin head names — they
        // vary per recipe.
        boolean zaphodStarted = pollUntil(Duration.ofSeconds(60), () -> {
            Document fresh = findOne("think_processes",
                    Filters.eq("_id", zaphodWorker.getObjectId("_id")));
            if (fresh == null) {
                return false;
            }
            Document params = fresh.get("engineParams", Document.class);
            return params != null && params.get("zaphodState") != null;
        });
        assertThat(zaphodStarted)
                .as("ZaphodEngine.start should populate engineParams.zaphodState within 60s")
                .isTrue();

        // ─── At least one head sub-process must be spawned. Head names
        //     are recipe-defined (council-three-perspectives gives
        //     optimist/skeptic/pragmatist; we don't pin them).
        String zaphodId = zaphodWorker.getObjectId("_id").toHexString();
        boolean someHeadSpawned = pollUntil(Duration.ofSeconds(120), () -> {
            long count = mongo.getCollection("think_processes")
                    .countDocuments(Filters.eq("parentProcessId", zaphodId));
            return count >= 1;
        });
        assertThat(someHeadSpawned)
                .as("Zaphod should spawn at least one head sub-process within 120s")
                .isTrue();

        // ─── Wait for the synthesis. Three sequential Ford heads + one
        //     synthesizer = 4 LLM round-trips, so 4-min budget.
        boolean synthesised = pollUntil(Duration.ofSeconds(240), () -> {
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
                .as("Zaphod should produce a non-empty synthesis within 240s")
                .isTrue();

        Document fresh = findOne("think_processes",
                Filters.eq("_id", zaphodWorker.getObjectId("_id")));
        @SuppressWarnings("unchecked")
        Map<String, Object> ep = (Map<String, Object>) fresh.get("engineParams");
        @SuppressWarnings("unchecked")
        Map<String, Object> state = (Map<String, Object>) ep.get("zaphodState");
        String synthesis = (String) state.get("synthesis");

        // ─── Synthesis substance: ≥ 50 words, non-refusal, mentions
        //     the topic. Catches "I cannot help" and pure boilerplate.
        String synthShortcoming = LlmReplyAssertions.substantiveShortcoming(
                synthesis, 50);
        assertThat(synthShortcoming)
                .as("Synthesis must be substantive — got: %s\nSynthesis was:\n%s",
                        synthShortcoming, synthesis)
                .isNull();
        String topicMiss = LlmReplyAssertions.missingTopicShortcoming(
                synthesis, TOPIC_MARKERS);
        assertThat(topicMiss)
                .as("Synthesis must mention the event-sourcing / perspectives "
                        + "topic. Synthesis was:\n%s", synthesis)
                .isNull();

        // ─── Per-head output: at least one head process must have
        //     produced a substantive ASSISTANT reply. Head-process-
        //     existence alone isn't proof of work.
        List<Document> heads = new ArrayList<>();
        mongo.getCollection("think_processes")
                .find(Filters.eq("parentProcessId", zaphodId))
                .sort(Sorts.ascending("_id"))
                .into(heads);
        int substantiveHeads = 0;
        StringBuilder headTrace = new StringBuilder();
        for (Document h : heads) {
            String hid = h.getObjectId("_id").toHexString();
            Document last = mongo.getCollection("chat_messages")
                    .find(Filters.and(
                            Filters.eq("thinkProcessId", hid),
                            Filters.eq("role", "ASSISTANT")))
                    .sort(Sorts.descending("createdAt"))
                    .first();
            String content = last == null ? null : last.getString("content");
            int len = content == null ? 0 : content.length();
            headTrace.append("\n  head ").append(h.getString("name"))
                    .append(" status=").append(h.getString("status"))
                    .append(" replyLen=").append(len);
            if (len >= 100
                    && LlmReplyAssertions.refusalShortcoming(content) == null) {
                substantiveHeads++;
            }
        }
        assertThat(substantiveHeads)
                .as("at least one head must have produced a substantive (≥100 chars, "
                        + "non-refusal) ASSISTANT reply:" + headTrace)
                .isGreaterThanOrEqualTo(1);

        exportResult(arthurId, zaphodId, recipe, synthesis, state, heads);
    }

    /**
     * Writes synthesis + per-head replies + zaphodState JSON to
     * {@code qa/results/ArthurZaphodRecipeTest/<ts>/}.
     */
    private void exportResult(
            String arthurId, String zaphodId, @Nullable String recipe,
            @Nullable String synthesis,
            Map<String, Object> zaphodState,
            List<Document> heads) {
        try {
            Path qa = Path.of("").toAbsolutePath();
            Path results = (qa.getFileName().toString().equals("ai-test")
                    ? qa.getParent() : qa.resolve("qa"))
                    .resolve("results")
                    .resolve("ArthurZaphodRecipeTest")
                    .resolve(LocalDateTime.now().format(
                            DateTimeFormatter.ofPattern("yyyy-MM-dd_HH-mm-ss")));
            Files.createDirectories(results);

            Files.writeString(results.resolve("synthesis.md"),
                    "# Zaphod Synthesis (recipe: " + recipe + ")\n\n"
                            + (synthesis == null ? "" : synthesis),
                    StandardCharsets.UTF_8);
            Files.writeString(results.resolve("zaphod-state.json"),
                    new Document(zaphodState).toJson(),
                    StandardCharsets.UTF_8);

            int idx = 0;
            for (Document h : heads) {
                String hid = h.getObjectId("_id").toHexString();
                Document last = mongo.getCollection("chat_messages")
                        .find(Filters.and(
                                Filters.eq("thinkProcessId", hid),
                                Filters.eq("role", "ASSISTANT")))
                        .sort(Sorts.descending("createdAt"))
                        .first();
                String content = last == null ? "(no ASSISTANT reply)"
                        : last.getString("content");
                String name = h.getString("name");
                String safe = name == null ? "head"
                        : name.replaceAll("[^A-Za-z0-9]+", "-")
                              .replaceAll("^-|-$", "");
                if (safe.length() > 60) safe = safe.substring(0, 60);
                String filename = String.format("head-%02d-%s.md", idx++, safe);
                Files.writeString(results.resolve(filename),
                        "# Head " + name + "\n\n"
                                + "Status: " + h.getString("status") + "\n"
                                + "Recipe: " + h.getString("recipeName") + "\n\n"
                                + "---\n\n"
                                + (content == null ? "" : content),
                        StandardCharsets.UTF_8);
            }

            StringBuilder summary = new StringBuilder();
            summary.append("Test:    ArthurZaphodRecipeTest\n");
            summary.append("Tenant:  ").append(TENANT).append('\n');
            summary.append("Recipe:  ").append(recipe).append('\n');
            summary.append("Arthur:  ").append(arthurId).append('\n');
            summary.append("Zaphod:  ").append(zaphodId).append('\n');
            summary.append("Heads:   ").append(heads.size()).append('\n');
            summary.append("\n── Per-head status ──\n");
            for (Document h : heads) {
                summary.append(String.format(
                        "  %-30s status=%s recipe=%s%n",
                        h.getString("name"),
                        h.getString("status"),
                        h.getString("recipeName")));
            }
            summary.append("\n── Synthesis stats ──\n  ");
            summary.append("words=").append(LlmReplyAssertions.wordCount(synthesis))
                    .append(" chars=").append(synthesis == null ? 0 : synthesis.length())
                    .append('\n');
            Files.writeString(results.resolve("_summary.txt"),
                    summary.toString(), StandardCharsets.UTF_8);

            System.out.println("[ArthurZaphodRecipeTest] result exported to "
                    + results.toAbsolutePath());
        } catch (IOException e) {
            System.err.println("[ArthurZaphodRecipeTest] result export failed: " + e);
        }
    }
}
