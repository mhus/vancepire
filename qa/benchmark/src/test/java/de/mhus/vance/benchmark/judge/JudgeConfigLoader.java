package de.mhus.vance.benchmark.judge;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Iterator;
import java.util.Map;
import org.apache.commons.lang3.StringUtils;
import org.jspecify.annotations.Nullable;
import tools.jackson.databind.JsonNode;
import tools.jackson.dataformat.yaml.YAMLMapper;

/**
 * Reads a {@link JudgeConfig} from disk. Path resolution:
 *
 * <ol>
 *   <li>{@code VANCE_JUDGE_SETTINGS_FILE} env var (absolute or relative
 *       to the workbench root)</li>
 *   <li>Falls back to {@code confidential/init-settings-judge.yaml}
 *       resolved against the workbench root</li>
 * </ol>
 *
 * <p>Two file shapes are accepted so a user can simply copy an existing
 * {@code init-settings-*.yaml} (tenant-scoped) instead of authoring a
 * dedicated flat file from scratch:
 *
 * <h2>Flat</h2>
 * <pre>
 * provider: anthropic
 * model: claude-sonnet-4-5
 * apiKey: sk-ant-...
 * # baseUrl: https://...        (optional)
 * # temperature: 0.0            (optional)
 * </pre>
 *
 * <h2>Tenant-scoped (same shape as init-settings.yaml)</h2>
 * <pre>
 * acme:
 *   ai.default.provider:
 *     type: STRING
 *     value: gemini
 *   ai.default.model:
 *     type: STRING
 *     value: gemini-2.5-pro
 *   ai.provider.gemini.apiKey:
 *     type: PASSWORD
 *     value: AIza...
 * </pre>
 *
 * <p>In tenant-scoped mode the loader picks the first tenant block and
 * extracts {@code ai.default.provider}, {@code ai.default.model} and
 * the matching {@code ai.provider.<provider>.apiKey}. The
 * {@code ai.provider.<provider>.baseUrl} setting is honoured if present.
 *
 * <p>Fail-fast: any missing path, unreadable file, missing required
 * key, or unparseable YAML throws an {@link IllegalStateException} that
 * names the resolved path so the user can fix it without grepping.
 */
public final class JudgeConfigLoader {

    public static final String ENV_VAR = "VANCE_JUDGE_SETTINGS_FILE";
    public static final String DEFAULT_RELATIVE = "confidential/init-settings-judge.yaml";

    private JudgeConfigLoader() {}

    public static JudgeConfig load(Path workbenchRoot) {
        Path path = resolvePath(workbenchRoot);
        if (!Files.isRegularFile(path)) {
            throw new IllegalStateException("Benchmark judge config not found: " + path + "\n"
                    + "Either point " + ENV_VAR + " at an existing file or "
                    + "create " + DEFAULT_RELATIVE + " (gitignored).\n"
                    + "Expected YAML keys (flat): provider, model, apiKey, "
                    + "[baseUrl], [temperature]. The tenant-scoped "
                    + "init-settings format is also accepted.");
        }
        try {
            String yaml = Files.readString(path);
            JsonNode root = new YAMLMapper().readTree(yaml);
            JudgeConfig flat = tryParseFlat(root);
            if (flat != null) return flat;
            JudgeConfig scoped = tryParseTenantScoped(root, path);
            if (scoped != null) return scoped;
            throw new IllegalStateException("Benchmark judge config " + path + " could not be parsed in either "
                    + "flat ('provider:' at root) or tenant-scoped "
                    + "(init-settings format) shape. See "
                    + "confidential/init-settings-judge.yaml.dist for a "
                    + "minimal example.");
        } catch (IOException e) {
            throw new IllegalStateException("Benchmark judge config could not be read: " + path, e);
        }
    }

    // ─── Flat-format parser ─────────────────────────────────────────────

