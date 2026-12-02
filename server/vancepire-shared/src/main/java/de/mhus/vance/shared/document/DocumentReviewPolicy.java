package de.mhus.vance.shared.document;

import de.mhus.vance.api.documents.ReviewState;
import de.mhus.vance.api.documents.WriterRole;
import org.jspecify.annotations.Nullable;

/**
 * The one rule that decides how a write moves a document's {@link ReviewState}.
 * Pure and stateless so the transition table can be tested line by line;
 * {@link DocumentService} calls it from every write path that changes what a
 * recipient would see.
 *
 * <p>Only content-relevant writes consult it. Colour, notes, locks, summaries,
 * RAG flags and lifecycle changes never do. See {@code specification/public/document-review.md}
 * §4 and §5.
 */
public final class DocumentReviewPolicy {

    private DocumentReviewPolicy() {}

    /** State of a freshly created document written by {@code role}. */
    public static ReviewState initial(WriterRole role) {
        return switch (role) {
            case AI -> ReviewState.AI_EDITED;
            case USER -> ReviewState.HUMAN;
            // Kit content was not written here by a person; its origin is not claimed.
            case KIT -> ReviewState.UNKNOWN;
        };
    }

    /**
     * State after the content of an existing document was changed by {@code role}.
     *
     * @param current the stored state; {@code null} (a document from before the
     *        feature) counts as {@link ReviewState#UNKNOWN}
     */
    public static ReviewState afterContentChange(@Nullable ReviewState current, WriterRole role) {
        ReviewState from = current == null ? ReviewState.UNKNOWN : current;
        return switch (role) {
            // An AI write always puts the document back to "needs a person",
            // even out of APPROVED.
            case AI -> ReviewState.AI_EDITED;
            // A kit import is neither an AI nor a person editing; it leaves
            // the state alone.
            case KIT -> from;
            case USER ->
                switch (from) {
                    case HUMAN -> ReviewState.HUMAN;
                    // Editing does not tell where the content came from.
                    case UNKNOWN -> ReviewState.UNKNOWN;
                    // Editing is not approving: the AI mark stays until a person
                    // approves explicitly.
                    case AI_EDITED -> ReviewState.AI_EDITED;
                    // The approval applied to the old content.
                    case APPROVED -> ReviewState.HUMAN;
                    // An open request or a rejection no longer matches the content.
                    // The origin of the content is not recorded here, so the
                    // conservative reading wins: it still needs a person.
                    case REVIEW_REQUESTED, REJECTED -> ReviewState.AI_EDITED;
                };
        };
    }

    /**
     * State of a document whose content was restored from an archived version.
     *
     * <p>The restored content is not something the restoring person wrote, so it
     * keeps the origin it had when it was archived — same rule as for a copy
     * ({@link #forDerivedCopy}). An archive from before the feature carries no
     * state; its origin is unknown.
     *
     * @param archived the state recorded with the archived version, or {@code null}
     */
    public static ReviewState forRestoredVersion(@Nullable ReviewState archived) {
        return archived == null ? ReviewState.UNKNOWN : forDerivedCopy(archived);
    }

    /**
     * Start state of a copy, duplicate or export of a document in state {@code source}.
     * The copy keeps the origin of its source, so copying cannot launder an
     * AI-edited or unknown document into a human-written one; an approval is not
     * carried over (it belongs to the source).
     */
    public static ReviewState forDerivedCopy(ReviewState source) {
        return switch (source) {
            case HUMAN, APPROVED -> ReviewState.HUMAN;
            case UNKNOWN -> ReviewState.UNKNOWN;
            case AI_EDITED, REVIEW_REQUESTED, REJECTED -> ReviewState.AI_EDITED;
        };
    }
}
