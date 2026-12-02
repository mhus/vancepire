package de.mhus.vance.brain.documents;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import de.mhus.vance.api.documents.ReviewDecision;
import de.mhus.vance.api.documents.ReviewState;
import de.mhus.vance.api.documents.WriterRole;
import de.mhus.vance.api.inbox.AnswerOutcome;
import de.mhus.vance.api.inbox.AnswerPayload;
import de.mhus.vance.api.inbox.EffectDescription;
import de.mhus.vance.api.inbox.MaximegalonType;
import de.mhus.vance.api.inbox.ResolvedBy;
import de.mhus.vance.brain.permission.SecurityContextFactory;
import de.mhus.vance.shared.document.DocumentDocument;
import de.mhus.vance.shared.document.DocumentService;
import de.mhus.vance.shared.inbox.MaximegalonDocument;
import de.mhus.vance.shared.permission.SecurityContext;
import de.mhus.vance.shared.permission.WriteActor;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.mockito.junit.jupiter.MockitoSettings;
import org.mockito.quality.Strictness;

/**
 * The answer to a review request is the person's decision. These tests pin that it
 * is recorded as that person, only on the content they were asked about, and
 * never from an answer that did not come from a person.
 */
@ExtendWith(MockitoExtension.class)
@MockitoSettings(strictness = Strictness.LENIENT)
class DocumentReviewEffectTest {

    private static final String TENANT = "acme";
    private static final String DECIDER = "alice";
    private static final String HASH = "abc123";
    private static final SecurityContext RESPONDER = SecurityContext.user(DECIDER, TENANT, List.of());

    @Mock
    DocumentService documentService;

    @Mock
    SecurityContextFactory contextFactory;

    @InjectMocks
    DocumentReviewEffect effect;

    @BeforeEach
    void setUp() {
        when(contextFactory.forToolSubject(TENANT, DECIDER)).thenReturn(RESPONDER);
        when(documentService.findById("doc-1")).thenReturn(Optional.of(doc(TENANT)));
        org.mockito.Mockito.lenient()
                .when(documentService.contentHashOf(any(DocumentDocument.class)))
                .thenReturn(HASH);
    }

    @Test
    void approved_recordsTheDecisionAsTheAnsweringPerson() {
        effect.onApproved(item(DocumentReviewEffect.refOf("doc-1", HASH), ResolvedBy.USER), answer());

        ArgumentCaptor<DocumentService.WriterIdentity> identity =
                ArgumentCaptor.forClass(DocumentService.WriterIdentity.class);
        ArgumentCaptor<WriteActor> actor = ArgumentCaptor.forClass(WriteActor.class);
        verify(documentService)
                .decideReview(
                        org.mockito.ArgumentMatchers.eq("doc-1"),
                        org.mockito.ArgumentMatchers.eq(ReviewDecision.APPROVE),
                        org.mockito.ArgumentMatchers.eq("looks fine"),
                        identity.capture(),
                        actor.capture(),
                        org.mockito.ArgumentMatchers.eq(HASH));
        assertThat(DocumentService.writerRoleOf(identity.getValue())).isEqualTo(WriterRole.USER);
        assertThat(identity.getValue().userId()).isEqualTo(DECIDER);
        // With the responder's own authority, not as the system.
        assertThat(actor.getValue().subject()).isSameAs(RESPONDER);
    }

    @Test
    void rejected_recordsARejection() {
        effect.onRejected(item(DocumentReviewEffect.refOf("doc-1", HASH), ResolvedBy.USER), answer());

        verify(documentService)
                .decideReview(
                        org.mockito.ArgumentMatchers.eq("doc-1"),
                        org.mockito.ArgumentMatchers.eq(ReviewDecision.REJECT),
                        any(),
                        any(),
                        any(),
                        org.mockito.ArgumentMatchers.eq(HASH));
    }

    @Test
    void contentChangedSinceTheRequest_isNotApplied() {
        when(documentService.decideReview(any(), any(), any(), any(), any(), any()))
                .thenThrow(new DocumentService.ReviewContentChangedException("changed"));

        assertThatThrownBy(() ->
                        effect.onApproved(item(DocumentReviewEffect.refOf("doc-1", HASH), ResolvedBy.USER), answer()))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("changed since");
    }

    @Test
    void anAnswerNotGivenByAPerson_isRefused() {
        assertThatThrownBy(() -> effect.onApproved(
                        item(DocumentReviewEffect.refOf("doc-1", HASH), ResolvedBy.AUTO_DEFAULT), answer()))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("not given by a person");

        verify(documentService, never()).decideReview(any(), any(), any(), any(), any(), any());
    }

    @Test
    void aDocumentOfAnotherTenant_isRefused() {
        when(documentService.findById("doc-1")).thenReturn(Optional.of(doc("other-tenant")));

        assertThatThrownBy(() ->
                        effect.onApproved(item(DocumentReviewEffect.refOf("doc-1", HASH), ResolvedBy.USER), answer()))
                .isInstanceOf(IllegalStateException.class);

        verify(documentService, never()).decideReview(any(), any(), any(), any(), any(), any());
    }

    @Test
    void aMalformedReference_isRefused() {
        assertThatThrownBy(() -> effect.onApproved(item("no-hash-here", ResolvedBy.USER), answer()))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("malformed");
    }

    @Test
    void describe_readsTheFactsFromTheDocument() {
        Optional<EffectDescription> d =
                effect.describe(item(DocumentReviewEffect.refOf("doc-1", HASH), ResolvedBy.USER));

        assertThat(d).isPresent();
        assertThat(d.get().facts()).extracting("label").contains("Document", "Review state", "Content");
        assertThat(d.get().statusDetail()).isNull();
    }

    @Test
    void describe_saysWhenTheContentChanged() {
        when(documentService.contentHashOf(any(DocumentDocument.class))).thenReturn("different");

        Optional<EffectDescription> d =
                effect.describe(item(DocumentReviewEffect.refOf("doc-1", HASH), ResolvedBy.USER));

        assertThat(d).isPresent();
        assertThat(d.get().statusDetail()).contains("will not be applied");
    }

    @Test
    void describe_withoutAUsableReference_isEmpty() {
        assertThat(effect.describe(item("garbage", ResolvedBy.USER))).isEmpty();
    }

    private static DocumentDocument doc(String tenant) {
        return DocumentDocument.builder()
                .id("doc-1")
                .tenantId(tenant)
                .projectId("wiki")
                .path("notes/a.md")
                .reviewState(ReviewState.REVIEW_REQUESTED)
                .build();
    }

    private static MaximegalonDocument item(String effectRef, ResolvedBy resolvedBy) {
        return MaximegalonDocument.builder()
                .id("item-1")
                .tenantId(TENANT)
                .type(MaximegalonType.APPROVAL)
                .effectType(DocumentReviewEffect.EFFECT_TYPE)
                .effectRef(effectRef)
                .requiresAction(true)
                .resolvedBy(resolvedBy)
                .build();
    }

    private static AnswerPayload answer() {
        return AnswerPayload.builder()
                .outcome(AnswerOutcome.DECIDED)
                .value(Map.of("approved", true))
                .reason("looks fine")
                .answeredBy(DECIDER)
                .build();
    }
}
