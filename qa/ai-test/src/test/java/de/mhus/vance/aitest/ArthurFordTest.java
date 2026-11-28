package de.mhus.vance.aitest;

import static org.assertj.core.api.Assertions.assertThat;

import com.mongodb.client.model.Filters;
import com.mongodb.client.model.Sorts;
import de.mhus.vance.brain.VanceBrainApplication;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.List;
import org.bson.Document;
import org.jspecify.annotations.Nullable;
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
 * Arthur + Ford end-to-end test. The user opens a session in the
 * {@code instant-hole} seed project (a regular {@code NORMAL}
 * project, so the chat-engine is Arthur), then asks a concrete
 * factual question that Arthur should delegate to a Ford-recipe
 * worker via {@code process_spawn}.
 *
 * <p>This validates the orchestrator pattern:
 * <ul>
 *   <li>Arthur is the chat-process (not Eddie — regular project).</li>
 *   <li>Arthur picks an appropriate recipe from {@code recipe_list} and
 *       calls {@code process_spawn}.</li>
 *   <li>The spawned worker has {@code thinkEngine = ford} and
 *       {@code parentProcessId = arthur.id}.</li>
 *   <li>Arthur synthesises the worker's reply for the user.</li>
 * </ul>
 *
 * <p>The test is LLM-driven, so it asserts on the structural shape
 * (process tree, parent linkage, ASSISTANT replies) rather than
 * specific text content.
 */
@SpringBootTest(classes = VanceBrainApplication.class, webEnvironment = SpringBootTest.WebEnvironment.DEFINED_PORT)
@ActiveProfiles("aitest")
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@Tag("llm")
class ArthurFordTest {

    private static final FootProcess foot = new FootProcess();

    private static final String TENANT = "acme";
    private static final String USER_LOGIN = "wile.coyote";
    private static final String SEED_PROJECT = "instant-hole";

    @Autowired
    private MongoTemplate mongo;

    @DynamicPropertySource
    static void mongoProperties(DynamicPropertyRegistry registry) {
        MongoFixture.start();
        registry.add("spring.mongodb.uri", MongoFixture::uri);
        registry.add("spring.mongodb.database", () -> MongoFixture.DATABASE);
    }

