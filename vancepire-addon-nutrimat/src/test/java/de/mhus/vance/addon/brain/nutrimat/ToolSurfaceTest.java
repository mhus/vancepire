package de.mhus.vance.addon.brain.nutrimat;

import static de.mhus.vance.addon.brain.nutrimat.NutrimatLoopHarness.text;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import de.mhus.vance.addon.brain.nutrimat.AbstractNutrimat.LoopInputs;
import de.mhus.vance.brain.ai.AiChat;
import de.mhus.vance.brain.tools.ContextToolsApi;
import dev.langchain4j.agent.tool.ToolSpecification;
import java.util.ArrayList;
import java.util.List;
import java.util.function.UnaryOperator;
import org.junit.jupiter.api.Test;

/** A reloaded surface reaches every copy of the turn's inputs, except where a round fixed its own specs. */
class ToolSurfaceTest {

    private static final ToolSpecification BASE = spec("tool_description");
    private static final ToolSpecification ACTIVATED = spec("doc_write");
    private static final ToolSpecification OWN = spec("loop_decide");

    private final ContextToolsApi before = tools(List.of(BASE));
    private final ContextToolsApi after = tools(List.of(BASE, ACTIVATED));
    private final ToolSurface surface = new ToolSurface(before, () -> after);
    private final LoopInputs in = new LoopInputs(
            mock(AiChat.class),
            surface,
            UnaryOperator.identity(),
            new ArrayList<>(),
            false,
            "alias",
            text("goal").text());

    @Test
    void reload_replacesDispatcherAndSpecs() {
        surface.reload();

        assertThat(in.tools()).isSameAs(after);
        assertThat(in.toolSpecs()).containsExactly(BASE, ACTIVATED);
    }

    @Test
    void reload_reachesDerivedSpecs() {
        LoopInputs derived = in.withDerivedToolSpecs(specs -> {
            List<ToolSpecification> all = new ArrayList<>(specs);
            all.add(OWN);
            return all;
        });

        surface.reload();

        assertThat(derived.toolSpecs()).containsExactly(BASE, ACTIVATED, OWN);
    }

    @Test
    void reload_leavesFixedSpecsAlone() {
        LoopInputs toolless = in.withToolSpecs(List.of());

        surface.reload();

        assertThat(toolless.toolSpecs()).isEmpty();
        assertThat(toolless.tools()).isSameAs(after);
    }

    private static ContextToolsApi tools(List<ToolSpecification> specs) {
        ContextToolsApi api = mock(ContextToolsApi.class);
        when(api.primaryAsLc4j()).thenReturn(specs);
        return api;
    }

    private static ToolSpecification spec(String name) {
        return ToolSpecification.builder().name(name).build();
    }
}
