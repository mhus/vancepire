package de.mhus.vance.aitest.support;

import de.mhus.vance.api.roles.ProjectRole;
import de.mhus.vance.api.roles.TenantRole;
import de.mhus.vance.shared.role.LocalPermissionProvider;
import de.mhus.vance.shared.role.RoleAssignmentService;
import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Primary;

/**
 * Test-only roles for the ai-test brain context: everybody is TENANT_ADMIN and
 * project ADMIN everywhere.
 *
 * <p>These end-to-end tests exercise AI flows, not authorization, so the roles
 * get out of the way. The core's structural rules still run (a user never acts
 * across tenants) — only the roles are maximal. The bean is primary and so
 * replaces the stored roles.
 *
 * <p>Discovered via {@code META-INF/spring/...AutoConfiguration.imports} in
 * {@code src/test/resources}, so every {@code @SpringBootTest} picks it up
 * without a per-test import. A test that wants real enforcement excludes it
 * ({@code spring.autoconfigure.exclude}) and either runs on the stored roles
 * ({@code PermissionDenialE2ETest}) or supplies its own
 * ({@link AdminOnlyRoles}).
 */
@AutoConfiguration
public class AitestAllowAllPermissionConfig {

    @Bean
    @Primary
    public LocalPermissionProvider aitestAllowAllRoles(RoleAssignmentService assignments) {
        return new LocalPermissionProvider(assignments) {
            @Override
            public TenantRole tenantRole(String tenantId, String username) {
                return TenantRole.TENANT_ADMIN;
            }

            @Override
            public ProjectRole projectRole(String tenantId, String project, String username) {
                return ProjectRole.ADMIN;
            }
        };
    }
}
