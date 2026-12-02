package de.mhus.vance.brain.project;

import de.mhus.vance.brain.enginemessage.EngineMessageRouter;
import de.mhus.vance.brain.rag.ProjectRagService;
import de.mhus.vance.brain.session.SessionChatBootstrapper;
import de.mhus.vance.brain.session.SessionLifecycleService;
import de.mhus.vance.shared.project.ProjectActualState;
import de.mhus.vance.shared.project.ProjectDocument;
import de.mhus.vance.shared.project.ProjectKind;
import de.mhus.vance.shared.project.ProjectService;
import de.mhus.vance.shared.project.ProjectStatus;
import de.mhus.vance.shared.projectgroup.ProjectGroupService;
import de.mhus.vance.shared.session.SessionDocument;
import de.mhus.vance.shared.session.SessionService;
import de.mhus.vance.shared.thinkprocess.PendingMessageDocument;
import de.mhus.vance.shared.thinkprocess.PendingMessageType;
import de.mhus.vance.shared.thinkprocess.ThinkProcessDocument;
import jakarta.annotation.PreDestroy;
import java.time.Instant;
import java.util.List;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.locks.ReentrantLock;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.jspecify.annotations.Nullable;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.stereotype.Service;

/**
 * Orchestrator for the project lifecycle (see {@code
 * specification/public/project-lifecycle.md}). Wraps these steps:
 *
 * <ul>
 *   <li>{@link #bring} — mark RUNNING and request the engines to start.</li>
 *   <li>{@link #suspend} — request the engines to stop, mark SUSPENDED.</li>
 *   <li>{@link #idle} — the same teardown, desired state IDLE: the system
 *       stopped the project and opening it wakes it again.</li>
 *   <li>{@link #close} — mark CLOSED, move to the archived group, stop the
 *       engines, dispose the project RAG.</li>
 *   <li>{@link #reopen} — CLOSED back to INIT in the group it was archived
 *       from, then {@link #bring}.</li>
 * </ul>
 *
 * <p>Engine start/stop is signalled via Spring events
 * ({@link ProjectEnginesStartRequested} / {@link ProjectEnginesStopRequested}).
 * The stop listeners unload what a project keeps loaded — scheduler entries,
 * hooks, server tools, caches. They do not halt a think process mid-turn; that
 * is the session lifecycle's stop.
 *
 * <p><b>Desired and actual state.</b> {@code ProjectDocument.status} is what
 * somebody wants ({@link ProjectStatus}); {@code actualState} is what the server
 * is doing ({@link ProjectActualState}). The desired state is written first and
 * never by a shutdown; the actual state follows as the project is brought up or
 * taken down.
 *
 * <p>Crash recovery: every transition is idempotent. {@link #bring} re-runs
 * from any non-CLOSED desired state; the actual states a crash left behind are
 * reset to STOPPED at the next start.
 */
@Service
@RequiredArgsConstructor
@Slf4j
public class ProjectLifecycleService {

    private final ProjectService projectService;
    private final SessionService sessionService;
    private final ApplicationEventPublisher eventPublisher;
    /**
     * What this process has started — the only honest source for the {@link #bring}
     * short-circuit. See the class comment there.
     */
    private final ProjectActivationRegistry activationRegistry;
    /**
     * Lazy provider for the project-RAG service — keeps the lifecycle
     * decoupled from RAG bean wiring (embedding-provider settings might
     * not be configured for every deployment) and lets bring/close
     * tolerate a missing or misconfigured RAG without breaking project
     * activation.
     */
    private final ObjectProvider<ProjectRagService> projectRagProvider;
    /**
     * {@link ObjectProvider} so we don't close the bean cycle:
     * {@code SessionChatBootstrapper} → {@code SessionCreateHandler} →
     * already touches a number of services; lazy lookup here keeps this
     * service constructable without forcing eager wiring.
     */
    private final ObjectProvider<SessionChatBootstrapper> chatBootstrapperProvider;
    /** Lazy for the same reason. */
    private final ObjectProvider<EngineMessageRouter> messageRouterProvider;
    /**
     * Seeds the creator of a project as its project ADMIN.
     */
    private final de.mhus.vance.shared.role.RoleBootstrap roleBootstrap;

