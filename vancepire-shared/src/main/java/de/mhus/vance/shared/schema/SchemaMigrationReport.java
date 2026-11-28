package de.mhus.vance.shared.schema;

import java.util.List;

/**
 * Outcome of one {@link SchemaMigrationService#runPending()} call.
 *
 * @param applied           ids applied by this process, in run order
 * @param declared          number of migrations this build knows
 * @param version           database version after the run — the highest applied
 *                          id, empty when nothing was ever applied
 * @param appliedElsewhere another server held the lock and had finished the pending
 *                          work by the time we looked again
 * @param baselined         the database carried no marker at all and was
 *                          stamped at the current version. Usually without
 *                          running anything; a registry line that sets
 *                          {@link SchemaMigrationSource.Registered#runOnBaseline()}
 *                          runs even here and then appears in {@link #applied}
 */
public record SchemaMigrationReport(
        List<String> applied,
        int declared,
        String version,
        boolean appliedElsewhere,
        boolean baselined) {

    /** Nothing to do — the database was already at the required version. */
    public boolean noop() {
        return applied.isEmpty() && !appliedElsewhere && !baselined;
    }
}
