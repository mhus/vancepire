package de.mhus.vance.brain.tools.eddie;

import de.mhus.vance.brain.eddie.activity.EddieActivityService;
import de.mhus.vance.shared.activity.EddieActivityKind;
import de.mhus.vance.shared.activity.EntityRef;
import de.mhus.vance.shared.project.ProjectDocument;
import de.mhus.vance.shared.project.ProjectKind;
import de.mhus.vance.shared.project.ProjectService;
import de.mhus.vance.toolpack.Tool;
import de.mhus.vance.toolpack.ToolException;
import de.mhus.vance.toolpack.ToolInvocationContext;
import de.mhus.vance.toolpack.ToolLabels;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

/**
 * Sets Eddie's "spot" — the foreign project Eddie currently
 * coordinates with. Doubles as the implicit target for subsequent
 * doc / team / inbox tool calls that don't pass an explicit
 * {@code projectId}. Persisted on the calling process's
 * {@code ThinkProcessDocument.workingProjectId} so the choice
 * survives across turns and server reassignments. The engine's home
 * project ({@code process.projectId}) is unaffected — only the spot
 * pointer moves.
 */
@Component
@RequiredArgsConstructor
public class ProjectSwitchTool implements Tool {

    private static final Map<String, Object> SCHEMA = Map.of(
            "type", "object",
            "properties",
                    Map.of(
                            "name",
                            Map.of(
                                    "type",
                                    "string",
                                    "description",
                                    "Project name to switch to. " + "Use project_list to see what's available.")),
            "required", List.of("name"));

    private final ProjectService projectService;
    private final EddieContext eddieContext;
    private final EddieActivityService activityService;

    @Override
    public String name() {
        return "project_switch";
    }

    @Override
    public String description() {
        return "Switch the active project context. Subsequent tools "
                + "(doc_*, team_*, inbox_post) default to this project "
                + "until you switch again.";
    }

    @Override
    public boolean primary() {
        return true;
    }

    @Override
    public Map<String, Object> paramsSchema() {
        return SCHEMA;
    }

    @Override
    public java.util.Set<String> labels() {
        return java.util.Set.of(ToolLabels.INTERNAL, "write");
    }

    @Override
    public Map<String, Object> invoke(Map<String, Object> params, ToolInvocationContext ctx) {
        if (eddieContext.isPinnedToOwnProject(ctx)) {
            throw new ToolException("project_switch is not allowed in this process — "
                    + "its project is fixed (a sub-process worker, or an engine confined "
                    + "to its own project). Operate within the inherited project context.");
        }
        Object raw = params == null ? null : params.get("name");
        if (!(raw instanceof String name) || name.isBlank()) {
            throw new ToolException("'name' is required");
        }
        ProjectDocument project = projectService
                .findByTenantAndName(ctx.tenantId(), name)
                .orElseThrow(
                        () -> new ToolException("Project '" + name + "' not found in tenant '" + ctx.tenantId() + "'"));
        // Same gate formula as EddieContext.resolveProject: the own
        // hub and the tenant-wide _tenant system project are legitimate
        // spots (permission decides what the tools may do there); every
        // other SYSTEM project — other users' hubs above all — is not
        // reachable through an LLM tool call.
        boolean ownHub = ctx.userId() != null
                && de.mhus.vance.shared.home.HomeBootstrapService.hubProjectName(ctx.userId())
                        .equals(project.getName());
        if (project.getKind() == ProjectKind.SYSTEM
                && !ownHub
                && !de.mhus.vance.shared.home.HomeBootstrapService.TENANT_PROJECT_NAME.equals(project.getName())) {
            throw new ToolException("Project '" + name + "' is SYSTEM (another user's hub or a "
                    + "reserved system project) — the active project cannot "
                    + "move there");
        }
        eddieContext.writeActiveProject(ctx, project.getName());

        if (ctx.userId() != null && ctx.processId() != null) {
            activityService.append(
                    ctx.tenantId(),
                    ctx.userId(),
                    ctx.sessionId(),
                    ctx.processId(),
                    EddieActivityKind.PROJECT_SWITCHED,
                    "Active project: `" + project.getName() + "`",
                    List.of(EntityRef.project(project.getName())));
        }

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("name", project.getName());
        if (project.getTitle() != null) {
            out.put("title", project.getTitle());
        }
        out.put("status", project.getStatus() == null ? "" : project.getStatus().name());
        return out;
    }
}
