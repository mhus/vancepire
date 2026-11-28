package de.mhus.vance.api.documents;

import de.mhus.vance.api.annotations.GenerateTypeScript;

/** What happened to one document of a {@link DocumentReviewRequest}. */
@GenerateTypeScript("documents")
public enum ReviewOutcome {

    /** The decision was recorded. */
    DONE,

    /** The caller may not decide on this document. */
    DENIED,

    /** No such document in this tenant. */
    NOT_FOUND,

    /** The content changed while the decision was being recorded; nothing was written. */
    CHANGED,

    /** Anything else; see the message. */
    FAILED
}
