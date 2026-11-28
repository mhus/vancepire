package de.mhus.vance.api.ursascheduler;

import com.fasterxml.jackson.annotation.JsonInclude;
import de.mhus.vance.api.annotations.GenerateTypeScript;
import java.time.Instant;
import java.util.List;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;
import org.jspecify.annotations.Nullable;

/**
 * Compact list-view entry for the scheduler list in the Web-UI and
 * the {@code scheduler_list} agent tool. Doesn't carry the YAML body.
 */
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
@JsonInclude(JsonInclude.Include.NON_NULL)
@GenerateTypeScript("scheduler")
public class SchedulerSummary {

    private String name;
    private @Nullable String description;
    private @Nullable String cron;
    private @Nullable String recipe;
    /** Workflow the scheduler starts instead of a recipe; {@code null} when it starts something else. */
    private @Nullable String workflow;

    private @Nullable String runAs;
    private boolean enabled;

    /**
     * {@code true} when the project has more active configs than the tenant's count quota allows and this one is
     * among the surplus: it is {@code enabled} as its author wrote it, but it does not run. The oldest configs
     * stay active. Only ever set for a project's own config, never for one inherited from the tenant.
     */
    private boolean overQuota;

    private SchedulerSource source;

    /** Default {@link LockMode#FULL} — see {@code specification/public/scheduler.md} §10b. */
    private @Nullable LockMode lockMode;
    /** The scheduler's tags; a scheduler made from a catalog trigger carries {@code catalog} and the trigger's {@code <service>/<trigger>}. */
    private @Nullable List<String> tags;

    /** Timestamp of the most recent {@code STARTED}/{@code COMPLETED}/{@code FAILED}/{@code SKIPPED} event. */
    private @Nullable Instant lastRunAt;

    /** Computed locally from the cron expression — not persisted. */
    private @Nullable Instant nextRunAt;
}
