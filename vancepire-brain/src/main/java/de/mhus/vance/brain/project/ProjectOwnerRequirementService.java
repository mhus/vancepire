package de.mhus.vance.brain.project;

import de.mhus.vance.brain.ursahooks.UrsaHookLoader;
import de.mhus.vance.shared.document.DocumentService;
import de.mhus.vance.shared.project.ProjectDocument;
import de.mhus.vance.shared.project.ProjectService;
import de.mhus.vance.shared.ursascheduler.UrsaSchedulerLoader;
import java.util.List;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Service;

/**
 * Decides whether a project has to be kept on a live server, and keeps the
 * derived {@code ProjectDocument.ownerRequired} flag in sync.
 *
 * <h2>Why derive it</h2>
 * A project needs an owner server exactly when it holds background work that has
 * to keep running — and that is not a preference somebody states, it is a
 * consequence of what the project contains: scheduler entries and hooks. Their
 * configuration <em>is</em> documents, so their presence is the answer.
 *
 * <p>The alternative — an operator flag — was tried and failed silently:
 * {@code lifecycleType=PERMANENT} never got a writer at all, so every project
 * stayed on the default and both recovery paths selected on a value that never
 * existed ({@code planning/project-ownership-lease-design.md} §1.1). A knob you
 * can forget, whose failure mode is a scheduler that quietly stops, is the
 * wrong shape. {@code lifecycleType} survives as an explicit override for the
 * cases derivation cannot know.
 *
 * <p><b>Not the old {@code requiresOwnerPod}.</b> That flag was set by engine
 * lifecycle listeners, which made it circular: it was only set while the
 * project was loaded, so a project had to be running to be recognised as
 * needing to run. Deriving from documents has no loop — a scheduler document
 * exists whether or not its scheduler is registered anywhere.
 */
@Service
@RequiredArgsConstructor
@Slf4j
public class ProjectOwnerRequirementService {

    /**
     * Path prefixes whose presence means "this project has to keep running".
     * When a new kind of background work appears, it belongs in this list, and
     * that is the whole maintenance burden of the derivation.
     *
     * <p><b>The test is "does something have to be armed and waiting", not
     * "does it hang off {@code ProjectEnginesStartRequested}".</b> Four things
     * boot on that event; only two belong here.
     *
     * <ul>
     *   <li><b>Schedulers</b> — a cron that nobody armed does not fire. Nothing
     *       external arrives to remind the cluster, so the server is the only
     *       reason it happens at all.</li>
     *   <li><b>Hooks</b> — {@code UrsaHookDispatcher} reads an in-memory
     *       registry, so a hook that is not registered anywhere cannot fire
     *       either.</li>
     *   <li><b>Event triggers</b> — <em>not</em> here: they are reactive. The
     *       call arrives from outside, and a server that receives one can bring
     *       the project up then ({@code UrsaEventService} does). The cost is a
     *       cold start on the first trigger, which is the right trade against
     *       keeping every webhook-carrying project on a server forever.</li>
     * </ul>
     *
     * <p>So the line is: <b>waiting</b> work needs a server, <b>reactive</b> work
     * brings one when it is needed.
     */
    public static final List<String> ACTIVATION_SOURCE_PREFIXES =
            List.of(UrsaSchedulerLoader.SCHEDULER_PATH_PREFIX, UrsaHookLoader.HOOK_PATH_ROOT);

    /**
     * Only the files the loaders actually read count. A folder marker left by
     * a WebDAV {@code MKCOL}, or a {@code README.md} next to the real entries,
     * must not pin a project to a server.
     */
    public static final String ACTIVATION_SOURCE_SUFFIX = ".yaml";

    private final DocumentService documentService;
    private final ProjectService projectService;
    /** Waiting work that is not a document — see {@link ProjectOwnerRequirementContributor}. */
    private final ObjectProvider<ProjectOwnerRequirementContributor> contributors;

    /**
     * With the wakeup on ({@code vance.project.wakeup.enabled}, default off),
     * scheduler and hook documents no longer pin a project: the next-fire index
     * wakes it for a scheduler and the hook router brings it for an event
     * ({@code cluster-project-management.md} §2.2), and the idle unload gives it
     * back. What still requires an owner is work with neither a date nor an
     * outside trigger — a {@link ProjectOwnerRequirementContributor}.
     *
     * <p>Field injection so the Lombok constructor stays as it is.
     */
    @org.springframework.beans.factory.annotation.Value("${vance.project.wakeup.enabled:false}")
    private boolean wakeupEnabled;

    /** The document prefixes that count as waiting work under the current mode — none with the wakeup on. */
    private List<String> activationPrefixes() {
        return wakeupEnabled ? List.of() : ACTIVATION_SOURCE_PREFIXES;
    }

    /** True when a change to {@code path} could change the answer under the current mode. */
    public boolean isActivationSource(String path) {
        return !wakeupEnabled && isActivationSourcePath(path);
    }

