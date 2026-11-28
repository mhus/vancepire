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
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Date;
import java.util.List;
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
 * Regression guard for the parent-relay flow on the new
 * {@code REPLY}-channel (see
 * {@code planning/archive/process-engine-reply-channel.md}, FINDINGS for
 * {@code sess_fb385930} and {@code sess_97483d45}).
 *
 * <p>Before the refactor, a Ford-worker finishing with
 * {@code awaiting=true} would update its lane to BLOCKED, the
 * legacy {@code ParentNotificationListener} would queue a
 * BLOCKED ProcessEvent on Arthur's inbox, and
 * {@code tryAutoWaitOnDelegationPointerBlocked} would yield without
 * an LLM round-trip — leaving Arthur silent and the user staring at
 * the worker's reply attributed to the worker's process id rather
 * than to Arthur.
 *
 * <p>The pilot wiring of {@code ProgressEmitter.emitReply} +
 * {@code SteerMessage.Reply} explicitly notifies the parent with a
 * dedicated Reply message that the predicate doesn't recognise as a
 * pure parking event; Arthur runs the LLM turn, picks
 * {@code RELAY}, and emits its own ASSISTANT message containing
 * the worker's content. The test asserts exactly that:
 *
 * <ol>
 *   <li>Arthur spawns a Ford worker.</li>
 *   <li>The worker produces an ASSISTANT reply.</li>
 *   <li>Arthur then produces an ASSISTANT message with a
 *       {@code createdAt} strictly after the worker's reply.</li>
 * </ol>
 */
@SpringBootTest(
        classes = VanceBrainApplication.class,
        webEnvironment = SpringBootTest.WebEnvironment.DEFINED_PORT)
@ActiveProfiles("aitest")
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@Tag("llm")
class ArthurRelaysWorkerReplyTest {

    private static final FootProcess foot = new FootProcess();

    private static final String TENANT = "acme";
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
    void arthurRelaysFordReplyAfterWorkerReply() throws Exception {
        FootProcess.CommandResult connect = foot.command("/connect");
        assertThat(connect.matched()).isTrue();
        boolean opened = pollUntil(Duration.ofSeconds(30),
                () -> Boolean.TRUE.equals(foot.state().get("connectionOpen")));
        assertThat(opened).isTrue();

        FootProcess.CommandResult create = foot.command("/session-create " + SEED_PROJECT);
        assertThat(create.matched())
                .as("/session-create should resolve")
                .isTrue();

        boolean arthurAppeared = pollUntil(Duration.ofSeconds(15), () -> findArthur() != null);
        assertThat(arthurAppeared)
                .as("Arthur chat-process should appear within 15s")
                .isTrue();
        Document arthur = findArthur();
        String arthurId = arthur.getObjectId("_id").toHexString();

        // Force a delegate: ask Arthur for something he must hand off
        // to a worker (the recipe-list / web-research family).
        FootProcess.InputResult chat = foot.chat(
                "Bitte starte einen Worker (recipe `quick-lookup`) und lass ihn "
                        + "kurz die Dokumente im Projekt auflisten. Selbst raten "
                        + "ist nicht erlaubt.");
        assertThat(chat.ok())
                .as("/debug/chat should succeed; error: %s", chat.error())
                .isTrue();

        boolean fordSpawned = pollUntil(Duration.ofSeconds(120), () -> {
            long count = mongo.getCollection("think_processes")
                    .countDocuments(Filters.and(
                            Filters.eq("parentProcessId", arthurId),
                            Filters.eq("thinkEngine", "ford")));
            return count >= 1;
        });
        assertThat(fordSpawned)
                .as("Arthur must spawn a Ford worker within 120s")
                .isTrue();

        Document worker = mongo.getCollection("think_processes")
                .find(Filters.and(
                        Filters.eq("parentProcessId", arthurId),
                        Filters.eq("thinkEngine", "ford")))
                .sort(Sorts.descending("_id"))
                .first();
        assertThat(worker).isNotNull();
        String workerId = worker.getObjectId("_id").toHexString();

        // Wait until the worker has produced an ASSISTANT message.
        // That's the trigger event for the REPLY-channel flow.
        boolean workerReplied = pollUntil(Duration.ofSeconds(150), () -> {
            Document m = mongo.getCollection("chat_messages")
                    .find(Filters.and(
                            Filters.eq("thinkProcessId", workerId),
                            Filters.eq("role", "ASSISTANT")))
                    .sort(Sorts.descending("createdAt"))
                    .first();
            return m != null && substantial(m.getString("content"));
        });
        assertThat(workerReplied)
                .as("Ford worker must produce an ASSISTANT reply within 150s")
                .isTrue();

        Document workerReply = mongo.getCollection("chat_messages")
                .find(Filters.and(
                        Filters.eq("thinkProcessId", workerId),
                        Filters.eq("role", "ASSISTANT")))
                .sort(Sorts.descending("createdAt"))
                .first();
        Instant workerReplyAt = toInstant(workerReply.get("createdAt"));
        assertThat(workerReplyAt)
                .as("worker reply createdAt must be parseable")
                .isNotNull();

        // The load-bearing assertion: AFTER the worker's reply,
        // Arthur emits an ASSISTANT message of his own. Pre-pilot
        // this would never happen because Auto-WAIT suppressed the
        // LLM turn. The new REPLY-channel breaks the predicate and
        // the LLM runs, picks RELAY, and writes the reply.
        boolean arthurRelayed = pollUntil(Duration.ofSeconds(120), () -> {
            Document latest = mongo.getCollection("chat_messages")
                    .find(Filters.and(
                            Filters.eq("thinkProcessId", arthurId),
                            Filters.eq("role", "ASSISTANT"),
                            Filters.gt("createdAt", Date.from(workerReplyAt))))
                    .sort(Sorts.ascending("createdAt"))
                    .first();
            return latest != null && substantial(latest.getString("content"));
        });
        assertThat(arthurRelayed)
                .as("Arthur must emit an ASSISTANT message after the worker's "
                        + "reply within 120s (worker reply at " + workerReplyAt
                        + "). If this fails the auto-WAIT path swallowed the "
                        + "worker reply — check brain.log for 'auto-WAIT: ... "
                        + "BLOCKED event(s) from delegation worker' before the "
                        + "Reply queue lands.")
                .isTrue();

        Document arthurRelay = mongo.getCollection("chat_messages")
                .find(Filters.and(
                        Filters.eq("thinkProcessId", arthurId),
                        Filters.eq("role", "ASSISTANT"),
                        Filters.gt("createdAt", Date.from(workerReplyAt))))
                .sort(Sorts.ascending("createdAt"))
                .first();

        exportResult(arthurId, workerId,
                worker.getString("recipeName"),
                arthurRelay.getString("content"),
                workerReply.getString("content"));
    }

