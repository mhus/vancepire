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
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.bson.Document;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

/**
 * End-to-end reproduction of the manual Foot test: the user asks
 * "suche bitte ein rezept fuer hasenbraten", Arthur delegates to a
 * Ford-style worker via the structured {@code DELEGATE} action, the
 * worker fetches the recipe, and Arthur surfaces it to the user via
 * {@code RELAY} — a zero-token pass-through that copies the worker's
 * reply into Arthur's chat under Arthur's voice.
 *
 * <p>Two layers of assertions:
 *
 * <ol>
 *   <li><b>Brain layer</b> — an ASSISTANT message with the recipe
 *       arrives <em>under Arthur's process id</em> (proof that
 *       {@code RELAY} fired and the engine copied the worker's
 *       content). Worker-only chat-messages don't satisfy the
 *       assertion: the architectural promise is "Arthur speaks for
 *       the conversation".</li>
 *   <li><b>Foot UI layer</b> — {@code foot.log} shows a clean
 *       {@code BUSY enter} + {@code BUSY exit} lifecycle: spinner
 *       starts within 2s of {@code /chat}, depth returns to 0
 *       within 5s after the recipe arrives, no orphaned exits.</li>
 * </ol>
 */
@Tag("llm")
class HasenbratenAiTest extends AbstractAiTest {

    // Recipe-shape heuristics (subject / process / refusal / structure /
    // word count) live in HasenbratenRecipeHeuristic so this test and
    // HasenbratenEddieTest agree on what "qualifies as a real recipe"
    // means — same dish, same bar.

    /**
     * Once a clarification question lands, this canned answer goes back
     * — it covers most plausible "klassisch oder modern?" questions
     * without needing to parse the question itself.
     */
    private static final String CLARIFICATION_ANSWER =
            "Bitte ein klassisches Rezept, z.B. mit Wacholder und Rotwein. "
                    + "Gib die vollständigen Zutaten und Zubereitungsschritte aus.";

    /**
     * {@code BUSY enter source='X' depth=N} — emitted by
     * {@code BusyIndicator}. Source is one of {@code chat-roundtrip} or
     * {@code engine_turn_start:<process-name>}.
     */
    private static final Pattern BUSY_ENTER = Pattern.compile(
            "BUSY enter source='([^']+)' depth=(\\d+)");

    /** {@code BUSY exit source='X' depth=N}. */
    private static final Pattern BUSY_EXIT = Pattern.compile(
            "BUSY exit source='([^']+)' depth=(\\d+)");

