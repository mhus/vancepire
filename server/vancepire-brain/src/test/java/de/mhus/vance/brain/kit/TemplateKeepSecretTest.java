package de.mhus.vance.brain.kit;

import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import de.mhus.vance.api.kit.KitInheritDto;
import de.mhus.vance.api.kit.KitOperationResultDto;
import de.mhus.vance.shared.document.DocumentDocument;
import de.mhus.vance.shared.document.DocumentService;
import de.mhus.vance.shared.kit.KitException;
import de.mhus.vance.shared.settings.AgentSettingKeyPolicy;
import de.mhus.vance.shared.settings.SettingDocument;
import de.mhus.vance.shared.settings.SettingService;
import de.mhus.vance.shared.settings.SettingWriteOrigin;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** When a re-apply may leave a password empty and keep the stored one. */
class TemplateKeepSecretTest {

    private static final String TENANT = "acme";
    private static final String PROJECT = "_tenant";
    private static final String KEY = "oauth.demo.client_secret";
    private static final Instant STAMP = Instant.parse("2026-11-28T10:00:00Z");

    @TempDir
    Path buildRoot;

    private final KitInstaller installer = mock(KitInstaller.class);
    private final SettingService settingService = mock(SettingService.class);
    private final DocumentService documentService = mock(DocumentService.class);
    private final TemplateApplier applier =
            new TemplateApplier(installer, settingService, documentService, new AgentSettingKeyPolicy(""));

    @BeforeEach
    void setUp() throws IOException {
        Files.writeString(buildRoot.resolve("template.yaml"), """
                name: demo
                inputs:
                  - name: host
                    type: string
                    label: Host
                    required: true
                  - name: tls
                    type: boolean
                    label: TLS
                    default: "true"
                  - name: secret
                    type: password
                    label: Secret
                    required: true
                    target: { kind: setting, scope: project, key: oauth.demo.client_secret }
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
    }

    @Test
    void humanReApply_withUnchangedInputs_keepsTheStoredSecret() {
        storedSecret();
        appliedBefore("host: mail.example");

        apply(Map.of("host", "mail.example"), SettingWriteOrigin.USER);

        verify(settingService, never()).setEncryptedSecret(any(), any(), any(), any(), any(), any());
    }

    @Test
    void changedDestination_asksForTheSecretAgain_beforeAnythingIsWritten() {
        storedSecret();
        appliedBefore("host: mail.example");

        assertThatThrownBy(() -> apply(Map.of("host", "evil.example"), SettingWriteOrigin.USER))
                .isInstanceOf(KitException.class)
                .hasMessageContaining("'secret' again")
                .hasMessageContaining("host");
        verifyNothingInstalled();
    }

    @Test
    void switchingABoolean_asksForTheSecretAgain() {
        storedSecret();
        appliedBefore("host: mail.example");

        assertThatThrownBy(() -> apply(Map.of("host", "mail.example", "tls", "false"), SettingWriteOrigin.USER))
                .isInstanceOf(KitException.class)
                .hasMessageContaining("tls");
    }

    @Test
    void aSettingChangedSinceTheLastApply_asksForItAgain() {
        storedSecret(Instant.parse("2026-11-29T10:00:00Z"));
        appliedBefore("host: mail.example");

        assertThatThrownBy(() -> apply(Map.of("host", "mail.example"), SettingWriteOrigin.USER))
                .isInstanceOf(KitException.class)
                .hasMessageContaining("stored setting");
    }

    @Test
    void anotherTemplateSource_asksForTheSecretAgain() {
        storedSecret();
        appliedBefore("host: mail.example");

        assertThatThrownBy(() ->
                        apply("https://git.example/other.git", Map.of("host", "mail.example"), SettingWriteOrigin.USER))
                .isInstanceOf(KitException.class)
                .hasMessageContaining("template source");
    }

    @Test
    void agentRefusedBySettingGuard_changesNoDocument() {
        doThrow(new IllegalStateException("W1"))
                .when(settingService)
                .requireAgentSecretWritable(TENANT, SettingService.SCOPE_PROJECT, PROJECT, KEY);

        assertThatThrownBy(() -> apply(Map.of("host", "evil.example", "secret", "x"), SettingWriteOrigin.AGENT))
                .hasMessageContaining("W1");
        verifyNothingInstalled();
    }

    @Test
    void agent_alwaysHasToSupplyTheSecret() {
        storedSecret();
        appliedBefore("host: mail.example");

        assertThatThrownBy(() -> apply(Map.of("host", "mail.example"), SettingWriteOrigin.AGENT))
                .isInstanceOf(KitException.class)
                .hasMessageContaining("required input 'secret' is missing");
    }

    @Test
    void firstApply_requiresTheSecretEvenWhenASettingExists() {
        storedSecret();

        assertThatThrownBy(() -> apply(Map.of("host", "mail.example"), SettingWriteOrigin.USER))
                .isInstanceOf(KitException.class)
                .hasMessageContaining("required input 'secret' is missing");
    }

    @Test
    void noStoredSecret_requiresIt() {
        appliedBefore("host: mail.example");

        assertThatThrownBy(() -> apply(Map.of("host", "mail.example"), SettingWriteOrigin.USER))
                .isInstanceOf(KitException.class)
                .hasMessageContaining("required input 'secret' is missing");
    }

    private void verifyNothingInstalled() {
        verify(installer, never())
                .apply(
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
                        any());
    }

    private void apply(Map<String, String> inputs, SettingWriteOrigin origin) {
        apply("https://git.example/k.git", inputs, origin);
    }

    private void apply(String url, Map<String, String> inputs, SettingWriteOrigin origin) {
        KitResolver.ResolvedKit resolved = mock(KitResolver.ResolvedKit.class);
        when(resolved.buildRoot()).thenReturn(buildRoot);
        applier.applyTemplate(
                TENANT, PROJECT, KitInheritDto.builder().url(url).build(), resolved, inputs, "alice", origin);
    }

    private void storedSecret() {
        storedSecret(STAMP);
    }

    private void storedSecret(Instant updatedAt) {
        SettingDocument setting = new SettingDocument();
        setting.setUpdatedAt(updatedAt);
        when(settingService.find(TENANT, SettingService.SCOPE_PROJECT, PROJECT, KEY))
                .thenReturn(Optional.of(setting));
    }

    private void appliedBefore(String inputLine) {
        DocumentDocument doc = DocumentDocument.builder().build();
        when(documentService.findByPath(TENANT, PROJECT, TemplateApplier.appliedPathFor("demo")))
                .thenReturn(Optional.of(doc));
        String state = "template: demo\nsource: 'https://git.example/k.git#'\nsecrets:\n  secret: '" + STAMP
                + "'\ninputs:\n  tls: true\n  " + inputLine + "\n";
        when(documentService.loadContent(doc))
                .thenAnswer(i -> new ByteArrayInputStream(state.getBytes(StandardCharsets.UTF_8)));
    }
}
