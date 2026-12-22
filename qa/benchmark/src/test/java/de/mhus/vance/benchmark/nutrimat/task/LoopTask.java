package de.mhus.vance.benchmark.nutrimat.task;

import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.function.Predicate;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import org.jspecify.annotations.Nullable;

/**
 * One task of the comparison lane: the documents to seed into a fresh project,
 * the order given to the worker, and the mechanical check of its answer.
 *
 * @param id        stable name of the task
 * @param order     the task text, ending with the required answer format
 * @param documents path to content, seeded before the worker starts
 * @param solution  the expected answer as it follows the {@code ANSWER:} marker
 * @param correct   accepts the text following the {@code ANSWER:} marker
 */
public record LoopTask(
        String id, String order, Map<String, String> documents, String solution, Predicate<String> correct) {

    private static final Pattern ANSWER_LINE = Pattern.compile("(?im)^[\\s>*_#`-]*ANSWER\\s*[*_`]*\\s*:(.*)$");

    /** The outcome of a check, with what was read from the reply. */
    public record Verdict(boolean solved, String detail) {}

    public Verdict check(String reply) {
        String answer = answerOf(reply);
        if (answer == null) return new Verdict(false, "no ANSWER line");
        boolean solved = correct.test(answer);
        return new Verdict(solved, solved ? "correct" : "wrong: " + answer + " (expected " + solution + ")");
    }

    /** The text after the last {@code ANSWER:} marker, Markdown emphasis stripped. */
    static @Nullable String answerOf(String reply) {
        Matcher matcher = ANSWER_LINE.matcher(reply);
        String answer = null;
        while (matcher.find()) {
            answer = matcher.group(1).replaceAll("[*`]", "").strip();
        }
        return answer;
    }

    /** Comma separated names as a set, order and case ignored. */
    static Set<String> names(String answer) {
        return Arrays.stream(answer.split("[,;]"))
                .map(name -> name.strip().toLowerCase(Locale.ROOT))
                .filter(name -> !name.isEmpty())
                .collect(Collectors.toSet());
    }

    static Map<String, String> ordered() {
        return new LinkedHashMap<>();
    }

    static List<String> fields(String answer) {
        return Arrays.stream(answer.split("\\|")).map(String::strip).toList();
    }
}
