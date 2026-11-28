package de.mhus.vance.api.ws;

/**
 * Canonical Connection-Profile string constants used in the WebSocket
 * handshake (wire-level) and as keys in recipe profile-blocks.
 *
 * <p>Profile is intentionally an <em>open string</em>, not an enum: tenants
 * may introduce custom profiles (e.g. {@code "ci-bot"}, {@code "kiosk"}) and
 * configure recipe-profile-blocks for them without a Java code change. The
 * brain validates only the <em>shape</em> of the value (lowercase, alpha-num
 * + {@code _-}, ≤ 32 chars), not its identity.
 *
 * <p>This class collects the well-known names so server- and client-side
 * code that hardcodes a specific profile (e.g. {@code vance-foot} always
 * connects with {@link #FOOT}) gets compile-time safety instead of stringly-
 * typed magic.
 *
 * <p>Wire-level default when the client omits {@code ?profile=} is
 * {@link #WEB} — the most restrictive canonical value.
 *
 * <p>Recipe-block fallback uses {@link #DEFAULT} as the catch-all key when
 * no exact-match block exists in a recipe (see
 * {@code specification/public/recipes.md} §6a).
 *
 * <p>{@link #DAEMON} is reserved for future {@code vance-foot -d} headless
 * mode — currently has no special server-side behavior; documented in
 * {@code specification/public/client-protokoll-erweiterbarkeit.md} §2.1a.
 */
public final class Profiles {

    /** Terminal client ({@code vance-foot}). Has shell + FS tools + client-side {@code agent.md} manual. */
    public static final String FOOT = "foot";

    /**
     * Browser-based UI ({@code @vance/vance-face}). Registers UI-state tools
     * via {@code client-tool-register}, never the local file/exec families.
     * Wire default when {@code ?profile=} is omitted.
     */
    public static final String WEB = "web";

    /**
     * Facelift desktop app (Electron, {@code @vance/facelift-desktop}) — the
     * hosted web UI behind an Electron bridge. Registers the
     * {@code client_file_*} / {@code client_exec_*} families on its session when
     * the bridge is present and the user enabled them per account; execution and
     * the permission gate run entirely in the app's main process (see
     * {@code planning/archive/desktop-agent-tools.md}).
     */
    public static final String DESKTOP = "desktop";

    /** Mobile app (future). Restricted tool set, shorter sessions. */
    public static final String MOBILE = "mobile";

    /** Headless tool-provider mode (future, {@code vance-foot -d}). Reserved name. */
    public static final String DAEMON = "daemon";

    /**
     * Eddie hub engine acting as outbound client to a worker project's
     * Arthur (cross-project). Distinguishes Eddie-mediated worker
     * conversations from direct user-driven ones — among other things,
     * filters out client-side tools whose results couldn't be routed
     * back to a specific user-WS. See
     * {@code specification/public/eddie-engine.md} §8.4 and
     * {@code specification/engine-message-routing.md} §4.1.1.
     */
    public static final String EDDIE = "eddie";

    /**
     * Cron-triggered system client — see {@code specification/public/scheduler.md}.
     * No WebSocket connection, no client-side tools, no local manual. Used
     * as the {@code profile} on the system session a scheduler owns so
     * recipe-profile-blocks can target scheduler-spawned processes
     * separately from human-driven ones.
     */
    public static final String SCHEDULER = "scheduler";

    /**
     * Ursahook-triggered system client — see {@code specification/public/ursahooks.md}.
     * Used as the {@code profile} on the system session an ursahook owns when
     * its action is a recipe-spawn (`recipe:`). No WebSocket connection,
     * no client-side tools. Recipe-profile-blocks can target ursahook-spawned
     * processes separately from human-driven ones.
     */
    public static final String HOOK = "hook";

    /** Catch-all key for recipe-profile-blocks when no exact-match block exists. */
    public static final String DEFAULT = "default";

    /**
     * Shape-validation pattern for profile strings. Profiles that match
     * are accepted by the brain — whether they have a recipe-block or
     * fall through to {@link #DEFAULT} is a separate question handled
     * by the recipe resolver.
     */
    public static final String PATTERN = "^[a-z][a-z0-9_-]{0,31}$";

    private Profiles() {}
}
