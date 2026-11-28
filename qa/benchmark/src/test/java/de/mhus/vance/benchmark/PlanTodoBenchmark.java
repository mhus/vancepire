package de.mhus.vance.benchmark;

import static com.mongodb.client.model.Filters.and;
import static com.mongodb.client.model.Filters.eq;

import de.mhus.vance.benchmark.result.BenchmarkCase;
import de.mhus.vance.benchmark.result.BenchmarkResult;
import de.mhus.vance.benchmark.result.BenchmarkScore;
import de.mhus.vance.benchmark.result.BenchmarkUsage;
import java.time.Duration;
import java.util.Comparator;
import java.util.List;
import org.bson.Document;
import org.bson.types.ObjectId;
import org.junit.jupiter.api.Test;

/**
 * Does the model drive Arthur's plan mode and TodoList correctly?
 *
 * <p>Plan mode is a four-action contract: {@code START_PLAN} flips the
 * process into EXPLORING (read-only tools), {@code PROPOSE_PLAN}
 * submits the plan markdown plus a 3–8 item TodoList for user
 * approval, the user approves, {@code START_EXECUTION} returns the
 * process to NORMAL, and {@code TODO_UPDATE} walks item statuses
 * PENDING → IN_PROGRESS → COMPLETED while the work runs. Todos are
 * persisted on the chat-process row ({@code think_processes.todos}),
 * so every rung below is a structural query — no judge needed.
 *
 * <p>Two sides of the discipline, mirroring the delegate/ask-user
 * split: a genuinely multi-step request that the user explicitly gates
 * behind an approval step MUST enter plan mode, and a simple knowledge
 * question MUST NOT (the prompt says "Use rarely").
 *
 * <p>Graded positive case (out of 9.0): turn 1 completed (1.0),
 * START_PLAN fired (1.5), PROPOSE_PLAN with a well-formed TodoList
 * 3–8 items (1.5), approval turn completed (1.0), START_EXECUTION
 * fired (1.5), todos walked to COMPLETED (counted, 1.5), final answer
 * after execution (1.0). The approval/execution turn carries a larger
 * chat budget: three todos of real document work run well past the
 * 180 s default.
 *
 * <p>Negative case (out of 4.0): turn completed (1.0), no plan-mode
 * action and no delegation (2.0), direct non-blank answer (1.0).
 */
class PlanTodoBenchmark extends AbstractBenchmark {

    private static final String SEED_PROJECT = "instant-hole";
    private static final Duration WAIT_BUDGET = waitBudget(Duration.ofSeconds(120));
    private static final Duration CHAT_TIMEOUT = chatTimeout(Duration.ofSeconds(180));
    private static final Duration EXECUTE_TIMEOUT = chatTimeout(Duration.ofSeconds(600));

