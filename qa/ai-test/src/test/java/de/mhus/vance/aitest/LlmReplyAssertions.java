package de.mhus.vance.aitest;

import java.util.List;
import org.jspecify.annotations.Nullable;

/**
 * Generic LLM-reply assertion helpers shared across ai-tests. The
 * single responsibility is to pin "real reply, not an empty pass" —
 * the very "grün aber leer" failure mode the strengthening pass is
 * hardening against.
 *
 * <p>Two kinds of checks:
 *
 * <ul>
 *   <li>{@link #refusalShortcoming(String)} — returns a reason when
 *       the reply contains refusal phrasing (DE/EN), {@code null}
 *       otherwise. Use this for any user-facing reply that should
 *       carry a substantive answer.</li>
 *   <li>{@link #substantiveShortcoming(String, int)} — returns a
 *       reason when the reply is empty, blank, refusal-shaped, or
 *       below the requested word floor.</li>
 * </ul>
 *
 * <p>Domain-specific heuristics (e.g. recipe-shape) belong in their
 * own helpers (see {@link HasenbratenRecipeHeuristic}); they can
 * delegate the refusal/length parts here so the markers stay in one
 * place.
 */
final class LlmReplyAssertions {

    /**
     * Phrases that signal the LLM declined the task — DE + EN. Curated
     * to be specific enough to avoid false positives in regular replies
     * (e.g. "I cannot stress enough …" doesn't match "i cannot help").
     */
    static final List<String> REFUSAL_MARKERS = List.of(
            "i cannot help",
            "i can't help",
            "i'm sorry, but i",
            "i am sorry, but i",
            "as an ai",
            "as a large language model",
            "i don't have access",
            "i do not have access",
            "i'm not able to",
            "i am not able to",
            "leider kann ich",
            "leider habe ich kein",
            "leider habe ich keine",
            "kann ich ihnen nicht",
            "kann ich leider nicht",
            "ich kann ihnen leider",
            "ich kann leider nicht",
            "es tut mir leid, aber");

    private LlmReplyAssertions() {}

    /**
     * @return {@code null} when the reply contains no refusal marker;
     *         otherwise a human-readable reason naming the matched
     *         phrase. Suitable for AssertJ {@code .as(...)} messages.
     */
    static @Nullable String refusalShortcoming(@Nullable String content) {
        if (content == null) return null;
        String lower = content.toLowerCase();
        for (String marker : REFUSAL_MARKERS) {
            if (lower.contains(marker)) {
                return "contains refusal phrase '" + marker + "'";
            }
        }
        return null;
    }

    /**
     * Strict "this is a real, useful reply" check. Returns
     * {@code null} when the reply qualifies; otherwise the first
     * failed condition in this order:
     * <ol>
     *   <li>not empty / blank;</li>
     *   <li>not a refusal;</li>
     *   <li>at least {@code minWords} words.</li>
     * </ol>
     *
     * @param minWords floor on the whitespace-split word count.
     */
    static @Nullable String substantiveShortcoming(
            @Nullable String content, int minWords) {
        if (content == null || content.isBlank()) {
            return "reply is empty";
        }
        String refusal = refusalShortcoming(content);
        if (refusal != null) {
            return "reply is a refusal — " + refusal;
        }
        int words = wordCount(content);
        if (words < minWords) {
            return "only " + words + " words (need ≥ " + minWords + ")";
        }
        return null;
    }

    /** Whitespace-split word count; trims first so a leading newline
     *  doesn't add a phantom word. Empty/blank → 0. */
    static int wordCount(@Nullable String content) {
        if (content == null) return 0;
        String trimmed = content.trim();
        if (trimmed.isEmpty()) return 0;
        return trimmed.split("\\s+").length;
    }

    /** {@code true} ⇔ the lower-cased reply contains any of the markers. */
    static boolean containsAny(@Nullable String content, List<String> markers) {
        if (content == null) return false;
        String lower = content.toLowerCase();
        for (String m : markers) {
            if (lower.contains(m.toLowerCase())) return true;
        }
        return false;
    }

    /**
     * @return {@code null} if the reply mentions at least one of the
     *         expected topic markers; otherwise a reason listing the
     *         markers that should have appeared.
     */
    static @Nullable String missingTopicShortcoming(
            @Nullable String content, List<String> topicMarkers) {
        if (content == null || content.isBlank()) return "reply is empty";
        if (containsAny(content, topicMarkers)) return null;
        return "reply does not mention any of the expected topic markers "
                + topicMarkers;
    }
}
