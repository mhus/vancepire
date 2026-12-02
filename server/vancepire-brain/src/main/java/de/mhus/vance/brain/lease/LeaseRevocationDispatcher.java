package de.mhus.vance.brain.lease;

import de.mhus.vance.shared.instance.ProcessInstance;
import de.mhus.vance.shared.lease.LeaseHolderInfo;
import de.mhus.vance.shared.lease.LeaseRevocationListener;
import java.util.List;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

/**
 * Releases the resources behind reaped or revoked lease holders by handing them to their
 * {@code LeaseHandler}. A holder a previous server process left behind is dispatched too, unless
 * its resource was bound to that process and died with it.
 */
@Component
@Slf4j
public class LeaseRevocationDispatcher implements LeaseRevocationListener {

    private final LeaseHandlerRegistry registry;
    private final ProcessInstance instance;

    public LeaseRevocationDispatcher(LeaseHandlerRegistry registry, ProcessInstance instance) {
        this.registry = registry;
        this.instance = instance;
    }

    /**
     * Lazy-reap path: the acquiring thread must not wait for handler work
     * or a server-to-server POST, so the dispatch runs on its own virtual thread.
     */
    @Override
    public void onReaped(List<LeaseHolderInfo> holders) {
        List<LeaseHolderInfo> snapshot = List.copyOf(holders);
        Thread.ofVirtual().name("lease-revoke").start(() -> {
            try {
                dispatch(snapshot);
            } catch (RuntimeException e) {
                log.warn(
                        "lease revoke: dispatch of {} lazily reaped holder(s) failed: {}",
                        snapshot.size(),
                        e.toString());
            }
        });
    }

    /** Synchronous dispatch — the sweeper's path. Per-holder failures are contained. */
    public void dispatch(List<LeaseHolderInfo> holders) {
        for (LeaseHolderInfo info : holders) {
            if (!info.instanceId().equals(instance.id()) && info.instanceBound()) {
                log.info(
                        "lease revoke: the process holding '{}' is gone and the resource was bound to it — "
                                + "nothing to clean",
                        info.token());
                continue;
            }
            registry.dispatch(info);
        }
    }
}
