package de.mhus.vance.brain.ai;

import de.mhus.vance.shared.home.HomeBootstrapService;
import de.mhus.vance.shared.settings.SettingService;
import java.time.Duration;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import lombok.extern.slf4j.Slf4j;
import org.jspecify.annotations.Nullable;
import org.springframework.stereotype.Component;

/**
 * Reads {@value #CUSTOM_KEY} from the {@code _tenant} project of the tenant: the lock on the
 * tenant's own models, {@code allowed} (default) or {@code denied}. The key is in the protected
 * {@code vancetope.*} namespace, so the regular read path never shows it and it is read with
 * {@code forceGetStringValue}.
 *
 * <p>Cached for {@link #TTL}.
 */
@Slf4j
@Component
public class SettingTenantModelSource implements TenantModelSource {

    /** Setting key of the own-models lock, {@code _tenant} project of the tenant. */
    public static final String CUSTOM_KEY = "vancetope.model.custom";

    /** Value of {@link #CUSTOM_KEY} that confines the tenant to the bundled catalog. */
    public static final String DENIED = "denied";

    static final Duration TTL = Duration.ofSeconds(30);

    private record Entry(boolean ownModels, long loadedAtNanos) {}

    private final SettingService settings;
    private final Map<String, Entry> cache = new ConcurrentHashMap<>();

    public SettingTenantModelSource(SettingService settings) {
        this.settings = settings;
    }

    @Override
    public boolean ownModelsAllowed(String tenantId) {
        return entry(tenantId).ownModels();
    }

    private Entry entry(String tenantId) {
        long now = System.nanoTime();
        Entry cached = cache.get(tenantId);
        if (cached != null && now - cached.loadedAtNanos() < TTL.toNanos()) {
            return cached;
        }
        Entry loaded;
        try {
            loaded = new Entry(!DENIED.equals(read(tenantId, CUSTOM_KEY)), now);
        } catch (RuntimeException e) {
            // Store hiccup: keep the last answer. With no last answer the lock fails closed (no
            // own models) — it is a restriction, and the fallback is not cached, so it holds only
            // while the store is unreadable.
            log.warn("Model settings of tenant '{}' unreadable, keeping the last answer: {}", tenantId, e.toString());
            return cached != null ? cached : new Entry(false, now);
        }
        cache.put(tenantId, loaded);
        return loaded;
    }

    private @Nullable String read(String tenantId, String key) {
        String value = settings.forceGetStringValue(
                tenantId, SettingService.SCOPE_PROJECT, HomeBootstrapService.TENANT_PROJECT_NAME, key);
        return value == null ? null : value.trim().toLowerCase(Locale.ROOT);
    }
}
