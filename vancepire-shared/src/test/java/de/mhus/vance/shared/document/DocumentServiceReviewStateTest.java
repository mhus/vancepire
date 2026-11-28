package de.mhus.vance.shared.document;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.mongodb.client.result.UpdateResult;
import de.mhus.vance.api.documents.ReviewDecision;
import de.mhus.vance.api.documents.ReviewState;
import de.mhus.vance.shared.permission.WriteActor;
import de.mhus.vance.shared.settings.SettingService;
import de.mhus.vance.shared.storage.StorageService;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.util.Date;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.core.io.support.ResourcePatternResolver;
import org.springframework.data.mongodb.core.MongoTemplate;
import org.springframework.data.mongodb.core.query.Query;
import org.springframework.data.mongodb.core.query.Update;
import org.springframework.test.util.ReflectionTestUtils;

/**
 * The service half of {@code specification/public/document-review.md} §5: which write paths
 * move {@link ReviewState} and which leave it alone. The transition table itself
 * is pinned in {@link DocumentReviewPolicyTest}.
 */
class DocumentServiceReviewStateTest {

    private static final DocumentService.WriterIdentity PERSON =
            DocumentService.WriterIdentity.of("editor-1", "mike", "Mike");

    private DocumentRepository repository;
    private StorageService storageService;
    private MongoTemplate mongoTemplate;
    private DocumentArchiveService archiveService;
    private DocumentService service;

    @BeforeEach
    void setUp() throws IOException {
        repository = mock(DocumentRepository.class);
        storageService = mock(StorageService.class);
        mongoTemplate = mock(MongoTemplate.class);
        archiveService = mock(DocumentArchiveService.class);
        DocumentHeaderParser headerParser = mock(DocumentHeaderParser.class);
        SettingService settingService = mock(SettingService.class);
        when(headerParser.parse(any(), any())).thenReturn(Optional.empty());
        when(headerParser.parseStream(any(), any())).thenReturn(Optional.empty());
        when(storageService.store(any(), any(), any(), anyLong())).thenAnswer(inv -> {
            java.io.InputStream stream = inv.getArgument(2);
            long size = stream.readAllBytes().length;
            return new StorageService.StorageInfo("blob-" + java.util.UUID.randomUUID(), size, new Date(), null, null);
        });
        when(repository.save(any(DocumentDocument.class))).thenAnswer(inv -> inv.getArgument(0));
        when(settingService.getBooleanValueCascade(
                        anyString(), anyString(), any(), eq(DocumentService.SETTING_ARCHIVE_ENABLED), anyBoolean()))
                .thenReturn(false);
        service = new DocumentService(
                repository,
                storageService,
                mongoTemplate,
                mock(ResourcePatternResolver.class),
                headerParser,
                archiveService,
                settingService,
                DocTestSupport.permissionProvider());
        ReflectionTestUtils.setField(service, "inlineThreshold", 40960);
        ReflectionTestUtils.setField(service, "compressionEnabled", false);
        ReflectionTestUtils.setField(service, "compressionThreshold", 1000);
        ReflectionTestUtils.setField(service, "archiveEnabledDefault", false);
        ReflectionTestUtils.setField(service, "archiveMinIntervalSecondsDefault", 600L);
    }

    @Test
    void create_withoutIdentity_isAnAiWrite() {
        DocumentDocument saved = create(null);

        assertThat(saved.getReviewState()).isEqualTo(ReviewState.AI_EDITED);
    }

    @Test
    void create_byPerson_isHuman() {
        assertThat(create(PERSON).getReviewState()).isEqualTo(ReviewState.HUMAN);
    }

    @Test
    void create_byKit_isUnknown() {
        assertThat(create(DocumentService.KIT_IDENTITY).getReviewState()).isEqualTo(ReviewState.UNKNOWN);
    }

