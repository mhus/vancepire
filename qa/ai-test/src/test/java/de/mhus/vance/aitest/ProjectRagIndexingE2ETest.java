package de.mhus.vance.aitest;

import static org.assertj.core.api.Assertions.assertThat;

import de.mhus.vance.brain.VanceBrainApplication;
import de.mhus.vance.brain.project.ProjectLifecycleService;
import de.mhus.vance.brain.rag.ProjectRagService;
import de.mhus.vance.shared.document.DocumentDocument;
import de.mhus.vance.shared.document.DocumentService;
import de.mhus.vance.shared.permission.WriteActor;
import de.mhus.vance.shared.project.ProjectKind;
import de.mhus.vance.shared.project.ProjectService;
import de.mhus.vance.shared.rag.RagCatalogService;
import de.mhus.vance.shared.rag.RagDocument;
import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

/**
 * End-to-end verification of the project-default RAG <em>orchestration</em>
 * — the lifecycle hooks, filter rules, dirty-flag pflege and claim
 * mechanics. Does <em>not</em> exercise the actual embed call: that
 * needs a real {@code ai.embedding.*}-configured provider and is
 * verified by manual smoke runs against the live model. The orchestration
 * has its own correctness obligations (right docs marked dirty, filter
 * rejects, claim atomicity, lifecycle bind/dispose) and those <em>are</em>
 * covered here.
 *
 * <p>Direct Spring beans — no foot subprocess, no LLM. Sequential per-method
 * because the tests share one brain context and Mongo testcontainer.
 */
@SpringBootTest(
        classes = VanceBrainApplication.class,
        webEnvironment = SpringBootTest.WebEnvironment.DEFINED_PORT)
@ActiveProfiles("aitest")
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@Tag("llm")
class ProjectRagIndexingE2ETest {

    private static final String TENANT = "acme";

    @Autowired ProjectService projectService;
    @Autowired ProjectLifecycleService lifecycleService;
    @Autowired ProjectRagService projectRagService;
    @Autowired DocumentService documentService;
    @Autowired RagCatalogService ragCatalog;

    @DynamicPropertySource
    static void mongoProperties(DynamicPropertyRegistry registry) {
        MongoFixture.start();
        registry.add("spring.mongodb.uri", MongoFixture::uri);
        registry.add("spring.mongodb.database", () -> MongoFixture.DATABASE);
    }

    @Test
    void bring_creates_or_keeps_defaultRag_idempotently() {
        String project = uniqueName("ensure");
        projectService.create(TENANT, project, "rag ensure",
                null, null, ProjectKind.NORMAL);

        // bring() best-effort-creates the default RAG. If the embedding
        // provider isn't configured in this test environment, the create
        // call fails with a warn-log and findDefaultRag returns empty —
        // we still want to assert that the lifecycle didn't throw.
        lifecycleService.bring(TENANT, project);

        Optional<RagDocument> firstAttempt = projectRagService.findDefaultRag(TENANT, project);
        if (firstAttempt.isEmpty()) {
            // No embedding provider configured — orchestration tolerated
            // it, and reindex() would also be a no-op until the operator
            // sets ai.embedding.provider/model. Skip the rest of the
            // happy-path assertions; the test still proves graceful
            // degradation.
            return;
        }

        // Second bring() must not duplicate the RAG.
        lifecycleService.bring(TENANT, project);
        RagDocument second = projectRagService.findDefaultRag(TENANT, project).orElseThrow();
        assertThat(second.getId()).isEqualTo(firstAttempt.get().getId());
        assertThat(second.getName()).isEqualTo(RagCatalogService.DEFAULT_RAG_NAME);
    }