    private static @Nullable JudgeConfig tryParseFlat(JsonNode root) {
        JsonNode providerNode = root.path("provider");
        if (!providerNode.isString()) {
            return null;
        }
        String provider = providerNode.asString("");
        String model = root.path("model").asString("");
        String apiKey = root.path("apiKey").asString("");
        if (StringUtils.isAnyBlank(provider, model, apiKey)) {
            // Looks like a flat file but missing required keys. Caller
            // gets a precise message via the throw below.
            throw new IllegalStateException(
                    "Benchmark judge config (flat shape) is missing one of " + "provider/model/apiKey.");
        }
        String baseUrl = root.path("baseUrl").asString(null);
        double temperature = root.path("temperature").asDouble(0.0);
        String reasoningEffort = root.path("reasoningEffort").asString(null);
        String label = root.path("label").asString(null);
        return new JudgeConfig(
                provider,
                model,
                apiKey,
                StringUtils.isBlank(baseUrl) ? null : baseUrl,
                temperature,
                StringUtils.isBlank(reasoningEffort) ? null : reasoningEffort.trim(),
                StringUtils.isBlank(label) ? null : label.trim());
    }

    // ─── Tenant-scoped parser ───────────────────────────────────────────

    private static @Nullable JudgeConfig tryParseTenantScoped(JsonNode root, Path path) {
        if (!root.isObject() || !root.properties().iterator().hasNext()) {
            return null;
        }
        // First object-valued top-level entry is the tenant scope.
        Iterator<Map.Entry<String, JsonNode>> it = root.properties().iterator();
        Map.Entry<String, JsonNode> tenantEntry = it.next();
        JsonNode tenantNode = tenantEntry.getValue();
        if (!tenantNode.isObject()) {
            return null;
        }

        String provider = settingValue(tenantNode, "ai.default.provider");
        String model = settingValue(tenantNode, "ai.default.model");
        if (StringUtils.isAnyBlank(provider, model)) {
            // Not tenant-scoped (or malformed) — let the outer caller
            // fall back to flat / final error.
            return null;
        }
        String apiKey = settingValue(tenantNode, "ai.provider." + provider + ".apiKey");
        if (StringUtils.isBlank(apiKey)) {
            throw new IllegalStateException("Benchmark judge config " + path + " has no "
                    + "ai.provider." + provider + ".apiKey for the "
                    + "configured provider '" + provider + "'.");
        }
        String baseUrl = settingValue(tenantNode, "ai.provider." + provider + ".baseUrl");
        String reasoningEffort = settingValue(tenantNode, "ai.provider." + provider + ".reasoningEffort");
        String label = settingValue(tenantNode, "ai.provider." + provider + ".label");
        return new JudgeConfig(
                provider,
                model,
                apiKey,
                StringUtils.isBlank(baseUrl) ? null : baseUrl,
                0.0,
                StringUtils.isBlank(reasoningEffort) ? null : reasoningEffort.trim(),
                StringUtils.isBlank(label) ? null : label.trim());
    }

    /**
     * Reads a single value out of the typed-setting shape
     * {@code <key>: { type: STRING|..., value: <string> }}. Returns
     * {@code null} (rendered as blank by the caller) when the key is
     * absent or holds no value.
     */
    private static String settingValue(JsonNode tenantNode, String key) {
        JsonNode n = tenantNode.path(key);
        if (n.isMissingNode() || n.isNull()) {
            return "";
        }
        // Tolerate both the typed form ({type, value}) and a bare
        // string at the key, just to keep the loader robust.
        if (n.isString()) {
            return n.asString("");
        }
        return n.path("value").asString("");
    }

    // ─── Path resolution ────────────────────────────────────────────────

    private static Path resolvePath(Path workbenchRoot) {
        String env = System.getenv(ENV_VAR);
        if (env != null && !env.isBlank()) {
            Path p = Path.of(env);
            return p.isAbsolute() ? p : workbenchRoot.resolve(p);
        }
        return workbenchRoot.resolve(DEFAULT_RELATIVE);
    }

    public static Path defaultPath(Path workbenchRoot) {
        return resolvePath(workbenchRoot);
    }

    public static JudgeConfig loadDefault() {
        return load(locateWorkbenchRoot());
    }

    private static Path locateWorkbenchRoot() {
        Path candidate = Path.of("").toAbsolutePath();
        for (int i = 0; i < 8 && candidate != null; i++) {
            if (Files.isDirectory(candidate.resolve("qa")) && Files.isRegularFile(candidate.resolve("pnpm-workspace.yaml"))) {
                return candidate;
            }
            candidate = candidate.getParent();
        }
        throw new IllegalStateException("Could not locate workbench root from CWD "
                + Path.of("").toAbsolutePath()
                + " — expected a directory containing qa/ and pnpm-workspace.yaml");
    }
}