    @Test
    void create_withExplicitInitialState_winsOverTheIdentity() {
        DocumentDocument saved = service.create(
                "acme",
                "wiki",
                "notes/a.md",
                "A",
                List.of(),
                "text/markdown",
                new ByteArrayInputStream("hello".getBytes()),
                "mike",
                null,
                null,
                PERSON,
                ReviewState.UNKNOWN,
                WriteActor.SYSTEM);

        assertThat(saved.getReviewState()).isEqualTo(ReviewState.UNKNOWN);
    }

    @Test
    void update_contentByAi_dropsApproval() {
        DocumentDocument doc = approvedDoc();
        when(repository.findById("doc-1")).thenReturn(Optional.of(doc));

        DocumentDocument saved = service.update(
                "doc-1",
                null,
                null,
                "changed",
                null,
                null,
                null,
                null,
                null,
                DocumentService.TOOL_IDENTITY,
                WriteActor.SYSTEM);

        assertThat(saved.getReviewState()).isEqualTo(ReviewState.AI_EDITED);
    }

    @Test
    void update_contentByPerson_dropsApprovalToHuman() {
        DocumentDocument doc = approvedDoc();
        when(repository.findById("doc-1")).thenReturn(Optional.of(doc));

        DocumentDocument saved =
                service.update("doc-1", null, null, "changed", null, null, null, null, null, PERSON, WriteActor.SYSTEM);

        assertThat(saved.getReviewState()).isEqualTo(ReviewState.HUMAN);
    }

    @Test
    void update_titleByAi_counts() {
        DocumentDocument doc = approvedDoc();
        when(repository.findById("doc-1")).thenReturn(Optional.of(doc));

        DocumentDocument saved = service.update(
                "doc-1",
                "New title",
                null,
                null,
                null,
                null,
                null,
                null,
                null,
                DocumentService.TOOL_IDENTITY,
                WriteActor.SYSTEM);

        assertThat(saved.getReviewState()).isEqualTo(ReviewState.AI_EDITED);
    }

    @Test
    void update_sameTitle_doesNotCount() {
        DocumentDocument doc = approvedDoc();
        doc.setTitle("Same");
        when(repository.findById("doc-1")).thenReturn(Optional.of(doc));

        DocumentDocument saved = service.update(
                "doc-1",
                "Same",
                null,
                null,
                null,
                null,
                null,
                null,
                null,
                DocumentService.TOOL_IDENTITY,
                WriteActor.SYSTEM);

        assertThat(saved.getReviewState()).isEqualTo(ReviewState.APPROVED);
    }

    @Test
    void update_tagsOnly_doesNotCount() {
        DocumentDocument doc = approvedDoc();
        when(repository.findById("doc-1")).thenReturn(Optional.of(doc));

        DocumentDocument saved = service.update(
                "doc-1",
                null,
                List.of("x"),
                null,
                null,
                null,
                null,
                null,
                null,
                DocumentService.TOOL_IDENTITY,
                WriteActor.SYSTEM);

        assertThat(saved.getReviewState()).isEqualTo(ReviewState.APPROVED);
    }

    @Test
    void update_moveOnly_doesNotCount() {
        DocumentDocument doc = approvedDoc();
        when(repository.findById("doc-1")).thenReturn(Optional.of(doc));
        when(repository.existsByTenantIdAndProjectIdAndPath(any(), any(), any()))
                .thenReturn(false);

        DocumentDocument saved = service.update(
                "doc-1",
                null,
                null,
                null,
                "notes/moved.md",
                null,
                null,
                null,
                null,
                DocumentService.TOOL_IDENTITY,
                WriteActor.SYSTEM);

        assertThat(saved.getReviewState()).isEqualTo(ReviewState.APPROVED);
    }

    @Test
    void legacyDocumentWithoutState_readsAsUnknown() {
        assertThat(new DocumentDocument().effectiveReviewState()).isEqualTo(ReviewState.UNKNOWN);
    }