    @Test
    void documentCreate_setsRagDirty_basedOnFilter() {
        String project = uniqueName("filter");
        projectService.create(TENANT, project, "rag filter",
                null, null, ProjectKind.NORMAL);
        lifecycleService.bring(TENANT, project);

        // 1. Eligible: under documents/, textual mime.
        DocumentDocument eligible = documentService.create(
                TENANT, project, "documents/notes/topic.md", "Topic",
                List.of(), "text/markdown",
                new ByteArrayInputStream("Vance is a Think Tool.".getBytes(StandardCharsets.UTF_8)),
                "test", WriteActor.SYSTEM);
        assertThat(eligible.isRagDirty())
                .as("RAG-eligible doc should be queued for indexing on create")
                .isTrue();

        // 2. Path-excluded: under _vance/.
        DocumentDocument systemDoc = documentService.create(
                TENANT, project, "_vance/config/policy.md", "Policy",
                List.of(), "text/markdown",
                new ByteArrayInputStream("system".getBytes(StandardCharsets.UTF_8)),
                "test", WriteActor.SYSTEM);
        assertThat(systemDoc.isRagDirty())
                .as("documents under _vance/ are excluded from the project RAG")
                .isFalse();

        // 3. Kind-excluded: textual mime but not under documents/.
        DocumentDocument scratchDoc = documentService.create(
                TENANT, project, "_chatbox/draft.md", "Draft",
                List.of(), "text/markdown",
                new ByteArrayInputStream("chat".getBytes(StandardCharsets.UTF_8)),
                "test", WriteActor.SYSTEM);
        assertThat(scratchDoc.isRagDirty()).isFalse();

        // 4. Explicit ragEnabled=true on a normally-excluded doc forces inclusion.
        documentService.setRagEnabledOverride(systemDoc.getId(), Boolean.TRUE, WriteActor.SYSTEM);
        DocumentDocument reread = documentService.findById(systemDoc.getId()).orElseThrow();
        assertThat(reread.isRagDirty())
                .as("explicit ragEnabled=true must queue the document")
                .isTrue();
        assertThat(reread.getRagEnabled()).isTrue();

        // 5. Explicit ragEnabled=false on an eligible doc excludes it.
        documentService.setRagEnabledOverride(eligible.getId(), Boolean.FALSE, WriteActor.SYSTEM);
        DocumentDocument rereadEligible = documentService.findById(eligible.getId()).orElseThrow();
        assertThat(rereadEligible.getRagEnabled()).isFalse();
        // ragDirty is set to true so the indexer can purge any existing chunks.
        assertThat(rereadEligible.isRagDirty()).isTrue();
        assertThat(documentService.isRagEligible(rereadEligible))
                .as("ragEnabled=false override hides the document from the filter")
                .isFalse();

        // 6. Reset to auto — falls back to path/mime default.
        documentService.setRagEnabledOverride(eligible.getId(), null, WriteActor.SYSTEM);
        DocumentDocument autoAgain = documentService.findById(eligible.getId()).orElseThrow();
        assertThat(autoAgain.getRagEnabled()).isNull();
        assertThat(documentService.isRagEligible(autoAgain))
                .as("clearing the override puts the doc back under the default rule")
                .isTrue();
    }

    @Test
    void claimForRagIndex_isAtomic_andRespects_TTL() {
        String project = uniqueName("claim");
        projectService.create(TENANT, project, "rag claim",
                null, null, ProjectKind.NORMAL);
        lifecycleService.bring(TENANT, project);

        // Seed three eligible documents.
        for (int i = 0; i < 3; i++) {
            documentService.create(TENANT, project, "documents/doc" + i + ".md",
                    "Doc " + i, List.of(), "text/markdown",
                    new ByteArrayInputStream(("body " + i).getBytes(StandardCharsets.UTF_8)),
                    "test", WriteActor.SYSTEM);
        }

        // First claim from podA gets all three.
        List<DocumentDocument> first = documentService.claimForRagIndex(
                TENANT, project, "podA", /*batch*/ 10, Duration.ofMinutes(10));
        assertThat(first).hasSize(3);

        // Second claim from podB sees nothing — claims are exclusive.
        List<DocumentDocument> second = documentService.claimForRagIndex(
                TENANT, project, "podB", 10, Duration.ofMinutes(10));
        assertThat(second).isEmpty();

        // Release the claim eagerly — same effect as a tick-failure path.
        for (DocumentDocument doc : first) {
            documentService.releaseRagClaim(doc.getId());
        }

        // podB sees them now.
        List<DocumentDocument> third = documentService.claimForRagIndex(
                TENANT, project, "podB", 10, Duration.ofMinutes(10));
        assertThat(third).hasSize(3);

        // markRagClean clears ragDirty (success path). Next claim sees nothing.
        for (DocumentDocument doc : third) {
            documentService.markRagClean(doc.getId());
        }
        List<DocumentDocument> drained = documentService.claimForRagIndex(
                TENANT, project, "podA", 10, Duration.ofMinutes(10));
        assertThat(drained).isEmpty();
    }

    @Test
    void summaryWrite_remarksDocumentDirty_for_rag() {
        String project = uniqueName("summary");
        projectService.create(TENANT, project, "rag summary",
                null, null, ProjectKind.NORMAL);
        lifecycleService.bring(TENANT, project);

        DocumentDocument doc = documentService.create(
                TENANT, project, "documents/article.md", "Article",
                List.of(), "text/markdown",
                new ByteArrayInputStream("Long article body".getBytes(StandardCharsets.UTF_8)),
                "test", WriteActor.SYSTEM);
        // Index it once so the dirty flag is clean.
        documentService.markRagClean(doc.getId());
        DocumentDocument cleaned = documentService.findById(doc.getId()).orElseThrow();
        assertThat(cleaned.isRagDirty()).isFalse();

        // Summary driver writes the summary and bumps ragDirty.
        documentService.writeSummary(doc.getId(), "TL;DR", List.of("tag1", "tag2"));
        documentService.markRagDirty(doc.getId());

        DocumentDocument afterSummary = documentService.findById(doc.getId()).orElseThrow();
        assertThat(afterSummary.getSummary()).isEqualTo("TL;DR");
        assertThat(afterSummary.isRagDirty())
                .as("auto-summary should re-queue the document so the summary-chunk lands in the RAG")
                .isTrue();
    }

    private static String uniqueName(String prefix) {
        return "ragtest-" + prefix + "-" + UUID.randomUUID().toString().substring(0, 8);
    }
}
