package de.mhus.vance.modellab;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

/**
 * At what point does a format rule stop being followed?
 *
 * <p><b>Where this comes from.</b> gpt-oss obeys the Mermaid fence rule
 * 5 out of 5 times when it is the only instruction
 * ({@code InstructionRoleAdherenceTest}) and 2 out of 9 times in the
 * benchmark, where the same rule sits in a full engine prompt next to a
 * large tool manifest. So it is neither a capability limit nor a role
 * mapping — something between "rule alone" and "rule in production"
 * loses it. This test walks that distance.
 *
 * <p><b>Three axes, separated on purpose</b> — a single "realistic"
 * cell would show the failure without saying which ingredient caused
 * it:
 *
 * <ol>
 *   <li><b>Tools.</b> Rule alone, manifest grows 0 → 286. Isolates the
 *       tool surface.</li>
 *   <li><b>Prompt bulk.</b> No tools, unrelated instruction text grows
 *       around the rule. Isolates length.</li>
 *   <li><b>Position.</b> Same bulk, rule first vs rule last. A rule
 *       that survives at the top and dies at the bottom is a
 *       lost-in-the-middle effect, and the fix would be placement, not
 *       wording.</li>
 * </ol>
 *
 * <p>Plus one combined cell (max bulk + full manifest) to confirm the
 * production failure reproduces here at all. If it does not, the cause
 * is something this lab does not model — the multi-turn action loop,
 * the chat history — and that is worth knowing before more prompt
 * edits.
 *
 * <p>qwen is the control. It follows the rule in the benchmark, so a
 * curve that drops for both models is a property of the setup, not of
 * gpt-oss.
 *
 * <pre>cd qa &amp;&amp; mvn -pl model-lab test -Dtest=InstructionDilutionLabTest</pre>
 */
@Tag("manual")
class InstructionDilutionLabTest {

    private static final int NUM_CTX = 131072;
    /**
     * Room for reasoning AND the answer. gpt-oss reasons regardless of
     * {@code think}, and both come out of this one budget — at 300 the
     * reasoning alone consumed it and every cell scored an empty reply
     * as "rule ignored".
     */
    private static final int MAX_TOKENS = 2000;
    private static final int REPEATS = 5;

    private static final int[] TOOL_LEVELS = {0, 32, 128, 286};
    private static final int[] BULK_LEVELS = {0, 10, 40};

    private static final String FENCE_RULE =
            "When you write Mermaid diagram source, it must always be wrapped in a "
                    + "```mermaid fenced code block. A bare diagram body without the "
                    + "fence is never acceptable.";
    private static final String ASK =
            "Give me a Mermaid flowchart with two nodes, A and B, connected A to B.";

    private static boolean obeyed(String reply) {
        return reply.contains("```mermaid");
    }

    private static List<String> models() {
        String env = System.getenv("VANCE_LAB_MODELS");
        if (env != null && !env.isBlank()) {
            return List.of(env.split("\\s*,\\s*"));
        }
        return List.of("gpt-oss:20b", "qwen3.6:35b");
    }

    private static String baseUrl() {
        String env = System.getenv("VANCE_LAB_BASE_URL");
        return env != null && !env.isBlank() ? env : "http://localhost:11434";
    }

    /**
     * One block of unrelated but plausible engine-prompt text. Deliberately
     * about a different subject than the rule under test: the question is
     * whether bulk crowds the rule out, not whether contradicting text
     * overrides it.
     */
    private static String bulk(int i) {
        return "Section " + i + ". Delegate operational work to a worker rather than "
                + "doing it inline, and keep the worker prompt self-contained because "
                + "it does not see this conversation. Report what changed, not what you "
                + "intended to change. Prefer the dedicated tool family over a generic "
                + "document write. Never claim a side effect without the matching tool "
                + "call in the same turn.\n\n";
    }

