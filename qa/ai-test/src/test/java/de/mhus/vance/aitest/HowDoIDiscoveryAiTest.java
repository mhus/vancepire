package de.mhus.vance.aitest;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import de.mhus.vance.brain.VanceBrainApplication;
import de.mhus.vance.brain.discovery.DiscoveryResult;
import de.mhus.vance.brain.discovery.DiscoveryService;
import de.mhus.vance.brain.discovery.SourceCatalogService;
import java.util.List;
import java.util.stream.Stream;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

/**
 * Real-LLM end-to-end test for the {@code how_do_i} discovery
 * pipeline. Boots the brain in-process, lets the
 * {@link DiscoveryService} render the bundled source catalog, hand it
 * to the {@code how-do-i} recipe via {@code LightLlmService}, and
 * asserts that realistic intents end up at the right capability.
 *
 * <p>Costs real provider credits — the API key is loaded from
 * {@code confidential/init-settings.yaml} the same way the other
 * ai-tests do. Without a key the test fails at the LLM call layer
 * with a clear error message.
 *
 * <p>Assertions are deliberately permissive: the discovery LLM may
 * return either {@code loaded} (confident single match) or
 * {@code alternatives} (ambiguous) — both are acceptable as long
 * as the expected capability appears in one of them. We do not pin
 * the exact reply shape, only the routing outcome.
 */
@SpringBootTest(
        classes = VanceBrainApplication.class,
        webEnvironment = SpringBootTest.WebEnvironment.DEFINED_PORT)
@ActiveProfiles("aitest")
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@Tag("llm")
class HowDoIDiscoveryAiTest {

    private static final String TENANT = "acme";

    @DynamicPropertySource
    static void mongoProperties(DynamicPropertyRegistry registry) {
        MongoFixture.start();
        registry.add("spring.mongodb.uri", MongoFixture::uri);
        registry.add("spring.mongodb.database", () -> MongoFixture.DATABASE);
    }

    @Autowired private DiscoveryService discoveryService;
    @Autowired private SourceCatalogService catalogService;

    @Test
    void catalog_contains_the_bundled_embedding_manuals() {
        // Sanity: the catalog must actually carry the manuals we expect
        // the LLM to find. If the cascade is empty, the LLM call has
        // nothing to match against and the rest of the suite would be
        // ambiguous.
        String catalog = catalogService.renderForTenant(TENANT, null);
        assertThat(catalog).contains("### embed-overview");
        assertThat(catalog).contains("### embed-images");
        assertThat(catalog).contains("### embed-fences");
        assertThat(catalog).contains("### embed-documents");
    }

    @Test
    void image_embedding_intent_finds_embed_images_manual() {
        DiscoveryResult r = discoveryService.discover(
                "show the user a picture from a web search result, "
                        + "external https URL embedded in chat",
                TENANT, null, null);

        assertThat(namesIn(r))
                .as("discovery should route 'show external image URL' to embed-images "
                        + "(loaded or top alternative). Got result: " + r)
                .contains("embed-images");
    }

    @Test
    void mindmap_intent_finds_kind_mindmap_manual() {
        DiscoveryResult r = discoveryService.discover(
                "draw a quick mindmap for the user in chat, inline rendering",
                TENANT, null, null);

        // The catalog owns the routing here: embed-fences is the
        // overview and its "pick the right kind" table explicitly
        // delegates mindmaps to kind-mindmap ("Brainstorm hierarchy
        // (radial mindmap) → manual_read('kind-mindmap')"). kind-mindmap
        // in turn covers *both* storage forms — its summary says
        // "either inline in chat or as a stored document" and calls the
        // chat fence the "show-it-now form". So the inline-in-chat
        // mindmap intent routes to kind-mindmap, not embed-fences.
        assertThat(namesIn(r))
                .as("discovery should route 'mindmap inline in chat' to kind-mindmap "
                        + "(the manual that owns the inline-chat mindmap fence; "
                        + "embed-fences merely delegates there). Got: " + r)
                .contains("kind-mindmap");
    }

