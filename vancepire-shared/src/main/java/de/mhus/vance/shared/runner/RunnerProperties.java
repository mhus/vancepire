package de.mhus.vance.shared.runner;

import lombok.Data;
import org.jspecify.annotations.Nullable;
import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * {@code vance.runner.*} — the central runner configuration.
 *
 * <p>{@code vance.runner.fallback.*} names the one runner a single-server installation shares between
 * all tenants. It applies where neither the project nor its tenant has a registered runner
 * ({@link RunnerBindingService#resolve}). Calls to it are signed with the system tenant's key, not
 * the calling tenant's, so the shared runner is started with
 * {@code VANCE_RUNNER_TENANT=*} and that one key ({@code runner keys --system}).
 */
@Data
@ConfigurationProperties(prefix = "vance.runner")
public class RunnerProperties {

    /** The runner for everyone, or {@code null} when every runner is registered per tenant/project. */
    private @Nullable Fallback fallback;

    /** {@code vance.runner.fallback.*} — all three values or none. */
    @Data
    public static class Fallback {

        /** The runner's name; the audience of the tokens addressed to it. */
        private @Nullable String id;

        /** Base URL of the runner, {@code http(s)://host[:port]}. */
        private @Nullable String url;

        /** The runner's age public key ({@code age1…}), printed at its start. */
        private @Nullable String recipient;

        boolean isEmpty() {
            return blank(id) && blank(url) && blank(recipient);
        }

        private static boolean blank(@Nullable String value) {
            return value == null || value.isBlank();
        }
    }
}
