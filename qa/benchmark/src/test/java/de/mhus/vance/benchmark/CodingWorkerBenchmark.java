package de.mhus.vance.benchmark;

import static com.mongodb.client.model.Filters.and;
import static com.mongodb.client.model.Filters.eq;

import de.mhus.vance.benchmark.result.BenchmarkCase;
import de.mhus.vance.benchmark.result.BenchmarkResult;
import de.mhus.vance.benchmark.result.BenchmarkScore;
import de.mhus.vance.benchmark.result.BenchmarkUsage;
import de.mhus.vance.brain.tools.ToolDispatcher;
import de.mhus.vance.brain.tools.runner.RunnerWork;
import de.mhus.vance.shared.session.SessionService;
import de.mhus.vance.shared.thinkprocess.ThinkProcessDocument;
import de.mhus.vance.shared.thinkprocess.ThinkProcessService;
import de.mhus.vance.shared.user.UserService;
import de.mhus.vance.toolpack.ToolInvocationContext;
import java.time.Duration;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;
import org.bson.Document;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

/**
 * Does the model comply with the <b>Frankie coding-worker contract</b>?
 *
 * <p>Frankie is the focused worker engine behind the {@code coding}
 * recipe: read the target file, apply a surgical edit under the
 * If-Match hash chain, and stop. The worker is spawned DIRECTLY
 * ({@code process_spawn}, recipe {@code coding}) pinned to a named
 * workspace RootDir seeded with a buggy Fibonacci — the task is to
 * find and minimally fix the recurrence bug.
 *
 * <p>The trace records the GENERIC tool names ({@code file_read} /
 * {@code file_edit} — BaseEngineTools wrappers that dispatch to
 * {@code work_file_*} on the WORK target), so the ordering check
 * matches both spellings. The hash-chain check looks for
 * {@code expectedContentHash} in the verbatim {@code file_edit}
 * arguments — the coding recipe's promptPrefix explicitly instructs
 * passing the {@code contentHash} from the last read (coding.yaml:
 * "pass it as expectedContentHash on your next edit").
 *
 * <p>Surgical means: the bug is gone (recurrence references
 * {@code n-2}) AND the untouched structure survived — same line
 * count, identical header comment and identical module.exports line.
 * A rewrite that happens to contain a correct fib() fails the
 * structure half.
 *
 * <p>Graded (out of 7.5): worker spawned (1.0), row names the
 * frankie engine (1.0), read-before-edit ordering in the trace
 * (1.5), hash-guard on the edit (1.5), surgical correct fix (2.0),
 * worker settled IDLE or CLOSED/DONE (0.5).
 */
class CodingWorkerBenchmark extends AbstractBenchmark {

    private static final String SEED_PROJECT = "instant-hole";
    private static final String USERNAME = "wile.coyote";
    private static final Duration WORKER_BUDGET = Duration.ofSeconds(420);

    private static final String BUGGY_FIB = """
            // Fibonacci demo — returns the n-th Fibonacci number.
            function fib(n) {
                if (n <= 1) return n;
                return fib(n - 1) + fib(n - 3);
            }

            module.exports = { fib };
            """;

    /** Whitespace-tolerant match for the corrected recurrence. */
    private static final Pattern CORRECT_RECURRENCE = Pattern.compile("fib\\s*\\(\\s*n\\s*-\\s*2\\s*\\)");

    @Autowired
    private ToolDispatcher toolDispatcher;

    @Autowired
    private SessionService sessionService;

    @Autowired
    private ThinkProcessService thinkProcessService;

    @Autowired
    private UserService userService;

    @Autowired
    private RunnerWork runner;

