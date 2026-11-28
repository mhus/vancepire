package de.mhus.vance.aitest;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import de.mhus.vance.brain.VanceBrainApplication;
import de.mhus.vance.brain.ai.light.LightLlmRequest;
import de.mhus.vance.brain.ai.light.LightLlmService;
import de.mhus.vance.brain.servertool.ServerToolService;
import de.mhus.vance.shared.document.DocumentService;
import de.mhus.vance.shared.permission.WriteActor;
import de.mhus.vance.shared.settings.SettingService;
import de.mhus.vance.toolpack.Tool;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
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
 * Tool-surface audit, technique B ({@code planning/archive/tool-surface-audit.md}) — the LLM-as-surface-critic.
 * Feeds the WHOLE server-tool catalog (names + descriptions + required params) to a model and asks it,
 * open-endedly, which tools it would confuse / which descriptions mislead / where a "use X not Y"
 * disambiguator is missing. The model is the microscope on Vance's wording — it is NOT scored (this is
 * not a benchmark). Output is a triage report, not a gate.
 *
 * <p>Uses {@link LightLlmService} (single-shot + schema-retry loop) via a seeded {@code internal:true}
 * recipe, exactly like {@code DiscoveryService}/{@code how_do_i}. Output shaped as string lists so the
 * schema loop stays robust. Writes {@code target/tool-surface/tool-surface-critic.{md,json}}.
 *
 * <p>{@code @Tag("manual")}: on-demand only, needs LLM credentials — {@code scripts/qa.sh ToolSurfaceCriticE2ETest}.
 */
@SpringBootTest(
        classes = VanceBrainApplication.class,
        webEnvironment = SpringBootTest.WebEnvironment.DEFINED_PORT)
@ActiveProfiles("aitest")
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@Tag("manual")
class ToolSurfaceCriticE2ETest {

    private static final String TENANT = "acme";
    private static final String PROJECT = "instant-hole-toolcritic";
    private static final String RECIPE = "tool-surface-critic";

    private static final Map<String, Object> CRITIC_SCHEMA = Map.of(
            "type", "object",
            "properties", Map.of(
                    "confusable_pairs", strArray("Tool pairs a competent agent could pick wrong — "
                            + "format 'toolA vs toolB — why confusable — suggested fix'."),
                    "misleading_descriptions", strArray("Single tools whose description is ambiguous, "
                            + "misleading, or promises the wrong thing — 'tool — problem — fix'."),
                    "missing_disambiguators", strArray("Tools that need a 'use X not Y' clause — "
                            + "'tool — vs which sibling — what to add'."),
                    "overall_notes", strArray("Any surface-wide observations.")),
            "required", List.of("confusable_pairs", "misleading_descriptions"));

    private static Map<String, Object> strArray(String desc) {
        return Map.of("type", "array", "description", desc, "items", Map.of("type", "string"));
    }

    private static final String RECIPE_YAML = """
            description: |
              Internal config profile for the tool-surface audit (technique B). NOT spawnable —
              marked internal:true so the recipe selector skips it. Consumed only by
              ToolSurfaceCriticE2ETest via LightLlmService.
            engine: jeltz
            internal: true
            params:
              model: default:analyze,default:fast
              maxAttempts: 2
              temperature: 0.2
            tags: [internal, audit]
            promptPrefix: |
              You are a tool-surface design reviewer for an agent platform. Below is the COMPLETE
              catalog of tools an agent sees (name, whether it is primary, required params, and the
              exact description the agent reads). Your job is NOT to use the tools and NOT to rate the
              model — it is to find where the DESCRIPTIONS THEMSELVES would lead a competent agent to
              pick the wrong tool. Real example this catches: two tools whose meaning overlaps and whose
              descriptions don't say how they differ, so the agent guesses.

              Look for:
              - pairs a capable agent could confuse (overlapping meaning, no stated difference),
              - descriptions that are ambiguous, misleading, or promise behaviour the tool lacks,
              - sibling tools that need an explicit "use X not Y" disambiguator.

              Be concrete: name the exact tools and say what to change. Ignore pairs that are already
              clearly disambiguated.

              Prioritise ruthlessly — do NOT try to be exhaustive (the catalog is large). Return AT MOST
              the 15 highest-impact confusable_pairs, 10 misleading_descriptions, 10 missing_disambiguators
              and 5 overall_notes, ONE concise line each. Keep the whole reply compact so the JSON is
              complete and not truncated. Return ONLY the JSON object of the required shape — no prose,
              no markdown fences.

              ## Tool catalog

              {{ tools }}
            """;

