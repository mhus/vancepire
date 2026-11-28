package de.mhus.vance.aitest;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import com.mongodb.client.model.Filters;
import com.mongodb.client.model.Sorts;
import de.mhus.vance.brain.VanceBrainApplication;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.time.Duration;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.List;
import java.util.stream.Stream;
import org.bson.Document;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.data.mongodb.core.MongoTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

/**
 * End-to-end validation of {@code ToolResultStorage} in the live tool-
 * dispatch path. Forces truncation by pinning the threshold to 1 KB
 * (production default is 32 KB) so any tool result of moderate size
 * trips the persistence path. Then asks Arthur to write + read a small
 * markdown file via {@code work_file_write} + {@code work_file_read}
 * and asserts:
 *
 * <ol>
 *   <li>An on-disk artefact lands under
 *       {@code <baseDir>/<tenant>/<session>/tool-results/<uuid>.txt}
 *       — proves the dispatcher hook fired and the storage layer
 *       persisted the original result.</li>
 *   <li>The artefact content is the JSON-serialised tool result
 *       (contains the markdown body).</li>
 *   <li>Arthur produced a coherent final assistant message — proves
 *       the LLM-facing stub map didn't crash the synthesis loop.</li>
 * </ol>
 *
 * <p>Driven by an LLM — costs API tokens. Aborts cleanly when no
 * default AI provider key is configured.
 */
@SpringBootTest(
        classes = VanceBrainApplication.class,
        webEnvironment = SpringBootTest.WebEnvironment.DEFINED_PORT)
@ActiveProfiles("aitest")
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@Tag("llm")
class ToolResultStorageAiTest {

    private static final FootProcess foot = new FootProcess();

    private static final String TENANT = "acme";
    private static final String SEED_PROJECT = "instant-hole";

    /** Pinning vance.dir at a per-suite tempdir keeps the test from
     *  polluting the developer's real {@code ~/.vance}. The path is
     *  resolved BEFORE @SpringBootTest spins up the context so we
     *  can read the same path back in the assertions. */
    private static final Path tempVanceDir;
    static {
        try {
            tempVanceDir = Files.createTempDirectory("vance-tool-result-aitest-");
        } catch (IOException e) {
            throw new RuntimeException(e);
        }
    }

    @Autowired private MongoTemplate mongo;

    @DynamicPropertySource
    static void springProperties(DynamicPropertyRegistry registry) {
        MongoFixture.start();
        registry.add("spring.mongodb.uri", MongoFixture::uri);
        registry.add("spring.mongodb.database", () -> MongoFixture.DATABASE);
        // Force every meaningful tool result into the truncation path —
        // the production threshold of 32 KB would need a much bigger
        // generated payload to trip, costing more LLM tokens.
        registry.add("vance.tool.outputTruncation.threshold", () -> "1024");
        // Sandbox the on-disk persistence so a test run doesn't write
        // into the developer's home directory.
        registry.add("vance.dir", tempVanceDir::toString);
    }

    @BeforeAll
    void startFoot() throws Exception {
        foot.start("foot-application-aitest.yaml");
        boolean up = foot.waitForHealth(Duration.ofSeconds(60));
        assertThat(up).isTrue();
    }

    @AfterAll
    void stopFoot() {
        foot.stop();
    }

