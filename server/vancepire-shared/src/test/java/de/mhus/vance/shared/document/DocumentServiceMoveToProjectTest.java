package de.mhus.vance.shared.document;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import de.mhus.vance.shared.permission.WriteActor;
import de.mhus.vance.shared.settings.SettingService;
import de.mhus.vance.shared.storage.StorageService;
import java.util.Optional;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.core.io.support.ResourcePatternResolver;
import org.springframework.data.mongodb.core.MongoTemplate;

/**
 * {@link DocumentService#moveToProject}: the row is re-homed (id and lineage
 * kept), the archive entries follow or are deleted by the caller's choice, and
 * a taken destination path or the document's own project is refused.
 */
class DocumentServiceMoveToProjectTest {

    private static final String TENANT = "acme";

    private DocumentRepository repository;
    private DocumentArchiveService archiveService;
    private DocumentService service;

    @BeforeEach
    void setUp() {
        repository = mock(DocumentRepository.class);
        archiveService = mock(DocumentArchiveService.class);
        service = new DocumentService(
                repository,
                mock(StorageService.class),
                mock(MongoTemplate.class),
                mock(ResourcePatternResolver.class),
                mock(DocumentHeaderParser.class),
                archiveService,
                mock(SettingService.class),
                DocTestSupport.permissionProvider());
        when(repository.save(any(DocumentDocument.class))).thenAnswer(inv -> inv.getArgument(0));
    }

    private DocumentDocument stored() {
        DocumentDocument doc = DocumentDocument.builder()
                .id("doc-1")
                .tenantId(TENANT)
                .projectId("proj-a")
                .path("notes/todo.md")
                .name("todo.md")
                .lineageId("lineage-1")
                .build();
        when(repository.findById("doc-1")).thenReturn(Optional.of(doc));
        return doc;
    }

    @Test
    void movesRowKeepingIdAndLineage_andArchivesFollow() {
        stored();

        DocumentDocument moved = service.moveToProject(
                "doc-1", "proj-b", "/inbox/todo.md", true, DocumentService.TOOL_IDENTITY, WriteActor.SYSTEM);

        assertThat(moved.getId()).isEqualTo("doc-1");
        assertThat(moved.getProjectId()).isEqualTo("proj-b");
        assertThat(moved.getPath()).isEqualTo("inbox/todo.md");
        assertThat(moved.getName()).isEqualTo("todo.md");
        assertThat(moved.getLineageId()).isEqualTo("lineage-1");
        assertThat(moved.isRagDirty()).isTrue();
        verify(archiveService).moveLineage(TENANT, "proj-a", "proj-b", "lineage-1");
        verify(archiveService, never()).deleteAllForLineage(anyString(), anyString(), anyString());
    }

    @Test
    void withoutKeepArchives_historyIsDeleted() {
        stored();

        service.moveToProject("doc-1", "proj-b", "todo.md", false, DocumentService.TOOL_IDENTITY, WriteActor.SYSTEM);

        verify(archiveService).deleteAllForLineage(TENANT, "proj-a", "lineage-1");
        verify(archiveService, never()).moveLineage(anyString(), anyString(), anyString(), anyString());
    }

    @Test
    void occupiedDestination_isRefused_andNothingIsSaved() {
        stored();
        when(repository.existsByTenantIdAndProjectIdAndPath(TENANT, "proj-b", "todo.md"))
                .thenReturn(true);

        assertThatThrownBy(() -> service.moveToProject(
                        "doc-1", "proj-b", "todo.md", true, DocumentService.TOOL_IDENTITY, WriteActor.SYSTEM))
                .isInstanceOf(DocumentService.DocumentAlreadyExistsException.class);
        verify(repository, never()).save(any(DocumentDocument.class));
        verify(archiveService, never()).moveLineage(anyString(), anyString(), anyString(), anyString());
    }

    @Test
    void sameProject_isRefused() {
        stored();

        assertThatThrownBy(() -> service.moveToProject(
                        "doc-1", "proj-a", "other.md", true, DocumentService.TOOL_IDENTITY, WriteActor.SYSTEM))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void trashedDocument_canBeMovedOut_andLosesItsTrashOrigin() {
        DocumentDocument doc = stored();
        doc.setPath(DocumentService.TRASH_FOLDER_PREFIX + "x_todo.md");
        doc.setHeaders(new java.util.LinkedHashMap<>(
                java.util.Map.of(DocumentService.TRASH_ORIGINAL_PATH_HEADER, "notes/todo.md")));

        DocumentDocument moved = service.moveToProject(
                "doc-1", "proj-b", "inbox/todo.md", true, DocumentService.TOOL_IDENTITY, WriteActor.SYSTEM);

        assertThat(moved.getProjectId()).isEqualTo("proj-b");
        assertThat(moved.getPath()).isEqualTo("inbox/todo.md");
        assertThat(moved.getHeaders()).doesNotContainKey(DocumentService.TRASH_ORIGINAL_PATH_HEADER);
    }

    @Test
    void destinationInTrash_isRefused() {
        stored();

        assertThatThrownBy(() -> service.moveToProject(
                        "doc-1",
                        "proj-b",
                        DocumentService.TRASH_FOLDER_PREFIX + "todo.md",
                        true,
                        DocumentService.TOOL_IDENTITY,
                        WriteActor.SYSTEM))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void renameOutOfTrash_inSameProject_clearsTheTrashOrigin() {
        DocumentDocument doc = stored();
        doc.setPath(DocumentService.TRASH_FOLDER_PREFIX + "x_todo.md");
        doc.setHeaders(new java.util.LinkedHashMap<>(
                java.util.Map.of(DocumentService.TRASH_ORIGINAL_PATH_HEADER, "notes/todo.md")));

        DocumentDocument moved = service.update("doc-1", null, null, null, "notes/todo.md", WriteActor.SYSTEM);

        assertThat(moved.getPath()).isEqualTo("notes/todo.md");
        assertThat(moved.getHeaders()).doesNotContainKey(DocumentService.TRASH_ORIGINAL_PATH_HEADER);
    }
}
