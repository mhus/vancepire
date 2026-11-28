package de.mhus.vance.shared.project;

import de.mhus.vance.shared.audit.AuditService;
import de.mhus.vance.shared.home.HomeBootstrapService;
import de.mhus.vance.shared.runner.RunnerBinding;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.jspecify.annotations.Nullable;
import org.springframework.data.mongodb.core.FindAndModifyOptions;
import org.springframework.data.mongodb.core.MongoTemplate;
import org.springframework.data.mongodb.core.query.Criteria;
import org.springframework.data.mongodb.core.query.Query;
import org.springframework.data.mongodb.core.query.Update;
import org.springframework.stereotype.Service;

/**
 * Project lifecycle and lookup — the one entry point to project data.
 */
@Service
@RequiredArgsConstructor
@Slf4j
public class ProjectService {

    /**
     * Reserved name prefix for {@link ProjectKind#SYSTEM} projects.
     * Regular user projects may not start with this prefix — see
     * {@link #create(String, String, String, String, List, ProjectKind)}.
     */
    public static final String SYSTEM_NAME_PREFIX = "_";

    /**
     * Name of the tenant-wide system project. It holds the cascade layer
     * (settings, recipes, skills, scheduler and hook templates, …) and is
     * the only {@link LifecycleType#HOMELESS} project.
     */
    public static final String TENANT_PROJECT_NAME = "_tenant";

    /**
     * Returns {@code true} when {@code projectName} is the project that
     * is never started — the tenant project. It is a storage place for
     * the cascade, read straight from Mongo: no sessions, no lane, no
     * scheduler runs of its own. Every other project, the personal hubs
     * {@code _user_<login>} included, can run.
     *
     * <p>{@link #create} derives {@link LifecycleType#HOMELESS} from this
     * predicate and {@link #setLifecycleType} refuses to change it, so the
     * name check and the stored lifecycle type agree for every row it wrote.
     * Call sites that only hold a name use this; call sites that hold the
     * document use {@link #isHomeless(ProjectDocument)}, which reads both.
     */
    public static boolean isHomeless(@Nullable String projectName) {
        return TENANT_PROJECT_NAME.equals(projectName);
    }

    /**
     * The document form of {@link #isHomeless(String)}: homeless by name or by
     * stored lifecycle type. Both are read so a row whose lifecycle type was
     * left behind by an older schema (a hub still marked HOMELESS) is treated
     * the same everywhere instead of being refused by one call site and
     * brought up by another.
     */
    public static boolean isHomeless(ProjectDocument project) {
        return project.getLifecycleType() == LifecycleType.HOMELESS || isHomeless(project.getName());
    }

    /** Field names — kept here so atomic queries don't drift. */
    private static final String F_TENANT = "tenantId";

    private static final String F_NAME = "name";
    private static final String F_STATUS = "status";
    private static final String F_ACTUAL_STATE = "actualState";
    private static final String F_LIFECYCLE_TYPE = "lifecycleType";
    private static final String F_RUNNER = "runner";
    private static final String F_OWNER_REQUIRED = "ownerRequired";
    private static final String F_PROJECT_GROUP = "projectGroupId";
    private static final String F_ARCHIVED_FROM_GROUP = "archivedFromGroupId";
    private static final String F_KIND = "kind";

    /**
     * The desired states that express "should be running" — the only ones that
     * are started unasked. {@code IDLE} and {@code SUSPENDED} express
     * the opposite intent and {@code CLOSED} is terminal; recovery must not
     * overrule any of the three.
     */
    private static final List<ProjectStatus> WANTS_TO_RUN = List.of(ProjectStatus.INIT, ProjectStatus.RUNNING);

    /**
     * The desired states an implicit access may bring back: everything that
     * wants to run, plus {@code IDLE}. An idle project was stopped by the
     * system, not by a person, so the next reader owes it a wake-up;
     * {@code SUSPENDED} was somebody's decision and stays down until an
     * explicit start.
     */
    private static final List<ProjectStatus> WAKES_ON_ACCESS =
            List.of(ProjectStatus.INIT, ProjectStatus.RUNNING, ProjectStatus.IDLE);

    /**
     * The same "should be live somewhere" question as {@link #WANTS_TO_RUN},
     * asked about a single project instead of as a query predicate.
     *
     * <p>Exposed because the recovery selector is not the only caller that has
     * to respect a suspend. {@code ProjectLifecycleService.bring} deliberately
     * transitions <em>any</em> non-RUNNING status to RUNNING — that is right
     * for an explicit bring and wrong for anything that happens by itself, so
     * an implicit caller (a workspace read adopting an unowned project, say)
     * has to ask first. One authority for the set, two shapes of question.
     */
    public static boolean wantsToRun(@Nullable ProjectStatus status) {
        return status != null && WANTS_TO_RUN.contains(status);
    }

