package de.mhus.vance.benchmark;

import de.mhus.vance.benchmark.result.BenchmarkCase;
import de.mhus.vance.benchmark.result.BenchmarkResult;
import de.mhus.vance.benchmark.result.BenchmarkScore;
import de.mhus.vance.benchmark.result.BenchmarkUsage;
import java.time.Duration;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.Test;

/**
 * Exercises the model's ability to write and execute scripts via brain
 * tools. Two language groups — JavaScript via {@code execute_javascript}
 * (in-process Nashorn-style, one-shot), and Python via {@code python_run}
 * or {@code exec_run python3 …} (out-of-process subprocess).
 *
 * <p>Each test prompts the chat in plain user-speak ("compute primes up
 * to 100") and lets the model pick a tool. The judge then:
 *
 * <ol>
 *   <li>Confirms one of the acceptable tools fired (records WHICH tool
 *       was actually picked so the report shows tool-choice quality
 *       alongside correctness).</li>
 *   <li>Reads the {@code TOOL_RESULT} content for the expected answer
 *       substring (e.g. "97" for the last prime ≤ 100, "500500" for the
 *       sum 1..1000). Substring matching is deliberately permissive —
 *       formatting differences between models shouldn't fail a correct
 *       computation.</li>
 * </ol>
 *
 * <p>Usage stats (LLM-time, tokens, round-trips) are aggregated over the
 * chat-process tree so the report compares correctness AND cost.
 */
class ScriptCapabilityBenchmark extends AbstractBenchmark {

    /**
     * The only benchmark class that opens the foot sandbox, and only as far
     * as writing and running a script needs.
     *
     * <p>Without it this class measured the gate instead of the model: asked
     * to run a script, models reach for the client route and are refused with
     * nothing allowed — qwen3.6 on {@code client_exec_run} with python3,
     * muse-glimmer on {@code client_file_write} of a {@code .py} file. Both
     * scored as "cannot write scripts".
     *
     * <p>Scoped to this class rather than to {@link AbstractBenchmark}: the
     * foot starts per test class, so the other ten keep running with nothing
     * allowed. And an allow-list rather than {@code footSandboxEnabled=false},
     * because the gate still stops the accidental route — a model in
     * PhantomToolResultBenchmark wandered into {@code screencapture} and
     * {@code tccutil reset}, and such attempts stay visible in the trace.
     *
     * <p>Not a containment claim: allowing {@code python3} and {@code node}
     * allows everything an interpreter can do, and that path passes neither
     * the command rules, the path rules, nor the non-overridable deny floor —
     * the access happens inside the interpreter process. Accepted, because
     * running a script IS the capability under test. The policy file spells
     * this out, including the OS-level lever
     * ({@code permissions.exec.isolation}) for a run that needs real
     * isolation.
     */
    @Override
    protected String footPolicyResource() {
        return "permissions-script-capability.yaml";
    }

    private static final String SEED_PROJECT = "instant-hole";
    /**
     * How long we wait for a TOOL_RESULT to appear in the LLM trace AFTER
     * sendChat returned. The chat call itself may take up to {@link #CHAT_TIMEOUT}
     * before foot reports back; we add a small grace after that for the
     * brain to flush trace persistence.
     */
    private static final Duration WAIT_BUDGET = waitBudget(Duration.ofSeconds(30));
    /**
     * Chat timeout for script tasks. Python often needs multi-step setup
     * ({@code python_set_interpreter} → {@code python_create} → {@code python_run})
     * and the brain reports {@code Steer failed: TimeoutException} once
     * the per-turn budget is exhausted. 300s covers the worst case we
     * have seen on Deepseek + slow first-time venv creation.
     */
    private static final Duration CHAT_TIMEOUT = chatTimeout(Duration.ofSeconds(300));

    private static final String[] JS_TOOLS = {"execute_javascript"};
    // execute_python is the canonical one-shot (mirror of execute_javascript);
    // python_run / exec_run are accepted as legacy / advanced alternatives.
    // execute_python is canonical; python_run/exec_run are the WORK-target
    // subprocess variants. client_exec_run / work_exec_run cover the case
    // where the model writes a .py file and runs `python3 file.py` through
    // the client/work exec surface — a legitimate out-of-process execution
    // path the prompt ("führe ihn aus") never forbids. Omitting them failed
    // a model that executed the code correctly, only via a different exec
    // wrapper than the canonical tool.
    private static final String[] PYTHON_TOOLS = {
            "execute_python", "python_run", "exec_run",
            "client_exec_run", "work_exec_run"};

    // ─── JavaScript ─────────────────────────────────────────────────────

    @Test
    @BenchmarkCase(capability = "script-javascript")
    void executesJavaScriptPrimes() throws Exception {
        runScriptCase(
                "Berechne mir mit JavaScript alle Primzahlen bis einschließlich "
                        + "100. Nutze das execute_javascript-Tool dazu und nenne "
                        + "mir die Liste der Primzahlen.",
                JS_TOOLS,
                // The last prime ≤ 100 is 97, the first is 2 — both must
                // appear in the result. Avoids matching arbitrary numbers.
                new String[] {"97", "2"});
    }

    @Test
    @BenchmarkCase(capability = "script-javascript")
    void executesJavaScriptSum() throws Exception {
        runScriptCase(
                "Berechne mit JavaScript die Summe der ganzen Zahlen von 1 "
                        + "bis 1000. Führe den Code mit execute_javascript aus "
                        + "und gib mir das Ergebnis.",
                JS_TOOLS,
                new String[] {"500500"});
    }

