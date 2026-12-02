package de.mhus.vance.brain.tools.worktarget;

import de.mhus.vance.toolpack.ToolLabels;
import java.util.List;
import java.util.Map;
import org.springframework.stereotype.Component;

@Component("workTargetFileWriteTool")
public class FileWriteTool extends AbstractWorkTargetTool {

    private static final Map<String, Object> SCHEMA = Map.of(
            "type", "object",
            "properties",
                    Map.of(
                            "path",
                                    Map.of(
                                            "type", "string",
                                            "description",
                                                    "File path. Relative interpretation depends on active work target."),
                            "dirName",
                                    Map.of(
                                            "type", "string",
                                            "description", "RUNNER only: override the active RootDir for this call."),
                            "content",
                                    Map.of(
                                            "type", "string",
                                            "description", "Full file content. Replaces any existing content."),
                            "expectedContentHash",
                                    Map.of(
                                            "type",
                                            "string",
                                            "description",
                                            "Optional If-Match guard: the "
                                                    + "contentHash from your last file_read of "
                                                    + "this file. The write is refused when the "
                                                    + "file changed meanwhile.")),
            "required", List.of("path", "content"));

    public FileWriteTool(WorkTargetDispatcher dispatcher) {
        super(dispatcher);
    }

    @Override
    public String name() {
        return "file_write";
    }

    @Override
    public String description() {
        return "Create or overwrite a text file at the active work target. "
                + "Pass the contentHash from your last file_read as "
                + "expectedContentHash to refuse the write when the file "
                + "changed since that read. Dispatches to "
                + "client_file_write (CLIENT) or "
                + "runner_file_write (RUNNER) transparently.";
    }

    @Override
    public Map<String, Object> paramsSchema() {
        return SCHEMA;
    }

    @Override
    public java.util.Set<String> labels() {
        return java.util.Set.of(ToolLabels.WORKER, "write", "side-effect");
    }

    @Override
    public @org.jspecify.annotations.Nullable String troubleshootingHint() {
        return "Permission denied = check target/path; CLIENT needs Foot connected; "
                + "contentHash mismatch = file changed since your read, read it again before overwriting.";
    }

    @Override
    public java.util.Set<String> prakLabels() {
        return java.util.Set.of("filesystem");
    }

    @Override
    protected String clientBackend() {
        return "client_file_write";
    }

    @Override
    protected String runnerBackend() {
        return "runner_file_write";
    }
}
