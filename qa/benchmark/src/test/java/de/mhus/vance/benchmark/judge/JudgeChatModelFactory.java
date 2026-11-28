package de.mhus.vance.benchmark.judge;

import dev.langchain4j.model.anthropic.AnthropicChatModel;
import dev.langchain4j.model.chat.ChatModel;
import dev.langchain4j.model.googleai.GoogleAiGeminiChatModel;
import dev.langchain4j.model.ollama.OllamaChatModel;
import dev.langchain4j.model.openai.OpenAiChatModel;
import java.time.Duration;

/**
 * Builds a langchain4j {@link ChatModel} from a {@link JudgeConfig}.
 * One factory method per supported provider — no provider-discovery
 * magic, the YAML's {@code provider} field maps 1:1 to a branch.
 *
 * <p>Supported providers (v1):
 *
 * <ul>
 *   <li>{@code openai} — {@code OpenAiChatModel}. Accepts {@code baseUrl}
 *       override so OpenAI-compat endpoints (cortecs, openrouter,
 *       deepseek native) work without a separate provider entry.</li>
 *   <li>{@code anthropic} — {@code AnthropicChatModel} from
 *       {@code langchain4j-anthropic}. No prompt-caching (judge runs
 *       are short, caching not worth the integration cost).</li>
 *   <li>{@code gemini} — {@code GoogleAiGeminiChatModel}.</li>
 *   <li>{@code ollama} — {@code OllamaChatModel}, local model. {@code
 *       baseUrl} must be set (no sensible default URL).</li>
 * </ul>
 */
public final class JudgeChatModelFactory {

    private JudgeChatModelFactory() {}

    public static ChatModel build(JudgeConfig cfg) {
        return switch (cfg.provider().toLowerCase()) {
            case "openai" -> openAi(cfg);
            case "anthropic" -> anthropic(cfg);
            case "gemini", "google-ai-gemini" -> gemini(cfg);
            case "ollama" -> ollama(cfg);
            default ->
                throw new IllegalStateException("Unsupported benchmark judge provider: '" + cfg.provider() + "'. "
                        + "Supported: openai, anthropic, gemini, ollama.");
        };
    }

    private static ChatModel openAi(JudgeConfig cfg) {
        OpenAiChatModel.OpenAiChatModelBuilder b = OpenAiChatModel.builder()
                .apiKey(cfg.apiKey())
                .modelName(cfg.model())
                .temperature(cfg.temperature())
                .timeout(Duration.ofSeconds(120));
        if (cfg.baseUrl() != null) {
            b.baseUrl(cfg.baseUrl());
        }
        if (cfg.reasoningEffort() != null) {
            // Reasoning models on the OpenAI-compat wire accept an effort
            // hint; non-reasoning models reject it, so it stays opt-in per
            // judge config. The special value "none" disables reasoning
            // where a provider supports turning it off explicitly.
            b.reasoningEffort(cfg.reasoningEffort());
        }
        return b.build();
    }

    private static ChatModel anthropic(JudgeConfig cfg) {
        AnthropicChatModel.AnthropicChatModelBuilder b = AnthropicChatModel.builder()
                .apiKey(cfg.apiKey())
                .modelName(cfg.model())
                .temperature(cfg.temperature())
                .timeout(Duration.ofSeconds(120))
                // Sensible default — bench-judge replies are short JSON.
                .maxTokens(1024);
        if (cfg.baseUrl() != null) {
            b.baseUrl(cfg.baseUrl());
        }
        return b.build();
    }

    private static ChatModel gemini(JudgeConfig cfg) {
        GoogleAiGeminiChatModel.GoogleAiGeminiChatModelBuilder b = GoogleAiGeminiChatModel.builder()
                .apiKey(cfg.apiKey())
                .modelName(cfg.model())
                .temperature(cfg.temperature())
                .timeout(Duration.ofSeconds(120));
        return b.build();
    }

    private static ChatModel ollama(JudgeConfig cfg) {
        if (cfg.baseUrl() == null || cfg.baseUrl().isBlank()) {
            throw new IllegalStateException("Ollama judge requires baseUrl (e.g. http://localhost:11434).");
        }
        return OllamaChatModel.builder()
                .baseUrl(cfg.baseUrl())
                .modelName(cfg.model())
                .temperature(cfg.temperature())
                .timeout(Duration.ofSeconds(180))
                .build();
    }
}
