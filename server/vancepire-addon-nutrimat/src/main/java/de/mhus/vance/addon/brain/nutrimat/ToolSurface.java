package de.mhus.vance.addon.brain.nutrimat;

import de.mhus.vance.brain.tools.ContextToolsApi;
import dev.langchain4j.agent.tool.ToolSpecification;
import java.util.List;
import java.util.function.Supplier;

/**
 * The tools of one turn: the dispatcher and the specs the model is offered.
 * {@link #reload()} replaces both, which is how a deferred tool activated
 * mid-turn reaches the next round. Confined to the turn's lane thread.
 */
public final class ToolSurface {

    private final Supplier<ContextToolsApi> source;
    private ContextToolsApi tools;
    private List<ToolSpecification> specs;

    /**
     * @param initial the surface the turn starts with
     * @param source reads the surface again for {@link #reload()}
     */
    public ToolSurface(ContextToolsApi initial, Supplier<ContextToolsApi> source) {
        this.source = source;
        this.tools = initial;
        this.specs = initial.primaryAsLc4j();
    }

    /** A surface that a reload leaves on {@code tools}. */
    public static ToolSurface fixed(ContextToolsApi tools) {
        return new ToolSurface(tools, () -> tools);
    }

    public ContextToolsApi tools() {
        return tools;
    }

    public List<ToolSpecification> specs() {
        return specs;
    }

    public void reload() {
        tools = source.get();
        specs = tools.primaryAsLc4j();
    }
}