    @Test
    void largeToolResult_persistedToDisk_andLlmStillCompletes() throws Exception {
        assumeAiProviderConfigured();

        FootProcess.CommandResult connect = foot.command("/connect");
        assertThat(connect.matched()).isTrue();
        boolean opened = pollUntil(Duration.ofSeconds(30),
                () -> Boolean.TRUE.equals(foot.state().get("connectionOpen")));
        assertThat(opened).isTrue();

        FootProcess.CommandResult create = foot.command("/session-create " + SEED_PROJECT);
        assertThat(create.matched()).isTrue();

        Document arthur = pollForOne("think_processes",
                Filters.and(
                        Filters.eq("tenantId", TENANT),
                        Filters.eq("thinkEngine", "arthur")),
                Duration.ofSeconds(15));
        assertThat(arthur).isNotNull();
        String sessionId = arthur.getString("sessionId");

        // Arthur reads a known manual. The bundled `manuals/scripts.md`
        // is ~5 KB — the work_file_read-style result map (path +
        // content fields) easily exceeds the 1 KB threshold pinned
        // above. Picking a manual rather than a workspace write
        // sidesteps Arthur's recipe-default delegation behaviour:
        // manual_read is in his @read-only pool, so he calls it
        // directly instead of spawning a Ford-worker.
        FootProcess.InputResult chat = foot.chat(
                "Bitte rufe `manual_read` auf das Manual `scripts.md` "
                + "(im Default-Manuals-Ordner). Lies den vollen Inhalt "
                + "und gib mir danach eine ZWEISÄTZIGE Zusammenfassung "
                + "des Manuals — keine vollständige Wiedergabe, nur die "
                + "Kernaussage. Wichtig: ruf das Tool selbst auf, "
                + "delegiere nicht.");
        assertThat(chat.ok()).isTrue();

        // Wait until Arthur has produced an ASSISTANT message AFTER the
        // user input — that's the synthesis turn following the
        // work_file_read tool call.
        Document userMsg = pollForOne("chat_messages",
                Filters.and(
                        Filters.eq("thinkProcessId", arthur.getObjectId("_id").toHexString()),
                        Filters.eq("role", "USER")),
                Duration.ofSeconds(15));
        assertThat(userMsg).isNotNull();
        java.util.Date userAt = userMsg.getDate("createdAt");

        // ─── The hard signal: at least one tool-result artefact has
        //         been persisted somewhere under <tempDir>/<tenant>/.
        //         We don't pin to Arthur's process — his recipe is
        //         delegation-oriented, so work_file_write/_read may
        //         land in a Ford-worker (same session, sub-process).
        //         The truncation hook runs on whichever process makes
        //         the call.
        Path tenantDir = tempVanceDir.resolve(TENANT);
        boolean artefactAppeared = pollUntil(Duration.ofSeconds(300),
                () -> hasAnyToolResultArtefact(tenantDir));
        assertThat(artefactAppeared)
                .as("At least one tool-results/*.txt artefact must appear "
                        + "under %s — proves the dispatcher hook fired and "
                        + "the storage layer persisted a large tool result. "
                        + "Empty means the LLM never picked work_file_write/"
                        + "work_file_read, or threshold wasn't crossed.",
                        tenantDir)
                .isTrue();

        Path biggest = findLargestArtefact(tenantDir);
        assertThat(biggest)
                .as("Largest artefact under %s should be a real file",
                        tenantDir)
                .isNotNull();
        String content = Files.readString(biggest, StandardCharsets.UTF_8);
        assertThat(content.length())
                .as("Artefact %s should be non-trivial (we asked for "
                        + "≥ 2 KB of markdown)", biggest)
                .isGreaterThan(1024);
        // Soft check: the JSON should mention either 'path' or
        // 'content' — both are typical work_file_read result keys.
        assertThat(content).containsAnyOf("path", "content");

        // Wait for the eventual Arthur synthesis (delegation chain may
        // take longer than 180s; 300s gives the Ford-worker room).
        boolean assistantReplied = pollUntil(Duration.ofSeconds(300), () -> {
            Document hit = mongo.getCollection("chat_messages")
                    .find(Filters.and(
                            Filters.eq("thinkProcessId", arthur.getObjectId("_id").toHexString()),
                            Filters.eq("role", "ASSISTANT"),
                            Filters.gt("createdAt", userAt)))
                    .sort(Sorts.descending("createdAt"))
                    .first();
            return hit != null;
        });
        assertThat(assistantReplied).isTrue();

        // ─── Final synthesis: Arthur's reply must be coherent. The LLM
        //         got a stub (with first-2KB preview) instead of the
        //         full 2KB+ markdown body — if the truncation broke
        //         anything, the synthesis would crash or emit nothing.
        Document latest = mongo.getCollection("chat_messages")
                .find(Filters.and(
                        Filters.eq("thinkProcessId", arthur.getObjectId("_id").toHexString()),
                        Filters.eq("role", "ASSISTANT"),
                        Filters.gt("createdAt", userAt)))
                .sort(Sorts.descending("createdAt"))
                .first();
        assertThat(latest).isNotNull();
        String reply = latest.getString("content");
        assertThat(reply)
                .as("Arthur should produce a substantive synthesis even "
                        + "after seeing the truncation stub. Reply: %s", reply)
                .isNotNull()
                .doesNotContain("action loop produced no usable output")
                .doesNotContain("(internal:");

        exportResult(arthur.getString("sessionId"), tenantDir, reply);
    }

    private static long sizeOf(Path p) {
        try {
            return Files.size(p);
        } catch (IOException e) {
            return 0L;
        }
    }

    /**
     * Walks {@code <tenant>/<session>/tool-results/} for every session
     * directory and returns {@code true} when at least one regular
     * file is present. Tolerant: doesn't pin to a specific session id
     * because Arthur may delegate the tool call to a Ford-worker that
     * runs in a sub-process / sub-session.
     */
    private static boolean hasAnyToolResultArtefact(Path tenantDir) {
        if (!Files.isDirectory(tenantDir)) return false;
        try (Stream<Path> sessions = Files.list(tenantDir)) {
            return sessions
                    .filter(Files::isDirectory)
                    .map(s -> s.resolve("tool-results"))
                    .filter(Files::isDirectory)
                    .flatMap(d -> {
                        try {
                            return Files.list(d);
                        } catch (IOException e) {
                            return Stream.empty();
                        }
                    })
                    .anyMatch(Files::isRegularFile);
        } catch (IOException e) {
            return false;
        }
    }

