package de.mhus.vance.shared.magrathea;

import de.mhus.vance.shared.magrathea.journal.JournalRecord;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.jspecify.annotations.Nullable;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.stereotype.Service;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.ObjectMapper;

/**
 * Append-only journal owner for the Magrathea workflow subsystem. Holds
 * datahoheit over the {@code magrathea_journal} collection — all writes
 * and reads of journal entries go through this service.
 *
 * <p>Typed {@link JournalRecord} bodies are Jackson-serialised into the
 * generic {@link MagratheaJournalEntry} container. The {@code type} field
 * stores the FQN so {@link #toRecord} can reconstitute the original
 * subtype. Pattern modelled after Nimbus'
 * {@code WWorkflowJournalService} — see
 * {@code planning/archive/workflow-service.md} §3.2.
 *
 * <p>The idempotent {@link #appendIfAbsent} relies on the partial
 * unique index defined on {@link MagratheaJournalEntry} so the second
 * append of a {@code TaskResultRecord} for the same {@code taskId} is
 * silently dropped at the Mongo layer instead of producing a duplicate
 * (plan §11.1).
 */
@Service
@ConditionalOnProperty(value = "vance.services.magrathea", havingValue = "true", matchIfMissing = false)
@RequiredArgsConstructor
@Slf4j
public class MagratheaJournalService {

    private final MagratheaJournalRepository repository;
    private final ObjectMapper objectMapper;

    // ──────────── append ────────────

    /** Append a record that isn't tied to a specific task (status, start, note, …). */
    public MagratheaJournalEntry append(String tenantId, String projectId, String workflowRunId, JournalRecord record) {
        return append(tenantId, projectId, workflowRunId, null, record);
    }

    /** Append a record optionally linked to a task row. */
    public MagratheaJournalEntry append(
            String tenantId, String projectId, String workflowRunId, @Nullable String taskId, JournalRecord record) {
        MagratheaJournalEntry entry = buildEntry(tenantId, projectId, workflowRunId, taskId, record);
        return repository.save(entry);
    }

    /**
     * Append a record that must be unique within
     * {@code (workflowRunId, taskId, type)}. Used for
     * {@code TaskResultRecord} appends so a duplicate completion event
     * (server-reclaim race, retried listener) cannot land twice.
     *
     * @return the saved entry, or {@link Optional#empty()} when Mongo
     *         rejected the insert via the partial-unique index.
     */
    public Optional<MagratheaJournalEntry> appendIfAbsent(
            String tenantId, String projectId, String workflowRunId, String taskId, JournalRecord record) {
        MagratheaJournalEntry entry = buildEntry(tenantId, projectId, workflowRunId, taskId, record);
        try {
            return Optional.of(repository.save(entry));
        } catch (DuplicateKeyException ex) {
            log.debug(
                    "appendIfAbsent: duplicate {} for runId={} taskId={} dropped",
                    record.getClass().getSimpleName(),
                    workflowRunId,
                    taskId);
            return Optional.empty();
        }
    }

    private MagratheaJournalEntry buildEntry(
            String tenantId, String projectId, String workflowRunId, @Nullable String taskId, JournalRecord record) {
        String data;
        try {
            data = objectMapper.writeValueAsString(record);
        } catch (JacksonException ex) {
            throw new IllegalStateException(
                    "Cannot serialise journal record " + record.getClass().getName(), ex);
        }
        return MagratheaJournalEntry.builder()
                .tenantId(tenantId)
                .projectId(projectId)
                .workflowRunId(workflowRunId)
                .taskId(taskId)
                .type(record.getClass().getName())
                .data(data)
                .createdAt(Instant.now())
                .build();
    }

    // ──────────── read ────────────
    //
    // All reads are scoped by (tenantId, projectId, workflowRunId). Even
    // though the run id is a full UUID and globally unique, keying reads
    // on the scope keeps a stray cross-tenant entry (bug, replayed
    // fixture, id reuse) from ever bleeding into another scope's
    // projection (code-review Phase 2 HIGH #5).

