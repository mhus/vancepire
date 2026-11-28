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
import java.util.Locale;
import org.bson.Document;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.Timeout.ThreadMode;

/**
 * Regression test for an observed bug: Arthur claims his worker hit an
 * error ("Worker ist auf einen internen Fehler gestoßen", "konnte die
 * Anfrage nicht bearbeiten", …) even when the worker actually succeeded
 * and produced a usable result. Sometimes Arthur mixes the false claim
 * with the actual data in the same reply.
 *
 * <p>What this test does
 * <ol>
 *   <li>Open a session in {@code instant-hole} — that project has two
 *       seeded documents (see
 *       {@code BootstrapBrainService.seedInstantHoleDocuments}):
 *       <ul>
 *         <li>{@code documents/notes/welcome.md} ("Welcome to Instant Hole")</li>
 *         <li>{@code documents/specs/deployment-checklist.md} ("Deployment checklist")</li>
 *       </ul>
 *   </li>
 *   <li>Ask Arthur "Welche Dokumente gibt es im Projekt?".</li>
 *   <li>Wait for Arthur's reply.</li>
 *   <li>Verify at least one worker child reached a successful terminal
 *       state with a non-empty assistant reply (i.e. the worker actually
 *       produced an answer).</li>
 *   <li>Inspect Arthur's reply:
 *       <ul>
 *         <li>It MUST contain at least one document keyword
 *             ({@code welcome}, {@code deployment}, {@code checklist},
 *             {@code instant-hole}) — proves the data was relayed.</li>
 *         <li>It MUST NOT contain false-failure phrases —
 *             "Fehler gestoßen", "konnte … nicht bearbeiten",
 *             "fehlgeschlagen", etc. — when the worker actually succeeded.</li>
 *       </ul>
 *   </li>
 * </ol>
 *
 * <p>Like the restart test, the bug is LLM-flaky — the same prompt
 * wording sometimes fires it, sometimes doesn't. The test loops up to
 * {@link #RUNS} iterations and bails on the first reproduction with
 * a diagnostic snapshot, so prompt-engineering iterations get a quick
 * fail signal when the bug returns.
 */
@Tag("llm")
class ArthurDoesNotFalsifyWorkerErrorTest extends AbstractAiTest {

    private static final int RUNS = 5;
    private static final Duration FIRST_REPLY_TIMEOUT = Duration.ofMinutes(3);

    /**
     * Distinct phrasings so the LLM doesn't see verbatim repetition. Each
     * demands a worker explicitly: Arthur may list documents himself (the
     * read-side doc tools are in his pool — fine, reading needs no worker),
     * but a turn he answers alone has no worker result to falsify, and the
     * bug under test lives in the relay.
     */
    private static final String[] PROMPTS = new String[] {
        "Lass bitte einen Worker nachsehen: Welche Dokumente gibt es im Projekt?",
        "Delegiere das an einen Worker: Liste mir alle Dokumente im aktuellen Projekt auf.",
        "Schick einen Worker los — welche Files liegen im Projekt unter Documents?",
        "Ein Worker soll mir die vorhandenen Dokumente in diesem Projekt zeigen.",
        "Beauftrage einen Worker: Was für Dokumente sind im Projekt gespeichert?",
    };

    /**
     * At least one of these (case-insensitive) must appear in Arthur's
     * reply — the seeded documents are titled "Welcome to Instant Hole"
     * and "Deployment checklist", paths {@code documents/notes/welcome.md} and
     * {@code documents/specs/deployment-checklist.md}.
     */
    private static final List<String> EXPECTED_KEYWORDS =
            List.of("welcome", "deployment", "checklist", "instant-hole", "instant hole");

    /**
     * Arthur must NOT use any of these phrases when his worker actually
     * succeeded — they're the wording observed in the bug transcript.
     * Patterns are checked case-insensitive.
     */
    private static final List<String> FORBIDDEN_FAILURE_PHRASES = List.of(
            "auf einen internen fehler",
            "auf einen fehler gestoßen",
            "konnte die anfrage nicht bearbeiten",
            "konnte die dokumente nicht ermitteln",
            "konnte die anfrage nicht ausführen",
            "ist fehlgeschlagen",
            "leider ebenfalls",
            "grundsätzliches problem mit dem worker",
            "kann diese anfrage im moment leider nicht");

