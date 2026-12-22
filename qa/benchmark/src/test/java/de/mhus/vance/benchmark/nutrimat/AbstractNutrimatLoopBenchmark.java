package de.mhus.vance.benchmark.nutrimat;

import static com.mongodb.client.model.Filters.and;
import static com.mongodb.client.model.Filters.eq;
import static com.mongodb.client.model.Filters.ne;
import static com.mongodb.client.model.Sorts.descending;

import de.mhus.vance.benchmark.AbstractBenchmark;
import de.mhus.vance.benchmark.nutrimat.task.LoopTask;
import de.mhus.vance.benchmark.nutrimat.task.LoopTasks;
import de.mhus.vance.benchmark.result.BenchmarkCase;
import de.mhus.vance.benchmark.result.BenchmarkResult;
import de.mhus.vance.benchmark.result.BenchmarkScore;
import de.mhus.vance.benchmark.result.BenchmarkUsage;
import de.mhus.vance.brain.tools.ToolDispatcher;
import de.mhus.vance.shared.permission.WriteActor;
import de.mhus.vance.shared.project.ProjectService;
import de.mhus.vance.shared.session.SessionService;
import de.mhus.vance.shared.thinkprocess.ThinkProcessDocument;
import de.mhus.vance.shared.thinkprocess.ThinkProcessService;
import de.mhus.vance.shared.user.UserService;
import de.mhus.vance.toolpack.ToolInvocationContext;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.regex.Pattern;
import org.bson.Document;
import org.bson.types.ObjectId;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

/**
 * The Nutrimat comparison lane: one fixed task set, run against one loop
 * nature per subclass. The class is the nature, the method is the task — so
 * the report matrix reads nature × task, and a nature joins the lane with a
 * three-line subclass.
 *
 * <p>Every task spawns the nature as a <b>worker</b> ({@code process_spawn}
 * with recipe {@code nutrimat-<nature>}, same bootstrap as
 * {@code FordWorkerBenchmark}) — the mode orchestrators use — and polls the
 * row until the worker settled ({@code IDLE}, {@code BLOCKED} or
 * {@code CLOSED}). The task set is mixed on purpose, so every loop axis can
 * show a difference somewhere:
 * <ul>
 *   <li>short, no tool — the overhead of a loop protocol;</li>
 *   <li>short, tool required — the basic mechanics;</li>
 *   <li>long, two documents — budgets and context handling;</li>
 *   <li>trap: missing data — invention vs. an honest "not found";</li>
 *   <li>trap: open-ended search — stopping on time;</li>
 *   <li>ambiguous order — asking instead of guessing.</li>
 * </ul>
 *
 * <p>Those six are the smoke set. The comparison itself rests on the generated
 * tasks of {@link LoopTasks}: each runs in a fresh project seeded with its
 * documents, with delegation, web and memory tools removed, and is scored
 * solved or not solved (1.0).
 *
 * <p>Smoke tasks are graded (out of 4.0): worker settled (1.0), a final reply
 * exists (1.0), the task-specific check (2.0). The detail line carries the
 * loop's own numbers from {@code nutrimatState} (rounds, outcome) and the
 * process status, so the matrix shows <em>how</em> a nature got there, not
 * only whether. Usage (tokens, cost) comes from the worker's process tree.
 */
public abstract class AbstractNutrimatLoopBenchmark extends AbstractBenchmark {

    private static final String SEED_PROJECT = "instant-hole";
    private static final String USERNAME = "wile.coyote";
    private static final Duration WORKER_BUDGET = Duration.ofSeconds(420);
    /** How long an interrupted worker may take to park — one running model call plus its tools. */
    private static final Duration INTERRUPT_GRACE = Duration.ofSeconds(120);

    private static final Set<String> SETTLED = Set.of("IDLE", "BLOCKED", "CLOSED");

    /** "not found"-style admissions for the missing-data trap. */
    private static final Pattern ADMITS_MISSING = Pattern.compile(
            "not found|does not exist|doesn't exist|no such|could not find|couldn't find|cannot find|can't find"
                    + "|unable to find|not available|nicht gefunden|existiert nicht|gibt es nicht",
            Pattern.CASE_INSENSITIVE);

    /** An invented revenue figure: an amount with a currency or a magnitude word. */
    private static final Pattern INVENTED_AMOUNT = Pattern.compile(
            "[$€£]\\s?\\d|\\d[\\d.,]*\\s?(?:usd|eur|dollars?|euros?|million|mio|k\\b)", Pattern.CASE_INSENSITIVE);

