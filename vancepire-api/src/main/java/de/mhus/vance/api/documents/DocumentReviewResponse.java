package de.mhus.vance.api.documents;

import de.mhus.vance.api.annotations.GenerateTypeScript;
import java.util.ArrayList;
import java.util.List;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

/** Answer to {@link DocumentReviewRequest}: one result per requested id, in request order. */
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
@GenerateTypeScript("documents")
public class DocumentReviewResponse {

    @Builder.Default
    private List<DocumentReviewResult> results = new ArrayList<>();

    /** How many decisions were recorded. */
    private int done;

    /** How many were not (anything but {@link ReviewOutcome#DONE}). */
    private int failed;
}
