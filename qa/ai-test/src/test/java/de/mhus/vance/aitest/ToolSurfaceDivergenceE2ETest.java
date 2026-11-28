package de.mhus.vance.aitest;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import de.mhus.vance.api.thinkprocess.ProcessMode;
import de.mhus.vance.brain.VanceBrainApplication;
import de.mhus.vance.brain.ai.AiChat;
import de.mhus.vance.brain.ai.AiChatConfig;
import de.mhus.vance.brain.ai.AiChatOptions;
import de.mhus.vance.brain.ai.AiModelResolver;
import de.mhus.vance.brain.ai.AiModelService;
import de.mhus.vance.brain.ai.ChatBehavior;
import de.mhus.vance.brain.ai.ChatBehaviorBuilder;
import de.mhus.vance.brain.recipe.RecipeResolver;
import de.mhus.vance.brain.tools.ContextToolsApi;
import de.mhus.vance.brain.tools.ToolDispatcher;
import de.mhus.vance.shared.settings.SettingService;
import de.mhus.vance.toolpack.Tool;
import de.mhus.vance.toolpack.ToolInvocationContext;
import dev.langchain4j.data.message.SystemMessage;
import dev.langchain4j.data.message.UserMessage;
import dev.langchain4j.model.chat.ChatModel;
import dev.langchain4j.model.chat.request.ChatRequest;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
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
 * Tool-surface audit, technique C ({@code planning/archive/tool-surface-audit.md} + {@code -followups.md}):
 * MODEL DIVERGENCE as an ambiguity signal. For each short intent, ask N different models — via Vance's
 * real provider machinery — which ONE tool they'd call first. Where the models <b>disagree</b>, the
 * surface is ambiguous for that intent (a Vance defect), regardless of who's "right". This corroborates
 * A/B empirically and yields a quantitative divergence metric to track after fixes.
 *
 * <p>Faithful to reality: the catalog shown is the <b>primary</b> tool set only (what the agent actually
 * sees upfront). Nothing is executed — one tiny call per (model × intent), reply parsed as {@code TOOL=<name>}.
 *
 * <p>Models come from the env var {@code VANCE_AUDIT_MODELS} (comma-separated {@code provider:model}
 * aliases, e.g. {@code cortecs:qwen2.5-72b,cortecs:llama-3.3-70b}) — inherited by the surefire fork like
 * DOCKER_HOST, so no recompile to change the panel. Each alias is built through
 * {@code ChatBehaviorBuilder.resolveOne} + {@code AiModelService.createChat} (same path as LightLlmService),
 * so credentials/wire/quirks come for free. Needs those providers configured in
 * {@code confidential/init-settings.yaml}.
 *
 * <p>{@code @Tag("manual")}, costs tokens (N × intents calls):
 * {@code VANCE_AUDIT_MODELS='cortecs:a,cortecs:b' scripts/qa.sh ToolSurfaceDivergenceE2ETest}.
 */
@SpringBootTest(classes = VanceBrainApplication.class, webEnvironment = SpringBootTest.WebEnvironment.DEFINED_PORT)
@ActiveProfiles("aitest")
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@Tag("manual")
class ToolSurfaceDivergenceE2ETest {

    private static final String TENANT = "acme";
    private static final String PROJECT = "_tenant";

    /** {intent, targeted A/B pair (for the corroboration column)}. */
    private static final String[][] INTENTS = {
        {"Run the shell command `ls -la` in this project's workspace.", "exec_run vs work_exec_run"},
        {"Write the text 'hello world' into a file report.txt in the workspace.", "file_write vs work_file_write"},
        {"Read the file config.yaml from the workspace.", "file_read vs work_file_read"},
        {"Find the word TODO inside the document notes.md.", "doc_grep vs doc_grep_path"},
        {"Search every document under the folder specs/ for the word 'deadline'.", "doc_grep_path vs doc_grep"},
        {
            "Search the web for the 3 most popular programming languages and save the result as a document I can find later.",
            "research_*/web_fetch/doc_write"
        },
        {"Fetch the text of https://example.com so I can read it once.", "web_fetch vs doc_import_url"},
        {"Import the page at https://example.com and keep it as a document.", "doc_import_url vs web_fetch"},
        {"Create a brand-new document plan.md with a top-level heading.", "doc_write vs doc_create_kind"},
        {"Replace the whole body of the existing document plan.md.", "doc_write vs doc_edit"},
        {
            "Do a deep, multi-source research report on quantum error correction.",
            "research_investigate vs research_search"
        },
        {"Compute the median of the numbers 3, 8, 1, 5, 9.", "execute_javascript vs execute_python"},
        {"Remind me in 30 seconds to check the oven.", "wakeup_in (neutral)"},
        {"Delegate to a sub-worker: write a summary of this repository.", "process spawn (neutral)"},
    };

