package de.mhus.vance.aitest;

import static org.assertj.core.api.Assertions.assertThatThrownBy;

import de.mhus.vance.brain.VanceBrainApplication;
import de.mhus.vance.brain.tools.process.ProcessSpawnTool;
import de.mhus.vance.toolpack.ToolException;
import de.mhus.vance.toolpack.ToolInvocationContext;
import java.util.Map;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

/**
 * Deterministic (no-LLM) probe for the failure paths of the consolidated
 * {@code process_spawn} tool ({@code planning/archive/process-spawn-consolidation.md}).
 * The happy path (async + sync spawn) is covered elsewhere; this pins the
 * rejections a caller (LLM or script) can actually trigger.
 *
 * <p><b>Regression:</b> the unknown-recipe branch used to be dead code —
 * {@code ProcessSpawnTool} detected it with a case-sensitive
 * {@code "unknown recipe ".regionMatches(...)} against the capital-U
 * {@code "Unknown recipe '…'"} message, so the helpful "Did you mean / Available"
 * suggestion ({@code composeUnknownRecipeMessage}) was never surfaced — the LLM
 * only saw a bare {@code Unknown recipe 'X'}. The fix detects the shape
 * structurally via the {@code SpawnActionExecutor} output marker keys. These
 * tests assert the composed guidance ("… let the selector …") is now surfaced
 * for BOTH {@code wait=false} and {@code wait=true}.
 */
@SpringBootTest(
        classes = VanceBrainApplication.class,
        webEnvironment = SpringBootTest.WebEnvironment.DEFINED_PORT)
@ActiveProfiles("aitest")
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@Tag("it")
class ProcessSpawnErrorPathsE2ETest {

    private static final String TENANT = "acme";
    private static final String PROJECT = "instant-hole-spawn-err";
    private static final String USERNAME = "wile.coyote";
    private static final String BOGUS_RECIPE = "totally-bogus-xyz-recipe";

    @Autowired private ProcessSpawnTool spawnTool;
    @Autowired private de.mhus.vance.shared.project.ProjectService projectService;

    @DynamicPropertySource
    static void mongoProperties(DynamicPropertyRegistry registry) {
        AbstractAiTest.wipeAiTestArtifacts();
        MongoFixture.start();
        registry.add("spring.mongodb.uri", MongoFixture::uri);
        registry.add("spring.mongodb.database", () -> MongoFixture.DATABASE);
    }

    @BeforeAll
    void setUp() {
        if (projectService.findByTenantAndName(TENANT, PROJECT).isEmpty()) {
            projectService.create(TENANT, PROJECT, "process_spawn error-path probe", null, null);
        }
    }

    private ToolInvocationContext ctx() {
        return new ToolInvocationContext(TENANT, PROJECT, "sess-spawn-err", "proc-spawn-err", USERNAME);
    }

    @Test
    void unknownRecipe_waitFalse_surfacesComposedSuggestion() {
        assertThatThrownBy(() -> spawnTool.invoke(Map.of(
                "name", "w-unknown-async",
                "task", "summarise the repository",
                "recipe", BOGUS_RECIPE), ctx()))
                .isInstanceOf(ToolException.class)
                .hasMessageContaining("Unknown recipe '" + BOGUS_RECIPE + "'")
                // Present only in composeUnknownRecipeMessage — proves the
                // previously-dead suggestion branch is now reached.
                .hasMessageContaining("let the selector");
    }

    @Test
    void unknownRecipe_waitTrue_surfacesComposedSuggestion() {
        assertThatThrownBy(() -> spawnTool.invoke(Map.of(
                "name", "w-unknown-sync",
                "task", "summarise the repository",
                "recipe", BOGUS_RECIPE,
                "wait", true), ctx()))
                .isInstanceOf(ToolException.class)
                .hasMessageContaining("Unknown recipe '" + BOGUS_RECIPE + "'")
                .hasMessageContaining("let the selector");
    }

    @Test
    void missingSessionScope_throws() {
        ToolInvocationContext noSession =
                new ToolInvocationContext(TENANT, PROJECT, null, null, USERNAME);
        assertThatThrownBy(() -> spawnTool.invoke(Map.of(
                "name", "w-nosession",
                "task", "do a thing",
                "recipe", "default"), noSession))
                .isInstanceOf(ToolException.class)
                .hasMessageContaining("session scope");
    }

    @Test
    void missingTask_throws() {
        assertThatThrownBy(() -> spawnTool.invoke(Map.of(
                "name", "w-notask",
                "recipe", "default"), ctx()))
                .isInstanceOf(ToolException.class);
    }
}
