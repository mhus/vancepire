package de.mhus.vance.aitest.support;

import de.mhus.vance.api.roles.ProjectRole;
import de.mhus.vance.api.roles.TenantRole;
import de.mhus.vance.shared.role.LocalPermissionProvider;
import de.mhus.vance.shared.role.RoleAssignmentService;

/**
 * Roles for contexts that need a 403 to be possible: {@code adminUser} holds
 * everything, everybody else may work in every project but administers nothing.
 */
public final class AdminOnlyRoles extends LocalPermissionProvider {

    private final String adminUser;

    public AdminOnlyRoles(RoleAssignmentService assignments, String adminUser) {
        super(assignments);
        this.adminUser = adminUser;
    }

    @Override
    public TenantRole tenantRole(String tenantId, String username) {
        return adminUser.equals(username) ? TenantRole.TENANT_ADMIN : TenantRole.CREATOR;
    }

    @Override
    public ProjectRole projectRole(String tenantId, String project, String username) {
        return adminUser.equals(username) ? ProjectRole.ADMIN : ProjectRole.MEMBER;
    }
}
