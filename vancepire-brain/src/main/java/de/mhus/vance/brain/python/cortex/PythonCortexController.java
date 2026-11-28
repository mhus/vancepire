package de.mhus.vance.brain.python.cortex;

import de.mhus.vance.api.python.PythonExecuteRequest;
import de.mhus.vance.api.python.PythonExecuteResponse;
import de.mhus.vance.api.python.PythonExecutionStatus;
import de.mhus.vance.brain.permission.RequestAuthority;
import de.mhus.vance.brain.tools.runner.RunnerJobs;
import de.mhus.vance.brain.tools.runner.RunnerWork;
import de.mhus.vance.shared.document.DocumentDocument;
import de.mhus.vance.shared.document.DocumentService;
import de.mhus.vance.shared.permission.Action;
import de.mhus.vance.shared.permission.Resource;
import de.mhus.vance.toolpack.ToolException;
import de.mhus.vance.toolpack.ToolInvocationContext;
import jakarta.servlet.http.HttpServletRequest;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.jspecify.annotations.Nullable;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

/**
 * REST surface for Python script execution from the Cortex Web-UI.
 *
 * <p>The Cortex run button hits {@code POST /python/execute}; the
 * frontend polls {@code GET /python/executions/{id}} for status +
 * stdout/stderr until terminal. Cancellation goes through
 * {@code POST /python/executions/{id}/cancel}.
 *
 * <p>The script runs on the project's runner: the canonical {@code _python}
 * RootDir (a venv) is found or created there, the source is written into it
 * and started as an exec job, whose status and output the poll reads back.
 * A project without a runner answers 409 — there is no server-side place to
 * run it.
 */
@RestController
@RequiredArgsConstructor
@Slf4j
public class PythonCortexController {

    /** The interpreter inside the RootDir's venv. */
    private static final String PYTHON = ".venv/bin/python";

    /** Label of the canonical Python RootDir ({@code PythonHandler.DEFAULT_LABEL}). */
    private static final String PYTHON_LABEL = "_python";

    private final RunnerWork runner;
    private final RunnerJobs runnerJobs;
    private final DocumentService documentService;
    private final RequestAuthority authority;

