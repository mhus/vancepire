package de.mhus.vance.brain.kit;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;
import java.util.Set;
import org.junit.jupiter.api.Test;

/** Which documents a re-apply of a template takes away again ({@link TemplateApplier#withdrawnDocuments}). */
class TemplateWithdrawTest {

    private static final List<TemplateDocumentOverlay> OVERLAY = List.of(
            new TemplateDocumentOverlay("mail.yaml", List.of("mail")),
            new TemplateDocumentOverlay("files.yaml", List.of("files")),
            new TemplateDocumentOverlay("shared.yaml", List.of("mail", "files")));

    @Test
    void deselectedFeature_withdrawsItsDocument() {
        assertThat(TemplateApplier.withdrawnDocuments(OVERLAY, Set.of("mail", "files"), Set.of("mail")))
                .containsExactly("files.yaml");
    }

    @Test
    void documentNeededByAnotherSelectedFeature_stays() {
        assertThat(TemplateApplier.withdrawnDocuments(OVERLAY, Set.of("files"), Set.of("mail")))
                .containsExactly("files.yaml");
    }

    @Test
    void featureNeverSelected_leavesItsPathAlone() {
        assertThat(TemplateApplier.withdrawnDocuments(OVERLAY, Set.of("mail"), Set.of("mail")))
                .isEmpty();
    }

    @Test
    void firstApply_withdrawsNothing() {
        assertThat(TemplateApplier.withdrawnDocuments(OVERLAY, Set.of(), Set.of("mail")))
                .isEmpty();
    }
}