    @Test
    void arthurFindsHasenbratenRecipe() throws Exception {
        String arthurId = connectAndCreateSession("instant-hole");
        String sessionId = mongo.getCollection("think_processes")
                .find(Filters.eq("_id", new org.bson.types.ObjectId(arthurId)))
                .first()
                .getString("sessionId");

        FootProcess.InputResult ask = foot.chat(
                "suche bitte ein rezept fuer hasenbraten");
        assertThat(ask.kind()).isEqualTo("CHAT");

        // Wait for an Arthur-owned ASSISTANT message that looks like
        // a recipe. RELAY persists the worker's content under Arthur's
        // process id — that's the architectural promise we test.
        Document recipeMsg = waitForArthurRecipe(arthurId, Duration.ofMinutes(3));

        // Up to two clarification round-trips: if Arthur's first
        // ASSISTANT message is a question (relayed worker
        // clarification), answer it and keep waiting.
        int clarificationRoundsLeft = 2;
        while (recipeMsg == null && clarificationRoundsLeft > 0) {
            Document latestArthur = findLatestArthurAssistant(arthurId);
            if (latestArthur == null) {
                break;
            }
            String content = latestArthur.getString("content");
            if (content == null || !isQuestion(content)) {
                break;
            }
            clarificationRoundsLeft--;
            FootProcess.InputResult clarify = foot.chat(CLARIFICATION_ANSWER);
            assertThat(clarify.kind()).isEqualTo("CHAT");
            recipeMsg = waitForArthurRecipe(arthurId, Duration.ofMinutes(3));
        }

        if (recipeMsg == null) {
            // Surface the shortcoming of the latest Arthur reply (if any)
            // so the developer sees which heuristic failed — not just
            // "no recipe arrived".
            Document latestArthur = findLatestArthurAssistant(arthurId);
            String shortcoming = latestArthur == null
                    ? "no Arthur ASSISTANT message at all"
                    : recipeShortcoming(latestArthur.getString("content"));
            throw new AssertionError(
                    "No recipe-shaped Arthur reply arrived within the budget"
                            + " (latest reply: " + shortcoming + ")."
                            + "\n" + dumpAllAssistantMessages(arthurId, sessionId)
                            + "\nSee target/ai-test/brain.log + "
                            + foot.workdir().resolve("foot.log"));
        }

        // Brain-side promise: the recipe is on Arthur's process id.
        // Worker-only recipes (relay didn't fire) would fail here,
        // even though the test would otherwise look like it passed.
        assertThat(recipeMsg.getString("thinkProcessId"))
                .as("recipe must be persisted under Arthur's process (RELAY), "
                        + "not a worker — workers don't speak directly to the user")
                .isEqualTo(arthurId);

        // RELAY-source promise: a worker actually produced content. If
        // Arthur's reply matched the heuristic but no worker ASSISTANT
        // message of substance exists, RELAY has been faked from
        // training-data — that's the very "grün aber leer" failure mode
        // we're hardening against.
        assertWorkerProducedContent(arthurId, sessionId);

        // Foot UI promise: clean spinner lifecycle. Give the BUSY
        // exits a short grace window — the engine_turn_end events are
        // pushed asynchronously after Arthur's RELAY chat-message.
        Thread.sleep(2_000);
        assertSpinnerLifecycle();

        // Persist the recipe + a small summary under qa/results/ so a
        // human can verify the actual content the LLM produced — same
        // pattern as EssayResultExporter, scaled down for a one-shot
        // recipe reply.
        exportResult(arthurId, sessionId, recipeMsg.getString("content"));
    }

    /**
     * Asserts that at least one ASSISTANT chat-message under a worker
     * process (parentProcessId == arthurId) carries non-trivial content.
     * The threshold is intentionally lower than the recipe heuristic —
     * we just want proof RELAY had source material.
     */
    private void assertWorkerProducedContent(String arthurId, String sessionId) {
        List<Document> workerProcesses = findAll("think_processes",
                Filters.and(
                        Filters.eq("tenantId", TENANT),
                        Filters.eq("sessionId", sessionId),
                        Filters.eq("parentProcessId", arthurId)));
        assertThat(workerProcesses)
                .as("Arthur should have spawned at least one worker process "
                        + "for the recipe lookup")
                .isNotEmpty();

        boolean anyWorkerSpoke = false;
        StringBuilder trace = new StringBuilder();
        for (Document w : workerProcesses) {
            String wid = w.getObjectId("_id").toHexString();
            List<Document> wmsgs = findAll("chat_messages",
                    Filters.and(
                            Filters.eq("thinkProcessId", wid),
                            Filters.eq("role", "ASSISTANT")));
            int maxLen = 0;
            for (Document m : wmsgs) {
                String c = m.getString("content");
                int len = c == null ? 0 : c.length();
                if (len > maxLen) maxLen = len;
            }
            trace.append("\n  worker ").append(w.getString("name"))
                    .append(" (id=").append(wid).append(") — ")
                    .append(wmsgs.size()).append(" assistant msgs, ")
                    .append("maxLen=").append(maxLen);
            if (maxLen >= 100) anyWorkerSpoke = true;
        }
        assertThat(anyWorkerSpoke)
                .as("at least one worker must have produced an ASSISTANT "
                        + "message ≥ 100 chars — RELAY without a substantive "
                        + "source means Arthur made it up:" + trace)
                .isTrue();
    }

