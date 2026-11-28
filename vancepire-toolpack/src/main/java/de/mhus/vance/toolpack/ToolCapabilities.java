package de.mhus.vance.toolpack;

/**
 * Names of host capabilities a {@link Tool} may require
 * ({@link Tool#requiresCapabilities()}). A host that lacks a capability leaves the
 * tool out of every inventory instead of listing it and failing on call. Most capabilities
 * belong to the server; {@link #RUNNER} and — where the server has no ffmpeg of its own —
 * {@link #AUDIO_TOOLS} can instead come from the project's runner.
 */
public final class ToolCapabilities {

    /**
     * Programs started on the server itself on behalf of a tenant (an R daemon, a local LaTeX run,
     * a stdio MCP server). Absent on a strict shared server
     * ({@code vance.exec.isolation.strict=true}), where such work belongs on the runner.
     */
    public static final String LOCAL_EXEC = "local-exec";

    /**
     * Local audio editing (ffmpeg/ffprobe): {@code audio_info}, {@code audio_trim},
     * {@code audio_mix}, {@code audio_concat}, {@code audio_convert}. Present when the
     * programs run on this host; the cloud image ships without them.
     */
    public static final String AUDIO_TOOLS = "audio-tools";

    /**
     * A runner serves the project ({@code planning/archive/runner.md}): the {@code runner_*} tools.
     * Never a property of the server — it is true per project, so a host cannot have it and the
     * tools show up only for projects that do.
     */
    public static final String RUNNER = "runner";

    private ToolCapabilities() {}
}
