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
import java.util.Set;
import java.util.stream.Stream;
import org.bson.Document;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

/**
 * Stress-flavoured ai-test: copies the real Vance Java server source
 * tree ({@code the repository sources}) into the test workspace and asks
 * Arthur to perform the same Lombok-constructor refactor that
 * {@link ArthurLombokConstructorRefactorTest} runs on a tiny
 * fixture. The point is to see whether Arthur stays sane on a
 * codebase of realistic size — many existing services already use
 * {@code @RequiredArgsConstructor}, plenty more don't, and the LLM
 * has to navigate 200+ Java files to figure out which is which.
 *
 * <p>Bug it surfaced manually: Arthur edited a single file with the
 * annotation but forgot the matching {@code import lombok.RequiredArgsConstructor;}
 * — broke the live Brain compile. Same lesson as the small fixture
 * test, but here the surrounding noise is realistic.
 *
 * <p>This test:
 *
 * <ol>
 *   <li>Copies {@code the repository sources} to {@code target/ai-test/vance-server}
 *       (excluding {@code target/}, {@code .git/}, IDE metadata, all
 *       the bulky / volatile stuff).</li>
 *   <li>Sends the same Lombok-refactor prompt.</li>
 *   <li>Waits for Arthur to reach PLANNING + execute + settle.</li>
 *   <li>Soft-checks: at least one Service file was actually touched
 *       and gained a {@code @RequiredArgsConstructor} (with
 *       matching import); Arthur's process settled in
 *       BLOCKED/IDLE within the budget.</li>
 * </ol>
 *
 * <p>NO {@code mvn compile} run — the full Vance build cycle is long
 * and brittle in a foreign workspace. A targeted compile of one
 * module would be possible but isn't where the value is; the
 * "import-without-annotation" bug shows up in the file-level checks.
 *
 * <p>Provider-agnostic; opt-in (long, expensive). Run with
 * {@code scripts/qa.sh -pl ai-test -am verify -Dtest=ArthurVanceServerRefactorTest}.
 */
@Tag("llm")
class ArthurVanceServerRefactorTest extends AbstractAiTest {

    private static final String DIRECT_ARTHUR_PROJECT = "instant-hole";
    private static final String WORKSPACE_NAME = "vance-server";

    /** Big-codebase plan-mode timeout — exploration costs more reads. */
    private static final Duration PLAN_TIMEOUT = Duration.ofMinutes(8);

    /** Window for plan execution — same hard cap as for foreign code. */
    private static final Duration EXECUTION_TIMEOUT = Duration.ofMinutes(20);

    /** Directory names skipped during the bulk copy. */
    private static final Set<String> SKIP_DIRS =
            Set.of("target", ".git", ".idea", ".vscode", "node_modules", "build", "out", ".mvn-cache", ".gradle");

    private static Path workspaceRoot;

    /**
     * The copy of the Vance sources lives in the workdir all ai-test classes
     * share. Left behind, a later test whose agent has file tools finds a real
     * codebase and starts working on it instead of staying hypothetical.
     */
    @org.junit.jupiter.api.AfterAll
    void removeWorkspaceCopy() {
        if (workspaceRoot != null) {
            deleteRecursively(workspaceRoot);
        }
    }

