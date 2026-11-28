package de.mhus.vance.aitest;

import static org.assertj.core.api.Assertions.assertThat;

import de.mhus.vance.brain.VanceBrainApplication;
import de.mhus.vance.brain.servertool.ServerToolService;
import de.mhus.vance.toolpack.Tool;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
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
 * Step 1 of the tool-surface audit ({@code planning/archive/tool-surface-audit.md}, technique A):
 * boot the brain and DUMP the real agent-facing server-tool surface — exactly what the
 * model (and MCP {@code tools/list}) sees, via {@link ServerToolService#listAll}.
 *
 * <p>This is a data-extraction harness, not a lint gate yet: it enumerates every built-in
 * + tenant-configured server tool at {@code _tenant} scope and writes
 * {@code target/tool-surface/tool-surface.{md,json}} (name | primary | labels | required
 * params | full description). We eyeball the real list first, then codify the overlap /
 * description-lint rules against real data.
 *
 * <p>Scope note: this covers SERVER tools (where {@code process_create}/{@code process_run}
 * lived). Kind-/skill-/client-tools are project-/kit-/session-scoped and dynamic — a later
 * pass. No foot, no LLM.
 *
 * <p><b>Lane:</b> {@code @Tag("manual")} — an on-demand dump, NOT part of any automatic lane
 * (neither {@code scripts/qa.sh} nor {@code scripts/qa.sh all} run it). Start it explicitly:
 * {@code scripts/qa.sh ToolSurfaceDumpE2ETest}. (A {@code @Disabled} would be skipped even when named
 * directly, so a dedicated tag is used instead.)
 */
@SpringBootTest(
        classes = VanceBrainApplication.class,
        webEnvironment = SpringBootTest.WebEnvironment.DEFINED_PORT)
@ActiveProfiles("aitest")
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@Tag("manual")
class ToolSurfaceDumpE2ETest {

    private static final String TENANT = "acme";
    private static final String PROJECT = "_tenant"; // HomeBootstrapService.TENANT_PROJECT_NAME

    @Autowired private ServerToolService serverToolService;

    private final ObjectMapper json = JsonMapper.builder().build();

    @DynamicPropertySource
    static void mongoProperties(DynamicPropertyRegistry registry) {
        AbstractAiTest.wipeAiTestArtifacts();
        MongoFixture.start();
        registry.add("spring.mongodb.uri", MongoFixture::uri);
        registry.add("spring.mongodb.database", () -> MongoFixture.DATABASE);
    }

    @Test
    void dumpServerToolSurface() throws Exception {
        List<Tool> tools = new ArrayList<>(serverToolService.listAll(TENANT, PROJECT));
        assertThat(tools)
                .as("server-tool registry must not be empty at _tenant scope")
                .isNotEmpty();
        tools.sort(Comparator.comparing(Tool::name));

        List<Map<String, Object>> rows = new ArrayList<>();
        StringBuilder md = new StringBuilder();
        md.append("# Server-Tool Surface (").append(TENANT).append("/").append(PROJECT)
                .append(") — ").append(tools.size()).append(" tools\n\n")
                .append("> Auto-dumped by ToolSurfaceDumpE2ETest. Source: "
                        + "ServerToolService.listAll (same as MCP tools/list).\n\n");

        for (Tool t : tools) {
            Map<String, Object> schema = safeSchema(t);
            List<String> required = asStringList(schema.get("required"));
            List<String> allParams = new ArrayList<>(asMap(schema.get("properties")).keySet());

            Map<String, Object> row = new LinkedHashMap<>();
            row.put("name", t.name());
            row.put("primary", t.primary());
            row.put("labels", new ArrayList<>(t.labels()));
            row.put("required", required);
            row.put("params", allParams);
            row.put("description", t.description());
            rows.add(row);

            md.append("### ").append(t.name())
                    .append("  `primary=").append(t.primary()).append("`");
            if (!t.labels().isEmpty()) {
                md.append("  labels=").append(t.labels());
            }
            md.append("\n");
            md.append("- required: ").append(required.isEmpty() ? "(none)" : required).append("\n");
            md.append("- params: ").append(allParams.isEmpty() ? "(none)" : allParams).append("\n\n");
            md.append(t.description() == null ? "(no description)" : t.description().trim())
                    .append("\n\n");
        }

        Path outDir = Path.of("target", "tool-surface");
        Files.createDirectories(outDir);
        Path mdFile = outDir.resolve("tool-surface.md");
        Path jsonFile = outDir.resolve("tool-surface.json");
        Files.writeString(mdFile, md.toString());
        Files.writeString(jsonFile, json.writerWithDefaultPrettyPrinter().writeValueAsString(rows));

        System.out.println("[tool-surface] " + tools.size() + " server tools dumped to "
                + mdFile.toAbsolutePath() + " (+ .json)");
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
