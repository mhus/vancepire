package de.mhus.vance.shared.document;

import static org.assertj.core.api.Assertions.assertThat;

import de.mhus.vance.api.documents.ReviewState;
import de.mhus.vance.api.documents.WriterRole;
import org.junit.jupiter.api.Test;

/** Pins the transition table of {@code specification/public/document-review.md} §4. */
class DocumentReviewPolicyTest {

    @Test
    void initial_followsWriter() {
        assertThat(DocumentReviewPolicy.initial(WriterRole.AI)).isEqualTo(ReviewState.AI_EDITED);
        assertThat(DocumentReviewPolicy.initial(WriterRole.USER)).isEqualTo(ReviewState.HUMAN);
        assertThat(DocumentReviewPolicy.initial(WriterRole.KIT)).isEqualTo(ReviewState.UNKNOWN);
    }

    @Test
    void aiWrite_alwaysFallsBackToAiEdited_evenFromApproved() {
        for (ReviewState from : ReviewState.values()) {
            assertThat(DocumentReviewPolicy.afterContentChange(from, WriterRole.AI))
                    .as("AI write from %s", from)
                    .isEqualTo(ReviewState.AI_EDITED);
        }
        assertThat(DocumentReviewPolicy.afterContentChange(null, WriterRole.AI)).isEqualTo(ReviewState.AI_EDITED);
    }

    @Test
    void userWrite_onHuman_staysHuman() {
        assertThat(DocumentReviewPolicy.afterContentChange(ReviewState.HUMAN, WriterRole.USER))
                .isEqualTo(ReviewState.HUMAN);
    }

    @Test
    void userWrite_onUnknown_doesNotClaimTheOrigin() {
        assertThat(DocumentReviewPolicy.afterContentChange(ReviewState.UNKNOWN, WriterRole.USER))
                .isEqualTo(ReviewState.UNKNOWN);
    }

    @Test
    void userWrite_onLegacyNull_countsAsUnknown() {
        assertThat(DocumentReviewPolicy.afterContentChange(null, WriterRole.USER))
                .isEqualTo(ReviewState.UNKNOWN);
    }

    @Test
    void userWrite_onAiEdited_isNotAnApproval() {
        assertThat(DocumentReviewPolicy.afterContentChange(ReviewState.AI_EDITED, WriterRole.USER))
                .isEqualTo(ReviewState.AI_EDITED);
    }

    @Test
    void userWrite_onApproved_dropsTheApproval() {
        assertThat(DocumentReviewPolicy.afterContentChange(ReviewState.APPROVED, WriterRole.USER))
                .isEqualTo(ReviewState.HUMAN);
    }

    @Test
    void userWrite_onRequestedOrRejected_staysUnreviewed() {
        assertThat(DocumentReviewPolicy.afterContentChange(ReviewState.REVIEW_REQUESTED, WriterRole.USER))
                .isEqualTo(ReviewState.AI_EDITED);
        assertThat(DocumentReviewPolicy.afterContentChange(ReviewState.REJECTED, WriterRole.USER))
                .isEqualTo(ReviewState.AI_EDITED);
    }

    @Test
    void kitWrite_leavesTheStateAlone() {
        for (ReviewState from : ReviewState.values()) {
            assertThat(DocumentReviewPolicy.afterContentChange(from, WriterRole.KIT))
                    .as("kit write from %s", from)
                    .isEqualTo(from);
        }
        assertThat(DocumentReviewPolicy.afterContentChange(null, WriterRole.KIT))
                .isEqualTo(ReviewState.UNKNOWN);
    }

    @Test
    void derivedCopy_keepsTheOriginOfTheSource() {
        assertThat(DocumentReviewPolicy.forDerivedCopy(ReviewState.HUMAN)).isEqualTo(ReviewState.HUMAN);
        assertThat(DocumentReviewPolicy.forDerivedCopy(ReviewState.APPROVED)).isEqualTo(ReviewState.HUMAN);
        assertThat(DocumentReviewPolicy.forDerivedCopy(ReviewState.UNKNOWN)).isEqualTo(ReviewState.UNKNOWN);
        assertThat(DocumentReviewPolicy.forDerivedCopy(ReviewState.AI_EDITED)).isEqualTo(ReviewState.AI_EDITED);
        assertThat(DocumentReviewPolicy.forDerivedCopy(ReviewState.REVIEW_REQUESTED))
                .isEqualTo(ReviewState.AI_EDITED);
        assertThat(DocumentReviewPolicy.forDerivedCopy(ReviewState.REJECTED)).isEqualTo(ReviewState.AI_EDITED);
    }

    // ─── release verdict ─────────────────────────────────────────────

    private static DocumentReview approvedOn(String hash) {
        return DocumentReview.builder().by("alice").contentHash(hash).build();
    }

    // ─── restored versions ───────────────────────────────────────────

    @Test
    void restoredVersion_keepsTheOriginItHadWhenArchived() {
        assertThat(DocumentReviewPolicy.forRestoredVersion(ReviewState.AI_EDITED))
                .isEqualTo(ReviewState.AI_EDITED);
        assertThat(DocumentReviewPolicy.forRestoredVersion(ReviewState.HUMAN)).isEqualTo(ReviewState.HUMAN);
        assertThat(DocumentReviewPolicy.forRestoredVersion(ReviewState.UNKNOWN)).isEqualTo(ReviewState.UNKNOWN);
        assertThat(DocumentReviewPolicy.forRestoredVersion(ReviewState.APPROVED))
                .isEqualTo(ReviewState.HUMAN);
    }

    @Test
    void restoredVersion_ofAnArchiveWithoutAState_isUnknown() {
        assertThat(DocumentReviewPolicy.forRestoredVersion(null)).isEqualTo(ReviewState.UNKNOWN);
    }
}
