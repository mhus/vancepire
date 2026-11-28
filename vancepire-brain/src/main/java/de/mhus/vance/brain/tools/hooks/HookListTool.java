package de.mhus.vance.brain.tools.hooks;

import de.mhus.vance.brain.ursahooks.UrsaHookDef;
import de.mhus.vance.brain.ursahooks.UrsaHookService;
import de.mhus.vance.toolpack.Tool;
import de.mhus.vance.toolpack.ToolException;
import de.mhus.vance.toolpack.ToolInvocationContext;
import de.mhus.vance.toolpack.ToolLabels;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

@Component
@RequiredArgsConstructor
public class HookListTool implements Tool {

    private static final Map<String, Object> SCHEMA =
            Map.of("type", "object", "properties", new LinkedHashMap<>(), "required", List.of());

    private final de.mhus.vance.brain.ursa.UrsaQuotaService quotaService;
    private final UrsaHookService ursaHookService;
    private final HookToolSupport support;

    @Override
    public String name() {
        return "hook_list";
    }

    @Override
    public String description() {
        return "List all hooks visible to the current project — from "
                + "both the project itself and the tenant-wide _vance/hooks/ "
                + "folder. Returns one entry per (event, name) with type, "
                + "enabled flag, source, and last-run summary.";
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
        return Set.of(ToolLabels.OPERATOR, "read-only", "hook");
    }

    @Override
    public Map<String, Object> invoke(Map<String, Object> params, ToolInvocationContext ctx) {
        if (ctx.projectId() == null) {
            throw new ToolException("hook_list requires a project scope");
        }
        List<UrsaHookDef> defs = ursaHookService.listAll(ctx.tenantId(), ctx.projectId());
        List<Map<String, Object>> shaped = new ArrayList<>(defs.size());
        java.util.Set<String> overQuota = quotaService.overQuota(
                ctx.tenantId(),
                ctx.projectId(),
                de.mhus.vance.brain.ursa.UrsaQuotaService.Kind.HOOK,
                () -> de.mhus.vance.brain.ursahooks.UrsaHookDispatcher.quotaCandidates(defs));
        for (UrsaHookDef def : defs) {
            Map<String, Object> shape = new LinkedHashMap<>(support.shape(ctx.tenantId(), ctx.projectId(), def));
            if (def.source() == de.mhus.vance.api.ursahooks.UrsaHookSource.PROJECT
                    && overQuota.contains(def.sourceKey())) {
                shape.put("overQuota", true);
            }
            shaped.add(shape);
        }
        Map<String, Object> resp = new LinkedHashMap<>();
        resp.put("hooks", shaped);
        return resp;
    }
}
