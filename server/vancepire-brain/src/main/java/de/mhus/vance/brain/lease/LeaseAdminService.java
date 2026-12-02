package de.mhus.vance.brain.lease;

import de.mhus.vance.api.insights.LeaseCounterInsightsDto;
import de.mhus.vance.api.insights.LeaseHolderInsightsDto;
import de.mhus.vance.api.insights.LeaseInsightsDto;
import de.mhus.vance.shared.lease.LeaseCounter;
import de.mhus.vance.shared.lease.LeaseHolderInfo;
import de.mhus.vance.shared.lease.ResourceLeaseHolderDocument;
import de.mhus.vance.shared.lease.ResourceLeaseService;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.TreeMap;
import de.mhus.vance.shared.instance.ProcessInstance;
import org.springframework.stereotype.Service;

/**
 * The tenant admin's view of the resource leases ({@code specification/public/lease-system.md}
 * §9). A revoke here is a reap on a person's decision and therefore runs the same
 * {@link LeaseRevocationDispatcher} as the sweeper: freeing only the slot would leave the resource
 * running (§5).
 */
@Service
public class LeaseAdminService {

    private final ResourceLeaseService leaseService;
    private final LeaseRevocationDispatcher dispatcher;
    private final ProcessInstance instance;

    public LeaseAdminService(
            ResourceLeaseService leaseService,
            LeaseRevocationDispatcher dispatcher,
            ProcessInstance instance) {
        this.leaseService = leaseService;
        this.dispatcher = dispatcher;
        this.instance = instance;
    }

    /** Holders and tenant-owned counters of one tenant. */
    public LeaseInsightsDto snapshot(String tenantId) {
        List<ResourceLeaseHolderDocument> holders = leaseService.listHolders(tenantId);
        Map<String, Long> booked = bookedPerCounter(leaseService.listHolders());
        return LeaseInsightsDto.builder()
                .holders(holders.stream()
                        .sorted(Comparator.comparing(
                                ResourceLeaseHolderDocument::getAcquiredAt,
                                Comparator.nullsLast(Comparator.naturalOrder())))
                        .map(h -> toHolderDto(h, instance.id().equals(h.getInstanceId())))
                        .toList())
                .counters(leaseService.listCounters(tenantId).stream()
                        .sorted(Comparator.comparing(LeaseCounter::key))
                        .map(c -> toCounterDto(c, booked.getOrDefault(c.key(), 0L)))
                        .toList())
                .build();
    }

    /**
     * Revokes one holder and dispatches its handler synchronously.
     *
     * @param tenantId only a holder of this tenant is revoked
     * @return the revoked holder, empty when there was none to revoke
     */
    public Optional<LeaseHolderInfo> revoke(String token, String tenantId) {
        Optional<LeaseHolderInfo> revoked = leaseService.revoke(token, tenantId).map(LeaseHolderInfo::of);
        revoked.ifPresent(info -> dispatcher.dispatch(List.of(info)));
        return revoked;
    }

    /** Counter key → number of holders that book it; the reference value reconcile corrects towards. */
    static Map<String, Long> bookedPerCounter(List<ResourceLeaseHolderDocument> holders) {
        Map<String, Long> booked = new HashMap<>();
        for (ResourceLeaseHolderDocument holder : holders) {
            for (String key : holder.getLevels()) {
                booked.merge(key, 1L, Long::sum);
            }
        }
        return booked;
    }

    static LeaseHolderInsightsDto toHolderDto(ResourceLeaseHolderDocument holder, boolean holderAlive) {
        Map<String, String> payload = new LinkedHashMap<>();
        if (holder.getPayload() != null) {
            new TreeMap<>(holder.getPayload()).forEach((k, v) -> payload.put(k, String.valueOf(v)));
        }
        return LeaseHolderInsightsDto.builder()
                .token(holder.getToken())
                .state(holder.getState())
                .type(holder.getType())
                .resource(holder.getResource())
                .holderRef(holder.getHolderRef())
                .projectId(holder.getProjectId())
                .userId(holder.getUserId())
                .instanceId(holder.getInstanceId())
                .holderAlive(holderAlive)
                .instanceBound(holder.isInstanceBound())
                .ttlSeconds(holder.getTtlSeconds())
                .acquiredAt(holder.getAcquiredAt())
                .lastSeenAt(holder.getLastSeenAt())
                .payload(payload)
                .build();
    }

    static LeaseCounterInsightsDto toCounterDto(LeaseCounter counter, long booked) {
        return LeaseCounterInsightsDto.builder()
                .resource(counter.resource())
                .level(counter.level())
                .scope(counter.scopeWithinTenant())
                .count(counter.count())
                .booked(booked)
                .updatedAt(counter.updatedAt())
                .build();
    }
}
