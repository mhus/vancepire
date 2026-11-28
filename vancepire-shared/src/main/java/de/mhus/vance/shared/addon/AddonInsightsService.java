package de.mhus.vance.shared.addon;

import de.mhus.vance.api.addon.AddonInsightDto;
import java.util.Comparator;
import java.util.List;
import org.springframework.stereotype.Service;

/** The loaded addons, for the Insights Addons tab. */
@Service
public class AddonInsightsService {

    private final List<VanceAddon> addons;

    public AddonInsightsService(List<VanceAddon> addons) {
        this.addons = List.copyOf(addons);
    }

    /** One row per registered {@link VanceAddon}, ascending by name. */
    public List<AddonInsightDto> listForInsights() {
        return addons.stream()
                .sorted(Comparator.comparing(VanceAddon::id))
                .map(addon -> AddonInsightDto.builder()
                        .name(addon.id())
                        .displayName(addon.displayName())
                        .status(addon.status())
                        .build())
                .toList();
    }
}
