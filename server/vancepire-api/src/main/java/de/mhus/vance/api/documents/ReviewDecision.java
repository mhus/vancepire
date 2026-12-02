package de.mhus.vance.api.documents;

import de.mhus.vance.api.annotations.GenerateTypeScript;

/**
 * A person's decision on the content of a document, sent with
 * {@link DocumentReviewRequest}. Only people decide; no agent tool offers this.
 *
 * <p>See {@code specification/public/document-review.md}.
 */
@GenerateTypeScript("documents")
public enum ReviewDecision {

    /** Approve exactly the current content: the document moves to {@code APPROVED}. */
    APPROVE,

    /** Reject the current content: the document moves to {@code REJECTED}. */
    REJECT
}