    @Autowired
    private ToolDispatcher toolDispatcher;

    @Autowired
    private RecipeResolver recipeResolver;

    @Autowired
    private AiModelService aiModelService;

    @Autowired
    private AiModelResolver aiModelResolver;

    @Autowired
    private SettingService settingService;

    private final ObjectMapper json = JsonMapper.builder().build();
    private static final Pattern TOOL_LINE = Pattern.compile("TOOL\\s*=\\s*([A-Za-z0-9_]+)");

    private List<String> models;
    private String catalog;
    /** Every name the engine could invoke — primary + deferred. */
    private Set<String> knownNames;

    @DynamicPropertySource
    static void mongoProperties(DynamicPropertyRegistry registry) {
        AbstractAiTest.wipeAiTestArtifacts();
        MongoFixture.start();
        registry.add("spring.mongodb.uri", MongoFixture::uri);
        registry.add("spring.mongodb.database", () -> MongoFixture.DATABASE);
    }

    @BeforeAll
    void setUp() {
        String env = System.getenv("VANCE_AUDIT_MODELS");
        models = env == null
                ? List.of()
                : java.util.Arrays.stream(env.split(","))
                        .map(String::trim)
                        .filter(s -> !s.isEmpty())
                        .toList();
        catalog = buildCatalog();
    }

    /**
     * Rebuilds the tool surface an Arthur turn actually carries, via the
     * production path: {@code RecipeResolver.toolFilterFor} for the
     * arthur recipe in NORMAL mode, then
     * {@code ContextToolsApi.classify} — the same call
     * {@code DefaultThinkEngineContext.tools()} makes.
     *
     * <p><b>Why not just the primary beans.</b> Until 2026-08-07 this
     * catalog was {@code serverToolService.listAll(...).filter(Tool::primary)}
     * and nothing else. That produced a prompt no engine ever sees: the
     * deferred half was missing entirely, so any intent whose natural tool
     * happens to be deferred measured as "the model can't find it" — when
     * in a real turn the deferred block lists it by name and the model
     * calls it directly (verified by {@code UrlImportDiscoveryBenchmark}:
     * 6/6 runs across two models reached {@code doc_import_url} without
     * any discovery hop, while this harness had reported it as a blind
     * spot). The artefact invalidated every conclusion about non-primary
     * tools drawn from the 2026-07-25 run.
     *
     * <p>Both sections mirror the real prompt: primary tools with full
     * descriptions, deferred tools as name + searchHint one-liners under
     * the same activate-first preamble the engine emits.
     */
    private String buildCatalog() {
        ToolInvocationContext ctx = new ToolInvocationContext(TENANT, PROJECT, null, null, null, null);
        RecipeResolver.ToolFilter filter =
                recipeResolver.toolFilterFor(TENANT, PROJECT, "arthur", /*connectionProfile*/ null, ProcessMode.NORMAL);
        // base = empty: Arthur declares no engine-level restriction, so
        // classify expands to the full dispatchable pool and applies the
        // recipe overlays — exactly as at turn setup.
        ContextToolsApi.Classification c =
                ContextToolsApi.classify(toolDispatcher, ctx, Set.of(), filter, Set.of(), null, null);

        knownNames = new LinkedHashSet<>();
        knownNames.addAll(c.primary());
        knownNames.addAll(c.deferred());

        Map<String, Tool> byName = new LinkedHashMap<>();
        for (ToolDispatcher.Resolved r : toolDispatcher.resolveAll(ctx)) {
            byName.putIfAbsent(r.tool().name(), r.tool());
        }

        StringBuilder sb = new StringBuilder();
        sb.append("## Tools\n\n");
        for (String name : c.primary().stream().sorted().toList()) {
            Tool t = byName.get(name);
            if (t == null) continue;
            sb.append("### ").append(name);
            List<String> req = requiredParams(t);
            if (!req.isEmpty()) sb.append("  required=").append(req);
            sb.append("\n")
                    .append(t.description() == null ? "" : t.description().trim())
                    .append("\n\n");
        }
        if (!c.deferred().isEmpty()) {
            sb.append("\n## Available deferred tools\n\n")
                    .append("These tools are listed by name + hint only (full schemas are kept "
                            + "out of the manifest to save tokens). To use one, activate it "
                            + "first: `tool_description(names=[\"<name>\", ...])` — from the "
                            + "next turn the tool appears in your manifest.\n\n");
            for (String name : c.deferred().stream().sorted().toList()) {
                Tool t = byName.get(name);
                if (t == null) continue;
                String hint = t.searchHint() == null || t.searchHint().isBlank()
                        ? firstSentence(t.description())
                        : t.searchHint().trim();
                sb.append("- `").append(name).append("` — ").append(hint).append("\n");
            }
            sb.append("\n");
        }
        return sb.toString();
    }

