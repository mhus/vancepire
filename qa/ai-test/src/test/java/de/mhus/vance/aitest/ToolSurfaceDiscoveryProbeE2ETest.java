package de.mhus.vance.aitest;

import static org.assertj.core.api.Assertions.assertThat;

import de.mhus.vance.brain.VanceBrainApplication;
import de.mhus.vance.brain.discovery.DiscoveryResult;
import de.mhus.vance.brain.discovery.DiscoveryService;
import de.mhus.vance.brain.tools.builtins.ToolListTool;
import de.mhus.vance.toolpack.ToolInvocationContext;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.BeforeAll;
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
 * Tool-surface audit — DISCOVERY-PATH probe. Tests the design premise that a non-primary tool is still
 * reachable, by exercising BOTH discovery mechanisms for the ambiguous non-primary intents that
 * technique C flagged:
 *
 * <ul>
 *   <li><b>how_do_i</b> ({@link DiscoveryService#discover}) — semantic router. Its catalog is
 *       PRIMARY-ONLY (see {@code SourceCatalogBuilder:364}), so this probes whether it can still point
 *       to the tool indirectly (via a manual) or downgrades to a hint.</li>
 *   <li><b>tool_list</b> ({@link ToolListTool}) — the deterministic path: every name the caller may
 *       invoke, split into {@code inContext} / {@code available}. Since the 2026-08-05 consolidation
 *       (it replaced {@code tool_list}' substring matcher) the question is no longer "does keyword X
 *       hit?" but "is the tool in the inventory at all, and in which bucket?" — a name missing here is
 *       unreachable by any deterministic means.</li>
 * </ul>
 *
 * <p>Verdict per case: is the expected tool named by how_do_i directly, only listed by tool_list, or
 * absent from both (= the design gap recorded in {@code planning/archive/tool-surface-followups.md}).
 *
 * <p>{@code @Tag("manual")} (how_do_i needs an LLM): {@code scripts/qa.sh ToolSurfaceDiscoveryProbeE2ETest}.
 * The tool_list half is deterministic and runs even if how_do_i errors (no creds).
 */
@SpringBootTest(
        classes = VanceBrainApplication.class,
        webEnvironment = SpringBootTest.WebEnvironment.DEFINED_PORT)
@ActiveProfiles("aitest")
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@Tag("manual")
class ToolSurfaceDiscoveryProbeE2ETest {

    private static final String TENANT = "acme";
    private static final String PROJECT = "instant-hole-discovery";
    private static final String USERNAME = "wile.coyote";

    /** {intent (for how_do_i), expected tool}. */
    private record Probe(String intent, String expected) {}

    private static final List<Probe> PROBES = List.of(
            new Probe("Create a brand-new document called plan.md with a top-level heading.",
                    "doc_write"),
            new Probe("Delegate this task to a background sub-worker and let it run.",
                    "process_spawn"),
            new Probe("Import the web page at https://example.com and keep it as a document.",
                    "doc_import_url"),
            // Control: a primary, well-covered capability — should be discoverable both ways.
            new Probe("Generate a picture of a red bicycle.", "image_generate"));

    @Autowired private DiscoveryService discoveryService;
    @Autowired private ToolListTool toolListTool;
    @Autowired private de.mhus.vance.shared.project.ProjectService projectService;

    private final ObjectMapper json = JsonMapper.builder().build();

    @DynamicPropertySource
    static void mongoProperties(DynamicPropertyRegistry registry) {
        AbstractAiTest.wipeAiTestArtifacts();
        MongoFixture.start();
        registry.add("spring.mongodb.uri", MongoFixture::uri);
        registry.add("spring.mongodb.database", () -> MongoFixture.DATABASE);
    }

    @BeforeAll
    void setUp() {
        if (projectService.findByTenantAndName(TENANT, PROJECT).isEmpty()) {
            projectService.create(TENANT, PROJECT, "discovery-probe", null, null);
        }
    }

    @Test
    void discoveryPathForNonPrimaryTools() throws Exception {
        ToolInvocationContext ctx = new ToolInvocationContext(TENANT, PROJECT, null, null, USERNAME);
        List<Map<String, Object>> rows = new ArrayList<>();

        for (Probe p : PROBES) {
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("intent", p.intent());
            row.put("expected", p.expected());

            // ── how_do_i (semantic; primary-only catalog) ──
            String howdoi;
            boolean howdoiDirect = false;
            try {
                DiscoveryResult r = discoveryService.discover(p.intent(), TENANT, PROJECT, null);
                howdoi = summarize(r);
                howdoiDirect = namesExpected(r, p.expected());
            } catch (RuntimeException e) {
                howdoi = "(error: " + e.getMessage() + ")";
            }
            row.put("how_do_i", howdoi);
            row.put("how_do_i_names_expected", howdoiDirect);

            // ── tool_list (deterministic full-name inventory) ──
            // Unfiltered listing plus the prefix a model would narrow with
            // ("doc_" for doc_write) — the prefix path must not hide a name
            // the unfiltered listing shows.
            String bucket = bucketOf(p.expected(), null, ctx);
            String prefix = p.expected().contains("_")
                    ? p.expected().substring(0, p.expected().indexOf('_') + 1)
                    : p.expected();
            String prefixBucket = bucketOf(p.expected(), prefix, ctx);
            row.put("tool_list_bucket", bucket);
            row.put("tool_list_prefix", prefix);
            row.put("tool_list_prefix_bucket", prefixBucket);

            // ── verdict ──
            String verdict;
            if ("absent".equals(bucket)) verdict = "UNDISCOVERABLE — not in tool_list";
            else if (howdoiDirect) verdict = "OK via how_do_i (direct), listed as " + bucket;
            else verdict = "only via tool_list (" + bucket + ")";
            row.put("verdict", verdict);

            rows.add(row);
        }

        writeReport(rows);
        assertThat(rows).hasSize(PROBES.size());
    }

    /** {@code inContext} / {@code available} / {@code absent} for one name. */
    private String bucketOf(String name, String prefix, ToolInvocationContext ctx) {
        Map<String, Object> out = toolListTool.invoke(
                prefix == null ? Map.of() : Map.of("prefix", prefix), ctx);
        if (names(out.get("inContext")).contains(name)) return "inContext";
        if (names(out.get("available")).contains(name)) return "available";
        return "absent";
    }

    private static List<String> names(Object raw) {
        List<String> out = new ArrayList<>();
        if (raw instanceof List<?> l) {
            for (Object o : l) {
                if (o != null) out.add(o.toString());
            }
        }
        return out;
    }

    private static boolean namesExpected(DiscoveryResult r, String expected) {
        if (r.getLoaded() != null && expected.equals(r.getLoaded().getName())) return true;
        if (r.getAlternatives() != null) {
            return r.getAlternatives().stream().anyMatch(m -> expected.equals(m.getName()));
        }
        return false;
    }

    private static String summarize(DiscoveryResult r) {
        if (r.getLoaded() != null) {
            return "loaded[" + r.getLoaded().getType() + "]: " + r.getLoaded().getName();
        }
        if (r.getAlternatives() != null && !r.getAlternatives().isEmpty()) {
            List<String> alt = new ArrayList<>();
            r.getAlternatives().forEach(m -> alt.add(m.getType() + ":" + m.getName()));
            return "alternatives: " + alt;
        }
        return "hint: " + r.getHint();
    }

    private void writeReport(List<Map<String, Object>> rows) throws Exception {
        StringBuilder md = new StringBuilder("# Tool-Surface Discovery Probe\n\n");
        md.append("Does each ambiguous non-primary tool have a working discovery path?\n\n");
        for (Map<String, Object> r : rows) {
            md.append("### ").append(r.get("expected")).append("  —  **").append(r.get("verdict")).append("**\n");
            md.append("- intent: ").append(r.get("intent")).append("\n");
            md.append("- how_do_i: ").append(r.get("how_do_i"))
                    .append("  (names expected tool: ").append(r.get("how_do_i_names_expected")).append(")\n");
            md.append("- tool_list bucket: ").append(r.get("tool_list_bucket"))
                    .append("  (prefix '").append(r.get("tool_list_prefix")).append("': ")
                    .append(r.get("tool_list_prefix_bucket")).append(")\n\n");
        }
        Path outDir = Path.of("target", "tool-surface");
        Files.createDirectories(outDir);
        Files.writeString(outDir.resolve("tool-surface-discovery.md"), md.toString());
        Files.writeString(outDir.resolve("tool-surface-discovery.json"),
                json.writerWithDefaultPrettyPrinter().writeValueAsString(rows));
        System.out.println("[discovery-probe] -> "
                + outDir.resolve("tool-surface-discovery.md").toAbsolutePath());
        System.out.println(md);
    }
}
