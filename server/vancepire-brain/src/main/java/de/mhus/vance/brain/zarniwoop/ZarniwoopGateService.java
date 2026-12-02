package de.mhus.vance.brain.zarniwoop;

import de.mhus.vance.brain.project.ProjectEnginesStopRequested;
import de.mhus.vance.brain.sourceconfig.SourceConfig;
import de.mhus.vance.toolpack.research.SearchScope;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.apache.commons.lang3.StringUtils;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Service;

/**
 * Two-layer enable/disable gate for {@code Zarniwoop} provider
 * instances:
 *
 * <ol>
 *   <li><b>Configured default</b> — {@code enabled} in the source document
 *       (default {@code true}). Persistent, project-cascade. Operators
 *       use this to ship an instance "off by default" (think: an
 *       endpoint that's configured but not in active rotation).</li>
 *   <li><b>Manual override</b> — in-memory, in-memory, scoped per
 *       {@code (tenant, project, instance)}. Set from the Insights
 *       UI to temporarily flip an instance off (or on, when the
 *       configured default keeps it off). Evicted on project suspend
 *       and on server restart.</li>
 * </ol>
 *
 * <p>Resolution: when an override exists it wins outright; otherwise
 * the configured default decides. {@link #isEnabled} is what the
 * dispatcher actually consults — the structured separation is
 * surfaced to the Insights view so the operator sees both layers.
 */
@Service
@RequiredArgsConstructor
@Slf4j
public class ZarniwoopGateService {

    private final SearchProviderFactory providerFactory;

    private final Map<Key, ManualState> overrides = new ConcurrentHashMap<>();

    /** In-memory override values. */
    public enum ManualState {
        ENABLED,
        DISABLED
    }

    /**
     * Composite gate decision the dispatcher and the insights view
     * both consume.
     */
    public record GateDecision(boolean defaultEnabled, Optional<ManualState> override, boolean effectivelyEnabled) {}

    /**
     * Final effective state. Dispatcher calls this. Returns
     * {@code true} unless the operator (document or UI) told it
     * otherwise.
     */
    public boolean isEnabled(SearchScope scope, String instanceId) {
        return resolve(scope, instanceId).effectivelyEnabled();
    }

    /** Full decision — used by {@code ZarniwoopInsightsService}. */
    public GateDecision resolve(SearchScope scope, String instanceId) {
        boolean defaultEnabled = configuredDefault(scope, instanceId);
        Optional<ManualState> override = currentOverride(scope, instanceId);
        boolean effective =
                switch (override.orElse(null)) {
                    case ENABLED -> true;
                    case DISABLED -> false;
                    case null -> defaultEnabled;
                };
        return new GateDecision(defaultEnabled, override, effective);
    }

    /** Set a in-memory manual override on the instance. */
    public void setOverride(SearchScope scope, String instanceId, ManualState state) {
        if (!isValid(scope, instanceId) || state == null) {
            throw new ZarniwoopException("invalid override target");
        }
        overrides.put(keyOf(scope, instanceId), state);
        log.info(
                "Zarniwoop: manual override {} for '{}' on '{}/{}'",
                state,
                instanceId,
                scope.tenantId(),
                scope.projectId());
    }

    /** Drop the manual override; falls back to what the document says. */
    public void clearOverride(SearchScope scope, String instanceId) {
        if (!isValid(scope, instanceId)) return;
        if (overrides.remove(keyOf(scope, instanceId)) != null) {
            log.info(
                    "Zarniwoop: cleared override for '{}' on '{}/{}'", instanceId, scope.tenantId(), scope.projectId());
        }
    }

    public Optional<ManualState> currentOverride(SearchScope scope, String instanceId) {
        if (!isValid(scope, instanceId)) return Optional.empty();
        return Optional.ofNullable(overrides.get(keyOf(scope, instanceId)));
    }

    @EventListener
    public void onProjectStop(ProjectEnginesStopRequested event) {
        if (event == null || StringUtils.isBlank(event.tenantId()) || StringUtils.isBlank(event.projectName())) {
            return;
        }
        overrides
                .keySet()
                .removeIf(k -> k.tenantId.equals(event.tenantId()) && k.projectId.equals(event.projectName()));
        log.debug("Zarniwoop: cleared overrides for '{}/{}' on project stop", event.tenantId(), event.projectName());
    }

    /**
     * What the configuration document says. Default is on — only an explicit
     * {@code enabled: false} turns an endpoint off. An endpoint this project
     * has no document for counts as off: there is nothing to dispatch to.
     */
    private boolean configuredDefault(SearchScope scope, String instanceId) {
        SourceConfig config = providerFactory.config(scope, instanceId);
        return config != null && config.enabled();
    }

    private static boolean isValid(SearchScope scope, String instanceId) {
        return scope != null && !StringUtils.isBlank(scope.projectId()) && !StringUtils.isBlank(instanceId);
    }

    private static Key keyOf(SearchScope scope, String instanceId) {
        return new Key(scope.tenantId(), scope.projectId(), instanceId);
    }

    private record Key(String tenantId, String projectId, String instanceId) {}
}
