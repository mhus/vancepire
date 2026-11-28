package de.mhus.vance.brain.projects;

import de.mhus.vance.api.projects.ProjectCopyReportDto;
import de.mhus.vance.api.projects.ProjectCopyRequest;
import de.mhus.vance.api.projects.ProjectCreateRequest;
import de.mhus.vance.api.projects.ProjectDto;
import de.mhus.vance.api.projects.ProjectUpdateRequest;
import de.mhus.vance.brain.kit.catalog.ProjectKitInstaller;
import de.mhus.vance.brain.permission.RequestAuthority;
import de.mhus.vance.brain.project.ProjectCopyService;
import de.mhus.vance.brain.project.ProjectLifecycleService;
import de.mhus.vance.shared.access.AccessFilterBase;
import de.mhus.vance.shared.kit.KitException;
import de.mhus.vance.shared.permission.Action;
import de.mhus.vance.shared.permission.Resource;
import de.mhus.vance.shared.project.ProjectDocument;
import de.mhus.vance.shared.project.ProjectKind;
import de.mhus.vance.shared.project.ProjectService;
import de.mhus.vance.shared.projectgroup.ProjectGroupDocument;
import de.mhus.vance.shared.projectgroup.ProjectGroupService;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.Valid;
import java.util.Comparator;
import java.util.List;
import java.util.stream.Stream;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

/**
 * Admin CRUD for projects.
 *
 * <p>{@code DELETE} archives the project (status → CLOSED, group → reserved
 * "archived" group, workspace disposed) instead of hard-deleting — settings,
 * documents and sessions stay reachable, and {@code POST /{name}/unarchive}
 * brings the project back.
 *
 * <p>Tenant in the path is validated by
 * {@link de.mhus.vance.brain.access.BrainAccessFilter} against the JWT's
 * {@code tid} claim before requests reach this controller.
 */
@RestController
@RequestMapping("/brain/{tenant}/admin/projects")
@RequiredArgsConstructor
@Slf4j
public class ProjectAdminController {

    private final ProjectService projectService;
    private final ProjectGroupService projectGroupService;
    private final ProjectLifecycleService lifecycleService;
    private final ProjectKitInstaller projectKitInstaller;
    private final ProjectCopyService copyService;
    private final RequestAuthority authority;

    @GetMapping
    public List<ProjectDto> list(@PathVariable("tenant") String tenant, HttpServletRequest httpRequest) {
        authority.enforce(httpRequest, new Resource.Tenant(tenant), Action.WRITE);
        return projectService.all(tenant).stream()
                .sorted(Comparator.comparing(
                                (ProjectDocument p) -> p.getProjectGroupId() == null ? "￿" : p.getProjectGroupId())
                        .thenComparing(ProjectDocument::getName))
                .map(this::toDto)
                .toList();
    }

