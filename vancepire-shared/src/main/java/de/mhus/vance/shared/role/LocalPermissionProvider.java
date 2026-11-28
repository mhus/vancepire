package de.mhus.vance.shared.role;

import de.mhus.vance.api.roles.ProjectRole;
import de.mhus.vance.api.roles.TenantRole;
import lombok.RequiredArgsConstructor;
import org.jspecify.annotations.Nullable;
import org.springframework.stereotype.Service;


/**
 * Where roles come from: tenant roles and project memberships as stored in
 * {@code role_assignments}. Vance owns the role model — the roles
 * ({@link TenantRole}, {@link ProjectRole}) and what each one permits
 * ({@code RoleTable}); this class only says <em>who holds which role</em>.
 *
 * <p>An unknown user holds {@link TenantRole#USER} and no project role. Lookups
 * are on the request hot path and cached by {@link RoleAssignmentService}, so a
 * revoked role may stay effective for that cache's TTL.
 */
@Service
@RequiredArgsConstructor
public class LocalPermissionProvider {

    private final RoleAssignmentService assignments;

    /** Tenant role of {@code username}; never {@code null}. */
    public TenantRole tenantRole(String tenantId, String username) {
        return assignments.tenantRoleOf(tenantId, username);
    }

    /**
     * Project role of {@code username} in {@code project}, {@code null} when it
     * is no member. The tenant role is <em>not</em> folded in here;
     * {@code RoleTable} combines both.
     */
    public @Nullable ProjectRole projectRole(String tenantId, String project, String username) {
        return assignments.projectRoleOf(tenantId, project, username);
    }
}
