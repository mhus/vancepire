package de.mhus.vance.api.documents;

import com.fasterxml.jackson.annotation.JsonInclude;
import de.mhus.vance.api.annotations.GenerateTypeScript;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;
import org.jspecify.annotations.Nullable;

/**
 * The last review decision on a document: who decided, when, and why. Stays on
 * the document when later writes move {@code reviewState} away from the decision,
 * until the next decision replaces it.
 */
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
@JsonInclude(JsonInclude.Include.NON_NULL)
@GenerateTypeScript("documents")
public class DocumentReviewDto {

    private @Nullable String reviewedBy;

    private @Nullable Long reviewedAtMs;

    private @Nullable String comment;
}
