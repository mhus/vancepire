package de.mhus.vance.shared.project;

import de.mhus.vance.shared.runner.RunnerBinding;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;
import org.jspecify.annotations.Nullable;
import org.springframework.data.annotation.CreatedDate;
import org.springframework.data.annotation.Id;
import org.springframework.data.mongodb.core.index.CompoundIndex;
import org.springframework.data.mongodb.core.index.CompoundIndexes;
import org.springframework.data.mongodb.core.mapping.Document;

/**
 * Persistent project record, scoped to a tenant and optionally to a project
 * group.
 *
 * <p>{@code tenantId} references {@code TenantDocument.name};
 * {@code projectGroupId} (nullable) references
 * {@code ProjectGroupDocument.name}; {@code teamIds} reference
 * {@code TeamDocument.name}. Look-ups always use {@code name}, never the
 * Mongo id.
 */
@Document(collection = "projects")
@CompoundIndexes({
    @CompoundIndex(name = "tenant_name_idx", def = "{ 'tenantId': 1, 'name': 1 }", unique = true),
    // Backs the "which projects must run without being asked" scan at startup
    // and in the periodic round.
    @CompoundIndex(name = "owner_required_idx", def = "{ 'ownerRequired': 1, 'lifecycleType': 1, 'status': 1 }")
})
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class ProjectDocument {

    @Id
    private @Nullable String id;

    private String tenantId = "";

    private String name = "";

    private @Nullable String title;

    /** Optional group the project belongs to ({@code ProjectGroupDocument.name}). */
    private @Nullable String projectGroupId;

    /**
     * The group the project was in when it was archived — {@code close}
     * replaces {@link #projectGroupId} with the reserved {@code archived}
     * group, and this is the only record of where it came from. Read and
     * cleared by {@code ProjectService.reopen}; {@code null} on projects that
     * are not archived, were ungrouped, or were archived before the field
     * existed.
     */
    private @Nullable String archivedFromGroupId;

    /** Teams that have access to this project ({@code TeamDocument.name}). */
    @Builder.Default
    private List<String> teamIds = new ArrayList<>();

    @Builder.Default
    private boolean enabled = true;

    /**
     * Classification of the project. {@link ProjectKind#NORMAL} for user projects,
     * {@link ProjectKind#SYSTEM} for hidden/protected projects such as the per-user
     * Vance Hub (see {@code specification/vance-engine.md} §2).
     */
    @Builder.Default
    private ProjectKind kind = ProjectKind.NORMAL;

    /**
     * Desired state — {@link ProjectStatus}. {@code RUNNING} means "should be
     * live", not "is live": that is {@link #actualState}. Keeping the two apart
     * is what lets a restarted server bring back what should run.
     */
    @Builder.Default
    private ProjectStatus status = ProjectStatus.INIT;

    /**
     * Actual state — what this process is doing with the project. Reset to
     * {@code STOPPED} when the server starts, since nothing is loaded then.
     */
    @Builder.Default
    private ProjectActualState actualState = ProjectActualState.STOPPED;

    /**
     * Whether the project is started without being asked. The tenant project is
     * always {@link LifecycleType#HOMELESS}; every other project starts as
     * {@link LifecycleType#AUTO}, where {@link #ownerRequired} decides. NORMAL
     * projects can be pinned either way by an operator.
     */
    @Builder.Default
    private LifecycleType lifecycleType = LifecycleType.AUTO;

    /**
     * Derived: does this project hold background work that has to keep running
     * when nobody is looking? True when it carries scheduler entries or hooks —
     * and only those. Event triggers are reactive (something else already woke
     * the project) and kit provisioning happens once, so neither justifies
     * keeping a project loaded; the authority on that list is
     * {@code ProjectOwnerRequirementService.ACTIVATION_SOURCE_PREFIXES}.
     *
     * <p>Maintained by {@code ProjectOwnerRequirementService} from document
     * change events, written only when the value flips. Never set by hand —
     * the operator knob is {@link #lifecycleType}.
     *
     * <p><b>Derived, not declared, on purpose.</b> Its predecessor
     * {@code requiresOwnerPod} was set by engine lifecycle <em>listeners</em>,
     * which made it circular: the flag only existed while the project was
     * loaded, so a project had to be running to be recognised as needing to
     * run. Deriving it from the presence of <em>documents</em> has no such
     * loop — a scheduler document exists whether or not its scheduler is
     * registered anywhere.
     */
    @Builder.Default
    private boolean ownerRequired = false;

    @CreatedDate
    private @Nullable Instant createdAt;

    /**
     * This project's runner, overriding the tenant's. Operator-set only, see
     * {@link de.mhus.vance.shared.runner.RunnerBinding}.
     */
    private @Nullable RunnerBinding runner;
}
