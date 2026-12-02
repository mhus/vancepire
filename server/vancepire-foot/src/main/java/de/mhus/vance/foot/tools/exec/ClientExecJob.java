package de.mhus.vance.foot.tools.exec;

import java.nio.file.Path;
import java.time.Instant;
import org.jspecify.annotations.Nullable;

/**
 * One client-side exec job. Mutable: pump threads append output and
 * the worker flips status/exitCode as the process progresses.
 * {@code volatile} on the flippable fields is enough — no method
 * reads two correlated fields together.
 */
final class ClientExecJob {

    private final String id;
    private final String command;
    private final Path stdoutFile;
    private final Path stderrFile;
    private final Instant startedAt;
    private final @Nullable String sessionId;
    private final @Nullable String projectId;

    private final StringBuilder stdout = new StringBuilder();
    private final StringBuilder stderr = new StringBuilder();

    private volatile ClientExecStatus status = ClientExecStatus.RUNNING;
    private volatile @Nullable Integer exitCode;
    private volatile @Nullable Instant finishedAt;
    private volatile @Nullable Process process;
    private volatile Instant lastOutputAt;
    private volatile @Nullable Instant deadline;
    private volatile boolean timedOut;

    ClientExecJob(String id, String command, Path stdoutFile, Path stderrFile) {
        this(id, command, stdoutFile, stderrFile, null, null);
    }

    ClientExecJob(
            String id,
            String command,
            Path stdoutFile,
            Path stderrFile,
            @Nullable String sessionId,
            @Nullable String projectId) {
        this.id = id;
        this.command = command;
        this.stdoutFile = stdoutFile;
        this.stderrFile = stderrFile;
        this.startedAt = Instant.now();
        this.lastOutputAt = this.startedAt;
        this.sessionId = sessionId;
        this.projectId = projectId;
    }

    String id() {
        return id;
    }

    String command() {
        return command;
    }

    Path stdoutFile() {
        return stdoutFile;
    }

    Path stderrFile() {
        return stderrFile;
    }

    Instant startedAt() {
        return startedAt;
    }

    @Nullable
    String sessionId() {
        return sessionId;
    }

    @Nullable
    String projectId() {
        return projectId;
    }

    @Nullable
    Instant finishedAt() {
        return finishedAt;
    }

    void finishedAt(Instant t) {
        this.finishedAt = t;
    }

    ClientExecStatus status() {
        return status;
    }

    void status(ClientExecStatus s) {
        this.status = s;
    }

    @Nullable
    Integer exitCode() {
        return exitCode;
    }

    void exitCode(@Nullable Integer c) {
        this.exitCode = c;
    }

    @Nullable
    Process process() {
        return process;
    }

    void process(Process p) {
        this.process = p;
    }

    void appendStdout(String line) {
        synchronized (stdout) {
            stdout.append(line).append('\n');
        }
        lastOutputAt = Instant.now();
    }

    void appendStderr(String line) {
        synchronized (stderr) {
            stderr.append(line).append('\n');
        }
        lastOutputAt = Instant.now();
    }

    Instant lastOutputAt() {
        return lastOutputAt;
    }

    String readStdout() {
        synchronized (stdout) {
            return stdout.toString();
        }
    }

    String readStderr() {
        synchronized (stderr) {
            return stderr.toString();
        }
    }

    boolean isTerminal() {
        return status != ClientExecStatus.RUNNING;
    }

    @Nullable
    Instant deadline() {
        return deadline;
    }

    void deadline(@Nullable Instant d) {
        this.deadline = d;
    }

    boolean timedOut() {
        return timedOut;
    }

    /**
     * Atomic watchdog kill: transition from RUNNING to KILLED and set
     * the {@code timedOut} marker in one synchronised step so a racing
     * natural-completion path can't both win and emit a wrong status.
     * Returns {@code true} when this caller claimed the kill.
     */
    synchronized boolean attemptWatchdogKill() {
        if (status != ClientExecStatus.RUNNING) {
            return false;
        }
        status = ClientExecStatus.KILLED;
        timedOut = true;
        finishedAt = Instant.now();
        return true;
    }
}
