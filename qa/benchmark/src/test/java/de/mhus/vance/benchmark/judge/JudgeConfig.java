package de.mhus.vance.benchmark.judge;

import org.jspecify.annotations.Nullable;

/**
 * Standalone configuration for the benchmark LLM judge — independent of
 * the brain's settings cascade so the model being benchmarked never
 * judges itself.
 *
 * <p>Loaded from a YAML file pointed to by the
 * {@code VANCE_JUDGE_SETTINGS_FILE} environment variable (default:
 * {@code confidential/init-settings-judge.yaml}). The file is read
 * DIRECTLY — not registered in {@code SettingService} — so the judge
 * stays fully decoupled from per-tenant configuration even when the
 * tested worker model and the judge model use the same provider.
 *
 * <p>Expected YAML shape (flat — not the typed {@code SettingDocument}
 * wrapper that {@code init-settings.yaml} uses):
 *
 * <pre>
 * provider: anthropic              # one of: openai, anthropic, gemini, ollama
 * model: claude-sonnet-4-5         # provider-specific model name
 * apiKey: sk-ant-...               # secret — file is gitignored under confidential/
 * baseUrl: https://...             # optional; openai-compat endpoints (cortecs, openrouter, …)
 * temperature: 0.0                 # optional; default 0.0 for deterministic verdicts
 * reasoningEffort: max             # optional; openai-compat reasoning models
 * label: glm-5.3-nvfp4            # optional; report identity — names the model
 *                                  # that actually answers when the wire model
 *                                  # is a gateway alias (slug + report rows)
 * </pre>
 */
public record JudgeConfig(
        String provider,
        String model,
        String apiKey,
        @Nullable String baseUrl,
        double temperature,
        @Nullable String reasoningEffort,
        @Nullable String label) {

    public String slug() {
        // The report identity is the label when set — a gateway alias
        // ('coding-pro') names the route, not the model, and the
        // benchmark matrix must compare models, not infrastructure.
        String identity = label == null || label.isBlank() ? provider + "-" + model : label;
        return identity.toLowerCase().replaceAll("[^a-z0-9._-]+", "-");
    }
}
