package de.mhus.vance.shared.permission;

import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import de.mhus.vance.api.roles.ProjectRole;
import de.mhus.vance.api.roles.TenantRole;
import de.mhus.vance.shared.role.LocalPermissionProvider;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/** Roles set per user / per (project, user) for a test. Unknown users are USER, non-members have no role. */
final class FakeRoles {

    private final Map<String, TenantRole> tenantRoles = new HashMap<>();
    private final Map<String, ProjectRole> projectRoles = new HashMap<>();
    private boolean failing;

    FakeRoles tenant(String user, TenantRole role) {
        tenantRoles.put(user, role);
        return this;
    }

    FakeRoles member(String project, String user, ProjectRole role) {
        projectRoles.put(project + '\0' + user, role);
        return this;
    }

    /** The role store cannot be read. */
    FakeRoles failing() {
        this.failing = true;
        return this;
    }

    /** A service in which nobody is in any team. */
    PermissionService service() {
        LocalPermissionProvider roles = mock(LocalPermissionProvider.class);
        when(roles.tenantRole(anyString(), anyString())).thenAnswer(inv -> {
            requireReadable();
            return tenantRoles.getOrDefault(inv.<String>getArgument(1), TenantRole.USER);
        });
        when(roles.projectRole(anyString(), anyString(), anyString())).thenAnswer(inv -> {
            requireReadable();
            return projectRoles.get(inv.<String>getArgument(1) + '\0' + inv.<String>getArgument(2));
        });
        return new PermissionService(roles, (tenantId, username) -> List.of());
    }

    private void requireReadable() {
        if (failing) {
            throw new IllegalStateException("role store unreachable");
        }
    }
}
