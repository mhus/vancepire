package de.mhus.vance.shared.settings;

import de.mhus.vance.shared.cache.TtlTenantCache;
import de.mhus.vance.shared.home.HomeBootstrapService;
import java.time.Duration;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

/**
 * Operator kill switch backed by a protected {@code vancetope.*} setting in the {@code _tenant}
 * project. A switch is open unless the setting is {@code false}; any other value, or no value,
 * leaves it open. The {@code vancetope.*} namespace is writable only through the admin shell
 * ({@code force} family), so neither a tenant admin nor a user can reopen what the operator closed.
 *
 * <p>Values are read with a short TTL, so a change by the admin shell reaches every server within
 * seconds. This is the one place that pattern lives — callers pass only the key.
 */
@Component
@RequiredArgsConstructor
public class OperatorSwitch {

    static final Duration CACHE_TTL = Duration.ofSeconds(15);

    private record Key(String tenant, String setting) {}

    private final SettingService settings;
    private final TtlTenantCache<Key, Boolean> cache = new TtlTenantCache<>(CACHE_TTL);

    /** Whether the switch named by {@code settingKey} is open for {@code tenant}. */
    public boolean isOpen(String tenant, String settingKey) {
        Boolean open = cache.get(new Key(tenant, settingKey), () -> load(tenant, settingKey));
        return open == null || open;
    }

    private boolean load(String tenant, String settingKey) {
        String raw = settings.forceGetStringValue(
                tenant, SettingService.SCOPE_PROJECT, HomeBootstrapService.TENANT_PROJECT_NAME, settingKey);
        return raw == null || !"false".equalsIgnoreCase(raw.trim());
    }
}
