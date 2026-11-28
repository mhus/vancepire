package de.mhus.vance.aitest;

import java.net.InetSocketAddress;
import java.net.Socket;
import java.util.List;
import org.testcontainers.containers.MongoDBContainer;
import org.testcontainers.utility.DockerImageName;

/**
 * Singleton MongoDB testcontainer for the ai-test module. Pinned to a fixed
 * non-default host port (47017) so the brain can connect through a stable URI
 * and so a developer can attach mongosh to it during a paused test run.
 *
 * <p>Started lazily on first call to {@link #uri()} and reused across tests
 * within the same JVM. Each test class is responsible for wiping collections
 * via {@code MongoTemplate} if it needs a fresh database. The container is
 * started without authentication — the brain's MongoTemplate is configured
 * accordingly through {@link #uri()}.
 */
public final class MongoFixture {

    /** Fixed but non-default — Mongo's standard port is 27017. */
    public static final int FIXED_PORT = 47017;

    public static final String DATABASE = "vance-aitest";

    private static volatile MongoDBContainer container;

    private MongoFixture() {}

    public static synchronized String uri() {
        ensureStarted();
        return "mongodb://localhost:" + FIXED_PORT + "/" + DATABASE;
    }

    public static synchronized void start() {
        ensureStarted();
    }

    private static void ensureStarted() {
        if (container != null && container.isRunning()) {
            return;
        }
        // surefire runs with reuseForks=false: each test class gets a
        // fresh JVM, so this fixture starts a new Mongo container per
        // class. The shutdown-hook below calls c.stop() at JVM-exit,
        // but Docker Desktop releases the host port asynchronously —
        // a fast follow-up JVM can hit "port already allocated" on
        // 47017 if it starts before the previous container's port has
        // cleared. Wait for the port to be free before issuing
        // start(), with a generous budget.
        waitForPortFree(FIXED_PORT, 30_000);

        // Pinning the host port keeps the brain's spring config stable across
        // runs and lets a developer reach the same Mongo from outside the JVM.
        @SuppressWarnings("resource")
        MongoDBContainer c = new MongoDBContainer(DockerImageName.parse("mongo:7.0"));
        c.setPortBindings(List.of(FIXED_PORT + ":27017"));
        c.start();
        container = c;
        Runtime.getRuntime().addShutdownHook(new Thread(() -> {
            try {
                c.stop();
            } catch (RuntimeException ignored) {
                // best-effort cleanup at JVM exit
            }
        }, "ai-test-mongo-shutdown"));
    }

    /**
     * Polls until the given host port is closed (no listener) or
     * until {@code timeoutMs} elapses. Probe is a single TCP connect
     * attempt — `Socket.connect` throws when the port is free.
     */
    private static void waitForPortFree(int port, int timeoutMs) {
        long deadline = System.currentTimeMillis() + timeoutMs;
        while (System.currentTimeMillis() < deadline) {
            try (Socket s = new Socket()) {
                s.connect(new InetSocketAddress("127.0.0.1", port), 200);
                // Connect succeeded → port still bound by previous run.
                Thread.sleep(500);
            } catch (Exception e) {
                // Connection refused / timeout → port is free.
                return;
            }
        }
        // Timeout — fall through and let testcontainers report the
        // actual failure with its richer error message.
    }
}
