package de.mhus.vance.foot.tools.exec;

import de.mhus.vance.foot.session.SessionService;
import de.mhus.vance.foot.tools.ClientTool;
import java.util.List;
import java.util.Map;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

/**
 * Runs a shell command on the foot host and waits up to {@code waitMs}
 * (default 15 s) for completion. If the job finishes in time you get
 * status + stdout + stderr; otherwise the response carries the job id
 * and {@code status=RUNNING} — follow up with {@code client_exec_status}.
 */
@Component
@RequiredArgsConstructor
public class ClientExecRunTool implements ClientTool {

    private static final long DEFAULT_WAIT_MS = 15_000;

    /**
     * Hard cap on the inline wait, kept safely below the brain's
     * client-tool invocation timeout
     * ({@code ClientToolSource.INVOCATION_TIMEOUT_SECONDS} = 30s, plus
     * WS round-trip headroom). A caller that passes a build-length
     * {@code waitMs} would otherwise block past that timeout — the brain
     * then fails the call and never receives the job id to poll. Capping
     * forces the intended async hand-off: long commands come back as
     * {@code status=RUNNING} + a job id well within the window, and
     * {@code client_exec_status} polls to completion (the job keeps
     * running in the background regardless of the inline wait).
     */
    private static final long MAX_WAIT_MS = 20_000;

    private static final Map<String, Object> SCHEMA = Map.of(
            "type", "object",
            "properties",
                    Map.of(
                            "command",
                                    Map.of(
                                            "type",
                                            "string",
                                            "description",
                                            "Shell command to run on the user's machine "
                                                    + "(bash via /bin/sh -c on Linux/macOS, "
                                                    + "cmd.exe /c on Windows). Full shell syntax "
                                                    + "allowed; CWD is the foot's working dir."),
                            "waitMs",
                                    Map.of(
                                            "type",
                                            "integer",
                                            "description",
                                            "Milliseconds to wait INLINE for completion before "
                                                    + "returning. Default 15 000, capped at ~20 000. "
                                                    + "This is only the inline wait — a longer command "
                                                    + "(build, test suite) is NOT cut off: it keeps "
                                                    + "running in the background and the call returns "
                                                    + "status=RUNNING with a job id. Poll "
                                                    + "client_exec_status(id) until it finishes. Do NOT "
                                                    + "pass a huge waitMs to 'wait out' a long command."),
                            "deadlineSeconds",
                                    Map.of(
                                            "type",
                                            "integer",
                                            "description",
                                            "Optional hard-kill deadline (seconds from now). "
                                                    + "If the subprocess is still running when the "
                                                    + "deadline passes, the foot KILLS it (SIGTERM) "
                                                    + "and posts an EXEC_TIMEOUT event to your inbox "
                                                    + "— the command does NOT finish, so its output "
                                                    + "stays partial. Size this to your WORST-CASE "
                                                    + "runtime estimate with generous headroom: a "
                                                    + "full build, test suite or benchmark routinely "
                                                    + "runs far longer than a first guess. For "
                                                    + "open-ended jobs prefer to OMIT it entirely — "
                                                    + "the job then runs to completion in the "
                                                    + "background and posts EXEC_FINISHED when done "
                                                    + "(park with WAIT meanwhile; that event wakes "
                                                    + "you). Unlike brain's exec_run there is no "
                                                    + "extend/lease API on the foot — pass the full "
                                                    + "intended timeout up front.")),
            "required", List.of("command"));

    private final ClientExecutorService executor;
    private final SessionService sessionService;

    @Override
    public String name() {
        return "client_exec_run";
    }

    @Override
    public String description() {
        return "Run a shell command on the user's machine (foot client) and "
                + "wait up to ~15s. If it finishes in time you get status + stdout "
                + "+ stderr; otherwise the response carries a job id and "
                + "status=RUNNING — follow up with client_exec_status. Logs "
                + "live at stdoutPath/stderrPath; page through them with bounded "
                + "follow-ups (head, tail, grep -m, sed -n 'A,Bp').";
    }

    @Override
    public boolean primary() {
        return false;
    }

    @Override
    public boolean deferred() {
        return true;
    }

    @Override
    public String searchHint() {
        return "Explicit CLIENT variant of exec_run — targets the user's machine (foot host) regardless of the work target. Prefer exec_run.";
    }

    @Override
    public Map<String, Object> paramsSchema() {
        return SCHEMA;
    }

    @Override
    public java.util.Set<String> labels() {
        return java.util.Set.of("executive", "side-effect");
    }

    @Override
    public @org.jspecify.annotations.Nullable String troubleshootingHint() {
        return "Requires CLIENT target. Non-zero exit = inspect stderr (exec_tail); timeout = job was KILLED before finishing, re-run with a larger deadlineSeconds or omit it; missing binary = adjust PATH or use full path.";
    }

    @Override
    public java.util.Set<String> prakLabels() {
        return java.util.Set.of("execution", "shell", "client");
    }

    @Override
    public Map<String, Object> invoke(Map<String, Object> params) {
        Object rawCmd = params == null ? null : params.get("command");
        if (!(rawCmd instanceof String command) || command.isBlank()) {
            throw new IllegalArgumentException("'command' is required and must be a non-empty string");
        }
        long waitMs = DEFAULT_WAIT_MS;
        Object rawWait = params == null ? null : params.get("waitMs");
        if (rawWait instanceof Number n && n.longValue() >= 0) {
            waitMs = n.longValue();
        }
        // Never block inline past the brain's tool timeout — background
        // long commands and let client_exec_status poll (see MAX_WAIT_MS).
        waitMs = Math.min(waitMs, MAX_WAIT_MS);
        java.time.Instant deadline = null;
        Object rawDeadline = params == null ? null : params.get("deadlineSeconds");
        if (rawDeadline instanceof Number d && d.longValue() > 0) {
            deadline = java.time.Instant.now().plusSeconds(d.longValue());
        }
        SessionService.BoundSession bind = sessionService.current();
        String sessionId = bind == null ? null : bind.sessionId();
        String projectId = bind == null ? null : bind.projectId();
        ClientExecJob job = executor.submit(command, sessionId, projectId, deadline);
        executor.waitFor(job, waitMs);
        return ClientExecJobRenderer.render(job);
    }
}
