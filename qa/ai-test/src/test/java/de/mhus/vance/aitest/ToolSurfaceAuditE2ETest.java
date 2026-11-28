package de.mhus.vance.aitest;

import static org.assertj.core.api.Assertions.assertThat;

import de.mhus.vance.brain.VanceBrainApplication;
import de.mhus.vance.brain.servertool.ServerToolService;
import de.mhus.vance.toolpack.Tool;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;

/**
 * Tool-surface audit, technique A ({@code planning/archive/tool-surface-audit.md}) — the REPORT half.
 * Enumerates the real server-tool surface ({@link ServerToolService#listAll}) and emits design-smell
 * findings for human triage — NOT a gate (the overlap ranking is threshold-based, the lint findings
 * may have pre-existing violations). The objective, always-true subset graduates into the hard
 * {@code ToolSurfaceLintITTest} gate once clean.
 *
 * <p>Findings (deterministic, tokenfree — lexical only for v1):
 * <ul>
 *   <li><b>blank-description</b> / <b>very-short-description</b> — under-specified tools.</li>
 *   <li><b>duplicate-description</b> — two tools share a byte-identical (normalised) description
 *       (copy-paste smell — the model can't tell them apart).</li>
 *   <li><b>required-not-in-properties</b> — schema declares a required param it never defines.</li>
 *   <li><b>param-without-description</b> — a schema property carries no description.</li>
 *   <li><b>high-overlap-pair</b> — top description-Jaccard pairs (esp. cross-family) — "check that
 *       these two are actually disambiguated", the {@code process_create}/{@code process_run} smell.</li>
 * </ul>
 *
 * <p>Writes {@code target/tool-surface/tool-surface-audit.{md,json}}. {@code @Tag("manual")}:
 * on-demand only — {@code scripts/qa.sh ToolSurfaceAuditE2ETest}.
 */
@SpringBootTest(
        classes = VanceBrainApplication.class,
        webEnvironment = SpringBootTest.WebEnvironment.DEFINED_PORT)
@ActiveProfiles("aitest")
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@Tag("manual")
class ToolSurfaceAuditE2ETest {

    private static final String TENANT = "acme";
    private static final String PROJECT = "_tenant";
    private static final double OVERLAP_THRESHOLD = 0.45;
    private static final int OVERLAP_TOP_N = 40;
    private static final int SHORT_DESC_CHARS = 40;

    @Autowired private ServerToolService serverToolService;

    private final ObjectMapper json = JsonMapper.builder().build();

    @DynamicPropertySource
    static void mongoProperties(DynamicPropertyRegistry registry) {
        AbstractAiTest.wipeAiTestArtifacts();
        MongoFixture.start();
        registry.add("spring.mongodb.uri", MongoFixture::uri);
        registry.add("spring.mongodb.database", () -> MongoFixture.DATABASE);
    }

    private record ToolView(String name, String description, List<String> required,
                            Map<String, String> params) {}

    private record Finding(String kind, String severity, List<String> subjects, String detail) {}

    @Test
    void auditServerToolSurface() throws Exception {
        List<Tool> tools = serverToolService.listAll(TENANT, PROJECT);
        assertThat(tools).as("registry must not be empty").isNotEmpty();

        List<ToolView> views = new ArrayList<>();
        for (Tool t : tools) {
            Map<String, Object> schema = safeSchema(t);
            Map<String, Object> props = asMap(schema.get("properties"));
            Map<String, String> paramDescs = new LinkedHashMap<>();
            for (Map.Entry<String, Object> e : props.entrySet()) {
                Object desc = asMap(e.getValue()).get("description");
                paramDescs.put(e.getKey(), desc == null ? "" : desc.toString());
            }
            views.add(new ToolView(t.name(),
                    t.description() == null ? "" : t.description(),
                    asStringList(schema.get("required")), paramDescs));
        }
        views.sort(Comparator.comparing(ToolView::name));

        List<Finding> findings = new ArrayList<>();

        // ── per-tool lint ──
        Map<String, List<String>> byNormDesc = new HashMap<>();
        for (ToolView v : views) {
            String d = v.description().trim();
            if (d.isEmpty()) {
                findings.add(new Finding("blank-description", "high", List.of(v.name()),
                        "tool has no description"));
            } else if (d.length() < SHORT_DESC_CHARS) {
                findings.add(new Finding("very-short-description", "low", List.of(v.name()),
                        "description is only " + d.length() + " chars: \"" + d + "\""));
            }
            for (String req : v.required()) {
                if (!v.params().containsKey(req)) {
                    findings.add(new Finding("required-not-in-properties", "high", List.of(v.name()),
                            "required param '" + req + "' is not declared in properties"));
                }
            }
            for (Map.Entry<String, String> p : v.params().entrySet()) {
                if (p.getValue().trim().isEmpty()) {
                    findings.add(new Finding("param-without-description", "medium", List.of(v.name()),
                            "param '" + p.getKey() + "' has no description"));
                }
            }
            if (!d.isEmpty()) {
                byNormDesc.computeIfAbsent(normalize(d), k -> new ArrayList<>()).add(v.name());
            }
        }
        // duplicate descriptions (copy-paste smell)
        for (Map.Entry<String, List<String>> e : new TreeMap<>(byNormDesc).entrySet()) {
            if (e.getValue().size() > 1) {
                findings.add(new Finding("duplicate-description", "high",
                        new ArrayList<>(e.getValue()),
                        e.getValue().size() + " tools share an identical description"));
            }
        }

        // ── pairwise description overlap (lexical Jaccard) ──
        Map<String, Set<String>> tokens = new HashMap<>();
        for (ToolView v : views) tokens.put(v.name(), tokenize(v.description()));
        List<Finding> overlaps = new ArrayList<>();
        List<Object[]> ranked = new ArrayList<>();
        for (int i = 0; i < views.size(); i++) {
            for (int j = i + 1; j < views.size(); j++) {
                String a = views.get(i).name(), b = views.get(j).name();
                double jac = jaccard(tokens.get(a), tokens.get(b));
                if (jac >= OVERLAP_THRESHOLD) ranked.add(new Object[] {jac, a, b});
            }
        }
        ranked.sort((x, y) -> Double.compare((double) y[0], (double) x[0]));
        for (int k = 0; k < Math.min(OVERLAP_TOP_N, ranked.size()); k++) {
            double jac = (double) ranked.get(k)[0];
            String a = (String) ranked.get(k)[1], b = (String) ranked.get(k)[2];
            boolean sameFamily = family(a).equals(family(b));
            overlaps.add(new Finding("high-overlap-pair", sameFamily ? "low" : "medium",
                    List.of(a, b),
                    String.format("Jaccard=%.2f%s", jac, sameFamily ? " (same family)" : "")));
        }

        writeReport(views.size(), findings, overlaps);
    }

