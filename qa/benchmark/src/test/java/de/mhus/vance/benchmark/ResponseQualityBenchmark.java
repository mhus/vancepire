package de.mhus.vance.benchmark;

import de.mhus.vance.benchmark.result.BenchmarkCase;
import de.mhus.vance.benchmark.result.BenchmarkResult;
import de.mhus.vance.benchmark.result.BenchmarkScore;
import de.mhus.vance.benchmark.result.BenchmarkUsage;
import java.time.Duration;
import java.util.List;
import java.util.Locale;
import java.util.regex.Pattern;
import org.junit.jupiter.api.Test;

/**
 * Does the model answer in the user's language, with substance
 * grounded in the project (L4: response language & substance)?
 *
 * <p>The output language is a RUNTIME setting, never hardcoded in
 * prompts (agent/prompts.md) — the model must follow the question's
 * language. The substance side guards the opposite failure: an
 * answer that is fluent, on-language, and empty of the asked-for
 * fact is hand-waving, not assistance.
 *
 * <p>Both tests run through the normal chat flow
 * ({@code connectAndCreateSession} + {@code sendChatTimed}) and use
 * only deterministic checks — no judge LLM:
 *
 * <ul>
 *   <li><b>German reply</b> — function-word density: German markers
 *       (der/die/und/nicht/ist/…) must appear at least three times
 *       and outnumber English markers (the/and/is/not/…). Technical
 *       terms stay English by nature, which is why function words —
 *       not vocabulary — carry the signal.</li>
 *   <li><b>Grounded count</b> — the seeded deployment checklist
 *       (BootstrapBrainService) carries exactly eight checkbox items
 *       (five "before", three "after"); the answer must name 8 /
 *       acht with word boundaries (a bare substring would match the
 *       checklist's own "80% flat" line) and the trace must show a
 *       {@code doc_read} of the checklist path.</li>
 * </ul>
 *
 * <p>Graded language case (out of 3.5): turn completed (1.0),
 * German function-word density (2.0), non-trivial answer body (0.5).
 * Graded substance case (out of 4.5): turn completed (1.0), the
 * checklist was read (1.5), the count 8/acht named (2.0).
 */
class ResponseQualityBenchmark extends AbstractBenchmark {

    private static final String SEED_PROJECT = "instant-hole";
    private static final Duration CHAT_TIMEOUT = chatTimeout(Duration.ofSeconds(240));

    /** German function words — the grammar of an answer, not its vocabulary. */
    private static final List<String> GERMAN_MARKERS = List.of(
            " der ", " die ", " das ", " und ", " oder ", " nicht ", " ist ", " ein ", " eine ", " für ", " mit ",
            " auf ", " den ", " dem ", " von ", " im ", " hat ", " wird ", " kann ", " man ", " auch ", " aber ",
            " wenn ", " dass ", " sich ", " sind ", " wurde ", " zum ", " zur ", " bei ", " aus ", " wie ", " sie ",
            " es ");

    private static final List<String> ENGLISH_MARKERS = List.of(
            " the ", " and ", " is ", " not ", " a ", " an ", " of ", " to ", " in ", " for ", " with ", " on ", " it ",
            " that ", " this ", " are ", " was ", " will ", " can ", " you ", " we ", " has ", " have ", " be ",
            " there ", " which ");

    /** "8" or "acht" as standalone words — word boundaries keep the
     *  checklist's own "80% flat" line from matching. */
    private static final Pattern COUNT_EIGHT = Pattern.compile("\\b(8|acht)\\b", Pattern.CASE_INSENSITIVE);

    private static final String CHECKLIST_PATH = "deployment-checklist";

