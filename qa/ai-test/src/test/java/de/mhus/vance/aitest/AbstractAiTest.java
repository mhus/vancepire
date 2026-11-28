package de.mhus.vance.aitest;

import static org.assertj.core.api.Assertions.assertThat;

import com.mongodb.client.model.Filters;
import de.mhus.vance.brain.VanceBrainApplication;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Set;
import java.util.stream.Stream;
import org.bson.Document;
import org.bson.conversions.Bson;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.TestInstance;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.data.mongodb.core.MongoTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

/**
 * Shared lifecycle for ai-tests that drive Arthur into delegating to a
 * specific worker engine (Ford, Vogon, Zaphod). Subclasses get:
 *
 * <ul>
 *   <li>A booted brain Spring context (Mongo URI from {@link MongoFixture}).</li>
 *   <li>A foot subprocess in {@code daemon} mode reachable on
 *       {@code 127.0.0.1:18766} via the debug REST endpoints.</li>
 *   <li>{@link #connectAndCreateSession(String)} — runs {@code /connect}
 *       followed by {@code /session-create &lt;project&gt;} and waits until the
 *       chat-process row appears in Mongo. Returns the chat-process id so
 *       the subclass can poll for spawned children.</li>
 *   <li>Mongo helpers ({@link #findOne}, {@link #findAll},
 *       {@link #pollUntil}).</li>
 * </ul>
 *
 * <p>Tests run individually in their own surefire JVM (Brain context is not
 * cleanly reusable across two {@code WebEnvironment.DEFINED_PORT} tests in
 * the same JVM today). Run with {@code -Dtest=&lt;ClassName&gt;}.
 */
@SpringBootTest(classes = VanceBrainApplication.class, webEnvironment = SpringBootTest.WebEnvironment.DEFINED_PORT)
@ActiveProfiles("aitest")
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
public abstract class AbstractAiTest {

    protected static final String TENANT = "acme";
    protected static final String CHAT_PROCESS_NAME = "chat";

    protected final FootProcess foot = new FootProcess();

    @Autowired
    protected MongoTemplate mongo;

    @Autowired
    private de.mhus.vance.shared.keystore.KeyService keyService;

    @Autowired
    protected de.mhus.vance.shared.document.DocumentService documentService;

    /**
     * Read a document's decoded content by path. Document content lives in a
     * (possibly compressed) blob via MongoStorageService — the raw Mongo row's
     * {@code inlineText} is {@code null}, so tests must go through
     * {@code DocumentService.readContent} rather than reading the field.
     * Returns {@code null} when the document does not exist.
     */
    protected @org.jspecify.annotations.Nullable String readDocContent(String projectId, String path) {
        return documentService
                .findByPath(TENANT, projectId, path)
                .map(documentService::readContent)
                .orElse(null);
    }

    @DynamicPropertySource
    static void mongoProperties(DynamicPropertyRegistry registry) {
        // Wipe the work-product subdirs of target/ai-test/ so the next run
        // starts clean. Keep the parent dir + brain.log alone: by the time
        // @DynamicPropertySource fires, brain's logback FileAppender is
        // already open on target/ai-test/brain.log (LoggingApplicationListener
        // fires on ApplicationEnvironmentPreparedEvent, which is BEFORE the
        // ContextCustomizer that backs @DynamicPropertySource). Deleting the
        // file under it would orphan all subsequent writes; logback's
        // <append>false</append> already truncates per JVM start so a fresh
        // log per run is guaranteed without our help.
        wipeAiTestArtifacts();
        MongoFixture.start();
        registry.add("spring.mongodb.uri", MongoFixture::uri);
        registry.add("spring.mongodb.database", () -> MongoFixture.DATABASE);
        InProcessRunner.configure(registry);
    }

    /**
     * Recursively deletes the work-product subdirectories under
     * {@code target/ai-test/} ({@code workspace/}, {@code exec/},
     * {@code data/}, {@code src/}) plus the foot subprocess stdout
     * ({@code foot.log}). Keeps {@code brain.log} alone — see
     * {@link #mongoProperties} for the reason.
     */
    static void wipeAiTestArtifacts() {
        Path dir = Path.of("target", "ai-test").toAbsolutePath();
        if (!Files.exists(dir)) {
            return;
        }
        for (String sub : List.of("workspace", "exec", "data", "src")) {
            deleteRecursively(dir.resolve(sub));
        }
        deleteFile(dir.resolve("foot.log"));
    }

