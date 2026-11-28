package de.mhus.vance.modellab;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

/**
 * Why does one model turn the same prompt into 2.5x the tokens?
 *
 * <p>Background and measurements: {@code planning/archive/model-context-inflation-lab.md}.
 * A benchmark run against {@code muse-glimmer:30b-mlx} died in four of eleven
 * classes with {@code input length (146123 tokens) exceeds the model's maximum
 * context length (131072 tokens)} while two peer models on identical prompts
 * produced zero overflows. Isolated measurements of each suspected component
 * (tool manifest, tokenizer, template duplication, images, tool-call history)
 * all came back unremarkable — so the effect needs a scenario of realistic
 * size and shape before it can be attributed.
 *
 * <p>This is not a pass/fail test. It reproduces, measures and reports; the
 * numbers are the output. Assertions would only encode today's mystery.
 *
 * <p>Run it directly — it is excluded from every automatic lane:
 * <pre>scripts/qa.sh ContextInflationLabTest</pre>
 */
@Tag("manual")
class ContextInflationLabTest {

    private static final int NUM_CTX = 131072;

    private static List<String> models() {
        String env = System.getenv("VANCE_LAB_MODELS");
        if (env != null && !env.isBlank()) {
            return List.of(env.split("\\s*,\\s*"));
        }
        return List.of("muse-glimmer:30b-mlx", "gemma4:31b-mlx", "qwen3.6:35b");
    }

    private static String baseUrl() {
        String env = System.getenv("VANCE_LAB_BASE_URL");
        return env != null && !env.isBlank() ? env : "http://localhost:11434";
    }

    /** One measured cell of the matrix. */
    private record Cell(String model, String step, int tokens, int chars, String error) {
        double perChar() {
            return chars > 0 ? (double) tokens / chars : 0.0;
        }
    }

    @Test
    void attributesContextInflationByAblation() throws Exception {
        OllamaProbe probe = new OllamaProbe(baseUrl(), NUM_CTX);
        StringBuilder report = new StringBuilder();

        // Cumulative build-up: each step adds exactly one component, so the
        // difference between neighbouring rows is that component's cost.
        List<Map.Entry<String, Scenario>> steps = List.of(
                Map.entry("leer", new Scenario(false, 0, 0, 0, 0)),
                Map.entry("+system-prompt", new Scenario(true, 0, 0, 0, 0)),
                Map.entry("+286 tools", new Scenario(true, 286, 0, 0, 0)),
                Map.entry("+6 text-turns", new Scenario(true, 286, 6, 0, 0)),
                Map.entry("+12 tool-runden", Scenario.full()));

        line(report, "## Ablation — kumulativer Aufbau eines echten Arthur-Turns");
        line(report, "");
        line(report, "| Schritt | Zeichen | " + String.join(" | ", models()) + " |");
        line(report, "|---|---:|" + "---:|".repeat(models().size()));

        List<Cell> cells = new ArrayList<>();
        for (Map.Entry<String, Scenario> step : steps) {
            Scenario.Built built = step.getValue().build();
            StringBuilder row = new StringBuilder("| " + step.getKey() + " | "
                    + String.format("%,d", built.totalChars()) + " | ");
            for (String model : models()) {
                OllamaProbe.Result r = probe.measure(model, built.messages(),
                        built.toolSchemas());
                Cell c = new Cell(model, step.getKey(), r.promptTokens(),
                        built.totalChars(), r.ok() ? "" : r.error());
                cells.add(c);
                row.append(r.ok()
                        ? String.format("%,d (%.2f) | ", r.promptTokens(), c.perChar())
                        : "FEHLER | ");
                System.out.printf("[lab] %-24s %-18s chars=%,9d tokens=%,9d  %.2f tok/char %s%n",
                        model, step.getKey(), built.totalChars(), r.promptTokens(),
                        c.perChar(), r.ok() ? "" : "ERROR: " + r.error());
            }
            line(report, row.toString());
        }

        line(report, "");
        line(report, "## Grenzkosten je Komponente (Tokens pro zusätzlichem Zeichen)");
        line(report, "");
        line(report, "| Komponente | " + String.join(" | ", models()) + " |");
        line(report, "|---|" + "---:|".repeat(models().size()));
        for (int i = 1; i < steps.size(); i++) {
            String name = steps.get(i).getKey();
            StringBuilder row = new StringBuilder("| " + name + " | ");
            for (String model : models()) {
                Cell cur = find(cells, model, steps.get(i).getKey());
                Cell prev = find(cells, model, steps.get(i - 1).getKey());
                if (cur == null || prev == null || cur.tokens() < 0 || prev.tokens() < 0) {
                    row.append("– | ");
                    continue;
                }
                int dTok = cur.tokens() - prev.tokens();
                int dChar = cur.chars() - prev.chars();
                row.append(dChar > 0
                        ? String.format("%,d / %,d = %.2f | ", dTok, dChar, (double) dTok / dChar)
                        : String.format("%,d / – | ", dTok));
            }
            line(report, row.toString());
        }

        // Scaling sweep on the two components that carry real payload. If the
        // inflation is proportional it shows here as a rising rate; if it is a
        // fixed per-message cost it stays flat.
        line(report, "");
        line(report, "## Skalierung — Tool-Runden mit 4K-Dokument je Ergebnis");
        line(report, "");
        line(report, "| Tool-Runden | Zeichen | " + String.join(" | ", models()) + " |");
        line(report, "|---:|---:|" + "---:|".repeat(models().size()));
        for (int rounds : new int[] {0, 3, 6, 12, 24}) {
            Scenario.Built built = Scenario.full().withToolRounds(rounds).build();
            StringBuilder row = new StringBuilder("| " + rounds + " | "
                    + String.format("%,d", built.totalChars()) + " | ");
            for (String model : models()) {
                OllamaProbe.Result r = probe.measure(model, built.messages(),
                        built.toolSchemas());
                row.append(r.ok()
                        ? String.format("%,d (%.2f) | ", r.promptTokens(),
                                (double) r.promptTokens() / built.totalChars())
                        : "FEHLER: " + r.error() + " | ");
                System.out.printf("[lab] %-24s rounds=%-3d chars=%,9d tokens=%,9d%n",
                        model, rounds, built.totalChars(), r.promptTokens());
            }
            line(report, row.toString());
        }

        Path dir = RepoPaths.reportDir();
        Files.createDirectories(dir);
        Path out = dir.resolve("context-inflation.md");
        Files.writeString(out, "# Context-Inflation — Laborlauf\n\n"
                + "Endpoint: " + baseUrl() + ", num_ctx=" + NUM_CTX + "\n\n"
                + report);
        System.out.println("[lab] Bericht: " + out);
    }

