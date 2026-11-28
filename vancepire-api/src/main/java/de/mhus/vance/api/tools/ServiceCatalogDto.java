package de.mhus.vance.api.tools;

import com.fasterxml.jackson.annotation.JsonInclude;
import de.mhus.vance.api.annotations.GenerateTypeScript;
import java.util.ArrayList;
import java.util.List;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;
import org.jspecify.annotations.Nullable;

/**
 * What the catalog says about a service, in the reader's language: what it is and
 * which of its tools to look at first.
 */
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
@JsonInclude(JsonInclude.Include.NON_NULL)
@GenerateTypeScript("tools")
public class ServiceCatalogDto {

    /** The entry's name — what {@code POST workflow-triggers} takes as {@code service}. */
    private String name;

    private String title;

    private String description;

    /** An icon name of the web UI, or the path of a web UI asset under {@code _vance/webui/} (a logo). */
    private @Nullable String icon;

    @Builder.Default
    private List<ServiceCatalogHighlightDto> highlights = new ArrayList<>();

    /** What the service can start a workflow with. */
    @Builder.Default
    private List<ServiceCatalogTriggerDto> triggers = new ArrayList<>();
}