    @Test
    void update_contentByPerson_onLegacyDocument_staysUnknown() {
        DocumentDocument doc = approvedDoc();
        doc.setReviewState(null);
        when(repository.findById("doc-1")).thenReturn(Optional.of(doc));

        DocumentDocument saved =
                service.update("doc-1", null, null, "changed", null, null, null, null, null, PERSON, WriteActor.SYSTEM);

        assertThat(saved.getReviewState()).isEqualTo(ReviewState.UNKNOWN);
    }

    // ─── restoring an archived version ───────────────────────────────

    private DocumentArchiveDocument archiveIn(ReviewState state) {
        DocumentArchiveDocument archive = DocumentArchiveDocument.builder()
                .id("arch-1")
                .lineageId("lin-1")
                .reviewState(state)
                .build();
        when(archiveService.findById("arch-1")).thenReturn(Optional.of(archive));
        when(archiveService.restore(archive))
                .thenReturn(new DocumentArchiveService.RestorePayload(
                        "storage-restored", false, 3L, "text/markdown", "Old", List.of()));
        return archive;
    }

    private DocumentDocument liveDocInLineage(ReviewState state) {
        DocumentDocument doc = approvedDoc();
        doc.setLineageId("lin-1");
        doc.setReviewState(state);
        when(repository.findById("doc-1")).thenReturn(Optional.of(doc));
        return doc;
    }

    @Test
    void restoreArchive_givesTheContentBackTheOriginItHad() {
        for (ReviewState[] pair : new ReviewState[][] {
            {ReviewState.AI_EDITED, ReviewState.AI_EDITED},
            {ReviewState.HUMAN, ReviewState.HUMAN},
            {ReviewState.UNKNOWN, ReviewState.UNKNOWN},
            // An approval belonged to that version, it is not carried back.
            {ReviewState.APPROVED, ReviewState.HUMAN},
            {ReviewState.REVIEW_REQUESTED, ReviewState.AI_EDITED},
            {ReviewState.REJECTED, ReviewState.AI_EDITED},
        }) {
            liveDocInLineage(ReviewState.APPROVED);
            archiveIn(pair[0]);

            DocumentDocument saved = service.restoreArchive("doc-1", "arch-1", WriteActor.SYSTEM);

            assertThat(saved.getReviewState()).as("archived %s", pair[0]).isEqualTo(pair[1]);
        }
    }

    @Test
    void restoreArchive_fromAnArchiveWithoutAState_isUnknown() {
        liveDocInLineage(ReviewState.HUMAN);
        archiveIn(null);

        assertThat(service.restoreArchive("doc-1", "arch-1", WriteActor.SYSTEM).getReviewState())
                .isEqualTo(ReviewState.UNKNOWN);
    }

    @Test
    void restoreArchive_archivesTheLiveVersionWithItsOwnStateFirst() {
        DocumentDocument live = liveDocInLineage(ReviewState.AI_EDITED);
        archiveIn(ReviewState.HUMAN);

        service.restoreArchive("doc-1", "arch-1", WriteActor.SYSTEM);

        // archiveCurrent runs on the live row before it is overwritten, so the
        // version being replaced keeps the state it had.
        verify(archiveService).archiveCurrent(live);
    }

    @Test
    void restoreArchiveToNewDocument_startsWithTheArchivedOrigin() throws IOException {
        liveDocInLineage(ReviewState.HUMAN);
        DocumentArchiveDocument archive = archiveIn(ReviewState.AI_EDITED);
        when(archiveService.loadContent(archive)).thenReturn(new ByteArrayInputStream("old".getBytes()));

        DocumentDocument created =
                service.restoreArchiveToNewDocument("doc-1", "arch-1", "notes/old-copy.md", WriteActor.SYSTEM);

        assertThat(created.getReviewState()).isEqualTo(ReviewState.AI_EDITED);
    }

    // ─── kind ────────────────────────────────────────────────────────