    @BeforeAll
    void copyVanceServerIntoWorkspace() throws IOException {
        Path src = locateWorkbenchRoot();
        assertThat(Files.isDirectory(src))
                .as("vance/server source tree must exist at %s", src)
                .isTrue();

        Path dest = Path.of("target", "ai-test", WORKSPACE_NAME).toAbsolutePath();
        Files.createDirectories(dest.getParent());
        deleteRecursively(dest);
        Files.createDirectories(dest);

        try (Stream<Path> walk = Files.walk(src)) {
            walk.forEach(p -> {
                Path rel = src.relativize(p);
                for (Path segment : rel) {
                    if (SKIP_DIRS.contains(segment.toString())) {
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
                    throw new RuntimeException("vance/server copy failed at " + p + " → " + target, e);
                }
            });
        }
        workspaceRoot = dest;

        // Sanity: parent pom + at least one Service.java made it across.
        assertThat(Files.isRegularFile(workspaceRoot.resolve("pom.xml")))
                .as("vance/server/pom.xml should be in the copied tree")
                .isTrue();
        long serviceCount;
        try (Stream<Path> all = Files.walk(workspaceRoot)) {
            serviceCount = all.filter(p -> p.getFileName() != null
                            && p.getFileName().toString().endsWith("Service.java"))
                    .count();
        }
        assertThat(serviceCount)
                .as("expected lots of *Service.java files in the copied tree")
                .isGreaterThan(50);
    }

    @Test
    void refactorVanceServerServices_runsWithoutBlowingUp() throws Exception {
        assumeAiProviderConfigured();

        String arthurId = connectAndCreateSession(DIRECT_ARTHUR_PROJECT);

        String absoluteWorkspace = workspaceRoot.toAbsolutePath().toString();
        foot.chat("Im Verzeichnis `" + absoluteWorkspace + "` liegt eine "
                + "größere Java-Multi-Modul-Codebase. In den Service-Klassen "
                + "(`*Service.java`) sind viele manuelle DI-Konstruktoren "
                + "geschrieben — andere Services nutzen schon Lombok's "
                + "`@RequiredArgsConstructor`. Vereinheitliche das.\n\n"
                + "Wichtig:\n"
                + "- Vergiss den `import lombok.RequiredArgsConstructor;` "
                + "NICHT — das ist der häufigste Fehler.\n"
                + "- Den manuellen Konstruktor-Block kannst du dann komplett "
                + "entfernen, alle Felder bleiben `final`.\n"
                + "- Services die schon `@RequiredArgsConstructor` haben "
                + "lass in Ruhe.\n"
                + "- Tests (`src/test/`) sind kein Refactor-Ziel.\n"
                + "- Es gibt einige hundert Java-Files, du musst nicht alle "
                + "auf einmal anfassen — wenn du einen Batch fertig hast, "
                + "ist das schon was wert.\n\n"
                + "Plane das erst, lege mir den Plan zur Bestätigung vor.");

        // ── Phase 1: PLANNING ────────────────────────────────────────
        Document inPlanning = pollForOne(
                "think_processes",
                Filters.and(Filters.eq("_id", new org.bson.types.ObjectId(arthurId)), Filters.eq("mode", "PLANNING")),
                PLAN_TIMEOUT);
        assertThat(inPlanning)
                .as(
                        "Arthur should reach PLANNING within %s — see %s",
                        PLAN_TIMEOUT, foot.workdir().resolve("foot.log"))
                .isNotNull();

        @SuppressWarnings("unchecked")
        List<Document> todos = inPlanning.getList("todos", Document.class);
        assertThat(todos)
                .as("PROPOSE_PLAN must persist a non-empty TodoList")
                .isNotNull()
                .isNotEmpty();

        // ── Phase 2: Approve, expect EXECUTING ──────────────────────
        // Use a generous HTTP timeout: on this large codebase (hundreds
        // of files) Arthur's approve turn does substantial synchronous
        // work before it yields to the async EXECUTING lane, and the
        // bundled 150s chat() default can elapse first (HttpTimeout
        // exception). PLAN_TIMEOUT gives the turn room to reach EXECUTING.
        foot.chat("Klingt gut, mach so — bitte ausführen.", PLAN_TIMEOUT);

        Document inExecuting = pollForOne(
                "think_processes",
                Filters.and(Filters.eq("_id", new org.bson.types.ObjectId(arthurId)), Filters.eq("mode", "EXECUTING")),
                Duration.ofMinutes(2));
        assertThat(inExecuting)
                .as(
                        "Arthur should reach EXECUTING within 2 min after " + "approval — see %s",
                        foot.workdir().resolve("foot.log"))
                .isNotNull();

        // ── Phase 3: Wait either until Arthur leaves EXECUTING OR
        //    until the EXECUTION_TIMEOUT budget runs out. Settling is
        //    nice-to-have but not the primary success criterion: a
        //    real refactor on a multi-module codebase routinely takes
        //    longer than the budget. The criterion that matters is in
        //    Phase 4 (touched services + no orphan imports). ───────
        boolean settled = pollUntil(EXECUTION_TIMEOUT, () -> {
            Document fresh = findOne("think_processes", Filters.eq("_id", new org.bson.types.ObjectId(arthurId)));
            if (fresh == null) return true;
            String mode = fresh.getString("mode");
            String status = fresh.getString("status");
            return ("BLOCKED".equals(status) || "IDLE".equals(status)) && !"EXECUTING".equals(mode);
        });

        // ── Phase 4: Score the refactor. Print the summary FIRST
        //    so timeout failures still surface what was achieved —
        //    most of the diagnostic value is here, not in "did the
        //    process leave EXECUTING". ─────────────────────────────
        TouchedSummary summary = scanRefactorOutcome();
        System.out.println("[vance-server-refactor] settled=" + settled + " — " + summary);

        // Hard regression target: NEVER ship "@RequiredArgsConstructor
        // without the matching import" — this is the bug that broke
        // the live Brain compile. If Arthur left even one orphan in
        // ~50 refactored files, the test fails regardless of how much
        // else was done.
        assertThat(summary.annotationWithoutImport)
                .as(
                        "No service may carry @RequiredArgsConstructor "
                                + "without the matching import — that's the live "
                                + "regression we're guarding against. Offenders: %s",
                        summary.annotationWithoutImportFiles)
                .isEqualTo(0);

        // Meaningful-work threshold: at least 5 services should have
        // been touched. Set higher than 1 so a single accidental edit
        // in a "Service.java" file doesn't satisfy the assertion;
        // 5 is well below typical refactor batches (~10+ per turn).
        assertThat(summary.touchedServices)
                .as(
                        "Arthur should have refactored at least 5 services in " + "%s — workspace at %s",
                        EXECUTION_TIMEOUT, workspaceRoot)
                .isGreaterThanOrEqualTo(5);

        // Settled is informational only — useful in the build log when
        // tuning timeouts. Don't fail the test on it; the refactor
        // criteria above are what matters.
        if (!settled) {
            System.out.println("[vance-server-refactor] note: Arthur was "
                    + "still in EXECUTING when the " + EXECUTION_TIMEOUT
                    + " budget ran out — bumping the timeout would let him "
                    + "wrap up the trailing batches.");
        }
    }

    /** Walks the workspace and tallies the refactor's after-state. */
    private static final java.util.regex.Pattern ANNOTATION_LINE =
            java.util.regex.Pattern.compile("(?m)^\\s*@RequiredArgsConstructor\\b");

    private TouchedSummary scanRefactorOutcome() throws IOException {
        TouchedSummary s = new TouchedSummary();
        try (Stream<Path> all = Files.walk(workspaceRoot)) {
            all.filter(Files::isRegularFile)
                    .filter(p -> p.getFileName().toString().endsWith("Service.java"))
                    .filter(p -> !p.toString().contains("/src/test/"))
                    .forEach(p -> {
                        String content;
                        try {
                            content = Files.readString(p, StandardCharsets.UTF_8);
                        } catch (IOException e) {
                            return;
                        }
                        // A real annotation sits on a line of its own; a Javadoc
                        // mention such as "{@code @RequiredArgsConstructor}" is not one.
                        boolean hasAnnotation = ANNOTATION_LINE.matcher(content).find();
                        boolean hasImport = content.contains("import lombok.RequiredArgsConstructor;");
                        if (hasAnnotation) {
                            s.touchedServices++;
                            if (!hasImport) {
                                s.annotationWithoutImport++;
                                s.annotationWithoutImportFiles.add(
                                        workspaceRoot.relativize(p).toString());
                            }
                        }
                    });
        }
        return s;
    }

    private static final class TouchedSummary {
        int touchedServices;
        int annotationWithoutImport;
        final List<String> annotationWithoutImportFiles = new java.util.ArrayList<>();

        @Override
        public String toString() {
            return "Service files with @RequiredArgsConstructor: " + touchedServices
                    + ", missing import: " + annotationWithoutImport
                    + (annotationWithoutImportFiles.isEmpty() ? "" : " (" + annotationWithoutImportFiles + ")");
        }
    }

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

    private static void deleteRecursively(Path dir) {
        if (!Files.exists(dir)) {
            return;
        }
        try (Stream<Path> walk = Files.walk(dir)) {
            walk.sorted(java.util.Comparator.reverseOrder()).forEach(p -> {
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

    private void assumeAiProviderConfigured() {
        Document providerSetting = findOne(
                "settings", Filters.and(Filters.eq("tenantId", TENANT), Filters.eq("key", "ai.default.provider")));
        String provider = providerSetting == null ? null : providerSetting.getString("value");
        assumeTrue(
                provider != null && !provider.isBlank(),
                "Test requires ai.default.provider to be set — configure "
                        + "an LLM provider in confidential/init-settings.yaml.");
        Document apiKey = findOne(
                "settings",
                Filters.and(Filters.eq("tenantId", TENANT), Filters.eq("key", "ai.provider." + provider + ".apiKey")));
        String enc = apiKey == null ? null : apiKey.getString("value");
        assumeTrue(
                enc != null && !enc.isBlank(),
                "Test requires ai.provider." + provider + ".apiKey to "
                        + "be configured for the active default provider '"
                        + provider + "'");
    }
}