    /** True when {@code path} could change the answer for its project. */
    public static boolean isActivationSourcePath(String path) {
        if (path == null) return false;
        for (String prefix : ACTIVATION_SOURCE_PREFIXES) {
            if (path.startsWith(prefix)) return true;
        }
        return false;
    }

    /**
     * Recomputes the flag for one project and persists it if it changed.
     * Returns the value now in effect.
     *
     * <p>The homeless tenant project never requires an owner: it is never
     * placed, and its scheduler and hook entries are cascade templates that
     * fire in the projects that are up (see
     * {@code ProjectOwnerRequirementListener}).
     *
     * <p>Cost is one {@code exists} query, plus a conditional update that
     * writes nothing when the answer is unchanged — which is the normal case,
     * because most edits under these prefixes change a document that was
     * already there.
     */
    public boolean recompute(String tenantId, String projectId) {
        return derive(tenantId, projectId).required();
    }

    /**
     * {@link #recompute} for the periodic reconcile, which has to know whether it
     * <em>repaired</em> something: returns whether the stored flag changed. In
     * the steady state it does not, and nothing is written.
     */
    public boolean reconcile(String tenantId, String projectId) {
        return derive(tenantId, projectId).changed();
    }

    private record Derived(boolean required, boolean changed) {}

    private Derived derive(String tenantId, String projectId) {
        boolean required = !ProjectService.isHomeless(projectId)
                && (documentService.existsAnyUnderPrefixes(
                                tenantId, projectId, activationPrefixes(), ACTIVATION_SOURCE_SUFFIX)
                        || contributors.orderedStream().anyMatch(c -> c.requiresOwner(tenantId, projectId)));
        boolean changed = projectService.setOwnerRequired(tenantId, projectId, required);
        if (changed) {
            log.info(
                    "Project '{}/{}' ownerRequired → {} (waiting work {})",
                    tenantId,
                    projectId,
                    required,
                    required ? "present" : "gone");
        }
        return new Derived(required, changed);
    }

    /**
     * Re-tests every project that is currently marked as needing an owner and
     * releases the ones that no longer qualify.
     *
     * <p>Two things make this necessary, and both are permanent rather than
     * one-off:
     * <ul>
     *   <li><b>Changes while the brain was down.</b> The flag is maintained
     *       from document events. Delete the last scheduler of a project with
     *       no server running, and no event ever fires — the project would stay
     *       pinned forever.</li>
     *   <li><b>Changes to the rule itself.</b> Which paths count is a design
     *       decision that has already moved twice. A stored derivation has to
     *       be re-derivable, or every correction needs a migration to chase
     *       it.</li>
     * </ul>
     *
     * <p>Deliberately one-directional and therefore cheap: the candidate set
     * is the projects that are <em>already</em> pinned, which is small by
     * construction and index-backed. Newly qualifying projects are picked up by
     * the change event that created their first scheduler — and if that event
     * was missed while the brain was down, the project is dormant anyway and
     * gets its flag on the next edit or bring.
     *
     * @return how many projects were released
     */
    public int releaseNoLongerQualifying() {
        int released = 0;
        for (ProjectDocument project : projectService.findOwnerRequired()) {
            if (!recompute(project.getTenantId(), project.getName())) {
                released++;
            }
        }
        return released;
    }

    /**
     * The other direction of {@link #releaseNoLongerQualifying}, for waiting
     * work that is not a document: re-derives the flag for every project a
     * {@link ProjectOwnerRequirementContributor} reports work in.
     *
     * <p>Document work does not need this — its first scheduler or hook fires
     * the change event that sets the flag. A contributor's work may predate the
     * contributor: a Trillian loop that was created before loops counted as
     * waiting work never asked for a recompute, so its hub stays unplaced, the
     * heartbeat (which only serves held hubs) never reaches it, and the loop
     * falls silent. The candidate set is what the contributors enumerate — the
     * live loops, not every project.
     *
     * <p>A failure for one project is logged and does not stop the others.
     *
     * @return how many projects were newly pinned
     */
    public int pinContributedWork() {
        int pinned = 0;
        for (ProjectOwnerRequirementContributor contributor :
                contributors.orderedStream().toList()) {
            for (ProjectOwnerRequirementContributor.ProjectRef ref : contributor.projectsWithWork()) {
                try {
                    boolean before = projectService
                            .findByTenantAndName(ref.tenantId(), ref.projectId())
                            .map(ProjectDocument::isOwnerRequired)
                            .orElse(true);
                    if (!before && recompute(ref.tenantId(), ref.projectId())) {
                        pinned++;
                    }
                } catch (RuntimeException e) {
                    log.warn(
                            "Could not re-derive ownerRequired of '{}/{}': {}",
                            ref.tenantId(),
                            ref.projectId(),
                            e.toString());
                }
            }
        }
        return pinned;
    }
}