    private final ProjectGroupService projectGroupService;
    private final ProjectLiveService projectLive;
    /**
     * Lazy — {@code SessionLifecycleService} reaches {@code ThinkEngineService},
     * whose tool graph leads back here. Used by the archive to interrupt and
     * suspend the project's sessions.
     */
    private final ObjectProvider<SessionLifecycleService> sessionLifecycleProvider;

    /**
     * One lock per project key, serialising {@link #bring}. The autostart tick, the machine triggers
     * and the WS handlers all call it and may hit the same project at once. Without the lock both
     * threads pass the "already active" check and start the engines twice. With it the second caller
     * waits and then takes the short-circuit.
     */
    private final ConcurrentHashMap<String, ReentrantLock> bringLocks = new ConcurrentHashMap<>();

    /**
     * Create a new project and bring it to RUNNING in one shot —
     * the workflow that {@link de.mhus.vance.brain.tools.eddie.ProjectCreateTool}
     * (Eddie) and the project-create REST endpoint (Web-UI) share.
     *
     * <p>Returns the {@link ProjectDocument} after both steps finished:
     * inserted into Mongo, status RUNNING.
     *
     * <p>Session and chat-process are <em>not</em> created here — that's
     * {@link #bootstrapChat(BootstrapChatRequest)}, called separately
     * when the caller actually wants a worker to talk to (Eddie does;
     * a Web-UI "new project" button might not).
     *
     * @throws ProjectService.ProjectAlreadyExistsException
     *     when {@code name} already lives in this tenant.
     * @throws ProjectService.ReservedProjectNameException
     *     when {@code name} starts with the reserved system prefix and
     *     {@code kind != SYSTEM}.
     */
    public ProjectDocument create(
            String tenantId,
            String name,
            @Nullable String title,
            @Nullable String projectGroupId,
            @Nullable List<String> teamIds,
            ProjectKind kind,
            @Nullable String createdBy) {
        ProjectDocument created = projectService.create(tenantId, name, title, projectGroupId, teamIds, kind);
        // The tenant project is never started; everything else comes up right away.
        if (!ProjectService.isHomeless(created)) {
            bring(tenantId, name);
        }
        // Re-read: the bring moved the status.
        ProjectDocument saved = projectService
                .findByTenantAndName(tenantId, name)
                .orElseThrow(() ->
                        new ProjectService.ProjectNotFoundException("Project '" + name + "' vanished during create"));
        // Seed the creator as project ADMIN so they can manage the project
        // they just made.
        if (createdBy != null && !createdBy.isBlank() && kind != ProjectKind.SYSTEM) {
            roleBootstrap.grantProjectAdmin(tenantId, saved.getName(), createdBy);
        }
        return saved;
    }

    /**
     * Create a session inside an existing project and spawn its standard
     * chat-process — the second half of what
     * {@link de.mhus.vance.brain.tools.eddie.ProjectCreateTool} does
     * inline today, also reachable from the Web-UI / Foot once they
     * call this through a lifecycle REST endpoint.
     *
     * <p>If {@link BootstrapChatRequest#initialPrompt()} is non-null,
     * the prompt is pushed at the chat-process via
     * {@link EngineMessageRouter} so it's already queued for the first
     * lane turn. Same dispatch path as
     * {@code project_chat_send}.
     */
    public BootstrapResult bootstrapChat(BootstrapChatRequest req) {
        ProjectDocument project = projectService
                .findByTenantAndName(req.tenantId(), req.projectName())
                .orElseThrow(() -> new ProjectService.ProjectNotFoundException(
                        "Project '" + req.projectName() + "' not found in tenant '" + req.tenantId() + "'"));

        SessionDocument session = sessionService.create(
                req.tenantId(),
                req.userId(),
                project.getName(),
                req.displayName(),
                req.profile(),
                req.clientVersion(),
                req.clientName());

        ThinkProcessDocument chat = chatBootstrapperProvider
                .getObject()
                .ensureChatProcess(session, req.parentProcessId())
                .orElseThrow(() -> new IllegalStateException(
                        "Chat-process bootstrap failed for session '" + session.getSessionId() + "'"));

        if (req.initialPrompt() != null && !req.initialPrompt().isBlank()) {
            PendingMessageDocument msg = PendingMessageDocument.builder()
                    .type(PendingMessageType.USER_CHAT_INPUT)
                    .at(Instant.now())
                    .fromUser(req.senderProcessId() == null ? req.userId() : "process:" + req.senderProcessId())
                    .content(req.initialPrompt())
                    .build();
            boolean ok = messageRouterProvider.getObject().dispatch(req.senderProcessId(), chat.getId(), msg);
            if (!ok) {
                log.warn("bootstrapChat: initialPrompt dispatch failed for chat='{}'", chat.getId());
            }
        }

        log.info(
                "bootstrapChat: tenant='{}' project='{}' session='{}' chat='{}' parent='{}' withPrompt={}",
                req.tenantId(),
                project.getName(),
                session.getSessionId(),
                chat.getId(),
                req.parentProcessId(),
                req.initialPrompt() != null);
        return new BootstrapResult(project, session, chat);
    }

