package de.mhus.vance.shared.magrathea.journal;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;
import org.jspecify.annotations.Nullable;
import tools.jackson.databind.JsonNode;

/**
 * Terminal record for a task. Triggers the
 * {@code MagratheaCompletionEventBus} reaction that evaluates transitions
 * and enqueues the next task (plan §4.0, §6.4).
 *
 * <p>Idempotent append: enforced by a Mongo unique index on
 * {@code (workflowRunId, taskId, type=TaskResultRecord)} so retries
 * after server-crash cannot duplicate the result.
 */
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class TaskResultRecord implements JournalRecord {

    private String state;
    private String taskId;

    /**
     * State-graph outcome — one of {@code success}, {@code failure},
     * or a custom positive outcome ({@code approved}, {@code rejected},
     * {@code fired}, …), or an error kind name from
     * {@link de.mhus.vance.api.magrathea.MagratheaErrorKind} (lowercased).
     */
    private String outcome;

    /** Type-executor output as JSON. {@code storeAs:} reads from here. */
    private @Nullable JsonNode output;

    /** Set on failure outcomes — short human-readable error detail. */
    private @Nullable String errorMessage;

    /** Wall-clock duration between {@link TaskStartedRecord} and this record. */
    private long durationMs;

    /**
     * The task did not run: a debug reader gave the run this result instead of
     * executing the state. Absent in older records, which reads as {@code false}.
     */
    private boolean simulated;
}
