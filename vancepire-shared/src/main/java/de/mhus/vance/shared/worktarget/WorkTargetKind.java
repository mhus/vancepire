package de.mhus.vance.shared.worktarget;

/**
 * Where the generic {@code file_*} / {@code exec_*} tools dispatch
 * to. Three surfaces today, plus {@link #NONE} for "nowhere":
 *
 * <ul>
 *   <li>{@link #CLIENT} — the user's local host, accessed via the
 *       Foot CLI bound to the current session. Backend tools:
 *       {@code client_file_*}, {@code client_exec_*}. The Foot client
 *       must be connected to the session; if disconnected the dispatch
 *       fails with a clear error.</li>
 *   <li>{@link #DAEMON} — a named {@code profile=daemon} Foot client
 *       registered in the same project (see {@code DaemonRegistry}).
 *       Routes the {@code client_*} backend tools over the daemon's
 *       WebSocket instead of the session-bound Foot. The
 *       {@code targetName} field carries the required daemon name;
 *       the dispatch fails with a clear error when no such daemon is
 *       online in the project.</li>
 *   <li>{@link #RUNNER} — the project's runner (its own, its tenant's or the
 *       configured fallback; {@code planning/archive/runner.md}): a separate process
 *       that holds its own RootDirs and runs commands outside the brain.
 *       Backend tools: {@code runner_file_*}, {@code runner_exec_*}. The
 *       {@code targetName} picks the runner-side RootDir; {@code null} means a
 *       temp RootDir the runner creates for the process on first use.</li>
 *   <li>{@link #NONE} — no surface: no runner serves the project and no
 *       client is bound. Every {@code file_*} / {@code exec_*} call fails with
 *       a clear error until a client, daemon or runner is available.</li>
 * </ul>
 */
public enum WorkTargetKind {
    CLIENT,
    DAEMON,
    RUNNER,
    NONE
}
