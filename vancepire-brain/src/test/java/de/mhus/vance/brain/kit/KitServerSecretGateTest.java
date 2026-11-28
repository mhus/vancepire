package de.mhus.vance.brain.kit;

import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import de.mhus.vance.api.kit.KitSourceDto;
import de.mhus.vance.api.kit.KitSourceType;
import de.mhus.vance.shared.kit.KitException;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Which sources may deliver a credential encrypted with this server's key —
 * {@code encoding: server}.
 */
class KitServerSecretGateTest {

    private final KitServerSecretGate gate = new KitServerSecretGate();

    @Test
    void vaultEncodedCredentialFromGit_passes(@TempDir Path kit) throws IOException {
        writeSetting(kit, "some.apiKey", """
                type: PASSWORD
                value: "<vault blob>"
                """);

        assertThatCode(() -> gate.enforce(kit, source(KitSourceType.GIT)))
                .doesNotThrowAnyException();
    }

    @Test
    void serverEncryptedCredentialFromAProjectSource_passes(@TempDir Path kit) throws IOException {
        // Both ends of a project-to-project transfer read the same server key,
        // so the blob is the wire form — nothing is
        // decrypted on the way, not even into the temporary build directory.
        writeSetting(kit, "smtp.pass", """
                type: PASSWORD
                encoding: server
                value: "<server blob>"
                """);

        assertThatCode(() -> gate.enforce(kit, source(KitSourceType.PROJECT)))
                .doesNotThrowAnyException();
    }

    @Test
    void serverEncryptedCredentialFromGit_isRefused(@TempDir Path kit) throws IOException {
        // Not because it would be exposed — it is encrypted — but because it
        // would be unopenable anywhere else. Committed to a repository, this
        // kit installs everywhere as a credential nothing can read, and the
        // first symptom is an opaque failure from whatever consumes it.
        writeSetting(kit, "smtp.pass", """
                type: PASSWORD
                encoding: server
                value: "<server blob>"
                """);

        assertThatThrownBy(() -> gate.enforce(kit, source(KitSourceType.GIT)))
                .isInstanceOf(KitException.class)
                .hasMessageContaining("smtp.pass.yaml")
                .hasMessageContaining("encoding: server")
                .hasMessageContaining("PROJECT");
    }

    @Test
    void kitWithoutSettings_passes(@TempDir Path kit) {
        // The common shape; the gate must not require the directory to exist.
        assertThatCode(() -> gate.enforce(kit, source(KitSourceType.GIT)))
                .doesNotThrowAnyException();
    }

    @Test
    void theEncodingInADescription_doesNotTrip(@TempDir Path kit) throws IOException {
        // Why the gate parses instead of searching for the word.
        writeSetting(kit, "some.apiKey", """
                type: PASSWORD
                value: "<vault blob>"
                description: "encoding: server is not allowed for this kit"
                """);

        assertThatCode(() -> gate.enforce(kit, source(KitSourceType.GIT)))
                .doesNotThrowAnyException();
    }

    @Test
    void nonSettingFilesAreIgnored(@TempDir Path kit) throws IOException {
        Files.createDirectories(kit.resolve(KitInstaller.SETTINGS_DIR));
        Files.writeString(kit.resolve(KitInstaller.SETTINGS_DIR).resolve("README.md"),
                "encoding: server");

        assertThatCode(() -> gate.enforce(kit, source(KitSourceType.GIT)))
                .doesNotThrowAnyException();
    }

    private static void writeSetting(Path kit, String key, String yaml) throws IOException {
        Path dir = kit.resolve(KitInstaller.SETTINGS_DIR);
        Files.createDirectories(dir);
        Files.writeString(dir.resolve(key + KitInstaller.SETTING_FILE_SUFFIX), yaml);
    }

    private static KitSourceDto source(KitSourceType type) {
        return KitSourceDto.builder().id("test-source").type(type).build();
    }
}
