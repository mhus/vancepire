package de.mhus.vance.aitest;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import com.mongodb.client.model.Filters;
import com.mongodb.client.model.Sorts;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import org.bson.Document;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.jspecify.annotations.Nullable;

/**
 * End-to-end test: Arthur delegates a Python task to a worker spawned
 * from the bundled {@code python} recipe. The worker is expected to
 * call {@code runner_root_create} (which builds a local venv on disk) and
 * {@code exec_run} to execute a one-liner. Verification is
 * three-layered:
 *
 * <ol>
 *   <li><b>Process:</b> a child {@code think_process} appears in Mongo
 *       with {@code recipeName="python"} and {@code thinkEngine="ford"}.</li>
 *   <li><b>Disk:</b> the workspace folder grows a Python RootDir
 *       complete with {@code .venv/bin/python}. Proves
 *       {@code runner_root_create} actually ran instead of the LLM
 *       answering from prior knowledge.</li>
 *   <li><b>Worker reply:</b> the worker's ASSISTANT message carries the
 *       expected number ({@code sum(1..100) == 5050}). Weaker signal
 *       on its own — but combined with disk evidence it pins the path
 *       to "venv built + exec_run executed".</li>
 * </ol>
 *
 * <p>Requires {@code python3} on PATH on the test's JVM host (the in-process
 * runner uses it) and a working LLM key in {@code confidential/init-settings.yaml}.
 * Skips when {@code python3} is missing.
 */
@Tag("llm")
class ArthurPythonRecipeTest extends AbstractAiTest {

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

    private static final String PROJECT = "instant-hole";
    private static final String EXPECTED_OUTPUT = "5050";

    @Test
    void arthurDelegatesPythonTaskToPythonRecipe() throws Exception {
        assumeTrue(commandWorks("python3", "--version"),
                "python3 not on PATH — skipping");

        String arthurId = connectAndCreateSession(PROJECT);

        // Phrase the request to anchor the LLM on the python recipe and
        // on actually running Python (not computing in its head). The
        // marker number 5050 is sum(1..100); we want the worker to
        // produce it by executing the snippet, which is why we say
        // "by running" explicitly.
        FootProcess.InputResult chat = foot.chat(
                "Use the `python` recipe. In the project's Python environment, "
                + "run a script that prints `sum(range(1, 101))`. Write a "
                + "small `.py` file with `file_write`, then execute it "
                + "with `exec_run`. Report the printed number exactly.");
        assertThat(chat.kind()).isEqualTo("CHAT");

        // ─── (1) Process layer ───────────────────────────────────────
        Document worker = pollForOne(
                "think_processes",
                Filters.and(
                        Filters.eq("tenantId", TENANT),
                        Filters.eq("recipeName", "python"),
                        Filters.eq("parentProcessId", arthurId)),
                Duration.ofSeconds(150));
        assertThat(worker)
                .as("Arthur should spawn a worker with recipeName=python "
                        + "within 150s — see target/ai-test/brain.log "
                        + "and " + foot.workdir().resolve("foot.log"))
                .isNotNull();
        assertThat(worker.getString("thinkEngine"))
                .as("python recipe backs onto ford")
                .isEqualTo("ford");

        String workerId = worker.getObjectId("_id").toHexString();

        // ─── (2) Disk layer — venv actually built ────────────────────
        Path workspaceRoot = InProcessRunner.dataDir();
        boolean venvAppeared = pollUntil(Duration.ofMinutes(4), () ->
                pythonRootDirVenvPath(workspaceRoot) != null);
        Path venvPython = pythonRootDirVenvPath(workspaceRoot);
        assertThat(venvAppeared)
                .as("a Python RootDir with .venv/bin/python should appear "
                        + "under %s within 4 min — proof that runner_root_create "
                        + "actually ran (looked for any subfolder with a "
                        + "venv binary)", workspaceRoot)
                .isTrue();
        assertThat(venvPython).isNotNull();
        assertThat(Files.isExecutable(venvPython))
                .as(".venv/bin/python at %s must be executable", venvPython)
                .isTrue();

        // ─── (3) Worker reply layer — script output relayed back ─────
        boolean replyArrived = pollUntil(Duration.ofMinutes(5), () -> {
            Document last = latestAssistant(workerId);
            String content = last == null ? null : last.getString("content");
            return content != null && content.contains(EXPECTED_OUTPUT);
        });
        Document workerReply = latestAssistant(workerId);
        String workerContent = workerReply == null ? null : workerReply.getString("content");
        assertThat(replyArrived)
                .as("worker should produce an ASSISTANT message containing "
                        + "the expected output '%s' within 5 min. Combined "
                        + "with the venv-on-disk evidence above this means "
                        + "runner_root_create + exec_run executed end-to-end. "
                        + "Latest reply was:\n%s",
                        EXPECTED_OUTPUT, workerContent == null ? "(none)" : workerContent)
                .isTrue();
    }

    /**
     * The interpreter of the first venv anywhere below the runner's data
     * directory. The recipe names the RootDir freely, so any python-typed
     * RootDir counts.
     */
    private static @Nullable Path pythonRootDirVenvPath(Path workspaceRoot) {
        if (!Files.isDirectory(workspaceRoot)) {
            return null;
        }
        try (var stream = Files.find(
                workspaceRoot, 8, (path, attrs) -> path.endsWith(Path.of(".venv", "bin", "python")))) {
            return stream.findFirst().orElse(null);
        } catch (IOException | java.io.UncheckedIOException e) {
            // The runner is creating or removing files under our feet: look again.
            return null;
        }
    }

    private @Nullable Document latestAssistant(String processId) {
        return mongo.getCollection("chat_messages")
                .find(Filters.and(
                        Filters.eq("thinkProcessId", processId),
                        Filters.eq("role", "ASSISTANT")))
                .sort(Sorts.descending("createdAt", "_id"))
                .first();
    }

    private static boolean commandWorks(String... cmd) {
        try {
            Process p = new ProcessBuilder(cmd).redirectErrorStream(true).start();
            return p.waitFor() == 0;
        } catch (IOException | InterruptedException e) {
            if (e instanceof InterruptedException) Thread.currentThread().interrupt();
            return false;
        }
    }
}
