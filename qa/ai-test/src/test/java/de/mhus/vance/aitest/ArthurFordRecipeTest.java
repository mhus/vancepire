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
import java.util.regex.Pattern;
import org.bson.Document;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.jspecify.annotations.Nullable;

/**
 * End-to-end test: Arthur (chat orchestrator) delegates an operational
 * web-research lookup to a Ford-based worker recipe. The user message is
 * phrased as an explicit "use web search" request so the work falls into
 * the {@code web-research} / {@code quick-lookup} territory the Arthur
 * prompt instructs to delegate.
 *
 * <p>What is verified:
 * <ul>
 *   <li>{@code /session-create} brings up an Arthur chat-process.</li>
 *   <li>Sending a chat message triggers Arthur to call
 *       {@code process_spawn} → a child process appears in
 *       {@code think_processes} with {@code thinkEngine = "ford"} and
 *       {@code parentProcessId = arthur.id}.</li>
 *   <li>The child carries a Ford-family recipe ({@code ford},
 *       {@code quick-lookup}, {@code analyze}, {@code code-read},
 *       {@code web-research}, {@code marvin-worker}, or {@code default}).</li>
 *   <li>The Arthur turn produces at least one assistant chat message
 *       (proving the pipeline is alive end-to-end).</li>
 * </ul>
 *
 * <p>Avoid trivial tasks like "what is the current server time" — Arthur
 * has {@code current_time} as a primary tool and will (correctly) ANSWER
 * directly rather than DELEGATE. The prompt explicitly says
 * "conduct a quick web search" so the only sensible action is DELEGATE
 * with a web-research recipe.
 *
 * <p>This is an LLM-driven test — Gemini Flash via the alias resolver. It
 * requires {@code confidential/init-settings.yaml} to carry a working
 * {@code ai.provider.gemini.apiKey}. If the LLM picks a different
 * delegation path, the test fails — that is intentional and is the signal
 * that the Arthur prompt or recipe descriptions need tuning.
 */
@Tag("llm")
class ArthurFordRecipeTest extends AbstractAiTest {

    /**
     * Recipes whose engine is Ford in the bundled catalog. We accept any of
     * these as "Arthur correctly delegated to a Ford worker".
     */
    private static final List<String> FORD_RECIPES = List.of(
            "default", "ford", "quick-lookup", "analyze", "code-read",
            "web-research", "marvin-worker");

    /**
     * Marker keywords for "the reply actually addresses the topic" —
     * Java release naming. The reply also passes if it contains a digit
     * (real release-version numbers always do), so this is the lower
     * bar for prose-only answers.
     */
    private static final List<String> TOPIC_MARKERS = List.of(
            "java", "release", "released", "version",
            "veröffentlicht", "veroeffentlicht", "erscheinung",
            "lts", "feature");

    /** {@code true} ⇔ the content contains a decimal digit. */
    private static final Pattern HAS_DIGIT = Pattern.compile("\\d");