    @Test
    void project_document_intent_finds_embed_documents_manual() {
        DiscoveryResult r = discoveryService.discover(
                "link to a PDF document that lives in the project workspace",
                TENANT, null, null);

        assertThat(namesIn(r))
                .as("discovery should route 'project PDF link' to embed-documents. "
                        + "Got: " + r)
                .contains("embed-documents");
    }

    @Test
    void garbage_intent_does_not_invent_a_match() {
        DiscoveryResult r = discoveryService.discover(
                "zxqvwrtg yblmnop foo bar baz nonsense intent",
                TENANT, null, null);

        // Acceptable shapes for an unmatchable intent:
        //   - hint set (LLM said "no match")
        //   - alternatives non-empty (LLM offered low-score guesses;
        //     cross-check already dropped any that aren't in catalog)
        //   - loaded set, but only to a real catalog entry — the
        //     cross-check enforces this; we accept whatever the LLM
        //     picked here since the assertion floor is "no
        //     hallucination", not "always refuses".
        // Failing shape: every field empty (the LLM emitted a
        // schema-valid but useless reply, and our normalisation
        // didn't fall back to the safety-net hint).
        boolean hintSet = r.getHint() != null && !r.getHint().isBlank();
        boolean hasAlternatives = r.getAlternatives() != null
                && !r.getAlternatives().isEmpty();
        boolean hasLoaded = r.getLoaded() != null
                && r.getLoaded().getName() != null
                && !r.getLoaded().getName().isBlank();

        assertThat(hintSet || hasAlternatives || hasLoaded)
                .as("discovery must return SOMETHING for garbage intent — "
                        + "hint, alternatives, or a catalog-checked loaded match. "
                        + "Got: " + r)
                .isTrue();
    }

    @Test
    void unrelated_intent_throws_only_if_recipe_unreachable() {
        // Negative path: an empty intent should be rejected by the
        // service itself before reaching the LLM (cheap to verify, no
        // API call). Kept here as a sanity check that boot-time wiring
        // is intact.
        assertThatThrownBy(() -> discoveryService.discover(
                "   ", TENANT, null, null))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void kindChoiceIntent_routesToTheMatchingKindManual() {
        // doc_write's `kind` description now tells the model what to do when
        // it cannot decide: "Leave it out, or ask how_do_i('which document
        // kind fits <your content>')". That advice is only worth giving if
        // discovery actually answers it — so this asks the question in the
        // exact shape the description prescribes.
        //
        // Why it matters: models write flawless Mermaid and then label the
        // document kind=text. They know the content; they answer "what file
        // is this" instead of "what content is this". Pointing them at
        // discovery only helps if discovery names the kind.
        DiscoveryResult r = discoveryService.discover(
                "which document kind fits a body whose main content is a "
                        + "fenced mermaid flowchart",
                TENANT, null, null);

        assertThat(namesIn(r))
                .as("discovery should name the diagram kind for a mermaid body — "
                        + "the advice in doc_write's kind parameter depends on it. "
                        + "Got: " + r)
                .contains("kind-diagram");
    }

    @Test
    void kindChoiceIntent_forTabularContent_doesNotLandOnProse() {
        // Second shape, to show the first is not a lucky single hit: tabular
        // numeric content must not route to a prose/notes answer.
        DiscoveryResult r = discoveryService.discover(
                "which document kind fits a table of numeric measurements "
                        + "with columns and rows",
                TENANT, null, null);

        assertThat(namesIn(r))
                .as("discovery should offer a structured kind (records / sheet / "
                        + "chart) for tabular numbers, not a prose kind. Got: " + r)
                .anyMatch(n -> n.contains("records") || n.contains("sheet")
                        || n.contains("chart"));
    }

    /**
     * Collects every capability name the discovery result references —
     * both the {@code loaded} match and all {@code alternatives}. The
     * assertions don't care which shape the LLM picked, only that the
     * expected capability ends up somewhere in the routing surface.
     */
    private static List<String> namesIn(DiscoveryResult r) {
        Stream<String> loaded = r.getLoaded() == null
                ? Stream.empty()
                : Stream.of(r.getLoaded().getName());
        Stream<String> alts = r.getAlternatives() == null
                ? Stream.empty()
                : r.getAlternatives().stream().map(DiscoveryResult.Match::getName);
        return Stream.concat(loaded, alts).toList();
    }
}