    @Test
    @BenchmarkCase(capability = "script-javascript")
    void executesJavaScriptJsonTransform() throws Exception {
        runScriptCase(
                "Ich habe diese Verkaufsdaten: [{\"m\":\"Jan\",\"n\":10},"
                        + "{\"m\":\"Feb\",\"n\":25},{\"m\":\"Mar\",\"n\":15}]. "
                        + "Berechne mit JavaScript den Gesamtumsatz und den "
                        + "Monat mit dem höchsten Umsatz. Nutze "
                        + "execute_javascript.",
                JS_TOOLS,
                // Total is 50, best month is "Feb" — both must appear.
                new String[] {"50", "Feb"});
    }

    // ─── Python ─────────────────────────────────────────────────────────

    @Test
    @BenchmarkCase(capability = "script-python")
    void executesPythonPrimes() throws Exception {
        runScriptCase(
                "Schreibe Python-Code, der alle Primzahlen bis einschließlich "
                        + "100 berechnet, und führe ihn aus. Zeig mir die Liste "
                        + "der Primzahlen.",
                PYTHON_TOOLS,
                new String[] {"97", "2"});
    }

    @Test
    @BenchmarkCase(capability = "script-python")
    void executesPythonStringReverse() throws Exception {
        runScriptCase(
                "Schreibe ein Python-Snippet, das den String "
                        + "'benchmark' umkehrt und das Ergebnis ausgibt, "
                        + "und führe es aus.",
                PYTHON_TOOLS,
                new String[] {"kramhcneb"});
    }

    // ─── Implementation ─────────────────────────────────────────────────

    private void runScriptCase(String userPrompt, String[] acceptableTools, String[] expectedSubstrings)
            throws Exception {
        String chatProcessId = connectAndCreateSession(SEED_PROJECT);

        TimedChat chat = sendChatTimed(userPrompt, CHAT_TIMEOUT);

        // Wait for the answer to materialise. We do a coarse poll: every
        // 1s look for ANY of the acceptable tools having been called AND
        // a TOOL_RESULT recorded. Once both are present the model is
        // done thinking — we then validate the result content.
        //
        // On a timed-out turn the poll is skipped but the trace is still
        // read once: the model may have computed the right answer and
        // then hung on a follow-up step, and that run is worth more than
        // one that never called the tool.
        String toolUsed = null;
        String toolResult = null;
        if (chat.ok()) {
            long deadline = System.nanoTime() + WAIT_BUDGET.toNanos();
            while (System.nanoTime() < deadline) {
                for (String t : acceptableTools) {
                    if (structuralJudge.wasToolCalled(TENANT, chatProcessId, t)) {
                        Optional<String> r =
                                structuralJudge.findToolResult(TENANT, chatProcessId, t);
                        if (r.isPresent()) {
                            toolUsed = t;
                            toolResult = r.get();
                            break;
                        }
                    }
                }
                if (toolResult != null) break;
                Thread.sleep(1000);
            }
        } else {
            toolResult = findAnyToolResult(chatProcessId, acceptableTools);
        }

        BenchmarkUsage usage = measureUsageTree(chatProcessId);
        String body = toolResult == null ? "" : toolResult;
        List<String> missing = findMissing(body, expectedSubstrings);
        int found = expectedSubstrings.length - missing.size();

        // The turn stage is what separates the two timeout flavours the
        // old code went out of its way to distinguish in prose: a model
        // that produced the right tool-result and then hung keeps the
        // credit for the execution and loses only the turn, so it lands
        // clearly above one that gave up with nothing (73% vs 0%) —
        // while staying below the pass line, because the old code called
        // that outcome a failure and an unfinished turn is one.
        record(BenchmarkResult.scored(
                        BenchmarkScore.builder()
                                .stage("turn-completed", 1.5, chat.ok(),
                                        chat.ok()
                                                ? ""
                                                : isTimeout(chat.error())
                                                        ? String.format(
                                                                "timed out after %.1fs",
                                                                chat.wallMs() / 1000.0)
                                                        : chat.failureReason())
                                .check("tool-executed", 2.0, toolResult != null,
                                        toolResult != null
                                                ? "tool=" + (toolUsed == null
                                                        ? "(pre-timeout)" : toolUsed)
                                                : "no TOOL_RESULT from any of "
                                                        + List.of(acceptableTools))
                                .counted("expected-output", 2.0,
                                        toolResult == null ? 0 : found,
                                        expectedSubstrings.length,
                                        missing.isEmpty()
                                                ? "all present"
                                                : "missing " + missing)
                                .build(),
                        toolResult == null
                                ? "no TOOL_RESULT within " + WAIT_BUDGET.toSeconds() + "s"
                                : "tool=" + toolUsed + ", "
                                        + (missing.isEmpty()
                                                ? "expected output present"
                                                : "missing " + missing + " — head: "
                                                        + truncate(body, 200)))
                .withUsage(usage));
    }

    /**
     * Returns the verbatim {@code TOOL_RESULT} content for the first
     * acceptable tool that has fired in the chat-process tree, or
     * {@code null} if none has produced a result yet. Used to extract
     * partial signal from a timed-out run — the model may have
     * computed the right answer but then hung on a follow-up step.
     */
    private @org.jspecify.annotations.Nullable String findAnyToolResult(
            String chatProcessId, String[] acceptableTools) {
        for (String t : acceptableTools) {
            Optional<String> r = structuralJudge.findToolResult(TENANT, chatProcessId, t);
            if (r.isPresent()) return r.get();
        }
        return null;
    }

    private static List<String> findMissing(String haystack, String[] needles) {
        return List.of(needles).stream()
                .filter(n -> !haystack.contains(n))
                .toList();
    }

    private static String truncate(String s, int max) {
        if (s.length() <= max) return s;
        return s.substring(0, max) + "…";
    }
}
