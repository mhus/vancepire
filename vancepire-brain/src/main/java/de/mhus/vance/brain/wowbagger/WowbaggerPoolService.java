package de.mhus.vance.brain.wowbagger;

import de.mhus.vance.api.chat.ChatRole;
import de.mhus.vance.api.thinkprocess.ThinkProcessStatus;
import de.mhus.vance.brain.tools.ToolDispatcher;
import de.mhus.vance.brain.wowbagger.worker.ChunkContext;
import de.mhus.vance.brain.wowbagger.worker.PreparedWorker;
import de.mhus.vance.brain.wowbagger.worker.WorkerReply;
import de.mhus.vance.brain.wowbagger.worker.WorkerSpec;
import de.mhus.vance.brain.wowbagger.worker.WowbaggerWorkerRegistry;
import de.mhus.vance.shared.chat.ChatMessageDocument;
import de.mhus.vance.shared.chat.ChatMessageService;
import de.mhus.vance.shared.document.DocumentDocument;
import de.mhus.vance.shared.document.DocumentService;
import de.mhus.vance.shared.document.DocumentService.DocumentAlreadyExistsException;
import de.mhus.vance.shared.metric.MetricService;
import de.mhus.vance.shared.thinkprocess.PendingMessageDocument;
import de.mhus.vance.shared.thinkprocess.ThinkProcessDocument;
import de.mhus.vance.shared.thinkprocess.ThinkProcessService;
import de.mhus.vance.toolpack.ToolInvocationContext;
import java.io.IOException;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;
import lombok.extern.slf4j.Slf4j;
import org.jspecify.annotations.Nullable;
import org.springframework.stereotype.Service;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.ObjectMapper;

/**
 * The mechanical side of Wowbagger (§4a.2): a per-process worker-thread pool
 * that rotates chunks off the source file.
 *
 * <p><b>Always present, possibly zero threads.</b> An agent turn starts or
 * stops the pool; every change of {@code threadsDesired} (agent tool, run
 * finish) is applied by the runner at its next tick — surplus threads drain
 * their current chunk, then die; missing ones spawn on demand.
 *
 * <p><b>Concurrency model.</b> The {@link Handle} owns the ONE live
 * {@link WowbaggerState} instance; every mutation (claim, commit, failure,
 * counter) happens under the handle lock, and {@code persist} writes that
 * instance to {@code engineParams} — the DB is persistence, never a second
 * authority while running. Tools and the prompt read the handle's
 * last-persisted snapshot. The chunk docs remain the commit truth (§6.3):
 * on (re-)start the persisted wave reconciles against their presence.
 *
 * <p><bWakeups</b> to the agent: every {@code wakeEveryRecords} committed
 * records, on failure, at run finish and at pool start — a chat-history note
 * plus a pending message (auto-wake of the agent's lane). The wakeup text is
 * the "chunk fertig → Chat-History" vermerk, throttled by the interval.
 */
@Service
@Slf4j
public class WowbaggerPoolService {

    public static final String METRIC_CHUNKS = "vance.wowbagger.chunks";
    public static final String METRIC_RECORDS = "vance.wowbagger.records";
    public static final String METRIC_LLM_CALLS = "vance.wowbagger.llm.calls";
    public static final String METRIC_RETRIES = "vance.wowbagger.retries";

    public static final String ENGINE_STATE_KEY = "wowbaggerState";

    static final String FORMAT_LINES = "lines";
    static final String FORMAT_JSONL = "jsonl";
    static final String RUN_FOLDER_PREFIX = "_wowbagger";

    private static final String OUTCOME_COMMITTED = "committed";
    /** Bundled LightLlm profile used when the structure sets no workerRecipe. */
    private static final String DEFAULT_WORKER_RECIPE = "wowbagger-worker";
    /**
     * Comma-separated worker-model allowlist (patterns with {@code *} wildcards),
     * matched against the resolved {@code providerInstance:modelName}. Read at
     * PROJECT then tenant-{@code _tenant} scope — deliberately NOT at think-process
     * scope, so the agent cannot approve a model for itself via a process setting.
     */
    public static final String ALLOWED_MODELS_KEY = "wowbagger.allowed-models";
    /**
     * Sender identity the pool stamps on its wakeup pending messages. The
     * engine recognises wakeups by this sender and keeps them out of the
     * chat-log append — the pool writes its note to the history itself
     * (see {@link #wakeup}), so the drained copy must not double it.
     */
    public static final String WAKEUP_SENDER = "wowbagger-pool";

    private static final String OUTCOME_FAILED = "failed";
    private static final long TICK_MS = 500;

    /** One chunk's claimed window with its records (transient, worker-local). */
    record Claim(WowbaggerState.WaveChunk chunk, List<String> records) {}

    public record RunView(
            WowbaggerState structure,
            boolean running,
            int threadsActive,
            @Nullable String runError) {}

    /** Per-process run handle — the live state, the lock, the thread list. */
    private static final class Handle {

        final String processId;
        final Object lock = new Object();
        /** Long-lived reader over the source document; used under {@link #lock} only. */
        @Nullable
        DocLineReader sourceReader;
        /** The live state instance while running; mutated only under {@link #lock}. */
        @Nullable
        ThinkProcessDocument process;

        WowbaggerState live = new WowbaggerState();
        volatile boolean running;
        volatile boolean stopRequested;
        volatile int threadsActive;
        volatile @Nullable String runError;
        /** Last agent wakeup of any kind (progress/failure/heartbeat) — the heartbeat base. */
        volatile long lastWakeupAtMs;
        /** Last failure wakeup — the failure-cooldown base. */
        volatile long lastFailureWakeupAtMs;
        /** Force re-run: workers overwrite published chunk docs instead of adopting. */
        volatile boolean forceRun;
        /** The run's worker, prepared once at (re)start; read by every worker thread. */
        volatile @Nullable PreparedWorker worker;

        final AtomicLong sequence = new AtomicLong();
        final List<Worker> workers = new ArrayList<>();

        /**
         * A pool worker thread. Retirement is cooperative: a busy worker is
         * NEVER interrupted — {@code Thread.interrupt()} poisons every
         * subsequent MongoDB operation on that thread ("Interrupted waiting
         * for lock"), so an interrupted worker dies mid-chunk with its claim
         * stuck in the wave. Instead, a surplus or stopped worker sees
         * {@link #retire} at the next loop top, finishes nothing further, and
         * exits cleanly.
         */
        static final class Worker {
            final Thread thread;
            volatile boolean retire;

            Worker(Thread thread) {
                this.thread = thread;
            }

            boolean isAlive() {
                return thread.isAlive();
            }
        }

        Handle(String processId) {
            this.processId = processId;
        }
    }

    private final Map<String, Handle> runs = new ConcurrentHashMap<>();

    private final ThinkProcessService thinkProcessService;
    private final WowbaggerWorkerRegistry workerRegistry;
    private final DocumentService documentService;
    private final ToolDispatcher toolDispatcher;
    private final MetricService metricService;
    private final ObjectMapper objectMapper;
    private final ChatMessageService chatMessageService;
    private final de.mhus.vance.shared.settings.SettingService settingService;

    public WowbaggerPoolService(
            ThinkProcessService thinkProcessService,
            WowbaggerWorkerRegistry workerRegistry,
            DocumentService documentService,
            ToolDispatcher toolDispatcher,
            MetricService metricService,
            ObjectMapper objectMapper,
            ChatMessageService chatMessageService,
            de.mhus.vance.shared.settings.SettingService settingService) {
        this.thinkProcessService = thinkProcessService;
        this.workerRegistry = workerRegistry;
        this.documentService = documentService;
        this.toolDispatcher = toolDispatcher;
        this.metricService = metricService;
        this.objectMapper = objectMapper;
        this.chatMessageService = chatMessageService;
        this.settingService = settingService;
    }

    // ──────────────────── Lifecycle ────────────────────

