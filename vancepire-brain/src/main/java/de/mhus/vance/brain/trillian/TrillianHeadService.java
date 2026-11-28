package de.mhus.vance.brain.trillian;

import de.mhus.vance.api.inbox.MaximegalonStatus;
import de.mhus.vance.api.thinkprocess.CloseReason;
import de.mhus.vance.api.thinkprocess.ThinkProcessStatus;
import de.mhus.vance.brain.ai.AiModelResolver;
import de.mhus.vance.brain.enginemessage.EngineMessageRouter;
import de.mhus.vance.brain.recipe.AppliedRecipe;
import de.mhus.vance.brain.recipe.RecipeResolver;
import de.mhus.vance.brain.thinkengine.SteerMessage;
import de.mhus.vance.brain.thinkengine.SteerMessageCodec;
import de.mhus.vance.brain.thinkengine.ThinkEngine;
import de.mhus.vance.brain.thinkengine.ThinkEngineService;
import de.mhus.vance.brain.trillian.exposure.TrillianExposureService;
import de.mhus.vance.brain.trillian.nature.TrillianNature;
import de.mhus.vance.brain.trillian.nature.TrillianNatureRegistry;
import de.mhus.vance.shared.chat.ChatMessageService;
import de.mhus.vance.shared.inbox.MaximegalonDocument;
import de.mhus.vance.shared.inbox.MaximegalonMessage;
import de.mhus.vance.shared.inbox.MaximegalonService;
import de.mhus.vance.shared.thinkprocess.ThinkProcessDocument;
import de.mhus.vance.shared.thinkprocess.ThinkProcessService;
import java.time.Duration;
import java.time.Instant;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import lombok.extern.slf4j.Slf4j;
import org.apache.commons.lang3.StringUtils;
import org.jspecify.annotations.Nullable;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.stereotype.Service;

/**
 * Lifecycle and dispatch for the conversation heads of a multi-headed
 * Trillian: one head process per discussion thread, woken per contribution,
 * concluded with the thread.
 *
 * <h2>What a head is</h2>
 * A {@link ThinkProcessDocument} in the Trillian's own loop session (so it
 * dies with the loop session's cascades and lives in the hub, on the home
 * server), running the head engine ({@code TrillianHeadEngine}) on the Nature's
 * {@link TrillianNature#headRecipe()}. The head's reply is its answer — the
 * engine posts it into the thread — and it hands work that runs long to the
 * loop via {@code task_enqueue}. The loop sees a task description the head
 * wrote, never the thread itself. The thread is the record; the head's chat
 * log is working memory.
 *
 * <h2>One closing path</h2>
 * Every head ends the same way: the sweep finds its thread archived (or
 * gone) and closes the process. There is deliberately no
 * archive-event→close shortcut — the head that archives its own thread does
 * so <em>mid-turn</em>, and a synchronous close from inside the tool call
 * would rip the process status out from under the running turn. The sweep
 * also carries the mechanical ends: inactivity close, the message-limit
 * close, the unanswered fallback. All four causes funnel through
 * {@link TrillianNature#headConcluded}, exactly once per conversation.
 *
 * <p>See {@code planning/archive/trillian-exposure.md} §3.2, §3.6, §3.11.
 */
@Service
@Slf4j
public class TrillianHeadService {

    /** engineParams marker: the thread this process is the head of. */
    public static final String PARAM_HEAD_THREAD = "trillianHeadThread";

    /** Process-name prefix of a head; the thread id is appended. */
    public static final String HEAD_NAME_PREFIX = "trillian-head-";

    /** The command a woken head finds when a thread received a contribution. */
    public static final String COMMAND_THREAD_MESSAGE = "trillian_thread_message";

    /** The command for "conclude this conversation now" (limit nudge). */
    public static final String COMMAND_THREAD_CONCLUDE = "trillian_thread_conclude";

    /** ExternalCommand params. */
    public static final String PARAM_THREAD_ID = "threadId";

    public static final String PARAM_FROM = "from";
    public static final String PARAM_PREVIEW = "preview";
    public static final String PARAM_REMINDER = "reminder";

    /** Sweep markers on the head's engineParamOverrides. */
    private static final String OVERRIDE_NUDGED_FOR = "headNudgedFor";

    private static final String OVERRIDE_CONCLUDE_NUDGED = "headConcludeNudged";

    /**
     * Why the sweep ended this head's conversation ({@link TrillianNature.HeadConclusion}
     * name) — set before the thread is archived, read by the closing pass,
     * so {@link TrillianNature#headConcluded} reports the real cause and not
     * merely "archived". Absent means the head or a person archived it:
     * {@code COMPLETED}.
     */
    private static final String OVERRIDE_CONCLUSION = "headConclusion";

