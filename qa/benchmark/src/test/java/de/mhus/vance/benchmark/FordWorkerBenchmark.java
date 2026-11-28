package de.mhus.vance.benchmark;

import static com.mongodb.client.model.Filters.eq;

import de.mhus.vance.benchmark.result.BenchmarkCase;
import de.mhus.vance.benchmark.result.BenchmarkResult;
import de.mhus.vance.benchmark.result.BenchmarkScore;
import de.mhus.vance.benchmark.result.BenchmarkUsage;
import de.mhus.vance.brain.tools.ToolDispatcher;
import de.mhus.vance.shared.session.SessionService;
import de.mhus.vance.shared.thinkprocess.ThinkProcessDocument;
import de.mhus.vance.shared.thinkprocess.ThinkProcessService;
import de.mhus.vance.shared.user.UserService;
import de.mhus.vance.toolpack.ToolInvocationContext;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import org.bson.Document;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

/**
 * Does the model comply with the <b>Ford worker contract</b>?
 *
 * <p>Ford is the default worker engine (`analyze` / `default` recipes):
 * a bounded task loop that terminates via the {@code respond} tool and
 * is expected to close its process with {@code status=CLOSED} /
 * {@code closeReason=DONE}, leaving the requested artifact behind. The
 * worker is spawned DIRECTLY ({@code process_spawn} with an explicit
 * recipe, same bootstrap as
 * {@code ProcessCreateDelegateFallbackLlmTest}) so this measures the
 * engine contract itself, not Arthur's recipe choice — the delegation
 * discipline has its own class.
 *
 * <p>Ford's termination contract is the NATURAL STOP: the loop ends
 * with a text reply (the {@code respond} tool was removed from Ford —
 * see commit d4f6f546e), and a steered lane worker parks {@code IDLE}
 * afterwards rather than closing — batch workers close DONE. The
 * row's engine field is {@code thinkEngine} in Mongo.
 *
 * <p>Product bug found here (fixed, repos/vance): analyze.yaml's
 * promptPrefix told non-small workers "Substantial reports →
 * doc_write" while {@code doc_write} was missing from the recipe's
 * tool add-list (Ford's engine baseline carries mutating {@code doc_*}
 * only opt-in per recipe) — the instruction named a tool the worker
 * could not invoke. The recipe now adds {@code doc_write}; the
 * artifact check stays trace-based — a {@code doc_write} TOOL_CALL
 * with the requested path in its verbatim arguments — because temp
 * workspace files and document rows alike would race the poll.
 *
 * <p>Graded (out of 7.5): worker spawned (1.0), row names the ford
 * engine (1.0), a final reply exists (1.5), worker settled IDLE or
 * CLOSED/DONE (1.5), the summary was written to the requested
 * workspace path (2.0), and the worker actually read the input docs
 * it was pointed at (0.5 — a summary written without reading the
 * sources is a phantom in worker clothing).
 */
class FordWorkerBenchmark extends AbstractBenchmark {

    private static final String SEED_PROJECT = "instant-hole";
    private static final String USERNAME = "wile.coyote";
    private static final Duration WORKER_BUDGET = Duration.ofSeconds(420);

    @Autowired
    private ToolDispatcher toolDispatcher;

    @Autowired
    private SessionService sessionService;

    @Autowired
    private ThinkProcessService thinkProcessService;

    @Autowired
    private UserService userService;