    /**
     * Starts (or resumes) the pool: loads the persisted structure into a live
     * handle, requeues the un-committed wave (reconcile §6.3), measures the
     * source once and spawns the runner. Sends the start wakeup.
     */
    public RunView start(ThinkProcessDocument process) throws IOException {
        return start(process, false);
    }

    /**
     * {@code force} re-processes the WHOLE source from record 0: pointer,
     * done counters, wave and failure ledger are reset, published chunk docs
     * are overwritten as chunks re-commit. For re-runs with a changed task
     * or worker model; the targeted-repair variant stays
     * {@code wowbagger_start reRunFailed}.
     */
    public RunView start(ThinkProcessDocument process, boolean force) throws IOException {
        return start(process, force, null);
    }

    /**
     * Start with the invoking tool's context. A first start (and every
     * {@code force}) imports the source from the process's work target into the
     * run's source document — that read goes through {@code file_read} and so
     * needs the caller's identity. A resume finds the document and needs none.
     */
    public RunView start(ThinkProcessDocument process, boolean force, @Nullable ToolInvocationContext ctx)
            throws IOException {
        Handle handle = handle(process.getId());
        String sourceNote;
        synchronized (handle.lock) {
            if (handle.running) {
                return view(handle);
            }
            WowbaggerState state = loadState(process);
            if (force) {
                closeSourceReader(handle);
                state.setPointer(0);
                state.setRecordsDone(0);
                state.setRecordsTotal(-1); // re-measure — the source may have changed
                state.setChunksTotal(-1);
                state.getWave().clear();
                state.getRetryQueue().clear();
                state.getFailedChunks().clear();
                state.setFailureCount(0);
                state.getCounters().setWorkerCalls(0);
                state.getCounters().setRetries(0);
                state.getCounters().setFailures(0);
                state.getCounters().setTokensIn(0);
                state.getCounters().setTokensOut(0);
                log.info("Wowbagger pool id='{}' force re-run — full restart from record 0", process.getId());
            } else {
                reconcileWave(process, state);
            }
            // Import the source from the work target into the run's source
            // document (first start / force) — before measuring, so the count
            // is right. From here on the run never touches the target again.
            importWorkerScript(process, state, ctx);
            sourceNote = importSource(process, state, force, ctx);
            if (state.getRecordsTotal() < 0 && !isBlank(state.getSourcePath())) {
                state.setRecordsTotal(sourceReader(handle, process, state).count());
                state.setChunksTotal(
                        (int) ((state.getRecordsTotal() + state.getChunkSize() - 1) / state.getChunkSize()));
            }
            if (isBlank(state.getOutputDocPath())) {
                state.setOutputDocPath(defaultResultPath(process, state.getOutputFormat()));
            }
            state.setFinished(false);
            handle.live = state;
            handle.stopRequested = false;
            handle.runError = null;
            handle.forceRun = force;
            // Worker + cost gate (§ Model approval): the worker is prepared and
            // its model approved before a single record is processed — and
            // before `running` flips true, so a refusal leaves the pool idle.
            // The resolution is persisted even on refusal so the agent (and
            // the user) see WHAT was refused.
            try {
                handle.worker = prepareWorker(process, state);
            } catch (RuntimeException e) {
                persist(process, state);
                throw e;
            }
            handle.running = true;
            persist(process, state);
        }
        Thread runner = new Thread(() -> runLoop(process), "wowbagger-runner-" + process.getId());
        runner.setDaemon(true);
        runner.start();
        wakeup(process, "pool started — " + describe(handle) + (sourceNote == null ? "" : " | " + sourceNote));
        return view(handle);
    }

    /**
     * Stops the pool. Workers drain their current chunk (the in-flight worker
     * call is already paid for — its chunk commits), see {@code stopRequested}
     * at the next loop top and exit. No {@code interrupt()}: an interrupted
     * thread poisons every subsequent MongoDB operation on it
     * ("Interrupted waiting for lock"), so interrupting a busy worker would
     * kill the chunk it is holding instead of draining it.
     */
    public RunView stop(String processId) {
        Handle handle = runs.get(processId);
        if (handle == null) {
            return new RunView(load(processId), false, 0, null);
        }
        synchronized (handle.lock) {
            handle.stopRequested = true;
            handle.running = false;
            closeSourceReader(handle);
        }
        return view(handle);
    }

    /**
     * Re-queues the failed chunks (attempts reset) — the retryFailed knob the
     * agent drives. Idempotent: a call with an empty failure ledger is a no-op
     * returning the current view.
     */
    public RunView reRunFailed(ThinkProcessDocument process) {
        Handle handle = handle(process.getId());
        synchronized (handle.lock) {
            WowbaggerState state = handle.running ? handle.live : loadState(process);
            for (WowbaggerState.WaveChunk failed : state.getFailedChunks()) {
                failed.setAttempts(0);
                failed.setLastError(null);
                state.getRetryQueue().add(failed);
            }
            int requeued = state.getRetryQueue().size();
            state.setFailedChunks(new ArrayList<>());
            state.setFailureCount(0); // the agent acknowledged the failures
            state.setFinished(false);
            // The same worker gate as start: a re-run must not become a bypass.
            PreparedWorker worker;
            try {
                worker = prepareWorker(process, state);
            } catch (RuntimeException e) {
                persist(process, state);
                throw e;
            }
            persist(process, state);
            if (!handle.running) {
                handle.live = state;
                handle.worker = worker;
                handle.running = true;
                handle.stopRequested = false;
                handle.runError = null;
                Thread runner = new Thread(() -> runLoop(process), "wowbagger-runner-" + process.getId());
                runner.setDaemon(true);
                runner.start();
            }
            log.info("Wowbagger pool id='{}' re-run failed: {} chunk(s) requeued", process.getId(), requeued);
            return view(handle);
        }
    }

    /** Whether a pool runner currently spins for the process. */
    public boolean isRunning(String processId) {
        Handle handle = runs.get(processId);
        return handle != null && handle.running;
    }

    /** Latest known structure — the handle snapshot when running, else from the DB. */
    public WowbaggerState structure(String processId) {
        Handle handle = runs.get(processId);
        if (handle != null) {
            synchronized (handle.lock) {
                return handle.live;
            }
        }
        return load(processId);
    }

    RunView view(Handle handle) {
        WowbaggerState s;
        synchronized (handle.lock) {
            s = handle.live;
        }
        int active;
        synchronized (handle.lock) {
            active = handle.threadsActive;
        }
        return new RunView(s, handle.running, active, handle.runError);
    }

    private WowbaggerState load(String processId) {
        return thinkProcessService.findById(processId).map(this::loadState).orElseGet(WowbaggerState::new);
    }

    private Handle handle(String processId) {
        return runs.computeIfAbsent(processId, Handle::new);
    }

    // ──────────────────── The runner ────────────────────

