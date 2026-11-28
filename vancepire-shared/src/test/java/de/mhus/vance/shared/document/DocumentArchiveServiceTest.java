package de.mhus.vance.shared.document;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import de.mhus.vance.shared.storage.StorageService;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

/**
 * Unit tests for {@link DocumentArchiveService} — archive-on-write moves the
 * storage pointer (no copy), restore duplicates the blob, delete drops the
 * exclusively owned blob, and lineage-wide wipe takes everything with it.
 */
class DocumentArchiveServiceTest {

    private DocumentArchiveRepository repository;
    private StorageService storageService;
    private org.springframework.data.mongodb.core.MongoTemplate mongoTemplate;
    private DocumentArchiveService service;

    @BeforeEach
    void setUp() {
        repository = mock(DocumentArchiveRepository.class);
        storageService = mock(StorageService.class);
        mongoTemplate = mock(org.springframework.data.mongodb.core.MongoTemplate.class);
        service = new DocumentArchiveService(repository, storageService, mongoTemplate);
        when(repository.save(any(DocumentArchiveDocument.class))).thenAnswer(inv -> {
            DocumentArchiveDocument a = inv.getArgument(0);
            if (a.getId() == null) a.setId("arc-" + System.nanoTime());
            return a;
        });
    }

    // ──── archiveCurrent ───────────────────────────────────────────────

    @Test
    void archiveCurrent_storageBacked_movesPointerAndClearsLiveStorageId() {
        DocumentDocument doc = baseDoc().storageId("blob-1").size(1024).build();
        doc.setId("doc-1");
        doc.setLineageId("lin-1");

        DocumentArchiveDocument saved = service.archiveCurrent(doc);

        // Storage pointer landed on archive entry.
        assertThat(saved.getStorageId()).isEqualTo("blob-1");
        assertThat(saved.getLineageId()).isEqualTo("lin-1");
        assertThat(saved.getOriginalDocumentId()).isEqualTo("doc-1");
        assertThat(saved.getArchivedAt()).isNotNull();

        // Live document's pointer was cleared — caller cannot delete the
        // blob through StorageService now (would orphan the archive).
        assertThat(doc.getStorageId()).isNull();

        // No copy operation happened.
        verify(storageService, never()).duplicate(anyString(), anyString());
    }

    @Test
    void archiveCurrent_recordsTheReviewStateOfTheVersion() {
        DocumentDocument doc = baseDoc().storageId("blob-r").size(10).build();
        doc.setId("doc-r");
        doc.setLineageId("lin-r");
        doc.setReviewState(de.mhus.vance.api.documents.ReviewState.AI_EDITED);

        assertThat(service.archiveCurrent(doc).getReviewState())
                .isEqualTo(de.mhus.vance.api.documents.ReviewState.AI_EDITED);
    }

    @Test
    void archiveCurrent_aLegacyDocumentIsRecordedAsUnknown() {
        DocumentDocument doc = baseDoc().storageId("blob-l").size(10).build();
        doc.setId("doc-l");
        doc.setLineageId("lin-l");

        assertThat(service.archiveCurrent(doc).getReviewState())
                .isEqualTo(de.mhus.vance.api.documents.ReviewState.UNKNOWN);
    }

    @Test
    void archiveSnapshot_recordsTheReviewStateOfTheVersion() {
        DocumentDocument doc = baseDoc().storageId("blob-s").size(10).build();
        doc.setId("doc-s");
        doc.setLineageId("lin-s");
        doc.setReviewState(de.mhus.vance.api.documents.ReviewState.HUMAN);
        when(storageService.duplicate("blob-s", "t1")).thenReturn("blob-s-copy");

        assertThat(service.archiveSnapshot(doc).getReviewState())
                .isEqualTo(de.mhus.vance.api.documents.ReviewState.HUMAN);
    }

    @Test
    void archiveCurrent_rejectsTransientDocument() {
        DocumentDocument doc = baseDoc().storageId("blob-x").build();
        doc.setLineageId("lin-x");
        // id stays null

        assertThatThrownBy(() -> service.archiveCurrent(doc))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("transient");
    }

    @Test
    void archiveCurrent_rejectsDocumentWithoutLineage() {
        DocumentDocument doc = baseDoc().storageId("blob-x").build();
        doc.setId("doc-3");
        doc.setLineageId("");

        assertThatThrownBy(() -> service.archiveCurrent(doc))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("lineageId");
    }

