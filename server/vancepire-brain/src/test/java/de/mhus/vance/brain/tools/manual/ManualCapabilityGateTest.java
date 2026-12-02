package de.mhus.vance.brain.tools.manual;

import static org.assertj.core.api.Assertions.assertThat;

import de.mhus.vance.brain.tools.HostCapabilities;
import de.mhus.vance.brain.tools.exec.ExecProperties;
import de.mhus.vance.toolpack.ToolCapabilities;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Set;
import org.junit.jupiter.api.Test;

class ManualCapabilityGateTest {

    private static final String LOCAL_EXEC_MANUAL =
            "---\nsummary: Python tooling\nrequires-capabilities: local-exec\n---\n# Python\n";
    private static final String PLAIN_MANUAL = "---\nsummary: Documents\n---\n# Documents\n";

    @Test
    void requiredCapabilities_readsTheHeader() {
        assertThat(ManualCapabilityGate.requiredCapabilities(LOCAL_EXEC_MANUAL)).containsExactly("local-exec");
        assertThat(ManualCapabilityGate.requiredCapabilities(PLAIN_MANUAL)).isEmpty();
        assertThat(ManualCapabilityGate.requiredCapabilities("# no header at all"))
                .isEmpty();
    }

    @Test
    void available_strictServer_hidesOnlyManualsThatNeedIt() {
        ManualCapabilityGate gate = gate(true);

        assertThat(gate.available(LOCAL_EXEC_MANUAL)).isFalse();
        assertThat(gate.available(PLAIN_MANUAL)).isTrue();
    }

    @Test
    void available_nonStrictServer_showsEverything() {
        assertThat(gate(false).available(LOCAL_EXEC_MANUAL)).isTrue();
    }

    @Test
    void bundledAudioEditingManual_needsAudioTools() throws IOException {
        String manual;
        try (InputStream in = getClass().getResourceAsStream("/vance-defaults/_vance/manuals/audio-editing.md")) {
            assertThat(in).as("bundled audio-editing manual").isNotNull();
            manual = new String(in.readAllBytes(), StandardCharsets.UTF_8);
        }
        ExecProperties props = new ExecProperties();

        assertThat(new ManualCapabilityGate(new HostCapabilities(props, List.of())).available(manual))
                .isFalse();
        assertThat(new ManualCapabilityGate(
                                new HostCapabilities(props, List.of(() -> Set.of(ToolCapabilities.AUDIO_TOOLS))))
                        .available(manual))
                .isTrue();
    }

    private static ManualCapabilityGate gate(boolean strict) {
        ExecProperties props = new ExecProperties();
        props.getIsolation().setStrict(strict);
        return new ManualCapabilityGate(new HostCapabilities(props, List.of()));
    }

    @Test
    void aManualAboutRunnerToolsIsShownToTheProjectsWhoseRunnerHasThem() {
        de.mhus.vance.brain.tools.ProjectCapabilities project =
                org.mockito.Mockito.mock(de.mhus.vance.brain.tools.ProjectCapabilities.class);
        org.mockito.Mockito.when(project.available("acme", "with-runner"))
                .thenReturn(Set.of(ToolCapabilities.AUDIO_TOOLS));
        org.mockito.Mockito.when(project.available("acme", "without-runner")).thenReturn(Set.of());
        ManualCapabilityGate gate =
                new ManualCapabilityGate(new HostCapabilities(new ExecProperties(), List.of()), project);
        String manual = "---\nrequires-capabilities: audio-tools\n---\n# Audio";

        assertThat(gate.available(manual)).isFalse(); // this server has no ffmpeg
        assertThat(gate.available(manual, "acme", "with-runner")).isTrue();
        assertThat(gate.available(manual, "acme", "without-runner")).isFalse();
        assertThat(gate.available("# No header", "acme", "without-runner")).isTrue();
    }
}