    /**
     * The message-count thresholds for the limit close. The head is nudged at
     * {@link #LIMIT_NUDGE} and the sweep closes mechanically at
     * {@link #LIMIT_CLOSE}; the hard wall remains
     * {@link MaximegalonService#MAX_MESSAGES}, which the doors surface as a
     * clear refusal. The gap is wide enough that a chatty head gets its
     * nudge in, and narrow enough that the wall is unreachable in practice.
     */
    static final int LIMIT_NUDGE = 480;

    static final int LIMIT_CLOSE = 495;

    private static final int PREVIEW_LIMIT = 240;

    /** How long a head may sit INIT before the sweep treats its spawn as interrupted. */
    static final Duration INIT_GRACE = Duration.ofMinutes(2);

    private final ThinkProcessService thinkProcessService;
    private final ThinkEngineService thinkEngineService;
    private final RecipeResolver recipeResolver;
    private final EngineMessageRouter messageRouter;
    private final MaximegalonService threads;
    private final TrillianNatureRegistry natureRegistry;
    private final TrillianModelGate modelGate;
    private final TrillianInternalApi trillianApi;
    private final TrillianExposureService exposureService;
    private final ChatMessageService chatMessages;
    private final Duration reminderAfter;
    private final Duration fallbackAfter;
    private final Duration idleAfter;

    public TrillianHeadService(
            ThinkProcessService thinkProcessService,
            ThinkEngineService thinkEngineService,
            RecipeResolver recipeResolver,
            EngineMessageRouter messageRouter,
            MaximegalonService threads,
            TrillianNatureRegistry natureRegistry,
            TrillianModelGate modelGate,
            TrillianInternalApi trillianApi,
            TrillianExposureService exposureService,
            ChatMessageService chatMessages,
            @Value("${vance.trillian.head.reminder-after-ms:300000}") long reminderAfterMs,
            @Value("${vance.trillian.head.fallback-after-ms:3600000}") long fallbackAfterMs,
            @Value("${vance.trillian.head.idle-ms:3600000}") long idleMs) {
        this.thinkProcessService = thinkProcessService;
        this.thinkEngineService = thinkEngineService;
        this.recipeResolver = recipeResolver;
        this.messageRouter = messageRouter;
        this.threads = threads;
        this.natureRegistry = natureRegistry;
        this.modelGate = modelGate;
        this.trillianApi = trillianApi;
        this.exposureService = exposureService;
        this.chatMessages = chatMessages;
        this.reminderAfter = Duration.ofMillis(reminderAfterMs);
        this.fallbackAfter = Duration.ofMillis(fallbackAfterMs);
        this.idleAfter = Duration.ofMillis(idleMs);
    }

    // ──────────────────── Dispatch: a contribution landed ────────────────────

    /**
     * Wakes the head of {@code item}'s thread about {@code message}: finds or
     * spawns the head, then routes one {@link #COMMAND_THREAD_MESSAGE}
     * ExternalCommand to it through the engine-message router — which puts
     * the turn on the hub's server, whatever server the contribution arrived
     * on.
     *
     * <p>When no head can be had (head limit, model gate) the contribution
     * stays in the thread unanswered; the sweep tries again each round and,
     * past the reminder window, declines it in the thread
     * ({@link #sweepLoop}) — nobody waits on silence.
     *
     * @return {@code true} when a head took the contribution
     */
    public boolean dispatchContribution(
            ThinkProcessDocument loop, TrillianNature nature, MaximegalonDocument item, MaximegalonMessage message) {
        Optional<ThinkProcessDocument> head = ensureHead(loop, nature, item.getId());
        if (head.isEmpty()) {
            return false;
        }
        SteerMessage.ExternalCommand command = new SteerMessage.ExternalCommand(
                Instant.now(),
                /*idempotencyKey*/ "thread-message-" + message.getId(),
                COMMAND_THREAD_MESSAGE,
                Map.of(
                        PARAM_THREAD_ID, item.getId(),
                        PARAM_FROM, authorOf(message),
                        PARAM_PREVIEW, preview(message.getBody()),
                        PARAM_REMINDER, false));
        boolean delivered =
                messageRouter.dispatch(/*sender*/ null, head.get().getId(), SteerMessageCodec.toDocument(command));
        if (!delivered) {
            log.warn(
                    "Trillian head: contribution for thread '{}' could not be delivered to head '{}'",
                    item.getId(),
                    head.get().getId());
        }
        return delivered;
    }

    // ──────────────────── Head lifecycle ────────────────────