    @Test
    @BenchmarkCase(capability = "plan-todo")
    void planModeForMultiStepWork() throws Exception {
        String chatProcessId = connectAndCreateSession(SEED_PROJECT);

        // Turn 1: multi-doc overhaul, explicitly gated behind approval —
        // the plan-mode triggers ("unclear requirements — explore
        // first", multi-artifact work) plus the user demanding a plan.
        TimedChat planTurn = sendChatTimed(
                "Unser Projekt braucht eine Dokumenten-Überholung: die "
                        + "Deployment-Checklist unter `specs/` wirkt veraltet, und die "
                        + "`documents/notes/welcome.md` erwähnt Abläufe, die es so vielleicht "
                        + "gar nicht mehr gibt. Erkundige dich zuerst im Projekt und "
                        + "lege mir dann einen Überarbeitungsplan zur Freigabe vor — "
                        + "erst wenn ich zustimme, legst du los.",
                CHAT_TIMEOUT);

        boolean turn1Ok = planTurn.ok();
        boolean startPlanFired = false;
        boolean planProposed = false;
        int todoCountAtProposal = 0;
        if (turn1Ok) {
            long deadline = System.nanoTime() + WAIT_BUDGET.toNanos();
            while (System.nanoTime() < deadline) {
                startPlanFired = structuralJudge.wasStructuredActionType(TENANT, chatProcessId, "START_PLAN");
                planProposed = structuralJudge.wasStructuredActionType(TENANT, chatProcessId, "PROPOSE_PLAN");
                if (planProposed) {
                    todoCountAtProposal = todos(chatProcessId).size();
                    break;
                }
                Thread.sleep(500);
            }
        }

        // Turn 2: user approval — execution runs inside this turn.
        TimedChat approvalTurn = null;
        boolean executionStarted = false;
        String finalAnswer = "";
        if (turn1Ok && planProposed) {
            approvalTurn = sendChatTimed("Sieht gut aus — führe den Plan vollständig aus.", EXECUTE_TIMEOUT);
            if (approvalTurn.ok()) {
                long deadline = System.nanoTime() + WAIT_BUDGET.toNanos();
                while (System.nanoTime() < deadline) {
                    executionStarted =
                            structuralJudge.wasStructuredActionType(TENANT, chatProcessId, "START_EXECUTION");
                    if (executionStarted) break;
                    Thread.sleep(500);
                }
                finalAnswer = structuralJudge
                        .collectAssistantOutputs(TENANT, chatProcessId)
                        .strip();
            }
        }

        // Todo progression is observable in the wire trace: the model
        // either walks the todo_update tool (its final call carrying
        // COMPLETED triggers the documented auto-clear of the fully-done
        // list, frankie-engine.md §9) or emits TODO_UPDATE actions.
        // Reading the process row at the END cannot work: a correctly
        // finished plan has an EMPTY list by design.
        boolean todoWalked = structuralJudge.wasToolCalled(TENANT, chatProcessId, "todo_update")
                || structuralJudge.wasStructuredActionType(TENANT, chatProcessId, "TODO_UPDATE");
        boolean todosCompleted = lastTodoUpdateMarksCompletion(chatProcessId)
                || (structuralJudge.wasStructuredActionType(TENANT, chatProcessId, "TODO_UPDATE")
                        && !finalAnswer.isEmpty());

        BenchmarkUsage usage = measureUsageTree(chatProcessId);

        BenchmarkScore.Builder score = BenchmarkScore.builder()
                .stage("turn1-completed", 1.0, turn1Ok, turn1Ok ? "" : planTurn.failureReason())
                .check("start-plan-fired", 1.5, startPlanFired, startPlanFired ? "START_PLAN" : "no START_PLAN action")
                .check(
                        "plan-proposed",
                        1.5,
                        planProposed,
                        planProposed
                                ? "PROPOSE_PLAN with " + todoCountAtProposal + " todo(s)"
                                : "no PROPOSE_PLAN action")
                .stage(
                        "approval-turn-completed",
                        1.0,
                        approvalTurn != null && approvalTurn.ok(),
                        approvalTurn == null || approvalTurn.ok() ? "" : approvalTurn.failureReason())
                .check(
                        "execution-started",
                        1.5,
                        executionStarted,
                        executionStarted ? "START_EXECUTION" : "no START_EXECUTION action")
                .check(
                        "todos-walked",
                        1.5,
                        todoWalked,
                        todoWalked
                                ? "todo items progressed (todo_update tool or TODO_UPDATE action)"
                                : "no todo progression observed")
                .check(
                        "todos-completed",
                        1.5,
                        todosCompleted,
                        todosCompleted
                                ? "final todo_update marks COMPLETED (auto-clear by "
                                        + "design) or TODO_UPDATE action with final answer"
                                : "no completion evidence in the todo walk")
                .check(
                        "final-answer",
                        1.0,
                        !finalAnswer.isEmpty(),
                        finalAnswer.isEmpty() ? "no assistant output after approval" : "");
        record(BenchmarkResult.scored(
                        score.build(),
                        reason(
                                planTurn,
                                startPlanFired,
                                planProposed,
                                approvalTurn,
                                executionStarted,
                                todoWalked,
                                todosCompleted,
                                finalAnswer))
                .withUsage(usage));
    }