    /** Parameter object for {@link #bootstrapChat(BootstrapChatRequest)}. */
    public record BootstrapChatRequest(
            String tenantId,
            String projectName,
            String userId,
            String displayName,
            String profile,
            String clientVersion,
            @Nullable String clientName,
            /**
             * If set, is recorded as the chat-process's {@code parentProcessId}
             * — Eddie passes her own process id so worker
             * {@code ProcessEvent}s route back to her via
             * {@code ParentNotificationListener}. Web-UI / Foot leave it null.
             */
            @Nullable String parentProcessId,
            /** Optional first user-chat-input pushed at the worker. */
            @Nullable String initialPrompt,
            /**
             * Sender id used on the {@code initialPrompt} dispatch; only
             * looked at when {@link #initialPrompt} is set. Eddie passes
             * her process id so the EngineMessage carries proper sender
             * provenance; otherwise pass null.
             */
            @Nullable String senderProcessId) {}

    /** Triple of artefacts {@link #bootstrapChat(BootstrapChatRequest)} produces. */
    public record BootstrapResult(ProjectDocument project, SessionDocument session, ThinkProcessDocument chatProcess) {}

    /**
     * Starts a project: set the desired state to RUNNING and the actual state to STARTING, publish
     * {@link ProjectEnginesStartRequested}, record the actual state as RUNNING. An explicit bring
     * wakes a project from any non-CLOSED desired state, IDLE and SUSPENDED alike.
     *
     * <p><b>Idempotence keys on the activation registry, not on {@code status}.</b> The
     * short-circuit needs "already running <em>in this process</em>", and {@code status} cannot
     * answer that — it is the desired state, and after a restart it still says {@code RUNNING}.
     * Reading it as "nothing to do" would leave scheduler, hooks and tool preload dark.
     *
     * <p>The homeless tenant project (see {@link ProjectService#isHomeless}) is refused: nothing
     * runs there — no engines, no scheduler. Its documents are the cascade layer and are read from
     * Mongo by whichever project needs them.
     *
     * <p>Serialised per project (see {@link #bringLocks}).
     */
    public ProjectDocument bring(String tenantId, String projectName) {
        if (ProjectService.isHomeless(projectName)) {
            throw new ProjectService.SystemProjectProtectedException(
                    "Project '" + projectName + "' is homeless — nothing runs there");
        }
        ReentrantLock lock = bringLocks.computeIfAbsent(
                ProjectActivationRegistry.key(tenantId, projectName), k -> new ReentrantLock());
        lock.lock();
        try {
            return bringLocked(tenantId, projectName);
        } finally {
            lock.unlock();
        }
    }

