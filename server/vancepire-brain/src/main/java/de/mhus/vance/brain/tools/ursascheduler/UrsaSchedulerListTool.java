package de.mhus.vance.brain.tools.ursascheduler;

import de.mhus.vance.shared.ursascheduler.ResolvedUrsaScheduler;
import de.mhus.vance.shared.ursascheduler.UrsaSchedulerLoader;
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
public class UrsaSchedulerListTool implements Tool {

    private static final Map<String, Object> SCHEMA =
            Map.of("type", "object", "properties", new LinkedHashMap<>(), "required", List.of());

    private final de.mhus.vance.brain.ursa.UrsaQuotaService quotaService;
    private final UrsaSchedulerLoader loader;
    private final UrsaSchedulerToolSupport support;

    @Override
    public String name() {
        return "scheduler_list";
    }

    @Override
    public String description() {
        return "List all schedulers visible to the current project — "
                + "from both the project itself and the tenant-wide "
                + "_vance/scheduler/ folder. Returns name, description, "
                + "cron, recipe, enabled flag, last run, next run.";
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
        return Set.of(ToolLabels.OPERATOR, "read-only", "scheduler");
    }

    @Override
    public Map<String, Object> invoke(Map<String, Object> params, ToolInvocationContext ctx) {
        if (ctx.projectId() == null) {
            throw new ToolException("scheduler_list requires a project scope");
        }
        List<ResolvedUrsaScheduler> entries = loader.listAll(ctx.tenantId(), ctx.projectId());
        List<Map<String, Object>> out = new ArrayList<>(entries.size());
        java.util.Set<String> overQuota = quotaService.overQuota(
                ctx.tenantId(),
                ctx.projectId(),
                de.mhus.vance.brain.ursa.UrsaQuotaService.Kind.SCHEDULER,
                () -> de.mhus.vance.brain.ursascheduler.UrsaSchedulerService.quotaCandidates(entries));
        for (ResolvedUrsaScheduler r : entries) {
            // Hidden entries are invisible to LLM list — protected
            // entries stay listed so the agent can reason about them
            // ("there is already a nightly-cleanup running, no need to
            // spawn one"). See specification/public/scheduler.md §10b.
            if (r.isLlmHidden()) continue;
            Map<String, Object> shape =
                    new java.util.LinkedHashMap<>(support.shape(ctx.tenantId(), ctx.projectId(), r));
            if (r.source() == de.mhus.vance.api.ursascheduler.SchedulerSource.PROJECT && overQuota.contains(r.name())) {
                shape.put("overQuota", true);
            }
            out.add(shape);
        }
        Map<String, Object> resp = new LinkedHashMap<>();
        resp.put("schedulers", out);
        return resp;
    }
}
