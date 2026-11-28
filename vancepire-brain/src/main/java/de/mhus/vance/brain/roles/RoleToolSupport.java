package de.mhus.vance.brain.roles;

import de.mhus.vance.api.roles.ProjectRole;
import de.mhus.vance.api.roles.RoleScopeType;
import de.mhus.vance.api.roles.TenantRole;
import de.mhus.vance.shared.role.request.RoleRequestService;
import de.mhus.vance.toolpack.ToolException;
import de.mhus.vance.toolpack.ToolInvocationContext;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import org.jspecify.annotations.Nullable;

/** Parameter parsing shared by the {@code role_*} tools. */
final class RoleToolSupport {

    private RoleToolSupport() {}

    static RoleScopeType scopeType(Map<String, Object> params) {
        return parseEnum(RoleScopeType.class, req(params, "scopeType"), "scopeType");
    }

    /** Effective scope id — a TENANT scope is keyed on the tenant itself, PROJECT defaults to the current one. */
    static String scopeId(RoleScopeType scopeType, ToolInvocationContext ctx, Map<String, Object> params) {
        if (scopeType == RoleScopeType.TENANT) {
            return ctx.tenantId();
        }
        String p = str(params, "scopeId");
        if (p == null || p.isBlank()) {
            p = ctx.projectId();
        }
        if (p == null || p.isBlank()) {
            throw new ToolException("'scopeId' (project) is required for a PROJECT scope");
        }
        return p;
    }

    /** The role change a grant names: a tenant role or a project membership of a user. */
    static RoleRequestService.Target grantTarget(Map<String, Object> params, ToolInvocationContext ctx) {
        RoleScopeType scopeType = scopeType(params);
        String scopeId = scopeId(scopeType, ctx, params);
        String subjectId = req(params, "subjectId");
        if (scopeType == RoleScopeType.TENANT) {
            return RoleRequestService.Target.tenantGrant(scopeId, subjectId, tenantRole(params));
        }
        return RoleRequestService.Target.projectGrant(scopeId, subjectId, projectRole(params));
    }

    /** The role a revoke removes: a tenant role, or a project membership. */
    static RoleRequestService.Target revokeTarget(Map<String, Object> params, ToolInvocationContext ctx) {
        RoleScopeType scopeType = scopeType(params);
        return RoleRequestService.Target.revoke(scopeType, scopeId(scopeType, ctx, params), req(params, "subjectId"));
    }

    /**
     * Parameter schema of the {@code role_*} change tools — the grant and
     * request tools take the same shape, so a model that knows one knows all.
     */
    static Map<String, Object> changeSchema(boolean withRole, String reasonDescription) {
        Map<String, Object> props = new LinkedHashMap<>();
        props.put(
                "scopeType",
                Map.of("type", "string", "enum", List.of("TENANT", "PROJECT"), "description", "TENANT or PROJECT."));
        props.put(
                "scopeId",
                Map.of(
                        "type",
                        "string",
                        "description",
                        "Project name for PROJECT scope (defaults to the current project). Ignored for TENANT."));
        props.put("subjectId", Map.of("type", "string", "description", "Username."));
        List<String> required = new ArrayList<>(List.of("scopeType", "subjectId"));
        if (withRole) {
            props.put(
                    "role",
                    Map.of(
                            "type",
                            "string",
                            "enum",
                            List.of("READER", "MEMBER", "ADMIN", "USER", "CREATOR", "TENANT_ADMIN"),
                            "description",
                            "PROJECT scope: READER, MEMBER or ADMIN. TENANT scope: USER, CREATOR, ADMIN or "
                                    + "TENANT_ADMIN."));
            required.add("role");
        }
        props.put("reason", Map.of("type", "string", "description", reasonDescription));
        return Map.of("type", "object", "properties", props, "required", required);
    }

    static TenantRole tenantRole(Map<String, Object> params) {
        return parseEnum(TenantRole.class, req(params, "role"), "role");
    }

    static ProjectRole projectRole(Map<String, Object> params) {
        return parseEnum(ProjectRole.class, req(params, "role"), "role");
    }

    static String req(Map<String, Object> params, String key) {
        String v = str(params, key);
        if (v == null || v.isBlank()) {
            throw new ToolException("missing required parameter: " + key);
        }
        return v;
    }

    static @Nullable String str(@Nullable Map<String, Object> params, String key) {
        Object v = params == null ? null : params.get(key);
        return v == null ? null : v.toString().trim();
    }

    private static <E extends Enum<E>> E parseEnum(Class<E> type, String value, String field) {
        try {
            return Enum.valueOf(type, value.trim().toUpperCase(Locale.ROOT));
        } catch (IllegalArgumentException e) {
            throw new ToolException("invalid " + field + ": '" + value + "'", e);
        }
    }
}