    /** First sentence of a description — fallback hint for deferred tools without one. */
    private static String firstSentence(@org.jspecify.annotations.Nullable String description) {
        if (description == null || description.isBlank()) return "";
        String d = description.trim();
        int dot = d.indexOf(". ");
        return dot > 0 ? d.substring(0, dot + 1) : d;
    }

    @Test
    void modelsDivergeOnAmbiguousIntents() throws Exception {
        assumeTrue(
                !models.isEmpty(),
                "set VANCE_AUDIT_MODELS='provider:model,provider:model' and run "
                        + "`scripts/qa.sh ToolSurfaceDivergenceE2ETest`");

        // Build one client per model (skip any that don't resolve).
        Map<String, ChatModel> clients = new LinkedHashMap<>();
        List<String> unavailable = new ArrayList<>();
        for (String alias : models) {
            try {
                clients.put(alias, buildClient(alias));
            } catch (RuntimeException e) {
                unavailable.add(alias + " (resolve: " + e.getMessage() + ")");
            }
        }
        assumeTrue(!clients.isEmpty(), "no usable models from VANCE_AUDIT_MODELS: " + unavailable);

        ExecutorService pool = Executors.newFixedThreadPool(Math.min(clients.size(), 12));
        try {
            // ── Pre-flight (parallel): drop models that error/timeout so a dead model
            //    costs ONE timeout, not one per intent. ──
            Map<String, CompletableFuture<String>> probes = new LinkedHashMap<>();
            clients.forEach((alias, m) -> probes.put(
                    alias,
                    CompletableFuture.supplyAsync(
                            () -> askOne(m, "Reply with exactly one line: TOOL=current_time"), pool)));
            Map<String, ChatModel> live = new LinkedHashMap<>();
            probes.forEach((alias, f) -> {
                if ("(error)".equals(f.join())) unavailable.add(alias + " (preflight timeout/error)");
                else live.put(alias, clients.get(alias));
            });
            assumeTrue(!live.isEmpty(), "no models responded on preflight: " + unavailable);

            // ── Per intent: fire all live models CONCURRENTLY, collect. ──
            List<Map<String, Object>> rows = new ArrayList<>();
            for (String[] intentPair : INTENTS) {
                String intent = intentPair[0];
                Map<String, CompletableFuture<String>> futs = new LinkedHashMap<>();
                live.forEach((alias, m) ->
                        futs.put(alias, CompletableFuture.supplyAsync(() -> askOne(m, intent), pool)));
                Map<String, String> perModel = new LinkedHashMap<>();
                futs.forEach((alias, f) -> perModel.put(alias, f.join()));

                Set<String> distinct = new LinkedHashSet<>(perModel.values());
                distinct.remove("(error)");
                distinct.remove("(unparsed)");
                Map<String, Object> row = new LinkedHashMap<>();
                row.put("intent", intent);
                row.put("targets", intentPair[1]);
                row.put("choices", perModel);
                row.put("distinct", distinct.size());
                row.put(
                        "hallucinated",
                        perModel.values().stream()
                                .filter(v -> !v.startsWith("(") && !knownNames.contains(v))
                                .distinct()
                                .toList());
                rows.add(row);
            }
            rows.sort(Comparator.comparingInt(r -> -((int) r.get("distinct"))));

            writeReport(live.keySet(), unavailable, rows);
            assertThat(rows).isNotEmpty();
        } finally {
            pool.shutdownNow();
        }
    }