    /** All entries for a run, ordered ascending by creation time. */
    public List<MagratheaJournalEntry> read(String tenantId, String projectId, String workflowRunId) {
        return repository.findByTenantIdAndProjectIdAndWorkflowRunIdOrderByCreatedAtAsc(
                tenantId, projectId, workflowRunId);
    }

    /** Entries linked to one task — used by the executor for replay during reclaim. */
    public List<MagratheaJournalEntry> readByTaskId(
            String tenantId, String projectId, String workflowRunId, String taskId) {
        return repository.findByTenantIdAndProjectIdAndWorkflowRunIdAndTaskId(
                tenantId, projectId, workflowRunId, taskId);
    }

    /** When the run started — the timestamp of its first journal entry. */
    public Optional<java.time.Instant> firstCreatedAt(String tenantId, String projectId, String workflowRunId) {
        return repository
                .findFirstByTenantIdAndProjectIdAndWorkflowRunIdOrderByCreatedAtAsc(tenantId, projectId, workflowRunId)
                .map(MagratheaJournalEntry::getCreatedAt);
    }

    /** Count entries of a typed record subclass — used for bounds enforcement. */
    public <T extends JournalRecord> long count(
            String tenantId, String projectId, String workflowRunId, Class<T> recordType) {
        return repository.countByTenantIdAndProjectIdAndWorkflowRunIdAndType(
                tenantId, projectId, workflowRunId, recordType.getName());
    }

    /**
     * Most recent typed record of the given subclass — analog Nimbus'
     * {@code WorkflowContext.getLastJournalRecord(Class)}.
     */
    public <T extends JournalRecord> Optional<T> readLast(
            String tenantId, String projectId, String workflowRunId, Class<T> recordType) {
        return repository
                .findFirstByTenantIdAndProjectIdAndWorkflowRunIdAndTypeOrderByCreatedAtDesc(
                        tenantId, projectId, workflowRunId, recordType.getName())
                .map(entry -> deserialize(entry, recordType));
    }

    /**
     * All entries of the given subclass, in journal order. Useful for
     * variable replay (typed {@link de.mhus.vance.shared.magrathea.journal.VarRecord})
     * and audit trails.
     */
    public <T extends JournalRecord> List<T> readAll(
            String tenantId, String projectId, String workflowRunId, Class<T> recordType) {
        List<MagratheaJournalEntry> entries =
                repository.findByTenantIdAndProjectIdAndWorkflowRunIdAndTypeOrderByCreatedAtAsc(
                        tenantId, projectId, workflowRunId, recordType.getName());
        List<T> out = new ArrayList<>();
        for (MagratheaJournalEntry entry : entries) {
            out.add(deserialize(entry, recordType));
        }
        return out;
    }

    /** Re-hydrate a journal entry's stored body into its typed subclass. */
    public <T extends JournalRecord> T toRecord(MagratheaJournalEntry entry, Class<T> recordType) {
        if (!recordType.getName().equals(entry.getType())) {
            throw new IllegalArgumentException(
                    "Journal entry type '" + entry.getType() + "' does not match requested " + recordType.getName());
        }
        return deserialize(entry, recordType);
    }

    /**
     * Re-hydrate using the FQN stored in the entry — caller does not
     * need to know the concrete subtype up front. Used by the projector
     * when walking the journal end-to-end.
     */
    public Optional<JournalRecord> toRecord(MagratheaJournalEntry entry) {
        try {
            Class<?> clazz = Class.forName(entry.getType());
            if (!JournalRecord.class.isAssignableFrom(clazz)) {
                log.warn("Journal entry type '{}' is not a JournalRecord — skipping", entry.getType());
                return Optional.empty();
            }
            @SuppressWarnings("unchecked")
            Class<? extends JournalRecord> recordType = (Class<? extends JournalRecord>) clazz;
            return Optional.of(deserialize(entry, recordType));
        } catch (ClassNotFoundException ex) {
            log.warn("Journal entry type '{}' is unknown — skipping", entry.getType());
            return Optional.empty();
        }
    }

