package de.mhus.vance.addon.brain.nutrimat;

import de.mhus.vance.shared.addon.VanceAddon;
import org.springframework.stereotype.Component;

/** Makes the addon show up in the Insights Addons tab. */
@Component
public class NutrimatAddonMeta implements VanceAddon {

    @Override
    public String id() {
        return "nutrimat";
    }

    @Override
    public String displayName() {
        return "Nutrimat (loop laboratory)";
    }
}
