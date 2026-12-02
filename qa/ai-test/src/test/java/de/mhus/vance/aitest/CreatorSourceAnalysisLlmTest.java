package de.mhus.vance.aitest;

import static org.assertj.core.api.Assertions.assertThat;

import com.mongodb.client.model.Filters;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.stream.Stream;
import org.bson.Document;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

/**
 * End-to-end test: the <b>creator</b> worker (Ford) really clones the
 * public Vance repository from GitHub and analyses the sources inside it —
 * the capability the {@code vance-sources} manual teaches
 * ({@code brain_info} → {@code git_checkout} → {@code file_*}).
 *
 * <p>What is verified, in the order the evidence accumulates:
 * <ol>
 *   <li>{@code /process-create creator} spawns a Ford worker with
 *       {@code recipeName = "creator"}.</li>
 *   <li>A real git checkout exists under the brain's workspace root: a
 *       RootDir folder carrying a {@code .git} directory whose remote
 *       config names {@code github.com/mhus/vancepire.git}, plus the creator
 *       recipe file inside. Only the production {@code GitHandler} —
 *       driven by the agent's {@code git_checkout} call — produces that
 *       shape. This is the clone-proof, independent of the LLM's claims.</li>
 *   <li>The creator's reply quotes the recipe file's {@code title:} line
 *       verbatim. The expected string is <b>extracted by this test from
 *       the cloned file on disk</b> after the clone lands — self-verifying,
 *       immune to repo drift, and hallucination-proof: the title's exact
 *       wording (em-dash included) is nowhere in any prompt, recipe or
 *       manual, so the agent can only produce it by actually reading the
 *       cloned file.</li>
 * </ol>
 *
 * <p><b>Real network, real repo:</b> the clone pulls
 * {@code https://github.com/mhus/vancepire.git} over the network — this is
 * the deliberate difference to the fixture-based unit tests; it validates
 * the whole chain including egress and GitHub reachability. Runtime is
 * dominated by the clone size plus the LLM turn; the generous timeouts
 * reflect that.
 *
 * <p>LLM-driven: requires {@code confidential/init-settings.yaml} with a
 * working provider key. Tagged {@code manual} — deliberately outside every
 * automatic lane, because the real network clone plus the LLM turns have no
 * place in a suite that must stay cheap and hermetic. It runs on demand, by
 * name: {@code scripts/qa.sh CreatorSourceAnalysisLlmTest} (manual-tagged tests are
 * never auto-excluded from the by-name route, only from the lanes — the
 * deliberate difference to {@code @Disabled}). If the creator refuses,
 * detours, or answers from imagination, the test fails: that is the signal
 * that the creator prompt, the {@code vance-sources} manual, or the tool
 * wiring needs tuning.
 */
@Tag("manual")
class CreatorSourceAnalysisLlmTest extends AbstractAiTest {

    private static final String PROJECT = "creator-source-probe";
    private static final String WORKER = "source-probe";

    /** The real public repo — clone over the network, no fixture. */
    private static final String REPO_URL = "https://github.com/mhus/vancepire.git";

    /**
     * The file the agent must read: the bundled creator recipe, at the
     * exact path the vance-sources manual's "where to look" table names
     * for bundled conventions.
     */
    private static final String RECIPE_PATH =
            "server/vancepire-brain/src/main/resources/vance-defaults/_vance/recipes/creator.yaml";

    /** Workspace root of the aitest brain profile (see application-aitest.yaml). */
    private static final Path WORKSPACE_ROOT = Path.of("target", "ai-test", "workspace");

    @Autowired
    private de.mhus.vance.shared.project.ProjectService projectService;

    @BeforeAll
    void ensureProject() {
        // /session-create refuses unknown projects — the brain runs
        // in-process here, so the test creates its own scope first.
        if (projectService.findByTenantAndName(TENANT, PROJECT).isEmpty()) {
            projectService.create(TENANT, PROJECT, "Creator source-analysis e2e", null, null);
        }
    }

