package de.mhus.vance.aitest;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import de.mhus.vance.api.documents.WriterRole;
import de.mhus.vance.brain.VanceBrainApplication;
import de.mhus.vance.brain.tools.document.DocLockAddTool;
import de.mhus.vance.brain.tools.document.DocLockRemoveTool;
import de.mhus.vance.brain.tools.document.DocLockSetTool;
import de.mhus.vance.shared.document.DocumentDocument;
import de.mhus.vance.shared.document.DocumentService;
import de.mhus.vance.shared.permission.WriteActor;
import de.mhus.vance.toolpack.ToolInvocationContext;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;

/**
 * Deterministic (no-LLM) enforcement probe for the document soft-lock
 * ({@code lockedFor}). The happy path — writing an unlocked document — is
 * covered everywhere; this test exercises the <b>rejection</b> paths across
 * all three write surfaces the spec names ({@code specification/public/document-lock.md}):
 *
 * <ol>
 *   <li><b>Service / LLM-write</b> — {@link DocumentService#update} funnels
 *       through {@code requireWriteAllowed} and throws
 *       {@link DocumentService.DocumentLockedException} when the writer's role
 *       is in {@code lockedFor}. This is the same funnel {@code doc_write}
 *       reaches via the buffer.</li>
 *   <li><b>Lock-management tools</b> — {@code doc_lock_set/add/remove}
 *       round-trip the set.</li>
 *   <li><b>REST</b> — {@code PUT /documents/{id}/content} on a locked doc
 *       maps to HTTP <b>409</b> {@code document_locked}.</li>
 * </ol>
 *
 * <p>Also pins the <b>per-role independence</b> the spec is explicit about:
 * an {@code AI} lock must NOT block a {@code USER} write and vice-versa.
 *
 * <p>No foot subprocess, no LLM — direct Spring beans + REST, like
 * the other REST probes.
 */
@SpringBootTest(
        classes = VanceBrainApplication.class,
        webEnvironment = SpringBootTest.WebEnvironment.DEFINED_PORT)
@ActiveProfiles("aitest")
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@Tag("it")
class DocumentLockEnforcementE2ETest {

    private static final String TENANT = "acme";
    private static final String PROJECT = "instant-hole-doclock";
    private static final String USERNAME = "wile.coyote";
    private static final String PASSWORD = "acme-rocket";

    @Autowired private DocumentService documentService;
    @Autowired private de.mhus.vance.shared.project.ProjectService projectService;
    @Autowired private DocLockSetTool lockSetTool;
    @Autowired private DocLockAddTool lockAddTool;
    @Autowired private DocLockRemoveTool lockRemoveTool;

    @Value("${server.port}")
    int serverPort;

