package de.mhus.vance.brain.bootstrap;

import de.mhus.vance.age.AgeKeys;
import de.mhus.vance.runner.protocol.TenantKeys;
import de.mhus.vance.shared.home.HomeBootstrapService;
import de.mhus.vance.shared.keystore.KeyPurpose;
import de.mhus.vance.shared.keystore.KeyService;
import de.mhus.vance.shared.password.PasswordPolicyService;
import de.mhus.vance.shared.password.PasswordService;
import de.mhus.vance.shared.project.ProjectService;
import de.mhus.vance.shared.role.RoleBootstrap;
import de.mhus.vance.shared.runner.RunnerBindingService;
import de.mhus.vance.shared.tenant.TenantService;
import de.mhus.vance.shared.user.UserService;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.PublicKey;
import java.util.List;
import java.util.function.UnaryOperator;
import lombok.extern.slf4j.Slf4j;
import org.apache.commons.lang3.StringUtils;
import org.jspecify.annotations.Nullable;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

/**
 * Applies the bootstrap file ({@code vance.bootstrap.file}) at start: tenants,
 * the first admin account, settings, projects and runner registrations. It is
 * the only way into an empty database; everything after that happens in the web
 * UI.
 *
 * <p>Idempotent. Existing accounts and projects are left alone — a password is
 * written when the account is created, or when the file asks for it with
 * {@code resetPassword}. Settings and runner registrations are re-applied on
 * every start, so the file stays the authority for what it names.
 *
 * <p>Unlike the optional init-settings file this one fails the start: a
 * configured file that is missing or wrong must not produce a running server
 * that looks set up and is not.
 *
 * <p>The runner registration is operator input like this file as a whole;
 * no tenant, agent or document can point the brain at another host.
 */
@Service
@Slf4j
public class BootstrapFileLoader {

    private final BootstrapProperties properties;
    private final TenantService tenants;
    private final UserService users;
    private final PasswordService passwords;
    private final PasswordPolicyService passwordPolicy;
    private final RoleBootstrap roles;
    private final HomeBootstrapService homes;
    private final ProjectService projects;
    private final InitSettingsLoader settings;
    private final RunnerBindingService runners;
    private final KeyService keys;
    private final UnaryOperator<@Nullable String> environment;

    @Autowired
    public BootstrapFileLoader(
            BootstrapProperties properties,
            TenantService tenants,
            UserService users,
            PasswordService passwords,
            PasswordPolicyService passwordPolicy,
            RoleBootstrap roles,
            HomeBootstrapService homes,
            ProjectService projects,
            InitSettingsLoader settings,
            RunnerBindingService runners,
            KeyService keys) {
        this(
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
                System::getenv);
    }

    BootstrapFileLoader(
            BootstrapProperties properties,
            TenantService tenants,
            UserService users,
            PasswordService passwords,
            PasswordPolicyService passwordPolicy,
            RoleBootstrap roles,
            HomeBootstrapService homes,
            ProjectService projects,
            InitSettingsLoader settings,
            RunnerBindingService runners,
            KeyService keys,
            UnaryOperator<@Nullable String> environment) {
        this.properties = properties;
        this.tenants = tenants;
        this.users = users;
        this.passwords = passwords;
        this.passwordPolicy = passwordPolicy;
        this.roles = roles;
        this.homes = homes;
        this.projects = projects;
        this.settings = settings;
        this.runners = runners;
        this.keys = keys;
        this.environment = environment;
    }

    /**
     * Applies the configured file; a no-op when none is configured.
     *
     * @throws IllegalStateException when the file is missing, invalid or cannot be applied
     */
    public void applyIfConfigured() {
        String configured = StringUtils.trimToNull(properties.getFile());
        if (configured == null) {
            return;
        }
        Path file = Path.of(configured).toAbsolutePath().normalize();
        try {
            BootstrapFile bootstrap = BootstrapFileParser.parse(Files.readString(file, StandardCharsets.UTF_8));
            Path baseDir = file.getParent();
            for (BootstrapFile.Tenant tenant : bootstrap.tenants()) {
                apply(tenant, baseDir);
            }
        } catch (IOException | RuntimeException e) {
            throw new IllegalStateException("Bootstrap file " + file + ": " + e.getMessage(), e);
        }
        log.info("Bootstrap file {} applied", file);
    }

