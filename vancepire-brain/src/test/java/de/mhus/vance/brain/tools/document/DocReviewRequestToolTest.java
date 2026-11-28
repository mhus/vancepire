package de.mhus.vance.brain.tools.document;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import de.mhus.vance.api.documents.ReviewState;
import de.mhus.vance.api.inbox.Criticality;
import de.mhus.vance.api.inbox.MaximegalonType;
import de.mhus.vance.brain.documents.DocumentReviewEffect;
import de.mhus.vance.brain.permission.SecurityContextFactory;
import de.mhus.vance.brain.tools.kinds.KindToolSupport;
import de.mhus.vance.shared.document.DocumentDocument;
import de.mhus.vance.shared.document.DocumentService;
import de.mhus.vance.shared.inbox.MaximegalonDocument;
import de.mhus.vance.shared.inbox.MaximegalonService;
import de.mhus.vance.shared.permission.PermissionService;
import de.mhus.vance.shared.permission.SecurityContext;
import de.mhus.vance.shared.permission.WriteActor;
import de.mhus.vance.toolpack.ToolException;
import de.mhus.vance.toolpack.ToolInvocationContext;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

/**
 * The tool asks; it never decides. It marks the document, puts an approval item in
 * front of the person the agent works for, and binds that item to the content as it
 * is now.
 */
class DocReviewRequestToolTest {

    private static final ToolInvocationContext CTX =
            new ToolInvocationContext("acme", "wiki", "sess-1", "proc-1", "alice");

    private DocumentService documentService;
    private MaximegalonService inbox;
    private PermissionService permissions;
    private SecurityContextFactory contextFactory;
    private KindToolSupport support;
    private DocReviewRequestTool tool;
    private DocumentDocument doc;

    @BeforeEach
    void setUp() {
        documentService = mock(DocumentService.class);
        inbox = mock(MaximegalonService.class);
        permissions = mock(PermissionService.class);
        contextFactory = mock(SecurityContextFactory.class);
        support = mock(KindToolSupport.class);
        tool = new DocReviewRequestTool(documentService, inbox, permissions, contextFactory, support);

        doc = DocumentDocument.builder()
                .id("doc-1")
                .tenantId("acme")
                .projectId("wiki")
                .path("notes/offer.md")
                .title("Offer")
                .mimeType("text/markdown")
                .reviewState(ReviewState.AI_EDITED)
                .build();
        when(support.loadDocument(any(), eq(CTX))).thenReturn(doc);
        when(documentService.contentHashOf(doc)).thenReturn("hash-1");
        when(contextFactory.forToolSubject("acme", "alice"))
                .thenReturn(SecurityContext.user("alice", "acme", List.of()));
        when(contextFactory.writeActor(eq(CTX), any())).thenReturn(WriteActor.SYSTEM);
        when(inbox.create(any(MaximegalonDocument.class))).thenAnswer(inv -> {
            MaximegalonDocument d = inv.getArgument(0);
            d.setId("item-1");
            return d;
        });
    }

    @Test
    void marksTheDocument_andAsksThePersonTheAgentWorksFor() {
        Map<String, Object> out =
                tool.invoke(Map.of("path", "notes/offer.md", "note", " please check the prices "), CTX);

        verify(documentService).requestReview("doc-1", DocumentService.TOOL_IDENTITY, WriteActor.SYSTEM);
        ArgumentCaptor<MaximegalonDocument> item = ArgumentCaptor.forClass(MaximegalonDocument.class);
        verify(inbox).create(item.capture());
        MaximegalonDocument created = item.getValue();
        assertThat(created.getType()).isEqualTo(MaximegalonType.APPROVAL);
        assertThat(created.getAssignedToUserId()).isEqualTo("alice");
        assertThat(created.getOriginProcessId()).isEqualTo("proc-1");
        assertThat(created.getCriticality()).isEqualTo(Criticality.NORMAL);
        assertThat(created.getTitle()).contains("Offer");
        assertThat(created.getBody()).isEqualTo("please check the prices");
        assertThat(created.getDocumentRef().getPath()).isEqualTo("notes/offer.md");
        assertThat(created.getEffectType()).isEqualTo(DocumentReviewEffect.EFFECT_TYPE);
        // Bound to the content the person is being asked about.
        assertThat(created.getEffectRef()).isEqualTo(DocumentReviewEffect.refOf("doc-1", "hash-1"));
        assertThat(created.isRequiresAction()).isTrue();

        assertThat(out)
                .containsEntry("requested", true)
                .containsEntry("reviewState", "REVIEW_REQUESTED")
                .containsEntry("inboxItemId", "item-1")
                .containsEntry("askedPerson", "alice");
    }

    @Test
    void anAlreadyOpenRequest_isNotAskedTwice() {
        doc.setReviewState(ReviewState.REVIEW_REQUESTED);

        Map<String, Object> out = tool.invoke(Map.of("path", "notes/offer.md"), CTX);

        assertThat(out).containsEntry("requested", false);
        verify(documentService, never()).requestReview(any(), any(), any());
        verify(inbox, never()).create(any());
    }

    @Test
    void withoutAPersonToAsk_isAnError() {
        ToolInvocationContext headless = new ToolInvocationContext("acme", "wiki", "sess-1", "proc-1", null);

        assertThatThrownBy(() -> tool.invoke(Map.of("path", "notes/offer.md"), headless))
                .isInstanceOf(ToolException.class)
                .hasMessageContaining("person");

        verify(inbox, never()).create(any());
    }

    @Test
    void anAlreadyApprovedDocument_isAnErrorAndLeavesNoInboxItem() {
        when(documentService.requestReview(any(), any(), any()))
                .thenThrow(new IllegalStateException("'notes/offer.md' is already approved"));

        assertThatThrownBy(() -> tool.invoke(Map.of("path", "notes/offer.md"), CTX))
                .isInstanceOf(ToolException.class)
                .hasMessageContaining("already approved");

        verify(inbox, never()).create(any());
    }

    @Test
    void theToolOffersNoWayToApprove() {
        assertThat(tool.paramsSchema().toString()).doesNotContain("decision").doesNotContain("approve");
        assertThat(tool.name()).isEqualTo("doc_review_request");
        assertThat(tool.deferred()).isTrue();
    }
}
