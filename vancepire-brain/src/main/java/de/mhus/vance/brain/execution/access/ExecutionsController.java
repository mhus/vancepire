package de.mhus.vance.brain.execution.access;

import de.mhus.vance.api.execution.ExecutionInsightsDto;
import de.mhus.vance.api.execution.ExecutionTailDto;
import de.mhus.vance.brain.execution.ExecutionRegistryEntry;
import de.mhus.vance.brain.execution.ExecutionRegistryService;
import de.mhus.vance.brain.execution.ExecutionRouter;
import de.mhus.vance.brain.execution.ExecutionScopeFilter;
import de.mhus.vance.brain.permission.RequestAuthority;
import de.mhus.vance.shared.permission.Action;
import de.mhus.vance.shared.permission.Resource;
import de.mhus.vance.toolpack.ToolException;
import jakarta.servlet.http.HttpServletRequest;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import lombok.extern.slf4j.Slf4j;
import org.jspecify.annotations.Nullable;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

/** The executions of a project: list, state and output tail. */
@RestController
@RequestMapping("/brain/{tenant}/projects/{project}/executions")
@Slf4j
public class ExecutionsController {

    private final ExecutionRegistryService registry;
    private final ExecutionRouter router;
    private final RequestAuthority authority;

    public ExecutionsController(
            ExecutionRegistryService registry, ExecutionRouter router, RequestAuthority authority) {
        this.registry = registry;
        this.router = router;
        this.authority = authority;
    }

    @GetMapping("/list")
    public List<ExecutionInsightsDto> list(
            @PathVariable("tenant") String tenant,
            @PathVariable("project") String project,
            @RequestParam(value = "onlyRunning", required = false, defaultValue = "false") boolean onlyRunning,
            @RequestParam(value = "ownerLabel", required = false) @Nullable String ownerLabel,
            HttpServletRequest httpRequest) {
        authority.enforce(httpRequest, new Resource.Project(tenant, project), Action.READ);
        return listDirect(tenant, project, onlyRunning, ownerLabel);
    }

    @GetMapping("/{id}/stat")
    public ExecutionInsightsDto stat(
            @PathVariable("tenant") String tenant,
            @PathVariable("project") String project,
            @PathVariable("id") String id,
            HttpServletRequest httpRequest) {
        authority.enforce(httpRequest, new Resource.Project(tenant, project), Action.READ);
        return statDirect(tenant, project, id);
    }

    @GetMapping("/{id}/tail")
    public ExecutionTailDto tail(
            @PathVariable("tenant") String tenant,
            @PathVariable("project") String project,
            @PathVariable("id") String id,
            @RequestParam(value = "n", required = false, defaultValue = "100") int n,
            @RequestParam(value = "stream", required = false, defaultValue = "stdout") String stream,
            HttpServletRequest httpRequest) {
        authority.enforce(httpRequest, new Resource.Project(tenant, project), Action.READ);
        if (n <= 0) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "'n' must be > 0");
        }
        return tailDirect(tenant, project, id, n, stream);
    }

    // ------------------------------------------------------------------
    // Registry and router calls
    // ------------------------------------------------------------------

    private List<ExecutionInsightsDto> listDirect(
            String tenant, String project, boolean onlyRunning, @Nullable String ownerLabel) {
        ExecutionScopeFilter filter = new ExecutionScopeFilter(
                tenant,
                project,
                null,
                null,
                ownerLabel == null || ownerLabel.isBlank() ? null : ownerLabel,
                onlyRunning);
        List<ExecutionRegistryEntry> entries = registry.list(filter);
        List<ExecutionInsightsDto> out = new ArrayList<>(entries.size());
        for (ExecutionRegistryEntry e : entries) out.add(ExecutionInsightsMapper.toDto(e));
        return out;
    }

    private ExecutionInsightsDto statDirect(String tenant, String project, String id) {
        Optional<ExecutionRegistryEntry> hit = registry.find(id);
        if (hit.isEmpty()
                || (hit.get().tenantId() != null && !hit.get().tenantId().equals(tenant))
                || (hit.get().projectId() != null && !hit.get().projectId().equals(project))) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "Unknown execution: '" + id + "'");
        }
        return ExecutionInsightsMapper.toDto(hit.get());
    }

    private ExecutionTailDto tailDirect(String tenant, String project, String id, int n, String stream) {
        Map<String, Object> result;
        try {
            result = router.tail(id, tenant, project, n, stream);
        } catch (ToolException e) {
            String msg = e.getMessage() == null ? "" : e.getMessage();
            HttpStatus status = msg.startsWith("Unknown execution") || msg.contains("not connected")
                    ? HttpStatus.NOT_FOUND
                    : HttpStatus.INTERNAL_SERVER_ERROR;
            throw new ResponseStatusException(status, msg, e);
        }
        @SuppressWarnings("unchecked")
        List<String> lines = result.get("lines") instanceof List<?> raw
                ? raw.stream().map(String::valueOf).toList()
                : List.of();
        String resolvedStream = result.get("stream") instanceof String s ? s : stream;
        return ExecutionTailDto.builder().id(id).stream(resolvedStream)
                .requested(n)
                .lines(new ArrayList<>(lines))
                .build();
    }
}