    private String reviewStateWrittenBySetKind() {
        ArgumentCaptor<Update> update = ArgumentCaptor.forClass(Update.class);
        verify(mongoTemplate).updateFirst(any(Query.class), update.capture(), eq(DocumentDocument.class));
        org.bson.Document set =
                (org.bson.Document) update.getValue().getUpdateObject().get("$set");
        Object state = set.get("reviewState");
        return state == null ? null : state.toString();
    }

    @Test
    void setKind_byAnAgent_onAnApprovedDocument_dropsTheApproval() {
        DocumentDocument doc = approvedDoc();
        doc.setKind("text");
        when(repository.findById("doc-1")).thenReturn(Optional.of(doc));

        service.setKind("doc-1", "sheet", WriteActor.SYSTEM);

        assertThat(reviewStateWrittenBySetKind()).isEqualTo("AI_EDITED");
    }

    @Test
    void setKind_byAPerson_onAnApprovedDocument_makesItHuman() {
        DocumentDocument doc = approvedDoc();
        doc.setKind("text");
        when(repository.findById("doc-1")).thenReturn(Optional.of(doc));

        service.setKind("doc-1", "sheet", PERSON, WriteActor.SYSTEM);

        assertThat(reviewStateWrittenBySetKind()).isEqualTo("HUMAN");
    }

    @Test
    void setKind_sameKind_movesNothing() {
        DocumentDocument doc = approvedDoc();
        doc.setKind("sheet");
        when(repository.findById("doc-1")).thenReturn(Optional.of(doc));

        service.setKind("doc-1", "sheet", WriteActor.SYSTEM);

        assertThat(reviewStateWrittenBySetKind()).isNull();
    }

    // ─── review decisions ────────────────────────────────────────────

    /** SHA-256 of "hello". */
    private static final String HELLO_SHA256 = "2cf24dba5fb0a30e26e83b2ac5b9e29e1b161e5c1fa7425e73043362938b9824";

    private DocumentDocument aiEditedDocWithContent() throws IOException {
        DocumentDocument doc = approvedDoc();
        doc.setReviewState(ReviewState.AI_EDITED);
        when(repository.findById("doc-1")).thenReturn(Optional.of(doc));
        when(storageService.load("storage-1")).thenReturn(new ByteArrayInputStream("hello".getBytes()));
        return doc;
    }

    private void matchOneDocument() {
        when(mongoTemplate.updateFirst(any(Query.class), any(Update.class), eq(DocumentDocument.class)))
                .thenReturn(UpdateResult.acknowledged(1L, 1L, null));
    }

    @Test
    void decideReview_approve_recordsTheDecisionBoundToTheContent() throws IOException {
        DocumentDocument doc = aiEditedDocWithContent();
        matchOneDocument();

        DocumentDocument saved =
                service.decideReview("doc-1", ReviewDecision.APPROVE, "  looks good  ", PERSON, WriteActor.SYSTEM);

        assertThat(saved.getReviewState()).isEqualTo(ReviewState.APPROVED);
        assertThat(saved.getReview().getBy()).isEqualTo("mike");
        assertThat(saved.getReview().getContentHash()).isEqualTo(HELLO_SHA256);
        assertThat(saved.getReview().getComment()).isEqualTo("looks good");
        assertThat(saved.getReview().getAt()).isNotNull();
        assertThat(doc.getReviewState()).isEqualTo(ReviewState.APPROVED);
    }

    @Test
    void decideReview_reject_movesToRejected() throws IOException {
        aiEditedDocWithContent();
        matchOneDocument();

        DocumentDocument saved = service.decideReview("doc-1", ReviewDecision.REJECT, null, PERSON, WriteActor.SYSTEM);

        assertThat(saved.getReviewState()).isEqualTo(ReviewState.REJECTED);
        assertThat(saved.getReview().getComment()).isNull();
    }

