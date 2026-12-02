package de.mhus.vance.shared.ursascheduler;

import java.time.Instant;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;
import org.springframework.data.annotation.Id;
import org.springframework.data.mongodb.core.index.CompoundIndex;
import org.springframework.data.mongodb.core.index.CompoundIndexes;
import org.springframework.data.mongodb.core.index.Indexed;
import org.springframework.data.mongodb.core.mapping.Document;

/**
 * When a scheduler fires next, readable without loading its project.
 *
 * <p><b>Derived, never authoritative.</b> The scheduler document is the truth;
 * this row is what {@link SchedulerWakeupService} computed from it. Anything
 * that makes the row wrong — a lost change event, a crash between fire and
 * update — is repaired by the cluster-wide reconcile, so no reader may treat a
 * missing row as "this scheduler does not exist".
 *
 * <p>One row per project-level scheduler. A scheduler that cannot fire (disabled,
 * a consumed one-shot, an invalid timezone, no {@code runAs}) has no row. A
 * scheduler inherited from {@code _tenant} has none either: it fires in the
 * projects that happen to be up and wakes none ({@code specification
 * cluster-project-management.md} §2.1).
 *
 * <p>The id is {@code tenant/project/name}. Tenant and project names cannot
 * contain a slash and the scheduler name is the last part, so the id parses
 * unambiguously; lookups by project go through the fields, never the id.
 */
@Document(collection = "scheduler_wakeups")
@CompoundIndexes({@CompoundIndex(name = "tenant_project_idx", def = "{ 'tenantId': 1, 'projectId': 1 }")})
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class SchedulerWakeupDocument {

    @Id
    private String id;

    private String tenantId;

    private String projectId;

    /** Scheduler name as in {@link ResolvedUrsaScheduler#name()}. */
    private String name;

    /** The next time the registered trigger fires. */
    @Indexed
    private Instant nextFireAt;

    private Instant updatedAt;

    public static String idOf(String tenantId, String projectId, String name) {
        return tenantId + "/" + projectId + "/" + name;
    }
}
