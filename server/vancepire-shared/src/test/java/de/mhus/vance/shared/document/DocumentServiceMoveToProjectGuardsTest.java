package de.mhus.vance.shared.document;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import de.mhus.vance.shared.permission.Action;
import de.mhus.vance.shared.permission.PermissionDeniedException;
import de.mhus.vance.shared.permission.PermissionService;
import de.mhus.vance.shared.permission.Resource;
import de.mhus.vance.shared.permission.RunAsReader;
import de.mhus.vance.shared.permission.SecurityContext;
import de.mhus.vance.shared.permission.WriteActor;
import de.mhus.vance.shared.permission.WriteReason;
import de.mhus.vance.shared.settings.SettingService;
import de.mhus.vance.shared.storage.StorageService;
import java.util.List;
import java.util.Optional;
import java.util.stream.Stream;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.core.io.support.ResourcePatternResolver;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.data.mongodb.core.MongoTemplate;
import org.springframework.test.util.ReflectionTestUtils;

/**
 * {@link DocumentService#moveToProject} under a real (non-system) actor: the
 * checks that depend on <em>where the document lands</em> — ADMIN for a
 * privileged document in the destination project, the execution-identity rule at
 * an executed destination path — plus the failure handling around the save.
 */
class DocumentServiceMoveToProjectGuardsTest {

    private static final String TENANT = "acme";
    private static final SecurityContext ALICE = SecurityContext.user("alice", TENANT, List.of());

    private DocumentRepository repository;
    private DocumentArchiveService archiveService;
    private PermissionService permissionService;
    private DocumentService service;

    @BeforeEach
    void setUp() {
        repository = mock(DocumentRepository.class);
        archiveService = mock(DocumentArchiveService.class);
        permissionService = mock(PermissionService.class);
        @SuppressWarnings("unchecked")
        ObjectProvider<PermissionService> provider = mock(ObjectProvider.class);
        when(provider.getObject()).thenReturn(permissionService);
        service = new DocumentService(
                repository,
                mock(StorageService.class),
                mock(MongoTemplate.class),
                mock(ResourcePatternResolver.class),
                mock(DocumentHeaderParser.class),
                archiveService,
                mock(SettingService.class),
                provider);
        when(repository.save(any(DocumentDocument.class))).thenAnswer(inv -> inv.getArgument(0));
    }

    private DocumentDocument stored(boolean privileged, String createdBy) {
        DocumentDocument doc = DocumentDocument.builder()
                .id("doc-1")
                .tenantId(TENANT)
                .projectId("proj-a")
                .path("notes/job.yaml")
                .name("job.yaml")
                .lineageId("lineage-1")
                .createdBy(createdBy)
                .build();
        doc.setPrivileged(privileged);
        when(repository.findById("doc-1")).thenReturn(Optional.of(doc));
        return doc;
    }

    private DocumentDocument move(String path) {
        return service.moveToProject(
                "doc-1", "proj-b", path, true, DocumentService.TOOL_IDENTITY, WriteActor.user(ALICE));
    }

    @Test
    void privilegedDocument_needsAdminInTheDestinationProject() {
        stored(true, "alice");
        // ADMIN at the source is fine; at the destination project it is denied.
        doThrow(new PermissionDeniedException(ALICE, new Resource.Project(TENANT, "proj-b"), Action.ADMIN))
                .when(permissionService)
                .enforce(
                        any(),
                        argThat(r -> r instanceof Resource.Document d
                                && d.projectName().equals("proj-b")),
                        eq(Action.ADMIN),
                        any(WriteReason.class));

        assertThatThrownBy(() -> move("notes/job.yaml")).isInstanceOf(PermissionDeniedException.class);

        verify(repository, never()).save(any());
        verify(archiveService, never()).moveLineage(any(), any(), any(), any());
    }

    @Test
    void executedDestination_checksTheCreatorIdentity() {
        stored(false, "root");
        @SuppressWarnings("unchecked")
        ObjectProvider<RunAsReader> readers = mock(ObjectProvider.class);
        RunAsReader scheduler = new RunAsReader() {
            @Override
            public boolean executes(String path) {
                return path.startsWith("_vance/scheduler/");
            }

            @Override
            public @Nullable String declaredRunAs(String path, String content) {
                return null;
            }
        };
        when(readers.stream()).thenAnswer(inv -> Stream.of(scheduler));
        ReflectionTestUtils.setField(service, "runAsReaders", readers);
        doThrow(new PermissionDeniedException(ALICE, new Resource.User(TENANT, "root"), Action.IMPERSONATE))
                .when(permissionService)
                .enforceMayActAs(ALICE, "root");

        assertThatThrownBy(() -> move("_vance/scheduler/job.yaml")).isInstanceOf(PermissionDeniedException.class);
        verify(repository, never()).save(any());

        // The same document moved to an ordinary path is not executed there.
        DocumentDocument moved = move("notes/job.yaml");
        assertThat(moved.getProjectId()).isEqualTo("proj-b");
    }

    @Test
    void failingArchiveMove_undoesTheMove() {
        DocumentDocument doc = stored(false, "alice");
        doThrow(new IllegalStateException("mongo down"))
                .when(archiveService)
                .moveLineage(TENANT, "proj-a", "proj-b", "lineage-1");

        assertThatThrownBy(() -> move("notes/job.yaml"))
                .isInstanceOf(IllegalStateException.class)
                .hasMessage("mongo down");

        assertThat(doc.getProjectId()).isEqualTo("proj-a");
        assertThat(doc.getPath()).isEqualTo("notes/job.yaml");
        verify(repository, times(2)).save(doc);
        // Archives that may have moved are asked back to the source project.
        verify(archiveService).moveLineage(TENANT, "proj-b", "proj-a", "lineage-1");
    }

    @Test
    void failingArchiveDelete_doesNotFailTheMove() {
        stored(false, "alice");
        doThrow(new IllegalStateException("mongo down"))
                .when(archiveService)
                .deleteAllForLineage(TENANT, "proj-a", "lineage-1");

        DocumentDocument moved = service.moveToProject(
                "doc-1", "proj-b", "notes/job.yaml", false, DocumentService.TOOL_IDENTITY, WriteActor.user(ALICE));

        assertThat(moved.getProjectId()).isEqualTo("proj-b");
    }

    @Test
    void lostRaceForTheDestinationPath_isReportedAsAlreadyExisting() {
        stored(false, "alice");
        when(repository.save(any(DocumentDocument.class))).thenThrow(new DuplicateKeyException("dup"));

        assertThatThrownBy(() -> move("notes/job.yaml"))
                .isInstanceOf(DocumentService.DocumentAlreadyExistsException.class);
        verify(archiveService, never()).moveLineage(any(), any(), any(), any());
    }
}