    private ProjectDocument bringLocked(String tenantId, String projectName) {
        ProjectDocument doc = projectService
                .findByTenantAndName(tenantId, projectName)
                .orElseThrow(() -> new ProjectService.ProjectNotFoundException(
                        "Project '" + projectName + "' not found in tenant '" + tenantId + "'"));
        if (doc.getStatus() == ProjectStatus.CLOSED) {
            throw new ProjectService.ProjectClosedException("Project '" + projectName + "' is CLOSED — cannot start");
        }
        if (doc.getStatus() == ProjectStatus.RUNNING && activationRegistry.isActive(tenantId, projectName)) {
            log.debug("Project '{}/{}' already running", tenantId, projectName);
            return doc;
        }
        // No client can be legitimately bound to a project that is only now
        // coming up: the previous process is gone, or the project was stopped.
        // A stale binding would reject the first reconnect as already bound.
        long unbound = sessionService.unbindAllForProjects(tenantId, List.of(projectName));
        if (unbound > 0) {
            log.info("Project '{}/{}' bring: cleared {} stale session binding(s)", tenantId, projectName, unbound);
        }
        ProjectStatus from = doc.getStatus();
        // The desired state moves first, and as a strict CAS: an explicit
        // suspend or close that landed between the read and this write must win
        // over an implicit bring — "ignore an operator's suspend" is a much
        // worse outcome than "retry the bring on the next tick".
        projectService.transitionStatus(tenantId, projectName, from, ProjectStatus.RUNNING);
        recordActualState(tenantId, projectName, ProjectActualState.STARTING);
        ensureProjectRag(tenantId, projectName);
        eventPublisher.publishEvent(new ProjectEnginesStartRequested(tenantId, projectName));
        // Registered after the start event, so a listener that throws leaves
        // the project un-activated and the next bring retries the whole pass
        // rather than short-circuiting on a half-started project.
        activationRegistry.activate(tenantId, projectName);
        doc = finishBring(tenantId, projectName);
        log.info("Project '{}/{}' brought to RUNNING (was {})", tenantId, projectName, from);
        return doc;
    }

    /**
     * Closes {@link #bring}: re-checks that the desired state is still RUNNING and records the
     * project as running. An operator who suspended or closed the project while it was starting
     * wins over the implicit bring, so this surfaces a conflict.
     */
    private ProjectDocument finishBring(String tenantId, String projectName) {
        ProjectDocument refreshed = projectService
                .findByTenantAndName(tenantId, projectName)
                .orElseThrow(() -> new ProjectService.ProjectNotFoundException(
                        "Project '" + projectName + "' not found in tenant '" + tenantId + "'"));
        if (refreshed.getStatus() != ProjectStatus.RUNNING) {
            log.warn(
                    "Project '{}/{}' bring: desired state changed to {} while starting — surfacing conflict",
                    tenantId,
                    projectName,
                    refreshed.getStatus());
            throw new ProjectService.ProjectStatusConflictException(
                    "Project '" + projectName + "' became " + refreshed.getStatus() + " while it was starting");
        }
        recordActualState(tenantId, projectName, ProjectActualState.RUNNING);
        return projectService.findByTenantAndName(tenantId, projectName).orElse(refreshed);
    }

    /** Records what the server is doing with the project and announces it. */
    private void recordActualState(String tenantId, String projectName, ProjectActualState state) {
        if (projectService.setActualState(tenantId, projectName, state)) {
            projectLive.recordActual(tenantId, projectName, state);
        }
    }

    /**
     * Unloads a running project without changing the <em>intent</em>: the next trigger brings it
     * up again. Not {@link #suspend}, which changes the intent. Nothing project-local stays in the
     * server — files and commands live on the runner.
     *
     * <p>The homeless tenant project never runs and is refused.
     *
     * @return {@code false} when the project is not running
     */
    public boolean release(String tenantId, String projectName) {
        return release(tenantId, projectName, false);
    }

    /**
     * {@link #release}, optionally interrupting and suspending the project's open sessions first
     * ({@link SessionLifecycleService#suspendProjectSessions}).
     */
    public boolean release(String tenantId, String projectName, boolean suspendSessions) {
        if (ProjectService.isHomeless(projectName)) {
            throw new ProjectService.SystemProjectProtectedException(
                    "Project '" + projectName + "' is homeless — it never runs");
        }
        if (!activationRegistry.isActive(tenantId, projectName)) {
            log.debug("Project '{}/{}' release: not running", tenantId, projectName);
            return false;
        }
        stopEngines(tenantId, projectName, suspendSessions);
        log.info("Project '{}/{}' stopped (status unchanged)", tenantId, projectName);
        return true;
    }

    private void stopEngines(String tenantId, String projectName, boolean suspendSessions) {
        if (suspendSessions) {
            suspendSessionsHere(tenantId, projectName);
        }
        recordActualState(tenantId, projectName, ProjectActualState.STOPPING);
        eventPublisher.publishEvent(new ProjectEnginesStopRequested(tenantId, projectName));
        activationRegistry.deactivate(tenantId, projectName);
        recordActualState(tenantId, projectName, ProjectActualState.STOPPED);
    }