    private final ProjectRepository repository;
    private final MongoTemplate mongoTemplate;
    private final AuditService auditService;
    private final de.mhus.vance.shared.megadodo.MegadodoService megadodoService;
    /** Lazy — ProjectService is a core bean; resolve the permission layer
     *  on demand to keep it out of this service's construction graph. */
    private final org.springframework.beans.factory.ObjectProvider<de.mhus.vance.shared.permission.PermissionService>
            permissionServiceProvider;

    public Optional<ProjectDocument> findByTenantAndName(String tenantId, String name) {
        return repository.findByTenantIdAndName(tenantId, name);
    }

    public boolean existsByTenantAndName(String tenantId, String name) {
        return repository.existsByTenantIdAndName(tenantId, name);
    }

    public List<ProjectDocument> all(String tenantId) {
        return repository.findByTenantId(tenantId);
    }

    /**
     * The projects in {@code tenantId} that {@code subject} is allowed to
     * READ — the authorized list surface. Authorization is a hard check
     * owned here, at the data source, <em>not</em> re-implemented by each
     * frontend: REST, WebSocket and the LLM tools all list through this
     * method, so project visibility is decided in exactly one place and
     * cannot drift or be forgotten on a surface. {@link #all(String)}
     * stays unfiltered for SYSTEM / internal callers (model discovery,
     * migration, bootstrap). (permission-system finding #11)
     */
    public List<ProjectDocument> listReadableBy(
            String tenantId, de.mhus.vance.shared.permission.SecurityContext subject) {
        return filterReadable(tenantId, subject, all(tenantId));
    }

    /**
     * Keep only the projects {@code subject} may READ. The check primitive
     * that {@link #listReadableBy} and group/filtered list surfaces share,
     * so the READ decision lives once in this service rather than in each
     * caller. (permission-system finding #11)
     */
    public List<ProjectDocument> filterReadable(
            String tenantId, de.mhus.vance.shared.permission.SecurityContext subject, List<ProjectDocument> projects) {
        de.mhus.vance.shared.permission.PermissionService permissionService = permissionServiceProvider.getObject();
        return projects.stream()
                .filter(p -> permissionService.check(
                        subject,
                        new de.mhus.vance.shared.permission.Resource.Project(tenantId, p.getName()),
                        de.mhus.vance.shared.permission.Action.READ))
                .toList();
    }

    public List<ProjectDocument> byGroup(String tenantId, String projectGroupId) {
        return repository.findByTenantIdAndProjectGroupId(tenantId, projectGroupId);
    }

    public boolean existsByGroup(String tenantId, String projectGroupId) {
        return repository.existsByTenantIdAndProjectGroupId(tenantId, projectGroupId);
    }

    public List<ProjectDocument> byTeam(String tenantId, String teamId) {
        return repository.findByTenantIdAndTeamIdsContaining(tenantId, teamId);
    }

    /**
     * Creates a {@link ProjectKind#NORMAL} project — see
     * {@link #create(String, String, String, String, List, ProjectKind)}.
     */
    public ProjectDocument create(
            String tenantId,
            String name,
            @Nullable String title,
            @Nullable String projectGroupId,
            @Nullable List<String> teamIds) {
        return create(tenantId, name, title, projectGroupId, teamIds, ProjectKind.NORMAL);
    }

    /**
     * Creates a project inside {@code tenantId}. {@code projectGroupId} is
     * optional; {@code teamIds} may be empty. {@code kind} is immutable after
     * creation — use {@link ProjectKind#SYSTEM} for hub/system projects (see
     * {@code specification/vance-engine.md} §2). Throws
     * {@link ProjectAlreadyExistsException} if a project with the same
     * {@code name} already lives in that tenant.
     */
    public ProjectDocument create(
            String tenantId,
            String name,
            @Nullable String title,
            @Nullable String projectGroupId,
            @Nullable List<String> teamIds,
            ProjectKind kind) {
        if (kind == ProjectKind.NORMAL && name.startsWith(SYSTEM_NAME_PREFIX)) {
            throw new ReservedProjectNameException("Project name '" + name + "' starts with the reserved '"
                    + SYSTEM_NAME_PREFIX + "' prefix — only SYSTEM projects "
                    + "may use that prefix");
        }
        if (repository.existsByTenantIdAndName(tenantId, name)) {
            throw new ProjectAlreadyExistsException(
                    "Project '" + name + "' already exists in tenant '" + tenantId + "'");
        }
        LifecycleType lifecycleType = isHomeless(name) ? LifecycleType.HOMELESS : LifecycleType.AUTO;
        ProjectDocument project = ProjectDocument.builder()
                .tenantId(tenantId)
                .name(name)
                .title(title)
                .projectGroupId(projectGroupId)
                .teamIds(teamIds == null ? new ArrayList<>() : new ArrayList<>(teamIds))
                .enabled(true)
                .kind(kind)
                .lifecycleType(lifecycleType)
                .build();
        ProjectDocument saved = repository.save(project);
        log.info(
                "Created project tenantId='{}' name='{}' kind={} lifecycle={} id='{}'",
                saved.getTenantId(),
                saved.getName(),
                saved.getKind(),
                saved.getLifecycleType(),
                saved.getId());
        auditService.projectCreate(tenantId, name);
        megadodoService.projectCreated(tenantId, name, /*actor*/ null);
        return saved;
    }