    /**
     * Does a system message change what the tool manifest costs?
     *
     * <p>The ablation showed the tool manifest costing muse-glimmer 73,648
     * tokens where an isolated measurement of the same 286 schemas cost
     * 36,883 — almost exactly double, and the only difference between the two
     * runs was a system prompt sitting in front. The peers were identical to
     * the token across both. This 2x2 measures the interaction directly:
     * {system prompt on/off} x {tools none/286}.
     *
     * <p>If the tool cost doubles only when a system message is present, and
     * only for one model, the manifest is being rendered twice by that model's
     * chat template — which is a model-side defect Vance can only work around,
     * not fix.
     */
    @Test
    void isolatesSystemPromptToolInteraction() throws Exception {
        OllamaProbe probe = new OllamaProbe(baseUrl(), NUM_CTX);
        System.out.println("[2x2] Interaktion System-Prompt x Tool-Manifest");

        for (String model : models()) {
            int noSysNoTools = tokens(probe, model, new Scenario(false, 0, 0, 0, 0));
            int noSysTools = tokens(probe, model, new Scenario(false, 286, 0, 0, 0));
            int sysNoTools = tokens(probe, model, new Scenario(true, 0, 0, 0, 0));
            int sysTools = tokens(probe, model, new Scenario(true, 286, 0, 0, 0));

            if (!measured(noSysNoTools, noSysTools, sysNoTools, sysTools)) {
                System.out.printf("[2x2] %-24s unvollstaendig gemessen — keine Zahl%n", model);
                continue;
            }

            int toolsWithout = noSysTools - noSysNoTools;
            int toolsWith = sysTools - sysNoTools;
            double factor = toolsWithout > 0 ? (double) toolsWith / toolsWithout : 0.0;

            System.out.printf("[2x2] %-24s Tools ohne System-Prompt: %,7d | "
                            + "mit System-Prompt: %,7d | Faktor %.2f%n",
                    model, toolsWithout, toolsWith, factor);
        }
    }

    /**
     * The mechanism: how many copies of the tool manifest does one system
     * message buy?
     *
     * <p>Sends N system messages with an unchanged tool array and measures the
     * pure tool cost (with-tools minus without-tools) for each N. For
     * muse-glimmer the cost is exactly linear in N — the manifest is rendered
     * once per system message. The peers render it once regardless.
     *
     * <p>This matters because Vance does not send one system message. Arthur
     * appends up to nine separate blocks — base prompt, skill section, tool
     * catalog, memory, persona, facts, active workers, todos, header — each as
     * its own {@code SystemMessage}. Four active blocks are enough to push the
     * 286-tool manifest past a 131K window.
     */
    @Test
    void countsToolManifestCopiesPerSystemMessage() throws Exception {
        OllamaProbe probe = new OllamaProbe(baseUrl(), NUM_CTX);
        List<Map<String, Object>> tools = new Scenario(false, 286, 0, 0, 0)
                .build().toolSchemas();

        System.out.println("[copies] Tool-Kosten je Anzahl system-Nachrichten");
        for (String model : models()) {
            Integer base = null;
            for (int n = 1; n <= 3; n++) {
                List<Map<String, Object>> msgs = new ArrayList<>();
                for (int i = 0; i < n; i++) {
                    msgs.add(Map.of("role", "system",
                            "content", "System block number " + i + ". Follow instructions."));
                }
                msgs.add(Map.of("role", "user", "content", "Say OK."));

                int without = probeMessages(probe, model, msgs, null);
                int with = probeMessages(probe, model, msgs, tools);
                if (!measured(without, with)) {
                    System.out.printf("[copies] %-24s system=%d  unvollstaendig gemessen%n",
                            model, n);
                    if (n == 1) {
                        // `kopien` is defined as "cost at n relative to n=1".
                        // Taking n=2 as the denominator instead would print a
                        // plausible-looking ratio against the wrong baseline —
                        // worse than printing nothing, because nothing marks it.
                        System.out.printf("[copies] %-24s ohne n=1 keine Basis — "
                                + "Modell uebersprungen%n", model);
                        break;
                    }
                    continue;
                }
                int cost = with - without;
                if (n == 1) {
                    base = cost;
                }
                System.out.printf("[copies] %-24s system=%d  tool-kosten=%,8d  kopien=%.2f%n",
                        model, n, cost, base > 0 ? (double) cost / base : 0.0);
            }
        }
    }

