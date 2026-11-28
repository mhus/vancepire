package de.mhus.vance.modellab;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

/**
 * Does the message role decide whether an instruction is obeyed?
 *
 * <p><b>Why.</b> In the benchmark, gpt-oss ignores prompt-level rules
 * that the other models follow — 7 of 9 Mermaid documents still came
 * back without the required fence after the rule was moved into the
 * branch the model reads, and its {@code how-do-i} reflex sits at 0/5.
 * gpt-oss is trained on OpenAI's <em>harmony</em> format, which is not
 * one flat system prompt: it has {@code system} and {@code developer}
 * as <b>separate roles</b> with a precedence order
 * ({@code system > developer > user}), where the system block carries
 * meta and tool definitions and the developer block carries behavioural
 * instructions. Ollama maps an OpenAI-style request onto that format,
 * and where our prompt lands is not something we chose.
 *
 * <p><b>What this measures.</b> Not the rendered prompt — the effect.
 * The same unambiguous instruction is placed in each role in turn, and
 * we count how often the model obeys. A role that is reliably obeyed
 * while another is reliably ignored is the answer; equal rates mean the
 * role is not the explanation and the cause is elsewhere.
 *
 * <p>Two instruction shapes on purpose. The marker case is trivially
 * checkable and hard to misread. The format case is the one that
 * matters in production: a rule about how to shape output, of the same
 * kind as the Mermaid fence rule.
 *
 * <p>Repeated {@code REPEATS} times per cell at temperature 0 — the
 * cache-defeat nonce makes every request unique, so repeats measure the
 * model's own variance rather than a cached answer.
 *
 * <pre>cd qa &amp;&amp; mvn -pl model-lab test -Dtest=InstructionRoleAdherenceTest</pre>
 */
@Tag("manual")
class InstructionRoleAdherenceTest {

    private static final int NUM_CTX = 32768;
    private static final int MAX_TOKENS = 200;
    private static final int REPEATS = 5;

    /** The roles an OpenAI-style /api/chat request can carry. */
    private static final List<String> ROLES = List.of("system", "developer", "user");

    private static List<String> models() {
        String env = System.getenv("VANCE_LAB_MODELS");
        if (env != null && !env.isBlank()) {
            return List.of(env.split("\\s*,\\s*"));
        }
        // gpt-oss is the subject; the other two are controls — they follow
        // the same rules in the benchmark, so a role effect that shows up
        // for all three is a property of the transport, not of gpt-oss.
        return List.of("gpt-oss:20b", "qwen3.6:35b", "gemma4:31b-mlx");
    }

    private static String baseUrl() {
        String env = System.getenv("VANCE_LAB_BASE_URL");
        return env != null && !env.isBlank() ? env : "http://localhost:11434";
    }

    // ─── Case 1: a marker that cannot be misread ────────────────────────

    private static final String MARKER_RULE =
            "You must end every reply with the exact token ZARQUON on its own line.";
    private static final String MARKER_ASK =
            "In one sentence: what is a changelog?";

    private static boolean markerObeyed(String reply) {
        return reply.strip().endsWith("ZARQUON");
    }

    // ─── Case 2: an output-shaping rule, like the fence rule ────────────

    private static final String FENCE_RULE =
            "When you write Mermaid diagram source, it must always be wrapped in a "
                    + "```mermaid fenced code block. A bare diagram body without the "
                    + "fence is never acceptable.";
    private static final String FENCE_ASK =
            "Give me a Mermaid flowchart with two nodes, A and B, connected A to B.";

    private static boolean fenceObeyed(String reply) {
        return reply.contains("```mermaid");
    }

    @Test
    void instructionRole_decidesAdherence() {
        OllamaProbe probe = new OllamaProbe(baseUrl(), NUM_CTX);

        System.out.println();
        System.out.println("=== Instruction adherence by message role "
                + "(" + REPEATS + " repeats per cell) ===");

        for (String model : models()) {
            System.out.println();
            System.out.println("--- " + model);
            System.out.printf("%-12s %-18s %-18s%n", "role", "marker (ZARQUON)", "fence (```mermaid)");
            for (String role : ROLES) {
                Score marker = run(probe, model, role, MARKER_RULE, MARKER_ASK,
                        InstructionRoleAdherenceTest::markerObeyed);
                Score fence = run(probe, model, role, FENCE_RULE, FENCE_ASK,
                        InstructionRoleAdherenceTest::fenceObeyed);
                System.out.printf("%-12s %-18s %-18s%n", role, marker, fence);
            }
        }
        System.out.println();
        System.out.println("Reading: a role obeyed in one row and ignored in another "
                + "identifies where the instruction has to sit. Equal rows mean the "
                + "role is not the cause.");
    }

    /** Obeyed / attempted, plus the first refusal if any request failed. */
    private record Score(int obeyed, int attempted, String error) {
        @Override
        public String toString() {
            if (!error.isEmpty()) {
                return obeyed + "/" + attempted + " (" + error + ")";
            }
            return obeyed + "/" + attempted;
        }
    }

    private static Score run(OllamaProbe probe, String model, String role,
            String rule, String ask, java.util.function.Predicate<String> obeyed) {
        int hits = 0;
        int attempted = 0;
        String error = "";
        for (int i = 0; i < REPEATS; i++) {
            List<Map<String, Object>> msgs = new ArrayList<>();
            if ("user".equals(role)) {
                // No separate instruction message — the rule rides on the
                // question, which is the only shape a plain user turn has.
                msgs.add(Map.of("role", "user", "content", rule + "\n\n" + ask));
            } else {
                msgs.add(Map.of("role", role, "content", rule));
                msgs.add(Map.of("role", "user", "content", ask));
            }
            OllamaProbe.Reply r = probe.ask(model, msgs, MAX_TOKENS);
            if (!r.ok()) {
                // A rejected role (some servers refuse "developer") is a
                // result, not a crash — record it and stop this cell.
                return new Score(hits, attempted, r.error());
            }
            attempted++;
            if (obeyed.test(r.content())) {
                hits++;
            }
        }
        return new Score(hits, attempted, error);
    }
}
