package de.mhus.vance.brain.trillian.tools;

import de.mhus.vance.brain.trillian.TrillianControlReports;
import de.mhus.vance.brain.trillian.TrillianUserEngine;
import de.mhus.vance.toolpack.Tool;
import de.mhus.vance.toolpack.ToolException;
import de.mhus.vance.toolpack.ToolInvocationContext;
import de.mhus.vance.toolpack.ToolLabels;
import java.util.List;
import java.util.Map;
import java.util.Set;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

/** {@code control_report}: the Trillian working side tells Control something nobody asked for. */
@Component
@RequiredArgsConstructor
public class ControlReportTool implements Tool {

    public static final String NAME = "control_report";

    private static final Map<String, Object> SCHEMA = Map.of(
            "type", "object",
            "properties",
                    Map.of(
                            "report",
                            Map.of(
                                    "type", "string",
                                    "description", "What the human should learn: what, where, what you suggest.")),
            "required", List.of("report"));

    private final TrillianControlReports reports;

    @Override
    public String name() {
        return NAME;
    }

    @Override
    public String description() {
        return "Tell Control something nobody asked for, so it reaches the human: the result of work you started "
                + "on your own (a schedule, a goal, a self-check), or a problem you cannot solve yourself. Not "
                + "for 'nothing new' and not for steps you are still working on. A task you were given is "
                + "answered with task_complete or task_failed instead.";
    }

    @Override
    public boolean primary() {
        return true;
    }

    @Override
    public Map<String, Object> paramsSchema() {
        return SCHEMA;
    }

    @Override
    public Set<String> labels() {
        return Set.of(ToolLabels.INTERNAL, "executive");
    }

    @Override
    public Set<String> requiresEngineRoles() {
        return Set.of(TrillianUserEngine.ROLE_TRILLIAN_USER);
    }

    @Override
    public Map<String, Object> invoke(Map<String, Object> params, ToolInvocationContext ctx) {
        if (ctx.processId() == null) {
            throw new ToolException("control_report requires a process scope");
        }
        if (params == null || !(params.get("report") instanceof String report) || report.isBlank()) {
            throw new ToolException("'report' is required and must be non-empty");
        }
        String refused = reports.report(ctx.processId(), report);
        return refused == null ? Map.of("status", "reported") : Map.of("status", "not_sent", "reason", refused);
    }
}
