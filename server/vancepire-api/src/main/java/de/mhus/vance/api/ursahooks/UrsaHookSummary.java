package de.mhus.vance.api.ursahooks;

import com.fasterxml.jackson.annotation.JsonInclude;
import de.mhus.vance.api.annotations.GenerateTypeScript;
import java.time.Instant;
import java.util.List;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;
import org.jspecify.annotations.Nullable;

/**
 * List-view projection of a hook — fields the UI list and the
 * {@code hook_list} agent tool need to render an item without loading
 * the YAML body.
 */
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
@JsonInclude(JsonInclude.Include.NON_NULL)
@GenerateTypeScript("ursahooks")
public class UrsaHookSummary {

    private String name;
    private String event;
    private UrsaHookSource source;

    /**
     * Which {@code TriggerAction} variant this hook fires —
     * {@code "recipe"} / {@code "script"} / {@code "workflow"}.
     */
    private String actionType;

    private boolean enabled;

    /**
     * {@code true} when the project has more active configs than the tenant's count quota allows and this one is
     * among the surplus: it is {@code enabled} as its author wrote it, but it does not run. The oldest configs
     * stay active. Only ever set for a project's own config, never for one inherited from the tenant.
     */
    private boolean overQuota;

    private @Nullable String description;
    private @Nullable List<String> tags;

    /** Timestamp of the most recent run, regardless of outcome. */
    private @Nullable Instant lastRunAt;

    /** Type of the most recent terminal event, e.g. {@code "COMPLETED"}. */
    private @Nullable String lastRunType;
}
