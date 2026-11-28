package de.mhus.vance.brain.tools.ursaevent;

import de.mhus.vance.shared.ursaevents.ResolvedUrsaEvent;
import de.mhus.vance.shared.ursaevents.UrsaEventLoader;
import de.mhus.vance.toolpack.Tool;
import de.mhus.vance.toolpack.ToolException;
import de.mhus.vance.toolpack.ToolInvocationContext;
import de.mhus.vance.toolpack.ToolLabels;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Set;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

/**
 * Lists all events visible to the current project — both project-local
 * entries and cascade-resolved ones from {@code _tenant}.
 */
@Component
@RequiredArgsConstructor
public class UrsaEventListTool implements Tool {

    private static final Map<String, Object> SCHEMA = Map.of(
            "type", "object",
            "properties", Map.of(),
            "required", List.of());

    private final de.mhus.vance.brain.ursa.UrsaQuotaService quotaService;
    private final UrsaEventLoader loader;
    private final UrsaEventToolSupport support;

    @Override
    public String name() {
        return "event_list";
    }

    @Override
    public String description() {
        return "List all events visible to the current project (project-local "
                + "plus cascade-resolved from _tenant), sorted by name.";
    }

    @Override
    public boolean primary() {
        return false;
    }

    @Override
    public Map<String, Object> paramsSchema() {
        return SCHEMA;
    }

    @Override
    public Set<String> labels() {
        return Set.of(ToolLabels.OPERATOR, "read-only", "events");
    }

    @Override
    public Map<String, Object> invoke(Map<String, Object> params, ToolInvocationContext ctx) {
        if (ctx.projectId() == null) {
            throw new ToolException("event_list requires a project scope");
        }
        List<ResolvedUrsaEvent> entries = loader.listAll(ctx.tenantId(), ctx.projectId());
        List<Map<String, Object>> shaped = new ArrayList<>(entries.size());
        java.util.Set<String> overQuota = quotaService.overQuota(
                ctx.tenantId(),
                ctx.projectId(),
                de.mhus.vance.brain.ursa.UrsaQuotaService.Kind.EVENT,
                () -> de.mhus.vance.brain.ursaeventtrigger.UrsaEventService.quotaCandidates(entries));
        for (ResolvedUrsaEvent r : entries) {
            Map<String, Object> shape = new java.util.LinkedHashMap<>(support.shape(r));
            if (r.source() == de.mhus.vance.api.ursaevents.EventSource.PROJECT && overQuota.contains(r.name())) {
                shape.put("overQuota", true);
            }
            shaped.add(shape);
        }
        shaped.sort(Comparator.comparing(m -> String.valueOf(m.get("name"))));
        return Map.of("events", shaped, "count", shaped.size());
    }
}
