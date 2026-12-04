package de.mhus.vance.brain.documents;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import de.mhus.vance.api.documents.DocumentMoveChunkRequest;
import de.mhus.vance.api.documents.DocumentMoveChunkResponse;
import de.mhus.vance.brain.permission.RequestAuthority;
import de.mhus.vance.brain.rag.ProjectRagService;
import de.mhus.vance.brain.tools.report.MarkdownReportService;
import de.mhus.vance.brain.tools.report.ReportThemeResolver;
import de.mhus.vance.shared.access.AccessFilterBase;
import de.mhus.vance.shared.document.DocumentDocument;
import de.mhus.vance.shared.document.DocumentService;
import de.mhus.vance.shared.permission.Action;
import de.mhus.vance.shared.permission.Resource;
import de.mhus.vance.shared.permission.SecurityContext;
import jakarta.servlet.http.HttpServletRequest;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.mockito.junit.jupiter.MockitoSettings;
import org.mockito.quality.Strictness;

/** Cross-project behaviour of {@link DocumentController#moveChunk}. */
@ExtendWith(MockitoExtension.class)
@MockitoSettings(strictness = Strictness.LENIENT)
class DocumentControllerMoveChunkCrossProjectTest {

    private static final String TENANT = "acme";
    private static final String SOURCE = "proj-a";
    private static final String TARGET = "proj-b";

    @Mock
    private DocumentService documentService;

    @Mock
    private RequestAuthority authority;

    @Mock
    private MarkdownReportService markdownReportService;

    @Mock
    private ReportThemeResolver reportThemeResolver;

    @Mock
    private ProjectRagService projectRagService;

    @Mock
    private HttpServletRequest httpRequest;

    private DocumentController controller;
    private DocumentDocument doc;

    @BeforeEach
    void setUp() {
        controller = new DocumentController(
                documentService, authority, markdownReportService, reportThemeResolver, projectRagService);
        when(httpRequest.getAttribute(AccessFilterBase.ATTR_USERNAME)).thenReturn("alice");
        when(authority.contextOf(httpRequest)).thenReturn(SecurityContext.user("alice", TENANT, List.of()));
        doc = DocumentDocument.builder()
                .id("d1")
                .tenantId(TENANT)
                .projectId(SOURCE)
                .path("notes/todo.md")
                .build();
        when(documentService.findById("d1")).thenReturn(Optional.of(doc));
        when(authority.check(eq(httpRequest), any(Resource.Document.class), any(Action.class)))
                .thenReturn(true);
    }

    private DocumentMoveChunkRequest.DocumentMoveChunkRequestBuilder request() {
        return DocumentMoveChunkRequest.builder()
                .ids(List.of("d1"))
                .targetProjectId(TARGET)
                .targetFolder("inbox");
    }

    @Test
    void movesIntoOtherProject_keepsArchivesByDefault_andPurgesOldRag() {
        DocumentMoveChunkResponse res =
                controller.moveChunk(TENANT, SOURCE, request().build(), null, httpRequest);

        assertThat(res.getMoved()).isEqualTo(1);
        assertThat(res.getSkipped()).isZero();
        verify(documentService).moveToProject(eq("d1"), eq(TARGET), eq("inbox/todo.md"), eq(true), any(), any());
        verify(projectRagService).purgeDocument(TENANT, SOURCE, "d1");
    }

    @Test
    void keepArchivesFalse_isPassedThrough() {
        controller.moveChunk(TENANT, SOURCE, request().keepArchives(false).build(), null, httpRequest);

        verify(documentService).moveToProject(eq("d1"), eq(TARGET), anyString(), eq(false), any(), any());
    }

    @Test
    void targetName_renamesTheSingleDocument() {
        controller.moveChunk(TENANT, SOURCE, request().targetName("renamed.md").build(), null, httpRequest);

        verify(documentService).moveToProject(eq("d1"), eq(TARGET), eq("inbox/renamed.md"), anyBoolean(), any(), any());
    }

    @Test
    void withoutCreateOnDestination_isSkipped_andNothingMoves() {
        when(authority.check(
                        eq(httpRequest), eq(new Resource.Document(TENANT, TARGET, "inbox/todo.md")), eq(Action.CREATE)))
                .thenReturn(false);

        DocumentMoveChunkResponse res =
                controller.moveChunk(TENANT, SOURCE, request().build(), null, httpRequest);

        assertThat(res.getMoved()).isZero();
        assertThat(res.getSkipped()).isEqualTo(1);
        verify(documentService, never()).moveToProject(any(), any(), any(), anyBoolean(), any(), any());
        verify(projectRagService, never()).purgeDocument(any(), any(), any());
    }

    @Test
    void collisionAtDestination_isSkipped() {
        when(documentService.moveToProject(any(), any(), any(), anyBoolean(), any(), any()))
                .thenThrow(new DocumentService.DocumentAlreadyExistsException("taken"));

        DocumentMoveChunkResponse res =
                controller.moveChunk(TENANT, SOURCE, request().build(), null, httpRequest);

        assertThat(res.getSkipped()).isEqualTo(1);
        verify(projectRagService, never()).purgeDocument(any(), any(), any());
    }

    @Test
    void failingRagPurge_doesNotTurnACompletedMoveIntoAFailure() {
        when(projectRagService.purgeDocument(any(), any(), any())).thenThrow(new RuntimeException("rag down"));

        DocumentMoveChunkResponse res =
                controller.moveChunk(TENANT, SOURCE, request().build(), null, httpRequest);

        assertThat(res.getMoved()).isEqualTo(1);
    }
}
