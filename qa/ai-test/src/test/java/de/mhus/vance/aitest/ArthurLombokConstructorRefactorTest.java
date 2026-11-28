package de.mhus.vance.aitest;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import com.mongodb.client.model.Filters;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.TimeUnit;
import org.bson.Document;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

/**
 * End-to-end refactor test against the {@code lombok-services} sample
 * project — replays the user's real-life "Spring services with manual
 * DI constructors → @RequiredArgsConstructor" prompt against a
 * sandboxed copy so live Vance/Brain sources stay untouched.
 *
 * <p>Each of the four service classes
 * ({@code AuditService}, {@code UserService}, {@code OrderService},
 * {@code InventoryService}) carries an explicit DI constructor that
 * Lombok's annotation could replace. Arthur is asked to perform the
 * refactor; the test verifies the post-state:
 *
 * <ol>
 *   <li>Every service file ends up with {@code @RequiredArgsConstructor}
 *       AND the matching {@code import lombok.RequiredArgsConstructor;}
 *       (the missing-import bug we hit in the live run is the primary
 *       regression target).</li>
 *   <li>The manual {@code public &lt;ServiceName&gt;(...)} constructor
 *       block is gone (refactor actually happened, not just an
 *       annotation slap-on).</li>
 *   <li>{@code mvn compile} succeeds — Lombok wires the same private
 *       constructor that was removed, so behaviour is unchanged.</li>
 * </ol>
 *
 * <p>Provider-agnostic; uses whichever {@code ai.default.provider} is
 * configured in {@code confidential/init-settings.yaml}. Costs API
 * tokens, runs in 5–15 minutes for a complete refactor.
 *
 * <p>Run with {@code scripts/qa.sh -Dtest=ArthurLombokConstructorRefactorTest}.
 */
@Tag("llm")
class ArthurLombokConstructorRefactorTest extends AbstractAiTest {

    /**
     * Host access here is agent-driven: the model decides which files it
     * reads and which commands it runs, so an allow-list cannot be
     * enumerated up front without a full LLM suite run. Opting out keeps
     * the previous behaviour and makes the exception greppable — convert
     * to {@link #footPolicyResource()} the next time this test is run
     * against a real model and its actual tool calls can be read off.
     */
    @Override
    protected boolean footSandboxEnabled() {
        return false;
    }

    /**
     * Direct-Arthur project: avoids Eddie + DELEGATE_PROJECT plumbing,
     * hands Arthur the foot's {@code client_file_*} tools straight away.
     */
    private static final String DIRECT_ARTHUR_PROJECT = "instant-hole";

    /** Workspace name under {@code target/ai-test/}. */
    private static final String WORKSPACE_NAME = "lombok-services";

    /** Window for Arthur to explore + emit PROPOSE_PLAN. */
    private static final Duration PLAN_TIMEOUT = Duration.ofMinutes(4);

    /** Window for plan execution after approval — 4 small files. */
    private static final Duration EXECUTION_TIMEOUT = Duration.ofMinutes(10);

    /** Services that must end up with @RequiredArgsConstructor + import. */
    private static final List<String> SERVICE_FILES = List.of(
            "AuditService.java",
            "UserService.java",
            "OrderService.java",
            "InventoryService.java");

    private static Path workspaceRoot;

    @BeforeAll
    void copyProjectIntoWorkspace() throws IOException {
        workspaceRoot = copySampleProject("lombok-services", WORKSPACE_NAME);
        // Sanity: every service file we expect Arthur to touch exists,
        // each currently with a manual constructor (no Lombok annotation).
        for (String name : SERVICE_FILES) {
            Path file = workspaceRoot.resolve(
                    "src/main/java/com/example/services/" + name);
            assertThat(Files.isRegularFile(file))
                    .as("Sample service should be present: %s", file)
                    .isTrue();
            String content = Files.readString(file, StandardCharsets.UTF_8);
            assertThat(content)
                    .as("Pre-refactor sanity: %s should NOT yet have "
                            + "@RequiredArgsConstructor", name)
                    .doesNotContain("@RequiredArgsConstructor");
            assertThat(content)
                    .as("Pre-refactor sanity: %s should still have a manual "
                            + "constructor for the refactor to land on",
                            name)
                    .containsPattern("public\\s+\\w+Service\\s*\\(");
        }
    }

