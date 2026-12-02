package de.mhus.vance.brain.ursahooks;

import de.mhus.vance.brain.project.ProjectLifecycleService;
import de.mhus.vance.brain.project.ProjectActivationRegistry;
import de.mhus.vance.shared.project.ProjectService;
import jakarta.annotation.PreDestroy;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.context.event.EventListener;
import org.springframework.scheduling.annotation.Async;
import org.springframework.stereotype.Component;

/**
 * Takes a fired hook event to its hooks. A project that is loaded dispatches at once; one that is
 * not, but has an enabled hook for the event, is brought up first — unless it is idle or
 * suspended, which a machine trigger does not end.
 */
@Component
@Slf4j
public class UrsaHookRouter {

    private final UrsaHookRegistry registry;
    private final UrsaHookDispatcher dispatcher;
    private final UrsaHookLoader loader;
    private final ProjectActivationRegistry activationRegistry;
    private final ObjectProvider<ProjectLifecycleService> lifecycleProvider;
    private final ThreadPoolExecutor startPool;

    public UrsaHookRouter(
            UrsaHookRegistry registry,
            UrsaHookDispatcher dispatcher,
            UrsaHookLoader loader,
            ProjectActivationRegistry activationRegistry,
            ObjectProvider<ProjectLifecycleService> lifecycleProvider) {
        this.registry = registry;
        this.dispatcher = dispatcher;
        this.loader = loader;
        this.activationRegistry = activationRegistry;
        this.lifecycleProvider = lifecycleProvider;
        AtomicInteger n = new AtomicInteger();
        this.startPool = new ThreadPoolExecutor(
                2,
                8,
                60,
                TimeUnit.SECONDS,
                new LinkedBlockingQueue<>(500),
                r -> {
                    Thread t = new Thread(r, "vance-hook-route-" + n.incrementAndGet());
                    t.setDaemon(true);
                    return t;
                },
                new ThreadPoolExecutor.AbortPolicy());
    }

    @EventListener
    @Async
    public void onHookFireable(UrsaHookFireableEvent event) {
        route(event);
    }

    /** Entry point — exposed for tests. */
    void route(UrsaHookFireableEvent event) {
        if (!registry.hooksFor(event.tenantId(), event.projectId(), event.event())
                .isEmpty()) {
            dispatcher.dispatch(event);
            return;
        }
        if (activationRegistry.isActive(event.tenantId(), event.projectId())
                || ProjectService.isHomeless(event.projectId())) {
            // loaded, and no hook of this project listens for the event
            log.trace(
                    "Hook event '{}' for '{}/{}': loaded, no hook listens",
                    event.event().wireName(),
                    event.tenantId(),
                    event.projectId());
            return;
        }
        try {
            startPool.execute(() -> routeToStopped(event));
        } catch (RejectedExecutionException e) {
            log.error(
                    "Hook event '{}' for '{}/{}' dropped: routing queue is full",
                    event.event().wireName(),
                    event.tenantId(),
                    event.projectId());
        }
    }

    void routeToStopped(UrsaHookFireableEvent event) {
        try {
            boolean listened = loader.listForEvent(event.tenantId(), event.projectId(), event.event()).stream()
                    .anyMatch(UrsaHookDef::enabled);
            if (!listened) return;
            ProjectLifecycleService lifecycle = lifecycleProvider.getIfAvailable();
            if (lifecycle == null) return;
            if (!lifecycle.bringIfWanted(event.tenantId(), event.projectId())) {
                log.info(
                        "Hook event '{}' for '{}/{}' dropped: the project is not running "
                                + "(a machine trigger does not wake an idle or suspended project)",
                        event.event().wireName(),
                        event.tenantId(),
                        event.projectId());
                return;
            }
            dispatcher.dispatch(event);
        } catch (RuntimeException e) {
            log.warn(
                    "Hook event '{}' for '{}/{}' could not be routed: {}",
                    event.event().wireName(),
                    event.tenantId(),
                    event.projectId(),
                    e.toString());
        }
    }

    @PreDestroy
    void shutdown() {
        startPool.shutdownNow();
    }
}