    @PostMapping("/brain/{tenant}/python/execute")
    public PythonExecuteResponse execute(
            @PathVariable("tenant") String tenant,
            @RequestParam(value = "projectId", required = false) @Nullable String projectId,
            @RequestParam(value = "sessionId", required = false) @Nullable String sessionId,
            @RequestBody PythonExecuteRequest request,
            HttpServletRequest httpRequest) {

        String code;
        @Nullable String resolvedProjectId = projectId;
        @Nullable String documentPath = null;
        if (request.getScriptId() != null && !request.getScriptId().isBlank()) {
            DocumentDocument doc = loadOwned(tenant, request.getScriptId());
            authority.enforce(
                    httpRequest, new Resource.Document(tenant, doc.getProjectId(), doc.getPath()), Action.EXECUTE);
            code = documentService.readContent(doc);
            if (resolvedProjectId != null && !resolvedProjectId.equals(doc.getProjectId())) {
                // EXECUTE was checked on the document's project only; running elsewhere would skip it.
                throw new ResponseStatusException(
                        HttpStatus.BAD_REQUEST, "projectId does not match the project of the script");
            }
            resolvedProjectId = doc.getProjectId();
            documentPath = doc.getPath();
        } else if (request.getCode() != null && !request.getCode().isBlank()) {
            code = request.getCode();
            if (resolvedProjectId == null) {
                throw new ResponseStatusException(
                        HttpStatus.BAD_REQUEST, "projectId is required when executing inline code");
            }
            authority.enforce(httpRequest, new Resource.Project(tenant, resolvedProjectId), Action.EXECUTE);
        } else {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Either scriptId or code must be supplied");
        }

        List<String> args = request.getArgs() == null ? List.of() : request.getArgs();
        String username = (String) httpRequest.getAttribute(de.mhus.vance.shared.access.AccessFilterBase.ATTR_USERNAME);
        ToolInvocationContext ctx = new ToolInvocationContext(tenant, resolvedProjectId, sessionId, null, username);
        String executionId;
        try {
            executionId = start(ctx, code, args, request.getFlags());
        } catch (ToolException e) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, e.getMessage(), e);
        }
        log.debug("Cortex python run {} started for {}/{} ({})", executionId, tenant, resolvedProjectId, documentPath);
        return PythonExecuteResponse.builder().executionId(executionId).build();
    }

    @GetMapping("/brain/{tenant}/python/executions/{executionId}")
    public PythonExecutionStatus status(
            @PathVariable("tenant") String tenant,
            @PathVariable("executionId") String executionId,
            @RequestParam("projectId") String projectId,
            HttpServletRequest httpRequest) {

        authority.enforce(httpRequest, new Resource.Project(tenant, projectId), Action.READ);
        try {
            return toStatus(executionId, runnerJobs.status(tenant, projectId, executionId));
        } catch (ToolException e) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "Unknown executionId: " + executionId, e);
        }
    }

    @PostMapping("/brain/{tenant}/python/executions/{executionId}/cancel")
    public ResponseEntity<Void> cancel(
            @PathVariable("tenant") String tenant,
            @PathVariable("executionId") String executionId,
            @RequestParam("projectId") String projectId,
            HttpServletRequest httpRequest) {

        authority.enforce(httpRequest, new Resource.Project(tenant, projectId), Action.EXECUTE);
        try {
            boolean ok = Boolean.TRUE.equals(
                    runnerJobs.kill(tenant, projectId, executionId).get("killed"));
            return ok
                    ? ResponseEntity.noContent().build()
                    : ResponseEntity.status(HttpStatus.NOT_FOUND).build();
        } catch (ToolException e) {
            return ResponseEntity.status(HttpStatus.NOT_FOUND).build();
        }
    }

    /**
     * Writes the script into the project's {@code _python} RootDir on the runner and starts it.
     * The first run creates the RootDir (and with it the venv). A PEP 723 {@code dependencies}
     * block is installed first; pip leaves what is present alone.
     */
    private String start(ToolInvocationContext ctx, String code, List<String> args, @Nullable String flags) {
        String dirName = pythonRootDir(ctx);
        String fileName = "_inline_" + java.util.UUID.randomUUID() + ".py";
        runner.call(
                ctx,
                "file.write",
                Map.of("dirName", dirName, "path", fileName, "contentInBody", true),
                code.getBytes(StandardCharsets.UTF_8),
                null);

        StringBuilder cmd = new StringBuilder();
        List<String> deps = PythonInlineMetadata.parseDependencies(code);
        if (!deps.isEmpty()) {
            cmd.append(PYTHON).append(" -m pip install --quiet");
            for (String dep : deps) {
                cmd.append(' ').append(PythonShellEscape.quote(dep));
            }
            cmd.append(" && ");
        }
        cmd.append(PYTHON);
        if (flags != null && !flags.isBlank()) {
            cmd.append(' ').append(flags);
        }
        cmd.append(' ').append(PythonShellEscape.quote(fileName));
        for (String arg : args) {
            cmd.append(' ').append(PythonShellEscape.quote(arg));
        }
        // The script file is only for this run: remove it afterwards, keep the script's exit code.
        cmd.append("; rc=$?; rm -f ").append(PythonShellEscape.quote(fileName)).append("; exit $rc");
        Map<String, Object> started =
                runner.call(ctx, "exec.start", Map.of("command", cmd.toString(), "dirName", dirName, "waitMs", 0));
        if (!(started.get("id") instanceof String id)) {
            throw new ToolException("The runner did not name the job it started");
        }
        return id;
    }

    /** The canonical {@code _python} RootDir of the project on its runner, created when absent. */
    private String pythonRootDir(ToolInvocationContext ctx) {
        Map<String, Object> listed = runner.call(ctx, "root.list", Map.of());
        if (listed.get("rootDirs") instanceof Iterable<?> dirs) {
            for (Object entry : dirs) {
                if (entry instanceof Map<?, ?> dir
                        && "python".equals(dir.get("type"))
                        && PYTHON_LABEL.equals(dir.get("label"))
                        && dir.get("dirName") instanceof String name) {
                    return name;
                }
            }
        }
        Map<String, Object> created = runner.call(
                ctx, "root.create", Map.of("type", "python", "label", PYTHON_LABEL, "creatorProcessId", "_cortex"));
        if (created.get("dirName") instanceof String name) {
            return name;
        }
        throw new ToolException("The runner created a RootDir but did not name it");
    }

    // ─── Helpers ────────────────────────────────────────────────────

    /**
     * Map the {@code ExecJobs#renderJob} output to the
     * Cortex-frontend's {@link PythonExecutionStatus} shape. The
     * underlying {@code ExecJob.Status} enum names are mapped to the
     * lowercase {@code RunState} the Cortex runner UI uses.
     */
    private PythonExecutionStatus toStatus(String executionId, Map<String, Object> snap) {
        String rawStatus = String.valueOf(snap.get("status"));
        Integer exitCode = (Integer) snap.get("exitCode");
        String state = mapState(rawStatus, exitCode);
        @Nullable String errorMessage = null;
        if ("failed".equals(state)) {
            if (exitCode != null && exitCode != 0) {
                errorMessage = "Process exited with code " + exitCode;
            } else if ("ORPHANED".equals(rawStatus)) {
                errorMessage = "Worker thread orphaned the job";
            }
        }
        Object durRaw = snap.get("durationMs");
        Long durationMs = durRaw instanceof Number n ? n.longValue() : null;
        return PythonExecutionStatus.builder()
                .executionId(executionId)
                .state(state)
                .exitCode(exitCode)
                .durationMs(durationMs)
                .stdout(String.valueOf(snap.getOrDefault("stdout", "")))
                .stderr(String.valueOf(snap.getOrDefault("stderr", "")))
                .truncated(Boolean.TRUE.equals(snap.get("truncated")))
                .errorMessage(errorMessage)
                .build();
    }

    private String mapState(String rawStatus, @Nullable Integer exitCode) {
        return switch (rawStatus) {
            case "RUNNING" -> "running";
            case "COMPLETED" -> (exitCode != null && exitCode == 0) ? "finished" : "failed";
            case "FAILED", "ORPHANED" -> "failed";
            case "KILLED" -> "cancelled";
            default -> "running";
        };
    }

    private DocumentDocument loadOwned(String tenant, String id) {
        DocumentDocument doc =
                documentService.findById(id).orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND));
        if (!tenant.equals(doc.getTenantId())) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND);
        }
        return doc;
    }
}