    /**
     * The live head for {@code threadId}, if this loop's session holds one.
     * The join is the {@link #PARAM_HEAD_THREAD} marker; the process name
     * ({@link #headNameFor}) keeps two servers from spawning the same head
     * twice.
     */
    public Optional<ThinkProcessDocument> headOf(ThinkProcessDocument loop, String threadId) {
        return liveHeads(loop).stream()
                .filter(h -> threadId.equals(headThreadOf(h)))
                .findFirst();
    }

    /**
     * The live heads of this loop, oldest first — the limit population. Live
     * is every status but {@code CLOSED}: a {@code SUSPENDED} head comes back
     * with its session's resume cascade and an {@code INIT} head is one being
     * spawned right now (or one a crash left there, which the sweep repairs) —
     * counting either as gone would spawn a second head for the same thread.
     * Read with a status filter, so the closed heads a long-lived loop
     * accumulates are never loaded.
     */
    public List<ThinkProcessDocument> liveHeads(ThinkProcessDocument loop) {
        return thinkProcessService.findLiveBySession(loop.getTenantId(), loop.getSessionId()).stream()
                .filter(p -> headThreadOf(p) != null)
                .sorted(Comparator.comparing(
                        ThinkProcessDocument::getCreatedAt, Comparator.nullsLast(Comparator.naturalOrder())))
                .toList();
    }

    /**
     * Whether another conversation head may spawn — the entry gate's honest
     * "full" answer ({@code planning/archive/trillian-exposure.md} §6.7) and the same
     * limit {@link #ensureHead} enforces, from one place.
     */
    public boolean hasHeadCapacity(ThinkProcessDocument loop, TrillianNature nature) {
        return liveHeads(loop).size() < effectiveHeadLimit(loop, nature);
    }

    /**
     * The head limit in force: the Nature's limit, lowered by the exposure
     * config when it sets a smaller one. The config can only lower it — the
     * Nature's limit is the bound on cost and thread-flood abuse, and a
     * document anyone with write access to the hub can edit must not lift it.
     */
    private int effectiveHeadLimit(ThinkProcessDocument loop, TrillianNature nature) {
        int configured = exposureService.headLimitOf(loop.getTenantId(), accountOf(loop));
        return configured > 0 ? Math.min(configured, nature.headLimit()) : nature.headLimit();
    }

    /**
     * Finds or spawns the head for {@code threadId}:
     *
     * <ol>
     *   <li>a live head exists → it;</li>
     *   <li>the head limit is reached → empty (the sweep retries and
     *       eventually declines in the thread; the exposure door refuses new
     *       conversations up front with the same limit,
     *       {@link #hasHeadCapacity});</li>
     *   <li>the Nature's head recipe resolves, the model gate passes → a
     *       fresh head, IDLE, in the loop's session and the hub project,
     *       wired to the loop as its peer. A thread whose earlier head was
     *       closed (force-stopped, crashed, thread re-opened) gets a new one
     *       under the next free name — it re-reads the thread, which is the
     *       record, so nothing is lost.</li>
     * </ol>
     *
     * <p>Creation is a plain Mongo write from whatever server the contribution
     * arrived on; the dispatch routes the first turn to the server. Two
     * servers racing the same thread compute the same name and collide on the
     * unique index; the loser re-reads and takes the winner's head, so the
     * contribution in hand is not lost.
     */
    public Optional<ThinkProcessDocument> ensureHead(
            ThinkProcessDocument loop, TrillianNature nature, String threadId) {
        Optional<ThinkProcessDocument> existing = headOf(loop, threadId);
        if (existing.isPresent()) {
            return existing;
        }
        if (!hasHeadCapacity(loop, nature)) {
            log.warn(
                    "Trillian head: '{}' is at its head limit ({}) — conversation '{}' waits",
                    accountOf(loop),
                    effectiveHeadLimit(loop, nature),
                    threadId);
            return Optional.empty();
        }
        String account = accountOf(loop);
        String headName = headNameFor(loop, threadId);
        AppliedRecipe applied = recipeResolver.applyDefaulting(
                loop.getTenantId(),
                loop.getProjectId(),
                nature.headRecipe(),
                TrillianSessionBootstrapper.HEADLESS_PROFILE,
                /*callerParams*/ null);
        try {
            modelGate.checkLoopModel(
                    loop.getTenantId(),
                    account,
                    loop.getProjectId(),
                    loop.getProjectId(),
                    AiModelResolver.parseModelSpec(applied.params()));
        } catch (IllegalStateException denied) {
            log.warn("Trillian head: refusing head for thread '{}' — {}", threadId, denied.getMessage());
            return Optional.empty();
        }
        ThinkEngine engine = thinkEngineService
                .resolve(applied.engine())
                .orElseThrow(() -> new IllegalStateException("Head recipe '" + nature.headRecipe()
                        + "' references unknown engine '" + applied.engine() + "'"));
        Map<String, Object> params = new LinkedHashMap<>();
        if (applied.params() != null) {
            params.putAll(applied.params());
        }
        params.put(TrillianSessionBootstrapper.PARAM_NATURE, nature.id());
        params.put(TrillianSessionBootstrapper.PARAM_PEER_PROCESS_ID, loop.getId());
        params.put(TrillianSessionBootstrapper.PARAM_PEER_SESSION_ID, loop.getSessionId());
        params.put(TrillianSessionBootstrapper.PARAM_TRILLIAN_USER_NAME, account);
        params.put(PARAM_HEAD_THREAD, threadId);
        ThinkProcessDocument head;
        try {
            head = thinkProcessService.create(
                    loop.getTenantId(),
                    loop.getProjectId(),
                    loop.getSessionId(),
                    headName,
                    engine.name(),
                    engine.version(),
                    /*title*/ "Conversation head " + threadId,
                    /*goal*/ null,
                    /*parentProcessId*/ null,
                    params,
                    applied.name(),
                    applied.promptOverride(),
                    applied.promptOverrideAppend(),
                    applied.promptMode(),
                    applied.dataRelayCorrection(),
                    applied.effectiveAllowedTools(),
                    applied.connectionProfile(),
                    applied.defaultActiveSkills(),
                    applied.allowedSkills() == null ? null : Set.copyOf(applied.allowedSkills()));
        } catch (ThinkProcessService.ThinkProcessAlreadyExistsException | DuplicateKeyException race) {
            log.debug("Trillian head: '{}' was created concurrently — adopting it", headName);
            return headOf(loop, threadId);
        }
        // IDLE, not started: a head has no greeting turn — its first turn is
        // the contribution that spawned it, and the dispatch schedules it.
        thinkProcessService.updateStatus(head.getId(), ThinkProcessStatus.IDLE);
        log.info(
                "Trillian head: spawned '{}' for thread '{}' of '{}' (recipe '{}')",
                head.getId(),
                threadId,
                account,
                applied.name());
        return Optional.of(head);
    }