    /**
     * Writes the recipe content + a summary header to
     * {@code qa/results/HasenbratenAiTest/<timestamp>/recipe.md} so the
     * actual LLM output can be inspected after the test exits. Failure
     * to write is logged, never thrown — the test verdict stands.
     */
    private void exportResult(String arthurId, String sessionId, @org.jspecify.annotations.Nullable String recipeContent) {
        try {
            Path qa = Path.of("").toAbsolutePath();
            Path results = (qa.getFileName().toString().equals("ai-test")
                    ? qa.getParent() : qa.resolve("qa"))
                    .resolve("results")
                    .resolve("HasenbratenAiTest")
                    .resolve(LocalDateTime.now().format(
                            DateTimeFormatter.ofPattern("yyyy-MM-dd_HH-mm-ss")));
            Files.createDirectories(results);

            int words = recipeContent == null
                    ? 0 : recipeContent.trim().split("\\s+").length;
            int chars = recipeContent == null ? 0 : recipeContent.length();
            String header =
                    "# Hasenbraten — recipe relayed by Arthur\n\n"
                            + "Arthur process id: " + arthurId + "\n"
                            + "Session:           " + sessionId + "\n"
                            + "Word count:        " + words + "\n"
                            + "Char count:        " + chars + "\n\n"
                            + "---\n\n";
            Files.writeString(results.resolve("recipe.md"),
                    header + (recipeContent == null ? "" : recipeContent),
                    StandardCharsets.UTF_8);

            // Process-tree summary — analogous to EssayResultExporter._summary.txt.
            StringBuilder summary = new StringBuilder();
            summary.append("Test:    HasenbratenAiTest\n");
            summary.append("Tenant:  ").append(TENANT).append('\n');
            summary.append("Session: ").append(sessionId).append('\n');
            summary.append("\n── Process tree ──\n");
            for (Document p : findAll("think_processes",
                    Filters.eq("sessionId", sessionId))) {
                String parent = p.getString("parentProcessId");
                summary.append(String.format(
                        "  %-12s %-24s parent=%s status=%s%n",
                        p.getString("thinkEngine"),
                        p.getString("name"),
                        parent == null ? "-" : parent,
                        p.getString("status")));
            }
            Files.writeString(results.resolve("_summary.txt"),
                    summary.toString(),
                    StandardCharsets.UTF_8);

            System.out.println("[HasenbratenAiTest] result exported to "
                    + results.toAbsolutePath());
        } catch (IOException e) {
            // Never fail the test on export issues — the verdict is
            // already in.
            System.err.println("[HasenbratenAiTest] result export failed: " + e);
        }
    }

    // ─────────────────────────────────────────────
    // Recipe-arrival polling
    // ─────────────────────────────────────────────

    private @org.jspecify.annotations.Nullable Document waitForArthurRecipe(
            String arthurId, Duration timeout) throws InterruptedException {
        long deadline = System.nanoTime() + timeout.toNanos();
        while (System.nanoTime() < deadline) {
            for (Document msg : findAll("chat_messages",
                    Filters.and(
                            Filters.eq("thinkProcessId", arthurId),
                            Filters.eq("role", "ASSISTANT")))) {
                String content = msg.getString("content");
                if (content != null && looksLikeRecipe(content)) {
                    return msg;
                }
            }
            Thread.sleep(2_000);
        }
        return null;
    }

    private @org.jspecify.annotations.Nullable Document findLatestArthurAssistant(String arthurId) {
        return mongo.getCollection("chat_messages")
                .find(Filters.and(
                        Filters.eq("thinkProcessId", arthurId),
                        Filters.eq("role", "ASSISTANT")))
                .sort(Sorts.descending("createdAt", "_id"))
                .first();
    }

    // ─────────────────────────────────────────────
    // Foot spinner-lifecycle assertion
    // ─────────────────────────────────────────────