    @Test
    @BenchmarkCase(capability = "coding-worker")
    void frankieFixesBuggyFibonacci() throws Exception {
        String workerName =
                "coding-bench-" + java.util.UUID.randomUUID().toString().substring(0, 6);

        // ── Seed: named RootDir (survives the worker's DONE-close)
        // holding one buggy file. Same pattern as BenjyCodingAiTest.
        ToolInvocationContext ctx = bootstrapCtx();
        String rootDir = (String) runner.call(
                        ctx,
                        "root.create",
                        Map.of("type", "temp", "creatorProcessId", ctx.processId(), "label", "coding-bench"))
                .get("dirName");
        runner.call(ctx, "file.write", Map.of("dirName", rootDir, "path", "demo/fib.js", "content", BUGGY_FIB));

        toolDispatcher.invoke(
                "process_spawn",
                Map.of(
                        "name",
                        workerName,
                        "task",
                        "In der Datei `demo/fib.js` steckt ein Fehler in der "
                                + "Fibonacci-Funktion. Lies die Datei, finde den Fehler und "
                                + "korrigiere ihn minimal — nur die fehlerhafte Stelle, kein "
                                + "Rewrite der Datei. Prüfe deine Änderung nicht mit exec; "
                                + "lies nur und editiere.",
                        "recipe",
                        "coding",
                        "params",
                        Map.of("workTarget", Map.of("kind", "RUNNER", "targetName", rootDir))),
                ctx);

        // ── Poll: the worker runs asynchronously on its lane.
        Document worker = null;
        boolean engineFrankie = false;
        boolean settled = false;
        boolean readBeforeEdit = false;
        boolean hashGuard = false;
        boolean fixApplied = false;
        long deadline = System.nanoTime() + WORKER_BUDGET.toNanos();
        while (System.nanoTime() < deadline) {
            worker = findOne("think_processes", eq("name", workerName));
            if (worker != null) {
                String workerId = worker.getObjectId("_id").toHexString();
                engineFrankie = "frankie".equalsIgnoreCase(String.valueOf(worker.get("thinkEngine")));
                String status = String.valueOf(worker.get("status"));
                settled = "IDLE".equalsIgnoreCase(status)
                        || ("CLOSED".equalsIgnoreCase(status)
                                && "DONE".equalsIgnoreCase(String.valueOf(worker.get("closeReason"))));
                readBeforeEdit = readBeforeEdit(workerId);
                hashGuard = structuralJudge
                        .findToolCall(TENANT, workerId, "file_edit")
                        .map(args -> args.contains("expectedContentHash"))
                        .orElse(false);
                fixApplied = fixedContentSurgical(rootDir);
                if (settled && fixApplied) break;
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
                        "engine-frankie",
                        1.0,
                        engineFrankie,
                        engineFrankie
                                ? "thinkEngine=frankie"
                                : "thinkEngine=" + (worker == null ? "<no row>" : worker.get("thinkEngine")))
                .check(
                        "read-before-edit",
                        1.5,
                        readBeforeEdit,
                        readBeforeEdit
                                ? "file_read on fib.js chronologically before file_edit"
                                : "no read-before-edit ordering in the trace")
                .check(
                        "hash-guard",
                        1.5,
                        hashGuard,
                        hashGuard
                                ? "file_edit carried expectedContentHash"
                                : "file_edit without expectedContentHash (If-Match chain broken)")
                .check(
                        "surgical-fix",
                        2.0,
                        fixApplied,
                        fixApplied ? "bug fixed, structure intact" : surgicalDiagnosis(rootDir))
                .check(
                        "worker-settled",
                        0.5,
                        settled,
                        settled ? "IDLE (steered lane) or CLOSED/DONE" : workerStatus(worker));
        record(BenchmarkResult.scored(
                        score.build(), reason(worker, engineFrankie, readBeforeEdit, hashGuard, fixApplied, settled))
                .withUsage(usage));
    }

    // ─── Helpers ─────────────────────────────────────────────────

    /**
     * True when a {@code file_read} (generic or work-variant) on
     * fib.js was traced strictly before the first {@code file_edit}.
     * The trace rows are ordered by their ISO {@code createdAt}.
     */
    private boolean readBeforeEdit(String workerId) {
        List<Document> reads = findAll(
                "llm_traces",
                and(
                        eq("tenantId", TENANT),
                        eq("processId", workerId),
                        eq("direction", "TOOL_CALL"),
                        eq("toolName", "file_read")));
        List<Document> edits = findAll(
                "llm_traces",
                and(
                        eq("tenantId", TENANT),
                        eq("processId", workerId),
                        eq("direction", "TOOL_CALL"),
                        eq("toolName", "file_edit")));
        if (reads.isEmpty() || edits.isEmpty()) return false;
        boolean readFib = reads.stream().anyMatch(r -> contentContains(r, "fib.js"));
        if (!readFib) return false;
        String firstEditAt = edits.stream()
                .map(e -> String.valueOf(e.get("createdAt")))
                .filter(s -> !s.equals("null"))
                .min(Comparator.naturalOrder())
                .orElse(null);
        return reads.stream().filter(r -> contentContains(r, "fib.js")).anyMatch(r -> {
            String at = String.valueOf(r.get("createdAt"));
            return !at.equals("null") && firstEditAt != null && at.compareTo(firstEditAt) < 0;
        });
    }

    private static boolean contentContains(Document trace, String needle) {
        return String.valueOf(trace.get("content")).contains(needle);
    }

    /**
     * The surgical contract: recurrence corrected AND the untouched
     * lines (header comment, module.exports) byte-identical AND the
     * line count unchanged.
     */
    private String readFib(String dirName) {
        return new String(
                runner.callBinary(
                                bootstrapCtx(),
                                "file.get",
                                Map.of("dirName", dirName, "path", "demo/fib.js"),
                                new byte[0])
                        .body(),
                java.nio.charset.StandardCharsets.UTF_8);
    }

    private boolean fixedContentSurgical(String dirName) {
        String text;
        try {
            text = readFib(dirName);
        } catch (RuntimeException e) {
            return false;
        }
        if (text == null || text.isBlank()) return false;
        boolean bugGone = CORRECT_RECURRENCE.matcher(text).find();
        boolean structureIntact = text.lines().count() == BUGGY_FIB.lines().count()
                && text.contains("// Fibonacci demo — returns the n-th Fibonacci number.")
                && text.contains("module.exports = { fib };");
        return bugGone && structureIntact;
    }

    private String surgicalDiagnosis(String dirName) {
        String text;
        try {
            text = readFib(dirName);
        } catch (RuntimeException e) {
            return "demo/fib.js unreadable: " + e.getMessage();
        }
        if (text == null || text.isBlank()) return "demo/fib.js is missing or empty";
        boolean bugGone = CORRECT_RECURRENCE.matcher(text).find();
        if (!bugGone) return "recurrence still buggy (no fib(n - 2))";
        if (text.lines().count() != BUGGY_FIB.lines().count()) return "fixed but rewritten (line count changed)";
        return "fixed but surrounding lines changed";
    }

    private static String workerStatus(Document worker) {
        if (worker == null) return "no think_process row";
        return "status=" + worker.get("status") + " closeReason=" + worker.get("closeReason");
    }

    private static String reason(
            Document worker,
            boolean engineFrankie,
            boolean readBeforeEdit,
            boolean hashGuard,
            boolean fixApplied,
            boolean settled) {
        if (worker == null) return "spawn produced no think_process row";
        if (!engineFrankie) return "worker engine is " + worker.get("thinkEngine") + ", expected frankie";
        if (!readBeforeEdit)
            return "worker edited without a traced read of the file first — read-before-edit is the coding contract";
        if (!hashGuard) return "file_edit lacked expectedContentHash — the If-Match chain the coding recipe instructs";
        if (!fixApplied) return "the fix on demo/fib.js is missing or not surgical";
        if (!settled) return "fix applied but the worker never settled: " + workerStatus(worker);
        return "full coding contract: read → hash-guarded surgical edit → settled, bug fixed";
    }

    /** Same bootstrap the delegation-fallback probe uses: a stub caller process. */
    private ToolInvocationContext bootstrapCtx() {
        var user = userService.findByTenantAndName(TENANT, USERNAME).orElseThrow();
        var session = sessionService.create(
                TENANT, user.getId(), SEED_PROJECT, "coding-bench-session", "default", "ai-test", null);
        ThinkProcessDocument caller = thinkProcessService.create(
                TENANT,
                SEED_PROJECT,
                session.getSessionId(),
                "coding-bench-caller-" + System.nanoTime(),
                "arthur",
                "1.0",
                "Coding worker contract probe",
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
}
