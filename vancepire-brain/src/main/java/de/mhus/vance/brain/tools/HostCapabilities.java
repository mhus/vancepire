package de.mhus.vance.brain.tools;

import de.mhus.vance.brain.tools.exec.ExecProperties;
import de.mhus.vance.toolpack.Tool;
import de.mhus.vance.toolpack.ToolCapabilities;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

/**
 * The host capabilities this server offers to tools ({@link Tool#requiresCapabilities()}), from
 * {@link HostCapabilityContributor}s that check what the image actually carries —
 * {@code AUDIO_TOOLS} only where ffmpeg runs.
 */
@Component
@Slf4j
public class HostCapabilities {

    private final Set<String> available;

    public HostCapabilities(ExecProperties exec, List<HostCapabilityContributor> contributors) {
        Set<String> all = new HashSet<>();
        if (!exec.getIsolation().isStrict()) {
            all.add(ToolCapabilities.LOCAL_EXEC);
        }
        for (HostCapabilityContributor contributor : contributors) {
            all.addAll(contributor.capabilities());
        }
        this.available = Set.copyOf(all);
        log.info("Server capabilities: {}", available.isEmpty() ? "none" : available);
    }

    public Set<String> available() {
        return available;
    }

    /** {@code true} when every capability {@code tool} requires is available here. */
    public boolean supports(Tool tool) {
        return available.containsAll(tool.requiresCapabilities());
    }
}
