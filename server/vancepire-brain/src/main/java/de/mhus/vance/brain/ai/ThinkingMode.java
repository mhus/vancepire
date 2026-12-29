package de.mhus.vance.brain.ai;

import java.util.Locale;
import org.jspecify.annotations.Nullable;

/**
 * How a Claude model takes a requested {@link ThinkingLevel} on the Anthropic wire — set per model as
 * {@code thinkingMode:} in the model catalog or in {@code model-quirks.yaml}. The two forms exclude each other:
 * a model that knows only one answers the other with HTTP 400.
 */
public enum ThinkingMode {

    /**
     * {@code thinking: {type: adaptive}}, depth through {@code output_config.effort}. Every model from
     * Claude 4.6 on, and the default for names no rule knows.
     */
    ADAPTIVE,

    /** {@code thinking: {type: enabled, budget_tokens: N}}. Claude 4.5 and older. */
    BUDGET;

    /** Case-insensitive lookup; {@code null} for absent or unknown values. */
    public static @Nullable ThinkingMode fromYaml(@Nullable String raw) {
        if (raw == null) {
            return null;
        }
        return switch (raw.trim().toLowerCase(Locale.ROOT)) {
            case "adaptive" -> ADAPTIVE;
            case "budget" -> BUDGET;
            default -> null;
        };
    }
}