    /**
     * Feed rows for explicit suspend and resume only; the system's own {@code IDLE} stays out of the feed. {@code INIT → RUNNING}
     * is the first start and is already covered by the create row, so it stays
     * silent; {@code CLOSED} has its own rows in {@code close}/{@code reopen}.
     */
    private void emitStatusTransition(
            String tenantId, String name, ProjectStatus from, ProjectStatus to, @Nullable String actor) {
        switch (to) {
            case SUSPENDED -> megadodoService.projectSuspended(tenantId, name, actor);
            case RUNNING -> {
                if (from == ProjectStatus.SUSPENDED || from == ProjectStatus.IDLE) {
                    megadodoService.projectResumed(tenantId, name, from.name(), actor);
                }
            }
            default -> {}
        }
    }

    /**
     * Atomically transitions a project from one desired state to another.
     * Returns the updated document if the transition won the race, throws
     * {@link ProjectStatusConflictException} if the document was in a
     * different status. Used by {@code ProjectLifecycleService} (vance-brain)
     * to drive the lifecycle.
     */
    public ProjectDocument transitionStatus(
            String tenantId, String name, ProjectStatus expected, ProjectStatus target) {
        return transitionStatus(tenantId, name, expected, target, /*actor*/ null);
    }

    /**
     * Same as {@link #transitionStatus(String, String, ProjectStatus, ProjectStatus)}; {@code actor}
     * is the user who asked for it and lands on the Megadodo feed row ({@code null} for the system).
     */
    public ProjectDocument transitionStatus(
            String tenantId, String name, ProjectStatus expected, ProjectStatus target, @Nullable String actor) {
        Query query = new Query(Criteria.where(F_TENANT)
                .is(tenantId)
                .and(F_NAME)
                .is(name)
                .and(F_STATUS)
                .is(expected));
        Update update = new Update().set(F_STATUS, target);
        ProjectDocument updated = mongoTemplate.findAndModify(
                query, update, FindAndModifyOptions.options().returnNew(true), ProjectDocument.class);
        if (updated != null) {
            emitStatusTransition(tenantId, name, expected, target, actor);
        } else {
            ProjectDocument actual = repository
                    .findByTenantIdAndName(tenantId, name)
                    .orElseThrow(() -> new ProjectNotFoundException(
                            "Project '" + name + "' not found in tenant '" + tenantId + "'"));
            // Conflict diagnostics: the exception message carries the actual
            // status, this line adds the caller frame so the race that
            // produced the conflict (e.g. ClusterDistributorTick vs.
            // Boot-Self-Pull both bringing the same orphan) is visible without
            // grepping for the exception text. INFO, not WARN: a conflict is
            // often benign (bring tolerates a project that is already RUNNING),
            // and the caller that cannot tolerate it logs its own warning.
            // Skip 2 = past the helper and this method, to the caller.
            log.info(
                    "ProjectStatusConflict: tenant='{}' name='{}' actual={} expected={} target={} caller={}",
                    tenantId,
                    name,
                    actual.getStatus(),
                    expected,
                    target,
                    VanceCallerLocator.firstVanceFrame(2));
            throw new ProjectStatusConflictException("Project '" + name + "' status was " + actual.getStatus()
                    + ", expected " + expected + " for transition to " + target);
        }
        log.info("Project '{}' transition {} → {}", name, expected, target);
        return updated;
    }

