package de.mhus.vance.api.documents;

import de.mhus.vance.api.annotations.GenerateTypeScript;

/**
 * Review state of a document: was it last touched by an AI, and has a person
 * looked at it since? An axis of its own, independent of the lifecycle
 * {@code DocumentStatus} (active / archived).
 *
 * <p>The state is recorded on every content write regardless of whether a
 * review process is switched on; settings only decide the approval process and
 * the release of unapproved documents. A document without a stored state counts
 * as {@link #UNKNOWN}.
 *
 * <p>See {@code specification/public/document-review.md}.
 */
@GenerateTypeScript("documents")
public enum ReviewState {

    /**
     * Origin not known: a document from before the feature, one mirrored from a
     * foreign source, or one that came in through a kit. Not claimed to be human
     * or AI.
     */
    UNKNOWN,

    /** Written by a person, never touched by an AI since. */
    HUMAN,

    /** Last touched by an AI; no person has approved it since. */
    AI_EDITED,

    /** Approval has been requested and is pending. */
    REVIEW_REQUESTED,

    /** A person approved exactly this content. */
    APPROVED,

    /** A person rejected this content. */
    REJECTED
}