    @Test
    void creatorClonesPublicVanceRepoAndReadsVerbatim() throws Exception {
        connectAndCreateSession(PROJECT);

        FootProcess.CommandResult create = foot.command("/process-create creator " + WORKER);
        assertThat(create.matched())
                .as("/process-create creator %s should match", WORKER)
                .isTrue();

        Document worker = pollForOne(
                "think_processes",
                Filters.and(
                        Filters.eq("tenantId", TENANT), Filters.eq("name", WORKER), Filters.eq("thinkEngine", "ford")),
                Duration.ofSeconds(15));
        assertThat(worker)
                .as(
                        "creator worker '%s' should appear within 15s — see %s",
                        WORKER, foot.workdir().resolve("foot.log"))
                .isNotNull();
        assertThat(worker.getString("recipeName"))
                .as("the spawned worker must run the creator recipe")
                .isEqualTo("creator");
        String workerId = worker.getObjectId("_id").toHexString();

        // The steer names repo, workflow and file — but NOT the file's
        // content. The title can only come out of a real clone + read.
        // The shallow checkout (depth=1, as the vance-sources manual teaches
        // for analysis) keeps the turn inside seconds instead of a
        // full-history fetch over the network.
        //
        // The chat HTTP wait is best-effort: a slow turn must not fail the
        // test client-side — the worker keeps running server-side and the
        // polls below are the real gate. HttpTimeoutException is therefore
        // caught and treated as "turn still in flight".
        try {
            FootProcess.InputResult chat = foot.chat(
                    "Check out the sources of the public Vance repository at "
                            + REPO_URL + " (branch main) and analyse them. Follow your"
                            + " vance-sources workflow: git_checkout with"
                            + " asWorkingDir=true and depth=1 (shallow analysis"
                            + " checkout), then read the file "
                            + RECIPE_PATH + " inside the checkout. Reply with"
                            + " the file's exact 'title:' line quoted verbatim,"
                            + " and the commit SHA git_checkout reported for"
                            + " the checkout.",
                    Duration.ofSeconds(240));
            assertThat(chat.kind()).isEqualTo("CHAT");
        } catch (java.io.IOException timeout) {
            // HTTP client gave up waiting — the turn continues; polls decide.
            System.out.println("chat wait timed out (turn still running) — continuing via polls: " + timeout);
        }

        // ── Clone proof: a real git RootDir of the PUBLIC repo under the
        // workspace root. Only the production GitHandler leaves a .git
        // directory there, and only a clone of the requested repo names
        // it in .git/config.
        boolean cloneLanded =
                pollUntil(Duration.ofSeconds(600), () -> clonedRootDirs().size() > 0);
        assertThat(cloneLanded)
                .as(
                        "a git RootDir of %s containing %s should exist under %s — " + "the brain's workspace root",
                        REPO_URL, RECIPE_PATH, WORKSPACE_ROOT)
                .isTrue();

        // Self-verifying expectation: the title as it actually lies in the
        // cloned file. Repo drift does not break this test — whatever the
        // clone contains is what the agent must quote.
        String expectedTitle = titleOf(clonedRootDirs().get(0).resolve(RECIPE_PATH));
        assertThat(expectedTitle)
                .as("the cloned recipe file must carry a title: line to quote")
                .isNotBlank();

        // ── Analysis proof: reply quotes the verbatim title. The wording
        // (with its em-dash) exists nowhere outside the cloned file.
        boolean answerLanded = pollUntil(
                Duration.ofSeconds(600),
                () -> latestAssistant(workerId).stream().anyMatch(m -> {
                    String text = m.getString("content");
                    return text != null && text.contains(expectedTitle);
                }));
        assertThat(answerLanded)
                .as(
                        "creator should reply with the recipe's title line '%s' read from "
                                + "the cloned file — the exact wording exists in no prompt or "
                                + "manual, so its presence proves a real clone + read. "
                                + "See target/ai-test/brain.log and %s",
                        expectedTitle, foot.workdir().resolve("foot.log"))
                .isTrue();
    }

    // ──────────────────── helpers ────────────────────

    /** All ASSISTANT messages of the worker. */
    private List<Document> latestAssistant(String workerId) {
        return findAll(
                "chat_messages", Filters.and(Filters.eq("thinkProcessId", workerId), Filters.eq("role", "ASSISTANT")));
    }

    /**
     * All cloned RootDirs under {@code workspace/<tenant>/<project>/}: folders
     * that carry a {@code .git} directory, the recipe file, and a remote
     * config naming the public repo — only the production GitHandler produces
     * that shape.
     */
    private static List<Path> clonedRootDirs() {
        Path projectRoot = WORKSPACE_ROOT.resolve(TENANT).resolve(PROJECT);
        if (!Files.isDirectory(projectRoot)) {
            return List.of();
        }
        try (Stream<Path> dirs = Files.list(projectRoot)) {
            return dirs.filter(Files::isDirectory)
                    .filter(dir -> Files.isDirectory(dir.resolve(".git")))
                    .filter(dir -> Files.exists(dir.resolve(RECIPE_PATH)))
                    .filter(CreatorSourceAnalysisLlmTest::cloneCameFromPublicRepo)
                    .toList();
        } catch (IOException e) {
            return List.of();
        }
    }

    /** The clone's remote config must name the public repo we asked for. */
    private static boolean cloneCameFromPublicRepo(Path rootDir) {
        Path config = rootDir.resolve(".git").resolve("config");
        if (!Files.exists(config)) {
            return false;
        }
        try {
            return Files.readString(config, StandardCharsets.UTF_8).contains("github.com/mhus/vancepire");
        } catch (IOException e) {
            return false;
        }
    }

    /**
     * Extracts the {@code title:} value from the cloned recipe file —
     * quoted string trimmed of its quotes, so a {@code contains}-check
     * matches however the agent embedded it in prose.
     */
    private static String titleOf(Path recipeFile) {
        try {
            for (String line : Files.readAllLines(recipeFile, StandardCharsets.UTF_8)) {
                String trimmed = line.trim();
                if (trimmed.startsWith("title:")) {
                    String value = trimmed.substring("title:".length()).trim();
                    if (value.length() >= 2 && value.startsWith("\"") && value.endsWith("\"")) {
                        value = value.substring(1, value.length() - 1);
                    }
                    return value;
                }
            }
        } catch (IOException e) {
            return "";
        }
        return "";
    }
}