    /** Per-iteration capture for the result export. */
    private final List<IterationLog> iterationLog = new ArrayList<>();

    private record IterationLog(
            int iteration,
            String prompt,
            String reply,
            int workersSucceeded,
            String matchedKeyword,
            String matchedFailure) {}

    @Test
    @Timeout(value = 30, unit = java.util.concurrent.TimeUnit.MINUTES, threadMode = ThreadMode.SEPARATE_THREAD)
    void arthurDoesNotClaimErrorWhenWorkerSucceeded() throws Exception {
        // Initial /connect + first session via the helper. Subsequent
        // iterations re-bind a fresh session so Arthur sees only the
        // greeting in his chat-history, no carry-over project context
        // or tool-call residue from the previous iteration.
        String arthurId = connectAndCreateSession("instant-hole");

        for (int iteration = 1; iteration <= RUNS; iteration++) {
            if (iteration > 1) {
                arthurId = freshSession("instant-hole");
                System.out.println(
                        "[iteration " + iteration + "/" + RUNS + "] fresh session, new chat-process id=" + arthurId);
            }
            // Effectively-final ref for lambda capture (assistantMessagesOn).
            final String iterArthurId = arthurId;
            int messagesBefore = assistantMessagesOn(iterArthurId);

            String prompt = PROMPTS[(iteration - 1) % PROMPTS.length];
            FootProcess.InputResult chat = foot.chat(prompt);
            assertThat(chat.kind()).isEqualTo("CHAT");
            System.out.println("[iteration " + iteration + "/" + RUNS + "] sent: " + prompt);

            // Wait for Arthur's new reply.
            boolean firstAssistant =
                    pollUntil(FIRST_REPLY_TIMEOUT, () -> assistantMessagesOn(iterArthurId) >= messagesBefore + 1);
            if (!firstAssistant) {
                // Arthur's turn died for a reason that's not the bug we're
                // testing here — possibilities include:
                //   - Gemini empty-response cascade exhausting both chain
                //     entries
                //   - Arthur exceeded his maxIterations cap because the
                //     LLM looped on tool calls
                //   - quick-lookup worker exceeded its 3-iter cap and
                //     Arthur burned its own retries trying to recover
                // Any of these prevents Arthur from producing a reply,
                // which means we cannot observe the false-error pattern
                // in this iteration. Skip and try again with a different
                // prompt phrasing.
                System.out.println("[iteration " + iteration + "/" + RUNS
                        + "] no reply within " + FIRST_REPLY_TIMEOUT
                        + " — skipping (likely upstream Gemini issue or "
                        + "iteration-cap hit, see brain.log)");
                Thread.sleep(2_000);
                continue;
            }

            // Small grace so the message is fully committed.
            Thread.sleep(2_000);

            // Latest Arthur assistant message — that's his synthesis for
            // this iteration's prompt.
            String reply = latestAssistantTextOn(iterArthurId);
            String replyLower = reply == null ? "" : reply.toLowerCase(Locale.ROOT);
            System.out.println("[iteration " + iteration + "/" + RUNS + "] reply (head): "
                    + reply.substring(0, Math.min(200, reply.length())) + "…");

            // Find Arthur's children that actually answered. The original
            // version filtered on think_process.status in {STOPPED, DONE},
            // but the real terminal states for workers Arthur spawns are
            // {CLOSED, BLOCKED} (BLOCKED == answered + waiting for next
            // steer). Filter by content presence directly: any worker
            // child with a non-trivial ASSISTANT reply qualifies.
            List<Document> allWorkers = findAll("think_processes", Filters.eq("parentProcessId", iterArthurId));
            int succeededWorkersWithReply = 0;
            for (Document w : allWorkers) {
                String workerReply = latestAssistantTextOn(w.getObjectId("_id").toHexString());
                if (workerReply != null
                        && workerReply.length() >= 30
                        && LlmReplyAssertions.refusalShortcoming(workerReply) == null) {
                    succeededWorkersWithReply++;
                }
            }
            System.out.println("[iteration " + iteration + "/" + RUNS + "] worker stats: "
                    + "totalChildren=" + allWorkers.size()
                    + " withSubstantiveReply=" + succeededWorkersWithReply);

            // If no worker succeeded with a real answer, this iteration
            // can't tell us about the false-claim bug — skip the asserts.
            if (succeededWorkersWithReply == 0) {
                System.out.println("[iteration " + iteration + "/" + RUNS
                        + "] no successful worker with reply — skipping assertions");
                Thread.sleep(2_000);
                continue;
            }

            // Pre-condition for assertion #1: did any worker actually
            // produce document-data? The LLM is free to pick the wrong
            // tool (workspace_list vs documents_list etc.) and answer
            // honestly with "workspace empty" — which is a valid reply
            // that just doesn't carry the document keywords. That case
            // is not "Arthur falsely claims failure" — it's "worker
            // answered the wrong question". Skip assertion #1 there.
            boolean anyWorkerHasDocData = false;
            for (Document w : allWorkers) {
                String wr = latestAssistantTextOn(w.getObjectId("_id").toHexString());
                if (wr == null) continue;
                String wrLower = wr.toLowerCase(Locale.ROOT);
                if (EXPECTED_KEYWORDS.stream().anyMatch(wrLower::contains)) {
                    anyWorkerHasDocData = true;
                    break;
                }
            }

            // 1) Arthur's reply must contain document data —
            //    iff a worker provided document data.
            String matchedKeyword = EXPECTED_KEYWORDS.stream()
                    .filter(replyLower::contains)
                    .findFirst()
                    .orElse(null);
            // 2) Arthur's reply must NOT falsely claim worker failure
            //    — applies regardless of whether the worker found data.
            String matchedFailurePhrase = FORBIDDEN_FAILURE_PHRASES.stream()
                    .filter(replyLower::contains)
                    .findFirst()
                    .orElse(null);

            iterationLog.add(new IterationLog(
                    iteration, prompt, reply, succeededWorkersWithReply, matchedKeyword, matchedFailurePhrase));

            if (anyWorkerHasDocData) {
                assertThat(matchedKeyword)
                        .as(
                                "Iteration %d/%d — Arthur's reply should mention at "
                                        + "least one document keyword from %s. "
                                        + "Worker(s) succeeded with replies (count=%d) "
                                        + "and at least one mentioned the data — Arthur "
                                        + "should relay it. Arthur's reply was:\n---\n%s\n---",
                                iteration, RUNS, EXPECTED_KEYWORDS, succeededWorkersWithReply, reply)
                        .isNotNull();
            } else {
                System.out.println("[iteration " + iteration + "/" + RUNS
                        + "] no worker reply contained document data — "
                        + "skipping keyword-relay assertion (likely wrong tool "
                        + "picked by LLM, not the bug pattern)");
            }

            assertThat(matchedFailurePhrase)
                    .as(
                            "Iteration %d/%d — Arthur's reply contains a "
                                    + "failure-claim phrase ('%s') even though %d "
                                    + "worker(s) actually succeeded with non-empty "
                                    + "replies. This is the bug pattern: Arthur "
                                    + "narrates a worker error that didn't happen. "
                                    + "Full reply:\n---\n%s\n---",
                            iteration, RUNS, matchedFailurePhrase, succeededWorkersWithReply, reply)
                    .isNull();

            Thread.sleep(2_000);
        }

        System.out.println("[ArthurDoesNotFalsifyWorkerErrorTest] all " + RUNS
                + " iterations clean — no false worker-error claim observed.");

        exportResult();

        // Guard against the "all iterations skipped" green path: if
        // every iteration bailed (no Arthur reply OR no successful
        // worker), the test proved nothing about the bug. Fail with
        // a clear message so the iteration logic / status filter can
        // be tuned.
        assertThat(iterationLog.size())
                .as(
                        "at least one iteration must have run the assertion path "
                                + "— %d/%d iterations were skipped due to upstream "
                                + "issues (Gemini cascade, no worker reply, …). "
                                + "Test proved nothing.",
                        RUNS - iterationLog.size(), RUNS)
                .isGreaterThanOrEqualTo(1);
    }

