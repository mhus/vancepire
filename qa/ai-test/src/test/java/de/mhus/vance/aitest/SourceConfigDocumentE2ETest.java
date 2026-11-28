package de.mhus.vance.aitest;

import static org.assertj.core.api.Assertions.assertThat;

import de.mhus.vance.brain.VanceBrainApplication;
import de.mhus.vance.brain.sourceconfig.SourceConfigPaths;
import de.mhus.vance.brain.zarniwoop.SearchProviderFactory;
import de.mhus.vance.brain.zarniwoop.ZarniwoopGateService;
import de.mhus.vance.shared.document.DocumentService;
import de.mhus.vance.shared.permission.WriteActor;
import de.mhus.vance.toolpack.research.SearchProviderInstance;
import de.mhus.vance.toolpack.research.SearchScope;
import java.util.List;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

/**
 * Deterministic (no-LLM) probe for source configuration as <b>documents</b>:
 * a YAML under {@code _vance/config/research/} becomes a search provider.
 *
 * <p>The unit tests cover the loader and the factory in isolation. What only an
 * end-to-end run reaches is the part that made this refactor worth testing at
 * all — the <b>cascade</b> and the <b>change event</b>, both of which live in
 * {@code DocumentService} and the routed-event bus rather than in the factory:
 *
 * <ul>
 *   <li>a document in {@code _tenant} is part of what every project assembles;
 *   <li>a project document of the same name replaces it <em>wholesale</em>, not
 *       field by field — the setting cascade it replaced merged per key, so the
 *       old expectation travels with the reader;
 *   <li>a write to {@code _tenant} has to invalidate <b>every</b> project's
 *       cache, not just its own. That one is a regression test: the first cut
 *       evicted the writing project only, and a source disabled tenant-wide
 *       stayed live for five minutes in exactly the projects using it.
 * </ul>
 *
 * <p>Zarniwoop is the stand-in for all three subsystems: they share
 * {@code SourceConfigLoader} and {@code SourceConfigDocumentListener}, so what
 * holds here holds for feeds and mounts. {@code arxiv} is the protocol of
 * choice because it needs no credential and no network to instantiate.
 */
@SpringBootTest(
        classes = VanceBrainApplication.class,
        webEnvironment = SpringBootTest.WebEnvironment.DEFINED_PORT)
@ActiveProfiles("aitest")
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@Tag("it")
class SourceConfigDocumentE2ETest {

    private static final String TENANT = "acme";
    private static final String TENANT_PROJECT = "_tenant";

    @Autowired private DocumentService documentService;
    @Autowired private SearchProviderFactory providerFactory;
    @Autowired private ZarniwoopGateService gate;

    @DynamicPropertySource
    static void mongoProperties(DynamicPropertyRegistry registry) {
        AbstractAiTest.wipeAiTestArtifacts();
        MongoFixture.start();
        registry.add("spring.mongodb.uri", MongoFixture::uri);
        registry.add("spring.mongodb.database", () -> MongoFixture.DATABASE);
    }

    // ── helpers ──────────────────────────────────────────────────────

    private void writeSource(String projectId, String name, String body) {
        documentService.upsertText(
                TENANT, projectId, SourceConfigPaths.pathFor(SourceConfigPaths.RESEARCH, name),
                /*title*/ null, /*tags*/ null, body,
                /*createdBy*/ null, WriteActor.SYSTEM);
    }

    private List<String> assembledIn(String projectId) {
        return providerFactory.assemble(SearchScope.of(TENANT, projectId)).stream()
                .map(SearchProviderInstance::id)
                .toList();
    }

    private static String arxiv(String baseUrl, boolean enabled) {
        return "protocol: arxiv\nbaseUrl: " + baseUrl + "\nenabled: " + enabled + "\n";
    }

    // ── the cascade ──────────────────────────────────────────────────

    @Test
    void aTenantWideDocument_isAssembledInEveryProject() {
        writeSource(TENANT_PROJECT, "cascade-src", arxiv("https://export.arxiv.org/api", true));

        assertThat(assembledIn("proj-cascade-a")).contains("cascade-src");
        assertThat(assembledIn("proj-cascade-b")).contains("cascade-src");
    }