    @Test
    void archiveCurrent_carriesNotesIntoArchive() {
        DocumentDocument doc = baseDoc().storageId("blob-n").size(100).build();
        doc.setId("doc-n");
        doc.setLineageId("lin-n");
        java.util.Map<String, DocumentNote> notes = new java.util.LinkedHashMap<>();
        notes.put(
                "n-1",
                DocumentNote.builder()
                        .id("n-1")
                        .text("note 1")
                        .userId("alice")
                        .done(false)
                        .createdAt(java.time.Instant.parse("2026-06-19T10:00:00Z"))
                        .updatedAt(java.time.Instant.parse("2026-06-19T10:00:00Z"))
                        .build());
        notes.put(
                "n-2",
                DocumentNote.builder()
                        .id("n-2")
                        .text("done")
                        .userId("bob")
                        .done(true)
                        .createdAt(java.time.Instant.parse("2026-06-19T10:01:00Z"))
                        .updatedAt(java.time.Instant.parse("2026-06-19T10:02:00Z"))
                        .build());
        doc.setNotes(notes);

        DocumentArchiveDocument saved = service.archiveCurrent(doc);

        // Notes copied (not shared — defensive copy) into the archive entry.
        assertThat(saved.getNotes()).containsOnlyKeys("n-1", "n-2");
        assertThat(saved.getNotes().get("n-1").getText()).isEqualTo("note 1");
        assertThat(saved.getNotes().get("n-2").isDone()).isTrue();
        assertThat(saved.getNotes()).isNotSameAs(doc.getNotes());
    }

    // ──── archiveSnapshot ──────────────────────────────────────────────

    @Test
    void archiveSnapshot_storageBacked_duplicatesBlobAndKeepsLivePointer() {
        DocumentDocument doc = baseDoc().storageId("blob-1").size(1024).build();
        doc.setId("doc-1");
        doc.setLineageId("lin-1");
        when(storageService.duplicate("blob-1", "t1")).thenReturn("blob-copy");

        DocumentArchiveDocument saved = service.archiveSnapshot(doc);

        // Archive got a fresh copy of the blob…
        assertThat(saved.getStorageId()).isEqualTo("blob-copy");
        assertThat(saved.getLineageId()).isEqualTo("lin-1");
        assertThat(saved.getOriginalDocumentId()).isEqualTo("doc-1");
        // …and the live document keeps its own original blob (no pointer-move).
        assertThat(doc.getStorageId()).isEqualTo("blob-1");
        verify(storageService, times(1)).duplicate("blob-1", "t1");
    }

    @Test
    void archiveSnapshot_duplicateFailure_propagates() {
        DocumentDocument doc = baseDoc().storageId("blob-x").size(10).build();
        doc.setId("doc-x");
        doc.setLineageId("lin-x");
        when(storageService.duplicate("blob-x", "t1")).thenReturn(null);

        assertThatThrownBy(() -> service.archiveSnapshot(doc))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("duplicate");
        verify(repository, never()).save(any(DocumentArchiveDocument.class));
    }

    @Test
    void archiveSnapshot_rejectsDocumentWithoutLineage() {
        DocumentDocument doc = baseDoc().storageId("blob-x").build();
        doc.setId("doc-3");
        doc.setLineageId("");

        assertThatThrownBy(() -> service.archiveSnapshot(doc))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("lineageId");
    }

    // ──── restore ───────────────────────────────────────────────────────

    @Test
    void restore_storageBackedArchive_duplicatesBlob() {
        DocumentArchiveDocument archive = DocumentArchiveDocument.builder()
                .id("arc-2")
                .lineageId("lin-2")
                .tenantId("t1")
                .projectId("p1")
                .path("attach/x.pdf")
                .name("x.pdf")
                .mimeType("application/pdf")
                .storageId("blob-old")
                .size(5000)
                .build();
        when(storageService.duplicate("blob-old", "t1")).thenReturn("blob-new");

        DocumentArchiveService.RestorePayload payload = service.restore(archive);

        assertThat(payload.storageId()).isEqualTo("blob-new");
        // Archive untouched — same id still on archive entry.
        assertThat(archive.getStorageId()).isEqualTo("blob-old");
    }