    private Document findArthur() {
        return mongo.getCollection("think_processes")
                .find(Filters.and(
                        Filters.eq("tenantId", TENANT),
                        Filters.eq("thinkEngine", "arthur")))
                .sort(Sorts.descending("_id"))
                .first();
    }

    private static boolean substantial(String content) {
        return content != null && content.trim().length() >= 20;
    }

    private static Instant toInstant(Object raw) {
        if (raw instanceof Date d) return d.toInstant();
        if (raw instanceof Instant i) return i;
        return null;
    }

    private void exportResult(
            String arthurId,
            String workerId,
            String workerRecipe,
            String arthurReply,
            String workerReply) {
        try {
            Path cwd = Path.of("").toAbsolutePath();
            Path results = (cwd.getFileName().toString().equals("ai-test")
                    ? cwd.getParent() : cwd.resolve("qa"))
                    .resolve("results")
                    .resolve("ArthurRelaysWorkerReplyTest")
                    .resolve(LocalDateTime.now().format(
                            DateTimeFormatter.ofPattern("yyyy-MM-dd_HH-mm-ss")));
            Files.createDirectories(results);
            String header =
                    "# ArthurRelaysWorkerReplyTest — REPLY-channel pilot\n\n"
                            + "Arthur:      " + arthurId + "\n"
                            + "Worker:      " + workerId + "\n"
                            + "Worker recipe: " + workerRecipe + "\n\n"
                            + "---\n\n## Arthur RELAY\n\n";
            Files.writeString(results.resolve("arthur-relay.md"),
                    header + (arthurReply == null ? "" : arthurReply),
                    StandardCharsets.UTF_8);
            Files.writeString(results.resolve("worker-reply.md"),
                    "# Ford worker (recipe: " + workerRecipe + ") reply\n\n"
                            + (workerReply == null ? "" : workerReply),
                    StandardCharsets.UTF_8);

            StringBuilder summary = new StringBuilder();
            summary.append("Test:    ArthurRelaysWorkerReplyTest\n");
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
            Files.writeString(results.resolve("_summary.txt"),
                    summary.toString(),
                    StandardCharsets.UTF_8);
            System.out.println("[ArthurRelaysWorkerReplyTest] result exported to "
                    + results.toAbsolutePath());
        } catch (IOException e) {
            System.err.println("[ArthurRelaysWorkerReplyTest] result export failed: " + e);
        }
    }

    private List<Document> findAllProcesses() {
        List<Document> out = new ArrayList<>();
        mongo.getCollection("think_processes")
                .find(Filters.eq("tenantId", TENANT))
                .into(out);
        return out;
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