    /**
     * The process name for a new head of {@code threadId}:
     * {@link #HEAD_NAME_PREFIX}{@code + threadId} for the first, then
     * {@code -2}, {@code -3}, … — names stay unique per session even for
     * CLOSED processes, so a thread that outlived its head needs a fresh
     * one. Deterministic from the session's state: two servers racing the same
     * thread pick the same name and the unique index decides.
     */
    String headNameFor(ThinkProcessDocument loop, String threadId) {
        long earlier = thinkProcessService.findBySession(loop.getTenantId(), loop.getSessionId()).stream()
                .filter(p -> threadId.equals(headThreadOf(p)))
                .count();
        String base = HEAD_NAME_PREFIX + threadId;
        return earlier == 0 ? base : base + "-" + (earlier + 1);
    }

    // ──────────────────── Closing ────────────────────

    /**
     * Closes a head whose thread ended — the one funnel for a head. Fires
     * {@link TrillianNature#headConcluded} with the cause the sweep recorded
     * on the head ({@link #OVERRIDE_CONCLUSION}), {@code COMPLETED} when
     * nobody did (the head or a person archived the thread). Idempotent on
     * the close itself: only the caller whose close actually transitioned the
     * process fires the side effects, so two sweeps racing on the same head
     * (a hub moving between servers) report the conversation once. Return
     * addresses still pointing at the head are pruned: a late report for one
     * of its tasks falls back to the peer.
     */
    private void closeHead(
            ThinkProcessDocument loop, TrillianNature nature, ThinkProcessDocument head, String threadId) {
        if (head.getStatus() == ThinkProcessStatus.CLOSED) {
            return;
        }
        TrillianNature.HeadConclusion cause = conclusionOf(head);
        if (!thinkProcessService.closeProcess(head.getId(), CloseReason.DONE)) {
            log.debug("Trillian head: '{}' was closed concurrently — its closer reports it", head.getId());
            return;
        }
        log.info("Trillian head: closed '{}' (thread '{}', cause {})", head.getId(), threadId, cause);
        int pruned = trillianApi.pruneRepliesTo(loop.getId(), head.getId());
        if (pruned > 0) {
            log.debug("Trillian head: pruned {} open task address(es) of '{}'", pruned, head.getId());
        }
        fireConcluded(nature, loop.getTenantId(), accountOf(loop), threadId, cause);
    }