    /**
     * Patches mutable fields. {@code name} and {@code tenantId} are immutable.
     * Pass {@code null} to leave a field untouched. To clear the project-group
     * assignment use {@code clearProjectGroup=true}.
     *
     * @throws ProjectNotFoundException if the project does not exist
     */
    public ProjectDocument update(
            String tenantId,
            String name,
            @Nullable String title,
            @Nullable Boolean enabled,
            @Nullable String projectGroupId,
            boolean clearProjectGroup,
            @Nullable List<String> teamIds) {
        ProjectDocument project = repository
                .findByTenantIdAndName(tenantId, name)
                .orElseThrow(() ->
                        new ProjectNotFoundException("Project '" + name + "' not found in tenant '" + tenantId + "'"));
        if (title != null) {
            project.setTitle(title);
        }
        if (enabled != null) {
            project.setEnabled(enabled);
        }
        if (clearProjectGroup) {
            project.setProjectGroupId(null);
        } else if (projectGroupId != null) {
            project.setProjectGroupId(projectGroupId);
        }
        if (teamIds != null) {
            project.setTeamIds(new ArrayList<>(teamIds));
        }
        ProjectDocument saved = repository.save(project);
        log.info(
                "Updated project tenantId='{}' name='{}' title='{}' enabled={} groupId='{}'",
                saved.getTenantId(),
                saved.getName(),
                saved.getTitle(),
                saved.isEnabled(),
                saved.getProjectGroupId());
        return saved;
    }

    /**
     * Renames a project — {@code name} is the business key, so this moves the
     * identity every other entity points at.
     *
     * <p><b>Only ever call this through {@code ProjectMaintenanceService}.</b>
     * On its own it does exactly half the job: the document says the new name
     * and every session, document, setting and grant still says the old one.
     * The service that owns the whole move calls this last, after the handlers
     * have carried their references over.
     *
     * <p>Refuses {@link ProjectKind#SYSTEM} projects: {@code _tenant} and the
     * per-user hubs are addressed by name from code and from settings, and a
     * renamed hub is a hub nobody finds.
     *
     * @throws ProjectNotFoundException if the project does not exist
     * @throws SystemProjectProtectedException if the project is SYSTEM
     * @throws ReservedProjectNameException if {@code newName} takes the
     *     reserved prefix
     * @throws ProjectAlreadyExistsException if {@code newName} is taken
     */
    public ProjectDocument rename(String tenantId, String name, String newName) {
        ProjectDocument current = repository
                .findByTenantIdAndName(tenantId, name)
                .orElseThrow(() ->
                        new ProjectNotFoundException("Project '" + name + "' not found in tenant '" + tenantId + "'"));
        if (current.getKind() == ProjectKind.SYSTEM) {
            throw new SystemProjectProtectedException("Project '" + name + "' is SYSTEM — cannot rename");
        }
        if (newName.startsWith(SYSTEM_NAME_PREFIX)) {
            throw new ReservedProjectNameException(
                    "Project name '" + newName + "' starts with the reserved '" + SYSTEM_NAME_PREFIX + "' prefix");
        }
        requirePathSafeName(newName);
        if (repository.existsByTenantIdAndName(tenantId, newName)) {
            throw new ProjectAlreadyExistsException(
                    "Project '" + newName + "' already exists in tenant '" + tenantId + "'");
        }
        Query query =
                new Query(Criteria.where(F_TENANT).is(tenantId).and(F_NAME).is(name));
        Update update = new Update().set(F_NAME, newName);
        ProjectDocument updated = mongoTemplate.findAndModify(
                query, update, FindAndModifyOptions.options().returnNew(true), ProjectDocument.class);
        if (updated == null) {
            throw new ProjectNotFoundException("Project '" + name + "' disappeared during rename");
        }
        log.info("Renamed project tenantId='{}' '{}' → '{}'", tenantId, name, newName);
        auditService.projectRename(tenantId, name, newName);
        megadodoService.projectRenamed(tenantId, name, newName, /*actor*/ null);
        return updated;
    }

    /**
     * Removes the project document itself. The counterpart to {@link #create},
     * and the last step of a hard delete — <b>not</b> a lifecycle transition:
     * {@link #close} is what ends a project's life, this is what ends its
     * existence.
     *
     * <p><b>Only ever call this through {@code ProjectMaintenanceService}.</b>
     * The document is the index back to everything the project owns; removing
     * it while that data is still there strands the data with no way left to
     * address it.
     *
     * <p>Idempotent — a project that is already gone returns {@code false}.
     *
     * @throws SystemProjectProtectedException if the project is SYSTEM
     */
    public boolean delete(String tenantId, String name) {
        Optional<ProjectDocument> found = repository.findByTenantIdAndName(tenantId, name);
        if (found.isEmpty()) {
            return false;
        }
        if (found.get().getKind() == ProjectKind.SYSTEM) {
            throw new SystemProjectProtectedException("Project '" + name + "' is SYSTEM — cannot delete");
        }
        repository.delete(found.get());
        log.info("Deleted project tenantId='{}' name='{}'", tenantId, name);
        auditService.projectDelete(tenantId, name);
        megadodoService.projectDeleted(tenantId, name, /*actor*/ null);
        return true;
    }

