package de.mhus.vance.brain.bootstrap;

import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import de.mhus.vance.age.AgeKeys;
import de.mhus.vance.shared.home.HomeBootstrapService;
import de.mhus.vance.shared.keystore.KeyService;
import de.mhus.vance.shared.password.PasswordPolicyService;
import de.mhus.vance.shared.password.PasswordService;
import de.mhus.vance.shared.project.ProjectService;
import de.mhus.vance.shared.role.RoleBootstrap;
import de.mhus.vance.shared.runner.RunnerBindingService;
import de.mhus.vance.shared.tenant.TenantService;
import de.mhus.vance.shared.user.UserService;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.Map;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class BootstrapFileLoaderTest {

    private static final String ADMIN = """
            tenants:
              lab:
                admin: { username: admin, passwordEnv: PW }
            """;

    private final BootstrapProperties properties = new BootstrapProperties();
    private final TenantService tenants = mock(TenantService.class);
    private final UserService users = mock(UserService.class);
    private final PasswordService passwords = mock(PasswordService.class);
    private final PasswordPolicyService passwordPolicy = mock(PasswordPolicyService.class);
    private final RoleBootstrap roles = mock(RoleBootstrap.class);
    private final HomeBootstrapService homes = mock(HomeBootstrapService.class);
    private final ProjectService projects = mock(ProjectService.class);
    private final InitSettingsLoader settings = mock(InitSettingsLoader.class);
    private final RunnerBindingService runners = mock(RunnerBindingService.class);
    private final KeyService keys = mock(KeyService.class);
    private final Map<String, String> env = new HashMap<>();

    @TempDir
    Path dir;

    private BootstrapFileLoader loader;

    @BeforeEach
    void setUp() {
        loader = new BootstrapFileLoader(
                properties,
                tenants,
                users,
                passwords,
                passwordPolicy,
                roles,
                homes,
                projects,
                settings,
                runners,
                keys,
                env::get);
        when(passwords.hash(anyString())).thenAnswer(call -> "hash:" + call.getArgument(0));
    }

    private void file(String content) throws Exception {
        Path path = dir.resolve("bootstrap.yaml");
        Files.writeString(path, content);
        properties.setFile(path.toString());
    }

    @Test
    void noFileConfigured_doesNothing() {
        loader.applyIfConfigured();

        verifyNoInteractions(tenants, users, runners);
    }

    @Test
    void missingFile_stopsTheStart() {
        properties.setFile(dir.resolve("nope.yaml").toString());

        assertThatThrownBy(loader::applyIfConfigured).isInstanceOf(IllegalStateException.class);
    }

    @Test
    void newAdmin_isCreatedAsTenantAdmin() throws Exception {
        env.put("PW", "a long passphrase");
        file(ADMIN);

        loader.applyIfConfigured();

        verify(tenants).ensure("lab", "lab");
        verify(homes).ensureTenantProject("lab");
        verify(users).create("lab", "admin", "hash:a long passphrase", null, null);
        verify(roles).grantTenantAdmin("lab", "admin");
    }

    @Test
    void existingAdmin_keepsThePassword() throws Exception {
        when(users.existsByTenantAndName("lab", "admin")).thenReturn(true);
        file(ADMIN);

        // No environment variable needed once the account exists.
        loader.applyIfConfigured();

        verify(users, never()).create(any(), any(), any(), any(), any());
        verify(users, never()).setPasswordHash(any(), any(), any());
    }

    @Test
    void resetPassword_overwritesAndUnlocks() throws Exception {
        when(users.existsByTenantAndName("lab", "admin")).thenReturn(true);
        file("""
                tenants:
                  lab:
                    admin: { username: admin, password: another passphrase, resetPassword: true }
                """);

        loader.applyIfConfigured();

        verify(users).setPasswordHash("lab", "admin", "hash:another passphrase");
        verify(users).resetLoginFailures("lab", "admin");
    }

    @Test
    void missingPasswordVariable_stopsTheStart() throws Exception {
        file(ADMIN);

        assertThatThrownBy(loader::applyIfConfigured).hasMessageContaining("PW");
        verify(users, never()).create(any(), any(), any(), any(), any());
    }

    @Test
    void runner_readsTheRecipientFromTheIdentityFile() throws Exception {
        AgeKeys.AgeKeyPair pair = AgeKeys.generateKeyPair();
        Files.writeString(
                dir.resolve("runner.identity"), "# public key: " + pair.recipient() + "\n" + pair.identity() + "\n");
        file("""
                tenants:
                  lab:
                    runner: { id: lab, url: "http://runner:9840", recipientFile: runner.identity }
                    projects:
                      second:
                        runner: { id: other, url: "http://other:9840", recipient: age1abc }
                """);

        loader.applyIfConfigured();

        verify(runners).set("lab", null, "lab", "http://runner:9840", pair.recipient());
        verify(projects).create("lab", "second", "second", null, null);
        verify(runners).set("lab", "second", "other", "http://other:9840", "age1abc");
    }

    @Test
    void runnerWithoutIdentityFileYet_stopsTheStart() throws Exception {
        file("""
                tenants:
                  lab:
                    runner: { id: lab, url: "http://runner:9840", recipientFile: runner.identity }
                """);

        assertThatThrownBy(loader::applyIfConfigured).hasMessageContaining("first start");
        verify(runners, never()).set(any(), eq(null), any(), any(), any());
    }

    @Test
    void settings_goThroughTheSettingsLoader() throws Exception {
        file("""
                tenants:
                  lab:
                    settings:
                      ai.default.provider: { type: STRING, value: anthropic }
                """);

        loader.applyIfConfigured();

        verify(settings).apply("lab", "ai.default.provider", Map.of("type", "STRING", "value", "anthropic"));
    }
}