    @Test
    void restore_storageDuplicateFailure_propagates() {
        DocumentArchiveDocument archive = DocumentArchiveDocument.builder()
                .id("arc-3")
                .lineageId("lin-3")
                .tenantId("t1")
                .projectId("p1")
                .path("x")
                .name("x")
                .storageId("blob-z")
                .size(1)
                .build();
        when(storageService.duplicate("blob-z", "t1")).thenReturn(null);

        assertThatThrownBy(() -> service.restore(archive))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("duplicate");
    }

    // ──── deleteArchive / deleteAllForLineage ──────────────────────────

    @Test
    void deleteArchive_removesRowAndBlob() {
        DocumentArchiveDocument archive = DocumentArchiveDocument.builder()
                .id("arc-9")
                .lineageId("lin-9")
                .tenantId("t1")
                .projectId("p1")
                .path("x")
                .name("x")
                .storageId("blob-9")
                .size(1)
                .build();
        when(repository.findById("arc-9")).thenReturn(Optional.of(archive));

        service.deleteArchive("arc-9");

        verify(storageService).delete("blob-9");
        verify(repository).delete(archive);
    }

    @Test
    void deleteArchive_unknownId_isNoop() {
        when(repository.findById("missing")).thenReturn(Optional.empty());

        service.deleteArchive("missing");

        verify(storageService, never()).delete(anyString());
        verify(repository, never()).delete(any(DocumentArchiveDocument.class));
    }

    @Test
    void deleteAllForLineage_dropsEachBlobAndAllRows() {
        DocumentArchiveDocument a1 = DocumentArchiveDocument.builder()
                .id("arc-1")
                .lineageId("lin-x")
                .tenantId("t1")
                .projectId("p1")
                .storageId("blob-1")
                .build();
        DocumentArchiveDocument a2 = DocumentArchiveDocument.builder()
                .id("arc-2")
                .lineageId("lin-x")
                .tenantId("t1")
                .projectId("p1")
                .storageId("blob-2")
                .build();
        DocumentArchiveDocument a3 = DocumentArchiveDocument.builder()
                .id("arc-3")
                .lineageId("lin-x")
                .tenantId("t1")
                .projectId("p1")
                .storageId("blob-3")
                .build();
        when(repository.findByTenantIdAndProjectIdAndLineageIdOrderByArchivedAtDesc("t1", "p1", "lin-x"))
                .thenReturn(List.of(a1, a2, a3));
        when(repository.deleteByTenantIdAndProjectIdAndLineageId("t1", "p1", "lin-x"))
                .thenReturn(3L);

        long deleted = service.deleteAllForLineage("t1", "p1", "lin-x");

        assertThat(deleted).isEqualTo(3);
        verify(storageService).delete("blob-1");
        verify(storageService).delete("blob-2");
        verify(storageService).delete("blob-3");
        verify(storageService, times(3)).delete(anyString());
        verify(repository).deleteByTenantIdAndProjectIdAndLineageId("t1", "p1", "lin-x");
    }

    @Test
    void deleteAllForLineage_blankLineage_isNoop() {
        assertThat(service.deleteAllForLineage("t1", "p1", "")).isZero();
        verify(repository, never()).deleteByTenantIdAndProjectIdAndLineageId(any(), any(), any());
    }

    // ──── storage-cleanup support ───────────────────────────────────────

    @Test
    void findBeyondKeepLatest_keepsTheNewestPerLineage() {
        // Stream order = index order: lineage, then newest first. lin-A has
        // 7 entries, lin-B 3; keep=5 → the two oldest of lin-A.
        List<DocumentArchiveDocument> all = new java.util.ArrayList<>();
        for (int i = 1; i <= 7; i++) all.add(archive("a" + i, "p1", "lin-A", 100));
        for (int i = 1; i <= 3; i++) all.add(archive("b" + i, "p1", "lin-B", 50));
        when(mongoTemplate.stream(
                        any(org.springframework.data.mongodb.core.query.Query.class),
                        eq(DocumentArchiveDocument.class)))
                .thenReturn(all.stream());

        List<DocumentArchiveService.ArchiveSize> pile = service.findBeyondKeepLatest("t1", null, 5);

        assertThat(pile)
                .extracting(DocumentArchiveService.ArchiveSize::archiveId)
                .containsExactly("a6", "a7");
        assertThat(pile).extracting(DocumentArchiveService.ArchiveSize::size).containsExactly(100L, 100L);
    }