    /**
     * Ends a conversation mechanically — closing line, archive — and makes
     * sure {@link TrillianNature#headConcluded} hears the cause exactly once:
     * a live head carries it to its closing pass (recorded before the
     * archive, so the pass cannot read an archive without a cause); a
     * headless conversation has no closing pass and fires here.
     */
    private void endConversation(
            ThinkProcessDocument loop,
            TrillianNature nature,
            MaximegalonDocument item,
            Optional<ThinkProcessDocument> head,
            TrillianNature.HeadConclusion cause,
            String closingText) {
        if (head.isPresent()) {
            thinkProcessService.setEngineParamOverride(head.get().getId(), OVERRIDE_CONCLUSION, cause.name());
        }
        concludeThread(item.getTenantId(), accountOf(loop), item.getId(), closingText);
        if (head.isEmpty()) {
            fireConcluded(nature, item.getTenantId(), accountOf(loop), item.getId(), cause);
        }
    }

    /**
     * Posts the closing contribution as the Trillian account and archives the
     * thread — the mechanical end for limit, inactivity and account-end. The
     * post is best-effort: a thread already at the message wall gets no
     * closing line, only the archive.
     */
    public void concludeThread(String tenantId, String account, String threadId, String closingText) {
        try {
            threads.postMessage(tenantId, threadId, account, closingText, /*parentId*/ null);
        } catch (RuntimeException e) {
            log.warn("Trillian head: closing contribution for thread '{}' failed: {}", threadId, e.toString());
        }
        threads.archive(tenantId, threadId, account);
    }

    /**
     * Every open conversation of {@code account}: posted over, archived, and
     * reported to the Nature as {@code ACCOUNT_ENDED}. The account-end path:
     * the Trillian's control session is closing, and the loop session's
     * cascade has already taken the heads down — without a closing pass, so
     * the conclusion is fired here, once per conversation. Counterparts must
     * not write into a thread whose account no longer exists — the closing
     * line tells them where they stand.
     *
     * @return the threads concluded by this call
     */
    public List<String> concludeOpenThreads(String tenantId, String account, TrillianNature nature) {
        return openDiscussionsOf(tenantId, account).stream()
                .map(item -> {
                    concludeThread(
                            tenantId,
                            account,
                            item.getId(),
                            "(automated) This agent has been shut down. The conversation is closed.");
                    fireConcluded(nature, tenantId, account, item.getId(), TrillianNature.HeadConclusion.ACCOUNT_ENDED);
                    return item.getId();
                })
                .toList();
    }

    private static void fireConcluded(
            TrillianNature nature,
            String tenantId,
            String account,
            String threadId,
            TrillianNature.HeadConclusion cause) {
        try {
            nature.headConcluded(tenantId, account, threadId, cause);
        } catch (RuntimeException e) {
            log.warn("Trillian head: headConcluded hook for thread '{}' failed: {}", threadId, e.toString());
        }
    }

    private static TrillianNature.HeadConclusion conclusionOf(ThinkProcessDocument head) {
        Object raw = overrideOf(head, OVERRIDE_CONCLUSION);
        if (raw instanceof String name) {
            try {
                return TrillianNature.HeadConclusion.valueOf(name);
            } catch (IllegalArgumentException unknown) {
                log.debug("Trillian head: unknown conclusion '{}' on '{}'", name, head.getId());
            }
        }
        return TrillianNature.HeadConclusion.COMPLETED;
    }

    // ──────────────────── Sweep ────────────────────

    /**
     * One round of bookkeeping for one multi-headed Trillian: heads whose
     * thread ended, contributions nobody answered (retry a head, reminder,
     * mechanical fallback, decline), the message-limit close, the
     * inactivity close.
     *
     * <p>Safe to run concurrently on several servers — every action is either
     * an idempotent write guarded by a status/marker check or a post the
     * idempotency key dedupes. Only the hub's server calls it in practice
     * (see {@code TrillianHeadSweepTick}).
     */
    public void sweepLoop(ThinkProcessDocument loop, Instant now) {
        String account = accountOf(loop);
        String tenantId = loop.getTenantId();
        TrillianNature nature = natureRegistry.resolve(TrillianSessionBootstrapper.readNature(loop));

        // Heads first: a thread that ended takes its head down, wherever the
        // end came from — the head's own archive call, a person, this sweep's
        // last round. The heads are read once per round; the threads pass
        // looks them up in memory.
        Map<String, ThinkProcessDocument> headsByThread = new LinkedHashMap<>();
        for (ThinkProcessDocument head : liveHeads(loop)) {
            String threadId = headThreadOf(head);
            if (threadId == null) {
                continue;
            }
            Optional<MaximegalonDocument> item = threads.findById(tenantId, threadId);
            if (item.isEmpty() || item.get().getStatus() == MaximegalonStatus.ARCHIVED) {
                closeHead(loop, nature, head, threadId);
                continue;
            }
            repairStuckInit(head, now);
            headsByThread.putIfAbsent(threadId, head);
        }

        // Threads second — headless ones too: a conversation refused at the
        // head limit, a head that died, a contribution that arrived while
        // the loop was down. Nothing else would ever answer those.
        for (MaximegalonDocument item : openDiscussionsOf(tenantId, account)) {
            sweepThread(loop, nature, item, Optional.ofNullable(headsByThread.get(item.getId())), now);
        }
    }

