package de.mhus.vance.benchmark.result;

import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

/**
 * Marks a method as a benchmark case and supplies the capability bucket it
 * belongs to. The {@link BenchmarkExtension} groups results by capability
 * in the markdown report so cross-model comparisons read by topic.
 *
 * <p>Capability examples: {@code "document-kinds"}, {@code "script"},
 * {@code "tool-use"}, {@code "settings-cascade"}. Keep capability slugs
 * short and stable — they appear as section headings in the report and
 * users will reference them when filtering historical reports.
 */
@Target(ElementType.METHOD)
@Retention(RetentionPolicy.RUNTIME)
public @interface BenchmarkCase {

    /** Capability group this test belongs to (e.g. "document-kinds"). */
    String capability();
}