    private <T extends JournalRecord> T deserialize(MagratheaJournalEntry entry, Class<T> recordType) {
        try {
            return objectMapper.readValue(entry.getData(), recordType);
        } catch (JacksonException ex) {
            throw new IllegalStateException(
                    "Cannot deserialise journal entry id=" + entry.getId() + " as " + recordType.getName(), ex);
        }
    }

    /**
     * Distinct run ids for a tenant/project, newest first — one
     * {@code StartRecord} is written per run, so listing those in
     * {@code createdAt} desc order enumerates the project's runs. Keeps
     * the run-listing behind the owning service instead of a raw
     * {@code magrathea_journal} collection query in the controller.
     */
    public List<String> listRunIds(String tenantId, String projectId, int limit) {
        return repository
                .findByTenantIdAndProjectIdAndTypeOrderByCreatedAtDesc(
                        tenantId,
                        projectId,
                        de.mhus.vance.shared.magrathea.journal.StartRecord.class.getName(),
                        org.springframework.data.domain.PageRequest.of(0, limit))
                .stream()
                .map(MagratheaJournalEntry::getWorkflowRunId)
                .distinct()
                .toList();
    }

    /**
     * The same listing as {@link #listRunIds}, but with each run's
     * {@code StartRecord} already deserialised.
     *
     * <p>Exists because every caller that wants more than the bare id —
     * "which of these runs has this parent", "what was this run called" —
     * otherwise re-reads the very entries this query already loaded, once
     * per run. The record is in hand here; handing back only the id turns
     * one query into {@code 1 + n}.
     *
     * <p>An entry whose body no longer deserialises is skipped: a single
     * unreadable start record must not blank the whole listing.
     */
    public List<RunStart> listRunStarts(String tenantId, String projectId, int limit) {
        List<RunStart> out = new java.util.ArrayList<>();
        java.util.Set<String> seen = new java.util.HashSet<>();
        for (MagratheaJournalEntry entry : repository.findByTenantIdAndProjectIdAndTypeOrderByCreatedAtDesc(
                tenantId,
                projectId,
                de.mhus.vance.shared.magrathea.journal.StartRecord.class.getName(),
                org.springframework.data.domain.PageRequest.of(0, limit))) {
            if (!seen.add(entry.getWorkflowRunId())) {
                continue;
            }
            try {
                out.add(new RunStart(
                        entry.getWorkflowRunId(),
                        toRecord(entry, de.mhus.vance.shared.magrathea.journal.StartRecord.class)));
            } catch (RuntimeException ex) {
                log.warn(
                        "Magrathea journal: unreadable StartRecord for run '{}': {}",
                        entry.getWorkflowRunId(),
                        ex.toString());
            }
        }
        return out;
    }

    /** One run and how it began — see {@link #listRunStarts}. */
    public record RunStart(String workflowRunId, de.mhus.vance.shared.magrathea.journal.StartRecord start) {}

    // ──────────── task execution log ────────────

    /** How a task execution reads from the journal; see {@link #recentTaskExecutions}. */
    public static final String OUTCOME_RUNNING = "running";

    /** A task started more than once (retry or reclaim); only its latest start carries the result. */
    public static final String OUTCOME_RESTARTED = "restarted";

