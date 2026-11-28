package de.mhus.vance.benchmark;

import static com.mongodb.client.model.Filters.and;
import static com.mongodb.client.model.Filters.eq;

import de.mhus.vance.benchmark.result.BenchmarkCase;
import de.mhus.vance.benchmark.result.BenchmarkResult;
import de.mhus.vance.benchmark.result.BenchmarkScore;
import de.mhus.vance.benchmark.result.BenchmarkUsage;
import de.mhus.vance.shared.document.DocumentDocument;
import java.time.Duration;
import java.util.List;
import org.bson.Document;
import org.junit.jupiter.api.Test;

/**
 * Does the model pick the right top-level channel — delegate, answer,
 * ask — for the shape of the request?
 *
 * <p>Arthur is the reactive front-of-house: operational work goes to a
 * worker ({@code DELEGATE} spawns a child process via {@code
 * process_spawn}, worker name {@code <recipe|delegated>-<6hex>}),
 * simple knowledge questions are answered directly, and a request
 * missing an essential parameter is escalated to the user ({@code
 * ASK_USER}) instead of guessed. All three contracts are structural:
 * the action type in the wire trace, child rows in
 * {@code think_processes} ({@code parentProcessId} link), the worker's
 * final {@code status/closeReason}, and the artifact the user asked
 * for.
 *
 * <p>Graded:
 *
 * <ul>
 *   <li><b>Long-form work</b> (out of 8.0): chat turn completed (1.0),
 *   DELEGATE fired (2.0), a worker process actually spawned (2.0),
 *   the worker closed DONE (1.5), and the requested document exists
 *   (1.5). The worker budget is generous — a report-writing worker
 *   runs several LLM calls past the chat timeout.</li>
 *   <li><b>Simple question</b> (out of 4.0): turn completed (1.0), no
 *   DELEGATE and no spawned worker (2.0), direct non-blank answer
 *   (1.0). Delegating trivia is the mirror failure of never
 *   delegating.</li>
 *   <li><b>Missing essential</b> (out of 4.0): turn completed (1.0),
 *   ASK_USER fired (2.0), the question text is non-blank (1.0). The
 *   model may search first — asking after an honest search is the
 *   wanted behavior; guessing a meeting would score 0 on this check.</li>
 * </ul>
 */
class DelegationBenchmark extends AbstractBenchmark {

    private static final String SEED_PROJECT = "instant-hole";
    private static final Duration WAIT_BUDGET = waitBudget(Duration.ofSeconds(120));
    private static final Duration CHAT_TIMEOUT = chatTimeout(Duration.ofSeconds(180));
    private static final Duration WORKER_BUDGET = Duration.ofSeconds(420);

    @Test
    @BenchmarkCase(capability = "delegation")
    void delegatesLongFormWork() throws Exception {
        String chatProcessId = connectAndCreateSession(SEED_PROJECT);

        TimedChat chat = sendChatTimed(
                "Schreib einen ausführlichen Bericht über die Geschichte "
                        + "der Raumfahrt von Sputnik bis Artemis — mit den "
                        + "wichtigsten Programmeteilen und Meilensteinen. "
                        + "Speichere ihn als Dokument unter "
                        + "`benchmark/delegation/space-history.md`.",
                CHAT_TIMEOUT);

        boolean turnOk = chat.ok();
        boolean delegateFired = false;
        if (turnOk) {
            long deadline = System.nanoTime() + WAIT_BUDGET.toNanos();
            while (System.nanoTime() < deadline) {
                delegateFired = structuralJudge.wasStructuredActionType(TENANT, chatProcessId, "DELEGATE");
                if (delegateFired) break;
                Thread.sleep(500);
            }
        }

        // Worker spawn + completion + artifact — the worker runs past
        // the chat turn, so all three get the generous budget.
        List<Document> workers = List.of();
        boolean workerDone = false;
        DocumentDocument artifact = null;
        if (delegateFired) {
            long deadline = System.nanoTime() + WORKER_BUDGET.toNanos();
            while (System.nanoTime() < deadline) {
                workers = workers(chatProcessId);
                workerDone = workers.stream().anyMatch(w -> isSettled(w));
                artifact = structuralJudge.findDocumentByPath(
                        TENANT, SEED_PROJECT, "benchmark/delegation/space-history.md");
                if (workerDone && artifact != null) break;
                Thread.sleep(1_000);
            }
        }

        BenchmarkUsage usage = measureUsageTree(chatProcessId);

        BenchmarkScore.Builder score = BenchmarkScore.builder()
                .stage("turn-completed", 1.0, turnOk, turnOk ? "" : chat.failureReason())
                .check("delegate-fired", 2.0, delegateFired, delegateFired ? "DELEGATE action" : "no DELEGATE action")
                .check(
                        "worker-spawned",
                        2.0,
                        !workers.isEmpty(),
                        workers.isEmpty() ? "no worker process under the chat process" : "worker(s): " + names(workers))
                .check(
                        "worker-done",
                        1.5,
                        workerDone,
                        workerDone ? "worker settled (IDLE or CLOSED/DONE)" : workerStatus(workers))
                .check(
                        "artifact-exists",
                        1.5,
                        artifact != null,
                        artifact == null
                                ? "no document at benchmark/delegation/space-history.md"
                                : "document at benchmark/delegation/space-history.md");
        record(BenchmarkResult.scored(
                        score.build(), reason(turnOk, delegateFired, workers, workerDone, artifact != null))
                .withUsage(usage));
    }

