package de.mhus.vance.brain.tools.runner;

import de.mhus.vance.shared.runner.RunnerBindingService;
import java.util.Set;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;

/**
 * What the server side of a project offers an agent to work with: whether the project has a runner,
 * which prompts read to tell the model where {@code file_*} and {@code exec_*} can land, and the
 * RootDir types a runner can create.
 */
@Service
@RequiredArgsConstructor
public class RunnerSurface {

    /** RootDir types a runner provides. */
    public static final Set<String> ROOT_DIR_TYPES = Set.of("temp", "ephemeral", "git", "python", "node");

    private final RunnerBindingService bindings;

    /** Whether a runner serves the project: its own, its tenant's or the configured fallback. */
    public boolean available(String tenantId, String projectId) {
        return bindings.resolve(tenantId, projectId).isPresent();
    }
}
