package de.mhus.vance.modellab;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

/**
 * Does merging the system blocks actually remove the multiplication?
 *
 * <p>Sends the same content twice: once as N separate system messages —
 * the shape Vance's engines produce — and once merged into a single
 * system message joined with blank lines, which is what
 * {@code SystemMessageMerger} does when a model's catalog entry sets
 * {@code mergeSystemMessages: true}.
 *
 * <p>Expected: split grows linearly with N on muse-glimmer, merged stays
 * flat and matches the one-block cost. The reference model is flat in
 * both shapes, which is the control — it shows the merge itself does not
 * change the token cost of the content.
 *
 * <p>This is the lab-side proof for the fix; the production-side proof
 * is a benchmark rerun without context overflows.
 *
 * <pre>cd qa &amp;&amp; mvn -pl model-lab test -Dtest=MergedSystemMessagesTest</pre>
 */
@Tag("manual")
class MergedSystemMessagesTest {

    private static final int TOOLS = 286;
    private static final int NUM_CTX = 131072;
    /** Arthur appends up to nine system blocks; measure the realistic range. */
    private static final int[] BLOCK_COUNTS = {1, 2, 4, 9};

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

    /** One block of prompt text, sized like a real Vance system block. */
    private static String block(int i) {
        return ("Block " + i + ". Operate on documents in the current project and "
                + "report precisely what changed. Prefer the dedicated tool family "
                + "over generic document writes. ").repeat(12);
    }

    private static List<Map<String, Object>> split(int blocks) {
        List<Map<String, Object>> msgs = new ArrayList<>();
        for (int i = 0; i < blocks; i++) {
            msgs.add(Map.of("role", "system", "content", block(i)));
        }
        msgs.add(Map.of("role", "user", "content", "Summarise the state."));
        return msgs;
    }

    /** Same text, one message — exactly what SystemMessageMerger produces. */
    private static List<Map<String, Object>> merged(int blocks) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < blocks; i++) {
            if (i > 0) {
                sb.append("\n\n");
            }
            sb.append(block(i));
        }
        List<Map<String, Object>> msgs = new ArrayList<>();
        msgs.add(Map.of("role", "system", "content", sb.toString()));
        msgs.add(Map.of("role", "user", "content", "Summarise the state."));
        return msgs;
    }

    /** Pulls the token count out of the provider's overflow refusal. */
    private static String overflowTokens(String error) {
        java.util.regex.Matcher m = java.util.regex.Pattern
                .compile("input length \\((\\d+) tokens\\)").matcher(error);
        return m.find() ? m.group(1) : "FEHLER";
    }

    @Test
    void mergingSystemBlocksRemovesTheManifestMultiplication() throws Exception {
        OllamaProbe probe = new OllamaProbe(baseUrl(), NUM_CTX);
        List<Map<String, Object>> tools = new Scenario(false, TOOLS, 0, 0, 0)
                .build().toolSchemas();

        for (String model : models()) {
            System.out.printf("%n=== %s (%d Tools) ===%n", model, TOOLS);
            System.out.printf("%-8s %14s %14s %12s%n",
                    "bloecke", "getrennt", "zusammengefasst", "ersparnis");

            for (int blocks : BLOCK_COUNTS) {
                OllamaProbe.Result apart = probe.measure(model, split(blocks), tools);
                OllamaProbe.Result together = probe.measure(model, merged(blocks), tools);

                // Report each side on its own: once the split shape blows the
                // window the provider answers HTTP 400, and that refusal IS
                // the finding — losing the merged number to it would hide
                // exactly the comparison this test exists for.
                String left = apart.ok()
                        ? String.format("%14d", apart.promptTokens())
                        : String.format("%14s", overflowTokens(apart.error()) + " ✗");
                String right = together.ok()
                        ? String.format("%14d", together.promptTokens())
                        : String.format("%14s", overflowTokens(together.error()) + " ✗");
                String note = apart.ok() && together.ok()
                        ? String.format("%11d", apart.promptTokens() - together.promptTokens())
                        : (together.ok() ? "  getrennt bricht" : "  beide brechen");
                System.out.printf("%-8d %s %s %s%n", blocks, left, right, note);
            }
        }
        System.out.println("""

                Lesart: bleibt 'zusammengefasst' ueber alle Blockzahlen konstant,
                traegt der Merge — das Manifest wird dann genau einmal gerendert.
                Ein Referenzmodell muss in beiden Spalten gleich bleiben; sonst
                wuerde der Merge selbst die Kosten veraendern.""");
    }
}