    private final ObjectMapper json = JsonMapper.builder().build();
    private final HttpClient http = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(5))
            .build();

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
            projectService.create(TENANT, PROJECT, "document-lock probe", null, null);
        }
    }

    private ToolInvocationContext ctx() {
        return new ToolInvocationContext(TENANT, PROJECT, null, null, USERNAME);
    }

    /** AI-writer identity ({@code _tool} → role AI). */
    private static DocumentService.WriterIdentity aiIdentity() {
        return DocumentService.TOOL_IDENTITY;
    }

    /** USER-writer identity (any non-{@code _tool}/{@code _kit} editorId → role USER). */
    private static DocumentService.WriterIdentity userIdentity() {
        return DocumentService.WriterIdentity.of("editor-wile-1", USERNAME, "Wile E. Coyote");
    }

    private String content(String id) {
        return documentService.readContent(documentService.findById(id).orElseThrow());
    }

    // ── Surface 1: service / LLM-write funnel ──────────────────────────────

    @Test
    void aiLockedDoc_aiWrite_throwsDocumentLocked_contentUnchanged() {
        DocumentDocument doc = documentService.createText(
                TENANT, PROJECT, "lock/ai-blocked.md", "AI blocked", List.of(),
                "ORIGINAL", USERNAME, WriteActor.SYSTEM);
        documentService.setLockedFor(doc.getId(), List.of(WriterRole.AI), WriteActor.SYSTEM);

        // The 6-arg update uses TOOL_IDENTITY internally → role AI → blocked.
        assertThatThrownBy(() -> documentService.update(
                doc.getId(), null, null, "AI EDIT", null, WriteActor.SYSTEM))
                .isInstanceOf(DocumentService.DocumentLockedException.class)
                .satisfies(t -> {
                    var ex = (DocumentService.DocumentLockedException) t;
                    assertThat(ex.getBlockedRole()).isEqualTo(WriterRole.AI);
                    assertThat(ex.getLockedFor()).contains(WriterRole.AI);
                });

        assertThat(content(doc.getId()))
                .as("a blocked write must not mutate the document")
                .isEqualTo("ORIGINAL");
    }

    @Test
    void aiLock_doesNotBlockUserWrite() {
        DocumentDocument doc = documentService.createText(
                TENANT, PROJECT, "lock/ai-only.md", "AI only", List.of(),
                "ORIGINAL", USERNAME, WriteActor.SYSTEM);
        documentService.setLockedFor(doc.getId(), List.of(WriterRole.AI), WriteActor.SYSTEM);

        // Full overload with an explicit USER identity — AI-lock is per-role,
        // it must NOT block a USER write.
        documentService.update(doc.getId(), null, null, "USER EDIT", null,
                null, null, null, null, userIdentity(), WriteActor.SYSTEM);

        assertThat(content(doc.getId()))
                .as("AI lock must leave USER writes through")
                .isEqualTo("USER EDIT");
    }

    @Test
    void userLock_blocksUserWrite_butNotAiWrite() {
        DocumentDocument doc = documentService.createText(
                TENANT, PROJECT, "lock/user-only.md", "USER only", List.of(),
                "ORIGINAL", USERNAME, WriteActor.SYSTEM);
        documentService.setLockedFor(doc.getId(), List.of(WriterRole.USER), WriteActor.SYSTEM);

        assertThatThrownBy(() -> documentService.update(
                doc.getId(), null, null, "USER EDIT", null,
                null, null, null, null, userIdentity(), WriteActor.SYSTEM))
                .isInstanceOf(DocumentService.DocumentLockedException.class);

        // AI write (TOOL_IDENTITY) is a different role → allowed.
        documentService.update(doc.getId(), null, null, "AI EDIT", null,
                null, null, null, null, aiIdentity(), WriteActor.SYSTEM);
        assertThat(content(doc.getId()))
                .as("USER lock must leave AI writes through")
                .isEqualTo("AI EDIT");
    }

    // ── Surface 2: lock-management tools ───────────────────────────────────

    @Test
    void lockTools_setAddRemove_roundTrip() {
        DocumentDocument doc = documentService.createText(
                TENANT, PROJECT, "lock/tools.md", "Tool locks", List.of(),
                "x", USERNAME, WriteActor.SYSTEM);

        lockSetTool.invoke(Map.of("documentId", doc.getId(),
                "lockedFor", List.of("AI")), ctx());
        assertThat(lockedFor(doc.getId())).containsExactly(WriterRole.AI);

        lockAddTool.invoke(Map.of("documentId", doc.getId(), "role", "USER"), ctx());
        assertThat(lockedFor(doc.getId()))
                .containsExactlyInAnyOrder(WriterRole.AI, WriterRole.USER);

        lockRemoveTool.invoke(Map.of("documentId", doc.getId(), "role", "AI"), ctx());
        assertThat(lockedFor(doc.getId())).containsExactly(WriterRole.USER);

        lockSetTool.invoke(Map.of("documentId", doc.getId(),
                "lockedFor", List.of()), ctx());
        assertThat(lockedFor(doc.getId()))
                .as("empty array clears the lock")
                .isEmpty();
    }

    private java.util.Set<WriterRole> lockedFor(String id) {
        var lf = documentService.findById(id).orElseThrow().getLockedFor();
        return lf == null ? java.util.Set.of() : java.util.Set.copyOf(lf);
    }

    // ── Surface 3: REST content-write → 409 ────────────────────────────────

    @Test
    void rest_putContent_onFullyLockedDoc_returns409_documentLocked() throws Exception {
        DocumentDocument doc = documentService.createText(
                TENANT, PROJECT, "lock/rest.md", "REST lock", List.of(),
                "original", USERNAME, WriteActor.SYSTEM);
        String baseUrl = "http://localhost:" + serverPort;
        String jwt = new BrainAuthClient(baseUrl, TENANT, USERNAME, PASSWORD).mint();

        // Lock ALL three roles so any inbound writer-role is blocked.
        int patch = patchLock(baseUrl, doc.getId(), jwt, List.of("AI", "USER", "KIT"));
        assertThat(patch).as("PATCH lock should return 200").isEqualTo(200);

        HttpResponse<String> locked = putContent(baseUrl, doc.getId(), jwt, "hacked");
        assertThat(locked.statusCode())
                .as("content write on a locked doc must be 409")
                .isEqualTo(409);
        Map<String, Object> body = parse(locked.body());
        assertThat(body).containsEntry("error", "document_locked");
        assertThat(body).containsKey("blockedRole");
        assertThat(content(doc.getId()))
                .as("the rejected REST write must not have mutated content")
                .isEqualTo("original");

        // Clearing the lock reopens the document.
        assertThat(patchLock(baseUrl, doc.getId(), jwt, List.of())).isEqualTo(200);
        HttpResponse<String> ok = putContent(baseUrl, doc.getId(), jwt, "cleared-write");
        assertThat(ok.statusCode())
                .as("after clearing the lock the write must succeed")
                .isEqualTo(200);
        assertThat(content(doc.getId())).isEqualTo("cleared-write");
    }

    private int patchLock(String baseUrl, String id, String jwt, List<String> roles) throws Exception {
        String body = json.writeValueAsString(Map.of("lockedFor", roles));
        HttpResponse<String> r = http.send(
                HttpRequest.newBuilder(URI.create(
                                baseUrl + "/brain/" + TENANT + "/documents/" + id + "/lock"))
                        .header("Authorization", "Bearer " + jwt)
                        .header("Content-Type", "application/json")
                        .method("PATCH", HttpRequest.BodyPublishers.ofString(body))
                        .build(),
                HttpResponse.BodyHandlers.ofString());
        return r.statusCode();
    }

    private HttpResponse<String> putContent(String baseUrl, String id, String jwt, String content)
            throws Exception {
        return http.send(
                HttpRequest.newBuilder(URI.create(
                                baseUrl + "/brain/" + TENANT + "/documents/" + id + "/content"))
                        .header("Authorization", "Bearer " + jwt)
                        .header("Content-Type", "text/markdown")
                        .PUT(HttpRequest.BodyPublishers.ofString(content))
                        .build(),
                HttpResponse.BodyHandlers.ofString());
    }

    @SuppressWarnings("unchecked")
    private Map<String, Object> parse(String body) {
        return json.readValue(body, Map.class);
    }
}
