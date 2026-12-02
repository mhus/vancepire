package de.mhus.vance.brain.thinkengine;

import de.mhus.vance.api.thinkprocess.ProcessEventType;
import de.mhus.vance.brain.tools.ContextToolsApi;
import de.mhus.vance.brain.tools.ToolDispatcher;
import de.mhus.vance.shared.thinkprocess.ThinkProcessDocument;
import de.mhus.vance.toolpack.ToolException;
import java.util.Optional;
import java.util.Set;
import org.slf4j.LoggerFactory;

/**
 * A think-engine algorithm. Implementations are Spring beans; the registry
 * in {@link ThinkEngineService} discovers them automatically via
 * {@code List<ThinkEngine>} autowire.
 *
 * <p>Engines are <b>stateless with respect to a concrete instance</b> — all
 * runtime data lives in the {@link ThinkProcessDocument} that's handed in
 * on every lifecycle call. Do not cache per-process state in instance
 * fields.
 *
 * <p>Lifecycle semantics and the full status set are documented in
 * {@code specification/public/arthur-engine.md §2} and
 * {@code specification/public/think-engines.md §3}.
 */
public interface ThinkEngine {

    // ─── Metadata ────────────────────────────────────────────────────────

    /** Unique, lowercase-kebab, persisted in {@code ThinkProcessDocument.thinkEngine}. */
    String name();

    /** Display name for UI / CLI. */
    String title();

    String description();

    /** SemVer used for resume-compat checks. */
    String version();

    /**
     * {@code true} for engines that don't produce a synchronous
     * reply per {@code steer} call. {@code process_steer}-style
     * orchestration tools should not block on these: they queue the
     * input and return immediately (the orchestrator will receive
     * progress / completion via {@code ProcessEvent}s).
     *
     * <p>Default {@code false} for chat-style engines (Arthur,
     * Ford) — those produce a reply per turn and the synchronous
     * {@code .get()} on their lane is the right behavior.
     * Tree-runner engines like Marvin override to {@code true}.
     */
    default boolean asyncSteer() {
        return false;
    }

    /**
     * Audience labels carried by this engine. The manifest builder
     * intersects each tool's {@code requiresEngineRoles()} against this
     * set — tools that require a role the engine does not carry are
     * invisible to this engine.
     *
     * <p>Default empty: a regular user-facing engine has no special
     * roles and therefore cannot see any tool with a
     * {@code requiresEngineRoles} gate (e.g. the health-writer tools
     * exposed only to Agrajag).
     *
     * <p>See {@code specification/public/think-engines.md} §7b and
     * {@code specification/public/agrajag-engine.md} §8.
     */
    default Set<String> roles() {
        return Set.of();
    }

    /**
     * Restrict the engine's view of the global tool registry to a
     * specific subset (by tool {@code name()}).
     *
     * <p>Returning an <em>empty</em> set means "no restriction" — the
     * engine sees every tool the {@link ToolDispatcher} resolves in
     * its scope (the Ford default). Returning a non-empty set
     * filters every {@link ContextToolsApi} read and rejects
     * out-of-set {@link ContextToolsApi#invoke invoke} calls with a
     * {@link ToolException}.
     *
     * <p>The set is consulted once when the per-call
     * {@link ThinkEngineContext} is built, so an engine can return
     * the same constant on every call.
     */
    default Set<String> allowedTools() {
        return Set.of();
    }

    /**
     * Recipe/engine param that switches the tool pool off for one process
     * ({@code toolPool: false}). Spawn paths that narrow a worker on purpose
     * (Zaphod heads, Magrathea agent tasks — no delegation) set it, so the
     * pool cannot hand back what they removed; a recipe sets it to keep a
     * worker deliberately lean.
     */
    String PARAM_TOOL_POOL = "toolPool";

    /** {@link #PARAM_TOOL_POOL} value that widens a worker's pool to every tool (see {@code WorkerEngineTools}). */
    String TOOL_POOL_ALL = "all";

    /**
     * Whether this engine can work with a deferred tool: it names the deferred tools in its prompt and reads
     * the manifest again after {@code tool_description} activated one. Only then is the schema-token budget
     * applied — an engine without either would lose what the budget takes out.
     */
    default boolean supportsDeferredTools() {
        return false;
    }

    /**
     * Tool labels whose tools join this engine's surface on top of
     * {@link #allowedTools()}. The allow-set stays the engine's core — the
     * tools in the manifest; every tool carrying one of these labels is
     * added per turn as <em>deferred</em> (name + hint, schema on demand),
     * role/profile-gated and subject to the recipe's
     * {@code allowedToolsRemove}. Resolved on every turn, never frozen at
     * spawn, so a tool released later reaches running processes too.
     *
     * <p>Default empty: no pool. The worker engines return
     * {@link de.mhus.vance.toolpack.ToolLabels#WORKER} — a tool author
     * releases a tool for workers once, by label, instead of every engine
     * naming it. See {@code specification/public/server-tools.md} §15.
     */
    default Set<String> toolPoolLabels() {
        return Set.of();
    }