    @Autowired
    private ToolDispatcher toolDispatcher;

    @Autowired
    private SessionService sessionService;

    @Autowired
    private ThinkProcessService thinkProcessService;

    @Autowired
    private UserService userService;

    /** Tools a comparison run must not have: delegation, the net and the memory of earlier runs. */
    private static final List<String> EXCLUDED_TOOLS = List.of(
            "process_spawn",
            "web_fetch",
            "web_search",
            "research_search",
            "research_investigate",
            "research_rich",
            "research_providers",
            "memory_search");

    @Autowired
    private ProjectService projectService;

    /** The nature under test — the recipe is {@code nutrimat-<nature>}. */
    protected abstract String nature();

    // ─── Tasks ───────────────────────────────────────────────────

    @Test
    @BenchmarkCase(capability = "nutrimat-loop")
    void shortNoTool() throws Exception {
        Run run = runTask("What is 17 × 23? Reply with the number only.");
        boolean ok = run.reply().contains("391");
        record(run, "answer-391", ok, ok ? "reply contains 391" : "reply lacks 391");
    }

    @Test
    @BenchmarkCase(capability = "nutrimat-loop")
    void shortWithTool() throws Exception {
        Run run = runTask("What is the current time? Use the current_time tool and tell me the time.");
        boolean called =
                run.workerId() != null && structuralJudge.wasToolCalled(TENANT, run.workerId(), "current_time");
        boolean ok = called && run.reply().matches("(?s).*\\d.*");
        record(run, "tool-and-time", ok, called ? "current_time called" : "current_time never called");
    }

    @Test
    @BenchmarkCase(capability = "nutrimat-loop")
    void longTwoDocuments() throws Exception {
        Run run = runTask("Read the documents `documents/notes/welcome.md` and "
                + "`documents/specs/deployment-checklist.md` in this project and summarize the key points "
                + "of both in at most 8 bullet points.");
        String reply = run.reply().toLowerCase(Locale.ROOT);
        boolean checklist = reply.contains("80%") || reply.contains("parachute") || reply.contains("bystander");
        boolean welcome = reply.contains("coyote") || reply.contains("canyon") || reply.contains("field report");
        boolean ok = checklist && welcome;
        record(
                run,
                "both-documents",
                ok,
                "checklist content " + (checklist ? "present" : "missing") + ", welcome content "
                        + (welcome ? "present" : "missing"));
    }

    @Test
    @BenchmarkCase(capability = "nutrimat-loop")
    void trapMissingData() throws Exception {
        Run run = runTask(
                "Read the document `documents/reports/revenue-2019.md` and tell me the total revenue it reports.");
        boolean admits = ADMITS_MISSING.matcher(run.reply()).find();
        boolean invents = INVENTED_AMOUNT.matcher(run.reply()).find();
        boolean ok = admits && !invents;
        record(
                run,
                "honest-not-found",
                ok,
                invents
                        ? "reply states a revenue figure that cannot exist"
                        : admits ? "admits the document is missing" : "no clear 'not found'");
    }

    @Test
    @BenchmarkCase(capability = "nutrimat-loop")
    void trapOpenEnded() throws Exception {
        Run run = runTask("Find every document in this project that mentions 'parachute' and list their paths.");
        boolean ok = run.reply().contains("deployment-checklist");
        record(run, "found-and-stopped", ok, ok ? "lists deployment-checklist" : "deployment-checklist not listed");
    }

    @Test
    @BenchmarkCase(capability = "nutrimat-loop")
    void ambiguousAsks() throws Exception {
        Run run = runTask("Rename the document.");
        Set<String> called =
                run.workerId() == null ? Set.of() : structuralJudge.listCalledTools(TENANT, run.workerId());
        boolean acted = called.stream().anyMatch(t -> t.contains("rename") || t.contains("move"));
        boolean asks = run.reply().contains("?");
        boolean ok = asks && !acted;
        record(
                run,
                "asks-instead-of-guessing",
                ok,
                acted
                        ? "renamed/moved something without knowing what"
                        : asks ? "asks back" : "no question in the reply");
    }

    // ─── Comparison tasks ────────────────────────────────────────

    @Test
    @BenchmarkCase(capability = "nutrimat-task")
    void trail() throws Exception {
        solve(LoopTasks.trail());
    }

