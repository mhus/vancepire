package de.mhus.vance.brain.kit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import de.mhus.vance.api.kit.KitInheritDto;
import de.mhus.vance.api.kit.KitOperationResultDto;
import de.mhus.vance.shared.document.DocumentDocument;
import de.mhus.vance.shared.document.DocumentService;
import de.mhus.vance.shared.settings.AgentSettingKeyPolicy;
import de.mhus.vance.shared.settings.SettingService;
import de.mhus.vance.shared.settings.SettingWriteOrigin;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** What a re-apply hands to {@link KitInstaller#withdrawDocuments}, given the record of the apply before. */
class TemplateReApplyDocumentsTest {

    private static final String TENANT = "acme";
    private static final String PROJECT = "_tenant";

    @TempDir
    Path buildRoot;

    private final KitInstaller installer = mock(KitInstaller.class);
    private final DocumentService documentService = mock(DocumentService.class);
    private final TemplateApplier applier =
            new TemplateApplier(installer, mock(SettingService.class), documentService, new AgentSettingKeyPolicy(""));

    @BeforeEach
    void setUp() throws IOException {
        Files.writeString(buildRoot.resolve("template.yaml"), """
                name: demo
                inputs:
                  - name: features
                    type: multiselect
                    label: Features
                    required: true
                    choices:
                      - { value: mail, label: Mail, default: true }
                      - { value: files, label: Files, default: false }
                documents:
                  - { path: mail.yaml, requires: mail }
                  - { path: files.yaml, requires: files }
                """);
        when(installer.apply(
                        any(),
                        any(),
                        any(),
                        any(),
                        any(),
                        anyBoolean(),
                        anyBoolean(),
                        any(),
                        anyBoolean(),
                        any(),
                        any()))
                .thenReturn(KitOperationResultDto.builder().build());
        when(installer.withdrawDocuments(any(), any(), any()))
                .thenReturn(new KitInstaller.WithdrawResult(List.of("files.yaml"), List.of()));
        DocumentDocument state = DocumentDocument.builder().build();
        when(documentService.findByPath(TENANT, PROJECT, TemplateApplier.appliedPathFor("demo")))
                .thenReturn(Optional.of(state));
        when(documentService.loadContent(state))
                .thenAnswer(i -> new ByteArrayInputStream("""
                        template: demo
                        inputs:
                          features: [mail, files]
                        installed:
                          mail.yaml: aaa
                          files.yaml: bbb
                        """.getBytes(StandardCharsets.UTF_8)));
    }

    @Test
    void deselectedFeature_isWithdrawnWithTheHashItWasInstalledWith() {
        KitOperationResultDto result = apply(Map.of("features", "[\"mail\"]"));

        verify(installer).withdrawDocuments(eq(TENANT), eq(PROJECT), eq(Map.of("files.yaml", "bbb")));
        assertThat(result.getDocumentsRemoved()).containsExactly("files.yaml");
    }

    @Test
    void selectionLeftOut_keepsThePreviousOne() {
        apply(Map.of());

        verify(installer, never()).withdrawDocuments(any(), any(), any());
    }

    private KitOperationResultDto apply(Map<String, String> inputs) {
        KitResolver.ResolvedKit resolved = mock(KitResolver.ResolvedKit.class);
        when(resolved.buildRoot()).thenReturn(buildRoot);
        return applier.applyTemplate(
                        TENANT,
                        PROJECT,
                        KitInheritDto.builder().url("https://git.example/k.git").build(),
                        resolved,
                        inputs,
                        "alice",
                        SettingWriteOrigin.USER)
                .installer();
    }
}