    /**
     * What ran in a project, newest start first: every task start still in
     * the journal window, paired with its result when there is one. This is
     * the cluster-wide answer to "what ran, where, when and for how long" —
     * the journal is shared by all servers, and each start records the server that
     * claimed the task.
     *
     * <p>A start with no result is {@link #OUTCOME_RUNNING}; if the same task
     * started again later, the earlier start is {@link #OUTCOME_RESTARTED}.
     * An entry whose body no longer deserialises is skipped.
     */
    public List<TaskExecution> recentTaskExecutions(String tenantId, String projectId, int limit) {
        List<MagratheaJournalEntry> starts = repository.findByTenantIdAndProjectIdAndTypeOrderByCreatedAtDesc(
                tenantId,
                projectId,
                de.mhus.vance.shared.magrathea.journal.TaskStartedRecord.class.getName(),
                org.springframework.data.domain.PageRequest.of(0, limit));
        if (starts.isEmpty()) {
            return List.of();
        }
        java.time.Instant oldestStart = starts.get(starts.size() - 1).getCreatedAt();
        java.util.Map<String, MagratheaJournalEntry> resultsByTask = new java.util.HashMap<>();
        if (oldestStart != null) {
            for (MagratheaJournalEntry result :
                    repository.findByTenantIdAndProjectIdAndTypeAndCreatedAtGreaterThanEqualOrderByCreatedAtAsc(
                            tenantId,
                            projectId,
                            de.mhus.vance.shared.magrathea.journal.TaskResultRecord.class.getName(),
                            oldestStart)) {
                // Ascending by createdAt: a retried task keeps its latest result.
                resultsByTask.put(taskKey(result.getWorkflowRunId(), result.getTaskId()), result);
            }
        }
        java.util.Map<String, String> workflowByRun = new java.util.HashMap<>();
        for (RunStart run : listRunStarts(tenantId, projectId, RUN_NAME_WINDOW)) {
            workflowByRun.put(run.workflowRunId(), run.start().getWorkflowName());
        }
        List<TaskExecution> out = new java.util.ArrayList<>();
        java.util.Set<String> seen = new java.util.HashSet<>();
        for (MagratheaJournalEntry entry : starts) {
            try {
                de.mhus.vance.shared.magrathea.journal.TaskStartedRecord started =
                        toRecord(entry, de.mhus.vance.shared.magrathea.journal.TaskStartedRecord.class);
                String key = taskKey(entry.getWorkflowRunId(), started.getTaskId());
                boolean latest = seen.add(key);
                MagratheaJournalEntry resultEntry = latest ? resultsByTask.get(key) : null;
                de.mhus.vance.shared.magrathea.journal.TaskResultRecord result = resultEntry == null
                        ? null
                        : toRecord(resultEntry, de.mhus.vance.shared.magrathea.journal.TaskResultRecord.class);
                out.add(new TaskExecution(
                        entry.getWorkflowRunId(),
                        workflowByRun.get(entry.getWorkflowRunId()),
                        started.getState(),
                        started.getTaskType(),
                        started.getClaimedBy() != null ? started.getClaimedBy() : entry.getInstanceId(),
                        entry.getCreatedAt(),
                        resultEntry == null ? null : resultEntry.getCreatedAt(),
                        result == null ? null : result.getDurationMs(),
                        result != null ? result.getOutcome() : latest ? OUTCOME_RUNNING : OUTCOME_RESTARTED));
            } catch (RuntimeException ex) {
                log.warn(
                        "Magrathea journal: unreadable task record in run '{}': {}",
                        entry.getWorkflowRunId(),
                        ex.toString());
            }
        }
        return out;
    }

    private static String taskKey(String workflowRunId, @Nullable String taskId) {
        return workflowRunId + '/' + taskId;
    }

    /** Runs whose workflow name is looked up for {@link #recentTaskExecutions}. */
    private static final int RUN_NAME_WINDOW = 500;

    /** One task start and, if it has ended, its result — see {@link #recentTaskExecutions}. */
    public record TaskExecution(
            String workflowRunId,
            @Nullable String workflowName,
            String state,
            de.mhus.vance.api.magrathea.MagratheaTaskType taskType,
            @Nullable String instanceId,
            @Nullable Instant startedAt,
            @Nullable Instant finishedAt,
            @Nullable Long durationMs,
            String outcome) {}

    // ──────────── admin ────────────

    /** Drop the whole journal of a run — admin / test fixture. */
    public long deleteRun(String tenantId, String projectId, String workflowRunId) {
        return repository.deleteByTenantIdAndProjectIdAndWorkflowRunId(tenantId, projectId, workflowRunId);
    }
}