    /**
     * Walks {@code foot.log}, replays every {@code BUSY enter / exit}
     * line through a synthetic counter, and asserts:
     *
     * <ul>
     *   <li>at least one {@code enter} fired (proof the chat triggered busy);</li>
     *   <li>at least one {@code engine_turn_*} pair fired (proof the
     *       async-turn coupling works — not just the synchronous
     *       {@code chat-roundtrip} pair);</li>
     *   <li>no orphaned {@code exit} (the implementation guards this
     *       with {@code n > 0}, but the test still flags suspicious
     *       sequences);</li>
     *   <li>final synthesised depth is 0 (every {@code enter} got
     *       matched by an {@code exit} before the test ended).</li>
     * </ul>
     */
    private void assertSpinnerLifecycle() throws Exception {
        Path footLog = foot.workdir().resolve("foot.log");
        assertThat(Files.exists(footLog))
                .as("foot.log should exist at " + footLog)
                .isTrue();

        List<String> lines = Files.readAllLines(footLog);
        int simulatedDepth = 0;
        int enters = 0;
        int exits = 0;
        int engineTurnEnters = 0;
        int orphanExits = 0;
        StringBuilder trace = new StringBuilder();
        for (String line : lines) {
            Matcher mEnter = BUSY_ENTER.matcher(line);
            Matcher mExit = BUSY_EXIT.matcher(line);
            if (mEnter.find()) {
                String src = mEnter.group(1);
                simulatedDepth++;
                enters++;
                if (src.startsWith("engine_turn_start")) engineTurnEnters++;
                trace.append("  + enter ").append(src)
                        .append(" → depth=").append(simulatedDepth).append('\n');
            } else if (mExit.find()) {
                String src = mExit.group(1);
                if (simulatedDepth == 0) {
                    orphanExits++;
                    trace.append("  ! ORPHAN exit ").append(src).append('\n');
                } else {
                    simulatedDepth--;
                }
                exits++;
                trace.append("  - exit  ").append(src)
                        .append(" → depth=").append(simulatedDepth).append('\n');
            }
        }

        assertThat(enters)
                .as("foot.log must contain at least one BUSY enter:\n" + trace)
                .isGreaterThan(0);
        assertThat(engineTurnEnters)
                .as("foot.log must contain at least one engine_turn_start enter "
                        + "(proves the async-turn coupling works, not just the "
                        + "synchronous /chat round-trip):\n" + trace)
                .isGreaterThan(0);
        assertThat(orphanExits)
                .as("BUSY exits must always have a matching prior enter:\n" + trace)
                .isEqualTo(0);
        assertThat(simulatedDepth)
                .as("final spinner depth must be 0 (every enter matched by an exit):\n" + trace)
                .isEqualTo(0);
    }

    private String dumpAllAssistantMessages(String arthurId, String sessionId) {
        List<Document> allMsgs = findAll("chat_messages",
                Filters.and(
                        Filters.eq("tenantId", TENANT),
                        Filters.eq("sessionId", sessionId),
                        Filters.eq("role", "ASSISTANT")));
        StringBuilder summary = new StringBuilder("Assistant messages in session:");
        for (Document w : allMsgs) {
            String pid = w.getString("thinkProcessId");
            String tag = arthurId.equals(pid) ? "arthur" : "worker[" + pid + "]";
            summary.append("\n  ").append(tag).append(": ");
            String c = w.getString("content");
            if (c != null) {
                summary.append(c.length() > 200 ? c.substring(0, 200) + "…" : c);
            }
        }
        return summary.toString();
    }

    // ─────────────────────────────────────────────
    // Heuristics
    // ─────────────────────────────────────────────

    private static boolean looksLikeRecipe(String content) {
        return HasenbratenRecipeHeuristic.looksLikeRecipe(content);
    }

    private static @org.jspecify.annotations.Nullable String recipeShortcoming(
            @org.jspecify.annotations.Nullable String content) {
        return HasenbratenRecipeHeuristic.recipeShortcoming(content);
    }

    private static boolean isQuestion(String content) {
        if (content == null) return false;
        String trimmed = content.stripTrailing();
        return !trimmed.isEmpty() && trimmed.endsWith("?");
    }
}