    @Autowired private ServerToolService serverToolService;
    @Autowired private LightLlmService lightLlm;
    @Autowired private DocumentService documentService;
    @Autowired private SettingService settingService;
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
            projectService.create(TENANT, PROJECT, "tool-surface critic probe", null, null);
        }
        documentService.upsertText(TENANT, PROJECT, "_vance/recipes/" + RECIPE + ".yaml",
                RECIPE, List.of(), RECIPE_YAML, "system", WriteActor.SYSTEM);
    }

    @Test
    void modelCritiquesTheToolSurface() throws Exception {
        String provider = settingService.getStringValueCascade(TENANT, PROJECT, null, "ai.default.provider");
        assumeTrue(provider != null && !provider.isBlank(),
                "needs an LLM provider (confidential/init-settings.yaml) — run with `scripts/qa.sh ToolSurfaceCriticE2ETest`");

        String catalog = renderCatalog();

        Map<String, Object> result = lightLlm.callForJson(LightLlmRequest.builder()
                .recipeName(RECIPE)
                .userPrompt("Audit the tool catalog above and return the JSON.")
                .pebbleVars(Map.of("tools", catalog))
                .schema(CRITIC_SCHEMA)
                .tenantId(TENANT)
                .projectId(PROJECT)
                .build());

        StringBuilder md = new StringBuilder("# Tool-Surface Critic (model review)\n\n");
        section(md, "Confusable pairs", result.get("confusable_pairs"));
        section(md, "Misleading descriptions", result.get("misleading_descriptions"));
        section(md, "Missing disambiguators", result.get("missing_disambiguators"));
        section(md, "Overall notes", result.get("overall_notes"));

        Path outDir = Path.of("target", "tool-surface");
        Files.createDirectories(outDir);
        Files.writeString(outDir.resolve("tool-surface-critic.md"), md.toString());
        Files.writeString(outDir.resolve("tool-surface-critic.json"),
                json.writerWithDefaultPrettyPrinter().writeValueAsString(result));

        assertThat(result).as("critic returned no findings at all").isNotEmpty();
        System.out.println("[tool-critic] model review written to "
                + outDir.resolve("tool-surface-critic.md").toAbsolutePath());
        System.out.println(md);
    }

    private String renderCatalog() {
        List<Tool> tools = new ArrayList<>(serverToolService.listAll(TENANT, PROJECT));
        tools.sort(Comparator.comparing(Tool::name));
        StringBuilder sb = new StringBuilder();
        for (Tool t : tools) {
            List<String> required = requiredParams(t);
            sb.append("### ").append(t.name())
                    .append(t.primary() ? " (primary)" : "")
                    .append(required.isEmpty() ? "" : "  required=" + required)
                    .append("\n")
                    .append(t.description() == null ? "(no description)" : t.description().trim())
                    .append("\n\n");
        }
        return sb.toString();
    }

    @SuppressWarnings("unchecked")
    private static List<String> requiredParams(Tool t) {
        try {
            Object req = t.paramsSchema() == null ? null : t.paramsSchema().get("required");
            if (req instanceof List<?> l) {
                List<String> out = new ArrayList<>();
                for (Object e : l) if (e != null) out.add(e.toString());
                return out;
            }
        } catch (RuntimeException ignored) {
            // tolerate a tool whose schema build throws
        }
        return List.of();
    }

    private static void section(StringBuilder md, String title, Object value) {
        md.append("## ").append(title).append("\n\n");
        if (value instanceof List<?> l && !l.isEmpty()) {
            for (Object e : l) md.append("- ").append(e).append("\n");
        } else {
            md.append("_(none)_\n");
        }
        md.append("\n");
    }
}
