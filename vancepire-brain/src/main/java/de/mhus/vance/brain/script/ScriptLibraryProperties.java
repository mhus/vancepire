package de.mhus.vance.brain.script;

import lombok.Data;
import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * {@code vance.script.libraries.*} — where the packages named by a script's {@code @requires} live.
 * The store is the brain's own and has nothing to do with a project's files: scripts run in the
 * brain's GraalJS, so their {@code node_modules} sit next to it.
 */
@Data
@ConfigurationProperties(prefix = "vance.script.libraries")
public class ScriptLibraryProperties {

    /** Filesystem root; one folder per tenant and project below it. */
    private String root = System.getProperty("user.home") + "/.vancepire/script-libraries";

    /** Volume fill above which a create logs a warning. */
    private int softLimitPercent = 80;

    /** Volume fill above which a create is refused. */
    private int hardLimitPercent = 95;

    /** npm binary. Operator config only. */
    private String npmPath = "npm";

    /** Registry passed on every npm command line; a {@code .npmrc} in the folder cannot redirect it. */
    private String registry = "https://registry.npmjs.org/";

    /** Upper bound for one library folder's {@code node_modules}; an install that exceeds it is rolled back. */
    private long maxBytes = 512L * 1024 * 1024;
}
