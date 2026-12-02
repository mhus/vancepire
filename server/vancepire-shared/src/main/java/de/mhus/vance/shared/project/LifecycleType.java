package de.mhus.vance.shared.project;

/**
 * Whether a project must be actively kept running.
 *
 * <p>{@link #HOMELESS} is hard-wired to the tenant project {@code _tenant}
 * ({@code ProjectService.isHomeless}) and immutable. Every other project —
 * the personal hubs {@code _user_<login>} included — starts as {@link #AUTO}.
 * For {@link ProjectKind#NORMAL} projects the other two are <b>operator
 * overrides</b>, switchable at runtime via {@code ProjectService.setLifecycleType};
 * SYSTEM projects keep the type they were created with, except the
 * personal hubs, which an operator may pin {@link #EPHEMERAL}.
 *
 * <p>{@link #AUTO} gives "not decided" its own name, so it cannot be mistaken for an explicit
 * opt-out, and lets the derived {@code ProjectDocument.ownerRequired} answer.
 */
public enum LifecycleType {

    /**
     * Never started: no sessions, no lane, no scheduler runs of its own. Its documents are read
     * straight from Mongo — the tenant project is a storage place for the cascade. Set at create
     * time for the tenant project only.
     */
    HOMELESS,

    /**
     * Default for user projects: let {@code ProjectDocument.ownerRequired}
     * decide. A project holding scheduler entries, hooks or event triggers is kept running; one
     * holding only documents waits until somebody uses it.
     *
     * <p>The point of the default is that it cannot be forgotten — adding a
     * scheduler is the act that makes a project need to run, so nobody has
     * to also remember a flag.
     */
    AUTO,

    /**
     * Operator override: never bring this online by itself, whatever it
     * contains. Only a trigger, a session bind or a direct client request
     * brings it up; after a restart it lies dormant until something asks
     * again. Use for projects whose background work is deliberately paused.
     *
     * <p>Also while it is loaded on demand: its scheduler entries and hooks are not
     * bootstrapped, so nothing of it runs besides what the person in it starts.
     */
    EPHEMERAL,

    /**
     * Operator override: keep running even without any background documents. Started again after
     * every server start.
     */
    PERMANENT
}
