package de.mhus.vance.brain.prompt;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/**
 * The runner is a fact about the project, the workspace mode one about the server: the
 * engine prompts read both, and the runner text must follow {@code runnerAvailable}
 * alone — present with a runner, absent without, with a workspace or without.
 */
class RunnerPromptTest {

    private static final String ARTHUR = "arthur-prompt.md";

    private static final PromptTemplateRenderer RENDERER = new PromptTemplateRenderer();

    private static String prompt(String name) throws IOException {
        try (var in = RunnerPromptTest.class.getResourceAsStream("/vance-defaults/_vance/prompts/" + name)) {
            assertThat(in).as(name).isNotNull();
            return new String(in.readAllBytes(), StandardCharsets.UTF_8);
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"arthur-prompt.md", "eddie-prompt.md", "ford-prompt.md"})
    void aRunnerIsAnnounced_withItsManualHook(String name) throws IOException {
        String rendered = RENDERER.render(prompt(name), runnerContext(true));

        assertThat(rendered)
                .as(name)
                .contains("work_target_set(kind=\"RUNNER\")")
                .contains("manual_read('runner')");
    }

    @ParameterizedTest
    @ValueSource(strings = {"arthur-prompt.md", "eddie-prompt.md", "ford-prompt.md"})
    void noRunnerMeansNoRunnerText(String name) throws IOException {
        String rendered = RENDERER.render(prompt(name), runnerContext(false));

        assertThat(rendered).as(name).doesNotContain("RUNNER").doesNotContain("manual_read('runner')");
    }

    @Test
    void withoutARunner_theNoServerWorkspaceTextShows_andTheRunnerParagraphStaysAway() throws IOException {
        String without = RENDERER.render(prompt(ARTHUR), runnerContext(false));
        String with = RENDERER.render(prompt(ARTHUR), runnerContext(true));

        assertThat(without).contains("No server-side workspace").doesNotContain("## Runner");
        assertThat(with).doesNotContain("No server-side workspace").contains("## Runner");
    }

    @Test
    void theBuilderSetsTheSignalOnlyWhenARunnerExists() {
        assertThat(PromptContextBuilder.create().withRunner(true).build()).containsEntry("runnerAvailable", true);
        assertThat(PromptContextBuilder.create().withRunner(false).build()).doesNotContainKey("runnerAvailable");
    }

    private static Map<String, Object> runnerContext(boolean runner) {
        return PromptContextBuilder.create().withRunner(runner).build();
    }
}
