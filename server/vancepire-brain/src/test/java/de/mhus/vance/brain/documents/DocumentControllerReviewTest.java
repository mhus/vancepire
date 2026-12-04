package de.mhus.vance.brain.documents;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import de.mhus.vance.api.documents.DocumentReviewRequest;
import de.mhus.vance.api.documents.DocumentReviewResponse;
import de.mhus.vance.api.documents.DocumentReviewResult;
import de.mhus.vance.api.documents.ReviewDecision;
import de.mhus.vance.api.documents.ReviewOutcome;
import de.mhus.vance.api.documents.ReviewState;
import de.mhus.vance.brain.permission.RequestAuthority;
import de.mhus.vance.brain.tools.report.MarkdownReportService;
import de.mhus.vance.brain.tools.report.ReportThemeResolver;
import de.mhus.vance.shared.access.AccessFilterBase;
import de.mhus.vance.shared.document.DocumentDocument;
import de.mhus.vance.shared.document.DocumentService;
import de.mhus.vance.shared.permission.Action;
import de.mhus.vance.shared.permission.PermissionDeniedException;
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

/**
 * The review endpoint decides each document on its own and reports one result per
 * id, so a mass selection survives a single refusal.
 */
@ExtendWith(MockitoExtension.class)
@MockitoSettings(strictness = Strictness.LENIENT)
class DocumentControllerReviewTest {

    @Mock
    private DocumentService documentService;

    @Mock
    private RequestAuthority authority;

    @Mock
    private MarkdownReportService markdownReportService;

    @Mock
    private ReportThemeResolver reportThemeResolver;

    @Mock
    private de.mhus.vance.brain.rag.ProjectRagService projectRagService;

    @Mock
    private HttpServletRequest httpRequest;

    private DocumentController controller;

    private static final String TENANT = "acme";
    private static final String PROJECT = "proj-a";
    private static final String USERNAME = "alice";

    @BeforeEach
    void setUp() {
        controller = new DocumentController(
                documentService, authority, markdownReportService, reportThemeResolver, projectRagService);
        when(httpRequest.getAttribute(AccessFilterBase.ATTR_USERNAME)).thenReturn(USERNAME);
        when(authority.contextOf(httpRequest)).thenReturn(SecurityContext.user(USERNAME, TENANT, List.of()));
    }

    private DocumentDocument doc(String id, String tenant) {
        return DocumentDocument.builder()
                .id(id)
                .tenantId(tenant)
                .projectId(PROJECT)
                .path("notes/" + id + ".md")
                .name(id + ".md")
                .reviewState(ReviewState.AI_EDITED)
                .build();
    }

    private void exists(String id) {
        when(documentService.findById(id)).thenReturn(Optional.of(doc(id, TENANT)));
    }

    private DocumentReviewRequest request(ReviewDecision decision, String... ids) {
        return DocumentReviewRequest.builder()
                .ids(List.of(ids))
                .decision(decision)
                .comment("checked")
                .build();
    }

    private DocumentDocument decided(String id, ReviewState state) {
        DocumentDocument d = doc(id, TENANT);
        d.setReviewState(state);
        return d;
    }

    @Test
    void review_withAScriptRunCredential_isNotAPerson() {
        exists("d1");
        when(httpRequest.getAttribute(AccessFilterBase.ATTR_CLAIMS))
                .thenReturn(new de.mhus.vance.shared.jwt.VanceJwtClaims(
                        USERNAME,
                        TENANT,
                        null,
                        null,
                        de.mhus.vance.shared.jwt.TokenType.SCRIPT_RUN,
                        "run-1",
                        PROJECT,
                        null,
                        List.of(),
                        null,
                        null));
        when(documentService.decideReview(any(), any(), any(), any(), any()))
                .thenReturn(decided("d1", ReviewState.APPROVED));

        controller.review(TENANT, request(ReviewDecision.APPROVE, "d1"), httpRequest);

        org.mockito.ArgumentCaptor<DocumentService.WriterIdentity> identity =
                org.mockito.ArgumentCaptor.forClass(DocumentService.WriterIdentity.class);
        verify(documentService).decideReview(eq("d1"), any(), any(), identity.capture(), any());
        // the service refuses everything that is not a person; this is the identity it is given
        assertThat(DocumentService.writerRoleOf(identity.getValue()))
                .isEqualTo(de.mhus.vance.api.documents.WriterRole.AI);
    }

