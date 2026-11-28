package de.mhus.vance.shared.addon;

import org.jspecify.annotations.Nullable;

/**
 * Marker contract every Brain addon implements as a Spring bean, next to its
 * {@code @AutoConfiguration} entrypoint. The Insights tab lists these beans —
 * useful when comparing experiment runs — and shows the status an addon reports.
 */
public interface VanceAddon {

    /** Stable addon name. */
    String id();

    /** Human-readable label for the UI. Defaults to {@link #id()}. */
    default String displayName() {
        return id();
    }

    /**
     * Free-form runtime status, shown verbatim to the admin; {@code null} means
     * "nothing to report".
     */
    default @Nullable String status() {
        return null;
    }
}
