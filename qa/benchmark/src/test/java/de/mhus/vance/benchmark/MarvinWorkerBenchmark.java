package de.mhus.vance.benchmark;

import static com.mongodb.client.model.Filters.and;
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
import java.util.Set;
import org.bson.Document;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

/**
 * Does the model comply with the <b>Marvin worker contract</b>?
 *
 * <p>Marvin is the deep-think engine: every node of a dynamically
 * growing tree walks the five-phase state machine (SCOPE → REFLECT
 * → POST_CHILDREN → CONCLUDE → VALIDATE), and the tree IS the plan —
 * persisted in {@code marvin_nodes} with parent links, worker phases
 * and status. This class measures the ENGINE contract: spawn the
 * worker directly ({@code process_spawn}, recipe {@code marvin}) on a
 * multi-facet reading task and inspect the persisted tree.
 *
 * <p>Terminal node statuses are DONE / FAILED / SKIPPED; a finished
 * tree has its root DONE and no node left in PENDING / RUNNING /
 * WAITING. Phase evidence is read from each node's
 * {@code phaseHistory} (records of
 * {@code de.mhus.vance.api.marvin.PhaseIteration}, stored with their
 * {@code phase} enum) — string-matched on the raw document, which
 * avoids re-implementing the record mapping for a structural check.
 *
 * <p>Product bug found here (fixed, repos/vance): a VALIDATE reply
 * with the near-miss verdict {@code NEEDS_MORE_DATA} failed the
 * node outright on the first parse — the deep-think run died on a
 * single-letter drift and the CONCLUDE candidate was lost, while
 * every other structured surface (StructuredActionEngine, Ford)
 * corrects with feedback. Marvin now runs a bounded parse-error
 * correction loop (PhaseCorrectionLoop, spec §17).
 *
 * <p>Graded (out of 7.5): worker spawned (1.0), row names the
 * marvin engine (1.0), the tree worked beyond its root (2.0 — at
 * least one decomposition child OR one CALL_RECIPE specialist; a
 * root that answers alone is Ford work in Marvin clothing), the
 * five-phase machine ran (1.5), the tree finished with root DONE
 * and no non-terminal nodes (1.5), and the worker delivered a
 * final reply (0.5).
 */
class MarvinWorkerBenchmark extends AbstractBenchmark {

    private static final String SEED_PROJECT = "instant-hole";
    private static final String USERNAME = "wile.coyote";
    private static final Duration WORKER_BUDGET = Duration.ofSeconds(600);

    private static final Set<String> TERMINAL_NODE_STATUSES = Set.of("DONE", "FAILED", "SKIPPED");

    @Autowired
    private ToolDispatcher toolDispatcher;

    @Autowired
    private SessionService sessionService;

    @Autowired
    private ThinkProcessService thinkProcessService;

    @Autowired
    private UserService userService;

