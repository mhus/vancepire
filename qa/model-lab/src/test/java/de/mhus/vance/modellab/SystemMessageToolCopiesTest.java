package de.mhus.vance.modellab;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import tools.jackson.databind.ObjectMapper;

/**
 * The smallest test that shows the defect: ONE tool, one-character system
 * messages, a 443-byte request.
 *
 * <p><b>What it shows.</b> Ollama's {@code glimmer} renderer writes the
 * complete tool manifest once per {@code system} message
 * ({@code model/renderers/glimmer.go}: {@code Render()} passes {@code tools}
 * into {@code writeGlimmerSystem} for every system message, which then calls
 * {@code writeGlimmerToolDefinitions}). Two system messages therefore cost
 * twice the tool tokens. The reference models render the manifest once per
 * request and stay flat.
 *
 * <p><b>It also clears the sender.</b> The report prints the exact request
 * size and how often the tool name occurs in the outgoing JSON — once, always.
 * Nothing is sent twice; the growth happens while the server flattens the
 * structured request into a token sequence. Output is capped at one token
 * ({@code num_predict=1}), so nothing on the response side can explain it
 * either.
 *
 * <p><b>Made to shrink.</b> The knobs are constants, and the numbers stay
 * small enough to reason about by hand: with one tool the manifest is ~340
 * tokens for muse-glimmer, ~254 for qwen3.6. Raise {@link #TOOLS} to watch the
 * gap scale, raise {@link #MAX_SYSTEM_BLOCKS} to watch it stay linear.
 *
 * <p>Manual only:
 * <pre>cd qa &amp;&amp; mvn -pl model-lab test -Dtest=SystemMessageToolCopiesTest</pre>
 */
@Tag("manual")
class SystemMessageToolCopiesTest {

    /** Small enough that the whole request fits on screen. */
    private static final int TOOLS = 1;
    private static final int MAX_SYSTEM_BLOCKS = 3;
    /** No large context needed — the effect shows at a few hundred tokens. */
    private static final int NUM_CTX = 8192;

    private static final ObjectMapper MAPPER = new ObjectMapper();

    private static List<String> models() {
        String env = System.getenv("VANCE_LAB_MODELS");
        if (env != null && !env.isBlank()) {
            return List.of(env.split("\\s*,\\s*"));
        }
        return List.of("muse-glimmer:30b-mlx", "qwen3.6:35b");
    }

    private static String baseUrl() {
        String env = System.getenv("VANCE_LAB_BASE_URL");
        return env != null && !env.isBlank() ? env : "http://localhost:11434";
    }

    private static List<Map<String, Object>> tools() {
        List<Map<String, Object>> out = new ArrayList<>();
        for (int i = 0; i < TOOLS; i++) {
            out.add(Map.of("type", "function", "function", Map.of(
                    "name", "get_weather_" + i,
                    "description", "Get the current weather for a city.",
                    "parameters", Map.of("type", "object",
                            "properties", Map.of("city", Map.of("type", "string")),
                            "required", List.of("city")))));
        }
        return out;
    }

    private static List<Map<String, Object>> messages(int systemBlocks) {
        List<Map<String, Object>> msgs = new ArrayList<>();
        for (int i = 0; i < systemBlocks; i++) {
            msgs.add(Map.of("role", "system", "content", "S"));
        }
        msgs.add(Map.of("role", "user", "content", "hi"));
        return msgs;
    }

    @Test
    void toolManifestIsRepeatedPerSystemMessage() {
        OllamaProbe probe = new OllamaProbe(baseUrl(), NUM_CTX);

        for (String model : models()) {
            System.out.printf("%n=== %s ===%n", model);
            System.out.printf("%-8s %-10s %12s %14s %14s %12s%n",
                    "system", "tools", "req-bytes", "name-im-json", "prompt-token", "tool-kosten");

            Integer firstCost = null;
            for (int blocks = 1; blocks <= MAX_SYSTEM_BLOCKS; blocks++) {
                List<Map<String, Object>> msgs = messages(blocks);

                OllamaProbe.Result without = probe.measure(model, msgs, null);
                OllamaProbe.Result with = probe.measure(model, msgs, tools());
                if (!without.ok() || !with.ok()) {
                    System.out.printf("%-8d FEHLER: %s%n", blocks,
                            without.ok() ? with.error() : without.error());
                    continue;
                }

                int cost = with.promptTokens() - without.promptTokens();
                if (firstCost == null) {
                    firstCost = cost;
                }

                // What actually goes on the wire, so "do we send it twice?"
                // is answered by the request itself and not by inference.
                Map<String, Object> body = new LinkedHashMap<>();
                body.put("model", model);
                body.put("messages", msgs);
                body.put("tools", tools());
                String json = MAPPER.writeValueAsString(body);
                int nameCount = json.split("get_weather_0", -1).length - 1;

                System.out.printf("%-8d %-10s %12d %14d %14d %9d (%.2fx)%n",
                        blocks, "nein", json.length() - MAPPER.writeValueAsString(tools()).length(),
                        0, without.promptTokens(), 0, 0.0);
                System.out.printf("%-8d %-10s %12d %14d %14d %9d (%.2fx)%n",
                        blocks, "ja", json.length(), nameCount, with.promptTokens(),
                        cost, firstCost > 0 ? (double) cost / firstCost : 0.0);
            }
        }
        System.out.println("""

                Lesart: 'tool-kosten' = Prompt-Tokens mit Tools minus ohne Tools.
                Bleibt der Faktor bei 1.00x, rendert das Modell das Manifest einmal
                pro Request. Steigt er linear mit der Zahl der system-Bloecke, wird
                es pro Block wiederholt — siehe glimmer.go writeGlimmerSystem().
                'name-im-json' belegt, dass der Sender das Tool genau einmal schickt.""");
    }
}