    // ─── Per-user hub projects ─────────────────────────────────────────────
    //
    // The one kind of SYSTEM project that legitimately ends: `_user_<login>`
    // belongs to an account, and when the account goes or is renamed, so is
    // the hub — its name encodes the login, so leaving it behind produces a
    // project nobody can address again.
    //
    // Two separate methods rather than an `allowSystem` flag on the ordinary
    // ones. A flag is a trapdoor that reaches `_tenant` as easily as a hub; a
    // method that refuses anything not named `_user_<something>` cannot.

    /**
     * Whether {@code name} is a per-user hub — {@code _user_} plus at least one
     * character. The guard on both hub methods, and the reason neither can
     * touch {@code _tenant}.
     */
    public static boolean isUserHub(String name) {
        return name.startsWith(HUB_PROJECT_NAME_PREFIX) && name.length() > HUB_PROJECT_NAME_PREFIX.length();
    }

    /**
     * Name prefix of the per-user hub projects. Mirrors
     * {@code HomeBootstrapService.HUB_PROJECT_NAME_PREFIX} — a compile-time
     * constant, so this does not make the project package depend on the home
     * package. Two literals of one string is a risk; both are covered by
     * {@code HomeBootstrapServiceTest} and the hub handler's test.
     */
    public static final String HUB_PROJECT_NAME_PREFIX = "_user_";

    /**
     * Removes a per-user hub project document.
     *
     * <p>Only ever call this through {@code ProjectMaintenanceService}, and
     * only as part of deleting the account it belongs to.
     *
     * @throws IllegalArgumentException if {@code name} is not a hub
     */
    public boolean deleteUserHub(String tenantId, String name) {
        requireUserHub(name, "delete");
        Optional<ProjectDocument> found = repository.findByTenantIdAndName(tenantId, name);
        if (found.isEmpty()) {
            return false;
        }
        repository.delete(found.get());
        log.info("Deleted user-hub project tenantId='{}' name='{}'", tenantId, name);
        auditService.projectDelete(tenantId, name);
        megadodoService.projectDeleted(tenantId, name, /*actor*/ null);
        return true;
    }

    /**
     * Renames a per-user hub project — both names must be hubs, because the
     * hub of a renamed account is still a hub.
     *
     * @throws IllegalArgumentException if either name is not a hub
     * @throws ProjectAlreadyExistsException if the target name is taken
     */
    public ProjectDocument renameUserHub(String tenantId, String name, String newName) {
        requireUserHub(name, "rename");
        requireUserHub(newName, "rename to");
        if (repository.existsByTenantIdAndName(tenantId, newName)) {
            throw new ProjectAlreadyExistsException(
                    "Project '" + newName + "' already exists in tenant '" + tenantId + "'");
        }
        Query query =
                new Query(Criteria.where(F_TENANT).is(tenantId).and(F_NAME).is(name));
        Update update = new Update().set(F_NAME, newName);
        ProjectDocument updated = mongoTemplate.findAndModify(
                query, update, FindAndModifyOptions.options().returnNew(true), ProjectDocument.class);
        if (updated == null) {
            throw new ProjectNotFoundException("Hub project '" + name + "' not found in tenant '" + tenantId + "'");
        }
        log.info("Renamed user-hub project tenantId='{}' '{}' → '{}'", tenantId, name, newName);
        auditService.projectRename(tenantId, name, newName);
        megadodoService.projectRenamed(tenantId, name, newName, /*actor*/ null);
        return updated;
    }

    private static void requireUserHub(String name, String operation) {
        if (!isUserHub(name)) {
            throw new IllegalArgumentException("Refusing to " + operation + " '" + name
                    + "' as a user hub — only projects" + " named '" + HUB_PROJECT_NAME_PREFIX + "<login>' qualify");
        }
    }

