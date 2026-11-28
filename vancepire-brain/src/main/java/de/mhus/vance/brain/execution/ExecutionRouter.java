package de.mhus.vance.brain.execution;

import de.mhus.vance.brain.tools.client.ClientToolChannel;
import de.mhus.vance.brain.tools.client.ClientToolRegistry;
import de.mhus.vance.brain.tools.runner.RunnerJobs;
import de.mhus.vance.toolpack.ToolException;
import java.io.IOException;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

/**
 * Routes {@code stat / tail / kill} for an executionId to the side that
 * owns it: runner jobs go through {@link RunnerJobs}, foot-side
 * jobs go through {@link ClientToolRegistry} + {@link ClientToolChannel}
 * as a {@code client-tool-invoke} on the matching foot connection.
 *
 * <p>Tenant boundary: the registry entry's tenant must equal the
 * caller's tenant. Cross-tenant probing is rejected with a
 * {@link ToolException}.
 */
@Service
@RequiredArgsConstructor
@Slf4j
public class ExecutionRouter {

    private static final int FOOT_INVOCATION_TIMEOUT_SECONDS = 30;

    private final ExecutionRegistryService registry;
    private final ClientToolRegistry clientToolRegistry;
    private final ClientToolChannel clientToolChannel;
    private final RunnerJobs runnerJobs;

    public Map<String, Object> stat(
            String executionId, String tenantId, @org.jspecify.annotations.Nullable String projectId) {
        ExecutionRegistryEntry entry = require(executionId, tenantId, projectId);
        return switch (entry.owner()) {
            case ExecutionOwner.Foot foot ->
                invokeOnFoot(foot.clientId(), "client_exec_stat", Map.of("id", executionId));
            case ExecutionOwner.Runner _ -> runnerJobs.status(tenantId, entry.projectId(), executionId);
        };
    }

    public Map<String, Object> tail(
            String executionId,
            String tenantId,
            @org.jspecify.annotations.Nullable String projectId,
            int n,
            String streamName) {
        ExecutionRegistryEntry entry = require(executionId, tenantId, projectId);
        return switch (entry.owner()) {
            case ExecutionOwner.Foot foot ->
                invokeOnFoot(
                        foot.clientId(),
                        "client_exec_tail",
                        Map.of(
                                "id",
                                executionId,
                                "n",
                                n,
                                "stream",
                                "stderr".equalsIgnoreCase(streamName) ? "stderr" : "stdout"));
            case ExecutionOwner.Runner _ -> runnerJobs.tail(tenantId, entry.projectId(), executionId, n, streamName);
        };
    }

    public Map<String, Object> kill(
            String executionId, String tenantId, @org.jspecify.annotations.Nullable String projectId) {
        ExecutionRegistryEntry entry = require(executionId, tenantId, projectId);
        return switch (entry.owner()) {
            case ExecutionOwner.Foot foot ->
                invokeOnFoot(foot.clientId(), "client_exec_kill", Map.of("id", executionId));
            case ExecutionOwner.Runner _ -> runnerJobs.kill(tenantId, entry.projectId(), executionId);
        };
    }

    private ExecutionRegistryEntry require(
            String executionId, String tenantId, @org.jspecify.annotations.Nullable String projectId) {
        if (executionId == null || executionId.isBlank()) {
            throw new ToolException("'id' is required");
        }
        ExecutionRegistryEntry entry = registry.find(executionId)
                .orElseThrow(() -> new ToolException("Unknown execution: '" + executionId + "'"));
        if (entry.tenantId() != null && !entry.tenantId().equals(tenantId)) {
            throw new ToolException("Execution '" + executionId + "' belongs to a different tenant");
        }
        // Cross-project scoping: a caller authorized for one project must not
        // stat/tail/kill an execution owned by another project of the same
        // tenant. Enforced here (not just per-controller) so every entry point
        // — the exec_* LLM tools and both controllers — shares the guard.
        if (projectId != null && entry.projectId() != null && !entry.projectId().equals(projectId)) {
            throw new ToolException("Execution '" + executionId + "' belongs to a different project");
        }
        return entry;
    }

    private Map<String, Object> invokeOnFoot(String clientId, String toolName, Map<String, Object> params) {
        ClientToolRegistry.Entry entry = clientToolRegistry
                .entryByEditor(clientId)
                .orElseThrow(() -> new ToolException(
                        "Foot client '" + clientId + "' is not connected — " + "cannot route '" + toolName + "'"));
        ClientToolRegistry.Pending pending = clientToolRegistry.beginInvocation(resolveSessionId(entry), toolName);
        try {
            clientToolChannel.sendInvoke(entry.wsSession(), pending.correlationId(), toolName, params);
            return pending.future().get(FOOT_INVOCATION_TIMEOUT_SECONDS, TimeUnit.SECONDS);
        } catch (TimeoutException e) {
            clientToolRegistry.cancel(
                    pending.correlationId(), toolName + " timed out after " + FOOT_INVOCATION_TIMEOUT_SECONDS + "s");
            throw new ToolException(toolName + " timed out", e);
        } catch (InterruptedException e) {
            clientToolRegistry.cancel(pending.correlationId(), "interrupted");
            Thread.currentThread().interrupt();
            throw new ToolException("Interrupted waiting for " + toolName, e);
        } catch (ExecutionException e) {
            Throwable cause = e.getCause() == null ? e : e.getCause();
            throw new ToolException(toolName + " failed: " + cause.getMessage(), cause);
        } catch (IOException | RuntimeException e) {
            clientToolRegistry.cancel(pending.correlationId(), e.getMessage());
            throw new ToolException(toolName + " dispatch failed: " + e.getMessage(), e);
        }
    }

    /**
     * The {@link ClientToolRegistry} pending map keys correlations by
     * sessionId; we don't have a sessionId here in the router context,
     * so use the editorId as a stable label. Cleanup logic in the
     * registry only uses sessionId to fail pendings on session unbind,
     * which is exactly the semantic we want.
     */
    private static String resolveSessionId(ClientToolRegistry.Entry entry) {
        return entry.editorId();
    }

    /** Visible to tests. */
    Optional<ExecutionRegistryEntry> peek(String executionId) {
        return registry.find(executionId);
    }
}