    @Test
    void decideReview_blankComment_isNotStored() throws IOException {
        aiEditedDocWithContent();
        matchOneDocument();

        DocumentDocument saved =
                service.decideReview("doc-1", ReviewDecision.APPROVE, "   ", PERSON, WriteActor.SYSTEM);

        assertThat(saved.getReview().getComment()).isNull();
    }

    @Test
    void decideReview_byAnAi_isRefused_andWritesNothing() throws IOException {
        aiEditedDocWithContent();

        assertThatThrownBy(() -> service.decideReview(
                        "doc-1", ReviewDecision.APPROVE, null, DocumentService.TOOL_IDENTITY, WriteActor.SYSTEM))
                .isInstanceOf(DocumentService.ReviewDeniedException.class);
        verify(mongoTemplate, never()).updateFirst(any(Query.class), any(Update.class), eq(DocumentDocument.class));
    }

    @Test
    void decideReview_byAKit_isRefused() throws IOException {
        aiEditedDocWithContent();

        assertThatThrownBy(() -> service.decideReview(
                        "doc-1", ReviewDecision.APPROVE, null, DocumentService.KIT_IDENTITY, WriteActor.SYSTEM))
                .isInstanceOf(DocumentService.ReviewDeniedException.class);
    }

    @Test
    void decideReview_whenTheContentChangedMeanwhile_isNotRecorded() throws IOException {
        DocumentDocument doc = aiEditedDocWithContent();
        when(mongoTemplate.updateFirst(any(Query.class), any(Update.class), eq(DocumentDocument.class)))
                .thenReturn(UpdateResult.acknowledged(0L, 0L, null));

        assertThatThrownBy(() -> service.decideReview("doc-1", ReviewDecision.APPROVE, null, PERSON, WriteActor.SYSTEM))
                .isInstanceOf(DocumentService.ReviewContentChangedException.class);
        assertThat(doc.getReviewState()).isEqualTo(ReviewState.AI_EDITED);
    }

    @Test
    void decideReview_withAnExpectedHash_refusesContentThatIsNotTheExpectedOne() throws IOException {
        aiEditedDocWithContent();

        assertThatThrownBy(() -> service.decideReview(
                        "doc-1", ReviewDecision.APPROVE, null, PERSON, WriteActor.SYSTEM, "not-the-hash"))
                .isInstanceOf(DocumentService.ReviewContentChangedException.class);
        verify(mongoTemplate, never()).updateFirst(any(Query.class), any(Update.class), eq(DocumentDocument.class));
    }

    @Test
    void decideReview_unknownDocument_isAnIllegalArgument() {
        when(repository.findById("nope")).thenReturn(Optional.empty());

        assertThatThrownBy(() -> service.decideReview("nope", ReviewDecision.APPROVE, null, PERSON, WriteActor.SYSTEM))
                .isInstanceOf(IllegalArgumentException.class);
    }

    private DocumentDocument create(DocumentService.WriterIdentity identity) {
        if (identity == null) {
            return service.create(
                    "acme",
                    "wiki",
                    "notes/a.md",
                    "A",
                    List.of(),
                    "text/markdown",
                    new ByteArrayInputStream("hello".getBytes()),
                    "mike",
                    WriteActor.SYSTEM);
        }
        return service.create(
                "acme",
                "wiki",
                "notes/a.md",
                "A",
                List.of(),
                "text/markdown",
                new ByteArrayInputStream("hello".getBytes()),
                "mike",
                null,
                null,
                identity,
                WriteActor.SYSTEM);
    }

    private DocumentDocument approvedDoc() {
        DocumentDocument doc = new DocumentDocument();
        doc.setId("doc-1");
        doc.setTenantId("acme");
        doc.setProjectId("wiki");
        doc.setPath("notes/keep.md");
        doc.setName("keep.md");
        doc.setSize(5);
        doc.setMimeType("text/markdown");
        doc.setStorageId("storage-1");
        doc.setLineageId(java.util.UUID.randomUUID().toString());
        doc.setReviewState(ReviewState.APPROVED);
        return doc;
    }
}
