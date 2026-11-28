package de.mhus.vance.api.thinkprocess;

import com.fasterxml.jackson.annotation.JsonInclude;
import de.mhus.vance.api.annotations.GenerateTypeScript;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;
import org.jspecify.annotations.Nullable;

/**
 * Body of {@code process-stop}.
 *
 * <p>If {@link #processName} is {@code null} or blank, the brain
 * stops <em>all non-CLOSED children of the session's chat-process</em>
 * — the symmetric counterpart to the {@code process-pause} broadcast.
 * The chat-process itself is never affected by the broadcast variant.
 *
 * <p>If {@code processName} is set, only that single process is
 * stopped (this is the path the orchestrator-only {@code process_stop}
 * brain-tool uses).
 */
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
@JsonInclude(JsonInclude.Include.NON_NULL)
@GenerateTypeScript("thinkprocess")
public class ProcessStopRequest {

    /** Optional — null/blank stops active workers under chat. */
    private @Nullable String processName;
}
