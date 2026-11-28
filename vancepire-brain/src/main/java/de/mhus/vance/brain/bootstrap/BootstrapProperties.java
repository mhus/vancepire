package de.mhus.vance.brain.bootstrap;

import lombok.Data;
import org.jspecify.annotations.Nullable;
import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * {@code vance.bootstrap.*} — feature flags for the boot-time bootstrap.
 *
 * <p>By default nothing is seeded: an installation gets its tenant and admin
 * from the bootstrap file ({@link #file}). The Acme demo tenant with its
 * published passwords is for tests and demos and has to be switched on
 * ({@code VANCE_BOOTSTRAP_ACME=true}).
 */
@Data
@ConfigurationProperties(prefix = "vance.bootstrap")
public class BootstrapProperties {

    /**
     * Whether to seed the Acme demo tenant — users, project groups,
     * projects, demo documents, the {@code _tenant} system project, and
     * the {@code InitSettingsLoader}-driven LLM key import.
     * Idempotent when {@code true}; complete no-op when {@code false}.
     */
    private boolean acme = false;

    /**
     * Path of the bootstrap file (tenants, first admin, settings, runners), see
     * {@link BootstrapFileLoader}. Empty means none. A configured file that is
     * missing or invalid stops the start.
     */
    private @Nullable String file;
}