    @Test
    void aProjectDocument_replacesTheTenantOneWholesale() {
        // The setting cascade this replaced merged per key; a document cascade
        // replaces the whole file. A project override that omits `enabled`
        // therefore gets the default (true), not the tenant's `false`.
        writeSource(TENANT_PROJECT, "override-src", arxiv("https://tenant.example/api", false));
        writeSource("proj-override", "override-src", "protocol: arxiv\nbaseUrl: https://project.example/api\n");

        SearchScope scope = SearchScope.of(TENANT, "proj-override");
        assertThat(providerFactory.config(scope, "override-src")).isNotNull()
                .satisfies(c -> {
                    assertThat(c.baseUrl()).isEqualTo("https://project.example/api");
                    assertThat(c.enabled())
                            .as("the whole document is replaced, so `enabled: false` does not survive")
                            .isTrue();
                });
    }

    // ── one bad file must not cost the others ────────────────────────

    @Test
    void anUnparseableDocument_isSkipped_theSiblingsSurvive() {
        writeSource(TENANT_PROJECT, "broken-src", "protocol: [unclosed\n");
        writeSource(TENANT_PROJECT, "healthy-src", arxiv("https://export.arxiv.org/api", true));

        assertThat(assembledIn("proj-broken"))
                .contains("healthy-src")
                .doesNotContain("broken-src");
    }

    @Test
    void aDocumentWithoutProtocol_isSkipped() {
        writeSource(TENANT_PROJECT, "protocol-less", "baseUrl: https://export.arxiv.org/api\n");

        assertThat(assembledIn("proj-protocol-less")).doesNotContain("protocol-less");
    }

    // ── enabled ──────────────────────────────────────────────────────

    @Test
    void aDisabledSource_staysKnownButIsGatedOff() {
        // Still listed on purpose: the configuration UI has to show what exists,
        // and the gate is what decides whether a dispatch happens.
        writeSource(TENANT_PROJECT, "disabled-src", arxiv("https://export.arxiv.org/api", false));

        SearchScope scope = SearchScope.of(TENANT, "proj-disabled");
        assertThat(assembledIn("proj-disabled")).contains("disabled-src");
        assertThat(gate.isEnabled(scope, "disabled-src")).isFalse();
    }

    @Test
    void anUnknownSource_isNotEnabled() {
        // Nothing to dispatch to — reporting it as available would produce a
        // page note about a source that does not exist.
        assertThat(gate.isEnabled(SearchScope.of(TENANT, "proj-unknown"), "never-configured"))
                .isFalse();
    }

    // ── the regression: a tenant write invalidates every project ─────

    @Test
    void changingATenantDocument_takesEffectImmediatelyInAnotherProject() {
        writeSource(TENANT_PROJECT, "evict-src", arxiv("https://export.arxiv.org/api", true));

        // Read from a *different* project than the one the document lives in —
        // that is what puts the stale entry in the cache.
        String reader = "proj-evict-reader";
        assertThat(assembledIn(reader)).contains("evict-src");
        assertThat(gate.isEnabled(SearchScope.of(TENANT, reader), "evict-src")).isTrue();

        writeSource(TENANT_PROJECT, "evict-src", arxiv("https://export.arxiv.org/api", false));

        // No refresh call, no waiting out the five-minute TTL.
        assertThat(gate.isEnabled(SearchScope.of(TENANT, reader), "evict-src"))
                .as("a tenant-wide change must drop every project's cache, not only _tenant's")
                .isFalse();
    }

    @Test
    void changingAProjectDocument_takesEffectImmediatelyInThatProject() {
        String project = "proj-own-evict";
        writeSource(project, "own-src", arxiv("https://export.arxiv.org/api", true));
        assertThat(assembledIn(project)).contains("own-src");

        writeSource(project, "own-src", arxiv("https://export.arxiv.org/api", false));

        assertThat(gate.isEnabled(SearchScope.of(TENANT, project), "own-src")).isFalse();
    }
}
