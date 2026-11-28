package de.mhus.vance.aitest;

import java.util.List;
import java.util.regex.Pattern;
import org.jspecify.annotations.Nullable;

/**
 * Recipe-shape heuristic shared between {@link HasenbratenAiTest} and
 * {@link HasenbratenEddieTest}. Hardens both tests against the
 * "grün aber leer" failure mode where a reply hits a couple of marker
 * keywords but isn't actually a usable recipe — refusal phrasing,
 * wrong dish, generic prose without amounts, or a half-sentence.
 *
 * <p>Hasenbraten-specific on purpose. A reply qualifies when:
 * <ul>
 *   <li>it does not contain a refusal phrase;</li>
 *   <li>it mentions hase or kaninchen at least once (subject);</li>
 *   <li>it mentions at least 2 cooking-process keywords (zutaten,
 *       zubereitung, braten, schmoren, …);</li>
 *   <li>it has at least one structure marker — an amount with a unit
 *       ("250 g …", "2 EL …") OR a list/step bullet at the start of a
 *       line ("- …", "1. …", "Schritt 1 …");</li>
 *   <li>it has at least 60 words.</li>
 * </ul>
 *
 * <p>{@link #recipeShortcoming} returns {@code null} when all checks
 * pass; otherwise a human-readable explanation of the first failure,
 * which the calling test surfaces in its assertion message so a
 * developer immediately sees <em>why</em> a reply didn't qualify.
 */
final class HasenbratenRecipeHeuristic {

    /** Test-subject markers — at least one MUST appear. */
    static final List<String> SUBJECT_MARKERS = List.of(
            "hase", "kaninchen");

    /** Cooking-process markers — at least two must appear. */
    static final List<String> PROCESS_MARKERS = List.of(
            "zutaten", "ingredient", "zubereitung", "schmor", "braten",
            "rotwein", "buttermilch", "wacholder", "marinade", "anbraten",
            "schmoren");

    /** Recipe-domain extras on top of the generic
     *  {@link LlmReplyAssertions#REFUSAL_MARKERS} — a "konnte kein
     *  rezept finden" reply isn't strictly a refusal but the test
     *  treats it the same. */
    static final List<String> RECIPE_REFUSAL_MARKERS = List.of(
            "konnte kein rezept",
            "konnte kein rezept finden",
            "habe kein rezept");

    /** "250 g Butter", "2 EL Salz", "1,4 kg" — DE/EN units. */
    static final Pattern AMOUNT_PATTERN = Pattern.compile(
            "\\b\\d+(?:[.,]\\d+)?\\s*(?:g|kg|mg|ml|cl|l|TL|EL|Stk|Stück|"
                    + "Prise|Bund|cm|Pfund|tsp|tbsp|cup|cups|oz|lb)\\b",
            Pattern.CASE_INSENSITIVE);

    /** "- " / "* " / "• " / "1. " / "Schritt 1 " at line start. */
    static final Pattern LIST_LINE_PATTERN = Pattern.compile(
            "(?m)^\\s*(?:[-*•]\\s|\\d+\\.\\s|Schritt\\s+\\d)",
            Pattern.CASE_INSENSITIVE);

    /** ~ a real, multi-step recipe rather than a one-liner. */
    static final int MIN_WORD_COUNT = 60;

    private HasenbratenRecipeHeuristic() {}

    /**
     * @return {@code null} when the reply qualifies as a real recipe;
     *         otherwise an explanation of the first failed check.
     */
    static @Nullable String recipeShortcoming(@Nullable String content) {
        if (content == null || content.isBlank()) {
            return "reply is empty";
        }
        // Generic refusal markers (i cannot help, leider kann ich, …).
        String genericRefusal = LlmReplyAssertions.refusalShortcoming(content);
        if (genericRefusal != null) {
            return "reply is a refusal — " + genericRefusal;
        }
        // Recipe-specific refusal phrasing on top of the generic set.
        String lower = content.toLowerCase();
        for (String m : RECIPE_REFUSAL_MARKERS) {
            if (lower.contains(m)) {
                return "reply is a recipe-specific refusal — contains '" + m + "'";
            }
        }
        boolean hasSubject = false;
        for (String s : SUBJECT_MARKERS) {
            if (lower.contains(s)) { hasSubject = true; break; }
        }
        if (!hasSubject) {
            return "no subject marker (hase/kaninchen) in reply";
        }
        int processHits = 0;
        for (String p : PROCESS_MARKERS) {
            if (lower.contains(p)) processHits++;
        }
        if (processHits < 2) {
            return "only " + processHits + " process markers (need ≥ 2 of "
                    + PROCESS_MARKERS + ")";
        }
        boolean hasStructure =
                AMOUNT_PATTERN.matcher(content).find()
                        || LIST_LINE_PATTERN.matcher(content).find();
        if (!hasStructure) {
            return "no recipe structure — neither amount-with-unit "
                    + "(\"250 g …\", \"2 EL …\") nor list/step markers "
                    + "at line start";
        }
        int wordCount = LlmReplyAssertions.wordCount(content);
        if (wordCount < MIN_WORD_COUNT) {
            return "only " + wordCount + " words (need ≥ " + MIN_WORD_COUNT + ")";
        }
        return null;
    }

    /** Convenience wrapper: {@code true} ⇔ {@link #recipeShortcoming}
     *  returns {@code null}. */
    static boolean looksLikeRecipe(@Nullable String content) {
        return recipeShortcoming(content) == null;
    }

    /**
     * Lightweight refusal-only check — used where we want to flag a
     * refusal without applying the full recipe heuristic (e.g. an
     * inbox announcement that happens to mention "Hasenbraten" but
     * apologises for not finding anything).
     */
    static @Nullable String refusalShortcoming(@Nullable String content) {
        return LlmReplyAssertions.refusalShortcoming(content);
    }
}
