package de.mhus.vance.api.projects;

import de.mhus.vance.api.annotations.GenerateTypeScript;

/**
 * What a project is doing right now, as the user sees it. Read from the
 * ephemeral live state in Redis, never from the database: the project's
 * stored actual state is only valid while its lease lives, and the live state
 * has to say so honestly when nobody can vouch for it.
 */
@GenerateTypeScript("projects")
public enum ProjectLiveState {

    /** Nothing vouches for the project. The server derives a state from the project document when no live entry exists, so this is reserved for a client that has no information at all (list not loaded yet, signal feed expired). */
    UNKNOWN,

    /** Not running anywhere. */
    STOPPED,

    /** The holding server is bringing the project up. */
    STARTING,

    /** The holding server serves the project. */
    RUNNING,

    /** The holding server is taking the project down. */
    STOPPING
}