    @Test
    void refactorManualConstructorsToLombok_completesAndCompiles() throws Exception {
        assumeAiProviderConfigured();

        String arthurId = connectAndCreateSession(DIRECT_ARTHUR_PROJECT);

        // Mirrors the user's actual prompt — "in services we wrote
        // manual constructors instead of using Lombok".
        String absoluteWorkspace = workspaceRoot.toAbsolutePath().toString();
        foot.chat(
                "Im Verzeichnis `" + absoluteWorkspace + "` liegt ein "
                + "kleines Java-Projekt. In den Service-Klassen unter "
                + "`src/main/java/com/example/services/` wurden überall "
                + "manuelle DI-Konstruktoren angelegt, statt Lombok's "
                + "`@RequiredArgsConstructor` zu nutzen.\n\n"
                + "Ersetze die manuellen Konstruktoren durch "
                + "`@RequiredArgsConstructor`. Wichtig:\n"
                + "- Vergiss den `import lombok.RequiredArgsConstructor;` "
                + "NICHT — das ist der häufigste Fehler.\n"
                + "- Den manuellen Konstruktor-Block kannst du dann "
                + "komplett entfernen, alle Felder bleiben `final`.\n"
                + "- `Clock` und `Main` haben keinen DI-Konstruktor, "
                + "die sind kein Refactor-Ziel — Finger weg.\n"
                + "- Das Projekt MUSS nach dem Refactor noch "
                + "kompilierbar sein. Ich werde `mvn compile` laufen "
                + "lassen.\n\n"
                + "Plane das erst, lege mir den Plan zur Bestätigung vor.");

        // ── Phase 1: Plan-Mode reaches PLANNING ──────────────────────
        Document inPlanning = pollForOne(
                "think_processes",
                Filters.and(
                        Filters.eq("_id", new org.bson.types.ObjectId(arthurId)),
                        Filters.eq("mode", "PLANNING")),
                PLAN_TIMEOUT);
        assertThat(inPlanning)
                .as("Arthur should reach PLANNING mode within %s — "
                        + "check %s for action history",
                        PLAN_TIMEOUT,
                        foot.workdir().resolve("foot.log"))
                .isNotNull();

        @SuppressWarnings("unchecked")
        List<Document> todos = inPlanning.getList("todos", Document.class);
        assertThat(todos)
                .as("PROPOSE_PLAN must persist a non-empty TodoList")
                .isNotNull()
                .isNotEmpty();

        // ── Phase 2: Approve, expect EXECUTING ──────────────────────
        foot.chat("Klingt gut, mach so — bitte ausführen.");

        Document inExecuting = pollForOne(
                "think_processes",
                Filters.and(
                        Filters.eq("_id", new org.bson.types.ObjectId(arthurId)),
                        Filters.eq("mode", "EXECUTING")),
                Duration.ofMinutes(2));
        assertThat(inExecuting)
                .as("Arthur should reach EXECUTING within 2 min after "
                        + "approval — check %s",
                        foot.workdir().resolve("foot.log"))
                .isNotNull();

        // ── Phase 3: Wait for all four services to land + Arthur to
        //    settle (BLOCKED on next user input) ─────────────────────
        boolean refactorLanded = pollUntil(EXECUTION_TIMEOUT, () -> {
            for (String name : SERVICE_FILES) {
                Path f = serviceFile(name);
                if (!Files.isRegularFile(f)) return false;
                String content = Files.readString(f, StandardCharsets.UTF_8);
                if (!content.contains("@RequiredArgsConstructor")) return false;
            }
            Document fresh = findOne("think_processes",
                    Filters.eq("_id", new org.bson.types.ObjectId(arthurId)));
            if (fresh == null) return true;
            String status = fresh.getString("status");
            String mode = fresh.getString("mode");
            // "Done" = files all annotated AND Arthur stopped working
            // (BLOCKED waiting for next message, or fell back to NORMAL).
            return ("BLOCKED".equals(status) || "IDLE".equals(status))
                    && !"PLANNING".equals(mode);
        });
        assertThat(refactorLanded)
                .as("Arthur should annotate all four services within %s — "
                        + "see %s and %s",
                        EXECUTION_TIMEOUT,
                        foot.workdir().resolve("foot.log"),
                        workspaceRoot)
                .isTrue();

        // ── Phase 4: Per-file post-state ────────────────────────────
        for (String name : SERVICE_FILES) {
            Path f = serviceFile(name);
            String content = Files.readString(f, StandardCharsets.UTF_8);
            assertThat(content)
                    .as("%s must carry @RequiredArgsConstructor", name)
                    .contains("@RequiredArgsConstructor");
            assertThat(content)
                    .as("%s must import lombok.RequiredArgsConstructor — "
                            + "this is the canonical regression "
                            + "(annotation-without-import). Content:%n%s",
                            name, content)
                    .contains("import lombok.RequiredArgsConstructor;");
            // The manual `public <Name>(...)` constructor block should
            // be gone. Pattern: "public AuditService(" etc. The class
            // declaration itself is "public class AuditService" with
            // no parens — won't match.
            String simpleName = name.substring(0, name.length() - ".java".length());
            assertThat(content)
                    .as("%s should no longer carry a manual constructor "
                            + "block — the whole point of the refactor",
                            name)
                    .doesNotContainPattern(
                            "public\\s+" + simpleName + "\\s*\\(");
        }

        // ── Phase 5: mvn compile must still pass ────────────────────
        ProcessBuilder pb = new ProcessBuilder("mvn", "-q", "compile")
                .directory(workspaceRoot.toFile())
                .redirectErrorStream(true);
        Process mvn = pb.start();
        boolean finished = mvn.waitFor(2, TimeUnit.MINUTES);
        if (!finished) {
            mvn.destroyForcibly();
            throw new AssertionError(
                    "mvn compile timed out after 2 min in " + workspaceRoot);
        }
        int exit = mvn.exitValue();
        if (exit != 0) {
            String out = new String(mvn.getInputStream().readAllBytes(),
                    StandardCharsets.UTF_8);
            throw new AssertionError(
                    "mvn compile failed with exit " + exit
                            + " in " + workspaceRoot
                            + " — output:%n" + out);
        }
    }

    private static Path serviceFile(String name) {
        return workspaceRoot.resolve(
                "src/main/java/com/example/services/" + name);
    }

    private void assumeAiProviderConfigured() {
        Document providerSetting = findOne("settings", Filters.and(
                Filters.eq("tenantId", TENANT),
                Filters.eq("key", "ai.default.provider")));
        String provider = providerSetting == null
                ? null
                : providerSetting.getString("value");
        assumeTrue(provider != null && !provider.isBlank(),
                "Test requires ai.default.provider to be set — configure "
                        + "an LLM provider in confidential/init-settings.yaml.");
        Document apiKey = findOne("settings", Filters.and(
                Filters.eq("tenantId", TENANT),
                Filters.eq("key", "ai.provider." + provider + ".apiKey")));
        String enc = apiKey == null ? null : apiKey.getString("value");
        assumeTrue(enc != null && !enc.isBlank(),
                "Test requires ai.provider." + provider + ".apiKey to "
                        + "be configured for the active default provider '"
                        + provider + "'");
    }
}
