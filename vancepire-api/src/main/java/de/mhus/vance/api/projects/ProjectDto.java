package de.mhus.vance.api.projects;

import com.fasterxml.jackson.annotation.JsonInclude;
import de.mhus.vance.api.annotations.GenerateTypeScript;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;
import org.jspecify.annotations.Nullable;

/**
 * Full read view of a project for the admin editor — richer than the
 * list-friendly {@code ProjectSummary} (adds status, teams, claim metadata).
 */
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
@JsonInclude(JsonInclude.Include.NON_NULL)
@GenerateTypeScript("projects")
public class ProjectDto {

    private String name;

    private @Nullable String title;

    private @Nullable String projectGroupId;

    @Builder.Default
    private List<String> teamIds = new ArrayList<>();

    private boolean enabled;

    /**
     * Desired state — what somebody wants: {@code INIT} / {@code RUNNING} /
     * {@code IDLE} / {@code SUSPENDED} / {@code CLOSED}. {@code CLOSED} is what
     * the UI calls archived; {@code IDLE} is a project the system stopped and
     * any access wakes again.
     */
    private String status;

    /**
     * Actual state — what the server holding the project is doing right now:
     * {@code STOPPED} / {@code STARTING} / {@code RUNNING} / {@code STOPPING}.
     * {@code STOPPED} whenever no live lease backs the project, whatever was
     * last written.
     */
    private @Nullable String actualState;

    /**
     * Group an archived project returns to on unarchive; {@code null} when
     * it is not archived or was ungrouped.
     */
    private @Nullable String archivedFromGroupId;

    /**
     * {@code AUTO} / {@code EPHEMERAL} / {@code PERMANENT} / {@code HOMELESS} —
     * the operator override over {@link #ownerRequired}. {@code AUTO} means
     * "let the derived flag decide" and is the default for user projects.
     */
    private @Nullable String lifecycleType;

    /**
     * Derived: the project holds background work that has to keep running
     * without anyone asking for it, and therefore has to be kept on a live
     * server. Exactly two sources count — scheduler entries and hooks. Event
     * triggers do not (they are reactive: something else already woke the
     * project) and neither does kit provisioning (it happens once). Read-only
     * — it follows the documents, it is not set by hand.
     */
    private boolean ownerRequired;

    private @Nullable Instant createdAt;
}