    @Test
    void findBeyondKeepLatest_sameLineageIdInTwoProjects_countsSeparately() {
        // Tenant-wide run: a lineage id is only unique inside its project,
        // so the keep counter resets on a project change too.
        List<DocumentArchiveDocument> all = List.of(
                archive("p1-1", "p1", "lin", 10),
                archive("p1-2", "p1", "lin", 10),
                archive("p2-1", "p2", "lin", 10),
                archive("p2-2", "p2", "lin", 10));
        when(mongoTemplate.stream(
                        any(org.springframework.data.mongodb.core.query.Query.class),
                        eq(DocumentArchiveDocument.class)))
                .thenReturn(all.stream());

        List<DocumentArchiveService.ArchiveSize> pile = service.findBeyondKeepLatest("t1", null, 1);

        assertThat(pile)
                .extracting(DocumentArchiveService.ArchiveSize::archiveId)
                .containsExactly("p1-2", "p2-2");
    }

    @Test
    void findBeyondKeepLatest_keepZero_deletesEverything() {
        when(mongoTemplate.stream(
                        any(org.springframework.data.mongodb.core.query.Query.class),
                        eq(DocumentArchiveDocument.class)))
                .thenReturn(List.of(archive("a1", "p1", "lin", 5), archive("a2", "p1", "lin", 5)).stream());

        assertThat(service.findBeyondKeepLatest("t1", "p1", 0)).hasSize(2);
    }

    @Test
    @SuppressWarnings("unchecked")
    void heaviestLineages_mapsOneRowPerLineageWithItsVersionCount() {
        org.bson.Document row = new org.bson.Document(
                        "_id", new org.bson.Document("projectId", "p1").append("lineageId", "lin-A"))
                .append("archiveId", "arc-9")
                .append("path", "notes/big.md")
                .append("size", 4_000L)
                .append("archivedAt", java.util.Date.from(java.time.Instant.parse("2026-10-01T00:00:00Z")))
                .append("versionCount", 14);
        when(mongoTemplate.aggregate(
                        any(org.springframework.data.mongodb.core.aggregation.Aggregation.class),
                        eq(DocumentArchiveDocument.class),
                        eq(org.bson.Document.class)))
                .thenReturn(new org.springframework.data.mongodb.core.aggregation.AggregationResults<>(
                        List.of(row), new org.bson.Document()));

        List<DocumentArchiveService.LineageWeight> top = service.heaviestLineages("t1", null, 5);

        assertThat(top).hasSize(1);
        DocumentArchiveService.LineageWeight w = top.get(0);
        assertThat(w.archiveId()).isEqualTo("arc-9");
        assertThat(w.projectId()).isEqualTo("p1");
        assertThat(w.lineageId()).isEqualTo("lin-A");
        assertThat(w.size()).isEqualTo(4_000L);
        assertThat(w.versionCount()).isEqualTo(14L);
        assertThat(w.archivedAt()).isEqualTo(java.time.Instant.parse("2026-10-01T00:00:00Z"));

        // The pipeline groups by project + lineage before ranking — one row
        // per lineage, not one per version.
        ArgumentCaptor<org.springframework.data.mongodb.core.aggregation.Aggregation> agg =
                ArgumentCaptor.forClass(org.springframework.data.mongodb.core.aggregation.Aggregation.class);
        verify(mongoTemplate).aggregate(agg.capture(), eq(DocumentArchiveDocument.class), eq(org.bson.Document.class));
        assertThat(agg.getValue().toString())
                .contains("$group")
                .contains("lineageId")
                .contains("$limit");
    }

    @Test
    void sumSizeForLineage_blankLineage_isZeroWithoutQuery() {
        assertThat(service.sumSizeForLineage("t1", "p1", "")).isZero();
        verify(mongoTemplate, never())
                .aggregate(
                        any(org.springframework.data.mongodb.core.aggregation.Aggregation.class),
                        any(Class.class),
                        any(Class.class));
    }

    // ──── helpers ───────────────────────────────────────────────────────

    private static DocumentDocument.DocumentDocumentBuilder baseDoc() {
        return DocumentDocument.builder()
                .tenantId("t1")
                .projectId("p1")
                .path("notes/a.md")
                .name("a.md")
                .title("Title")
                .tags(new java.util.ArrayList<>(List.of("draft")))
                .mimeType("text/markdown")
                .createdBy("alice");
    }

    private static DocumentArchiveDocument archive(String id, String project, String lineage, long size) {
        return DocumentArchiveDocument.builder()
                .id(id)
                .tenantId("t1")
                .projectId(project)
                .lineageId(lineage)
                .size(size)
                .build();
    }
}