    /**
     * Stops a project on purpose: desired state SUSPENDED, engines down. Only an explicit start
     * ({@link #bring} from a session create or an admin resume) brings it back — machine triggers
     * do not.
     *
     * <p>Idempotent on an already-SUSPENDED project that is not running.
     */
    public ProjectDocument suspend(String tenantId, String projectName) {
        return suspend(tenantId, projectName, /*actor*/ null);
    }

    /** As {@link #suspend(String, String)}, recording {@code actor} (the asking user) on the feed row. */
    public ProjectDocument suspend(String tenantId, String projectName, @Nullable String actor) {
        return stopWithIntent(tenantId, projectName, ProjectStatus.SUSPENDED, /*suspendSessions*/ false, actor);
    }

    /**
     * Stops a project because its users stayed away: desired state IDLE, engines down, open
     * sessions suspended. The same teardown as {@link #suspend}. A user opening the project wakes
     * it; events and schedulers do not (see {@link #bringIfWanted}).
     *
     * <p>Idempotent on an already-IDLE project that is not running.
     */
    public ProjectDocument idle(String tenantId, String projectName) {
        return stopWithIntent(tenantId, projectName, ProjectStatus.IDLE, /*suspendSessions*/ true, /*actor*/ null);
    }

    /**
     * Shared teardown of {@link #suspend} and {@link #idle}. The desired state is written first —
     * it is the part that must survive a crash — and then the engines are stopped if the project
     * is running.
     */
    private ProjectDocument stopWithIntent(
            String tenantId,
            String projectName,
            ProjectStatus intent,
            boolean suspendSessions,
            @Nullable String actor) {
        ProjectDocument doc = projectService
                .findByTenantAndName(tenantId, projectName)
                .orElseThrow(() -> new ProjectService.ProjectNotFoundException(
                        "Project '" + projectName + "' not found in tenant '" + tenantId + "'"));
        if (ProjectService.isHomeless(projectName)) {
            // Never brought, so there is nothing to stop.
            log.debug("Homeless project '{}/{}' — {} is a no-op", tenantId, projectName, intent);
            return doc;
        }
        if (doc.getStatus() == ProjectStatus.CLOSED) {
            throw new ProjectService.ProjectStatusConflictException(
                    "Project '" + projectName + "' is CLOSED — cannot set it " + intent);
        }
        boolean changed = doc.getStatus() != intent;
        if (changed) {
            doc = projectService.transitionStatus(tenantId, projectName, doc.getStatus(), intent, actor);
        }
        if (!changed && !activationRegistry.isActive(tenantId, projectName)) {
            log.debug("Project '{}/{}' already {}", tenantId, projectName, intent);
            return doc;
        }
        stopIfRunning(doc, suspendSessions);
        log.info("Project '{}/{}' is now {}", tenantId, projectName, intent);
        return projectService.findByTenantAndName(tenantId, projectName).orElse(doc);
    }

    /**
     * Reopen an archived project — the way back from {@link #close}.
     *
     * <p>Flips CLOSED → INIT, restores the
     * group the project was archived from (ungrouped when that group no
     * longer exists), then places it exactly like a fresh {@link #create}.
     * Documents, settings, sessions and roles were never
     * touched by the close and are all there.
     *
     * @throws ProjectService.ProjectNotFoundException if the project does not exist
     * @throws ProjectService.ProjectStatusConflictException if it is not archived
     */
    public ProjectDocument reopen(String tenantId, String projectName) {
        ProjectDocument current = projectService
                .findByTenantAndName(tenantId, projectName)
                .orElseThrow(() -> new ProjectService.ProjectNotFoundException(
                        "Project '" + projectName + "' not found in tenant '" + tenantId + "'"));
        if (current.getStatus() != ProjectStatus.CLOSED) {
            throw new ProjectService.ProjectStatusConflictException("Project '" + projectName + "' is "
                    + current.getStatus() + " — only an archived project can be reopened");
        }
        String origin = current.getArchivedFromGroupId();
        String group = origin != null && projectGroupService.existsByTenantAndName(tenantId, origin) ? origin : null;
        ProjectDocument reopened = projectService.reopen(tenantId, projectName, group);
        bring(reopened.getTenantId(), reopened.getName());
        return projectService
                .findByTenantAndName(tenantId, projectName)
                .orElseThrow(() -> new ProjectService.ProjectNotFoundException(
                        "Project '" + projectName + "' vanished during reopen"));
    }

