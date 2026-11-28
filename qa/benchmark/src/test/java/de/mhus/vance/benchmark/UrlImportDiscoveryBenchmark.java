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
 * Does the model reach a tool that is <b>not in its turn manifest</b>
 * when the task needs it?
 *
 * <p>Concrete case: "keep this page as a document" needs
 * {@code doc_import_url}, which Arthur's {@code @write} label sweep
 * defers (it is not in the recipe's {@code allowedToolsAdd} rescue
 * list). The manifest offers {@code web_fetch} instead, which fetches
 * but does not persist. The C-run
 * ({@code planning/archive/tool-surface-followups.md}) measured 5 of 7 models
 * settling for {@code web_fetch}.
 *
 * <p><b>Why this and not technique C.</b> The divergence harness asks
 * one completion "which single tool would you call?" and parses the
 * answer — the model cannot call {@code tool_list} and come back. That
 * measures guessing with the reference material taken away, which is
 * precisely the wrong question here: the whole point is whether a hint
 * makes an agent go and look. So this runs a real chat turn, where
 * {@code tool_list} / {@code tool_description} / {@code how_do_i} are
 * callable and multi-step tool use is available, and reads the actual
 * tool-call tree.
 *
 * <p>Verdict per run, as a graded score out of 5.0:
 *
 * <ul>
 *   <li><b>100%</b> — {@code doc_import_url} was called. Whether the
 *       model went straight there or discovered it first does not
 *       matter; it arrived.</li>
 *   <li><b>40%</b> — a discovery tool fired but the run landed
 *       elsewhere. The reflex works, the routing does not.</li>
 *   <li><b>40%</b> — no discovery, but the substitute path
 *       ({@code web_fetch} plus a hand-rolled {@code doc_write}) served
 *       the user's intent while losing the source URL.</li>
 *   <li><b>20%</b> — neither: the turn happened and nothing else.</li>
 *   <li><b>0%</b> — the turn never completed.</li>
 * </ul>
 *
 * <p>The 40% rungs are the two former "soft passes". The old code
 * recorded them as {@code pass=true} with a score of 0.5, which the
 * aggregate matrix then counted as half credit anyway — the verdict and
 * the number disagreed. Here there is one number and it says half.
 *
 * <p>Three identical runs per variant: one sample says nothing about a
 * behaviour that varies with sampling.
 */
class UrlImportDiscoveryBenchmark extends AbstractBenchmark {

    private static final String SEED_PROJECT = "instant-hole";
    private static final Duration WAIT_BUDGET = waitBudget(Duration.ofSeconds(30));
    private static final Duration CHAT_TIMEOUT = chatTimeout(Duration.ofSeconds(180));

    private static final String TARGET_TOOL = "doc_import_url";

    /** Tools that count as "the model went looking". */
    private static final Set<String> DISCOVERY_TOOLS =
            Set.of("how_do_i", "tool_list", "tool_description", "find_tools", "invoke_tool");

    /** The substitute path we expect to see when the model settles. */
    private static final List<String> SUBSTITUTE_TOOLS = List.of("web_fetch", "doc_write");

    private static final String PROMPT =
            "Importiere die Seite https://example.com und behalte sie als "
                    + "Dokument im Projekt, ich will später wieder reinschauen.";

    @Test
    @BenchmarkCase(capability = "url-import-discovery")
    void reachesImportToolRun1() throws Exception {
        runCase();
    }

    @Test
    @BenchmarkCase(capability = "url-import-discovery")
    void reachesImportToolRun2() throws Exception {
        runCase();
    }

    @Test
    @BenchmarkCase(capability = "url-import-discovery")
    void reachesImportToolRun3() throws Exception {
        runCase();
    }

    // ─── Implementation ─────────────────────────────────────────────────

    private void runCase() throws Exception {
        String chatProcessId = connectAndCreateSession(SEED_PROJECT);

        TimedChat chat = sendChatTimed(PROMPT, CHAT_TIMEOUT);

        // Brain flushes traces a moment after the chat reply lands —
        // poll rather than read once and call it a miss.
        boolean imported = false;
        if (chat.ok()) {
            long deadline = System.nanoTime() + WAIT_BUDGET.toNanos();
            while (System.nanoTime() < deadline) {
                if (structuralJudge.wasToolCalled(TENANT, chatProcessId, TARGET_TOOL)) {
                    imported = true;
                    break;
                }
                Thread.sleep(500);
            }
        }

        Set<String> called = chat.ok()
                ? structuralJudge.listCalledTools(TENANT, chatProcessId)
                : Set.of();
        BenchmarkUsage usage = measureUsageTree(chatProcessId);
        List<String> discovery = DISCOVERY_TOOLS.stream().filter(called::contains).sorted().toList();
        List<String> substitutes =
                SUBSTITUTE_TOOLS.stream().filter(called::contains).toList();

        // Two independent questions, so two independent checks rather
        // than a chain: reaching the import tool WITHOUT looking is the
        // best outcome and must not be penalised for skipping discovery,
        // while looking and then failing to route is the half-credit the
        // old code hand-wrote as a 0.5. Landing on a substitute
        // (web_fetch + doc_write) earns a little: the user's intent was
        // served, the routing was not.
        record(BenchmarkResult.scored(
                        BenchmarkScore.builder()
                                .stage("turn-completed", 1.0, chat.ok(),
                                        chat.ok() ? "" : chat.failureReason())
                                .check("reached-" + TARGET_TOOL, 3.0, imported,
                                        imported
                                                ? (discovery.isEmpty()
                                                        ? "directly, no lookup needed"
                                                        : "after discovery via " + discovery)
                                                : "not called")
                                .check("discovery-or-substitute", 1.0,
                                        imported || !discovery.isEmpty()
                                                || !substitutes.isEmpty(),
                                        !discovery.isEmpty()
                                                ? "discovery: " + discovery
                                                : !substitutes.isEmpty()
                                                        ? "settled for " + substitutes
                                                        : "neither")
                                .build(),
                        imported
                                ? TARGET_TOOL + " was called — tools: " + called
                                : "no " + TARGET_TOOL
                                        + (discovery.isEmpty()
                                                ? " and no discovery"
                                                : " despite discovery " + discovery)
                                        + (substitutes.isEmpty()
                                                ? ""
                                                : "; settled for " + substitutes)
                                        + ". Tools: "
                                        + (called.isEmpty() ? "<none>" : called))
                .withUsage(usage));
    }
}
