package de.mhus.vance.brain.tools.builtins;

import de.mhus.vance.brain.tools.ToolDispatcher;
import de.mhus.vance.toolpack.Tool;
import de.mhus.vance.toolpack.ToolBus;
import de.mhus.vance.toolpack.ToolException;
import de.mhus.vance.toolpack.ToolInvocationContext;
import de.mhus.vance.toolpack.ToolLabels;
import java.util.List;
import java.util.Map;
import org.jspecify.annotations.Nullable;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Component;

/**
 * Invokes any tool the caller's engine is allowed to use, by name. Lets
 * the LLM reach a secondary tool in one hop after it has been discovered
 * with {@code tool_list} / {@code tool_description}, without needing a
 * dedicated tool binding on the LLM side for every tool.
 *
 * <p>Calling a primary tool through here is allowed but pointless — the
 * primary is already directly callable.
 *
 * <p><b>Authorization.</b> The invocation is routed through the engine's
 * bound {@link ToolBus} ({@code ContextToolsApi}), so the target name is
 * subjected to the <i>same</i> allow-set / engine-role / profile gate as
 * a direct LLM tool call — {@code invoke_tool} can never reach a tool the
 * engine itself is not allowed to invoke. Routing straight through the raw
 * {@code ToolDispatcher} (as an earlier version did) bypassed that gate
 * and let a role-gated tool such as {@code cross_process_create} be called
 * from an engine without the role. When no bus is bound (the 2-arg entry
 * point, e.g. a raw dispatcher call with no engine surface) there is no
 * gate to enforce, so the call is refused fail-closed.
 */
@Component
public class InvokeToolTool implements Tool {

    private final @Nullable ObjectProvider<ToolDispatcher> dispatcher;

    public InvokeToolTool(@Nullable ObjectProvider<ToolDispatcher> dispatcher) {
        this.dispatcher = dispatcher;
    }

    @SuppressWarnings("unchecked")
    private static final Map<String, Object> SCHEMA = Map.of(
            "type", "object",
            "properties",
                    Map.of(
                            "name",
                                    Map.of(
                                            "type", "string",
                                            "description", "Name of the tool to invoke."),
                            "params",
                                    Map.of(
                                            "type",
                                            "object",
                                            "description",
                                            "All arguments of the target tool, as one object, matching its "
                                                    + "paramsSchema — e.g. {\"path\": \"a.md\"}. Never put "
                                                    + "them next to 'name'; omit only for a tool without parameters.")),
            "required", List.of("name"));

    @Override
    public String name() {
        return "invoke_tool";
    }

    @Override
    public java.util.Set<String> labels() {

        return java.util.Set.of(ToolLabels.WORKER);
    }

    @Override
    public String description() {
        return "Invokes a tool by name for one call, without activating it: "
                + "invoke_tool({name: \"<tool>\", params: {<the tool's own arguments>}}). "
                + "Prefer activating the tool with tool_description and calling it "
                + "directly by its own name; use invoke_tool only when that is not possible.";
    }

    @Override
    public boolean primary() {
        return true;
    }

    @Override
    public Map<String, Object> paramsSchema() {
        return SCHEMA;
    }

    /**
     * 2-arg entry point has no {@link ToolBus} and therefore no allow-set
     * gate to enforce — refuse fail-closed rather than fall through to the
     * raw dispatcher. In normal operation {@code invoke_tool} is always
     * dispatched with a bus (see {@link ToolDispatcher#invoke} 4-arg
     * variant), so this path only triggers on a raw, surface-less call.
     */
    @Override
    public Map<String, Object> invoke(Map<String, Object> params, ToolInvocationContext ctx) {
        throw new ToolException("invoke_tool requires an engine tool surface and cannot be " + "called without one");
    }

    @Override
    public Map<String, Object> invoke(Map<String, Object> params, ToolInvocationContext ctx, ToolBus bus) {
        String name = params == null ? null : (String) params.get("name");
        if (name == null || name.isBlank()) {
            throw new ToolException("'name' is required: the name of the tool to invoke");
        }
        if (name.equals(name())) {
            throw new ToolException("invoke_tool cannot invoke itself");
        }
        List<String> stray = params.keySet().stream()
                .filter(k -> !k.equals("name") && !k.equals("params"))
                .sorted()
                .toList();
        if (!stray.isEmpty()) {
            throw new ToolException("invoke_tool takes only 'name' and 'params', but also got " + stray
                    + ". The arguments of '" + name + "' belong inside 'params': {\"name\": \"" + name
                    + "\", \"params\": {"
                    + String.join(
                            ", ", stray.stream().map(k -> "\"" + k + "\": ...").toList())
                    + "}}. Nothing was invoked.");
        }
        Object rawParams = params.get("params");
        Map<String, Object> inner;
        if (rawParams == null) {
            inner = Map.of();
        } else if (rawParams instanceof Map<?, ?> m) {
            @SuppressWarnings("unchecked")
            Map<String, Object> cast = (Map<String, Object>) m;
            inner = cast;
        } else {
            throw new ToolException("'params' must be an object holding the arguments of '" + name + "', but was "
                    + rawParams.getClass().getSimpleName() + ". Nothing was invoked.");
        }
        checkTarget(name, inner, rawParams == null, ctx, bus);
        // Route through the engine's bound surface so the target name is gated exactly like a direct LLM call
        // (allow-set / engine-role / profile). A tool outside the engine's allow-set is rejected by the bus with a
        // "not available to this engine" ToolException.
        return bus.invoke(name, inner);
    }

    /**
     * Says precisely what is wrong before anything runs: a name that does not exist, or required arguments that are
     * absent. A tool the engine may not use is left to the bus, whose refusal must not reveal whether it exists.
     */
    private void checkTarget(
            String name, Map<String, Object> given, boolean paramsOmitted, ToolInvocationContext ctx, ToolBus bus) {
        java.util.Set<String> invocable = bus.invocableToolNames();
        if (!invocable.isEmpty() && !invocable.contains(name)) {
            return;
        }
        ToolDispatcher resolver = dispatcher == null ? null : dispatcher.getIfAvailable();
        if (resolver == null) {
            return;
        }
        java.util.Optional<ToolDispatcher.Resolved> resolved = resolver.resolve(name, ctx);
        if (resolved.isEmpty()) {
            throw new ToolException("Unknown tool '" + name + "': no tool of that name exists. "
                    + "List the available tools with tool_list. Nothing was invoked.");
        }
        List<String> required = requiredOf(resolved.get().tool().paramsSchema());
        List<String> missing =
                required.stream().filter(r -> !given.containsKey(r)).toList();
        if (missing.isEmpty()) {
            return;
        }
        String shape = "{\"name\": \"" + name + "\", \"params\": {"
                + String.join(
                        ", ", required.stream().map(k -> "\"" + k + "\": ...").toList()) + "}}";
        if (paramsOmitted) {
            throw new ToolException("'" + name + "' needs arguments " + required + ", but invoke_tool got no 'params'. "
                    + "Call it as " + shape + ". Nothing was invoked.");
        }
        throw new ToolException("'params' for '" + name + "' lacks the required " + missing + " (it has "
                + new java.util.TreeSet<>(given.keySet()) + "). Nothing was invoked.");
    }

    private static List<String> requiredOf(@Nullable Map<String, Object> schema) {
        if (schema == null || !(schema.get("required") instanceof List<?> list)) {
            return List.of();
        }
        return list.stream().map(String::valueOf).toList();
    }
}
