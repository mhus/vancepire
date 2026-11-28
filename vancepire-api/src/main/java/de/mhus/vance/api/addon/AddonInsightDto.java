package de.mhus.vance.api.addon;

import com.fasterxml.jackson.annotation.JsonInclude;
import de.mhus.vance.api.annotations.GenerateTypeScript;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;
import org.jspecify.annotations.Nullable;

/** One addon the running Brain has loaded, as shown in the Insights Addons tab. */
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
@JsonInclude(JsonInclude.Include.NON_NULL)
@GenerateTypeScript("addon")
public class AddonInsightDto {

    /** Stable addon name — the {@code id()} of its {@code VanceAddon} bean. */
    private String name;

    /** Human-readable label from the bean. */
    private String displayName;

    /** Free-form runtime status the addon reports; {@code null} means nothing to report. */
    private @Nullable String status;
}