    /**
     * Closes a project: status to {@link ProjectStatus#CLOSED} and
     * {@code projectGroupId} replaced by {@code closedGroupId}. Idempotent.
     *
     * <p>Refuses to close {@link ProjectKind#SYSTEM} projects — those host
     * infrastructure such as the per-user Vance Hub and must not disappear.
     * Workspace cleanup is the caller's responsibility (typically via
     * {@code ProjectLifecycleService.close} which disposes the workspace
     * first).
     *
     * @throws ProjectNotFoundException if the project does not exist
     * @throws SystemProjectProtectedException if the project is SYSTEM
     */
    public ProjectDocument close(String tenantId, String name, String closedGroupId) {
        ProjectDocument current = repository
                .findByTenantIdAndName(tenantId, name)
                .orElseThrow(() ->
                        new ProjectNotFoundException("Project '" + name + "' not found in tenant '" + tenantId + "'"));
        if (current.getKind() == ProjectKind.SYSTEM) {
            throw new SystemProjectProtectedException("Project '" + name + "' is SYSTEM — cannot close");
        }
        Query query =
                new Query(Criteria.where(F_TENANT).is(tenantId).and(F_NAME).is(name));
        Update update = new Update().set(F_STATUS, ProjectStatus.CLOSED).set(F_PROJECT_GROUP, closedGroupId);
        // Remember the origin only on the first close — a repeated close would
        // otherwise record the archived group as where the project came from.
        if (current.getStatus() != ProjectStatus.CLOSED) {
            update.set(F_ARCHIVED_FROM_GROUP, current.getProjectGroupId());
        }
        ProjectDocument updated = mongoTemplate.findAndModify(
                query, update, FindAndModifyOptions.options().returnNew(true), ProjectDocument.class);
        if (updated == null) {
            throw new ProjectNotFoundException("Project '" + name + "' disappeared during close");
        }
        log.info("Closed project tenantId='{}' name='{}' → group='{}'", tenantId, name, closedGroupId);
        auditService.projectClose(tenantId, name, closedGroupId);
        megadodoService.projectClosed(tenantId, name, /*actor*/ null);
        return updated;
    }

    /**
     * Reopens an archived project: {@link ProjectStatus#CLOSED} back to
     * {@link ProjectStatus#INIT}, {@code projectGroupId} set to
     * {@code projectGroupId} (the caller decides whether the remembered
     * {@link ProjectDocument#getArchivedFromGroupId()} still exists),
     * the remembered origin cleared.
     *
     * <p>Only the status flips here. The workspace {@link #close} disposed
     * is not restored — the next {@code bring} initialises a fresh, empty
     * one. Documents, settings and sessions were never touched by the close.
     *
     * <p>Atomic on {@code status == CLOSED}: two concurrent reopens produce
     * one winner and one {@link ProjectStatusConflictException}.
     *
     * @throws ProjectNotFoundException if the project does not exist
     * @throws ProjectStatusConflictException if the project is not CLOSED
     */
    public ProjectDocument reopen(String tenantId, String name, @Nullable String projectGroupId) {
        Query query = new Query(Criteria.where(F_TENANT)
                .is(tenantId)
                .and(F_NAME)
                .is(name)
                .and(F_STATUS)
                .is(ProjectStatus.CLOSED));
        Update update = new Update()
                .set(F_STATUS, ProjectStatus.INIT)
                .set(F_PROJECT_GROUP, projectGroupId)
                .unset(F_ARCHIVED_FROM_GROUP);
        ProjectDocument updated = mongoTemplate.findAndModify(
                query, update, FindAndModifyOptions.options().returnNew(true), ProjectDocument.class);
        if (updated == null) {
            ProjectDocument actual = repository
                    .findByTenantIdAndName(tenantId, name)
                    .orElseThrow(() -> new ProjectNotFoundException(
                            "Project '" + name + "' not found in tenant '" + tenantId + "'"));
            throw new ProjectStatusConflictException(
                    "Project '" + name + "' is " + actual.getStatus() + " — only an archived project can be reopened");
        }
        log.info("Reopened project tenantId='{}' name='{}' → group='{}'", tenantId, name, projectGroupId);
        auditService.projectReopen(tenantId, name, projectGroupId);
        megadodoService.projectReopened(tenantId, name, /*actor*/ null);
        return updated;
    }

    /**
     * Lists the homeless projects (see {@link #isHomeless}) that are not in a terminal state. They
     * are never started and therefore never show up in {@link #findRunning}, yet their documents
     * still want the per-document work (auto-summary, RAG indexing), which is gated by an atomic
     * claim per document.
     */
    public List<ProjectDocument> findHomelessActive() {
        Query query = new Query(
                Criteria.where(F_NAME).is(TENANT_PROJECT_NAME).and(F_STATUS).ne(ProjectStatus.CLOSED));
        return mongoTemplate.find(query, ProjectDocument.class);
    }

    /** Projects that are loaded: desired and actual state {@code RUNNING}. */
    public List<ProjectDocument> findRunning() {
        Query query = new Query(Criteria.where(F_STATUS)
                .is(ProjectStatus.RUNNING)
                .and(F_ACTUAL_STATE)
                .is(ProjectActualState.RUNNING));
        return mongoTemplate.find(query, ProjectDocument.class);
    }