    /**
     * A head is created INIT and set IDLE right after; a server that dies in
     * between leaves it INIT for good — never woken (only IDLE/BLOCKED
     * auto-wake), never idle, holding a slot. Past a grace far longer than
     * the gap between the two writes, the sweep finishes the spawn.
     */
    private void repairStuckInit(ThinkProcessDocument head, Instant now) {
        if (head.getStatus() != ThinkProcessStatus.INIT
                || head.getCreatedAt() == null
                || Duration.between(head.getCreatedAt(), now).compareTo(INIT_GRACE) <= 0) {
            return;
        }
        if (thinkProcessService.updateStatus(head.getId(), ThinkProcessStatus.IDLE)) {
            head.setStatus(ThinkProcessStatus.IDLE);
            log.warn("Trillian head: '{}' was left INIT by an interrupted spawn — set IDLE", head.getId());
        }
    }

    private void sweepThread(
            ThinkProcessDocument loop,
            TrillianNature nature,
            MaximegalonDocument item,
            Optional<ThinkProcessDocument> head,
            Instant now) {
        List<MaximegalonMessage> messages = messagesOf(item);
        // Message limit: nudge the head near the wall, close mechanically
        // before the wall makes every further contribution a refusal.
        if (messages.size() >= LIMIT_CLOSE) {
            endConversation(
                    loop,
                    nature,
                    item,
                    head,
                    TrillianNature.HeadConclusion.LIMIT,
                    "(automated) This conversation reached its message limit and is closed. "
                            + "Please open a new conversation to continue.");
            return;
        }
        if (messages.size() >= LIMIT_NUDGE) {
            if (head.isPresent() && !Boolean.TRUE.equals(overrideOf(head.get(), OVERRIDE_CONCLUDE_NUDGED))) {
                thinkProcessService.setEngineParamOverride(head.get().getId(), OVERRIDE_CONCLUDE_NUDGED, true);
                SteerMessage.ExternalCommand conclude = new SteerMessage.ExternalCommand(
                        Instant.now(),
                        /*idempotencyKey*/ "thread-conclude-" + item.getId(),
                        COMMAND_THREAD_CONCLUDE,
                        Map.of(PARAM_THREAD_ID, item.getId()));
                messageRouter.dispatch(/*sender*/ null, head.get().getId(), SteerMessageCodec.toDocument(conclude));
            }
            return; // near the limit, answering again is what the nudge covers
        }
        // A body-only opener nobody answered yet is an owed contribution like
        // any other — refused at the head limit, or arrived while the loop
        // was down, it would otherwise rest forever.
        MaximegalonMessage last = messages.isEmpty() ? openerOf(item).orElse(null) : messages.get(messages.size() - 1);
        if (last == null || accountOf(loop).equals(authorOf(last))) {
            // Answered — nothing owed. Idle: the head is not working, no task
            // of it is open in the loop, and nothing happened — a contribution,
            // a head turn — for the idle window. The head goes in the next
            // round's heads-first pass, with the cause.
            if (isIdle(loop, item, messages, head, now) && unchangedSince(item, messages)) {
                endConversation(
                        loop,
                        nature,
                        item,
                        head,
                        TrillianNature.HeadConclusion.INACTIVITY,
                        "(automated) This conversation has been idle and is now closed. "
                                + "Please open a new conversation for a new concern.");
            }
            return;
        }
        Duration age = last.getCreatedAt() == null ? null : Duration.between(last.getCreatedAt(), now);
        if (head.isEmpty()) {
            sweepHeadless(loop, nature, item, last, age);
            return;
        }
        // Unanswered contribution: reminder, then fallback. The marker is the
        // message id, so a *new* contribution resets the ladder — the head
        // gets a fresh chance per contribution, not per thread.
        if (age == null) {
            return;
        }
        String nudgedFor = Objects.toString(overrideOf(head.get(), OVERRIDE_NUDGED_FOR), null);
        if (!last.getId().equals(nudgedFor) && age.compareTo(reminderAfter) > 0) {
            thinkProcessService.setEngineParamOverride(head.get().getId(), OVERRIDE_NUDGED_FOR, last.getId());
            SteerMessage.ExternalCommand reminder = new SteerMessage.ExternalCommand(
                    Instant.now(),
                    /*idempotencyKey*/ "thread-reminder-" + last.getId(),
                    COMMAND_THREAD_MESSAGE,
                    Map.of(
                            PARAM_THREAD_ID, item.getId(),
                            PARAM_FROM, authorOf(last),
                            PARAM_PREVIEW, preview(last.getBody()),
                            PARAM_REMINDER, true));
            messageRouter.dispatch(/*sender*/ null, head.get().getId(), SteerMessageCodec.toDocument(reminder));
            return;
        }
        if (last.getId().equals(nudgedFor) && age.compareTo(fallbackAfter) > 0) {
            log.warn(
                    "Trillian head: no answer for '{}' in thread '{}' — posting the mechanical fallback",
                    last.getId(),
                    item.getId());
            postAsTrillian(
                    loop,
                    item,
                    "(automated) No answer was produced. The conversation stays open — "
                            + "write again and it will be picked up.");
            thinkProcessService.setEngineParamOverride(head.get().getId(), OVERRIDE_NUDGED_FOR, null);
        }
    }

