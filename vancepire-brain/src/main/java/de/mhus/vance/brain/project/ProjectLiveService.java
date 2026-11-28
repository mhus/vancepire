package de.mhus.vance.brain.project;

import de.mhus.vance.api.projects.ProjectLiveState;
import de.mhus.vance.api.projects.RunnerPhase;
import de.mhus.vance.api.projects.RunnerStatusDto;
import de.mhus.vance.api.ws.SignalFrame;
import de.mhus.vance.brain.permission.SecurityContextFactory;
import de.mhus.vance.brain.ws.signals.SignalBroadcaster;
import de.mhus.vance.shared.livestate.LiveStateStore;
import de.mhus.vance.shared.permission.Action;
import de.mhus.vance.shared.permission.PermissionService;
import de.mhus.vance.shared.permission.Resource;
import de.mhus.vance.shared.project.ProjectActualState;
import de.mhus.vance.shared.project.ProjectDocument;
import de.mhus.vance.shared.messaging.MessagingService;
import de.mhus.vance.shared.runner.RunnerBindingService;
import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.jspecify.annotations.Nullable;
import org.springframework.stereotype.Service;

/**
 * What the user sees of a project and its runner, and the push of changes over the
 * {@code signals} channel on the path {@value #PATH}.
 *
 * <p>Information only. A project's state is its stored actual state; the runner entries come from
 * whoever manages the runners and reach the clients through
 * {@link LiveStateStore#RUNNER_CHANNEL}. Nothing in the lifecycle depends on this, so a failure
 * here is logged and goes no further.
 *
 * <p>Project frames reach only subscribers who may read the project.
 */
@Service
@RequiredArgsConstructor
@Slf4j
public class ProjectLiveService {

    /** Signal path of the status feed; one subscription per client carries every project. */
    public static final String PATH = "_status";

    public static final String SIGNAL_PROJECT = "project-state";
    public static final String SIGNAL_RUNNER = "runner-state";

    private final LiveStateStore store;
    private final SignalBroadcaster signals;
    private final MessagingService messaging;
    private final RunnerBindingService runnerBindings;
    private final PermissionService permissionService;
    private final SecurityContextFactory securityContexts;

    @PostConstruct
    void start() {
        signals.restrictAudience(PATH, (connection, frame) -> {
            if (!SIGNAL_PROJECT.equals(frame.getSignal()) || frame.getData() == null) {
                return true;
            }
            Object project = frame.getData().get("project");
            return project instanceof String name
                    && permissionService.check(
                            securityContexts.fromConnection(connection),
                            new Resource.Project(connection.getTenantId(), name),
                            Action.READ);
        });
        messaging.subscribeAcrossTenants(LiveStateStore.RUNNER_CHANNEL, (topic, body) -> {
            String tenantId = MessagingService.tenantFromTopic(topic);
            store.decodeRunner(body).ifPresent(runner -> signals.broadcastLocal(tenantId, runnerFrame(runner)));
        });
    }

    @PreDestroy
    void stop() {
        messaging.unsubscribeAcrossTenants(LiveStateStore.RUNNER_CHANNEL);
    }

    // ─── writing ────────────────────────────────────────────────────────

    /** Announces what the project is doing now. */
    public void record(String tenantId, String project, ProjectLiveState state) {
        try {
            Map<String, Object> data = new LinkedHashMap<>();
            data.put("project", project);
            data.put("liveState", state.name());
            signals.broadcast(
                    tenantId,
                    SignalFrame.builder()
                            .path(PATH)
                            .signal(SIGNAL_PROJECT)
                            .data(data)
                            .build());
        } catch (RuntimeException e) {
            log.debug("live state of '{}/{}' not announced: {}", tenantId, project, e.toString());
        }
    }

    /** {@link #record} from the lifecycle's actual state. */
    public void recordActual(String tenantId, String project, @Nullable ProjectActualState actual) {
        record(tenantId, project, liveOf(actual));
    }

    private static SignalFrame runnerFrame(RunnerStatusDto runner) {
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("runnerId", runner.getRunnerId());
        data.put("phase", runner.getPhase().name());
        data.put("restarts", runner.getRestarts());
        data.put("lastSeenAtMs", runner.getLastSeenAtMs());
        data.put("observedAtMs", runner.getObservedAtMs());
        data.put("expiresAtMs", runner.getExpiresAtMs());
        return SignalFrame.builder().path(PATH).signal(SIGNAL_RUNNER).data(data).build();
    }

    // ─── reading ────────────────────────────────────────────────────────

    /** The project's entry; empty when nothing vouches for it. */
    /** What the project is doing now. */
    public ProjectLiveState liveStateOf(ProjectDocument project) {
        return liveOf(project.getActualState());
    }

    /** The runner serving the project (its own, else the tenant's), when one is bound. */
    public Optional<RunnerStatusDto> runnerOf(String tenantId, String project) {
        return runnerBindings.resolve(tenantId, project).map(effective -> {
            String runnerId = effective.binding().getRunnerId();
            return store.getRunner(tenantId, runnerId)
                    .orElseGet(() -> RunnerStatusDto.builder()
                            .runnerId(runnerId)
                            .phase(RunnerPhase.UNKNOWN)
                            .build());
        });
    }

    static ProjectLiveState liveOf(@Nullable ProjectActualState actual) {
        if (actual == null) {
            return ProjectLiveState.UNKNOWN;
        }
        return switch (actual) {
            case STOPPED -> ProjectLiveState.STOPPED;
            case STARTING -> ProjectLiveState.STARTING;
            case RUNNING -> ProjectLiveState.RUNNING;
            case STOPPING -> ProjectLiveState.STOPPING;
        };
    }
}
