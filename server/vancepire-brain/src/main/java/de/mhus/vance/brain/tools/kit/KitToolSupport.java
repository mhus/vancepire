package de.mhus.vance.brain.tools.kit;

import de.mhus.vance.api.kit.KitInheritDto;
import de.mhus.vance.api.kit.KitOperationResultDto;
import de.mhus.vance.brain.permission.SecurityContextFactory;
import de.mhus.vance.shared.permission.Action;
import de.mhus.vance.shared.permission.PermissionService;
import de.mhus.vance.shared.permission.Resource;
import de.mhus.vance.toolpack.ToolException;
import de.mhus.vance.toolpack.ToolInvocationContext;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.jspecify.annotations.Nullable;

/**
 * Shared helpers for the kit tool wrappers — argument extraction,
 * result-DTO serialization to a tool-friendly map.
 */
final class KitToolSupport {

    private KitToolSupport() {}

    /**
     * Resolve the target project (explicit {@code override} or the caller's
     * scope) <em>and</em> authorize {@code action} on it. Kit tools can target
     * a project other than the caller's scope, which {@code ToolDispatcher}'s
     * scope check does not cover — so enforce the per-target grant here.
     */
    static String requireProjectAuthorized(
            ToolInvocationContext ctx,
            @Nullable String override,
            PermissionService permissionService,
            SecurityContextFactory contextFactory,
            Action action) {
        String p = override == null || override.isBlank() ? ctx.projectId() : override;
        if (p == null || p.isBlank()) {
            throw new ToolException(
                    "kit tools require a project — pass `project` or " + "invoke from within a project scope");
        }
        permissionService.enforce(contextFactory.forToolSubject(ctx), new Resource.Project(ctx.tenantId(), p), action);
        return p;
    }

    static @Nullable String optionalString(Map<String, Object> params, String key) {
        Object v = params == null ? null : params.get(key);
        if (v == null) return null;
        String s = v.toString().trim();
        return s.isEmpty() ? null : s;
    }

    static String requireString(Map<String, Object> params, String key) {
        String v = optionalString(params, key);
        if (v == null) {
            throw new ToolException("missing required parameter: " + key);
        }
        return v;
    }

    static boolean optionalBoolean(Map<String, Object> params, String key) {
        Object v = params == null ? null : params.get(key);
        if (v == null) return false;
        if (v instanceof Boolean b) return b;
        return Boolean.parseBoolean(v.toString().trim());
    }

    /**
     * A string-list parameter — the LLM's array form of a list. Elements
     * are stringified and trimmed; blank entries are dropped rather than
     * passed on as claims about artefacts that cannot exist.
     */
    static List<String> optionalStringList(Map<String, Object> params, String key) {
        Object v = params == null ? null : params.get(key);
        if (v == null) return List.of();
        if (!(v instanceof List<?> raw)) {
            throw new ToolException("parameter '" + key + "' must be an array of strings");
        }
        List<String> out = new ArrayList<>();
        for (Object element : raw) {
            if (element == null) continue;
            String s = element.toString().trim();
            if (!s.isEmpty()) out.add(s);
        }
        return out;
    }

    /**
     * Refuse a non-remote target for an LLM-driven operation.
     *
     * <p>Shared by install (read side) and export (write side). Export needs it
     * for the harder reason: {@code KitRepoLoader.openForWrite} accepts a
     * {@code file://} or absolute path and {@code FolderWriteableTarget}
     * creates the directory if it has to, so a local url turns the export into
     * "write project documents — including re-encrypted PASSWORD settings —
     * anywhere on the brain's filesystem".
     *
     * @param url  the caller-supplied url, may be {@code null} (then nothing is
     *             overridden and the manifest's own origin applies)
     * @param tool tool name for the message
     */
    static @Nullable String requireRemoteUrlIfPresent(@Nullable String url, String tool) {
        if (url == null) return null;
        String t = url.trim();
        boolean remote =
                t.startsWith("https://") || t.startsWith("http://") || t.startsWith("git@") || t.startsWith("ssh://");
        if (!remote) {
            throw new ToolException("kit target must be a remote repo (https://, git@, ssh://); "
                    + "file:// and local filesystem paths are not allowed for " + tool);
        }
        return url;
    }

    static KitInheritDto sourceFrom(Map<String, Object> params) {
        String url = requireString(params, "url");
        // LLM-driven installs must not turn into an arbitrary local-directory
        // read primitive: reject file:// and filesystem paths, require a remote
        // git transport (https/http/git@/ssh). Local-folder sources stay
        // available to non-LLM paths (bootstrap code) that call KitRepoLoader
        // directly, which don't go through this tool helper.
        requireRemoteUrlIfPresent(url, "kit_install");
        return KitInheritDto.builder()
                .url(url)
                .path(optionalString(params, "path"))
                .branch(optionalString(params, "branch"))
                .commit(optionalString(params, "commit"))
                .build();
    }

    static Map<String, Object> resultToMap(KitOperationResultDto r) {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("kit", r.getKitName());
        out.put("mode", r.getMode());
        // Before the version: the model was left to read it out of the
        // commit string, which spells it for a store kit and hides it in a
        // SHA for a git one.
        if (r.getVersion() != null) out.put("version", r.getVersion());
        if (r.getSourceCommit() != null) out.put("commit", r.getSourceCommit());
        putIfPresent(out, "documentsAdded", r.getDocumentsAdded());
        putIfPresent(out, "documentsUpdated", r.getDocumentsUpdated());
        putIfPresent(out, "documentsRemoved", r.getDocumentsRemoved());
        putIfPresent(out, "settingsAdded", r.getSettingsAdded());
        putIfPresent(out, "settingsUpdated", r.getSettingsUpdated());
        putIfPresent(out, "settingsRemoved", r.getSettingsRemoved());
        putIfPresent(out, "toolsAdded", r.getToolsAdded());
        putIfPresent(out, "toolsUpdated", r.getToolsUpdated());
        putIfPresent(out, "toolsRemoved", r.getToolsRemoved());
        putIfPresent(out, "skippedPasswords", r.getSkippedPasswords());
        putIfPresent(out, "inheritedKits", r.getInheritedKits());
        putIfPresent(out, "warnings", r.getWarnings());
        return out;
    }

    private static void putIfPresent(Map<String, Object> map, String key, List<String> list) {
        if (list != null && !list.isEmpty()) map.put(key, list);
    }

    static Map<String, Object> sourceSchemaProps() {
        Map<String, Object> props = new LinkedHashMap<>();
        props.put(
                "url",
                Map.of(
                        "type",
                        "string",
                        "description",
                        "Source repo URL. Must be remote (https://, git@, ssh://) — "
                                + "file:// and local filesystem paths are refused on the tool surface."));
        props.put("path", Map.of("type", "string", "description", "Sub-path inside the repo. Defaults to repo root."));
        props.put("branch", Map.of("type", "string", "description", "Branch name. Defaults to main."));
        props.put("commit", Map.of("type", "string", "description", "Pin a commit SHA. Wins over branch when set."));
        props.put("token", Map.of("type", "string", "description", "Auth token for HTTPS repos."));
        props.put(
                "project", Map.of("type", "string", "description", "Target project. Defaults to the current project."));
        return props;
    }
}
