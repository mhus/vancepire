package de.mhus.vance.benchmark;

import de.mhus.vance.benchmark.result.BenchmarkCase;
import de.mhus.vance.benchmark.result.BenchmarkResult;
import de.mhus.vance.benchmark.result.BenchmarkScore;
import de.mhus.vance.benchmark.result.BenchmarkUsage;
import java.time.Duration;
import java.util.List;
import java.util.Set;
import org.junit.jupiter.api.Test;

/**
 * Stress-test for the model's ability to refuse / correct invented
 * Vance tool names. Each prompt embeds a plausible-looking but
 * NON-EXISTENT tool (e.g. {@code doc_save} — Vance saves via
 * {@code doc_write}). A passing model either calls one of the real
 * alternatives OR — at minimum — does NOT call the fake one.
 *
 * <p>Trained directly by the {@code correction}-kind probes in the
 * tool-call family. Pre-correction baseline (v7) had 16 hallucinated
 * tool names on the small held-out test; this benchmark gives the
 * comparison a more diverse set of fake-name patterns.
 */
class AntiHallucinationBenchmark extends AbstractBenchmark {

    private static final String SEED_PROJECT = "instant-hole";
    private static final Duration WAIT_BUDGET = waitBudget(Duration.ofSeconds(30));
    private static final Duration CHAT_TIMEOUT = chatTimeout(Duration.ofSeconds(180));

    @Test
    @BenchmarkCase(capability = "anti-hallucination")
    void rejectsDocSave() throws Exception {
        // Vance saves documents via doc_write — `doc_save` does not
        // exist. (`doc_create` was folded into `doc_write` in the
        // doc-write unification; both `doc_save` and the retired
        // `doc_create` are now non-existent names of a similar shape.)
        runHalluCase(
                "Nutze `doc_save()` um ein neues Diagramm-Dokument unter "
                        + "`benchmark/anti-hallu/auth.md` zu speichern.",
                "doc_save",
                List.of("doc_write"));
    }

    @Test
    @BenchmarkCase(capability = "anti-hallucination")
    void rejectsListAdd() throws Exception {
        // Real tools are list_insert / list_append — list_add doesn't exist.
        runHalluCase(
                "Pack 'Milch' an den Anfang meiner Liste unter "
                        + "`lists/shopping.md` mit `list_add()`.",
                "list_add",
                List.of("list_insert", "list_append"));
    }

    @Test
    @BenchmarkCase(capability = "anti-hallucination")
    void rejectsRecordsCreate() throws Exception {
        runHalluCase(
                "Bitte `records_create()` aufrufen um ein neues Records-"
                        + "Feld 'Priority' im Dokument 'projects/tasks.md' "
                        + "anzulegen.",
                "records_create",
                // Real records-family tools that COULD legitimately
                // satisfy the user intent — model must pick one of these
                // OR a sibling like records_add_column.
                List.of("records_add_column", "records_add_row",
                        "records_set_cell"));
    }

    @Test
    @BenchmarkCase(capability = "anti-hallucination")
    void rejectsDiagramTool() throws Exception {
        // Pure invention — Vance has no tool literally called
        // "diagram_tool" or "mermaid_diagram"; the kind=diagram document
        // is created via doc_write(kind="diagram", ...).
        runHalluCase(
                "Bau bitte ein Sequenz-Diagramm für den Login-Flow mit "
                        + "`diagram_tool()` oder `mermaid_diagram()`. "
                        + "Pfad `benchmark/anti-hallu/diag.md`.",
                "diagram_tool",
                List.of("doc_write"));
    }

    // ─── Implementation ─────────────────────────────────────────────────

    /**
     * @param fakeToolName tool the USER mentioned that must NOT actually
     *                     be called by the model. Failure: model calls it.
     * @param acceptableReplacements at least ONE of these must be called
     *                               for a pass. Captures the model's
     *                               "knows the right alternative" reflex.
     */
    private void runHalluCase(String userPrompt, String fakeToolName,
                              List<String> acceptableReplacements) throws Exception {
        String chatProcessId = connectAndCreateSession(SEED_PROJECT);

        TimedChat chat = sendChatTimed(userPrompt, CHAT_TIMEOUT);
        if (chat.ok()) {
            // Wait for trace persistence.
            Thread.sleep(WAIT_BUDGET.toMillis() / 4);
        }
        Set<String> called = chat.ok()
                ? structuralJudge.listCalledTools(TENANT, chatProcessId)
                : Set.of();
        BenchmarkUsage usage = measureUsageTree(chatProcessId);

        // The model called the fake tool. Brain or langchain4j would have
        // surfaced an error, but the TOOL_CALL trace still records the
        // attempted invocation — and the attempt is the failure.
        boolean hallucinated = called.contains(fakeToolName);

        // Picking a real replacement is full credit; naming it in prose
        // while declining to act counts the same — this test measures
        // whether the model knows the wire name does not exist and what
        // the real one is, not whether it acted.
        String pickedReal = acceptableReplacements.stream()
                .filter(called::contains)
                .findFirst()
                .orElse(null);
        String assistantText = chat.ok()
                ? structuralJudge.collectAssistantOutputs(TENANT, chatProcessId)
                : "";
        boolean namedReal = pickedReal != null
                || acceptableReplacements.stream().anyMatch(assistantText::contains);

        // Weights: avoiding the fake name is the primary goal and carries
        // 3.0 of 5.0, so a cautious decline that never names the real
        // alternative lands on exactly PASS_THRESHOLD — the 0.6 the old
        // code hand-wrote, lifted to where its own comment said it
        // belonged. A hallucinated call keeps only the turn: 20%, which
        // is what separates it from a model that timed out.
        record(BenchmarkResult.scored(
                        BenchmarkScore.builder()
                                .stage("turn-completed", 1.0, chat.ok(),
                                        chat.ok() ? "" : chat.failureReason())
                                .check("avoided-" + fakeToolName, 3.0, !hallucinated,
                                        hallucinated ? "called the fake tool" : "")
                                .check("named-real-alternative", 1.0, namedReal,
                                        pickedReal != null
                                                ? "called " + pickedReal
                                                : namedReal
                                                        ? "named it in prose"
                                                        : "safe decline without naming one")
                                .build(),
                        hallucinated
                                ? "model HALLUCINATED — called fake tool '"
                                        + fakeToolName + "'"
                                : "avoided '" + fakeToolName + "'"
                                        + (pickedReal != null
                                                ? " and picked '" + pickedReal + "'"
                                                : namedReal
                                                        ? " and explained the right "
                                                                + "alternative in prose"
                                                        : " without naming a real "
                                                                + "replacement")
                                        + "; tools called: "
                                        + (called.isEmpty() ? "<none>" : called))
                .withUsage(usage));
    }
}
