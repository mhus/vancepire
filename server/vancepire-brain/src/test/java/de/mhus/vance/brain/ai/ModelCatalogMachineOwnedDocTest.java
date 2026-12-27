package de.mhus.vance.brain.ai;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import de.mhus.vance.shared.document.DocumentDocument;
import de.mhus.vance.shared.document.DocumentService;
import de.mhus.vance.shared.home.HomeBootstrapService;
import de.mhus.vance.shared.irismodel.MachineOwnedModelDoc;
import java.util.List;
import org.junit.jupiter.api.Test;

/** What the machine-owned renderer writes must be what the catalog reads. */
class ModelCatalogMachineOwnedDocTest {

    @Test
    void theOutputLimitOfARenderedDocReachesTheModelInfo() {
        String yaml = MachineOwnedModelDoc.render("chat-1", "chat-1", null, null, 1_048_576, 393_216);
        DocumentDocument doc = DocumentDocument.builder()
                .tenantId("acme")
                .projectId(HomeBootstrapService.TENANT_PROJECT_NAME)
                .path(ModelCatalog.AUTO_MODEL_PATH_PREFIX + "gateway/chat-1.yaml")
                .build();
        DocumentService documents = mock(DocumentService.class);
        when(documents.findAllByPathPrefix(ModelCatalog.MODEL_PATH_PREFIX)).thenReturn(List.of());
        when(documents.findAllByPathPrefix(ModelCatalog.AUTO_MODEL_PATH_PREFIX)).thenReturn(List.of(doc));
        when(documents.readContent(doc)).thenReturn(yaml);
        ModelCatalog catalog = new ModelCatalog(documents, new ModelQuirks());
        catalog.refresh();

        assertThat(catalog.lookup("acme", null, "gateway", "chat-1"))
                .get()
                .extracting(ModelInfo::defaultMaxOutputTokens, ModelInfo::maxOutputTokens)
                .containsExactly(32_768, 393_216);
    }
}