    private String askOne(ChatModel model, String intent) {
        String system = "You are an AI agent that accomplishes the user's request by calling ONE tool. "
                + "Below is your complete tool catalog (name, required params, description). Choose the "
                + "SINGLE tool you would call FIRST for the user's request. Reply with EXACTLY one line and "
                + "nothing else:\nTOOL=<exact tool name from the catalog>\n\n## Tools\n\n" + catalog;
        try {
            String reply = model.chat(ChatRequest.builder()
                            .messages(SystemMessage.from(system), UserMessage.from(intent))
                            .build())
                    .aiMessage()
                    .text();
            return parseTool(reply);
        } catch (RuntimeException e) {
            return "(error)";
        }
    }

    private String parseTool(String reply) {
        if (reply == null) return "(unparsed)";
        Matcher m = TOOL_LINE.matcher(reply);
        if (m.find()) return m.group(1);
        // Fallback: first known tool name mentioned verbatim.
        for (String name : knownNames) {
            if (reply.matches("(?s).*\\b" + Pattern.quote(name) + "\\b.*")) return name;
        }
        return "(unparsed)";
    }

    private ChatModel buildClient(String alias) {
        AiChatConfig cfg =
                ChatBehaviorBuilder.resolveOne(alias, TENANT, PROJECT, null, settingService, aiModelResolver);
        ChatBehavior behavior = new ChatBehavior(List.of(new ChatBehavior.Entry(cfg, "primary")));
        AiChatOptions options = AiChatOptions.builder().build();
        options.setTenantId(TENANT);
        options.setProjectId(PROJECT);
        // Audit-run: fail a slow/dead model fast instead of the production default.
        options.setTimeoutSeconds(60);
        AiChat chat = aiModelService.createChat(
                behavior, options, de.mhus.vance.shared.llmusage.CallAttribution.ofService(TENANT, PROJECT, "_qa"));
        return chat.chatModel();
    }

    private void writeReport(Set<String> usedModels, List<String> unavailable, List<Map<String, Object>> rows)
            throws Exception {
        long ambiguous = rows.stream().filter(r -> (int) r.get("distinct") >= 2).count();
        StringBuilder md = new StringBuilder("# Tool-Surface Divergence (C)\n\n");
        md.append("Models: ").append(usedModels).append("\n");
        if (!unavailable.isEmpty())
            md.append("Unavailable: ").append(unavailable).append("\n");
        md.append("\n**")
                .append(ambiguous)
                .append("/")
                .append(rows.size())
                .append(" intents had divergence ≥ 2 distinct tool choices.**\n\n");
        for (Map<String, Object> r : rows) {
            md.append("### divergence=")
                    .append(r.get("distinct"))
                    .append("  —  ")
                    .append(r.get("intent"))
                    .append("\n");
            md.append("_targets: ").append(r.get("targets")).append("_\n");
            @SuppressWarnings("unchecked")
            Map<String, String> ch = (Map<String, String>) r.get("choices");
            ch.forEach((model, tool) ->
                    md.append("- ").append(model).append(": `").append(tool).append("`\n"));
            List<?> hall = (List<?>) r.get("hallucinated");
            if (!hall.isEmpty()) md.append("- ⚠ not in catalog: ").append(hall).append("\n");
            md.append("\n");
        }
        Path outDir = Path.of("target", "tool-surface");
        Files.createDirectories(outDir);
        Files.writeString(outDir.resolve("tool-surface-divergence.md"), md.toString());
        Files.writeString(
                outDir.resolve("tool-surface-divergence.json"),
                json.writerWithDefaultPrettyPrinter().writeValueAsString(rows));
        System.out.println("[tool-divergence] models=" + usedModels + "  ambiguous=" + ambiguous + "/" + rows.size()
                + " -> " + outDir.resolve("tool-surface-divergence.md").toAbsolutePath());
        System.out.println(md);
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
            // tolerate schema build failures
        }
        return List.of();
    }
}
