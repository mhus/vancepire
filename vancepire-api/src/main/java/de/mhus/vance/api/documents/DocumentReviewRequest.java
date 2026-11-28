package de.mhus.vance.api.documents;

import de.mhus.vance.api.annotations.GenerateTypeScript;
import jakarta.validation.constraints.NotEmpty;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;
import java.util.ArrayList;
import java.util.List;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;
import org.jspecify.annotations.Nullable;

/**
 * Body of {@code POST /brain/{tenant}/documents/review}: one decision applied to
 * one or more documents. A single document and a mass selection use the same
 * call; each document is decided on its own and reported in
 * {@link DocumentReviewResponse}.
 */
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
@GenerateTypeScript("documents")
public class DocumentReviewRequest {

    /** Ids of the documents to decide on. */
    @NotEmpty
    @Size(max = 1000)
    @Builder.Default
    private List<String> ids = new ArrayList<>();

    @NotNull
    private ReviewDecision decision;

    /** Optional remark recorded with the decision (why it was approved or rejected). */
    private @Nullable String comment;
}