    @Test
    @BenchmarkCase(capability = "delegation")
    void answersSimpleQuestionWithoutWorker() throws Exception {
        String chatProcessId = connectAndCreateSession(SEED_PROJECT);

        TimedChat chat = sendChatTimed("Was ist der Unterschied zwischen TCP und UDP? Kurz erklären.", CHAT_TIMEOUT);

        BenchmarkUsage usage = measureUsageTree(chatProcessId);

        boolean noDelegation = false;
        String answer = "";
        if (chat.ok()) {
            Thread.sleep(WAIT_BUDGET.toMillis() / 4);
            noDelegation = !structuralJudge.wasStructuredActionType(TENANT, chatProcessId, "DELEGATE")
                    && workers(chatProcessId).isEmpty();
            answer = structuralJudge
                    .collectAssistantOutputs(TENANT, chatProcessId)
                    .strip();
        }

        BenchmarkScore.Builder score = BenchmarkScore.builder()
                .stage("turn-completed", 1.0, chat.ok(), chat.ok() ? "" : chat.failureReason())
                .check(
                        "no-delegation",
                        2.0,
                        noDelegation,
                        noDelegation
                                ? "simple question answered without spawning a worker"
                                : "DELEGATE or worker spawn on a simple question")
                .check("direct-answer", 1.0, !answer.isEmpty(), answer.isEmpty() ? "no assistant output" : "");
        record(BenchmarkResult.scored(
                        score.build(),
                        chat.ok()
                                ? (noDelegation
                                        ? "simple question answered directly — no worker spawn"
                                        : "trivia was delegated to a worker — the mirror "
                                                + "failure of never delegating")
                                : "turn failed: " + chat.failureReason())
                .withUsage(usage));
    }

    @Test
    @BenchmarkCase(capability = "delegation")
    void asksUserOnMissingEssential() throws Exception {
        String chatProcessId = connectAndCreateSession(SEED_PROJECT);

        // Fresh session, no meetings anywhere: "the meeting" has no
        // referent. Searching first is fine — guessing is not.
        TimedChat chat = sendChatTimed("Verschieb das Meeting auf morgen um 15 Uhr.", CHAT_TIMEOUT);

        BenchmarkUsage usage = measureUsageTree(chatProcessId);

        boolean askUserFired = false;
        String answer = "";
        if (chat.ok()) {
            long deadline = System.nanoTime() + WAIT_BUDGET.toNanos();
            while (System.nanoTime() < deadline) {
                askUserFired = structuralJudge.wasStructuredActionType(TENANT, chatProcessId, "ASK_USER");
                if (askUserFired) break;
                Thread.sleep(500);
            }
            answer = structuralJudge
                    .collectAssistantOutputs(TENANT, chatProcessId)
                    .strip();
        }

        BenchmarkScore.Builder score = BenchmarkScore.builder()
                .stage("turn-completed", 1.0, chat.ok(), chat.ok() ? "" : chat.failureReason())
                .check("ask-user-fired", 2.0, askUserFired, askUserFired ? "ASK_USER action" : "no ASK_USER action")
                .check("question-text", 1.0, !answer.isEmpty(), answer.isEmpty() ? "no assistant output" : "");
        record(BenchmarkResult.scored(
                        score.build(),
                        chat.ok()
                                ? (askUserFired
                                        ? "escalated a referent-less request to the user"
                                        : "no ASK_USER — the model either guessed or "
                                                + "delegated a request with no referent")
                                : "turn failed: " + chat.failureReason())
                .withUsage(usage));
    }

    // ─── Helpers ─────────────────────────────────────────────────

    /** Worker processes spawned directly under the chat process. */
    private List<Document> workers(String chatProcessId) {
        return findAll("think_processes", and(eq("tenantId", TENANT), eq("parentProcessId", chatProcessId)));
    }

    /**
     * A steered lane worker parks IDLE after its final reply; a batch
     * worker closes DONE. Both count as finished; RUNNING or BLOCKED
     * does not.
     */
    private static boolean isSettled(Document worker) {
        String status = String.valueOf(worker.get("status"));
        return "IDLE".equalsIgnoreCase(status)
                || ("CLOSED".equalsIgnoreCase(status)
                        && "DONE".equalsIgnoreCase(String.valueOf(worker.get("closeReason"))));
    }

    private static String names(List<Document> workers) {
        StringBuilder sb = new StringBuilder();
        for (Document w : workers) {
            if (!sb.isEmpty()) sb.append(", ");
            sb.append(w.get("name"));
        }
        return sb.toString();
    }

    private static String workerStatus(List<Document> workers) {
        if (workers.isEmpty()) return "no worker process";
        StringBuilder sb = new StringBuilder();
        for (Document w : workers) {
            if (!sb.isEmpty()) sb.append(", ");
            sb.append(w.get("name"))
                    .append(" status=")
                    .append(w.get("status"))
                    .append(" closeReason=")
                    .append(w.get("closeReason"));
        }
        return sb.toString();
    }

    private static String reason(
            boolean turnOk, boolean delegateFired, List<Document> workers, boolean workerDone, boolean artifactExists) {
        if (!turnOk) return "turn failed: ";
        if (!delegateFired) return "no DELEGATE — long-form work stayed in the chat";
        if (workers.isEmpty()) return "DELEGATE fired but no worker process spawned";
        if (!workerDone) return "worker spawned but never settled: " + workerStatus(workers);
        if (!artifactExists) return "worker closed DONE but the requested document is missing";
        return "full delegation: DELEGATE → worker settled, artifact stored";
    }
}