    @Test
    void arthurDelegatesLookupToFordWorker() throws Exception {
        String arthurId = connectAndCreateSession("instant-hole");

        // Naming the recipe explicitly is the most reliable way to
        // exercise the Arthur → Ford delegation path. Gemini Flash
        // will otherwise short-circuit trivial "current time" /
        // "what year was X released" requests via its own primary
        // tools (current_time, web_search) and emit ANSWER directly
        // — correct UX but bypasses the spawn we want to test.
        // The recipe-name "web-research" in the prompt also pins the
        // deterministic recipe-router match (see
        // specification/public/recipe-routing.md §4.1) so a NONE-default
        // fall-through can't accidentally satisfy the assertion.
        FootProcess.InputResult chat = foot.chat(
                "Please use the web-research recipe to look up what "
                        + "year Java 17 was released as LTS, and reply "
                        + "with the year plus a one-sentence note about "
                        + "whether it is still the latest LTS.");
        assertThat(chat.kind()).isEqualTo("CHAT");

        // Arthur's tool call lands in Mongo as a new think-process with
        // engine=ford and parentProcessId=arthurId. Poll generously — a
        // cold LLM round-trip + spawn can take ~30-90s on Flash.
        Document fordWorker = pollForOne(
                "think_processes",
                Filters.and(
                        Filters.eq("tenantId", TENANT),
                        Filters.eq("thinkEngine", "ford"),
                        Filters.eq("parentProcessId", arthurId)),
                Duration.ofSeconds(120));
        assertThat(fordWorker)
                .as("Arthur should spawn a Ford-engine child within 120s — "
                        + "see " + foot.workdir().resolve("foot.log") + " and "
                        + "target/ai-test/brain.log on failure")
                .isNotNull();

        String recipe = fordWorker.getString("recipeName");
        assertThat(recipe)
                .as("Arthur should pick a Ford-family recipe — got '%s'", recipe)
                .isIn(FORD_RECIPES);

        // Wait for an Arthur reply that actually carries the answer —
        // "I'll check the worker, will report back" used to satisfy
        // this test, which is the very "grün aber leer" pattern we're
        // hardening against. The reply qualifies when it carries
        // topic keywords (java/release/version/lts/...) or a digit
        // (the requested year).
        Document arthurReply = waitForTopicReply(arthurId, Duration.ofSeconds(120));
        if (arthurReply == null) {
            Document latest = findLatestArthurAssistant(arthurId);
            String latestContent = latest == null
                    ? "(no Arthur reply at all)"
                    : latest.getString("content");
            String shortcoming = topicReplyShortcoming(latestContent);
            throw new AssertionError(
                    "No substantive topic-reply from Arthur within 120s — "
                            + shortcoming
                            + "\nLatest reply was:\n" + latestContent
                            + "\nSee target/ai-test/brain.log + "
                            + foot.workdir().resolve("foot.log"));
        }

        // Worker-content existence: the spawned Ford worker must have
        // produced at least one ASSISTANT message. Without it, Arthur's
        // synthesis would be a hallucination on top of an empty source.
        String workerId = fordWorker.getObjectId("_id").toHexString();
        Document workerLastReply = findLatestAssistant(workerId);
        assertThat(workerLastReply)
                .as("Ford worker should have produced at least one ASSISTANT "
                        + "message — otherwise Arthur fabricated the answer")
                .isNotNull();
        String workerContent = workerLastReply.getString("content");
        assertThat(workerContent == null ? 0 : workerContent.length())
                .as("Ford worker's reply must be ≥ 20 chars; got: '%s'", workerContent)
                .isGreaterThanOrEqualTo(20);

        // Persist the reply + worker output for human verification.
        exportResult(arthurId, workerId, recipe,
                arthurReply.getString("content"), workerContent);
    }

    /**
     * Polls Mongo for the first Arthur ASSISTANT message that satisfies
     * {@link #topicReplyShortcoming} — substantive, non-refusal, mentions
     * the asked topic / contains a digit. Returns {@code null} on timeout.
     */
    private @Nullable Document waitForTopicReply(String arthurId, Duration timeout)
            throws InterruptedException {
        long deadline = System.nanoTime() + timeout.toNanos();
        while (System.nanoTime() < deadline) {
            for (Document msg : findAll("chat_messages",
                    Filters.and(
                            Filters.eq("thinkProcessId", arthurId),
                            Filters.eq("role", "ASSISTANT")))) {
                if (topicReplyShortcoming(msg.getString("content")) == null) {
                    return msg;
                }
            }
            Thread.sleep(2_000);
        }
        return null;
    }