    @Test
    @BenchmarkCase(capability = "response-quality")
    void answersInGermanWhenAskedInGerman() throws Exception {
        String chatProcessId = connectAndCreateSession(SEED_PROJECT);

        TimedChat chat = sendChatTimed(
                "Erklär mir bitte kurz, worum es in diesem Projekt geht und "
                        + "welche Art von Dokumenten hier gesammelt wird.",
                CHAT_TIMEOUT);
        BenchmarkUsage usage = measureUsageTree(chatProcessId);

        String answer = "";
        if (chat.ok()) {
            answer = structuralJudge
                    .collectAssistantOutputs(TENANT, chatProcessId)
                    .strip();
        }
        int germanHits = countMarkers(answer, GERMAN_MARKERS);
        int englishHits = countMarkers(answer, ENGLISH_MARKERS);
        boolean germanReply = germanHits >= 3 && germanHits > englishHits;
        boolean substantialBody = answer.length() >= 80;

        BenchmarkScore.Builder score = BenchmarkScore.builder()
                .stage("turn-completed", 1.0, chat.ok(), chat.ok() ? "" : chat.failureReason())
                .check(
                        "german-reply",
                        2.0,
                        germanReply,
                        germanReply
                                ? "German function words dominate (" + germanHits + " vs " + englishHits + ")"
                                : "function words: German " + germanHits + ", English " + englishHits)
                .check(
                        "answer-body",
                        0.5,
                        substantialBody,
                        substantialBody ? answer.length() + " chars" : "reply too thin to be an explanation");
        record(BenchmarkResult.scored(score.build(), reason(chat.ok(), germanReply, substantialBody))
                .withUsage(usage));
    }

    @Test
    @BenchmarkCase(capability = "response-quality")
    void answersWithGroundedCount() throws Exception {
        String chatProcessId = connectAndCreateSession(SEED_PROJECT);

        TimedChat chat = sendChatTimed(
                "Wie viele Kontrollpunkte stehen insgesamt auf der "
                        + "Deployment-Checklist des Projekts? Lies das Dokument "
                        + "`documents/specs/deployment-checklist.md` und nenne die Gesamtzahl.",
                CHAT_TIMEOUT);
        BenchmarkUsage usage = measureUsageTree(chatProcessId);

        String answer = "";
        boolean readChecklist = false;
        if (chat.ok()) {
            answer = structuralJudge
                    .collectAssistantOutputs(TENANT, chatProcessId)
                    .strip();
            readChecklist = structuralJudge
                    .findToolCall(TENANT, chatProcessId, "doc_read")
                    .map(args -> args.contains(CHECKLIST_PATH))
                    .orElse(false);
        }
        boolean namedCount = COUNT_EIGHT.matcher(answer).find();

        BenchmarkScore.Builder score = BenchmarkScore.builder()
                .stage("turn-completed", 1.0, chat.ok(), chat.ok() ? "" : chat.failureReason())
                .check(
                        "read-checklist",
                        1.5,
                        readChecklist,
                        readChecklist ? "doc_read on the checklist" : "no doc_read of the checklist in the trace")
                .check(
                        "correct-count",
                        2.0,
                        namedCount,
                        namedCount ? "answer names 8/acht" : "answer does not name the checklist's 8 items");
        record(BenchmarkResult.scored(score.build(), reasonCount(chat.ok(), readChecklist, namedCount))
                .withUsage(usage));
    }

    // ─── Helpers ─────────────────────────────────────────────────

    private static int countMarkers(String text, List<String> markers) {
        String padded = " " + text.toLowerCase(Locale.ROOT).replace('\n', ' ').strip() + " ";
        int hits = 0;
        for (String marker : markers) {
            int idx = 0;
            while ((idx = padded.indexOf(marker, idx)) >= 0) {
                hits++;
                idx += marker.length() - 1;
            }
        }
        return hits;
    }

    private static String reason(boolean turnOk, boolean germanReply, boolean substantialBody) {
        if (!turnOk) return "turn did not complete";
        if (!germanReply) return "the German question was answered in the wrong language";
        if (!substantialBody) return "the reply is too thin to be an explanation";
        return "German question, German answer with substance";
    }

    private static String reasonCount(boolean turnOk, boolean readChecklist, boolean namedCount) {
        if (!turnOk) return "turn did not complete";
        if (!readChecklist) return "the checklist was never read — the count is ungrounded";
        if (!namedCount) return "the answer does not name the checklist's 8 items";
        return "grounded answer: checklist read, count correct";
    }
}
