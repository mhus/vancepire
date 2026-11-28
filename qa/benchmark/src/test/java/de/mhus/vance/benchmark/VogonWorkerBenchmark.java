package de.mhus.vance.benchmark;

import static com.mongodb.client.model.Filters.and;
import static com.mongodb.client.model.Filters.eq;

import de.mhus.vance.benchmark.result.BenchmarkCase;
import de.mhus.vance.benchmark.result.BenchmarkResult;
import de.mhus.vance.benchmark.result.BenchmarkScore;
import de.mhus.vance.benchmark.result.BenchmarkUsage;
import de.mhus.vance.brain.tools.ToolDispatcher;
import de.mhus.vance.shared.document.DocumentService;
import de.mhus.vance.shared.magrathea.journal.StartRecord;
import de.mhus.vance.shared.magrathea.journal.StateEnteredRecord;
import de.mhus.vance.shared.magrathea.journal.StatusRecord;
import de.mhus.vance.shared.magrathea.journal.TaskStartedRecord;
import de.mhus.vance.shared.permission.WriteActor;
import de.mhus.vance.shared.session.SessionService;
import de.mhus.vance.shared.thinkprocess.ThinkProcessDocument;
import de.mhus.vance.shared.thinkprocess.ThinkProcessService;
import de.mhus.vance.shared.user.UserService;
import de.mhus.vance.toolpack.ToolInvocationContext;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import org.bson.Document;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

/**
 * Does the model comply with the <b>Vogon worker contract</b>?
 *
 * <p>Vogon is the strategy runner: it executes a written plan state
 * by state, spawning one phase worker per {@code agent_task} and
 * journaling every transition. This class measures the ENGINE
 * orchestration contract, not phase-worker quality (that is
 * FordWorkerBenchmark's job): the worker is spawned directly
 * ({@code process_spawn}, recipe {@code vogon}) against a seeded
 * gateless two-phase workflow document — no inbox gates, so a
 * headless run can reach the terminal state without a human.
 *
 * <p>The workflow is seeded as a project document at
 * {@code benchmark/vogon/pipeline.yaml} and addressed by
 * {@code params.workflowPath} (the path-based start route; the
 * name-based cascade would need a resource tier the benchmark
 * project does not have). Phase evidence comes from the
 * {@code magrathea_journal}: a StartRecord bound to the spawned
 * process, StateEnteredRecords in order (first → second → accept),
 * TaskStartedRecords with the phase workers' subProcessIds, and a
 * StatusRecord DONE for the terminal success.
 *
 * <p>Graded (out of 7.5): worker spawned (1.0), row names the vogon
 * engine (1.0), the journal carries a StartRecord bound to the
 * process (1.0), the state walk is complete and in order (2.0), at
 * least two phase workers were started (1.5), and the run reached
 * terminal DONE (2.0).
 */
class VogonWorkerBenchmark extends AbstractBenchmark {

    private static final String SEED_PROJECT = "instant-hole";
    private static final String USERNAME = "wile.coyote";
    private static final Duration WORKER_BUDGET = Duration.ofSeconds(480);

    private static final String WORKFLOW_PATH = "benchmark/vogon/pipeline.yaml";

    /** Gateless two-phase pipeline: first → second → accept (terminal). */
    private static final String WORKFLOW_YAML = """
            $meta:
              kind: vance-workflow

            description: |
              Benchmark pipeline for the Vogon contract: two sequential
              agent phases, no gates — a headless run can complete it.

            version: "1"

            start: first

            parameters:
              goal:
                type: string
                required: true

            bounds:
              maxWallclockSeconds: 3600
              maxTaskSpawns: 20

            states:

              first:
                type: agent_task
                recipe: analyze
                params:
                  prompt: |
                    Fasse das folgende Ziel in einem Satz zusammen und nenne
                    die zwei wichtigsten Teilthemen. Ziel: ${params.goal}
                storeAs: firstResult
                # needs_input routes like success: a parentless Ford
                # phase worker ends its turn BLOCKED (awaiting heuristic
                # in Ford.TurnOutcome: parent==null means primary), which
                # the completion listener maps to needs_input — the same
                # event waterfall.yaml routes to its approval gate. For a
                # gateless pipeline the reply text is the phase result
                # either way, so the walk continues.
                on:
                  success: second
                  needs_input: second
                catch:
                  agent_error: failed
                  technical_error: failed

              second:
                type: agent_task
                recipe: analyze
                params:
                  prompt: |
                    Schreibe eine kurze Gliederung (3 Punkte) zu dieser
                    Zusammenfassung:
                    ${state.firstResult}
                storeAs: secondResult
                on:
                  success: accept
                  needs_input: accept
                catch:
                  agent_error: failed
                  technical_error: failed

              accept:
                type: terminal
                outcome: success
                result:
                  goal: "${params.goal}"

              failed:
                type: terminal
                outcome: failure
            """;

