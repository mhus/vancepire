package de.mhus.vance.api.documents;

import de.mhus.vance.api.annotations.GenerateTypeScript;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;
import org.jspecify.annotations.Nullable;

/** Result for one document of a {@link DocumentReviewRequest}. */
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
@GenerateTypeScript("documents")
public class DocumentReviewResult {

    private String id;

    private ReviewOutcome outcome;

    /** The document's review state after the call; {@code null} when it could not be read. */
    private @Nullable ReviewState reviewState;

    /** Why a decision was not recorded; {@code null} on {@link ReviewOutcome#DONE}. */
    private @Nullable String message;
}
