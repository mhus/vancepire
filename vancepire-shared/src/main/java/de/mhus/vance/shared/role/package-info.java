/**
 * Role storage and the permission layer's role source.
 *
 * <p>{@code role_assignments} holds which user has which role: tenant roles and
 * project memberships. {@link de.mhus.vance.shared.role.LocalPermissionProvider}
 * reads it for every permission check.
 *
 * <p>Changing roles goes through {@link
 * de.mhus.vance.shared.role.RoleAdministrationService}, which carries the
 * assignment rules (nobody assigns above their own role, the last tenant admin
 * stays, tenant roles only for persons). {@link
 * de.mhus.vance.shared.role.RoleBootstrap} seeds initial roles from trusted
 * code. See {@code specification/public/permission-system.md}.
 */
@NullMarked
package de.mhus.vance.shared.role;

import org.jspecify.annotations.NullMarked;