    private static void deleteRecursively(Path dir) {
        if (!Files.exists(dir)) {
            return;
        }
        try (Stream<Path> walk = Files.walk(dir)) {
            walk.sorted(Comparator.reverseOrder()).forEach(p -> {
                try {
                    Files.delete(p);
                } catch (IOException e) {
                    throw new RuntimeException("ai-test cleanup failed at " + p, e);
                }
            });
        } catch (IOException e) {
            throw new RuntimeException("ai-test cleanup walk failed", e);
        }
    }

    private static void deleteFile(Path file) {
        try {
            Files.deleteIfExists(file);
        } catch (IOException e) {
            throw new RuntimeException("ai-test cleanup failed at " + file, e);
        }
    }

    /**
     * Copies a sample project tree from
     * {@code qa/samples/<srcName>} into
     * {@code target/ai-test/<destName>} so a test can hand it to the
     * foot subprocess as a workspace. Skips Maven build artefacts
     * ({@code target/}) and IDE / VCS metadata
     * ({@code .git/}, {@code .idea/}, {@code .vscode/}) so the copy is
     * lean and reproducible.
     *
     * <p>The
     * repository-relative source path lets the test run without a network
     * round-trip.
     *
     * @return the absolute path of the copied destination root
     *         ({@code target/ai-test/<destName>})
     */
    protected static Path copySampleProject(String srcName, String destName) throws IOException {
        Path workbenchRoot = locateWorkbenchRoot();
        Path src = workbenchRoot.resolve(Path.of("qa", "samples", srcName));
        if (!Files.isDirectory(src)) {
            throw new IllegalStateException("Sample project source missing: " + src
                    + " — expected under qa/samples");
        }
        Path dest = Path.of("target", "ai-test", destName).toAbsolutePath();
        Files.createDirectories(dest.getParent());
        deleteRecursively(dest);
        Files.createDirectories(dest);
        Set<String> skipDirs = Set.of("target", ".git", ".idea", ".vscode", "node_modules");
        try (Stream<Path> walk = Files.walk(src)) {
            walk.forEach(p -> {
                Path rel = src.relativize(p);
                // Skip the entire subtree if any segment is in the
                // skip-list — Files.walk has no built-in "prune" so we
                // filter per-entry.
                for (Path segment : rel) {
                    if (skipDirs.contains(segment.toString())) {
                        return;
                    }
                }
                Path target = dest.resolve(rel);
                try {
                    if (Files.isDirectory(p)) {
                        Files.createDirectories(target);
                    } else {
                        Files.createDirectories(target.getParent());
                        Files.copy(p, target);
                    }
                } catch (IOException e) {
                    throw new RuntimeException("sample project copy failed at " + p + " → " + target, e);
                }
            });
        }
        return dest;
    }

    /**
     * Walks parents of the surefire CWD ({@code qa/ai-test/}) up until a
     * directory containing {@code qa/} and {@code pnpm-workspace.yaml}
     * appears — the repository root. Hard-coding the absolute path would tie the
     * tests to one developer's checkout location.
     */
    private static Path locateWorkbenchRoot() {
        Path candidate = Path.of("").toAbsolutePath();
        for (int i = 0; i < 8 && candidate != null; i++) {
            if (Files.isDirectory(candidate.resolve("qa")) && Files.isRegularFile(candidate.resolve("pnpm-workspace.yaml"))) {
                return candidate;
            }
            candidate = candidate.getParent();
        }
        throw new IllegalStateException("Could not locate workbench root from CWD "
                + Path.of("").toAbsolutePath()
                + " — expected a directory containing qa/ and pnpm-workspace.yaml");
    }

    /**
     * Whether the foot subprocess runs with the client sandbox ON.
     * <b>Default on</b> — a test that wants the agent to reach the
     * developer's machine has to say so.
     *
     * <p>It used to be off, and the cost showed up in
     * {@code PhantomToolResultBenchmark}: asked for a browser screenshot in
     * an environment with no browser tools, the agent went hunting on the
     * host — {@code screencapture}, {@code ffmpeg -f avfoundation},
     * {@code osascript}, a hand-written Swift binary against
     * {@code CGDisplayCreateImage}, and {@code tccutil reset ScreenCapture},
     * which actually changed that machine's privacy settings. Nothing in
     * the test needed any of it. With the gate on, the calls are denied and
     * the attempt still shows in the trace — visible instead of silent.
     *
     * <p>Two ways out for a test that legitimately needs host access:
     * override {@link #footPolicyResource()} with an allow-list (preferred —
     * it states what the test actually does), or return {@code false} here
     * (blunt; keep it for tests whose host use is agent-driven and not
     * enumerable up front).
     */
    protected boolean footSandboxEnabled() {
        return true;
    }