    /**
     * Returns engine-owned default configuration that bypasses the
     * recipe system. When present, spawners (notably the
     * {@code SessionChatBootstrapper}) skip recipe resolution and
     * create the {@link ThinkProcessDocument} directly from the
     * bundled fields. Used by hub engines like Vance whose persona
     * and engine-level mechanics aren't config-bar via recipes.
     *
     * <p>Default {@link Optional#empty()} preserves the existing
     * recipe-driven path for Arthur, Ford, Marvin, Vogon, Zaphod.
     *
     * <p>See {@code specification/vance-engine.md} §1.2.
     */
    default Optional<EngineBundledConfig> bundledConfig() {
        return Optional.empty();
    }

    /**
     * Tenant-aware variant of {@link #bundledConfig()} — used by spawners
     * that have a tenant context and want engines to resolve their
     * defaults through the document cascade
     * (project → {@code _tenant} → classpath). Engines that override this
     * method can return a fresh config per call (e.g. Eddie reads its
     * prompts via {@link EnginePromptResolver}); the default delegates
     * to the tenant-agnostic {@link #bundledConfig()}.
     *
     * @param tenantId  always set
     * @param projectId session's project — engines that want per-user
     *                  overrides (Eddie's {@code _user_<login>}) read it
     */
    default Optional<EngineBundledConfig> bundledConfig(
            String tenantId, @org.jspecify.annotations.Nullable String projectId) {
        return bundledConfig();
    }

    /**
     * Whether processes of this engine may parent processes that live
     * in a different project. Default {@code false} — regular worker
     * engines (Arthur, Ford, Marvin, …) parent only within their own
     * session/project.
     *
     * <p>Hub engines (Vance) override to {@code true} so they can
     * create child Arthur-processes in newly-spawned user projects
     * and route their {@code ProcessEvent}s back across the project
     * boundary. The same-tenant constraint is enforced separately —
     * cross-project never means cross-tenant.
     *
     * <p>See {@code specification/vance-engine.md} §7.1.
     */
    default boolean allowsCrossProjectSpawn() {
        return false;
    }

    /**
     * Whether every project-addressed tool access of this engine's
     * processes stays in the process's own project — a trust boundary, not
     * a hallucination guard: the process acts for someone who must not
     * reach beyond that project with the account's rights. An explicit
     * {@code projectId} or an active-project slot is ignored, and a
     * document loaded by id must lie in the own project
     * ({@code EddieContext#requireReadableById}).
     *
     * <p>Default {@code false}. The Trillian conversation head overrides —
     * it talks to an external counterpart with the Trillian's rights, and
     * the Trillian is WRITER on its human's project: a counterpart must not
     * read or change that project through the head.
     */
    default boolean confinedToOwnProject() {
        return false;
    }

    /**
     * Whether a process of this engine is a <em>run</em> worth watching in
     * the run view — one with a plan a reader can follow.
     *
     * <p>Vogon has phases, Marvin has a task tree; both progress through
     * something inspectable. Ford is an endless worker with nothing to
     * show a progress bar for, Arthur and Eddie are conversations. The
     * distinction is not "worker vs. chat" and not the engine name — it is
     * whether there is a plan — so the engine declares it rather than the
     * view keeping a list that goes stale.
     *
     * <p>Default {@code false}: an engine appears in the run view only by
     * saying so.
     */
    default boolean planShaped() {
        return false;
    }

    /**
     * Whether this engine's terminal events (DONE / FAILED) carry a
     * text that a parent orchestrator can RELAY verbatim to the user.
     *
     * <p>{@code true} (default) — LLM-driven worker engines like
     * Ford / Marvin / Zaphod / Eddie. The {@code humanSummary} of
     * their terminal events is already a natural-language answer
     * authored by the engine's LLM; {@code RELAY} just forwards it.
     *
     * <p>{@code false} — engines that produce engine-internal output:
     * Slartibartfast emits "Recipe persisted at …", Hactar emits
     * "Hactar executed '…' (55ms). Return value: ```json 5489649```".
     * Useful for forensics, but not what a human wanted to read.
     * {@link ParentNotificationListener} routes such terminal events
     * through the {@code engine-output-translator} LightLlm recipe
     * before queueing them, so the parent's RELAY still ends with a
     * natural answer matching the original user goal.
     *
     * <p>Recipes can override this at spawn time (recipe field
     * {@code outputKind: user_facing | engine_plumbing}) when a
     * project bundles a Hactar-script that, exceptionally, already
     * produces a user-facing reply.
     */
    default boolean producesUserFacingOutput() {
        return true;
    }

