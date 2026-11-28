package de.mhus.vance.brain.ai;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import de.mhus.vance.shared.home.HomeBootstrapService;
import de.mhus.vance.shared.settings.SettingService;
import org.junit.jupiter.api.Test;

class SettingTenantModelSourceTest {

    private final SettingService settings = mock(SettingService.class);
    private final SettingTenantModelSource source = new SettingTenantModelSource(settings);

    @Test
    void theAnswerIsCached() {
        stubKey("acme", SettingTenantModelSource.CUSTOM_KEY, "denied");

        source.ownModelsAllowed("acme");
        source.ownModelsAllowed("acme");

        verify(settings, times(1)).forceGetStringValue(any(), any(), any(), any());
    }

    @Test
    void ownModelsAreAllowedUnlessTheTenantSaysDenied() {
        stubKey("acme", SettingTenantModelSource.CUSTOM_KEY, " Denied ");
        stubKey("other", SettingTenantModelSource.CUSTOM_KEY, "allowed");

        assertThat(source.ownModelsAllowed("acme")).isFalse();
        assertThat(source.ownModelsAllowed("other")).isTrue();
        assertThat(source.ownModelsAllowed("unset")).isTrue();
    }

    @Test
    void anUnreadableStoreFailsTheOwnModelsLockClosed() {
        when(settings.forceGetStringValue(any(), any(), any(), any())).thenThrow(new IllegalStateException("down"));

        assertThat(source.ownModelsAllowed("acme")).isFalse();
    }

    private void stubKey(String tenant, String key, String value) {
        when(settings.forceGetStringValue(
                        eq(tenant),
                        eq(SettingService.SCOPE_PROJECT),
                        eq(HomeBootstrapService.TENANT_PROJECT_NAME),
                        eq(key)))
                .thenReturn(value);
    }
}