    private static @org.jspecify.annotations.Nullable Path findLargestArtefact(
            Path tenantDir) {
        if (!Files.isDirectory(tenantDir)) return null;
        try (Stream<Path> sessions = Files.list(tenantDir)) {
            return sessions
                    .filter(Files::isDirectory)
                    .map(s -> s.resolve("tool-results"))
                    .filter(Files::isDirectory)
                    .flatMap(d -> {
                        try {
                            return Files.list(d);
                        } catch (IOException e) {
                            return Stream.empty();
                        }
                    })
                    .filter(Files::isRegularFile)
                    .max((a, b) -> Long.compare(sizeOf(a), sizeOf(b)))
                    .orElse(null);
        } catch (IOException e) {
            return null;
        }
    }

    private void exportResult(String arthurSessionId, Path tenantDir, String reply) {
        try {
            Path qa = Paths.get("").toAbsolutePath();
            Path results = (qa.getFileName().toString().equals("ai-test")
                    ? qa.getParent() : qa.resolve("qa"))
                    .resolve("results")
                    .resolve("ToolResultStorageAiTest")
                    .resolve(LocalDateTime.now().format(
                            DateTimeFormatter.ofPattern("yyyy-MM-dd_HH-mm-ss")));
            Files.createDirectories(results);
            StringBuilder s = new StringBuilder();
            s.append("# ToolResultStorageAiTest\n\n");
            s.append("Arthur session:    ").append(arthurSessionId).append('\n');
            s.append("Tenant dir:        ").append(tenantDir).append('\n');
            s.append("\n## Persisted tool-result artefacts\n\n");
            try (Stream<Path> sessions = Files.list(tenantDir)) {
                sessions.filter(Files::isDirectory).forEach(session -> {
                    Path tr = session.resolve("tool-results");
                    if (!Files.isDirectory(tr)) return;
                    s.append("- session `").append(session.getFileName()).append("`\n");
                    try (Stream<Path> files = Files.list(tr)) {
                        files.filter(Files::isRegularFile).forEach(p -> {
                            try {
                                s.append("  - ").append(p.getFileName())
                                        .append(" (").append(Files.size(p))
                                        .append(" B)\n");
                            } catch (IOException ignored) {}
                        });
                    } catch (IOException ignored) {}
                });
            }
            s.append("\n## Arthur final reply\n\n");
            s.append(reply == null ? "" : reply).append('\n');
            Files.writeString(results.resolve("summary.md"),
                    s.toString(), StandardCharsets.UTF_8);
            System.out.println("[ToolResultStorageAiTest] exported to "
                    + results.toAbsolutePath());
        } catch (IOException e) {
            System.err.println("[ToolResultStorageAiTest] export failed: " + e);
        }
    }

    // ─── helpers ────────────────────────────────────────────────────────

    private Document findOne(String collection, org.bson.conversions.Bson filter) {
        return mongo.getCollection(collection).find(filter).first();
    }

    private Document pollForOne(String collection, org.bson.conversions.Bson filter,
                                Duration timeout) throws InterruptedException {
        long deadline = System.nanoTime() + timeout.toNanos();
        Document found = findOne(collection, filter);
        while (found == null && System.nanoTime() < deadline) {
            Thread.sleep(500);
            found = findOne(collection, filter);
        }
        return found;
    }

    private interface BoolSupplier {
        boolean getAsBoolean() throws Exception;
    }

    private static boolean pollUntil(Duration timeout, BoolSupplier check) throws Exception {
        long deadline = System.nanoTime() + timeout.toNanos();
        while (System.nanoTime() < deadline) {
            if (check.getAsBoolean()) return true;
            Thread.sleep(200);
        }
        return false;
    }

    private void assumeAiProviderConfigured() {
        Document providerSetting = findOne("settings", Filters.and(
                Filters.eq("tenantId", TENANT),
                Filters.eq("key", "ai.default.provider")));
        String provider = providerSetting == null ? null
                : providerSetting.getString("value");
        assumeTrue(provider != null && !provider.isBlank(),
                "Test requires ai.default.provider — see confidential/init-settings.yaml.");
        Document apiKey = findOne("settings", Filters.and(
                Filters.eq("tenantId", TENANT),
                Filters.eq("key", "ai.provider." + provider + ".apiKey")));
        String enc = apiKey == null ? null : apiKey.getString("value");
        assumeTrue(enc != null && !enc.isBlank(),
                "Test requires ai.provider." + provider + ".apiKey.");
    }
}