    /**
     * Is the effect bound to the {@code system} role, or to having any
     * leading message at all?
     *
     * <p>This decides whether Vance has a workaround. If the tool manifest is
     * only duplicated when the instructions arrive as {@code role=system},
     * then moving them into a leading {@code role=user} message sidesteps the
     * defect without touching the tool surface. If both roles double it, the
     * only lever left is sending fewer tools.
     *
     * <p>Same text either way — only the role differs.
     */
    @Test
    void separatesSystemRoleFromMessagePresence() throws Exception {
        OllamaProbe probe = new OllamaProbe(baseUrl(), NUM_CTX);
        String instructions = Files.readString(RepoPaths.enginePrompt("arthur-prompt.md"));
        Scenario.Built tools = new Scenario(false, 286, 0, 0, 0).build();

        System.out.println("[role] Tool-Kosten je nach Rolle der Instruktionen");
        for (String model : models()) {
            int baseline = tokens(probe, model, new Scenario(false, 286, 0, 0, 0));

            List<Map<String, Object>> asSystem = new ArrayList<>();
            asSystem.add(Map.of("role", "system", "content", instructions));
            asSystem.add(Map.of("role", "user", "content", "Summarise the state."));

            List<Map<String, Object>> asUser = new ArrayList<>();
            asUser.add(Map.of("role", "user", "content", instructions));
            asUser.add(Map.of("role", "user", "content", "Summarise the state."));

            int sysNoTools = probeMessages(probe, model, asSystem, null);
            int sysTools = probeMessages(probe, model, asSystem, tools.toolSchemas());
            int usrNoTools = probeMessages(probe, model, asUser, null);
            int usrTools = probeMessages(probe, model, asUser, tools.toolSchemas());

            if (!measured(baseline, sysNoTools, sysTools, usrNoTools, usrTools)) {
                System.out.printf("[role] %-24s unvollstaendig gemessen — keine Zahl%n", model);
                continue;
            }

            int viaSystem = sysTools - sysNoTools;
            int viaUser = usrTools - usrNoTools;
            System.out.printf("[role] %-24s tools allein: %,7d | nach system: %,7d (%.2fx) "
                            + "| nach user: %,7d (%.2fx)%n",
                    model, baseline, viaSystem, ratio(viaSystem, baseline),
                    viaUser, ratio(viaUser, baseline));
        }
    }

    private static double ratio(int value, int base) {
        return base > 0 ? (double) value / base : 0.0;
    }

    /**
     * Did every probe in this comparison come back with a number? A failed
     * probe yields {@code -1}, and differences of {@code -1} print as
     * plausible-looking measurements — the one output a measuring instrument
     * must never produce.
     */
    private static boolean measured(int... values) {
        for (int v : values) {
            if (v < 0) {
                return false;
            }
        }
        return true;
    }

    private static int probeMessages(OllamaProbe probe, String model,
            List<Map<String, Object>> messages,
            @org.jspecify.annotations.Nullable List<Map<String, Object>> tools) {
        OllamaProbe.Result r = probe.measure(model, messages, tools);
        return r.ok() ? r.promptTokens() : -1;
    }

    private static int tokens(OllamaProbe probe, String model, Scenario scenario)
            throws Exception {
        Scenario.Built built = scenario.build();
        OllamaProbe.Result r = probe.measure(model, built.messages(), built.toolSchemas());
        if (!r.ok()) {
            System.out.println("[lab] " + model + " FEHLER: " + r.error());
            return -1;
        }
        return r.promptTokens();
    }

    private static Cell find(List<Cell> cells, String model, String step) {
        return cells.stream()
                .filter(c -> c.model().equals(model) && c.step().equals(step))
                .findFirst().orElse(null);
    }

    private static void line(StringBuilder sb, String s) {
        sb.append(s).append('\n');
    }
}