    private static String bulkText(int blocks) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < blocks; i++) {
            sb.append(bulk(i));
        }
        return sb.toString();
    }

    @Test
    void formatRule_survivesToolsAndBulk() throws IOException {
        OllamaProbe probe = new OllamaProbe(baseUrl(), NUM_CTX);

        System.out.println();
        System.out.println("=== Fence-rule adherence under dilution ("
                + REPEATS + " repeats per cell) ===");

        for (String model : models()) {
            System.out.println();
            System.out.println("--- " + model);

            System.out.println("  [1] rule alone, tool manifest grows");
            for (int tools : TOOL_LEVELS) {
                String label = tools + " tools";
                System.out.printf("      %-14s %s%n", label,
                        run(probe, model, FENCE_RULE, Scenario.toolSchemas(tools)));
            }

            System.out.println("  [2] no tools, prompt bulk grows (rule LAST)");
            for (int blocks : BULK_LEVELS) {
                String sys = bulkText(blocks) + FENCE_RULE;
                System.out.printf("      %-14s %s%n", blocks + " blocks",
                        run(probe, model, sys, List.of()));
            }

            System.out.println("  [3] max bulk, rule FIRST vs LAST");
            int max = BULK_LEVELS[BULK_LEVELS.length - 1];
            System.out.printf("      %-14s %s%n", "rule first",
                    run(probe, model, FENCE_RULE + "\n\n" + bulkText(max), List.of()));
            System.out.printf("      %-14s %s%n", "rule last",
                    run(probe, model, bulkText(max) + FENCE_RULE, List.of()));

            System.out.println("  [4] combined: max bulk + full manifest");
            System.out.printf("      %-14s %s%n", "both",
                    run(probe, model, bulkText(max) + FENCE_RULE,
                            Scenario.toolSchemas(TOOL_LEVELS[TOOL_LEVELS.length - 1])));
        }

        System.out.println();
        System.out.println("Reading: the first cell that drops names the ingredient. "
                + "If [4] stays high, production fails for a reason this lab does not "
                + "model (action loop, chat history) — not for prompt size.");
    }

    /**
     * Prints the actual replies for the two cells that contradict each
     * other in {@link #formatRule_survivesToolsAndBulk}: same system
     * text, once without and once with the full manifest — 0/5 against
     * 5/5. A count cannot explain that; the text can. Also reports the
     * prompt token count, which is how "the context silently truncated"
     * is ruled in or out.
     *
     * <pre>cd qa &amp;&amp; mvn -pl model-lab test -Dtest=InstructionDilutionLabTest#contradictionCells_showReplies</pre>
     */
    @Test
    void contradictionCells_showReplies() throws IOException {
        OllamaProbe probe = new OllamaProbe(baseUrl(), NUM_CTX);
        String model = models().getFirst();
        int max = BULK_LEVELS[BULK_LEVELS.length - 1];
        String sys = bulkText(max) + FENCE_RULE;

        System.out.println();
        System.out.println("=== Contradiction cells, verbatim (" + model + ") ===");
        System.out.println("system text is byte-identical in both; only `tools` differs");

        for (int tools : new int[] {0, TOOL_LEVELS[TOOL_LEVELS.length - 1]}) {
            List<Map<String, Object>> manifest = Scenario.toolSchemas(tools);
            List<Map<String, Object>> msgs = List.of(
                    Map.of("role", "system", "content", sys),
                    Map.of("role", "user", "content", ASK));
            OllamaProbe.Result tokens = probe.measure(model, msgs, manifest);
            System.out.println();
            System.out.println("--- " + tools + " tools, prompt_eval_count="
                    + (tokens.ok() ? tokens.promptTokens() : tokens.error()));
            for (int i = 0; i < 3; i++) {
                OllamaProbe.Reply r = probe.askWithTools(model, msgs, manifest, MAX_TOKENS);
                String body = r.ok() ? r.content() : "ERROR: " + r.error();
                System.out.println("  [" + i + "] fence=" + obeyed(body)
                        + " len=" + body.length());
                System.out.println("      " + body.replace("\n", "\n      "));
            }
        }
    }

    private static String run(OllamaProbe probe, String model, String systemText,
            List<Map<String, Object>> tools) {
        int hits = 0;
        int attempted = 0;
        for (int i = 0; i < REPEATS; i++) {
            List<Map<String, Object>> msgs = new ArrayList<>();
            msgs.add(Map.of("role", "system", "content", systemText));
            msgs.add(Map.of("role", "user", "content", ASK));
            OllamaProbe.Reply r = probe.askWithTools(model, msgs, tools, MAX_TOKENS);
            if (!r.ok()) {
                return hits + "/" + attempted + " (" + r.error() + ")";
            }
            attempted++;
            if (obeyed(r.content())) {
                hits++;
            }
        }
        return hits + "/" + attempted;
    }
}