    @BeforeAll
    void startFoot() throws Exception {
        foot.start("foot-application-aitest.yaml");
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

    @Test
    void arthurDelegatesToFordWorker() throws Exception {
        // ─── Connect + open session in a regular (NORMAL) project.
        FootProcess.CommandResult connect = foot.command("/connect");
        assertThat(connect.matched()).isTrue();
        boolean opened = pollUntil(
                Duration.ofSeconds(30), () -> Boolean.TRUE.equals(foot.state().get("connectionOpen")));
        assertThat(opened).isTrue();

        FootProcess.CommandResult create = foot.command("/session-create " + SEED_PROJECT);
        assertThat(create.matched()).as("/session-create should resolve").isTrue();

        // The chat-process should run Arthur (not Eddie — instant-hole is
        // a NORMAL project).
        boolean arthurAppeared = pollUntil(Duration.ofSeconds(15), () -> {
            Document p = findOne(
                    "think_processes",
                    Filters.and(Filters.eq("tenantId", TENANT), Filters.eq("thinkEngine", "arthur")));
            return p != null;
        });
        assertThat(arthurAppeared)
                .as("Arthur chat-process should appear in instant-hole within 15s")
                .isTrue();

        Document arthur = mongo.getCollection("think_processes")
                .find(Filters.and(Filters.eq("tenantId", TENANT), Filters.eq("thinkEngine", "arthur")))
                .sort(Sorts.descending("_id"))
                .first();
        assertThat(arthur).isNotNull();
        String arthurId = arthur.getObjectId("_id").toHexString();
        long arthurChildCountBefore =
                mongo.getCollection("think_processes").countDocuments(Filters.eq("parentProcessId", arthurId));

        // ─── Ask Arthur something he must delegate. The prompt is
        //     deliberately framed so Arthur picks a Ford-recipe via
        //     process_spawn rather than answering from training data.
        FootProcess.InputResult chat = foot.chat("Bitte liste mir die Dokumente in diesem Projekt auf — "
                + "delegiere das an einen Worker (recipe `quick-lookup` "
                + "ist passend), nicht selbst raten. Ich brauche die "
                + "tatsächlichen Datei-Pfade.");
        assertThat(chat.ok())
                .as("/debug/chat should succeed; error: %s", chat.error())
                .isTrue();

        // ─── Wait for Arthur to spawn a Ford-worker. 90s gives the
        //     LLM room for tool discovery + recipe pick + spawn.
        boolean fordWorkerSpawned = pollUntil(Duration.ofSeconds(120), () -> {
            long count = mongo.getCollection("think_processes")
                    .countDocuments(
                            Filters.and(Filters.eq("parentProcessId", arthurId), Filters.eq("thinkEngine", "ford")));
            return count >= 1;
        });
        assertThat(fordWorkerSpawned)
                .as("Arthur should have spawned a Ford-worker within 120s. "
                        + "If this fails: check brain.log for 'tool_use process_spawn'")
                .isTrue();

        // ─── Inspect the worker.
        Document worker = mongo.getCollection("think_processes")
                .find(Filters.and(Filters.eq("parentProcessId", arthurId), Filters.eq("thinkEngine", "ford")))
                .sort(Sorts.descending("_id"))
                .first();
        assertThat(worker).isNotNull();
        assertThat(worker.getString("recipeName"))
                .as("Ford worker should be spawned via a recipe (not raw engine)")
                .isNotNull();

        // ─── Wait until Arthur's lane has produced the synthesis reply
        //     to the user (i.e. an ASSISTANT message after the user's
        //     latest USER message in chat_messages).
        boolean replyArrived = pollUntil(Duration.ofSeconds(120), () -> {
            // Latest message in arthur's chat must be ASSISTANT, not USER.
            Document latest = mongo.getCollection("chat_messages")
                    .find(Filters.eq("thinkProcessId", arthurId))
                    .sort(Sorts.descending("createdAt"))
                    .first();
            return latest != null && "ASSISTANT".equals(latest.getString("role"));
        });
        assertThat(replyArrived)
                .as("Arthur should produce an assistant synthesis within 120s")
                .isTrue();

        long arthurChildCountAfter =
                mongo.getCollection("think_processes").countDocuments(Filters.eq("parentProcessId", arthurId));
        assertThat(arthurChildCountAfter)
                .as("Arthur should have at least one new child process from this turn")
                .isGreaterThan(arthurChildCountBefore);

        // ─── Content-level assertions: the synthesis must actually
        //     answer the question, not just appear as an ASSISTANT row.
        Document arthurReply = mongo.getCollection("chat_messages")
                .find(Filters.and(Filters.eq("thinkProcessId", arthurId), Filters.eq("role", "ASSISTANT")))
                .sort(Sorts.descending("createdAt"))
                .first();
        assertThat(arthurReply)
                .as("Arthur should have at least one ASSISTANT message")
                .isNotNull();
        String arthurContent = arthurReply.getString("content");
        // minWords=3: instant-hole is a seed project that may contain 0
        // documents, so an honest reply is short by design — observed
        // outputs include "Der Projekt-Workspace ist leer." (4 words)
        // and "Hier sind die Dokumente: foo.md" (5 words). The
        // topic-mention check below is the real meaningfulness guard;
        // 3 words just blocks "OK." / "Done." / single-word noise.
        String shortcoming = LlmReplyAssertions.substantiveShortcoming(arthurContent, /*minWords*/ 3);
        assertThat(shortcoming)
                .as("Arthur's reply must be substantive — got: %s\nReply was:\n%s", shortcoming, arthurContent)
                .isNull();
        // Topic acknowledgement: Arthur's answer must mention something
        // about documents / files / paths / list, OR explicitly state
        // the project is empty. Either is a real reply; neither would be
        // pure noise.
        String topicMiss = LlmReplyAssertions.missingTopicShortcoming(
                arthurContent,
                // The prompt asks for "die tatsächlichen Datei-Pfade", so a bare
                // listing of real paths (e.g. "documents/notes/welcome.md") is the correct
                // answer — accept a ".md" path token as a topic hit alongside the
                // German/English words and the empty-project acknowledgements.
                List.of(
                        "dokument",
                        "document",
                        "datei",
                        "file",
                        "pfad",
                        "path",
                        ".md",
                        "leer",
                        "empty",
                        "keine",
                        "no doc",
                        "no files"));
        assertThat(topicMiss)
                .as("Arthur's reply must mention the asked topic. Reply was:\n%s", arthurContent)
                .isNull();

        // Worker-content existence: the spawned Ford-worker must have
        // produced at least one ASSISTANT message of substance. Without
        // this, Arthur's synthesis could be a hallucination on top of
        // an empty worker.
        String workerId = worker.getObjectId("_id").toHexString();
        Document workerLastReply = mongo.getCollection("chat_messages")
                .find(Filters.and(Filters.eq("thinkProcessId", workerId), Filters.eq("role", "ASSISTANT")))
                .sort(Sorts.descending("createdAt"))
                .first();
        assertThat(workerLastReply)
                .as("Ford worker should have produced at least one ASSISTANT "
                        + "message — otherwise Arthur synthesised over an empty source")
                .isNotNull();
        String workerContent = workerLastReply.getString("content");
        // Worker ≥ 20 chars: "[]" or single-word replies fail; a real
        // tool result ("Hier sind die Dateien: …" or even "no docs in
        // this project") clears the bar.
        assertThat(workerContent == null ? 0 : workerContent.length())
                .as("Ford worker's ASSISTANT message must be ≥ 20 chars; got: '%s'", workerContent)
                .isGreaterThanOrEqualTo(20);

        // ─── Persist the reply + worker output for human verification.
        exportResult(arthurId, workerId, worker.getString("recipeName"), arthurContent, workerContent);
    }

    /**
     * Writes the Arthur synthesis + the underlying Ford worker reply +
     * a process-tree summary to {@code qa/results/ArthurFordTest/<ts>/}
     * so the actual LLM output can be inspected after the test exits.
     */
    private void exportResult(
            String arthurId,
            String workerId,
            @Nullable String workerRecipe,
            @Nullable String arthurReply,
            @Nullable String workerReply) {
        try {
            Path qa = Path.of("").toAbsolutePath();
            Path results = (qa.getFileName().toString().equals("ai-test") ? qa.getParent() : qa.resolve("qa"))
                    .resolve("results")
                    .resolve("ArthurFordTest")
                    .resolve(LocalDateTime.now().format(DateTimeFormatter.ofPattern("yyyy-MM-dd_HH-mm-ss")));
            Files.createDirectories(results);

            int arthurWords = LlmReplyAssertions.wordCount(arthurReply);
            int workerWords = LlmReplyAssertions.wordCount(workerReply);
            String header = "# ArthurFordTest — Arthur synthesis over a Ford worker\n\n"
                    + "Arthur process:    " + arthurId + "\n"
                    + "Worker process:    " + workerId + "\n"
                    + "Worker recipe:     " + workerRecipe + "\n"
                    + "Arthur word count: " + arthurWords + "\n"
                    + "Worker word count: " + workerWords + "\n\n"
                    + "---\n\n## Arthur synthesis\n\n";
            Files.writeString(
                    results.resolve("arthur-reply.md"),
                    header + (arthurReply == null ? "" : arthurReply),
                    StandardCharsets.UTF_8);
            Files.writeString(
                    results.resolve("worker-reply.md"),
                    "# Ford worker (recipe: " + workerRecipe + ") raw reply\n\n"
                            + (workerReply == null ? "" : workerReply),
                    StandardCharsets.UTF_8);

            StringBuilder summary = new StringBuilder();
            summary.append("Test:    ArthurFordTest\n");
            summary.append("Tenant:  ").append(TENANT).append('\n');
            summary.append("Project: ").append(SEED_PROJECT).append('\n');
            summary.append("\n── All processes (this tenant) ──\n");
            for (Document p : findAllProcesses()) {
                String parent = p.getString("parentProcessId");
                summary.append(String.format(
                        "  %-12s %-30s parent=%s status=%s recipe=%s%n",
                        p.getString("thinkEngine"),
                        p.getString("name"),
                        parent == null ? "-" : parent,
                        p.getString("status"),
                        p.getString("recipeName")));
            }
            Files.writeString(results.resolve("_summary.txt"), summary.toString(), StandardCharsets.UTF_8);
            System.out.println("[ArthurFordTest] result exported to " + results.toAbsolutePath());
        } catch (IOException e) {
            System.err.println("[ArthurFordTest] result export failed: " + e);
        }
    }

    private List<Document> findAllProcesses() {
        List<Document> out = new ArrayList<>();
        mongo.getCollection("think_processes")
                .find(Filters.eq("tenantId", TENANT))
                .into(out);
        return out;
    }

    private Document findOne(String collection, org.bson.conversions.Bson filter) {
        return mongo.getCollection(collection).find(filter).first();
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
}