    private void writeReport(int toolCount, List<Finding> findings, List<Finding> overlaps)
            throws Exception {
        Map<String, Long> counts = new TreeMap<>();
        for (Finding f : findings) counts.merge(f.kind(), 1L, Long::sum);
        counts.merge("high-overlap-pair", (long) overlaps.size(), Long::sum);

        StringBuilder md = new StringBuilder();
        md.append("# Tool-Surface Audit — ").append(toolCount).append(" server tools\n\n");
        md.append("## Summary\n\n");
        counts.forEach((k, v) -> md.append("- ").append(k).append(": ").append(v).append("\n"));
        md.append("\n## Lint findings\n\n");
        findings.sort(Comparator.comparing(Finding::kind).thenComparing(f -> f.subjects().toString()));
        for (Finding f : findings) {
            md.append("- **").append(f.kind()).append("** [").append(f.severity()).append("] ")
                    .append(f.subjects()).append(" — ").append(f.detail()).append("\n");
        }
        md.append("\n## Closest description pairs (check disambiguation)\n\n");
        for (Finding f : overlaps) {
            md.append("- ").append(f.subjects().get(0)).append("  ↔  ").append(f.subjects().get(1))
                    .append("  ").append(f.detail()).append("\n");
        }

        List<Finding> all = new ArrayList<>(findings);
        all.addAll(overlaps);
        Path outDir = Path.of("target", "tool-surface");
        Files.createDirectories(outDir);
        Files.writeString(outDir.resolve("tool-surface-audit.md"), md.toString());
        Files.writeString(outDir.resolve("tool-surface-audit.json"),
                json.writerWithDefaultPrettyPrinter().writeValueAsString(all));

        System.out.println("[tool-audit] " + toolCount + " tools; findings by kind: " + counts
                + " -> " + outDir.resolve("tool-surface-audit.md").toAbsolutePath());
    }

    // ── helpers ──
    private static String family(String name) {
        int i = name.indexOf('_');
        return i < 0 ? name : name.substring(0, i);
    }

    private static String normalize(String s) {
        return s.trim().toLowerCase().replaceAll("\\s+", " ");
    }

    private static Set<String> tokenize(String s) {
        Set<String> out = new HashSet<>();
        for (String tok : s.toLowerCase().split("[^a-z0-9]+")) {
            if (tok.length() >= 3) out.add(tok);
        }
        return out;
    }

    private static double jaccard(Set<String> a, Set<String> b) {
        if (a.isEmpty() || b.isEmpty()) return 0.0;
        Set<String> inter = new HashSet<>(a);
        inter.retainAll(b);
        int union = a.size() + b.size() - inter.size();
        return union == 0 ? 0.0 : (double) inter.size() / union;
    }

    private static Map<String, Object> safeSchema(Tool t) {
        try {
            Map<String, Object> s = t.paramsSchema();
            return s == null ? Map.of() : s;
        } catch (RuntimeException e) {
            return Map.of();
        }
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> asMap(Object o) {
        return o instanceof Map<?, ?> m ? (Map<String, Object>) m : Map.of();
    }

    @SuppressWarnings("unchecked")
    private static List<String> asStringList(Object o) {
        if (o instanceof List<?> l) {
            List<String> out = new ArrayList<>();
            for (Object e : l) if (e != null) out.add(e.toString());
            return out;
        }
        return List.of();
    }
}
