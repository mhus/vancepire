package de.mhus.vance.shared.document;

import java.time.Instant;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;
import org.jspecify.annotations.Nullable;

/**
 * The last review decision on a {@link DocumentDocument}: who decided, when, on
 * which content, and why. Embedded in the document.
 *
 * <p>{@link #contentHash} binds the decision to the exact content it was made
 * on, so "approved" can be checked against the current content instead of being
 * a flag. The record stays when later writes move the review state away from the
 * decision, until the next decision replaces it.
 */
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class DocumentReview {

    /** Username of the person who decided. */
    private @Nullable String by;

    private @Nullable Instant at;

    /** SHA-256 (hex) of the content the decision was made on. */
    private @Nullable String contentHash;

    private @Nullable String comment;
}