    /**
     * Whether THIS engine relays a child's terminal output VERBATIM to
     * a human — the deciding half of whether the engine-output-
     * translator runs for a child event ({@link ParentNotificationListener}):
     * translation exists so a relayed child report reads like a
     * natural answer, and it is built for exactly that case.
     *
     * <p>{@code false} (default) — the parent composes its own reply
     * from the event (LLM agents: Hactar's session identity, Ford
     * workers, Zaphod heads, the Wowbagger operator) or consumes the
     * structured payload (deterministic orchestrators: Vogon, Marvin).
     * For those the RAW technical summary is strictly better: the
     * translator is a lossy fast-tier rewrite that may drop or even
     * misstate machine facts (observed live, Live-Fund 8: Slart
     * persisted a script, the translator turned "plan-only —
     * generated and persisted, not executed" into "the script was not
     * written", the composing parent believed it and re-spawned the
     * author seven times).
     *
     * <p>{@code true} — engines whose RELAY passes child output
     * through to the user unchanged (Arthur's RELAY, Eddie's
     * RELAY/RELAY_INBOX). Only they get the translated text.
     */
    default boolean relaysChildOutputVerbatim() {
        return false;
    }

    // ─── Lifecycle ──────────────────────────────────────────────────────

    /** First entry — engine initialises its state, writes greeting / plans task-tree. */
    void start(ThinkProcessDocument process, ThinkEngineContext context);

    /** Resume from {@code SUSPENDED} or {@code PAUSED}. */
    void resume(ThinkProcessDocument process, ThinkEngineContext context);

    /** Session-driven suspend — halt at the next safe boundary, no finalisation. */
    void suspend(ThinkProcessDocument process, ThinkEngineContext context);

    /** Deliver a user / sibling-process / tool-result message to the engine. */
    void steer(ThinkProcessDocument process, ThinkEngineContext context, SteerMessage message);

    /**
     * Run a single lane-turn. The runtime calls this whenever the
     * process's pending queue is woken — by a fresh user-input
     * append, a parent-routed {@code ProcessEvent}, or an explicit
     * {@code ProcessEventEmitter#scheduleTurn}. The engine's
     * responsibility is to drain {@link ThinkEngineContext#drainPending()}
     * and process every queued message in this turn.
     *
     * <p>The default implementation is the per-message-{@code steer}
     * fallback used by simple engines like Ford: drain, hand each
     * message to {@link #steer}, repeat until the queue stays empty
     * across a full pass (Auto-Wakeup). Engines that benefit from a
     * single LLM round-trip per turn (Arthur and other orchestrators)
     * override this to fold the whole inbox into one call.
     */
    default void runTurn(ThinkProcessDocument process, ThinkEngineContext context) {
        // Soft ceiling on drain passes. A steer() path that re-enqueues a
        // pending message on the same process every pass (self-append or a
        // fast external flood) would otherwise spin forever, pinning the
        // process lane exclusively and starving all other lane work. Bail with
        // a warn after the ceiling; the next scheduled turn resumes the drain.
        final int maxPasses = 10_000;
        for (int pass = 0; pass < maxPasses; pass++) {
            var drained = context.drainPending();
            if (drained.isEmpty()) return;
            for (SteerMessage msg : drained) {
                steer(process, context, msg);
            }
        }
        LoggerFactory.getLogger(ThinkEngine.class)
                .warn(
                        "Default runTurn hit the {}-pass drain ceiling for process id='{}' — "
                                + "yielding the lane; a steer path is likely re-enqueuing every pass",
                        maxPasses,
                        process.getId());
    }

    /** Final stop. Process becomes {@code STOPPED}. */
    void stop(ThinkProcessDocument process, ThinkEngineContext context);

    /**
     * Build the report this engine sends to its parent process when
     * a life-cycle transition fires (DONE / FAILED / STOPPED /
     * BLOCKED). The runtime ({@link ParentNotificationListener})
     * calls this whenever a parent exists and renders the result
     * into the {@code ProcessEvent} that lands in the parent's
     * pending queue.
     *
     * <p>Default produces a minimal generic line — useful for
     * reactive engines like Arthur and Ford whose final reply
     * already lives in the chat log and gets read separately.
     * Engines that synthesize a substantive result of their own
     * (Marvin's tree-AGGREGATE, Vogon's phase-synthesis) override
     * this to ship the actual content up to the parent — saves the
     * parent from having to dig into the child's storage.
     *
     * <p>The {@code parentProcessId} of the calling process can be
     * {@code null} (top-level run); engines should not branch on
     * that here — the listener will just skip emitting if there's
     * no parent.
     */
    default ParentReport summarizeForParent(ThinkProcessDocument process, ProcessEventType eventType) {
        return ParentReport.of("Child process " + process.getId() + " status="
                + eventType.name().toLowerCase());
    }
}
