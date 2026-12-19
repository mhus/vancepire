package de.mhus.vance.brain.tools.builtins;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import de.mhus.vance.brain.tools.ToolDispatcher;
import de.mhus.vance.toolpack.Tool;
import de.mhus.vance.toolpack.ToolBus;
import de.mhus.vance.toolpack.ToolException;
import de.mhus.vance.toolpack.ToolInvocationContext;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.ObjectProvider;

/** Every way a call to invoke_tool can be wrong gets its own message, so the model never has to guess. */
class InvokeToolToolParamsTest {

    private final ToolInvocationContext ctx = new ToolInvocationContext("acme", "proj", "s1", "p1", "alice");
    private final ToolDispatcher dispatcher = mock(ToolDispatcher.class);
    private final ToolBus bus = mock(ToolBus.class);
    private InvokeToolTool tool;

    @BeforeEach
    @SuppressWarnings("unchecked")
    void setUp() {
        ObjectProvider<ToolDispatcher> provider = mock(ObjectProvider.class);
        when(provider.getIfAvailable()).thenReturn(dispatcher);
        tool = new InvokeToolTool(provider);
        Tool target = mock(Tool.class);
        when(target.paramsSchema())
                .thenReturn(Map.of("type", "object", "properties", Map.of(), "required", List.of("path", "content")));
        when(dispatcher.resolve(eq("t"), any())).thenReturn(Optional.of(new ToolDispatcher.Resolved(target, null)));
        Tool noArgs = mock(Tool.class);
        when(noArgs.paramsSchema()).thenReturn(Map.of("type", "object", "properties", Map.of()));
        when(dispatcher.resolve(eq("plain"), any())).thenReturn(Optional.of(new ToolDispatcher.Resolved(noArgs, null)));
        when(dispatcher.resolve(eq("nope"), any())).thenReturn(Optional.empty());
        when(bus.invoke(any(), any())).thenReturn(Map.of("ok", true));
    }

    private static Map<String, Object> call(Object... kv) {
        Map<String, Object> m = new HashMap<>();
        for (int i = 0; i < kv.length; i += 2) {
            m.put((String) kv[i], kv[i + 1]);
        }
        return m;
    }

    @Test
    void forwardsCompleteParamsToTheTarget() {
        Map<String, Object> inner = Map.of("path", "a.md", "content", "x");

        assertThat(tool.invoke(call("name", "t", "params", inner), ctx, bus)).containsEntry("ok", true);
        verify(bus).invoke("t", inner);
    }

    @Test
    void aToolWithoutRequiredArguments_needsNoParams() {
        assertThat(tool.invoke(call("name", "plain"), ctx, bus)).containsEntry("ok", true);
    }

    @Test
    void anUnknownTool_isSaidToBeUnknown_andNothingRuns() {
        assertThatThrownBy(() -> tool.invoke(call("name", "nope"), ctx, bus))
                .isInstanceOf(ToolException.class)
                .hasMessageContaining("Unknown tool 'nope'")
                .hasMessageContaining("tool_list")
                .hasMessageNotContaining("params");
        verify(bus, never()).invoke(any(), any());
    }

    @Test
    void omittedParams_forAToolThatNeedsArguments_namesTheArgumentsAndTheShape() {
        assertThatThrownBy(() -> tool.invoke(call("name", "t"), ctx, bus))
                .isInstanceOf(ToolException.class)
                .hasMessageContaining("'t' needs arguments [path, content]")
                .hasMessageContaining("got no 'params'")
                .hasMessageContaining("\"params\": {\"path\": ..., \"content\": ...}");
        verify(bus, never()).invoke(any(), any());
    }

    @Test
    void incompleteParams_nameWhatIsMissingAndWhatWasGiven() {
        assertThatThrownBy(() -> tool.invoke(call("name", "t", "params", Map.of("path", "a.md")), ctx, bus))
                .isInstanceOf(ToolException.class)
                .hasMessageContaining("lacks the required [content]")
                .hasMessageContaining("[path]")
                .hasMessageNotContaining("no 'params'");
        verify(bus, never()).invoke(any(), any());
    }

    @Test
    void argumentsNextToName_areNamed_andTheCorrectShapeIsShown() {
        assertThatThrownBy(() -> tool.invoke(call("name", "t", "path", "a.md", "content", "x"), ctx, bus))
                .isInstanceOf(ToolException.class)
                .hasMessageContaining("only 'name' and 'params'")
                .hasMessageContaining("[content, path]")
                .hasMessageContaining("belong inside 'params'");
        verify(bus, never()).invoke(any(), any());
    }

    @Test
    void paramsOfTheWrongType_sayWhatTheyWere() {
        assertThatThrownBy(() -> tool.invoke(call("name", "t", "params", "path=a.md"), ctx, bus))
                .isInstanceOf(ToolException.class)
                .hasMessageContaining("'params' must be an object")
                .hasMessageContaining("String");
    }

    @Test
    void aMissingName_isSaid() {
        assertThatThrownBy(() -> tool.invoke(call("params", Map.of()), ctx, bus))
                .isInstanceOf(ToolException.class)
                .hasMessageContaining("'name' is required");
    }

    @Test
    void aRefusalByTheTarget_isPassedOnUnchanged() {
        when(bus.invoke(any(), any())).thenThrow(new ToolException("Batch 'X' was already handed over"));

        assertThatThrownBy(
                        () -> tool.invoke(call("name", "t", "params", Map.of("path", "p", "content", "c")), ctx, bus))
                .hasMessage("Batch 'X' was already handed over");
    }

    @Test
    void aToolTheEngineMayNotUse_isLeftToTheBus_soItsExistenceIsNotRevealed() {
        ToolBus caged = mock(ToolBus.class);
        when(caged.invocableToolNames()).thenReturn(Set.of("other"));
        when(caged.invoke(eq("nope"), any()))
                .thenThrow(new ToolException("Tool 'nope' is not available to this engine"));

        assertThatThrownBy(() -> tool.invoke(call("name", "nope"), ctx, caged))
                .hasMessage("Tool 'nope' is not available to this engine");
    }

    @Test
    void descriptionPointsToDirectCallAndParams() {
        assertThat(tool.description()).contains("params").contains("tool_description");
    }
}
