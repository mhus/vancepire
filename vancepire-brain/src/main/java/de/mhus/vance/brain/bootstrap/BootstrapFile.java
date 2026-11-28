package de.mhus.vance.brain.bootstrap;

import java.util.List;
import java.util.Map;
import org.jspecify.annotations.Nullable;

/**
 * Parsed form of the bootstrap file ({@code vance.bootstrap.file}): what has to
 * exist in an empty database before anybody can log in. Read by
 * {@link BootstrapFileParser}, applied by {@link BootstrapFileLoader}.
 */
record BootstrapFile(List<Tenant> tenants) {

    /**
     * @param settings settings of the tenant, key to {@code {type, value, description}}
     * @param tenantKeysFile where to write the tenant's public signing keys for its runner
     */
    record Tenant(
            String name,
            @Nullable String title,
            @Nullable Admin admin,
            Map<String, Map<?, ?>> settings,
            @Nullable Runner runner,
            @Nullable String tenantKeysFile,
            List<Project> projects) {}

    /**
     * The first account of a tenant. Exactly one of {@code password} and
     * {@code passwordEnv} is set.
     *
     * @param resetPassword overwrite the password of an existing account (locked out)
     */
    record Admin(
            String username,
            @Nullable String title,
            @Nullable String email,
            @Nullable String password,
            @Nullable String passwordEnv,
            boolean resetPassword) {}

    record Project(
            String name, @Nullable String title, @Nullable Runner runner) {}

    /** A runner registration. Exactly one of {@code recipient} and {@code recipientFile} is set. */
    record Runner(
            String id,
            String url,
            @Nullable String recipient,
            @Nullable String recipientFile) {}
}
