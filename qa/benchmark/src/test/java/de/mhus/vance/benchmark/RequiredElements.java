package de.mhus.vance.benchmark;

import java.util.ArrayList;
import java.util.List;
import java.util.regex.Pattern;

/**
 * The concrete things a prompt asked for, so a test can report "found 3
 * of 5" instead of a bare pass/fail.
 *
 * <p>Nearly every benchmark prompt names its own acceptance criteria —
 * four participants in a sequence diagram, five entries in a timeline,
 * four data points in a chart. Checking only that <em>a</em> diagram
 * appeared threw that away: a model that drew two of five states scored
 * the same as one that drew all five. Counting them needs no judge and
 * no model call, and it is the same check a human would run.
 *
 * <p>An element may be satisfied by any of several spellings —
 * {@link #any} exists because the prompts are German and the models
 * routinely answer with the English term (Warenkorb / Cart, Auswählen /
 * Select). Rejecting a correct English label would measure the
 * prompt language, not the capability.
 *
 * <p>Matching is case-insensitive and <b>word-bounded</b> at whichever
 * end of the token is alphanumeric. A plain substring test was wrong in
 * both directions: {@code Java} matched inside {@code JavaScript},
 * scoring a leaf that was never written, and {@code Go} matched inside
 * {@code good}. The boundary keeps punctuated tokens
 * ({@code Auth-Server}, {@code ORDER_LINE}) working, since the assertion
 * is only added where a word character actually sits.
 *
 * <p>Beyond the boundary it stays loose on purpose: this layer measures
 * coverage, and the shape of the artefact has already been established
 * by the stages that ran before it.
 */
final class RequiredElements {

    /** Each entry is one required element; the inner list holds its
     *  accepted spellings, the first of which is the label. */
    private final List<List<String>> elements;

    private RequiredElements(List<List<String>> elements) {
        this.elements = elements;
    }

    /** One element per token, each matched literally. */
    static RequiredElements of(String... tokens) {
        List<List<String>> out = new ArrayList<>();
        for (String t : tokens) {
            out.add(List.of(t));
        }
        return new RequiredElements(out);
    }

    /** Adds one element that any of {@code spellings} satisfies. The
     *  first spelling is used as the label in failure details. */
    RequiredElements any(String... spellings) {
        if (spellings.length == 0) {
            throw new IllegalArgumentException("an element needs at least one spelling");
        }
        List<List<String>> out = new ArrayList<>(elements);
        out.add(List.of(spellings));
        return new RequiredElements(out);
    }

    int size() {
        return elements.size();
    }

    int foundIn(String haystack) {
        return size() - missingIn(haystack).size();
    }

    List<String> missingIn(String haystack) {
        String text = haystack == null ? "" : haystack;
        List<String> missing = new ArrayList<>();
        for (List<String> spellings : elements) {
            boolean hit = false;
            for (String s : spellings) {
                if (pattern(s).matcher(text).find()) {
                    hit = true;
                    break;
                }
            }
            if (!hit) {
                missing.add(spellings.get(0));
            }
        }
        return missing;
    }

    /**
     * Case-insensitive pattern for one spelling, word-bounded at each end
     * that carries a letter or digit. Compiled per call — the bodies are
     * a few kB and a benchmark case runs once, so caching would buy
     * nothing and add state.
     */
    private static Pattern pattern(String spelling) {
        StringBuilder regex = new StringBuilder();
        if (!spelling.isEmpty() && Character.isLetterOrDigit(spelling.charAt(0))) {
            regex.append("\\b");
        }
        regex.append(Pattern.quote(spelling));
        if (!spelling.isEmpty()
                && Character.isLetterOrDigit(spelling.charAt(spelling.length() - 1))) {
            regex.append("\\b");
        }
        return Pattern.compile(regex.toString(),
                Pattern.CASE_INSENSITIVE | Pattern.UNICODE_CASE);
    }

    /** {@code "3/5 (missing: Cancelled, Delivered)"} for a check detail. */
    String describe(String haystack) {
        List<String> missing = missingIn(haystack);
        if (missing.isEmpty()) {
            return "all " + size() + " present";
        }
        return (size() - missing.size()) + "/" + size()
                + " (missing: " + String.join(", ", missing) + ")";
    }
}
