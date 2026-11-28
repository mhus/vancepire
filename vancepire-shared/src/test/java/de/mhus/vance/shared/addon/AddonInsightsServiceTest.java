package de.mhus.vance.shared.addon;

import static org.assertj.core.api.Assertions.assertThat;

import de.mhus.vance.api.addon.AddonInsightDto;
import java.util.List;
import org.junit.jupiter.api.Test;

class AddonInsightsServiceTest {

    @Test
    void listsTheLoadedAddonsByName() {
        VanceAddon second = () -> "zeta";
        VanceAddon first = new VanceAddon() {
            @Override
            public String id() {
                return "alpha";
            }

            @Override
            public String displayName() {
                return "Alpha";
            }

            @Override
            public String status() {
                return "running";
            }
        };

        List<AddonInsightDto> rows = new AddonInsightsService(List.of(second, first)).listForInsights();

        assertThat(rows)
                .containsExactly(
                        new AddonInsightDto("alpha", "Alpha", "running"),
                        new AddonInsightDto("zeta", "zeta", null));
    }
}
