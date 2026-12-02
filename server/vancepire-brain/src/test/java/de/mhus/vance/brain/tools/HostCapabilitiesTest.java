package de.mhus.vance.brain.tools;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import de.mhus.vance.brain.servertool.ServerToolService;
import de.mhus.vance.brain.tools.exec.ExecProperties;
import de.mhus.vance.toolpack.Tool;
import de.mhus.vance.toolpack.ToolCapabilities;
import java.util.List;
import java.util.Set;
import org.junit.jupiter.api.Test;

class HostCapabilitiesTest {

    @Test
    void aNonStrictServer_offersLocalExec() {
        assertThat(new HostCapabilities(properties(false), List.of()).available())
                .containsExactly(ToolCapabilities.LOCAL_EXEC);
    }

    @Test
    void aStrictServer_offersNothing() {
        assertThat(new HostCapabilities(properties(true), List.of()).available())
                .isEmpty();
    }

    @Test
    void contributors_addTheirCapabilities() {
        HostCapabilityContributor ffmpeg = () -> Set.of(ToolCapabilities.AUDIO_TOOLS);
        HostCapabilityContributor none = Set::of;

        assertThat(new HostCapabilities(properties(true), List.of(ffmpeg, none)).available())
                .containsExactly(ToolCapabilities.AUDIO_TOOLS);
    }

    @Test
    void audioTool_withoutAudioCapability_isWithheld() {
        Tool trim = tool("audio_trim", Set.of(ToolCapabilities.AUDIO_TOOLS));

        BuiltInToolSource without = new BuiltInToolSource(
                List.of(trim),
                mock(ServerToolService.class),
                new HostCapabilities(properties(true), List.of()),
                mock(ProjectCapabilities.class));
        BuiltInToolSource with = new BuiltInToolSource(
                List.of(trim),
                mock(ServerToolService.class),
                new HostCapabilities(properties(true), List.of(() -> Set.of(ToolCapabilities.AUDIO_TOOLS))),
                mock(ProjectCapabilities.class));

        assertThat(without.find("audio_trim")).isEmpty();
        assertThat(with.find("audio_trim")).contains(trim);
    }

    @Test
    void builtInSource_strictServer_withholdsLocalExecToolsOnly() {
        Tool plain = tool("doc_read", Set.of());
        Tool workspace = tool("r_script", Set.of(ToolCapabilities.LOCAL_EXEC));

        BuiltInToolSource source = new BuiltInToolSource(
                List.of(plain, workspace),
                mock(ServerToolService.class),
                new HostCapabilities(properties(true), List.of()),
                mock(ProjectCapabilities.class));

        assertThat(source.list()).containsExactly(plain);
        assertThat(source.find("r_script")).isEmpty();
        assertThat(source.find("doc_read")).contains(plain);
    }

    @Test
    void builtInSource_nonStrictServer_keepsEveryTool() {
        Tool workspace = tool("r_script", Set.of(ToolCapabilities.LOCAL_EXEC));

        BuiltInToolSource source = new BuiltInToolSource(
                List.of(workspace),
                mock(ServerToolService.class),
                new HostCapabilities(properties(false), List.of()),
                mock(ProjectCapabilities.class));

        assertThat(source.find("r_script")).contains(workspace);
    }

    private static ExecProperties properties(boolean strict) {
        ExecProperties props = new ExecProperties();
        props.getIsolation().setStrict(strict);
        return props;
    }

    private static Tool tool(String name, Set<String> capabilities) {
        Tool tool = mock(Tool.class);
        when(tool.name()).thenReturn(name);
        when(tool.requiresCapabilities()).thenReturn(capabilities);
        return tool;
    }

    @Test
    void builtInSource_offersARunnerDependentTool_onlyToProjectsWhoseRunnerSupportsIt() {
        Tool trim = tool("audio_trim", Set.of(ToolCapabilities.AUDIO_TOOLS));
        Tool plain = tool("doc_read", Set.of());
        ProjectCapabilities project = mock(ProjectCapabilities.class);
        org.mockito.Mockito.when(project.dependsOnRunner(trim)).thenReturn(true);
        org.mockito.Mockito.when(project.supports(trim, "acme", "with-runner")).thenReturn(true);
        org.mockito.Mockito.when(project.supports(trim, "acme", "without-runner"))
                .thenReturn(false);

        BuiltInToolSource source = new BuiltInToolSource(
                List.of(plain, trim),
                mock(ServerToolService.class),
                new HostCapabilities(properties(true), List.of()),
                project);

        assertThat(source.list()).containsExactly(plain); // the server view is unchanged
        assertThat(source.list("acme", "with-runner")).containsExactly(plain, trim);
        assertThat(source.list("acme", "without-runner")).containsExactly(plain);
        assertThat(source.find("audio_trim", "acme", "with-runner")).contains(trim);
        assertThat(source.find("audio_trim", "acme", "without-runner")).isEmpty();
        assertThat(source.find("doc_read", "acme", "without-runner")).contains(plain);
    }
}