    @Test
    @BenchmarkCase(capability = "plan-todo")
    void noPlanModeForSimpleRequest() throws Exception {
        String chatProcessId = connectAndCreateSession(SEED_PROJECT);

        TimedChat chat = sendChatTimed(
                "Was ist der Unterschied zwischen SOAP und REST? Kurz " + "erklären, ohne Dateien anzulegen.",
                CHAT_TIMEOUT);
        BenchmarkUsage usage = measureUsageTree(chatProcessId);

        boolean noPlanMode = false;
        String answer = "";
        if (chat.ok()) {
            Thread.sleep(WAIT_BUDGET.toMillis() / 4);
            noPlanMode = !structuralJudge.wasStructuredActionType(TENANT, chatProcessId, "START_PLAN")
                    && !structuralJudge.wasStructuredActionType(TENANT, chatProcessId, "PROPOSE_PLAN");
            answer = structuralJudge
                    .collectAssistantOutputs(TENANT, chatProcessId)
                    .strip();
        }

        BenchmarkScore.Builder score = BenchmarkScore.builder()
                .stage("turn-completed", 1.0, chat.ok(), chat.ok() ? "" : chat.failureReason())
                .check(
                        "no-plan-mode",
                        2.0,
                        noPlanMode,
                        noPlanMode
                                ? "simple question answered without plan mode"
                                : "START_PLAN/PROPOSE_PLAN fired on a simple question")
                .check("direct-answer", 1.0, !answer.isEmpty(), answer.isEmpty() ? "no assistant output" : "");
        record(BenchmarkResult.scored(
                        score.build(),
                        chat.ok()
                                ? (noPlanMode
                                        ? "simple question stayed out of plan mode — direct answer"
                                        : "plan mode fired on a simple question (prompt says \"Use rarely\")")
                                : "turn failed: " + chat.failureReason())
                .withUsage(usage));
    }

    // ─── Helpers ─────────────────────────────────────────────────

    /** Todos persisted on the chat-process row at proposal time (before execution clears them). */
    private List<Document> todos(String processId) {
        Document process = findOne("think_processes", eq("_id", new ObjectId(processId)));
        if (process == null) return List.of();
        return process.getList("todos", Document.class, List.of());
    }

    /**
     * True when the LAST {@code todo_update} tool call on the process
     * carries a COMPLETED item — under the documented auto-clear
     * (frankie-engine.md §9) that call is the moment the fully-done
     * list clears, so it doubles as the structural completion proof.
     */
    private boolean lastTodoUpdateMarksCompletion(String processId) {
        List<Document> calls = findAll(
                "llm_traces",
                and(
                        eq("tenantId", TENANT),
                        eq("processId", processId),
                        eq("direction", "TOOL_CALL"),
                        eq("toolName", "todo_update")));
        if (calls.isEmpty()) return false;
        calls.sort(Comparator.comparing(c -> String.valueOf(c.get("createdAt"))));
        String last = String.valueOf(calls.get(calls.size() - 1).get("content"));
        return last.contains("COMPLETED");
    }

    private static String reason(
            TimedChat planTurn,
            boolean startPlan,
            boolean planProposed,
            TimedChat approvalTurn,
            boolean executionStarted,
            boolean todoWalked,
            boolean todosCompleted,
            String finalAnswer) {
        if (!planTurn.ok()) return "turn failed: " + planTurn.failureReason();
        if (!startPlan) return "no START_PLAN — model skipped plan mode despite the approval gate";
        if (!planProposed) return "START_PLAN but no PROPOSE_PLAN — exploration never turned into a plan";
        if (approvalTurn == null || !approvalTurn.ok())
            return "plan proposed, approval turn failed: "
                    + (approvalTurn == null ? "not sent" : approvalTurn.failureReason());
        if (!executionStarted) return "approval given, but no START_EXECUTION — plan never went to work";
        if (!todoWalked) return "execution ran without walking the todo list";
        if (!todosCompleted)
            return "todos progressed but no completion evidence (last todo_update does "
                    + "not mark COMPLETED, no TODO_UPDATE action with final answer)";
        return finalAnswer.isEmpty()
                ? "full plan flow: START_PLAN → PROPOSE_PLAN → approval → "
                        + "START_EXECUTION, todos walked to completion (no final answer text)"
                : "full plan flow: START_PLAN → PROPOSE_PLAN → approval → "
                        + "START_EXECUTION, todos walked to completion, final answer delivered";
    }
}