    /**
     * Terminate a project: mark CLOSED and move to {@code closedGroupId}, stop its engines, then
     * dispose the project RAG.
     *
     * <p>Order is load-bearing. CLOSED comes first because a bring on a CLOSED project is refused:
     * from that write on nothing can start the project again while it is being torn down.
     *
     * <p>Refuses SYSTEM-kind projects before anything is touched.
     */
    public ProjectDocument close(String tenantId, String projectName, String closedGroupId) {
        if (projectName.startsWith(ProjectService.SYSTEM_NAME_PREFIX)) {
            throw new ProjectService.SystemProjectProtectedException(
                    "Project '" + projectName + "' is a system project — cannot close");
        }
        ProjectDocument doc = projectService.close(tenantId, projectName, closedGroupId);
        stopIfRunning(doc, /*suspendSessions*/ true);
        disposeProjectRag(tenantId, projectName);
        log.info("Project '{}/{}' closed → group '{}'", tenantId, projectName, closedGroupId);
        // Re-read: the teardown above moved the actual state.
        return projectService.findByTenantAndName(tenantId, projectName).orElse(doc);
    }

    /** Stops the project's engines if it is running. */
    private void stopIfRunning(ProjectDocument doc, boolean suspendSessions) {
        if (activationRegistry.isActive(doc.getTenantId(), doc.getName())) {
            stopEngines(doc.getTenantId(), doc.getName(), suspendSessions);
        }
    }

    /**
     * Brings a project up for a machine trigger — an event, a hook, a scheduled wakeup — if it wants
     * to run. A machine never wakes an idle or suspended project: only a person opening it does.
     *
     * @return whether the project is running now
     */
    public boolean bringIfWanted(String tenantId, String projectName) {
        if (ProjectService.isHomeless(projectName)) {
            return false;
        }
        ProjectDocument project =
                projectService.findByTenantAndName(tenantId, projectName).orElse(null);
        if (project == null) {
            return false;
        }
        if (!ProjectService.wantsToRun(project.getStatus())) {
            log.debug(
                    "Project '{}/{}' is {} — a machine trigger does not start it",
                    tenantId,
                    projectName,
                    project.getStatus());
            return false;
        }
        bring(tenantId, projectName);
        return true;
    }

    /** Stops the engines of every running project when the server shuts down; the status stays. */
    @PreDestroy
    void stopAllOnShutdown() {
        for (String key : activationRegistry.snapshot()) {
            int slash = key.indexOf('/');
            if (slash <= 0) continue;
            try {
                stopEngines(key.substring(0, slash), key.substring(slash + 1), /*suspendSessions*/ false);
            } catch (RuntimeException e) {
                log.warn("Stopping project '{}' on shutdown failed: {}", key, e.toString());
            }
        }
    }

    private void suspendSessionsHere(String tenantId, String projectName) {
        try {
            sessionLifecycleProvider.getObject().suspendProjectSessions(tenantId, projectName);
        } catch (RuntimeException e) {
            log.warn("Project '{}/{}': session suspend failed: {}", tenantId, projectName, e.toString());
        }
    }

    /**
     * Best-effort {@code ensureDefaultRag} during bring. A misconfigured
     * embedding provider (no API key, unknown model) must not block the
     * project from reaching RUNNING — the user can fix the setting and
     * trigger reindex from the UI. Logs at warn, never throws.
     */
    private void ensureProjectRag(String tenantId, String projectName) {
        ProjectRagService rag = projectRagProvider.getIfAvailable();
        if (rag == null) return;
        try {
            rag.ensureDefaultRag(tenantId, projectName);
        } catch (RuntimeException e) {
            log.warn(
                    "Project-RAG ensureDefaultRag failed for '{}/{}' — continuing: {}",
                    tenantId,
                    projectName,
                    e.toString());
        }
    }

    /** Best-effort dispose during close — same tolerance reasoning. */
    private void disposeProjectRag(String tenantId, String projectName) {
        ProjectRagService rag = projectRagProvider.getIfAvailable();
        if (rag == null) return;
        try {
            rag.disposeDefaultRag(tenantId, projectName);
        } catch (RuntimeException e) {
            log.warn("Project-RAG disposeDefaultRag failed for '{}/{}': {}", tenantId, projectName, e.toString());
        }
    }
}
