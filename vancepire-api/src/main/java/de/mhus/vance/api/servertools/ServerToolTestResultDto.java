package de.mhus.vance.api.servertools;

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
 * Result of {@code POST …/server-tools/{name}/test} for an MCP server: the
 * tools the server lists for the caller, or why it could not.
 */
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
@JsonInclude(JsonInclude.Include.NON_NULL)
@GenerateTypeScript("server-tools")
public class ServerToolTestResultDto {

    /** {@code true} when the connection worked and {@link #tools} is the server's list. */
    private boolean ok;

    /** Human-readable failure, {@code null} on success. */
    private @Nullable String error;

    /** Local names of the tools the server offers. */
    @Builder.Default
    private List<String> tools = new ArrayList<>();
}