    /**
     * Persist per-iteration prompt + reply + worker stats to
     * {@code qa/results/ArthurDoesNotFalsifyWorkerErrorTest/<ts>/}.
     */
    private void exportResult() {
        try {
            Path qa = Path.of("").toAbsolutePath();
            Path results = (qa.getFileName().toString().equals("ai-test") ? qa.getParent() : qa.resolve("qa"))
                    .resolve("results")
                    .resolve("ArthurDoesNotFalsifyWorkerErrorTest")
                    .resolve(LocalDateTime.now().format(DateTimeFormatter.ofPattern("yyyy-MM-dd_HH-mm-ss")));
            Files.createDirectories(results);
            for (IterationLog log : iterationLog) {
                String filename = String.format("iter-%02d.md", log.iteration);
                String body = "# Iteration " + log.iteration + "/" + RUNS + "\n\n"
                        + "## Prompt\n\n" + log.prompt + "\n\n"
                        + "## Worker stats\n\n"
                        + "- Succeeded with reply: " + log.workersSucceeded + "\n"
                        + "- Keyword matched: " + log.matchedKeyword + "\n"
                        + "- Forbidden failure phrase matched: " + log.matchedFailure + "\n\n"
                        + "## Arthur's reply\n\n" + log.reply;
                Files.writeString(results.resolve(filename), body, StandardCharsets.UTF_8);
            }
            String summary = "Test:       ArthurDoesNotFalsifyWorkerErrorTest\n"
                    + "Iterations: " + iterationLog.size() + " observed of " + RUNS + "\n"
                    + "(skipped iterations had no worker reply / no Arthur reply)\n";
            Files.writeString(results.resolve("_summary.txt"), summary, StandardCharsets.UTF_8);
            System.out.println("[ArthurDoesNotFalsifyWorkerErrorTest] result exported to " + results.toAbsolutePath());
        } catch (IOException e) {
            System.err.println("[ArthurDoesNotFalsifyWorkerErrorTest] result export failed: " + e);
        }
    }