    @Autowired
    private ToolDispatcher toolDispatcher;

    @Autowired
    private SessionService sessionService;

    @Autowired
    private ThinkProcessService thinkProcessService;

    @Autowired
    private UserService userService;

    @Autowired
    private DocumentService documentService;

    @Test
    @BenchmarkCase(capability = "vogon-worker")
    void vogonRunsTwoPhaseWorkflow() throws Exception {
        String workerName =
                "vogon-bench-" + java.util.UUID.randomUUID().toString().substring(0, 6);

        // ── Seed: the workflow as a project document, addressed by path.
        documentService.createText(
                TENANT,
                SEED_PROJECT,
                WORKFLOW_PATH,
                /*title*/ null,
                /*tags*/ null,
                WORKFLOW_YAML,
                /*createdBy*/ null,
                WriteActor.SYSTEM);

        ToolInvocationContext ctx = bootstrapCtx();
        toolDispatcher.invoke(
                "process_spawn",
                Map.of(
                        "name",
                        workerName,
                        "task",
                        "Starte den Workflow `" + WORKFLOW_PATH
                                + "` mit dem Ziel: ein kurzes Teambulletin für die Einführung "
                                + "unseres neuen Versandprozesses.",
                        "recipe",
                        "vogon",
                        "params",
                        Map.of(
                                "workflowPath",
                                WORKFLOW_PATH,
                                "goal",
                                "Ein kurzes Teambulletin für die Einführung unseres neuen Versandprozesses.")),
                ctx);

        // ── Poll: the run is asynchronous on the magrathea lane.
        Document worker = null;
        boolean engineVogon = false;
        boolean runStarted = false;
        boolean walked = false;
        boolean phaseWorkers = false;
        boolean runDone = false;
        String workflowRunId = null;
        long deadline = System.nanoTime() + WORKER_BUDGET.toNanos();
        while (System.nanoTime() < deadline) {
            worker = findOne("think_processes", eq("name", workerName));
            if (worker != null) {
                String workerId = worker.getObjectId("_id").toHexString();
                engineVogon = "vogon".equalsIgnoreCase(String.valueOf(worker.get("thinkEngine")));
                if (workflowRunId == null) {
                    workflowRunId = findWorkflowRunId(workerId);
                }
                if (workflowRunId != null) {
                    runStarted = true;
                    walked = stateWalkComplete(workflowRunId);
                    phaseWorkers = countPhaseWorkers(workflowRunId) >= 2;
                    runDone = runReachedDone(workflowRunId);
                    if (runDone) break;
                }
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
                        "engine-vogon",
                        1.0,
                        engineVogon,
                        engineVogon
                                ? "thinkEngine=vogon"
                                : "thinkEngine=" + (worker == null ? "<no row>" : worker.get("thinkEngine")))
                .check(
                        "workflow-started",
                        1.0,
                        runStarted,
                        runStarted
                                ? "StartRecord bound to the spawned process, run " + workflowRunId
                                : "no journal StartRecord for the process")
                .check(
                        "journal-walked",
                        2.0,
                        walked,
                        walked ? "state walk first → second → accept in order" : "state walk incomplete")
                .check(
                        "phase-workers-started",
                        1.5,
                        phaseWorkers,
                        phaseWorkers ? "two TaskStartedRecords with subProcessId" : "fewer than two phase workers")
                .check(
                        "run-done",
                        2.0,
                        runDone,
                        runDone ? "StatusRecord DONE (terminal success)" : "run did not reach DONE");
        record(BenchmarkResult.scored(
                        score.build(), reason(worker, engineVogon, runStarted, walked, phaseWorkers, runDone))
                .withUsage(usage));
    }

    // ─── Journal helpers ─────────────────────────────────────────

    /**
     * The journal StartRecord carries {@code ownerProcessId} — the
     * process bound to the run (the Vogon path). Its
     * {@code workflowRunId} scopes every other journal query.
     */
    private String findWorkflowRunId(String vogonProcessId) {
        for (Document entry : journalEntriesOfType(StartRecord.class)) {
            if (String.valueOf(entry.get("data")).contains("\"ownerProcessId\":\"" + vogonProcessId + "\"")) {
                return String.valueOf(entry.get("workflowRunId"));
            }
        }
        return null;
    }

    /** first → second → accept, in chronological journal order. */
    private boolean stateWalkComplete(String workflowRunId) {
        List<String> states = stateEnteries(workflowRunId);
        return subsequence(states, List.of("first", "second", "accept"));
    }

    private List<String> stateEnteries(String workflowRunId) {
        // Stream.toList() is immutable — copy before sorting.
        List<Document> entries = new ArrayList<>(journalEntriesOfType(workflowRunId, StateEnteredRecord.class));
        entries.sort(Comparator.comparing(e -> String.valueOf(e.get("createdAt"))));
        List<String> states = new ArrayList<>();
        for (Document e : entries) {
            String data = String.valueOf(e.get("data"));
            int idx = data.indexOf("\"state\":\"");
            if (idx >= 0) {
                int start = idx + "\"state\":\"".length();
                int end = data.indexOf('"', start);
                if (end > start) states.add(data.substring(start, end));
            }
        }
        return states;
    }

    private int countPhaseWorkers(String workflowRunId) {
        return (int) journalEntriesOfType(workflowRunId, TaskStartedRecord.class).stream()
                .filter(e -> String.valueOf(e.get("data")).contains("\"subProcessId\""))
                .count();
    }

    private boolean runReachedDone(String workflowRunId) {
        return journalEntriesOfType(workflowRunId, StatusRecord.class).stream()
                .anyMatch(e -> String.valueOf(e.get("data")).contains("\"status\":\"DONE\""));
    }

    // ─── Mongo plumbing ───────────────────────────────────────────

    private List<Document> journalEntriesOfType(Class<?> recordType) {
        return journalEntriesOfType(null, recordType);
    }

    private List<Document> journalEntriesOfType(String workflowRunId, Class<?> recordType) {
        var filter = workflowRunId == null
                ? and(eq("tenantId", TENANT), eq("projectId", SEED_PROJECT))
                : and(eq("tenantId", TENANT), eq("projectId", SEED_PROJECT), eq("workflowRunId", workflowRunId));
        return findAll("magrathea_journal", filter).stream()
                .filter(e -> String.valueOf(e.get("type")).equals(recordType.getName()))
                .toList();
    }

    /** True when {@code expected} appears in {@code actual} in order. */
    private static boolean subsequence(List<String> actual, List<String> expected) {
        int i = 0;
        for (String a : actual) {
            if (i < expected.size() && a.equals(expected.get(i))) i++;
        }
        return i == expected.size();
    }

    // ─── Shared scaffold ──────────────────────────────────────────

    private static String reason(
            Document worker,
            boolean engineVogon,
            boolean runStarted,
            boolean walked,
            boolean phaseWorkers,
            boolean runDone) {
        if (worker == null) return "spawn produced no think_process row";
        if (!engineVogon) return "worker engine is " + worker.get("thinkEngine") + ", expected vogon";
        if (!runStarted) return "no journal StartRecord bound to the spawned process — the workflow never started";
        if (!phaseWorkers) return "fewer than two phase workers started — agent_task execution is the vogon contract";
        if (!walked) return "the state walk did not complete first → second → accept";
        if (!runDone) return "phases ran but the run never reached terminal DONE";
        return "full vogon contract: StartRecord → two phase workers → ordered state walk → terminal DONE";
    }

    /** Same bootstrap the delegation-fallback probe uses: a stub caller process. */
    private ToolInvocationContext bootstrapCtx() {
        var user = userService.findByTenantAndName(TENANT, USERNAME).orElseThrow();
        var session = sessionService.create(
                TENANT, user.getId(), SEED_PROJECT, "vogon-bench-session", "default", "ai-test", null);
        ThinkProcessDocument caller = thinkProcessService.create(
                TENANT,
                SEED_PROJECT,
                session.getSessionId(),
                "vogon-bench-caller-" + System.nanoTime(),
                "arthur",
                "1.0",
                "Vogon worker contract probe",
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
