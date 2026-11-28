package de.mhus.vance.aitest;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import de.mhus.vance.brain.VanceBrainApplication;
import de.mhus.vance.brain.recipe.RecipeLoader;
import de.mhus.vance.shared.document.DocumentService;
import de.mhus.vance.shared.permission.WriteActor;
import java.util.List;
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
 * Deterministic (no-LLM) probe that a malformed recipe fails <b>cleanly at
 * first use</b> — not at boot, and not as an uncaught crash. The recipe system
 * is lazy-per-name ({@code RecipeLoader.load} over the document cascade), so a
 * broken {@code _vance/recipes/<name>.yaml} must:
 *
 * <ul>
 *   <li>throw a typed {@link RecipeLoader.RecipeParseException} with a
 *       code-owned message when the matched doc is present but broken;</li>
 *   <li>return {@code Optional.empty()} (NOT throw) for a genuinely absent
 *       name — the "missing ≠ malformed" contract;</li>
 *   <li>resolve fine for a valid doc (positive control).</li>
 * </ul>
 *
 * <p>{@code RecipeLoaderTest} covers this against a mocked DocumentService;
 * this is the first test to drive {@code RecipeLoader.load} fail-fast against a
 * real Mongo-persisted, Spring-wired document. No foot, no LLM.
 */
@SpringBootTest(
        classes = VanceBrainApplication.class,
        webEnvironment = SpringBootTest.WebEnvironment.DEFINED_PORT)
@ActiveProfiles("aitest")
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@Tag("it")
class MalformedRecipeE2ETest {

    private static final String TENANT = "acme";
    private static final String PROJECT = "instant-hole-bad-recipe";
    private static final String USERNAME = "wile.coyote";

    @Autowired private RecipeLoader recipeLoader;
    @Autowired private DocumentService documentService;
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
            projectService.create(TENANT, PROJECT, "malformed-recipe probe", null, null);
        }
    }

    /** Seed a recipe doc at {@code _vance/recipes/<name>.yaml} (SYSTEM actor — reserved path). */
    private void seedRecipe(String name, String yaml) {
        documentService.upsertText(TENANT, PROJECT, "_vance/recipes/" + name + ".yaml",
                name, List.of(), yaml, USERNAME, WriteActor.SYSTEM);
    }

    @Test
    void missingRequiredEngine_loadThrowsRecipeParseException() {
        seedRecipe("bad-no-engine", "description: broken recipe without an engine\n");

        assertThatThrownBy(() -> recipeLoader.load(TENANT, PROJECT, "bad-no-engine"))
                .isInstanceOf(RecipeLoader.RecipeParseException.class)
                .hasMessageContaining("Failed to parse recipe 'bad-no-engine'")
                .hasMessageContaining("missing required field 'engine'");
    }

    @Test
    void missingRequiredDescription_loadThrowsRecipeParseException() {
        seedRecipe("bad-no-desc", "engine: eddie\n");

        assertThatThrownBy(() -> recipeLoader.load(TENANT, PROJECT, "bad-no-desc"))
                .isInstanceOf(RecipeLoader.RecipeParseException.class)
                .hasMessageContaining("missing required field 'description'");
    }

    @Test
    void nonMapTopLevel_loadThrowsRecipeParseException() {
        seedRecipe("bad-scalar", "just a bare scalar, not a map\n");

        assertThatThrownBy(() -> recipeLoader.load(TENANT, PROJECT, "bad-scalar"))
                .isInstanceOf(RecipeLoader.RecipeParseException.class)
                .hasMessageContaining("top-level map");
    }

    @Test
    void absentRecipe_returnsEmpty_doesNotThrow() {
        // "missing ≠ malformed": a name with no doc must resolve to empty,
        // never an exception — otherwise the selector-fallback path would break.
        assertThat(recipeLoader.load(TENANT, PROJECT, "no-such-recipe-anywhere"))
                .isEmpty();
    }

    @Test
    void validRecipe_loadsSuccessfully() {
        seedRecipe("valid-probe", "description: a well-formed probe recipe\nengine: eddie\n");

        assertThat(recipeLoader.load(TENANT, PROJECT, "valid-probe"))
                .as("a well-formed recipe must resolve")
                .isPresent();
    }
}
