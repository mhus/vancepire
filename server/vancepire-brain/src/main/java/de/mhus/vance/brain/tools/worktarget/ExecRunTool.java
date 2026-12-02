package de.mhus.vance.brain.tools.worktarget;

import de.mhus.vance.toolpack.ToolLabels;
import java.util.List;
import java.util.Map;
import org.springframework.stereotype.Component;

@Component("workTargetExecRunTool")
public class ExecRunTool extends AbstractWorkTargetTool {

    private static final Map<String, Object> SCHEMA = Map.of(
            "type", "object",
            "properties",
                    Map.of(
                            "command",
                                    Map.of(
                                            "type", "string",
                                            "description", "Shell command to run. Full shell syntax allowed."),
                            "dirName",
                                    Map.of(
                                            "type",
                                            "string",
                                            "description",
                                            "RUNNER only: override the RootDir used as cwd. "
                                                    + "Ignored when active target is CLIENT (Foot picks "
                                                    + "its own --workdir as cwd)."),
                            "waitMs",
                                    Map.of(
                                            "type", "integer",
                                            "description", "How many ms to block waiting for completion."),
                            "deadlineSeconds",
                                    Map.of(
                                            "type", "integer",
                                            "description", "Optional hard-kill deadline (seconds from now).")),
            "required", List.of("command"));

    public ExecRunTool(WorkTargetDispatcher dispatcher) {
        super(dispatcher);
    }

    @Override
    public String name() {
        return "exec_run";
    }

    @Override
    public String description() {
        return "Execute a shell command at the active work target. CWD "
                + "is the Foot --workdir for CLIENT or the workspace "
                + "RootDir for RUNNER — the active target picks where it "
                + "runs. Dispatches to client_exec_run or runner_exec_run.";
    }

    @Override
    public Map<String, Object> paramsSchema() {
        return SCHEMA;
    }

    @Override
    public java.util.Set<String> labels() {
        return java.util.Set.of(ToolLabels.WORKER, "executive", "side-effect");
    }

    @Override
    public @org.jspecify.annotations.Nullable String troubleshootingHint() {
        return "Non-zero exit = inspect stderr (exec_tail); timeout = retry with deadlineSeconds; missing binary = adjust PATH or use full path.";
    }

    @Override
    public java.util.Set<String> prakLabels() {
        return java.util.Set.of("execution", "shell");
    }

    @Override
    protected String clientBackend() {
        return "client_exec_run";
    }

    @Override
    protected String runnerBackend() {
        return "runner_exec_run";
    }
}