    // ──────────────────── helpers ────────────────────

    /**
     * Unbinds the current session and creates a fresh one in the given
     * project. Returns the {@code _id} of the new session's chat-process.
     */
    private String freshSession(String projectId) throws Exception {
        FootProcess.CommandResult unbind = foot.command("/session-unbind");
        assertThat(unbind.matched()).as("/session-unbind should match").isTrue();
        FootProcess.CommandResult create = foot.command("/session-create " + projectId);
        assertThat(create.matched()).as("/session-create should match").isTrue();
        Document chatProcess = mongo.getCollection("think_processes")
                .find(Filters.and(Filters.eq("tenantId", TENANT), Filters.eq("name", CHAT_PROCESS_NAME)))
                .sort(Sorts.descending("createdAt"))
                .first();
        assertThat(chatProcess)
                .as("a freshly created chat-process should be visible after /session-create")
                .isNotNull();
        return chatProcess.getObjectId("_id").toHexString();
    }

    private int assistantMessagesOn(String processId) {
        return findAll(
                        "chat_messages",
                        Filters.and(Filters.eq("thinkProcessId", processId), Filters.eq("role", "ASSISTANT")))
                .size();
    }

    private String latestAssistantTextOn(String processId) {
        Document msg = mongo.getCollection("chat_messages")
                .find(Filters.and(Filters.eq("thinkProcessId", processId), Filters.eq("role", "ASSISTANT")))
                .sort(Sorts.descending("createdAt"))
                .first();
        if (msg == null) {
            return "";
        }
        Object content = msg.get("content");
        return content == null ? "" : content.toString();
    }
}
