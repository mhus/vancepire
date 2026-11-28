package de.mhus.vance.aitest;

import de.mhus.vance.runner.RunnerConfig;
import de.mhus.vance.runner.RunnerIdentity;
import de.mhus.vance.runner.RunnerMain;
import de.mhus.vance.runner.RunnerServer;
import de.mhus.vance.runner.RunnerWorkspace;
import de.mhus.vance.shared.keystore.KeyPurpose;
import de.mhus.vance.shared.keystore.KeyService;
import de.mhus.vance.shared.tenant.TenantService;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.PublicKey;
import java.time.Clock;
import java.util.AbstractList;
import java.util.List;
import java.util.function.Supplier;
import org.springframework.test.context.DynamicPropertyRegistry;

/**
 * The runner of an E2E brain, in the test JVM. The brain has no workspace of its own: file and
 * exec work goes to a runner, which a single-node installation configures as the central fallback
 * ({@code vance.runner.fallback.*}). This fixture is that runner — the real {@link RunnerServer}
 * and its operations on a temporary data directory, shared by every tenant
 * ({@code VANCE_RUNNER_TENANT=*}) and trusting the brain's system signing key.
 *
 * <p>Use it from a test class in two steps: {@link #configure} in the
 * {@code @DynamicPropertySource} method, {@link #trust} once the context is up (the system key
 * is created when the brain boots, so it cannot be handed over earlier). The runner lives until
 * the JVM ends — each test class runs in a JVM of its own.
 */
public final class InProcessRunner {

    static final String RUNNER_ID = "aitest-runner";

    private static InProcessRunner instance;

    private final RunnerServer server;
    private final Path dataDir;
    private final RunnerWorkspace workspace;
    private final String recipient;
    private volatile Supplier<List<PublicKey>> keys = List::of;

    private InProcessRunner() {
        try {
            Path root = Files.createTempDirectory("aitest-runner");
            Path identityFile = root.resolve("runner.identity");
            dataDir = root.resolve("data");
            RunnerIdentity identity = RunnerIdentity.loadOrCreate(identityFile);
            RunnerConfig config = new RunnerConfig(
                    RUNNER_ID,
                    RunnerConfig.ALL_TENANTS,
                    0,
                    root.resolve("data"),
                    identityFile,
                    root.resolve("keys.pem"),
                    256L << 20);
            workspace = new RunnerWorkspace(root.resolve("data"), null);
            // The key list is read on every call: the brain's system key exists only after its boot.
            List<PublicKey> live = new AbstractList<>() {
                @Override
                public PublicKey get(int index) {
                    return keys.get().get(index);
                }

                @Override
                public int size() {
                    return keys.get().size();
                }
            };
            server = new RunnerServer(
                    config, identity, live, RunnerMain.operations(config, workspace), Clock.systemUTC());
            server.start();
            recipient = identity.recipient();
            Runtime.getRuntime()
                    .addShutdownHook(new Thread(
                            () -> {
                                server.close();
                                workspace.close();
                            },
                            "aitest-runner-shutdown"));
        } catch (IOException e) {
            throw new UncheckedIOException("cannot start the in-process runner", e);
        }
    }

    /** Where the runner keeps the RootDirs of its projects. */
    public static Path dataDir() {
        return get().dataDir;
    }

    private static synchronized InProcessRunner get() {
        if (instance == null) {
            instance = new InProcessRunner();
        }
        return instance;
    }

    /** Points the brain's central fallback ({@code vance.runner.fallback.*}) at the runner. */
    public static void configure(DynamicPropertyRegistry registry) {
        InProcessRunner runner = get();
        registry.add("vance.runner.fallback.id", () -> RUNNER_ID);
        registry.add("vance.runner.fallback.url", () -> "http://localhost:" + runner.server.port());
        registry.add("vance.runner.fallback.recipient", () -> runner.recipient);
    }

    /** Lets the runner accept tokens signed with the brain's system key. Call once the context is up. */
    public static void trust(KeyService keyService) {
        get().keys = () -> keyService.getPublicKeys(TenantService.SYSTEM_TENANT, KeyPurpose.JWT_SIGNING);
    }
}