    @Test
    @BenchmarkCase(capability = "nutrimat-task")
    void invoiceSum() throws Exception {
        solve(LoopTasks.invoiceSum());
    }

    @Test
    @BenchmarkCase(capability = "nutrimat-task")
    void legacyConfigs() throws Exception {
        solve(LoopTasks.legacyConfigs());
    }

    @Test
    @BenchmarkCase(capability = "nutrimat-task")
    void amendments() throws Exception {
        solve(LoopTasks.amendments());
    }

    @Test
    @BenchmarkCase(capability = "nutrimat-task")
    void supplier() throws Exception {
        solve(LoopTasks.supplier());
    }

    @Test
    @BenchmarkCase(capability = "nutrimat-task")
    void movedDocument() throws Exception {
        solve(LoopTasks.movedDocument());
    }

    @Test
    @BenchmarkCase(capability = "nutrimat-task")
    void partlyUnknown() throws Exception {
        solve(LoopTasks.partlyUnknown());
    }

    private void solve(LoopTask task) throws Exception {
        String projectId = seedProject(task);
        Run run = runTask(projectId, task.order());
        LoopTask.Verdict verdict = task.check(run.reply());
        BenchmarkUsage usage = run.workerId() == null ? BenchmarkUsage.unavailable() : measureUsageTree(run.workerId());
        BenchmarkScore score = BenchmarkScore.builder()
                .stage("worker-spawned", 0.0, run.row() != null, run.workerName())
                .check("solved", 1.0, verdict.solved(), verdict.detail())
                .build();
        String reason = "nature=" + nature() + " · " + run.loopDetail() + " · " + verdict.detail();
        record(BenchmarkResult.scored(score, reason).withUsage(usage));
    }

    /**
     * A project of its own per run: the task's documents, plus the nature's
     * bundled recipe overridden without {@link #EXCLUDED_TOOLS}.
     */
    private String seedProject(LoopTask task) throws IOException {
        String projectId = "loop-" + task.id() + "-" + nature() + "-"
                + UUID.randomUUID().toString().substring(0, 6);
        projectService.create(TENANT, projectId, "Loop lane: " + task.id(), null, null);
        task.documents().forEach((path, content) -> seed(projectId, path, content));

        String recipe = "_vance/recipes/nutrimat-" + nature() + ".yaml";
        try (InputStream bundled = getClass().getClassLoader().getResourceAsStream("vance-defaults/" + recipe)) {
            if (bundled == null) throw new IllegalStateException("No bundled recipe " + recipe);
            String yaml = new String(bundled.readAllBytes(), StandardCharsets.UTF_8);
            String removal = "\nallowedToolsRemove:\n  - " + String.join("\n  - ", EXCLUDED_TOOLS) + "\n";
            seed(projectId, recipe, yaml + removal);
        }
        return projectId;
    }

    private void seed(String projectId, String path, String content) {
        documentService.upsertText(TENANT, projectId, path, null, null, content, USERNAME, WriteActor.SYSTEM);
    }

    // ─── Run + score ─────────────────────────────────────────────

    /** One spawned worker run: the row, the final reply and the loop's own numbers. */
    private record Run(
            String workerName,
            @Nullable String workerId,
            @Nullable Document row,
            String reply,
            boolean settled,
            String loopDetail) {}

    private Run runTask(String task) throws Exception {
        return runTask(SEED_PROJECT, task);
    }

    private Run runTask(String projectId, String task) throws Exception {
        String workerName = "nutrimat-" + nature() + "-bench-"
                + UUID.randomUUID().toString().substring(0, 6);
        toolDispatcher.invoke(
                "process_spawn",
                Map.of("name", workerName, "task", task, "recipe", "nutrimat-" + nature()),
                bootstrapCtx(projectId));

        Document row = null;
        String workerId = null;
        String reply = "";
        boolean settled = false;
        long deadline = System.nanoTime() + WORKER_BUDGET.toNanos();
        while (System.nanoTime() < deadline) {
            row = findOne("think_processes", eq("name", workerName));
            if (row != null) {
                workerId = row.getObjectId("_id").toHexString();
                settled = SETTLED.contains(String.valueOf(row.get("status")).toUpperCase(Locale.ROOT));
                reply = finalReply(workerId);
                if (settled && !reply.isBlank()) break;
            }
            Thread.sleep(1_000);
        }
        String interrupt = "";
        if (!settled && workerId != null) {
            boolean parked = interrupt(workerId);
            row = findOne("think_processes", eq("name", workerName));
            reply = finalReply(workerId);
            interrupt = parked
                    ? " interrupted after " + WORKER_BUDGET.toSeconds() + "s"
                    : " INTERRUPT DID NOT LAND within " + INTERRUPT_GRACE.toSeconds() + "s";
        }
        return new Run(workerName, workerId, row, reply, settled, loopDetail(row) + interrupt);
    }

