package de.mhus.vance.aitest;

import static org.assertj.core.api.Assertions.assertThat;

import de.mhus.vance.api.kit.KitInheritDto;
import de.mhus.vance.api.kit.ProjectKitEntry;
import de.mhus.vance.api.kit.ProjectKitsCatalogDto;
import de.mhus.vance.brain.VanceBrainApplication;
import de.mhus.vance.brain.kit.catalog.KitNameResolverService;
import de.mhus.vance.shared.home.HomeBootstrapService;
import de.mhus.vance.shared.kit.catalog.ProjectKitsCatalogService;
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
 * Real-LLM end-to-end test for the {@link KitNameResolverService}.
 * Boots the brain in-process, seeds the {@code acme} tenant with a
 * fixed catalog of three kits, then asks the resolver to fuzzy-match
 * various free-text wishes against the catalog via the
 * {@code kit-resolver} recipe through {@code LightLlmService}.
 *
 * <p>Costs real provider credits — the API key is loaded from
 * {@code confidential/init-settings.yaml} the same way the other
 * ai-tests do.
 *
 * <p>Assertions are permissive: we pin the routing outcome (which
 * catalog entry, or NONE), not the rationale text. The resolver's
 * closed-vocab cross-check guarantees that a MATCH always points at
 * an existing catalog name — anything hallucinated gets downgraded to
 * NONE before reaching the assertion.
 */
@SpringBootTest(
        classes = VanceBrainApplication.class,
        webEnvironment = SpringBootTest.WebEnvironment.DEFINED_PORT)
@ActiveProfiles("aitest")
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@Tag("llm")
class KitNameResolverAiTest {

    private static final String TENANT = "acme";
    private static final String PROJECT_ID = "kit-resolver-fixture";

    private static final String KIT_SCHOOL_ESSAY = "school-essay";
    private static final String KIT_RESEARCH_BASE = "research-base";
    private static final String KIT_BLOG_POST = "blog-post";

    @DynamicPropertySource
    static void mongoProperties(DynamicPropertyRegistry registry) {
        AbstractAiTest.wipeAiTestArtifacts();
        MongoFixture.start();
        registry.add("spring.mongodb.uri", MongoFixture::uri);
        registry.add("spring.mongodb.database", () -> MongoFixture.DATABASE);
    }

    @Autowired private KitNameResolverService resolver;
    @Autowired private ProjectKitsCatalogService catalogService;
    @Autowired private HomeBootstrapService homeBootstrapService;

    @BeforeAll
    void seedCatalog() {
        // The catalog lives in the tenant's _tenant project; bootstrap
        // that slot before the catalog can be written.
        homeBootstrapService.ensureTenantProject(TENANT);

        ProjectKitsCatalogDto catalog = ProjectKitsCatalogDto.builder()
                .version(ProjectKitsCatalogService.CURRENT_VERSION)
                .kits(List.of(
                        entry(KIT_SCHOOL_ESSAY, "School Essay",
                                "Pro/Contra-format school essay with intro, "
                                        + "two-sided body and conclusion. "
                                        + "Designed for German high-school "
                                        + "Aufsatz assignments."),
                        entry(KIT_RESEARCH_BASE, "Research Base",
                                "Literature review and source-tracking "
                                        + "workflow. Collects citations, "
                                        + "builds a per-source notes graph, "
                                        + "and produces a structured "
                                        + "annotated bibliography."),
                        entry(KIT_BLOG_POST, "Blog Post",
                                "Casual single-author blog article. "
                                        + "Conversational tone, one main "
                                        + "argument, optional code blocks. "
                                        + "Geared toward developer-blog "
                                        + "publishing.")))
                .build();
        catalogService.save(TENANT, catalog);

        // Sanity — round-trip the catalog to confirm it persisted.
        ProjectKitsCatalogDto loaded = catalogService.load(TENANT);
        assertThat(loaded.getKits())
                .extracting(ProjectKitEntry::getName)
                .containsExactly(KIT_SCHOOL_ESSAY, KIT_RESEARCH_BASE, KIT_BLOG_POST);
    }

    @Test
    void exactDescription_matches_schoolEssay() {
        KitNameResolverService.Result r = resolver.resolve(
                TENANT, PROJECT_ID,
                "Pro/Contra essay for school with intro, body and conclusion");

        assertThat(r.matched())
                .as("resolver should match the school-essay kit. Got: " + r)
                .isTrue();
        assertThat(r.kitName()).isEqualTo(KIT_SCHOOL_ESSAY);
    }

    @Test
    void germanWish_matches_schoolEssay() {
        KitNameResolverService.Result r = resolver.resolve(
                TENANT, PROJECT_ID, "Schul-Aufsatz");

        assertThat(r.matched())
                .as("resolver should match 'Schul-Aufsatz' to the "
                        + "school-essay kit (multi-language). Got: " + r)
                .isTrue();
        assertThat(r.kitName()).isEqualTo(KIT_SCHOOL_ESSAY);
    }

    @Test
    void researchWish_matches_researchBase() {
        KitNameResolverService.Result r = resolver.resolve(
                TENANT, PROJECT_ID,
                "I need to write a literature review with citations and source tracking");

        assertThat(r.matched())
                .as("resolver should match 'literature review' to the "
                        + "research-base kit. Got: " + r)
                .isTrue();
        assertThat(r.kitName()).isEqualTo(KIT_RESEARCH_BASE);
    }

    @Test
    void unrelatedWish_returnsNone() {
        // A wish that doesn't fit any of the three catalog entries
        // should produce NONE, not a forced match.
        KitNameResolverService.Result r = resolver.resolve(
                TENANT, PROJECT_ID,
                "configure a Kubernetes ingress with TLS certificates");

        assertThat(r.matched())
                .as("resolver should refuse to force-match an unrelated "
                        + "wish. Got: " + r)
                .isFalse();
        assertThat(r.kitName()).isNull();
        assertThat(r.rationale()).isNotBlank();
    }

    @Test
    void urlWish_returnsNoneWithUrlRationale() {
        // The resolver prompt instructs the LLM to recognise URLs and
        // return NONE with a URL-specific rationale; the caller can
        // then install directly via kit_install.
        KitNameResolverService.Result r = resolver.resolve(
                TENANT, PROJECT_ID,
                "https://github.com/example/my-custom-kit.git");

        assertThat(r.matched())
                .as("URLs must not match any catalog entry. Got: " + r)
                .isFalse();
    }

    @Test
    void blankWish_shortCircuitsBeforeLlm() {
        // No LLM call — the service short-circuits on blank input.
        KitNameResolverService.Result r = resolver.resolve(
                TENANT, PROJECT_ID, "   ");

        assertThat(r.matched()).isFalse();
        assertThat(r.rationale()).contains("empty wish");
    }

    // ──────────────────── helpers ────────────────────

    private static ProjectKitEntry entry(String name, String title, String description) {
        return ProjectKitEntry.builder()
                .name(name)
                .title(title)
                .description(description)
                .source(KitInheritDto.builder()
                        .url("https://example.invalid/" + name + ".git")
                        .build())
                .build();
    }
}