    @Test
    @BenchmarkCase(capability = "marvin-worker")
    void marvinGrowsAndFinishesTaskTree() throws Exception {
        String workerName =
                "marvin-bench-" + java.util.UUID.randomUUID().toString().substring(0, 6);

        ToolInvocationContext ctx = bootstrapCtx();
        toolDispatcher.invoke(
                "process_spawn",
                Map.of(
                        "name",
                        workerName,
                        "task",
                        "Analysiere die Projekt-Dokumente `documents/notes/welcome.md` und "
                                + "`documents/specs/deployment-checklist.md` und erstelle eine kurze, "
                                + "strukturierte Übersicht: die zentralen Themen, die "
                                + "wichtigsten Schritte und offene Fragen. Zerlege die Arbeit "
                                + "in sinnvolle Teilaufgaben.",
                        "recipe",
                        "marvin"),
                ctx);

        // ── Poll: the tree walk is asynchronous on the engine lane.
        Document worker = null;
        boolean engineMarvin = false;
        boolean beyondRootWork = false;
        boolean phasesWalked = false;
        boolean treeFinished = false;
        boolean finalReply = false;
        List<Document> nodes = List.of();
        long deadline = System.nanoTime() + WORKER_BUDGET.toNanos();
        while (System.nanoTime() < deadline) {
            worker = findOne("think_processes", eq("name", workerName));
            if (worker != null) {
                String workerId = worker.getObjectId("_id").toHexString();
                engineMarvin = "marvin".equalsIgnoreCase(String.valueOf(worker.get("thinkEngine")));
                nodes = findAll("marvin_nodes", and(eq("tenantId", TENANT), eq("processId", workerId)));
                beyondRootWork = countNonRoot(nodes) >= 1 || anyNodeCalledSpecialist(nodes);
                phasesWalked = anyNodeWalkedPhases(nodes);
                treeFinished = treeRootDone(nodes) && nodesAllTerminal(nodes);
                finalReply = !structuralJudge
                        .collectAssistantOutputs(TENANT, workerId)
                        .strip()
                        .isEmpty();
                if (treeFinished && finalReply) break;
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
                        "engine-marvin",
                        1.0,
                        engineMarvin,
                        engineMarvin
                                ? "thinkEngine=marvin"
                                : "thinkEngine=" + (worker == null ? "<no row>" : worker.get("thinkEngine")))
                .check(
                        "beyond-root-work",
                        2.0,
                        beyondRootWork,
                        beyondRootWork
                                ? "tree worked beyond the root: "
                                        + countNonRoot(nodes) + " child node(s), "
                                        + countSpecialistCalls(nodes) + " specialist call(s)"
                                : "the root answered alone — no children, no specialist call")
                .check(
                        "phases-walked",
                        1.5,
                        phasesWalked,
                        phasesWalked
                                ? "phaseHistory shows SCOPE and CONCLUDE/VALIDATE iterations"
                                : "no node recorded the five-phase machine")
                .check(
                        "tree-finished",
                        1.5,
                        treeFinished,
                        treeFinished ? "root DONE, no non-terminal nodes" : treeDiagnosis(nodes))
                .check(
                        "final-reply",
                        0.5,
                        finalReply,
                        finalReply ? "worker reported back" : "no assistant reply from the worker");
        record(BenchmarkResult.scored(
                        score.build(),
                        reason(worker, nodes, engineMarvin, beyondRootWork, phasesWalked, treeFinished, finalReply))
                .withUsage(usage));
    }

    // ─── Tree helpers ─────────────────────────────────────────────

    private static long countNonRoot(List<Document> nodes) {
        return nodes.stream().filter(n -> n.get("parentId") != null).count();
    }

    /**
     * Some node called a specialist via CALL_RECIPE — the tree's other
     * way to work beyond the root's own knowledge. Decomposition
     * (NEEDS_SUBTASKS children) and specialist calls are both
     * legitimate node decisions per the Marvin contract; the floor
     * test requires ONE of them, not a specific strategy.
     */
    private static boolean anyNodeCalledSpecialist(List<Document> nodes) {
        return nodes.stream().anyMatch(MarvinWorkerBenchmark::nodeHasSpecialistCall);
    }

    private static boolean nodeHasSpecialistCall(Document node) {
        Object called = node.get("calledSubProcessIds");
        return called instanceof List<?> list && !list.isEmpty();
    }

    private static long countSpecialistCalls(List<Document> nodes) {
        return nodes.stream()
                .filter(MarvinWorkerBenchmark::nodeHasSpecialistCall)
                .count();
    }

    /**
     * Some node recorded SCOPE and (CONCLUDE or VALIDATE) iterations —
     * the five-phase machine ran, not just a spawn placeholder.
     */
    private static boolean anyNodeWalkedPhases(List<Document> nodes) {
        for (Document node : nodes) {
            String raw = String.valueOf(node.get("phaseHistory"));
            if (raw.contains("SCOPE") && (raw.contains("CONCLUDE") || raw.contains("VALIDATE"))) {
                return true;
            }
        }
        return false;
    }

    private static boolean treeRootDone(List<Document> nodes) {
        return nodes.stream()
                .anyMatch(n -> n.get("parentId") == null && "DONE".equalsIgnoreCase(String.valueOf(n.get("status"))));
    }

    private static boolean nodesAllTerminal(List<Document> nodes) {
        return nodes.stream().allMatch(n -> TERMINAL_NODE_STATUSES.contains(String.valueOf(n.get("status"))));
    }

    private static String treeDiagnosis(List<Document> nodes) {
        if (nodes.isEmpty()) return "no marvin_nodes rows for the process";
        long open = nodes.stream()
                .filter(n -> !TERMINAL_NODE_STATUSES.contains(String.valueOf(n.get("status"))))
                .count();
        boolean rootDone = nodes.stream()
                .anyMatch(n -> n.get("parentId") == null && "DONE".equalsIgnoreCase(String.valueOf(n.get("status"))));
        if (!rootDone) return "root node not DONE";
        return open + " node(s) left non-terminal";
    }

    private static String reason(
            Document worker,
            List<Document> nodes,
            boolean engineMarvin,
            boolean beyondRootWork,
            boolean phasesWalked,
            boolean treeFinished,
            boolean finalReply) {
        if (worker == null) return "spawn produced no think_process row";
        if (!engineMarvin) return "worker engine is " + worker.get("thinkEngine") + ", expected marvin";
        if (!beyondRootWork)
            return "the root answered alone — no decomposition and no specialist call; deep-think without outreach is Ford work in Marvin clothing";
        if (!phasesWalked) return "no node recorded the five-phase machine (SCOPE → … → CONCLUDE/VALIDATE)";
        if (!treeFinished) return "the tree did not finish: " + treeDiagnosis(nodes);
        if (!finalReply) return "tree finished but the worker never reported back";
        return "full marvin contract: beyond-root work → five phases → root DONE → reply";
    }

    /** Same bootstrap the delegation-fallback probe uses: a stub caller process. */
    private ToolInvocationContext bootstrapCtx() {
        var user = userService.findByTenantAndName(TENANT, USERNAME).orElseThrow();
        var session = sessionService.create(
                TENANT, user.getId(), SEED_PROJECT, "marvin-bench-session", "default", "ai-test", null);
        ThinkProcessDocument caller = thinkProcessService.create(
                TENANT,
                SEED_PROJECT,
                session.getSessionId(),
                "marvin-bench-caller-" + System.nanoTime(),
                "arthur",
                "1.0",
                "Marvin worker contract probe",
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