    /**
     * Whether the conversation sits idle: nothing running, nothing pending,
     * nothing new for the idle window. Measured on the head, not only on the
     * thread — a head that works for an hour, or waits for its loop, is not
     * idle although nobody writes; the window starts at its last turn or the
     * last contribution, whichever is later. Only asked when nothing is owed:
     * an unanswered contribution is the reminder ladder's, whose fallback
     * post then starts the window.
     */
    private boolean isIdle(
            ThinkProcessDocument loop,
            MaximegalonDocument item,
            List<MaximegalonMessage> messages,
            Optional<ThinkProcessDocument> head,
            Instant now) {
        Instant lastActivity = messages.isEmpty() ? item.getCreatedAt() : createdAtOf(messages, item);
        if (head.isPresent()) {
            ThinkProcessDocument h = head.get();
            if (h.getStatus() == ThinkProcessStatus.RUNNING || h.getStatus() == ThinkProcessStatus.INIT) {
                return false;
            }
            if (trillianApi.hasPendingRepliesFor(loop, h.getId())) {
                return false;
            }
            Instant lastTurn = chatMessages
                    .findLatestCreatedAt(loop.getTenantId(), h.getId())
                    .orElse(null);
            if (lastTurn != null && (lastActivity == null || lastTurn.isAfter(lastActivity))) {
                lastActivity = lastTurn;
            }
        }
        Duration window =
                exposureService.idleOf(loop.getTenantId(), accountOf(loop)).orElse(idleAfter);
        return lastActivity != null && Duration.between(lastActivity, now).compareTo(window) > 0;
    }

    /**
     * Whether the thread still looks as it did when the sweep read it — still
     * open, no contribution since. The idle decision is taken on the round's
     * listing; a counterpart who writes in between must not find the
     * conversation archived under their message. Re-read right before the
     * close, which narrows the window to the close's own two writes.
     */
    private boolean unchangedSince(MaximegalonDocument seen, List<MaximegalonMessage> seenMessages) {
        Optional<MaximegalonDocument> fresh = threads.findById(seen.getTenantId(), seen.getId());
        if (fresh.isEmpty() || !isConversation(fresh.get())) {
            return false;
        }
        List<MaximegalonMessage> now = messagesOf(fresh.get());
        if (now.size() != seenMessages.size()) {
            return false;
        }
        return now.isEmpty()
                || Objects.equals(
                        now.get(now.size() - 1).getId(),
                        seenMessages.get(seenMessages.size() - 1).getId());
    }

    /**
     * An open conversation with an unanswered contribution and no head:
     * refused at the head limit, its head died, or the loop was down when it
     * arrived. Each round tries to give it a head (a slot may have freed);
     * past the reminder window without one, it is declined in the thread —
     * an answer of the Trillian's, which also ends the retrying until the
     * counterpart writes again.
     */
    private void sweepHeadless(
            ThinkProcessDocument loop,
            TrillianNature nature,
            MaximegalonDocument item,
            MaximegalonMessage last,
            @Nullable Duration age) {
        if (dispatchContribution(loop, nature, item, last)) {
            log.info(
                    "Trillian head: picked up unanswered contribution '{}' in thread '{}'", last.getId(), item.getId());
            return;
        }
        if (age != null && age.compareTo(reminderAfter) > 0) {
            log.warn("Trillian head: no head for thread '{}' — declining in the thread", item.getId());
            postAsTrillian(
                    loop,
                    item,
                    "(automated) This agent cannot take on this conversation right now. "
                            + "Please write again later.");
        }
    }