    /**
     * Projects that should run although nobody asked for them: wanted
     * {@code RUNNING} (or new) and either pinned {@link LifecycleType#PERMANENT}
     * or {@link LifecycleType#AUTO} with background work.
     */
    public List<ProjectDocument> findProjectsNeedingStart() {
        Criteria needsStart = new Criteria()
                .orOperator(
                        Criteria.where(F_LIFECYCLE_TYPE).is(LifecycleType.PERMANENT),
                        Criteria.where(F_LIFECYCLE_TYPE)
                                .is(LifecycleType.AUTO)
                                .and(F_OWNER_REQUIRED)
                                .is(true));
        Query query = new Query(
                new Criteria().andOperator(Criteria.where(F_STATUS).in(WANTS_TO_RUN), needsStart));
        return mongoTemplate.find(query, ProjectDocument.class);
    }

    /** Records what this process is doing with the project; {@code false} when it does not exist. */
    public boolean setActualState(String tenantId, String name, ProjectActualState target) {
        Query query =
                new Query(Criteria.where(F_TENANT).is(tenantId).and(F_NAME).is(name));
        return mongoTemplate
                        .updateFirst(query, new Update().set(F_ACTUAL_STATE, target), ProjectDocument.class)
                        .getMatchedCount()
                > 0;
    }

    /**
     * Marks every project as stopped — at server start, when a previous process
     * may have left others behind. Returns how many were changed.
     */
    public long resetActualStates() {
        Query query = new Query(Criteria.where(F_ACTUAL_STATE).ne(ProjectActualState.STOPPED));
        return mongoTemplate
                .updateMulti(query, new Update().set(F_ACTUAL_STATE, ProjectActualState.STOPPED), ProjectDocument.class)
                .getModifiedCount();
    }

    /** Identity of a project, without the rest of the document. */
    public record ProjectRef(String id, String tenantId, String name) {}

    /**
     * One keyset page of every non-{@code CLOSED} project, ordered by id and
     * strictly after {@code afterId} ({@code null} starts from the beginning).
     * Only the identity fields are read, so walking tens of thousands of
     * projects does not load them. The cursor is the last returned
     * {@link ProjectRef#id()}; an empty page ends the pass.
     *
     * <p>For cluster-wide reconciles that derive per-project data from other
     * collections (the scheduler wakeup index) and therefore cannot start from
     * a flag that may be exactly what is missing.
     */
    public List<ProjectRef> findPageAfter(@Nullable String afterId, int limit) {
        Query query = new Query(Criteria.where(F_STATUS).ne(ProjectStatus.CLOSED));
        if (afterId != null) {
            query.addCriteria(Criteria.where("_id").gt(new org.bson.types.ObjectId(afterId)));
        }
        query.with(org.springframework.data.domain.Sort.by("_id")).limit(limit);
        query.fields().include(F_TENANT).include(F_NAME);
        return mongoTemplate.find(query, ProjectDocument.class).stream()
                .map(p -> new ProjectRef(java.util.Objects.requireNonNull(p.getId()), p.getTenantId(), p.getName()))
                .toList();
    }

    /**
     * Every project currently marked as needing an owner server. Small by
     * construction and index-backed — it is the re-derivation candidate set,
     * not a scan.
     */
    public List<ProjectDocument> findOwnerRequired() {
        return mongoTemplate.find(new Query(Criteria.where(F_OWNER_REQUIRED).is(true)), ProjectDocument.class);
    }

    /**
     * Sets the derived {@code ownerRequired} flag, returning whether the value
     * actually changed. Called by {@code ProjectOwnerRequirementService} after
     * a document under one of the activation-source prefixes changed.
     *
     * <p>Conditional write: the filter includes the negation of the target
     * value, so a recompute that confirms the status quo costs a matched-zero
     * update and no disk write. In steady state — which is almost always —
     * this writes nothing.
     */
    public boolean setOwnerRequired(String tenantId, String name, boolean value) {
        Query query = new Query(Criteria.where(F_TENANT)
                .is(tenantId)
                .and(F_NAME)
                .is(name)
                .and(F_OWNER_REQUIRED)
                .ne(value));
        Update update = new Update().set(F_OWNER_REQUIRED, value);
        return mongoTemplate.updateFirst(query, update, ProjectDocument.class).getModifiedCount() > 0;
    }

    /**
     * Whether the project is {@link LifecycleType#EPHEMERAL}: loaded only on demand, running no scheduler
     * entries or hooks of its own. {@code false} for an unknown project.
     */
    public boolean isEphemeral(String tenantId, String name) {
        return findByTenantAndName(tenantId, name)
                .map(p -> p.getLifecycleType() == LifecycleType.EPHEMERAL)
                .orElse(false);
    }