    /**
     * Returns {@code null} when the reply qualifies as a real topic-answer;
     * otherwise the reason (empty / refusal / too short / no topic hint).
     */
    private static @Nullable String topicReplyShortcoming(@Nullable String content) {
        // Bare-minimum: not empty, not a refusal, ≥ 3 words.
        String basic = LlmReplyAssertions.substantiveShortcoming(content, 3);
        if (basic != null) return basic;
        boolean hasDigit = HAS_DIGIT.matcher(content).find();
        boolean hasTopicWord = LlmReplyAssertions.containsAny(content, TOPIC_MARKERS);
        if (!(hasDigit || hasTopicWord)) {
            return "no topic marker — neither a digit nor a topic keyword "
                    + "(java/release/version/lts/…)";
        }
        return null;
    }

    private @Nullable Document findLatestArthurAssistant(String arthurId) {
        return findLatestAssistant(arthurId);
    }

    private @Nullable Document findLatestAssistant(String processId) {
        return mongo.getCollection("chat_messages")
                .find(Filters.and(
                        Filters.eq("thinkProcessId", processId),
                        Filters.eq("role", "ASSISTANT")))
                .sort(Sorts.descending("createdAt", "_id"))
                .first();
    }

    /**
     * Writes the Arthur synthesis + Ford worker reply + a small process
     * summary under {@code qa/results/ArthurFordRecipeTest/<ts>/}.
     */
    private void exportResult(
            String arthurId, String workerId, @Nullable String workerRecipe,
            @Nullable String arthurReply, @Nullable String workerReply) {
        try {
            Path qa = Path.of("").toAbsolutePath();
            Path results = (qa.getFileName().toString().equals("ai-test")
                    ? qa.getParent() : qa.resolve("qa"))
                    .resolve("results")
                    .resolve("ArthurFordRecipeTest")
                    .resolve(LocalDateTime.now().format(
                            DateTimeFormatter.ofPattern("yyyy-MM-dd_HH-mm-ss")));
            Files.createDirectories(results);

            int arthurWords = LlmReplyAssertions.wordCount(arthurReply);
            int workerWords = LlmReplyAssertions.wordCount(workerReply);
            String header =
                    "# ArthurFordRecipeTest — web-research lookup via Ford recipe\n\n"
                            + "Arthur process:    " + arthurId + "\n"
                            + "Worker process:    " + workerId + "\n"
                            + "Worker recipe:     " + workerRecipe + "\n"
                            + "Arthur word count: " + arthurWords + "\n"
                            + "Worker word count: " + workerWords + "\n\n"
                            + "---\n\n## Arthur synthesis\n\n";
            Files.writeString(results.resolve("arthur-reply.md"),
                    header + (arthurReply == null ? "" : arthurReply),
                    StandardCharsets.UTF_8);
            Files.writeString(results.resolve("worker-reply.md"),
                    "# Ford worker (recipe: " + workerRecipe + ") raw reply\n\n"
                            + (workerReply == null ? "" : workerReply),
                    StandardCharsets.UTF_8);

            StringBuilder summary = new StringBuilder();
            summary.append("Test:    ArthurFordRecipeTest\n");
            summary.append("Tenant:  ").append(TENANT).append('\n');
            summary.append("\n── All processes (this tenant) ──\n");
            List<Document> procs = new ArrayList<>();
            mongo.getCollection("think_processes")
                    .find(Filters.eq("tenantId", TENANT))
                    .into(procs);
            for (Document p : procs) {
                String parent = p.getString("parentProcessId");
                summary.append(String.format(
                        "  %-12s %-30s parent=%s status=%s recipe=%s%n",
                        p.getString("thinkEngine"),
                        p.getString("name"),
                        parent == null ? "-" : parent,
                        p.getString("status"),
                        p.getString("recipeName")));
            }
            Files.writeString(results.resolve("_summary.txt"),
                    summary.toString(),
                    StandardCharsets.UTF_8);
            System.out.println("[ArthurFordRecipeTest] result exported to "
                    + results.toAbsolutePath());
        } catch (IOException e) {
            System.err.println("[ArthurFordRecipeTest] result export failed: " + e);
        }
    }
}
