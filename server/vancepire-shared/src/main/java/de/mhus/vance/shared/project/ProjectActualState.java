package de.mhus.vance.shared.project;

/**
 * What the server is doing with a project right now — the <em>actual</em> counterpart of the
 * desired {@link ProjectStatus}. Reset to {@link #STOPPED} at every server start, because a process
 * that dies cannot write it.
 */
public enum ProjectActualState {

    /** Not running. */
    STOPPED,

    /** The project is being brought up: RAG, engines. Transient. */
    STARTING,

    /** The project is served. */
    RUNNING,

    /** The project is being taken down. Transient. */
    STOPPING
}