    @Test
    void review_reportsOneResultPerDocument_inRequestOrder() {
        exists("d1");
        exists("d2");
        when(documentService.decideReview(eq("d1"), eq(ReviewDecision.APPROVE), eq("checked"), any(), any()))
                .thenReturn(decided("d1", ReviewState.APPROVED));
        when(documentService.decideReview(eq("d2"), eq(ReviewDecision.APPROVE), eq("checked"), any(), any()))
                .thenReturn(decided("d2", ReviewState.APPROVED));

        DocumentReviewResponse res =
                controller.review(TENANT, request(ReviewDecision.APPROVE, "d1", "d2"), httpRequest);

        assertThat(res.getResults()).extracting(DocumentReviewResult::getId).containsExactly("d1", "d2");
        assertThat(res.getResults()).allMatch(r -> r.getOutcome() == ReviewOutcome.DONE);
        assertThat(res.getResults()).allMatch(r -> r.getReviewState() == ReviewState.APPROVED);
        assertThat(res.getDone()).isEqualTo(2);
        assertThat(res.getFailed()).isZero();
    }

    @Test
    void review_aRefusalDoesNotStopTheRest() {
        exists("ok");
        exists("denied");
        exists("changed");
        when(documentService.decideReview(eq("ok"), any(), any(), any(), any()))
                .thenReturn(decided("ok", ReviewState.REJECTED));
        when(documentService.decideReview(eq("denied"), any(), any(), any(), any()))
                .thenThrow(new PermissionDeniedException(
                        SecurityContext.user(USERNAME, TENANT, List.of()),
                        new Resource.Document(TENANT, PROJECT, "notes/denied.md"),
                        Action.WRITE));
        when(documentService.decideReview(eq("changed"), any(), any(), any(), any()))
                .thenThrow(new DocumentService.ReviewContentChangedException("changed meanwhile"));

        DocumentReviewResponse res = controller.review(
                TENANT, request(ReviewDecision.REJECT, "denied", "ok", "changed", "missing"), httpRequest);

        assertThat(res.getResults())
                .extracting(DocumentReviewResult::getOutcome)
                .containsExactly(
                        ReviewOutcome.DENIED, ReviewOutcome.DONE, ReviewOutcome.CHANGED, ReviewOutcome.NOT_FOUND);
        assertThat(res.getDone()).isEqualTo(1);
        assertThat(res.getFailed()).isEqualTo(3);
    }

    @Test
    void review_aDocumentOfAnotherTenant_isNotFound() {
        when(documentService.findById("foreign")).thenReturn(Optional.of(doc("foreign", "other-tenant")));

        DocumentReviewResponse res = controller.review(TENANT, request(ReviewDecision.APPROVE, "foreign"), httpRequest);

        assertThat(res.getResults().get(0).getOutcome()).isEqualTo(ReviewOutcome.NOT_FOUND);
    }

    @Test
    void review_aPersonDecides_notAnAgent() {
        exists("d1");
        when(documentService.decideReview(eq("d1"), any(), any(), any(), any()))
                .thenReturn(decided("d1", ReviewState.APPROVED));

        controller.review(TENANT, request(ReviewDecision.APPROVE, "d1"), httpRequest);

        org.mockito.ArgumentCaptor<DocumentService.WriterIdentity> identity =
                org.mockito.ArgumentCaptor.forClass(DocumentService.WriterIdentity.class);
        verify(documentService).decideReview(eq("d1"), any(), any(), identity.capture(), any());
        assertThat(DocumentService.writerRoleOf(identity.getValue()))
                .isEqualTo(de.mhus.vance.api.documents.WriterRole.USER);
        assertThat(identity.getValue().userId()).isEqualTo(USERNAME);
    }

    @Test
    void review_aRepeatedId_isDecidedOnce() {
        exists("d1");
        when(documentService.decideReview(eq("d1"), any(), any(), any(), any()))
                .thenReturn(decided("d1", ReviewState.APPROVED));

        DocumentReviewResponse res =
                controller.review(TENANT, request(ReviewDecision.APPROVE, "d1", "d1", "d1"), httpRequest);

        assertThat(res.getResults()).hasSize(1);
        verify(documentService, times(1)).decideReview(eq("d1"), any(), any(), any(), any());
    }
}
