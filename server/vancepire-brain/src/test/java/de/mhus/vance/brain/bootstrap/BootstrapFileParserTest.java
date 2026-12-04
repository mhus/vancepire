package de.mhus.vance.brain.bootstrap;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;

class BootstrapFileParserTest {

    @Test
    void fullFile_isRead() {
        BootstrapFile file = BootstrapFileParser.parse("""
                tenants:
                  lab:
                    title: Lab
                    admin: { username: admin, passwordEnv: PW, resetPassword: true }
                    settings:
                      ai.default.provider: { type: STRING, value: anthropic }
                    tenantKeysFile: shared/keys.pem
                    runner: { id: lab, url: "http://runner:9840", recipientFile: shared/id }
                    projects:
                      plain:
                      other:
                        runner: { id: other, url: "http://other:9840", recipient: age1abc }
                """);

        BootstrapFile.Tenant tenant = file.tenants().getFirst();
        assertThat(tenant.name()).isEqualTo("lab");
        assertThat(tenant.admin().passwordEnv()).isEqualTo("PW");
        assertThat(tenant.admin().resetPassword()).isTrue();
        assertThat(tenant.settings()).containsOnlyKeys("ai.default.provider");
        assertThat(tenant.runner().recipientFile()).isEqualTo("shared/id");
        assertThat(tenant.projects()).extracting(BootstrapFile.Project::name).containsExactly("plain", "other");
        assertThat(tenant.projects().getLast().runner().recipient()).isEqualTo("age1abc");
    }

    @Test
    void unknownKey_isAnError() {
        assertThatThrownBy(() -> BootstrapFileParser.parse("tenants: { lab: { admn: {} } }"))
                .hasMessageContaining("tenants.lab")
                .hasMessageContaining("admn");
    }

    @Test
    void adminNeedsExactlyOnePasswordSource() {
        assertThatThrownBy(() -> BootstrapFileParser.parse("tenants: { lab: { admin: { username: a } } }"))
                .hasMessageContaining("passwordEnv");
        assertThatThrownBy(() -> BootstrapFileParser.parse(
                        "tenants: { lab: { admin: { username: a, password: x, passwordEnv: Y } } }"))
                .hasMessageContaining("exactly one");
    }

    @Test
    void emptyFile_isAnError() {
        assertThatThrownBy(() -> BootstrapFileParser.parse("")).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> BootstrapFileParser.parse("tenants: {}")).hasMessageContaining("at least one tenant");
    }

    @Test
    void shippedExample_parses() throws Exception {
        String example = Files.readString(Path.of("../../bootstrap.example.yaml"));

        assertThat(BootstrapFileParser.parse(example).tenants()).hasSize(1);
    }
}
