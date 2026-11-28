package de.mhus.vance.shared.homes;

import lombok.Data;
import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * {@code vance.homes.*} — tunables for the per-scope home tree: the {@code HOME}
 * of the helper programs the brain itself starts (npm, ffmpeg, …). A tree of its
 * own, so nothing that walks or serves project content can reach it (see
 * {@code planning/home-isolation.md} §4).
 */
@Data
@ConfigurationProperties(prefix = "vance.homes")
public class HomesProperties {

    /** Root of the homes tree. */
    private String root = System.getProperty("user.home") + "/.vancepire/homes";

    /**
     * Coarse size guard per home directory, in bytes. {@code 0} disables the
     * check. A home holds tool caches (maven, npm, pip) as well as granted
     * credentials, and an agent that fills the server disk gets the server evicted —
     * so growth is accounted for, even though the budget is generous.
     */
    private long maxBytes = 2L * 1024 * 1024 * 1024;
}