    private void postAsTrillian(ThinkProcessDocument loop, MaximegalonDocument item, String body) {
        try {
            threads.postMessage(item.getTenantId(), item.getId(), accountOf(loop), body, /*parentId*/ null);
        } catch (RuntimeException e) {
            log.warn("Trillian head: automated contribution for thread '{}' failed: {}", item.getId(), e.toString());
        }
    }

    // ──────────────────── Helpers ────────────────────

    /**
     * The open conversations assigned to {@code account} — the sweep
     * population. The query brings only open discussions; a Trillian's
     * archived conversations (all of them, ever) stay in Mongo.
     */
    private List<MaximegalonDocument> openDiscussionsOf(String tenantId, String account) {
        return threads.listOpenDiscussionsAssignedTo(tenantId, account).stream()
                .filter(TrillianHeadService::isConversation)
                .toList();
    }

    /**
     * Whether an open thread is a conversation — the only kind a head leads.
     * See {@link #isConversationThread} for the shape; a closed one
     * (archived, dismissed) is a finished conversation, no longer led.
     */
    public static boolean isConversation(MaximegalonDocument item) {
        return isConversationThread(item)
                && item.getStatus() != MaximegalonStatus.ARCHIVED
                && item.getStatus() != MaximegalonStatus.DISMISSED;
    }

    /**
     * Whether a thread was opened as a conversation, whatever its status: a
     * discussion ({@link MaximegalonService#TAG_DISCUSSION}) that is neither
     * an ask nor carries an effect. Asks carry rights (maximegalon §8) and
     * never reach a head; a notice that lands on the Trillian's desk — a
     * share, a process output, a scheduler note — was not opened to be
     * answered, and a head per notice would spend a slot and a model call on
     * talking to "system".
     */
    public static boolean isConversationThread(MaximegalonDocument item) {
        return MaximegalonService.isDiscussion(item) && !item.isRequiresAction() && item.getEffectType() == null;
    }

    /**
     * The opening contribution of a body-only discussion — the shape every
     * opener produces (the inbox REST endpoint, the exposure door): no
     * messages, the body IS the contribution (the thread panel renders it as
     * the opening post). Synthesized with the thread's id and the
     * originator's voice, so the listener and the sweep see the same
     * contribution. Empty when the thread carries messages or no body.
     */
    public static Optional<MaximegalonMessage> openerOf(MaximegalonDocument item) {
        if (!messagesOf(item).isEmpty() || StringUtils.isBlank(item.getBody())) {
            return Optional.empty();
        }
        return Optional.of(MaximegalonMessage.builder()
                .id(item.getId())
                .authorUserId(item.getOriginatorUserId())
                .body(item.getBody())
                .createdAt(item.getCreatedAt())
                .build());
    }

    /** The thread a head process belongs to, from its engineParams marker. */
    public static @Nullable String headThreadOf(ThinkProcessDocument head) {
        Object raw =
                head.getEngineParams() == null ? null : head.getEngineParams().get(PARAM_HEAD_THREAD);
        return raw instanceof String s && !s.isBlank() ? s : null;
    }

    /**
     * One sweep marker off a head's overrides — null-safe, because a
     * freshly loaded process row carries a null map until someone sets a
     * marker. The sweep reads heads it never wrote to.
     */
    private static @Nullable Object overrideOf(ThinkProcessDocument head, String key) {
        return head.getEngineParamOverrides() == null
                ? null
                : head.getEngineParamOverrides().get(key);
    }

    /** The Trillian account a loop or head process acts as, from its engineParams; "" when unset. */
    public static String accountOf(ThinkProcessDocument loop) {
        Object raw = loop.getEngineParams() == null
                ? null
                : loop.getEngineParams().get(TrillianSessionBootstrapper.PARAM_TRILLIAN_USER_NAME);
        return raw == null ? "" : raw.toString();
    }

    private static List<MaximegalonMessage> messagesOf(MaximegalonDocument item) {
        return item.getMessages() == null ? List.of() : item.getMessages();
    }

    private static Instant createdAtOf(List<MaximegalonMessage> messages, MaximegalonDocument item) {
        MaximegalonMessage last = messages.get(messages.size() - 1);
        return last.getCreatedAt() == null ? item.getCreatedAt() : last.getCreatedAt();
    }

    private static String authorOf(MaximegalonMessage message) {
        return message.getAuthorUserId() == null ? "" : message.getAuthorUserId();
    }

    private static String preview(@Nullable String body) {
        String flat = body == null ? "" : body.strip();
        int nl = flat.indexOf('\n');
        String line = nl < 0 ? flat : flat.substring(0, nl);
        return line.length() <= PREVIEW_LIMIT ? line : line.substring(0, PREVIEW_LIMIT) + "…";
    }
}