    @PostMapping
    public ResponseEntity<ProjectDto> create(
            @PathVariable("tenant") String tenant,
            @Valid @RequestBody ProjectCreateRequest request,
            HttpServletRequest httpRequest) {
        authority.enforce(httpRequest, new Resource.Tenant(tenant), Action.CREATE);
        // Before anything is created, and not inside the kit-install block
        // below: that block deliberately answers 201 with a header, because by
        // then the project exists and the kit is the only thing that failed.
        // Mutually exclusive fields are a malformed request — decidable without
        // touching anything, so it is a 400 and nothing is left behind.
        // (Installing two would also give the second kit last-writer-wins over
        // the first without anyone having asked for a layering.) The dialog
        // makes the choice a tab, so more than one arriving means a caller that
        // is not the dialog.
        long kitSources = Stream.of(
                        isSet(request.getKitName()),
                        isSet(request.getKitProject()),
                        request.getKitSource() != null
                                && isSet(request.getKitSource().getUrl()))
                .filter(Boolean::booleanValue)
                .count();
        if (kitSources > 1) {
            throw new ResponseStatusException(
                    HttpStatus.BAD_REQUEST,
                    "kitName, kitProject and kitSource are mutually exclusive"
                            + " — a new project starts from one kit");
        }
        try {
            // Goes through ProjectLifecycleService.create() so the project is
            // claimed for this server, its workspace initialised, and its desired
            // state set to RUNNING in one step.
            ProjectDocument saved = lifecycleService.create(
                    tenant,
                    request.getName(),
                    request.getTitle(),
                    request.getProjectGroupId(),
                    request.getTeamIds(),
                    ProjectKind.NORMAL,
                    /*createdBy*/ actor(httpRequest));
            try {
                // At most one of the three is set — checked before the create.
                projectKitInstaller.installFromCatalog(
                        tenant, saved.getName(), request.getKitName(), actor(httpRequest));
                projectKitInstaller.installFromProject(
                        tenant, saved.getName(), request.getKitProject(), actor(httpRequest));
                projectKitInstaller.installFromSource(
                        tenant, saved.getName(), request.getKitSource(), actor(httpRequest));
            } catch (KitException e) {
                // Project is already saved + RUNNING. Surface the kit
                // problem to the operator without rolling back — the
                // web-ui shows a "project created, kit install failed"
                // toast, foot prints both lines. Web-UI relies on the
                // {@code X-Vance-Kit-Install-Error} header so the 2xx
                // body can still carry the new ProjectDto.
                log.warn(
                        "Kit install failed after project create tenant='{}' project='{}'"
                                + " kit='{}' kitProject='{}' kitSource='{}': {}",
                        tenant,
                        saved.getName(),
                        request.getKitName(),
                        request.getKitProject(),
                        request.getKitSource() == null
                                ? null
                                : request.getKitSource().getUrl(),
                        e.getMessage());
                return ResponseEntity.status(HttpStatus.CREATED)
                        .header("X-Vance-Kit-Install-Error", e.getMessage())
                        .body(toDto(saved));
            }
            return ResponseEntity.status(HttpStatus.CREATED).body(toDto(saved));
        } catch (ProjectService.ProjectAlreadyExistsException e) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, e.getMessage(), e);
        }
    }

    private static boolean isSet(@org.jspecify.annotations.Nullable String value) {
        return value != null && !value.isBlank();
    }

    private static @org.jspecify.annotations.Nullable String actor(HttpServletRequest request) {
        Object u = request.getAttribute(AccessFilterBase.ATTR_USERNAME);
        return u == null ? null : u.toString();
    }

    /**
     * Creates a new project holding the source's documents and settings.
     *
     * <p>ADMIN on the tenant, like {@code create} — the copy is a new project,
     * and ADMIN on the source alone would not authorize making one. Encrypted
     * settings only travel when the request asks for it; what stayed behind is
     * named in the report rather than counted.
     *
     * <p>Answers {@code 201} with a report even when individual documents
     * failed: the project exists at that point, and the failures are lines in
     * the report. Same call {@code create} makes for a failed kit install.
     */
    @PostMapping("/{name}/copy")
    public ResponseEntity<ProjectCopyReportDto> copy(
            @PathVariable("tenant") String tenant,
            @PathVariable("name") String name,
            @Valid @RequestBody ProjectCopyRequest request,
            HttpServletRequest httpRequest) {
        authority.enforce(httpRequest, new Resource.Tenant(tenant), Action.CREATE);
        // A copy carries the source's configuration (and, on request, its
        // secrets) — the one who may administer the source decides that.
        authority.enforce(httpRequest, new Resource.Project(tenant, name), Action.ADMIN);
        try {
            ProjectCopyReportDto report = copyService.copy(
                    tenant,
                    name,
                    request.getName(),
                    request.getTitle(),
                    request.getProjectGroupId(),
                    request.isIncludeSecrets(),
                    authority.contextOf(httpRequest));
            projectService
                    .findByTenantAndName(tenant, request.getName())
                    .ifPresent(saved -> report.setProject(toDto(saved)));
            return ResponseEntity.status(HttpStatus.CREATED).body(report);
        } catch (ProjectService.ProjectNotFoundException e) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, e.getMessage(), e);
        } catch (ProjectService.ProjectAlreadyExistsException e) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, e.getMessage(), e);
        } catch (ProjectService.SystemProjectProtectedException
                | ProjectService.ReservedProjectNameException
                | IllegalArgumentException e) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, e.getMessage(), e);
        }
    }

    /**
     * Suspends a project on purpose: stops engines (event), desired state
     * SUSPENDED. The workspace folder stays on disk. Idempotent on
     * already-SUSPENDED projects; rejects CLOSED with 409. Only an explicit
     * resume (or a session create) brings it back.
     */
    @PostMapping("/{name}/suspend")
    public ProjectDto suspend(
            @PathVariable("tenant") String tenant, @PathVariable("name") String name, HttpServletRequest httpRequest) {
        authority.enforce(httpRequest, new Resource.Project(tenant, name), Action.ADMIN);
        try {
            return toDto(lifecycleService.suspend(tenant, name, actor(httpRequest)));
        } catch (ProjectService.ProjectNotFoundException e) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, e.getMessage(), e);
        } catch (ProjectService.ProjectStatusConflictException e) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, e.getMessage(), e);
        }
    }

    /**
     * Stops a project because nobody needs it: stops engines (event), desired
     * state IDLE. The workspace folder stays on disk. Unlike a suspended
     * project, an idle one wakes on any access. Rejects CLOSED with 409.
     */
    @PostMapping("/{name}/idle")
    public ProjectDto idle(
            @PathVariable("tenant") String tenant, @PathVariable("name") String name, HttpServletRequest httpRequest) {
        authority.enforce(httpRequest, new Resource.Project(tenant, name), Action.ADMIN);
        try {
            return toDto(lifecycleService.idle(tenant, name));
        } catch (ProjectService.ProjectNotFoundException e) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, e.getMessage(), e);
        } catch (ProjectService.ProjectStatusConflictException e) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, e.getMessage(), e);
        }
    }

    /**
     * Resumes a SUSPENDED (or otherwise non-RUNNING) project: claims it
     * for this server, initialises the workspace (an existing folder is kept), starts
     * engines, transitions to RUNNING. Idempotent on already-RUNNING
     * projects (just refreshes the server claim).
     */
    @PostMapping("/{name}/resume")
    public ProjectDto resume(
            @PathVariable("tenant") String tenant, @PathVariable("name") String name, HttpServletRequest httpRequest) {
        authority.enforce(httpRequest, new Resource.Project(tenant, name), Action.ADMIN);
        try {
            return toDto(lifecycleService.bring(tenant, name));
        } catch (ProjectService.ProjectNotFoundException e) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, e.getMessage(), e);
        }
    }

    /**
     * Reopens an archived project: back into the group it was archived from,
     * placed like a new project, with a fresh workspace (the one the archive
     * disposed is gone). Project ADMIN, like archiving. 409 when the project
     * is not archived.
     */
    @PostMapping("/{name}/unarchive")
    public ProjectDto unarchive(
            @PathVariable("tenant") String tenant, @PathVariable("name") String name, HttpServletRequest httpRequest) {
        authority.enforce(httpRequest, new Resource.Project(tenant, name), Action.ADMIN);
        try {
            return toDto(lifecycleService.reopen(tenant, name));
        } catch (ProjectService.ProjectNotFoundException e) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, e.getMessage(), e);
        } catch (ProjectService.ProjectStatusConflictException e) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, e.getMessage(), e);
        }
    }

    @PutMapping("/{name}")
    public ProjectDto update(
            @PathVariable("tenant") String tenant,
            @PathVariable("name") String name,
            @Valid @RequestBody ProjectUpdateRequest request,
            HttpServletRequest httpRequest) {
        authority.enforce(httpRequest, new Resource.Project(tenant, name), Action.ADMIN);
        try {
            ProjectDocument saved = projectService.update(
                    tenant,
                    name,
                    request.getTitle(),
                    request.getEnabled(),
                    request.getProjectGroupId(),
                    request.isClearProjectGroup(),
                    request.getTeamIds());
            return toDto(saved);
        } catch (ProjectService.ProjectNotFoundException e) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, e.getMessage(), e);
        }
    }

    @DeleteMapping("/{name}")
    public ProjectDto close(
            @PathVariable("tenant") String tenant, @PathVariable("name") String name, HttpServletRequest httpRequest) {
        authority.enforce(httpRequest, new Resource.Project(tenant, name), Action.ADMIN);
        try {
            ProjectGroupDocument archivedGroup = projectGroupService.ensureArchivedGroup(tenant);
            // Goes through ProjectLifecycleService.close() so the workspace
            // is disposed (folder gone) before the project is
            // moved to the archived group.
            ProjectDocument saved = lifecycleService.close(tenant, name, archivedGroup.getName());
            return toDto(saved);
        } catch (ProjectService.ProjectNotFoundException e) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, e.getMessage(), e);
        }
    }

    private ProjectDto toDto(ProjectDocument doc) {
        return ProjectDto.builder()
                .name(doc.getName())
                .title(doc.getTitle())
                .projectGroupId(doc.getProjectGroupId())
                .archivedFromGroupId(doc.getArchivedFromGroupId())
                .teamIds(doc.getTeamIds())
                .enabled(doc.isEnabled())
                .status(doc.getStatus() == null ? null : doc.getStatus().name())
                .actualState(doc.getActualState().name())
                .lifecycleType(
                        doc.getLifecycleType() == null
                                ? null
                                : doc.getLifecycleType().name())
                .ownerRequired(doc.isOwnerRequired())
                .createdAt(doc.getCreatedAt())
                .build();
    }
}
