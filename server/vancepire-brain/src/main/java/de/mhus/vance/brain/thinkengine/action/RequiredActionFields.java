package de.mhus.vance.brain.thinkengine.action;

import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;
import org.jspecify.annotations.Nullable;

/**
 * Finds the fields an action cannot be carried out without. The action tool has one flat schema for all types,
 * so it can only demand {@code type} and {@code reason}; some models then leave the field the type needs empty,
 * or put the text into a neighbouring one. Sent back as a correction, they repair it.
 */
public final class RequiredActionFields {

    private RequiredActionFields() {}

    /**
     * The correction hint for {@code action}, or {@code null} when nothing is missing.
     *
     * @param required per action type the fields that must carry text or at least one entry
     */
    public static @Nullable String missing(EngineAction action, Map<String, List<String>> required) {
        List<String> absent = required.getOrDefault(action.type(), List.of()).stream()
                .filter(field -> isEmpty(action.params().get(field)))
                .toList();
        if (absent.isEmpty()) {
            return null;
        }
        String names = absent.stream().map(f -> "'" + f + "'").collect(Collectors.joining(" and "));
        return "Action '" + action.type() + "' was not carried out: " + names + " is missing or empty. Call the "
                + "action tool again with type '" + action.type() + "' and put the text into exactly " + names
                + " — no other field stands in for it.";
    }

    private static boolean isEmpty(@Nullable Object value) {
        if (value == null) return true;
        if (value instanceof String s) return s.isBlank();
        if (value instanceof Collection<?> c) return c.isEmpty();
        return false;
    }
}
