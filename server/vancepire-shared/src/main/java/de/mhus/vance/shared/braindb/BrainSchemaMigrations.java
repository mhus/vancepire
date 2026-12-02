package de.mhus.vance.shared.braindb;

import de.mhus.vance.shared.schema.BaselineAnchorMigration;
import de.mhus.vance.shared.schema.SchemaMigrationSource;
import java.util.List;
import org.springframework.stereotype.Component;

/**
 * Every migration the brain's database needs, in ascending id order.
 *
 * <p><b>Why this package.</b> Not under {@code schema}: that package is the
 * machinery, the list belongs to one database.
 *
 * <p><b>Why here and not in the brain module.</b> A source belongs to a
 * <em>database</em>, and the collections a migration reshapes
 * ({@code DocumentDocument}, {@code SettingDocument}, …) are declared in
 * this module.
 *
 * <p>An addon with collections of its own is free to contribute a second
 * source; the service merges them and only requires ids to be unique.
 *
 * <p>The first entry is the anchor {@link BaselineAnchorMigration}: it does
 * nothing and exists so a database is "known" before the first real migration
 * ships — see its class comment.
 *
 * <p>Integrity — unique, ascending, instantiable — is asserted by
 * {@code SchemaMigrationRegistryTest}, not re-checked on every boot.
 */
@Component
public class BrainSchemaMigrations implements SchemaMigrationSource {

    private static final List<Registered> MIGRATIONS =
            List.of(new Registered("2026-11-27_001", BaselineAnchorMigration.class));

    @Override
    public List<Registered> migrations() {
        return MIGRATIONS;
    }

    @Override
    public String sourceName() {
        return "brain";
    }
}