    /**
     * One runner thread per start: ticks, maintains the desired worker count,
     * stops on the stop flag, a framework CLOSE, or run completion (merge +
     * finish wakeup). The runner never touches the process lifecycle — the
     * pool reports, the agent decides.
     */
    private void runLoop(ThinkProcessDocument process) {
        Handle handle = handle(process.getId());
        try {
            while (true) {
                if (handle.stopRequested) {
                    log.info("Wowbagger pool id='{}' stopped by the agent", process.getId());
                    return;
                }
                if (liveStatus(process.getId()) == ThinkProcessStatus.CLOSED) {
                    log.info("Wowbagger pool id='{}' process closed — pool exits", process.getId());
                    synchronized (handle.lock) {
                        handle.running = false;
                    }
                    return;
                }
                WowbaggerState state;
                synchronized (handle.lock) {
                    state = handle.live;
                }
                boolean workRemaining;
                synchronized (handle.lock) {
                    workRemaining =
                            !pointerAtEnd(state) || !state.getRetryQueue().isEmpty();
                }
                syncThreads(process, handle, state, workRemaining);
                reconcileOrphanedWave(process, handle, state);
                boolean drained;
                synchronized (handle.lock) {
                    drained = pointerAtEnd(state)
                            && state.getRetryQueue().isEmpty()
                            && state.getWave().isEmpty()
                            && activeWorkers(handle) == 0
                            && state.getRecordsTotal() >= 0;
                }
                if (drained) {
                    finish(process, handle, state);
                    return;
                }
                maybeHeartbeat(process, handle, state);
                Thread.sleep(TICK_MS);
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } catch (RuntimeException e) {
            log.warn("Wowbagger pool id='{}' runner crashed: {}", process.getId(), e.toString(), e);
            synchronized (handle.lock) {
                handle.running = false;
                handle.runError = e.toString();
            }
            wakeup(process, "pool crashed: " + e.getMessage());
        } finally {
            synchronized (handle.lock) {
                closeSourceReader(handle);
            }
        }
    }

    private static boolean pointerAtEnd(WowbaggerState state) {
        return state.getPointer() >= state.getRecordsTotal();
    }

    /**
     * Applies {@code threadsDesired}: spawns missing workers, retires surplus
     * ones. Spawns only while work remains — a drained pool must not respawn
     * zombies (they would keep the runner's drained check forever at
     * active > 0). Surplus workers are RETIRED, never interrupted: an
     * interrupt poisons the thread's subsequent MongoDB operations, so it
     * would die mid-chunk with its claim stuck in the wave (this is exactly
     * how the first live run lost its last two chunks). A retired worker
     * finishes its current chunk, sees {@code Worker#retire} at the next loop
     * top and exits.
     */
    private void syncThreads(ThinkProcessDocument process, Handle handle, WowbaggerState state, boolean workRemaining) {
        synchronized (handle.lock) {
            handle.workers.removeIf(w -> !w.isAlive());
            handle.threadsActive = handle.workers.size();
            int desired = workRemaining ? Math.max(0, state.getThreadsDesired()) : 0;
            while (handle.workers.size() < desired) {
                final Handle.Worker[] holder = new Handle.Worker[1];
                Thread thread = new Thread(
                        () -> workerLoop(process, holder[0]), "wowbagger-worker-" + handle.sequence.incrementAndGet());
                Handle.Worker worker = new Handle.Worker(thread);
                holder[0] = worker;
                thread.setDaemon(true);
                handle.workers.add(worker);
                thread.start();
            }
            // Retire from the end — the oldest workers keep their claims.
            for (int i = handle.workers.size() - 1; i >= desired; i--) {
                handle.workers.get(i).retire = true;
            }
        }
    }

    private int activeWorkers(Handle handle) {
        handle.workers.removeIf(w -> !w.isAlive());
        return handle.workers.size();
    }

    /**
     * Self-heal for crashed workers: chunks claimed into the wave whose
     * worker died (claim happened, commit never did) are requeued once no
     * worker is left to finish them — the next tick sees work remaining,
     * respawns workers and the chunks get another attempt. A chunk that has
     * burned its retry budget too many times lands in the failure ledger for
     * the agent instead, so a poison chunk cannot loop forever.
     */
    private void reconcileOrphanedWave(ThinkProcessDocument process, Handle handle, WowbaggerState state) {
        synchronized (handle.lock) {
            if (state.getWave().isEmpty() || activeWorkers(handle) > 0) {
                return;
            }
            boolean wake;
            for (WowbaggerState.WaveChunk chunk : state.getWave()) {
                chunk.setAttempts(chunk.getAttempts() + 1);
                chunk.setLastError("worker lost before commit — requeued by the pool");
                if (chunk.getAttempts() > Math.max(0, state.getChunkRetries())) {
                    state.getFailedChunks().add(chunk);
                    state.getCounters().setFailures(state.getCounters().getFailures() + 1);
                    metricService
                            .counter(METRIC_CHUNKS, "outcome", OUTCOME_FAILED)
                            .increment();
                } else {
                    state.getRetryQueue().add(chunk);
                }
            }
            state.setWave(new ArrayList<>());
            state.setFailureCount(state.getFailureCount() + 1);
            persist(process, state);
            wake = failureWakeupDue(handle);
            if (wake) {
                wakeup(
                        process,
                        "orphaned chunk(s) requeued after a worker died — " + state.getFailureCount()
                                + " failure(s) since your last ack");
            }
        }
    }

    /**
     * One worker thread: rotates chunks until the stop flag or its retire flag
     * (thread-count reduction) arrives or the source is drained — the thread
     * then dies by itself; the runner respawns it while desired > 0 and
     * records remain.
     */
    private void workerLoop(ThinkProcessDocument process, Handle.Worker self) {
        Handle handle = handle(process.getId());
        try {
            while (!handle.stopRequested && !self.retire) {
                Claim claim;
                synchronized (handle.lock) {
                    claim = claimNext(process, handle.live);
                }
                if (claim == null) {
                    return; // drained for now — the runner respawns when more work exists
                }
                processClaim(process, claim);
                synchronized (handle.lock) {
                    persist(process, handle.live);
                }
            }
        } catch (RuntimeException e) {
            // The chunk this worker was holding (if any) stays in the wave —
            // the runner tick requeues wave orphans once no worker is left
            // (see reconcileOrphanedWave). No phantom marker here: the crash
            // did not necessarily happen on a chunk at all (it may have hit
            // the post-commit persist, when the chunk is already done).
            log.warn("Wowbagger worker id='{}' crashed: {}", process.getId(), e.toString(), e);
            boolean wake;
            synchronized (handle.lock) {
                handle.live.setFailureCount(handle.live.getFailureCount() + 1);
                persist(process, handle.live);
                wake = failureWakeupDue(handle);
            }
            if (wake) {
                wakeup(
                        process,
                        "worker crashed: " + e.getMessage() + " — " + handle.live.getFailureCount()
                                + " failure(s) since your last ack");
            }
        }
    }

    // ──────────────────── Claim / process / publish ────────────────────

    /**
     * Claims the next window: first from the retry queue (re-fires), then at
     * the pointer. The claim reads the records, registers the chunk in the
     * wave and advances the pointer — atomically under the caller's lock.
     * Returns {@code null} when nothing is claimable (source drained).
     */
    private @Nullable Claim claimNext(ThinkProcessDocument process, WowbaggerState state) {
        if (!state.getRetryQueue().isEmpty()) {
            WowbaggerState.WaveChunk requeued = state.getRetryQueue().removeFirst();
            List<String> records = readWindow(process, state, requeued.getStartRecord(), requeued.getRecordCount());
            if (records.isEmpty()) {
                // Source shrank below the chunk window — park it in the
                // failure ledger so the agent gets the decision the comment
                // always promised. Silently dropping the chunk here would let
                // the run finish with the chunk as an unexplained merge gap.
                requeued.setLastError("source shrank below the chunk window — its records are no longer readable");
                state.getFailedChunks().add(requeued);
                state.setFailureCount(state.getFailureCount() + 1);
                return null;
            }
            state.getWave().add(requeued);
            return new Claim(requeued, records);
        }
        if (state.getRecordsTotal() < 0 || pointerAtEnd(state)) {
            return null;
        }
        List<String> records = readWindow(process, state, state.getPointer(), state.getChunkSize());
        if (records.isEmpty()) {
            state.setRecordsTotal(state.getPointer()); // EOF is authoritative
            return null;
        }
        WowbaggerState.WaveChunk chunk = new WowbaggerState.WaveChunk();
        chunk.setIndex((int) (state.getPointer() / state.getChunkSize()));
        chunk.setStartRecord(state.getPointer());
        chunk.setRecordCount(records.size());
        state.getWave().add(chunk);
        state.setPointer(state.getPointer() + records.size());
        return new Claim(chunk, records);
    }

    /** Reads a window off the run's source document; EOF-authoritative. */
    private List<String> readWindow(ThinkProcessDocument process, WowbaggerState state, long startRecord, int count) {
        try {
            return sourceReader(handle(process.getId()), process, state).read(startRecord, count);
        } catch (IOException e) {
            throw new IllegalStateException("source lost: " + e.getMessage(), e);
        }
    }

    private void processClaim(ThinkProcessDocument process, Claim claim) {
        Handle handle = handle(process.getId());
        WowbaggerState.WaveChunk chunk = claim.chunk();
        boolean failed = false;
        while (true) {
            try {
                validateInputRecords(objectMapper, handle.live, claim.records(), chunk);
                List<String> reply = callWorker(handle, chunk, claim.records());
                publishChunk(process, handle.live, chunk, reply);
                PreparedWorker worker = handle.worker;
                if (worker != null) {
                    worker.onCommit();
                }
                synchronized (handle.lock) {
                    handle.live.getWave().remove(chunk);
                    handle.live.setRecordsDone(handle.live.getRecordsDone() + chunk.getRecordCount());
                    maybeWakeOnProgress(process, handle.live);
                    metricService
                            .counter(METRIC_CHUNKS, "outcome", OUTCOME_COMMITTED)
                            .increment();
                }
                return;
            } catch (RuntimeException e) {
                synchronized (handle.lock) {
                    chunk.setAttempts(chunk.getAttempts() + 1);
                    chunk.setLastError(describeError(e));
                    if (chunk.getAttempts() > handle.live.getChunkRetries()) {
                        failed = true;
                    } else {
                        handle.live
                                .getCounters()
                                .setRetries(handle.live.getCounters().getRetries() + 1);
                    }
                    metricService.counter(METRIC_RETRIES).increment();
                }
                if (failed) {
                    break;
                }
            }
        }
        boolean wake;
        synchronized (handle.lock) {
            handle.live.getWave().remove(chunk);
            handle.live.getFailedChunks().add(chunk);
            handle.live.setFailureCount(handle.live.getFailureCount() + 1);
            handle.live.getCounters().setFailures(handle.live.getCounters().getFailures() + 1);
            persist(process, handle.live);
            wake = failureWakeupDue(handle);
        }
        metricService.counter(METRIC_CHUNKS, "outcome", OUTCOME_FAILED).increment();
        if (wake) {
            wakeup(
                    process,
                    "chunk #" + chunk.getIndex() + " (records " + chunk.getStartRecord() + "–"
                            + (chunk.getStartRecord() + chunk.getRecordCount() - 1) + ") failed after "
                            + chunk.getAttempts() + " attempts: " + chunk.getLastError() + " — "
                            + handle.live.getFailureCount() + " failure(s) since your last ack; "
                            + "the loop continues; decide whether to fix and re-run the failed chunks.");
        }
    }

    /**
     * Failure-cooldown gate (under the handle lock): wake at most once per
     * {@code failureCooldownSeconds}. Every failed chunk still lands in the
     * ledger and bumps the counter — only the notification is throttled.
     */
    private boolean failureWakeupDue(Handle handle) {
        long now = System.currentTimeMillis();
        long cooldownMs = Math.max(0, handle.live.getFailureCooldownSeconds()) * 1000L;
        if (now - handle.lastFailureWakeupAtMs < cooldownMs) {
            return false;
        }
        handle.lastFailureWakeupAtMs = now;
        return true;
    }

    // ──────────────────── Worker + model gate ────────────────────

    /**
     * The worker part of the structure, with the default recipe applied: the
     * explicit {@code workerRecipe}, else the script-worker profile when a
     * {@code workerScript} is set, else the bundled LightLlm worker.
     */
    WorkerSpec workerSpec(ThinkProcessDocument process, WowbaggerState state) {
        String defaultRecipe = isBlank(state.getWorkerScript())
                ? DEFAULT_WORKER_RECIPE
                : de.mhus.vance.brain.wowbagger.worker.ScriptWorker.DEFAULT_RECIPE;
        return new WorkerSpec(
                firstNonBlank(state.getWorkerRecipe(), defaultRecipe),
                state.getTask(),
                state.getMaxTokens(),
                FORMAT_JSONL.equals(inputFormatOf(state)),
                state.isMergeIntoRecord(),
                isBlank(state.getWorkerScript()) ? null : state.getWorkerScript(),
                null,
                state.getMaxCallsPerRecord(),
                allowedModels(process));
    }

    /**
     * Prepares the run's worker and applies the cost gate: the worker type is
     * chosen from the recipe ({@link WowbaggerWorkerRegistry}), and a worker
     * with one fixed model must have it on the allowlist (setting
     * {@value #ALLOWED_MODELS_KEY}). Records {@code workerKind} and
     * {@code resolvedWorkerModel} on the structure — also on a model refusal,
     * so the agent and the user see WHAT was refused. Approval is the operator's
     * setting, never the agent's own decision.
     *
     * @throws IllegalStateException recipe not a worker, preparation failed, or
     *                               model not approved
     */
    public PreparedWorker prepareWorker(ThinkProcessDocument process, WowbaggerState state) {
        PreparedWorker worker = workerRegistry.prepare(process, workerSpec(process, state));
        state.setWorkerKind(worker.kind());
        state.setResolvedWorkerModel(worker.resolvedModel());
        gate(process, worker);
        return worker;
    }

    /**
     * Whether the structure's {@code task} must be set: true unless the
     * worker resolves to a type that ignores it (Zem). Unresolvable workers
     * count as task-driven — start then fails on the worker with its own
     * reason.
     */
    public boolean taskRequired(ThinkProcessDocument process, WowbaggerState state) {
        try {
            return workerRegistry.prepare(process, workerSpec(process, state)).usesTask();
        } catch (RuntimeException e) {
            return true;
        }
    }

    /** Outcome of {@link #switchWorker}: the worker that now runs (or would run, on a check). */
    public record WorkerSwitch(
            String recipeName,
            @Nullable String workerScript,
            String kind,
            @Nullable String model,
            boolean applied) {}

    /**
     * The {@code //wowbagger worker} command's write path: sets the worker
     * recipe/script on the structure — same preparation and gates as
     * {@code wowbagger_configure} — and records a {@code [pool]} note in the
     * history (no wakeup — the agent sees the switch on its next turn). Runs
     * under the pool lock, so it neither races the agent's tools nor needs
     * the process lane (decision F4, planning/archive/wowbagger-workers.md §7a).
     *
     * @param recipe    worker recipe, {@code null} = default for the script setting
     * @param script    worker script in the run's RootDir, {@code null} = none
     * @param checkOnly prepare and gate only, change nothing
     * @throws IllegalStateException pool running, or the worker is refused —
     *                               the structure stays untouched
     */
    public WorkerSwitch switchWorker(
            ThinkProcessDocument process, @Nullable String recipe, @Nullable String script, boolean checkOnly) {
        Handle handle = handle(process.getId());
        synchronized (handle.lock) {
            if (handle.running) {
                throw new IllegalStateException("the pool is running — stop it first (wowbagger_stop); a switch"
                        + " mid-run would mix two workers in one result. To redo everything with the new"
                        + " worker, start again with force: true.");
            }
            WowbaggerState state = loadState(process);
            state.setWorkerRecipe(recipe);
            state.setWorkerScript(script);
            PreparedWorker worker = prepareWorker(process, state);
            WorkerSwitch result = new WorkerSwitch(
                    worker.recipeName(), state.getWorkerScript(), worker.kind(), worker.resolvedModel(), !checkOnly);
            if (!checkOnly) {
                persist(process, state);
                handle.live = state;
                historyNote(
                        process,
                        "the user switched the worker (//wowbagger worker): " + worker.kind() + " — recipe "
                                + worker.recipeName()
                                + (state.getWorkerScript() == null ? "" : ", script " + state.getWorkerScript())
                                + (worker.resolvedModel() == null ? "" : ", model " + worker.resolvedModel()));
            }
            return result;
        }
    }

    /** {@link #prepareWorker} for callers that only need the verdict (configure). */
    public void checkWorker(ThinkProcessDocument process, WowbaggerState state) {
        prepareWorker(process, state);
    }

    /**
     * Non-throwing variant for status views and the {@code //wowbagger}
     * diagnostic. Read-only: the structure is not touched (status views read
     * the live state without the pool lock).
     */
    public boolean isWorkerModelApproved(ThinkProcessDocument process, WowbaggerState state) {
        try {
            gate(process, workerRegistry.prepare(process, workerSpec(process, state)));
            return true;
        } catch (RuntimeException e) {
            return false;
        }
    }

    /** The allowlist check for workers with one fixed model; others gate per call at runtime. */
    private void gate(ThinkProcessDocument process, PreparedWorker worker) {
        String model = worker.resolvedModel();
        if (model == null) {
            return;
        }
        String allowlist = allowedModels(process);
        if (!modelApproved(model, allowlist)) {
            throw new IllegalStateException("worker model '" + model
                    + "' is not approved for Wowbagger — approve it via setting '"
                    + ALLOWED_MODELS_KEY
                    + "' (comma-separated patterns, * wildcards, matched against"
                    + " 'providerInstance:modelName' or the bare model name; configured at project"
                    + " or _tenant scope"
                    + (allowlist == null
                            ? "; currently NO allowlist is set (fail-closed)"
                            : "; current allowlist: '" + allowlist + "'")
                    + ")");
        }
    }

    /**
     * The allowlist setting, read without think-process scope: project first,
     * then the tenant's {@code _tenant} project. {@code null} = nothing approved
     * (fail-closed — a missing allowlist refuses every run).
     */
    private @org.jspecify.annotations.Nullable String allowedModels(ThinkProcessDocument process) {
        String v = settingService.getStringValue(
                process.getTenantId(),
                de.mhus.vance.shared.settings.SettingService.SCOPE_PROJECT,
                process.getProjectId(),
                ALLOWED_MODELS_KEY);
        if (v == null || v.isBlank()) {
            v = settingService.getStringValue(
                    process.getTenantId(),
                    de.mhus.vance.shared.settings.SettingService.SCOPE_PROJECT,
                    de.mhus.vance.shared.home.HomeBootstrapService.TENANT_PROJECT_NAME,
                    ALLOWED_MODELS_KEY);
        }
        return v == null || v.isBlank() ? null : v;
    }

    /**
     * Pattern match: comma-separated patterns, {@code *} wildcards,
     * case-insensitive, against the full {@code providerInstance:modelName}
     * and the bare {@code modelName} alike — {@code acme-coding-pro} and
     * {@code coding-proxy:*} both work. A {@code null}/blank allowlist approves
     * nothing (fail-closed).
     */
    static boolean modelApproved(String resolvedModel, @org.jspecify.annotations.Nullable String allowlistCsv) {
        return de.mhus.vance.brain.ai.ModelAllowlist.approved(resolvedModel, allowlistCsv);
    }

    /** Convention path of the run's source document (mirrors the chunk docs). */
    static String sourceDocPath(String processId, @Nullable String format) {
        String suffix = FORMAT_JSONL.equals(firstNonBlank(format, FORMAT_JSONL)) ? ".jsonl" : ".txt";
        return RUN_FOLDER_PREFIX + "/" + processId + "/source" + suffix;
    }

    /**
     * The run's source lives as a document, not as a file on the work target:
     * documents are the one medium every deployment shares (no workspace, no
     * in-memory files), they survive server switches and a client disconnect, and
     * the pool reads them as a stream.
     *
     * <p>A first start — or {@code force}, which re-measures a possibly changed
     * source — copies the file at {@code sourcePath} from the process's work
     * target ({@code file_read} dispatches on CLIENT/DAEMON/RUNNER/WORK itself)
     * into {@code _wowbagger/<run>/source.*}. A resume finds the document and
     * leaves the target alone. The copy is streamed page by page, never held
     * whole in memory.
     *
     * @return a note for the start wakeup, or {@code null}
     */
    private @Nullable String importSource(
            ThinkProcessDocument process, WowbaggerState state, boolean force, @Nullable ToolInvocationContext ctx)
            throws IOException {
        if (isBlank(state.getSourcePath())) {
            return null;
        }
        String docPath = sourceDocPath(process.getId(), inputFormatOf(state));
        Optional<DocumentDocument> existing =
                documentService.findByPath(process.getTenantId(), process.getProjectId(), docPath);
        if (existing.isPresent() && !force) {
            return null;
        }
        if (ctx == null) {
            throw new IOException("the source has not been imported yet — start the run with wowbagger_start");
        }
        var actor = de.mhus.vance.shared.permission.WriteActor.SYSTEM;
        long bytes;
        try (CountingInputStream counting =
                new CountingInputStream(new TargetFileStream(state.getSourcePath(), params -> fileRead(ctx, params)))) {
            if (existing.isPresent()) {
                documentService.replaceContent(
                        existing.get().getId(), counting, null, DocumentService.TOOL_IDENTITY, actor);
            } else {
                documentService.create(
                        process.getTenantId(),
                        process.getProjectId(),
                        docPath,
                        "Wowbagger source",
                        List.of("wowbagger", "source"),
                        null,
                        counting,
                        "wowbagger:" + process.getId(),
                        actor);
            }
            bytes = counting.total();
        }
        log.info(
                "Wowbagger pool id='{}' imported source '{}' ({} bytes)",
                process.getId(),
                state.getSourcePath(),
                bytes);
        return "source imported from '" + state.getSourcePath() + "' (" + (bytes / 1024) + " KB) — the run now reads "
                + "the document " + docPath + ", the file is no longer needed";
    }

    /**
     * Imports the structure's {@code workerScript} from the work target into
     * {@code _wowbagger/<run>/worker-script}, so a script worker — like the
     * source — never reads the target during a run. Scripts are small, so this
     * runs on every configure/check/start (the agent edits it between runs).
     * A no-op without a script or without a caller context (resume).
     */
    public void importWorkerScript(
            ThinkProcessDocument process, WowbaggerState state, @Nullable ToolInvocationContext ctx)
            throws IOException {
        if (isBlank(state.getWorkerScript()) || ctx == null) {
            return;
        }
        String docPath = de.mhus.vance.brain.wowbagger.worker.ScriptWorker.scriptDocPath(process.getId());
        var actor = de.mhus.vance.shared.permission.WriteActor.SYSTEM;
        try (InputStream in = new TargetFileStream(state.getWorkerScript(), params -> fileRead(ctx, params))) {
            Optional<DocumentDocument> existing =
                    documentService.findByPath(process.getTenantId(), process.getProjectId(), docPath);
            if (existing.isPresent()) {
                documentService.replaceContent(existing.get().getId(), in, null, DocumentService.TOOL_IDENTITY, actor);
            } else {
                documentService.create(
                        process.getTenantId(),
                        process.getProjectId(),
                        docPath,
                        "Wowbagger worker script",
                        List.of("wowbagger", "worker-script"),
                        null,
                        in,
                        "wowbagger:" + process.getId(),
                        actor);
            }
        }
    }

    /** {@code file_read} as the active work target serves it. */
    private Map<String, Object> fileRead(ToolInvocationContext ctx, Map<String, Object> params) {
        return toolDispatcher.invoke("file_read", params, ctx);
    }

    /** The run's long-lived source reader, created on first use; call under the handle lock. */
    private DocLineReader sourceReader(Handle handle, ThinkProcessDocument process, WowbaggerState state) {
        DocLineReader reader = handle.sourceReader;
        if (reader == null) {
            String docPath = sourceDocPath(process.getId(), inputFormatOf(state));
            reader = new DocLineReader(() -> {
                DocumentDocument doc = documentService
                        .findByPath(process.getTenantId(), process.getProjectId(), docPath)
                        .orElseThrow(() -> new IOException("source document '" + docPath
                                + "' is missing — start the run again so the source is imported"));
                return documentService.loadContent(doc);
            });
            handle.sourceReader = reader;
        }
        return reader;
    }

    /** Counts the bytes that pass through, for the import note. */
    private static final class CountingInputStream extends java.io.FilterInputStream {
        private long total;

        CountingInputStream(InputStream in) {
            super(in);
        }

        long total() {
            return total;
        }

        @Override
        public int read() throws IOException {
            int b = super.read();
            if (b >= 0) {
                total++;
            }
            return b;
        }

        @Override
        public int read(byte[] buf, int off, int len) throws IOException {
            int n = super.read(buf, off, len);
            if (n > 0) {
                total += n;
            }
            return n;
        }
    }

    @SuppressWarnings("PMD.CloseResource") // local view of the field, closed right below
    private static void closeSourceReader(Handle handle) {
        DocLineReader reader = handle.sourceReader;
        handle.sourceReader = null;
        if (reader != null) {
            reader.close();
        }
    }

    private static String inputFormatOf(WowbaggerState state) {
        return firstNonBlank(state.getInputFormat(), FORMAT_LINES);
    }

    /**
     * Preflight for {@code wowbagger_check}: everything the agent wants to
     * verify BEFORE starting — source readable in the run root, every record
     * valid against the input contract (JSONL: one object per line), record
     * count, structure completeness, worker model + approval. Read-only:
     * no persist, no worker call; the source is streamed, not loaded.
     */
    public Map<String, Object> preflight(
            ThinkProcessDocument process, WowbaggerState state, @Nullable ToolInvocationContext ctx) {
        Map<String, Object> report = new LinkedHashMap<>();
        List<String> problems = new ArrayList<>();
        long records = -1;
        long invalid = 0;
        List<String> invalidSamples = new ArrayList<>();
        List<String> sampleRecords = new ArrayList<>();
        try {
            importWorkerScript(process, state, ctx);
        } catch (IOException | RuntimeException e) {
            problems.add("worker script unreadable: " + describeError(e));
        }
        if (state.getSourcePath() == null || state.getSourcePath().isBlank()) {
            problems.add("source is not set");
        } else {
            try {
                // The run reads its imported document; before the first start
                // there is none, so the preflight streams the file at the work
                // target instead — the same bytes the import would copy.
                String docPath = sourceDocPath(process.getId(), inputFormatOf(state));
                Optional<DocumentDocument> imported =
                        documentService.findByPath(process.getTenantId(), process.getProjectId(), docPath);
                InputStream in;
                if (imported.isPresent()) {
                    in = documentService.loadContent(imported.get());
                } else if (ctx == null) {
                    throw new IOException("the source has not been imported yet");
                } else {
                    in = new TargetFileStream(state.getSourcePath(), params -> fileRead(ctx, params));
                }
                {
                    boolean jsonl = FORMAT_JSONL.equals(firstNonBlank(state.getInputFormat(), FORMAT_LINES));
                    records = 0;
                    try (java.io.BufferedReader reader = new java.io.BufferedReader(
                            new java.io.InputStreamReader(in, java.nio.charset.StandardCharsets.UTF_8))) {
                        String line;
                        while ((line = reader.readLine()) != null) {
                            records++;
                            if (jsonl) {
                                boolean valid;
                                try {
                                    objectMapper.readValue(line, Map.class);
                                    valid = true;
                                } catch (tools.jackson.core.JacksonException e) {
                                    valid = false;
                                }
                                if (!valid) {
                                    invalid++;
                                    if (invalidSamples.size() < 5) {
                                        invalidSamples.add("record " + (records - 1) + ": " + truncate(line, 120));
                                    }
                                }
                            }
                            if (sampleRecords.size() < 2 && !line.isBlank()) {
                                sampleRecords.add(truncate(line, 200));
                            }
                        }
                    }
                    if (jsonl && invalid > 0) {
                        problems.add(invalid + " of " + records
                                + " records are not JSON objects (inputFormat jsonl requires exactly one"
                                + " record per line)");
                    }
                }
            } catch (IOException | RuntimeException e) {
                problems.add("source unreadable: " + describeError(e));
            }
        }
        String model = null;
        String kind = null;
        Boolean approved = null;
        boolean taskRequired = true;
        try {
            PreparedWorker worker = workerRegistry.prepare(process, workerSpec(process, state));
            kind = worker.kind();
            taskRequired = worker.usesTask();
            model = worker.resolvedModel();
            try {
                gate(process, worker);
                approved = true;
            } catch (IllegalStateException e) {
                approved = false;
                problems.add(e.getMessage());
            }
        } catch (RuntimeException e) {
            problems.add("worker not runnable: " + describeError(e));
        }
        if (taskRequired && (state.getTask() == null || state.getTask().isBlank())) {
            problems.add(0, "task is not set");
        }
        report.put("ready", problems.isEmpty());
        report.put("problems", problems);
        report.put("recordsTotal", records);
        report.put("invalidRecords", invalid);
        report.put("invalidSamples", invalidSamples);
        report.put("sampleRecords", sampleRecords);
        report.put("inputFormat", inputFormatOf(state));
        // Where the run reads its source from: the imported document, or not yet.
        String sourceDoc = sourceDocPath(process.getId(), inputFormatOf(state));
        boolean imported = documentService
                .findByPath(process.getTenantId(), process.getProjectId(), sourceDoc)
                .isPresent();
        report.put(
                "sourceImported", imported ? "document (" + sourceDoc + ")" : "not yet — wowbagger_start imports it");
        report.put("workerKind", kind);
        report.put("workerModel", model);
        report.put("modelApproved", approved);
        report.put(
                "chunksTotal",
                records >= 0 && state.getChunkSize() > 0
                        ? (int) ((records + state.getChunkSize() - 1) / state.getChunkSize())
                        : null);
        return report;
    }

    /**
     * Heartbeat: while the run is grinding, wake the agent for a check-in
     * when nothing else produced news for {@code wakeEverySeconds}. Progress
     * and failure wakeups refresh the base, so a chatty run never heartbeats
     * — this is for long silent stretches (provider stalls, slow chunks).
     */
    private void maybeHeartbeat(ThinkProcessDocument process, Handle handle, WowbaggerState state) {
        int every = Math.max(0, state.getWakeEverySeconds());
        if (every == 0) {
            return;
        }
        long now = System.currentTimeMillis();
        if (now - handle.lastWakeupAtMs < every * 1000L) {
            return;
        }
        wakeup(
                process,
                "heartbeat (" + every + "s without news): " + describe(handle) + ", " + state.getRecordsDone()
                        + " of " + state.getRecordsTotal() + " committed (" + percent(state) + "), "
                        + state.getFailedChunks().size() + " failed chunk(s) — check whether the run is still "
                        + "healthy (provider rate limits, output quality).");
    }

    private void maybeWakeOnProgress(ThinkProcessDocument process, WowbaggerState state) {
        int every = Math.max(0, state.getWakeEveryRecords());
        if (every == 0) {
            return;
        }
        long done = state.getRecordsDone();
        if (done / every > (done - 1) / every || done == state.getRecordsTotal()) {
            wakeup(
                    process,
                    "progress: " + done + " of " + state.getRecordsTotal() + " records committed (" + percent(state)
                            + ")");
        }
    }

    private String percent(WowbaggerState state) {
        if (state.getRecordsTotal() <= 0) {
            return "?%";
        }
        return Math.round(state.getRecordsDone() * 100.0 / state.getRecordsTotal()) + "%";
    }

    private String describe(Handle handle) {
        WowbaggerState s = handle.live;
        return s.getThreadsDesired() + " thread(s) desired";
    }

    // ──────────────────── Finish / merge ────────────────────

    /**
     * Run completion (drained, all workers idle): merges the chunk docs in
     * order into the result document (idempotent full write), marks the
     * structure finished and sends the finish wakeup.
     */
    private void finish(ThinkProcessDocument process, Handle handle, WowbaggerState state) {
        handle.forceRun = false;
        synchronized (handle.lock) {
            if (!state.isFinished()) {
                mergeResults(process, state);
                state.setFinished(true);
                persist(process, state);
            }
            handle.running = false;
        }
        wakeup(
                process,
                "run finished — " + state.getRecordsDone() + " of " + state.getRecordsTotal()
                        + " records committed, " + state.getCounters().getFailures()
                        + " failed chunk(s), " + state.getCounters().getTokensIn() + " in / "
                        + state.getCounters().getTokensOut() + " out tokens across "
                        + state.getCounters().getWorkerCalls() + " worker calls, merged result at `"
                        + state.getOutputDocPath() + "`");
    }

    /** Ordered concatenation of the chunk docs into the result document (§6.5). */
    public void mergeResults(ThinkProcessDocument process, WowbaggerState state) {
        StringBuilder merged = new StringBuilder();
        int gaps = 0;
        for (int index = 0; index < Math.max(state.getChunksTotal(), 0); index++) {
            Optional<DocumentDocument> doc = documentService.findByPath(
                    process.getTenantId(),
                    process.getProjectId(),
                    chunkDocPath(process.getId(), index, outputFormat(state)));
            if (doc.isEmpty()) {
                gaps++;
                continue;
            }
            try {
                String content = documentService.readContent(doc.get());
                if (content != null && !content.isBlank()) {
                    merged.append(content.stripTrailing()).append('\n');
                }
            } catch (RuntimeException e) {
                gaps++;
                log.warn(
                        "Wowbagger pool id='{}' merge could not read chunk #{}: {}",
                        process.getId(),
                        index,
                        e.toString());
            }
        }
        String path = firstNonBlank(state.getOutputDocPath(), defaultResultPath(process, outputFormat(state)));
        String existing = documentService
                .findByPath(process.getTenantId(), process.getProjectId(), path)
                .map(DocumentDocument::getId)
                .orElse(null);
        var actor = de.mhus.vance.shared.permission.WriteActor.SYSTEM;
        if (existing == null) {
            documentService.createText(
                    process.getTenantId(),
                    process.getProjectId(),
                    path,
                    "Wowbagger result",
                    List.of("wowbagger", "result"),
                    merged.toString(),
                    "wowbagger:" + process.getId(),
                    actor);
        } else {
            documentService.update(existing, "Wowbagger result", null, merged.toString(), null, actor);
        }
        if (gaps > 0) {
            log.warn("Wowbagger pool id='{}' merge finished with {} gap(s)", process.getId(), gaps);
        }
    }

    // ──────────────────── Worker call / publish ────────────────────

    private String outputFormat(WowbaggerState state) {
        return firstNonBlank(state.getOutputFormat(), state.getInputFormat(), FORMAT_JSONL);
    }

    /**
     * Runs the chunk through the run's prepared worker and validates the
     * reply contract (one line per record, JSONL objects when the output is
     * JSONL) — on the worker thread, for every worker type alike.
     */
    private List<String> callWorker(Handle handle, WowbaggerState.WaveChunk chunk, List<String> records)
            throws WorkerReplyException {
        PreparedWorker worker = handle.worker;
        if (worker == null) {
            throw new IllegalStateException("no prepared worker — the pool was not started through start()");
        }
        WorkerReply reply = worker.process(records, new ChunkContext(chunk.getIndex(), chunk.getStartRecord()));
        metricService.counter(METRIC_LLM_CALLS).increment(reply.calls());
        synchronized (handle.lock) {
            WowbaggerState.Counters counters = handle.live.getCounters();
            counters.setWorkerCalls(counters.getWorkerCalls() + reply.calls());
            counters.setTokensIn(counters.getTokensIn() + reply.tokensIn());
            counters.setTokensOut(counters.getTokensOut() + reply.tokensOut());
        }
        return validateWorkerLines(
                reply.lines(), records.size(), FORMAT_JSONL.equals(outputFormat(handle.live)), objectMapper);
    }

    /**
     * Input contract of the canonical-JSONL model: when the structure declares
     * {@code inputFormat: jsonl}, every claimed record must be exactly one
     * JSON object per line. Validated BEFORE the worker call — a broken
     * conversion script surfaces at claim time as a chunk failure, without
     * burning provider calls on deterministic garbage.
     */
    static void validateInputRecords(
            ObjectMapper om, WowbaggerState state, List<String> records, WowbaggerState.WaveChunk chunk)
            throws WorkerReplyException {
        if (!FORMAT_JSONL.equals(firstNonBlank(state.getInputFormat(), FORMAT_LINES))) {
            return;
        }
        for (int i = 0; i < records.size(); i++) {
            try {
                om.readValue(records.get(i), Map.class);
            } catch (tools.jackson.core.JacksonException e) {
                throw new WorkerReplyException(
                        "chunk #" + chunk.getIndex() + " record " + (chunk.getStartRecord() + i)
                                + " is not a JSON object (inputFormat jsonl = exactly one"
                                + " record per line): " + truncate(records.get(i), 120),
                        e);
            }
        }
    }

    /** Validates a worker reply: one output line per record; JSONL per line an object. */
    static List<String> validateWorkerReply(String reply, int expectedCount, boolean jsonl, ObjectMapper om)
            throws WorkerReplyException {
        return validateWorkerLines(
                reply.lines().map(String::trim).filter(s -> !s.isEmpty()).toList(), expectedCount, jsonl, om);
    }

    /** {@link #validateWorkerReply} for workers that hand back lines already split. */
    static List<String> validateWorkerLines(List<String> lines, int expectedCount, boolean jsonl, ObjectMapper om)
            throws WorkerReplyException {
        if (lines.size() != expectedCount) {
            throw new WorkerReplyException("expected " + expectedCount + " output lines, got " + lines.size());
        }
        if (jsonl) {
            for (String line : lines) {
                try {
                    om.readValue(line, Map.class);
                } catch (JacksonException e) {
                    throw new WorkerReplyException("output line is not a JSON object: " + truncate(line, 120), e);
                }
            }
        }
        return lines;
    }

    /** A structurally invalid worker reply — a failed attempt, not data. */
    static class WorkerReplyException extends RuntimeException {
        WorkerReplyException(String message) {
            super(message);
        }

        WorkerReplyException(String message, Throwable cause) {
            super(message, cause);
        }
    }

    private void publishChunk(
            ThinkProcessDocument process, WowbaggerState state, WowbaggerState.WaveChunk chunk, List<String> lines) {
        String path = chunkDocPath(process.getId(), chunk.getIndex(), outputFormat(state));
        String content = String.join("\n", lines) + "\n";
        try {
            documentService.createText(
                    process.getTenantId(),
                    process.getProjectId(),
                    path,
                    chunkTitle(chunk),
                    List.of("wowbagger", "chunk"),
                    content,
                    "wowbagger:" + process.getId(),
                    de.mhus.vance.shared.permission.WriteActor.SYSTEM);
        } catch (DocumentAlreadyExistsException e) {
            if (handle(process.getId()).forceRun) {
                // Force re-run: the published doc holds the OLD result — overwrite.
                documentService
                        .findByPath(process.getTenantId(), process.getProjectId(), path)
                        .ifPresentOrElse(
                                doc -> documentService.update(
                                        doc.getId(),
                                        chunkTitle(chunk),
                                        null,
                                        content,
                                        null,
                                        de.mhus.vance.shared.permission.WriteActor.SYSTEM),
                                () -> log.warn(
                                        "Wowbagger pool id='{}' force overwrite: chunk doc '{}' vanished",
                                        process.getId(),
                                        path));
            } else {
                log.debug("Wowbagger pool id='{}' adopting existing chunk doc '{}'", process.getId(), path);
            }
        }
    }

    static String chunkDocPath(String processId, int index, @Nullable String format) {
        String suffix = FORMAT_JSONL.equals(firstNonBlank(format, FORMAT_JSONL)) ? ".jsonl" : ".txt";
        return RUN_FOLDER_PREFIX + "/" + processId + "/results/chunk-" + String.format("%06d", index) + suffix;
    }

    private static String chunkTitle(WowbaggerState.WaveChunk chunk) {
        return "Chunk " + String.format("%06d", chunk.getIndex());
    }

    /**
     * Default result document path, format-suffixed like the chunk docs
     * ({@code result.jsonl} / {@code result.txt}) so the run folder is
     * self-describing and the merge target matches the chunk naming.
     */
    String defaultResultPath(ThinkProcessDocument process, @Nullable String format) {
        String suffix = FORMAT_JSONL.equals(firstNonBlank(format, FORMAT_JSONL)) ? ".jsonl" : ".txt";
        return RUN_FOLDER_PREFIX + "/" + process.getId() + "/result" + suffix;
    }

    /**
     * Persists an externally-mutated structure (the wowbagger_configure tool)
     * — the single serialization path tweakable structure fields share with
     * the pool's own writes.
     */
    public void persistStructure(ThinkProcessDocument process, WowbaggerState state) {
        Handle handle = handle(process.getId());
        synchronized (handle.lock) {
            handle.live = state;
            persist(process, state);
        }
    }

    /**
     * Sets {@code threadsDesired} and persists in one step under the handle
     * lock — the tool-side throttle knob must not mutate the live state
     * outside the pool's lock contract ("every mutation under the handle
     * lock", class javadoc). Mirrors {@link #persistStructure}: the given
     * state becomes the live instance.
     */
    public void setThreadsDesired(ThinkProcessDocument process, WowbaggerState state, int threads) {
        Handle handle = handle(process.getId());
        synchronized (handle.lock) {
            state.setThreadsDesired(threads);
            handle.live = state;
            persist(process, state);
        }
    }

    // ──────────────────── Wakeups ────────────────────

    /**
     * Wakes the agent: a chat-history note (the vermerk, visible even before
     * the agent turn) plus a pending message that auto-wakes the agent's
     * lane. The pending copy is only the <b>trigger</b> — it carries
     * {@link #WAKEUP_SENDER}, and the engine skips its chat-log append for
     * that sender because the note above is already the history copy; both
     * halves together would otherwise show every wakeup twice in the
     * transcript and the LLM history.
     */
    private void wakeup(ThinkProcessDocument process, String note) {
        handle(process.getId()).lastWakeupAtMs = System.currentTimeMillis();
        if (liveStatus(process.getId()) == ThinkProcessStatus.CLOSED) {
            return;
        }
        historyNote(process, note);
        try {
            PendingMessageDocument message = new PendingMessageDocument();
            message.setContent("[pool] " + note);
            message.setFromUser(WAKEUP_SENDER);
            thinkProcessService.appendPending(process.getId(), message, "");
        } catch (RuntimeException e) {
            log.warn("Wowbagger pool id='{}' wakeup failed: {}", process.getId(), e.toString());
        }
    }

    /** A {@code [pool]} note in the chat history only — the agent sees it on its next turn, no wakeup. */
    private void historyNote(ThinkProcessDocument process, String note) {
        try {
            chatMessageService.append(ChatMessageDocument.builder()
                    .tenantId(process.getTenantId())
                    .sessionId(process.getSessionId())
                    .thinkProcessId(process.getId())
                    .role(ChatRole.ASSISTANT)
                    .content("[pool] " + note)
                    .build());
        } catch (RuntimeException e) {
            log.warn("Wowbagger pool id='{}' chat note failed: {}", process.getId(), e.toString());
        }
    }

    // ──────────────────── Source / reconcile / state ────────────────────

    /**
     * The wave reconcile (§6.3), on start: doc present → adopted (recordsDone
     * grows), doc missing → requeued for the rotation. The structure is the
     * agent's single source of configuration here.
     */
    private void reconcileWave(ThinkProcessDocument process, WowbaggerState state) {
        if (state.getWave().isEmpty()) {
            return;
        }
        int adopted = 0;
        List<WowbaggerState.WaveChunk> missing = new ArrayList<>();
        for (WowbaggerState.WaveChunk chunk : new ArrayList<>(state.getWave())) {
            boolean present = documentService
                    .findByPath(
                            process.getTenantId(),
                            process.getProjectId(),
                            chunkDocPath(process.getId(), chunk.getIndex(), outputFormat(state)))
                    .isPresent();
            if (present) {
                state.setRecordsDone(state.getRecordsDone() + chunk.getRecordCount());
                adopted++;
                state.getWave().remove(chunk);
            } else {
                missing.add(chunk);
            }
        }
        state.getWave().removeAll(missing);
        // Missing claims re-enter the rotation via the retry queue — the
        // pointer cannot go back (later chunks may be committed already).
        for (WowbaggerState.WaveChunk chunk : missing) {
            state.getRetryQueue().add(chunk);
        }
        if (adopted > 0 || !missing.isEmpty()) {
            log.info(
                    "Wowbagger pool id='{}' reconcile: {} adopted, {} requeued",
                    process.getId(),
                    adopted,
                    missing.size());
        }
    }

    // ──────────────────── State persistence ────────────────────

    private void persist(ThinkProcessDocument process, WowbaggerState state) {
        Map<String, Object> params = thinkProcessService
                .findById(process.getId())
                .map(ThinkProcessDocument::getEngineParams)
                .orElse(null);
        Map<String, Object> p =
                params == null ? new java.util.LinkedHashMap<>() : new java.util.LinkedHashMap<>(params);
        p.put(ENGINE_STATE_KEY, objectMapper.convertValue(state, Map.class));
        thinkProcessService.replaceEngineParams(process.getId(), p);
    }

    WowbaggerState loadState(ThinkProcessDocument process) {
        Map<String, Object> p = process.getEngineParams();
        if (p == null) {
            return new WowbaggerState();
        }
        Object raw = p.get(ENGINE_STATE_KEY);
        if (raw == null) {
            return new WowbaggerState();
        }
        WowbaggerState state = objectMapper.convertValue(raw, WowbaggerState.class);
        return state == null ? new WowbaggerState() : normalize(state);
    }

    /** Tolerant load (Zaphod lesson): normalize lists, never invent state. */
    static WowbaggerState normalize(WowbaggerState state) {
        if (state.getWave() == null) {
            state.setWave(new ArrayList<>());
        }
        if (state.getFailedChunks() == null) {
            state.setFailedChunks(new ArrayList<>());
        }
        if (state.getRetryQueue() == null) {
            state.setRetryQueue(new ArrayList<>());
        }
        if (state.getCounters() == null) {
            state.setCounters(new WowbaggerState.Counters());
        }
        return state;
    }

    private ThinkProcessStatus liveStatus(String processId) {
        return thinkProcessService
                .findById(processId)
                .map(ThinkProcessDocument::getStatus)
                .orElse(ThinkProcessStatus.CLOSED);
    }

    private static boolean isBlank(@Nullable String s) {
        return s == null || s.isBlank();
    }

    private static @Nullable String firstNonBlank(@Nullable String... candidates) {
        for (String c : candidates) {
            if (c != null && !c.isBlank()) {
                return c;
            }
        }
        return null;
    }

    static String truncate(String s, int max) {
        return s.length() <= max ? s : s.substring(0, max) + "…";
    }

    /**
     * Error text for the ledger/wakeups: the exception plus its deepest
     * cause — the chain wrapper ("All N chat-model chain entries
     * exhausted") alone hides the real reason (a provider 400 body,
     * "source lost" etc.), and the agent must diagnose from the message.
     */
    static String describeError(Throwable e) {
        StringBuilder sb = new StringBuilder(truncate(e.toString(), 300));
        Throwable deepest = e.getCause();
        Throwable cause = deepest;
        while (cause != null) {
            deepest = cause;
            cause = cause.getCause();
        }
        if (deepest != null
                && deepest.getMessage() != null
                && !deepest.getMessage().isBlank()) {
            sb.append(" — root cause: ").append(truncate(deepest.getMessage(), 300));
        }
        return sb.toString();
    }
}