    private void apply(BootstrapFile.Tenant tenant, Path baseDir) throws IOException {
        String name = tenant.name();
        tenants.ensure(name, tenant.title() == null ? name : tenant.title());
        homes.ensureTenantProject(name);
        tenant.settings().forEach((key, spec) -> settings.apply(name, key, spec));
        if (tenant.admin() != null) {
            applyAdmin(name, tenant.admin());
        }
        // Before the runner registrations: a runner starts only with these keys,
        // and writes its own key (recipientFile) before it reads them. With
        // restart-on-failure both sides converge without anybody copying keys.
        if (tenant.tenantKeysFile() != null) {
            exportKeys(name, baseDir.resolve(tenant.tenantKeysFile()));
        }
        if (tenant.runner() != null) {
            register(name, null, tenant.runner(), baseDir);
        }
        for (BootstrapFile.Project project : tenant.projects()) {
            if (!projects.existsByTenantAndName(name, project.name())) {
                String title = project.title() == null ? project.name() : project.title();
                projects.create(name, project.name(), title, null, null);
            }
            if (project.runner() != null) {
                register(name, project.name(), project.runner(), baseDir);
            }
        }
    }

    private void applyAdmin(String tenant, BootstrapFile.Admin admin) {
        boolean exists = users.existsByTenantAndName(tenant, admin.username());
        if (!exists) {
            users.create(tenant, admin.username(), hashOf(admin), admin.title(), admin.email());
            log.info("Bootstrap: created admin '{}' in tenant '{}'", admin.username(), tenant);
        } else if (admin.resetPassword()) {
            users.setPasswordHash(tenant, admin.username(), hashOf(admin));
            users.resetLoginFailures(tenant, admin.username());
            log.warn(
                    "Bootstrap: password of '{}' in tenant '{}' reset — remove resetPassword from the file",
                    admin.username(),
                    tenant);
        }
        roles.grantTenantAdmin(tenant, admin.username());
    }

    private String hashOf(BootstrapFile.Admin admin) {
        String password = admin.password();
        if (password == null) {
            password = environment.apply(admin.passwordEnv());
            if (StringUtils.isBlank(password)) {
                throw new IllegalArgumentException(
                        "environment variable " + admin.passwordEnv() + " for the admin password is not set");
            }
        }
        passwordPolicy.validate(password);
        return passwords.hash(password);
    }

    private void exportKeys(String tenant, Path target) throws IOException {
        List<PublicKey> publicKeys = keys.getPublicKeys(tenant, KeyPurpose.JWT_SIGNING);
        if (publicKeys.isEmpty()) {
            throw new IllegalStateException("tenant '" + tenant + "' has no signing key");
        }
        StringBuilder pem = new StringBuilder();
        publicKeys.forEach(key -> pem.append(TenantKeys.toPem(key)));
        Path parent = target.getParent();
        if (parent != null) {
            Files.createDirectories(parent);
        }
        Files.writeString(target, pem.toString(), StandardCharsets.UTF_8);
        log.info("Bootstrap: public keys of tenant '{}' written to {}", tenant, target);
    }

    private void register(String tenant, @Nullable String project, BootstrapFile.Runner runner, Path baseDir)
            throws IOException {
        String recipient = runner.recipient();
        if (recipient == null) {
            Path file = baseDir.resolve(runner.recipientFile());
            if (!Files.isRegularFile(file)) {
                throw new IllegalStateException(
                        "recipientFile " + file + " does not exist yet — the runner writes it on its first start");
            }
            recipient = AgeKeys.extractRecipient(Files.readString(file, StandardCharsets.UTF_8));
            if (recipient == null) {
                throw new IllegalStateException("no '# public key:' line in " + file);
            }
        }
        runners.set(tenant, project, runner.id(), runner.url(), recipient);
    }
}
