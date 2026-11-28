package de.mhus.vance.brain.kit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import de.mhus.vance.api.kit.KitSecretEncoding;
import de.mhus.vance.api.settings.SettingType;
import de.mhus.vance.shared.kit.KitException;
import org.junit.jupiter.api.Test;

/**
 * The {@code encoding:} line of {@code settings/<key>.yaml} — how a kit says
 * whether its credential is a vault blob or the credential itself.
 *
 * <p>See {@code specification/public/kits.md} §9.
 */
class KitSettingEncodingTest {

    @Test
    void absentEncoding_meansVault() {
        // The compatibility guarantee: every kit written before the field
        // existed keeps needing a vault password, and none of them changed
        // meaning by this field being added.
        KitYamlMapper.ParsedSetting parsed = KitYamlMapper.parseSetting("""
                type: PASSWORD
                value: "<blob>"
                """, "api_token.yaml");

        assertThat(parsed.encoding()).isEqualTo(KitSecretEncoding.VAULT);
    }

    @Test
    void unknownEncoding_isRefusedRatherThanTakenAsVault() {
        // A typo in a security-relevant field. Falling back to the default
        // would turn `servre` into a decryption failure several layers away,
        // with a message about a vault blob and no hint at the real cause.
        assertThatThrownBy(() -> KitYamlMapper.parseSetting("""
                type: PASSWORD
                encoding: servre
                value: "sk-live-abc"
                """, "api_token.yaml"))
                .isInstanceOf(KitException.class)
                .hasMessageContaining("unknown setting encoding 'servre'")
                .hasMessageContaining("vault, server");
    }

    @Test
    void encodingOnAnUnencryptedType_isRefused() {
        // Nothing to encode, so writing the line means the author believed
        // something about this file that is not true — most likely that it
        // would be encrypted. Ignoring it would leave that belief intact.
        assertThatThrownBy(() -> KitYamlMapper.parseSetting("""
                type: STRING
                encoding: server
                value: hello
                """, "greeting.yaml"))
                .isInstanceOf(KitException.class)
                .hasMessageContaining("only meaningful for an encrypted setting type");
    }

    @Test
    void writeSetting_omitsTheDefault() {
        // So an export keeps producing byte-for-byte the file it always did.
        String yaml = KitYamlMapper.writeSetting(new KitYamlMapper.ParsedSetting(
                SettingType.PASSWORD, "<blob>", "a token"));

        assertThat(yaml).doesNotContain("encoding");
    }
}
