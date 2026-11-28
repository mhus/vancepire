package de.mhus.vance.api.kit;

import com.fasterxml.jackson.annotation.JsonInclude;
import de.mhus.vance.api.annotations.GenerateTypeScript;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;
import org.jspecify.annotations.Nullable;

/**
 * Follow-up step the Web-UI / chat-agent should surface after a
 * successful template apply.
 *
 * <p>Today only {@code notice} is defined: a message to show or relay.
 */
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
@JsonInclude(JsonInclude.Include.NON_NULL)
@GenerateTypeScript("kit")
public class ToolTemplatePostInstallDto {

    /** {@code notice} for now. */
    private String kind;

    /** Human-readable instruction line for the UI / agent to display verbatim. */
    private @Nullable String message;
}