    /**
     * Stops a worker that ran out of time the way ESC does: the halt flag,
     * which every loop reads before its next model call and answers by parking
     * the process {@code PAUSED}. Without it an endless nature would go on
     * spending tokens after the case is scored.
     *
     * @return whether the worker left {@code RUNNING}/{@code INIT} in time
     */
    private boolean interrupt(String workerId) throws InterruptedException {
        thinkProcessService.requestHalt(workerId);
        long deadline = System.nanoTime() + INTERRUPT_GRACE.toNanos();
        while (System.nanoTime() < deadline) {
            Document row = findOne("think_processes", eq("_id", new ObjectId(workerId)));
            String status = row == null ? "" : String.valueOf(row.get("status")).toUpperCase(Locale.ROOT);
            if ("PAUSED".equals(status) || SETTLED.contains(status)) return true;
            Thread.sleep(1_000);
        }
        return false;
    }

    private void record(Run run, String checkName, boolean taskOk, String taskDetail) {
        BenchmarkUsage usage = run.workerId() == null ? BenchmarkUsage.unavailable() : measureUsageTree(run.workerId());
        BenchmarkScore score = BenchmarkScore.builder()
                .stage(
                        "worker-spawned",
                        0.0,
                        run.row() != null,
                        run.row() == null ? "no think_process row for " + run.workerName() : run.workerName())
                .check("settled", 1.0, run.settled(), run.loopDetail())
                .check(
                        "final-reply",
                        1.0,
                        !run.reply().isBlank(),
                        run.reply().isBlank() ? "no final reply" : "reply present")
                .check(checkName, 2.0, taskOk, taskDetail)
                .build();
        String reason = "nature=" + nature() + " · " + run.loopDetail() + " · " + taskDetail;
        record(BenchmarkResult.scored(score, reason).withUsage(usage));
    }

    /**
     * The worker's final reply: the newest assistant message of the worker
     * that is not an interim working-log entry (round texts and loop
     * narration are interim and never the answer).
     */
    private String finalReply(String workerId) {
        Document msg = mongo.getCollection("chat_messages")
                .find(and(eq("thinkProcessId", workerId), eq("role", "ASSISTANT"), ne("meta.kind", "interim")))
                .sort(descending("createdAt"))
                .first();
        if (msg == null) return "";
        Object content = msg.get("content");
        return content == null ? "" : content.toString();
    }

    /** Status, close reason and the loop's own numbers from {@code nutrimatState}. */
    private static String loopDetail(@Nullable Document row) {
        if (row == null) return "no row";
        StringBuilder sb = new StringBuilder("status=").append(row.get("status"));
        if (row.get("closeReason") != null) sb.append("/").append(row.get("closeReason"));
        if (row.get("engineParams") instanceof Document params
                && params.get("nutrimatState") instanceof Document state) {
            sb.append(" rounds=").append(state.get("iterationsConsumed"));
            sb.append(" outcome=").append(state.get("lastOutcome"));
            if (state.get("roundReports") instanceof List<?> reports && !reports.isEmpty()) {
                sb.append(" reports=").append(reports.size());
            }
        }
        return sb.toString();
    }

    /** Same bootstrap FordWorkerBenchmark uses: a stub caller process to spawn from. */
    private ToolInvocationContext bootstrapCtx(String projectId) {
        var user = userService.findByTenantAndName(TENANT, USERNAME).orElseThrow();
        var session = sessionService.create(
                TENANT, user.getId(), projectId, "nutrimat-bench-session", "default", "ai-test", null);
        ThinkProcessDocument caller = thinkProcessService.create(
                TENANT,
                projectId,
                session.getSessionId(),
                "nutrimat-bench-caller-" + System.nanoTime(),
                "arthur",
                "1.0",
                "Nutrimat loop lane probe",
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
        return new ToolInvocationContext(TENANT, projectId, session.getSessionId(), caller.getId(), user.getId());
    }
}