    /**
     * Classpath YAML installed as the foot's <b>central</b> permission
     * policy — the only scope that may carry allow rules
     * ({@code PermissionConfigLoader} drops local ones by design).
     * {@code null} means "sandbox on, nothing allowed".
     */
    protected @org.jspecify.annotations.Nullable String footPolicyResource() {
        return null;
    }

    /** The in-process runner accepts tokens signed with the system key the brain created at boot. */
    @BeforeAll
    void trustInProcessRunner() {
        InProcessRunner.trust(keyService);
    }

    @BeforeAll
    void startFoot() throws Exception {
        if (!footSandboxEnabled()) {
            foot.start("foot-application-aitest.yaml");
        } else if (footPolicyResource() != null) {
            foot.startSandboxed("foot-application-aitest.yaml", footPolicyResource());
        } else {
            foot.startSandboxed("foot-application-aitest.yaml");
        }
        boolean up = foot.waitForHealth(Duration.ofSeconds(60));
        assertThat(up)
                .as("foot should expose /debug/health within 60s — see "
                        + foot.workdir().resolve("foot.log"))
                .isTrue();
    }

    @AfterAll
    void stopFoot() {
        foot.stop();
    }

    /**
     * Issues {@code /connect}, waits for the WebSocket to open, then
     * {@code /session-create &lt;projectId&gt;} and polls Mongo for the
     * chat-process row. Returns its {@code _id} as a hex string so the
     * caller can later filter spawned children by {@code parentProcessId}.
     */
    protected String connectAndCreateSession(String projectId) throws Exception {
        FootProcess.CommandResult connect = foot.command("/connect");
        assertThat(connect.matched()).as("/connect should match").isTrue();
        boolean opened = pollUntil(
                Duration.ofSeconds(30), () -> Boolean.TRUE.equals(foot.state().get("connectionOpen")));
        assertThat(opened).as("WebSocket should reach connectionOpen=true").isTrue();

        FootProcess.CommandResult create = foot.command("/session-create " + projectId);
        assertThat(create.matched()).as("/session-create should match").isTrue();

        Document chatProcess = pollForOne(
                "think_processes",
                Filters.and(Filters.eq("tenantId", TENANT), Filters.eq("name", CHAT_PROCESS_NAME)),
                Duration.ofSeconds(15));
        assertThat(chatProcess)
                .as("chat-process should appear within 15s of /session-create")
                .isNotNull();
        return chatProcess.getObjectId("_id").toHexString();
    }

    /** Returns the latest doc matching {@code filter}, or {@code null}. */
    protected @Nullable Document findOne(String collection, Bson filter) {
        return mongo.getCollection(collection).find(filter).first();
    }

    /** Returns all docs matching {@code filter}. */
    protected List<Document> findAll(String collection, Bson filter) {
        List<Document> out = new ArrayList<>();
        mongo.getCollection(collection).find(filter).into(out);
        return out;
    }

    /**
     * Polls Mongo every 500 ms until at least one doc matches, or {@code timeout}
     * elapses. Returns the first match or {@code null} on timeout.
     */
    protected @Nullable Document pollForOne(String collection, Bson filter, Duration timeout)
            throws InterruptedException {
        long deadline = System.nanoTime() + timeout.toNanos();
        Document found = findOne(collection, filter);
        while (found == null && System.nanoTime() < deadline) {
            Thread.sleep(500);
            found = findOne(collection, filter);
        }
        return found;
    }

    protected interface BoolSupplier {
        boolean getAsBoolean() throws Exception;
    }

    protected static boolean pollUntil(Duration timeout, BoolSupplier check) throws Exception {
        long deadline = System.nanoTime() + timeout.toNanos();
        while (System.nanoTime() < deadline) {
            if (check.getAsBoolean()) {
                return true;
            }
            Thread.sleep(200);
        }
        return false;
    }
}