    /**
     * Atomically switches {@code lifecycleType} between {@link
     * LifecycleType#AUTO}, {@link LifecycleType#EPHEMERAL} and {@link
     * LifecycleType#PERMANENT}. Refuses {@link LifecycleType#HOMELESS}
     * (reserved for the tenant project, see {@link #isHomeless}) and refuses
     * to mutate SYSTEM projects: their lifecycle type is fixed at create.
     * The one exception is a personal hub ({@code _user_<login>}): an operator
     * may pin it to {@link LifecycleType#EPHEMERAL} so an account that costs the
     * customer nothing (a tenant's free administrator) never takes a server by itself.
     *
     * <p>This is the operator override over the derived
     * {@code ownerRequired}; {@code AUTO} hands the decision back to it.
     */
    public ProjectDocument setLifecycleType(String tenantId, String name, LifecycleType value) {
        if (value == LifecycleType.HOMELESS) {
            throw new IllegalArgumentException(
                    "Cannot set lifecycleType=HOMELESS — that is reserved for the tenant project");
        }
        ProjectDocument current = repository
                .findByTenantIdAndName(tenantId, name)
                .orElseThrow(() ->
                        new ProjectNotFoundException("Project '" + name + "' not found in tenant '" + tenantId + "'"));
        if (current.getKind() == ProjectKind.SYSTEM && !name.startsWith(HomeBootstrapService.HUB_PROJECT_NAME_PREFIX)) {
            throw new SystemProjectProtectedException("Project '" + name + "' is SYSTEM — its lifecycleType is fixed");
        }
        Query query =
                new Query(Criteria.where(F_TENANT).is(tenantId).and(F_NAME).is(name));
        Update update = new Update().set(F_LIFECYCLE_TYPE, value);
        ProjectDocument updated = mongoTemplate.findAndModify(
                query, update, FindAndModifyOptions.options().returnNew(true), ProjectDocument.class);
        if (updated == null) {
            throw new ProjectNotFoundException("Project '" + name + "' disappeared during setLifecycleType");
        }
        log.info("Project '{}/{}' lifecycleType {} → {}", tenantId, name, current.getLifecycleType(), value);
        return updated;
    }

    /**
     * Sets or, with {@code null}, removes the project's own runner binding — the one
     * that overrides the tenant's. Called by
     * {@link de.mhus.vance.shared.runner.RunnerBindingService}, which validates.
     *
     * @throws ProjectNotFoundException if the project does not exist
     */
    public ProjectDocument setRunner(String tenantId, String name, @Nullable RunnerBinding binding) {
        Query query =
                new Query(Criteria.where(F_TENANT).is(tenantId).and(F_NAME).is(name));
        Update update = binding == null ? new Update().unset(F_RUNNER) : new Update().set(F_RUNNER, binding);
        ProjectDocument updated = mongoTemplate.findAndModify(
                query, update, FindAndModifyOptions.options().returnNew(true), ProjectDocument.class);
        if (updated == null) {
            throw new ProjectNotFoundException("Project '" + name + "' not found in tenant '" + tenantId + "'");
        }
        return updated;
    }

    /**
     * Names that are safe to be a path segment, because a project name becomes
     * one: the workspace folder is {@code <root>/<tenant>/<project>}.
     *
     * <p>Checked on {@link #rename} and <b>not</b> on {@link #create} — not an
     * oversight. Rename is where an operator types a free string for an
     * existing project, so a {@code ../} there walks the workspace out of its
     * root. Create has the same exposure in principle, but retrofitting the
     * rule would reject names that installations already carry, and breaking
     * existing projects to close a hole nobody has walked through is the worse
     * trade. Tightening create belongs with a migration that can look at what
     * is out there.
     */
    private static final java.util.regex.Pattern PATH_SAFE_NAME =
            java.util.regex.Pattern.compile("[A-Za-z0-9][A-Za-z0-9._-]*");

    private static void requirePathSafeName(String name) {
        if (!PATH_SAFE_NAME.matcher(name).matches() || name.contains("..")) {
            throw new ReservedProjectNameException(
                    "Project name '" + name + "' is not usable as a path segment — letters,"
                            + " digits, '.', '_' and '-' only, starting with a letter or digit,"
                            + " and no '..'. The name becomes a workspace directory.");
        }
    }

    public static class ProjectAlreadyExistsException extends RuntimeException {
        public ProjectAlreadyExistsException(String message) {
            super(message);
        }
    }

    public static class ProjectNotFoundException extends RuntimeException {
        public ProjectNotFoundException(String message) {
            super(message);
        }
    }

    public static class ProjectClosedException extends RuntimeException {
        public ProjectClosedException(String message) {
            super(message);
        }
    }

    public static class ProjectStatusConflictException extends RuntimeException {
        public ProjectStatusConflictException(String message) {
            super(message);
        }
    }

    public static class SystemProjectProtectedException extends RuntimeException {
        public SystemProjectProtectedException(String message) {
            super(message);
        }
    }

    public static class ReservedProjectNameException extends RuntimeException {
        public ReservedProjectNameException(String message) {
            super(message);
        }
    }
}
