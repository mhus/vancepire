package de.mhus.vance.aitest;

import static org.assertj.core.api.Assertions.assertThat;

import de.mhus.vance.shared.settings.SettingWriteOrigin;
import de.mhus.vance.api.documents.WriterRole;
import de.mhus.vance.api.kit.KitImportMode;
import de.mhus.vance.api.kit.KitImportRequestDto;
import de.mhus.vance.api.kit.KitInheritDto;
import de.mhus.vance.api.kit.KitOperationResultDto;
import de.mhus.vance.brain.VanceBrainApplication;
import de.mhus.vance.brain.kit.KitService;
import de.mhus.vance.shared.document.DocumentDocument;
import de.mhus.vance.shared.document.DocumentService;
import de.mhus.vance.shared.permission.WriteActor;
import java.nio.file.Files;
import java.nio.file.Path;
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
 * Deterministic (no-LLM) probe for the third document-lock surface named by
 * {@code specification/public/document-lock.md}: <b>Kit-Apply</b> must skip a
 * {@code KIT}-locked document (report it in {@code documentsSkipped}) WITHOUT
 * aborting the rest of the import.
 *
 * <p>{@link DocumentLockEnforcementE2ETest} covers the service/tool/REST
 * surfaces; this fills the remaining Kit-Apply gap — no existing test asserts
 * {@code KitOperationResultDto.documentsSkipped} from a real apply.
 *
 * <p>Self-contained: writes a minimal leaf kit (no {@code inherits}) into a
 * scratch dir and points {@code KitService} at it via {@code file://} — no git,
 * no tarball, no touching the shared {@code qa/kits/} fixtures. In-JVM service
 * call, no HTTP, no LLM.
 */
@SpringBootTest(
        classes = VanceBrainApplication.class,
        webEnvironment = SpringBootTest.WebEnvironment.DEFINED_PORT)
@ActiveProfiles("aitest")
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@Tag("it")
class KitApplyLockSkipE2ETest {

    private static final String TENANT = "acme";
    private static final String PROJECT = "instant-hole-kitlock";
    private static final String USERNAME = "wile.coyote";

    @Autowired private KitService kitService;
    @Autowired private DocumentService documentService;
    @Autowired private de.mhus.vance.shared.project.ProjectService projectService;

    private Path kitDir;

    @DynamicPropertySource
    static void mongoProperties(DynamicPropertyRegistry registry) {
        AbstractAiTest.wipeAiTestArtifacts();
        MongoFixture.start();
        registry.add("spring.mongodb.uri", MongoFixture::uri);
        registry.add("spring.mongodb.database", () -> MongoFixture.DATABASE);
    }

    @BeforeAll
    void setUp() throws Exception {
        if (projectService.findByTenantAndName(TENANT, PROJECT).isEmpty()) {
            projectService.create(TENANT, PROJECT, "kit-lock-skip probe", null, null);
        }
        kitDir = Path.of("target", "ai-test", "kitlock-source").toAbsolutePath();
    }

    /** (Re)write the minimal leaf kit's two documents on disk. */
    private void writeKit(String introBody, String otherBody) throws Exception {
        Path docs = kitDir.resolve("documents");
        Files.createDirectories(docs);
        Files.writeString(kitDir.resolve("kit.yaml"),
                "name: locktest-kit\n"
                        + "description: kit-lock skip probe\n"
                        + "version: \"1.0\"\n"
                        + "hasEncryptedSecrets: false\n");
        Files.writeString(docs.resolve("intro.md"), introBody);
        Files.writeString(docs.resolve("other.md"), otherBody);
    }

    private KitOperationResultDto apply() {
        KitImportRequestDto req = new KitImportRequestDto();
        req.setProjectId(PROJECT);
        req.setMode(KitImportMode.APPLY);
        KitInheritDto src = new KitInheritDto();
        src.setUrl(kitDir.toUri().toString());
        req.setSource(src);
        return kitService.apply(TENANT, req, USERNAME, SettingWriteOrigin.USER);
    }

    private String content(String path) {
        DocumentDocument doc = documentService.findByPath(TENANT, PROJECT, path).orElseThrow();
        return documentService.readContent(doc);
    }

    @Test
    void kitApply_skipsKitLockedDoc_butStillUpdatesUnlockedDocs() throws Exception {
        // ── v1: create both docs via kit-apply ──
        writeKit("V1 INTRO", "V1 OTHER");
        KitOperationResultDto first = apply();
        assertThat(content("intro.md")).isEqualTo("V1 INTRO");
        assertThat(content("other.md")).isEqualTo("V1 OTHER");
        assertThat(first.getDocumentsSkipped())
                .as("nothing is locked yet — first apply skips nothing")
                .doesNotContain("intro.md");

        // ── KIT-lock intro.md only ──
        DocumentDocument intro = documentService.findByPath(TENANT, PROJECT, "intro.md").orElseThrow();
        documentService.setLockedFor(intro.getId(), List.of(WriterRole.KIT), WriteActor.SYSTEM);

        // ── v2: both docs changed on disk; re-apply ──
        writeKit("V2 INTRO CHANGED", "V2 OTHER CHANGED");
        KitOperationResultDto second = apply();

        // The KIT-locked doc is skipped and its content is untouched …
        assertThat(second.getDocumentsSkipped())
                .as("a KIT-locked doc must land in documentsSkipped")
                .contains("intro.md");
        assertThat(content("intro.md"))
                .as("the KIT-locked doc must keep its old content")
                .isEqualTo("V1 INTRO");

        // … while the rest of the import proceeds (import not aborted).
        assertThat(content("other.md"))
                .as("the unlocked doc must still be updated — the lock skips one file, not the import")
                .isEqualTo("V2 OTHER CHANGED");
    }
}
