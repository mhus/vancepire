package de.mhus.vance.brain.recipe;

import de.mhus.vance.api.session.SessionLifecycleConfig;
import java.util.List;
import java.util.Map;
import org.jspecify.annotations.Nullable;

/**
 * Per-Connection-Profile override block on a recipe. Applied on top of the
 * recipe-base values during {@link RecipeResolver#apply}. See
 * {@code specification/public/recipes.md} §6a and
 * {@code specification/public/session-lifecycle.md} §6 for the schema and the
 * merge rules.
 *
 * <p>Lookup cascade: exact-match key → {@code default} key → empty (no overlay).
 * The {@code default} key is the only profile-block name with reserved
 * semantics; everything else is open string and configurable per tenant.
 *
 * <p>{@code session} carries the per-profile {@link SessionLifecycleConfig}
 * (onDisconnect, onIdle, onSuspend, idleTimeoutMs, suspendKeepDurationMs).
 * Only consumed when this is the bootstrap-recipe of a {@code session-create}
 * — worker spawns ignore it.
 *
 * <p>{@code allowedToolsDefer} demotes tools to the deferred bucket
 * (LLM sees them only via the discovery block + {@code tool_description}
 * activation). {@code modes} carries per-mode overlays — keyed by
 * the engine's mode names (Arthur: {@code EXPLORING}, {@code PLANNING},
 * {@code EXECUTING}, {@code NORMAL}; the literal {@code default} key
 * is the catch-all). See {@code planning/rejected/tool-schema-deferral.md} §14.
 *
 * <p>{@code manuals} from the spec is intentionally not parsed yet — the
 * doc/manual consolidation is still open ({@code instructions/_todo-0.3.0.md}).
 * When manuals are wired, the field is added here without breaking the
 * recipe schema.
 */
public record ProfileBlock(
        List<String> allowedToolsAdd,
        List<String> allowedToolsRemove,
        List<String> allowedToolsDefer,
        List<String> allowedToolsKeep,
        List<String> allowedToolsDropFirst,
        Map<String, RecipeModeBlock> modes,
        @Nullable String promptPrefixAppend,
        Map<String, Object> params,
        @Nullable SessionLifecycleConfig sessionLifecycleConfig) {

    /** Reusable empty block for profiles that have no overlay. */
    public static final ProfileBlock EMPTY =
            new ProfileBlock(List.of(), List.of(), List.of(), List.of(), List.of(), Map.of(), null, Map.of(), null);

    /**
     * Block without budget-priority hints — the shape that existed
     * before {@code allowedToolsKeep} / {@code allowedToolsDropFirst}.
     */
    public ProfileBlock(
            List<String> allowedToolsAdd,
            List<String> allowedToolsRemove,
            List<String> allowedToolsDefer,
            Map<String, RecipeModeBlock> modes,
            @Nullable String promptPrefixAppend,
            Map<String, Object> params,
            @Nullable SessionLifecycleConfig sessionLifecycleConfig) {
        this(
                allowedToolsAdd,
                allowedToolsRemove,
                allowedToolsDefer,
                List.of(),
                List.of(),
                modes,
                promptPrefixAppend,
                params,
                sessionLifecycleConfig);
    }

    /**
     * {@code true} when this block carries a <em>visibility</em> overlay.
     *
     * <p>Deliberately blind to {@code allowedToolsKeep} /
     * {@code allowedToolsDropFirst}: visibility resolves first-hit-wins
     * down the cascade, so counting a priority-only block here would let
     * it shadow the recipe's add/defer lists. Priority hints are unioned
     * across the cascade instead — see
     * {@link RecipeResolver#toolFilterFor}.
     */
    public boolean hasToolFilter() {
        return (allowedToolsAdd != null && !allowedToolsAdd.isEmpty())
                || (allowedToolsRemove != null && !allowedToolsRemove.isEmpty())
                || (allowedToolsDefer != null && !allowedToolsDefer.isEmpty());
    }
}
