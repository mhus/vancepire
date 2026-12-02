package de.mhus.vance.brain.tools.hooks;

import de.mhus.vance.api.ursahooks.UrsaHookEventName;
import de.mhus.vance.brain.ursahooks.UrsaHookDef;
import de.mhus.vance.brain.ursahooks.UrsaHookParseException;
import de.mhus.vance.brain.ursahooks.UrsaHookService;
import de.mhus.vance.toolpack.Tool;
import de.mhus.vance.toolpack.ToolException;
import de.mhus.vance.toolpack.ToolInvocationContext;
import de.mhus.vance.toolpack.ToolLabels;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

/**
 * Upsert a hook — create if absent, replace YAML body if present.
 * Replaces the earlier {@code hook_create}/{@code hook_update} pair;
 * see {@link de.mhus.vance.brain.tools.ursascheduler.UrsaSchedulerSetTool}
 * for the rationale (document-layer auto-archives every overwrite, so
 * the strict create-fails-on-existing check was friction without
 * safety value).
 *
 * <p>Response carries a {@code created} flag so the LLM can tell which
 * path ran.
 */
@Component
@RequiredArgsConstructor
@de.mhus.vance.toolpack.SpawnTool
public class HookSetTool implements Tool {

    private static final Map<String, Object> SCHEMA;

    static {
        Map<String, Object> props = new LinkedHashMap<>();
        props.put(
                "event",
                Map.of(
                        "type", "string",
                        "description", "Wire-form event name, e.g. 'process.completed'."));
        props.put(
                "name",
                Map.of(
                        "type", "string",
                        "description", "Hook name — lowercase, alphanumeric + '_-', max 64 chars."));
        props.put(
                "yaml",
                Map.of(
                        "type",
                        "string",
                        "description",
                        "Full YAML body. Required: 'type' (js|llm). " + "JS: 'script'. LLM: 'prompt' + 'model'."));
        SCHEMA = Map.of("type", "object", "properties", props, "required", List.of("event", "name", "yaml"));
    }

    private final UrsaHookService ursaHookService;
    private final HookToolSupport support;

    @Override
    public String name() {
        return "hook_set";
    }

    @Override
    public String description() {
        return "Create or replace a hook in the current project. Idempotent: "
                + "if a hook with the same (event, name) already exists its "
                + "YAML is overwritten (the previous version is auto-archived). "
                + "Response includes 'created: true|false' so the caller can "
                + "tell which path ran.";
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
        return Set.of(ToolLabels.OPERATOR, "write", "hook");
    }

    @Override
    public Map<String, Object> invoke(Map<String, Object> params, ToolInvocationContext ctx) {
        if (ctx.projectId() == null) {
            throw new ToolException("hook_set requires a project scope");
        }
        UrsaHookEventName event = HookToolSupport.parseEvent(support.stringOrThrow(params, "event"));
        String name = HookToolSupport.normalizeName(support.stringOrThrow(params, "name"));
        String yaml = support.stringOrThrow(params, "yaml");

        boolean existed = ursaHookService
                .findOne(ctx.tenantId(), ctx.projectId(), event, name)
                .isPresent();
        UrsaHookDef saved;
        try {
            ursaHookService.requireQuotaRoom(ctx.tenantId(), ctx.projectId(), event, name, yaml);
            saved = ursaHookService.save(
                    ctx.tenantId(),
                    ctx.projectId(),
                    event,
                    name,
                    yaml,
                    ctx.userId(),
                    support.adminSystemActor(ctx.tenantId(), ctx.projectId(), ctx.userId()));
        } catch (UrsaHookParseException ex) {
            throw new ToolException("hook YAML rejected: " + ex.getMessage(), ex);
        } catch (de.mhus.vance.brain.ursa.UrsaQuotaExceededException ex) {
            throw new ToolException(ex.getMessage(), ex);
        }
        Map<String, Object> resp = new LinkedHashMap<>(support.shape(ctx.tenantId(), ctx.projectId(), saved));
        resp.put("created", !existed);
        return resp;
    }
}