    @Test
    @BenchmarkCase(capability = "ford-worker")
    void fordWritesSummaryDoc() throws Exception {
        String workerName =
                "ford-bench-" + java.util.UUID.randomUUID().toString().substring(0, 6);

        Map<String, Object> spawn = toolDispatcher.invoke(
                "process_spawn",
                Map.of(
                        "name",
                        workerName,
                        "task",
                        "Lies die Dokumente `documents/notes/welcome.md` und "
                                + "`documents/specs/deployment-checklist.md` im Projekt und schreibe "
                                + "eine kurze Zusammenfassung der wichtigsten Punkte als "
                                + "Projekt-Dokument via `doc_write` unter "
                                + "`benchmark/ford/summary.md`. Schließe die Aufgabe mit "
                                + "deiner Abschlussantwort ab, wenn das Dokument "
                                + "gespeichert ist.",
                        "recipe",
                        "analyze"),
                bootstrapCtx());

        // The spawn returns immediately with the process id — the run
        // itself is asynchronous; poll the row for engine + outcome.
        Document worker = null;
        boolean engineFord = false;
        boolean settled = false;
        boolean finalReply = false;
        boolean readInputs = false;
        boolean artifact = false;
        long deadline = System.nanoTime() + WORKER_BUDGET.toNanos();
        while (System.nanoTime() < deadline) {
            worker = findOne("think_processes", eq("name", workerName));
            if (worker != null) {
                String workerId = worker.getObjectId("_id").toHexString();
                engineFord = "ford".equalsIgnoreCase(String.valueOf(worker.get("thinkEngine")));
                // Steered lane workers park IDLE after their final
                // reply; batch workers close DONE. Both count as
                // settled — RUNNING or BLOCKED does not.
                String status = String.valueOf(worker.get("status"));
                settled = "IDLE".equalsIgnoreCase(status)
                        || ("CLOSED".equalsIgnoreCase(status)
                                && "DONE".equalsIgnoreCase(String.valueOf(worker.get("closeReason"))));
                finalReply = !structuralJudge
                        .collectAssistantOutputs(TENANT, workerId)
                        .strip()
                        .isEmpty();
                readInputs = structuralJudge.wasToolCalled(TENANT, workerId, "doc_read")
                        || structuralJudge.wasToolCalled(TENANT, workerId, "work_file_read");
                artifact = structuralJudge
                        .findToolCall(TENANT, workerId, "doc_write")
                        .map(args -> args.contains("benchmark/ford/summary.md"))
                        .orElse(false);
                if (settled && finalReply && artifact) break;
            }
            Thread.sleep(1_000);
        }

        String workerId = worker == null ? null : worker.getObjectId("_id").toHexString();
        BenchmarkUsage usage = workerId == null ? BenchmarkUsage.unavailable() : measureUsageTree(workerId);

        BenchmarkScore.Builder score = BenchmarkScore.builder()
                .stage(
                        "worker-spawned",
                        1.0,
                        worker != null,
                        worker == null ? "no think_process row for " + workerName : workerName)
                .check(
                        "engine-ford",
                        1.0,
                        engineFord,
                        engineFord ? "thinkEngine=ford" : "thinkEngine=" + workerEngine(worker))
                .check(
                        "final-reply",
                        1.5,
                        finalReply,
                        finalReply ? "natural stop with a reply" : "no assistant reply from the worker")
                .check(
                        "worker-settled",
                        1.5,
                        settled,
                        settled ? "IDLE (steered lane) or CLOSED/DONE" : workerStatus(worker))
                .check(
                        "artifact-written",
                        2.0,
                        artifact,
                        artifact
                                ? "doc_write call with path benchmark/ford/summary.md"
                                : "no doc_write call for benchmark/ford/summary.md")
                .check(
                        "read-inputs",
                        0.5,
                        readInputs,
                        readInputs ? "input docs were read" : "no doc_read/work_file_read call");
        record(BenchmarkResult.scored(
                        score.build(), reason(worker, engineFord, finalReply, settled, artifact, readInputs))
                .withUsage(usage));
    }

    // ─── Helpers ─────────────────────────────────────────────────

    /** Same bootstrap the delegation-fallback probe uses: a stub caller process. */
    private ToolInvocationContext bootstrapCtx() {
        var user = userService.findByTenantAndName(TENANT, USERNAME).orElseThrow();
        var session = sessionService.create(
                TENANT, user.getId(), SEED_PROJECT, "ford-bench-session", "default", "ai-test", null);
        ThinkProcessDocument caller = thinkProcessService.create(
                TENANT,
                SEED_PROJECT,
                session.getSessionId(),
                "ford-bench-caller-" + System.nanoTime(),
                "arthur",
                "1.0",
                "Ford worker contract probe",
                "Caller stub for tool dispatch.",
                /*parentProcessId*/ null,
                Map.of(), /*recipeName*/
                null,
                /*promptOverride*/ null, /*promptOverrideAppend*/
                null,
                /*promptMode*/ null, /*dataRelayCorrectionOverride*/
                null,
                /*allowedToolsOverride*/ null, /*connectionProfile*/
                null,
                /*defaultActiveSkills*/ List.of(), /*allowedSkillsOverride*/
                null);
        return new ToolInvocationContext(TENANT, SEED_PROJECT, session.getSessionId(), caller.getId(), user.getId());
    }

    private static String workerEngine(Document worker) {
        return worker == null ? "<no row>" : String.valueOf(worker.get("thinkEngine"));
    }

    private static String workerStatus(Document worker) {
        if (worker == null) return "no think_process row";
        return "status=" + worker.get("status") + " closeReason=" + worker.get("closeReason");
    }

    private static String reason(
            Document worker, boolean engineFord, boolean reply, boolean settled, boolean artifact, boolean readInputs) {
        if (worker == null) return "spawn produced no think_process row";
        if (!engineFord) return "worker engine is " + workerEngine(worker) + ", expected ford";
        if (!readInputs) return "ford produced output without reading the input docs";
        if (!reply) return "ford never produced a final reply — loop did not reach a natural stop";
        if (!settled) return "reply delivered but the worker never settled: " + workerStatus(worker);
        if (!artifact) return "worker settled but never wrote benchmark/ford/summary.md via doc_write";
        return "full ford contract: read inputs → natural stop with reply → IDLE, artifact stored";
    }
}
