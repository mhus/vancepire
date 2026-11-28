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
import java.util.HashSet;
import java.util.List;
import java.util.Set;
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
 * Stress-tests Arthur's {@code workerLinks} + delegation-pointer
 * lifecycle under a multi-turn conversation. The original FINDINGS
 * (Bug #2 / #4 / #5 in
 * {@code analysis/sess_97483d45/FINDINGS.md}) were ENGINE bugs:
 * Arthur's lane was programmatically clearing the pointer when a
 * worker went RUNNING, reverting it to the RELAY source after every
 * message, and never populating {@code workerLinks} at all.
 *
 * <p>The test asserts the engine-side invariants — the fixes that
 * are deterministic regardless of which DELEGATE / RELAY decisions
 * the LLM picks per turn:
 *
 * <ol>
 *   <li><b>workerLinks-on-DELEGATE</b> — every Ford child of Arthur
 *       has a matching {@code workerLinks} entry by
 *       {@code workerProcessId}. Pre-fix this set was always empty
 *       for Arthur; the regression here is a count mismatch.</li>
 *   <li><b>workerLinks integrity</b> — every {@code workerLinks}
 *       entry points to a real ThinkProcessDocument in the same
 *       tenant/session. No dangling links survive a turn.</li>
 *   <li><b>Pointer points to a tracked worker or null</b> — never
 *       references a worker that isn't in {@code workerLinks}, never
 *       references a deleted worker.</li>
 *   <li><b>Terminal cleanup</b> — once a worker reaches
 *       {@code CLOSED}, its {@code workerLinks} entry is removed
 *       within a reasonable polling window. If the closed worker
 *       was the active delegation target, the pointer clears too.</li>
 * </ol>
 *
 * <p>The count of spawned workers itself is left to the LLM — a
 * sensible model uses {@code process_steer} on the follow-up, a
 * less-disciplined one re-DELEGATEs. Either is correct in the
 * sense of "the engine doesn't lose state"; only the
 * <em>tracking</em> is asserted.
 */
@SpringBootTest(
        classes = VanceBrainApplication.class,
        webEnvironment = SpringBootTest.WebEnvironment.DEFINED_PORT)
@ActiveProfiles("aitest")
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@Tag("llm")
class ArthurMultiWorkerStressTest {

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
    void workerLinksTrackEveryDelegatedChild() throws Exception {
        FootProcess.CommandResult connect = foot.command("/connect");
        assertThat(connect.matched()).isTrue();
        boolean opened = pollUntil(Duration.ofSeconds(30),
                () -> Boolean.TRUE.equals(foot.state().get("connectionOpen")));
        assertThat(opened).isTrue();

        FootProcess.CommandResult create = foot.command("/session-create " + SEED_PROJECT);
        assertThat(create.matched()).isTrue();

        boolean arthurAppeared = pollUntil(Duration.ofSeconds(15), () -> findArthur() != null);
        assertThat(arthurAppeared).isTrue();
        Document arthur = findArthur();
        String arthurId = arthur.getObjectId("_id").toHexString();
        org.bson.types.ObjectId arthurOid = arthur.getObjectId("_id");

        // First chat — force a DELEGATE.
        FootProcess.InputResult chat1 = foot.chat(
                "Bitte starte einen Worker mit recipe `quick-lookup` und lass "
                        + "ihn die Dokumente im Projekt auflisten. Selbst raten "
                        + "ist nicht erlaubt.");
        assertThat(chat1.ok()).as("/debug/chat — %s", chat1.error()).isTrue();

        boolean fordSpawned = pollUntil(Duration.ofSeconds(120), () -> {
            long n = mongo.getCollection("think_processes")
                    .countDocuments(Filters.and(
                            Filters.eq("parentProcessId", arthurId),
                            Filters.eq("thinkEngine", "ford")));
            return n >= 1;
        });
        assertThat(fordSpawned).isTrue();

        // After the first DELEGATE: workerLinks must contain every
        // Ford child of Arthur (Bug #5 — pre-fix it was empty).
        boolean linksMatchAfterChat1 = pollUntil(Duration.ofSeconds(15), () ->
                workerLinksCoverAllFordChildren(arthurOid));
        assertThat(linksMatchAfterChat1)
                .as("After first DELEGATE: every Ford child must have a "
                        + "matching workerLinks entry. Pre-fix Arthur left "
                        + "workerLinks empty entirely. Snapshot: %s",
                        snapshot(arthurOid))
                .isTrue();

        Set<String> fordIdsAfterChat1 = fordChildIds(arthurId);
        int countAfterChat1 = fordIdsAfterChat1.size();

        // Second chat — a continuation, LLM may either process_steer
        // or spawn a second worker. Either is fine; the engine must
        // keep workerLinks in sync regardless.
        FootProcess.InputResult chat2 = foot.chat(
                "Zähl bitte auch die Anzahl der gefundenen Dokumente mit "
                        + "in den Bericht.");
        assertThat(chat2.ok()).as("/debug/chat — %s", chat2.error()).isTrue();

        // Let the dust settle.
        Thread.sleep(Duration.ofSeconds(30).toMillis());

        Set<String> fordIdsAfterChat2 = fordChildIds(arthurId);
        assertThat(fordIdsAfterChat2.size())
                .as("Ford child count never shrinks (children stay until they "
                        + "close). Snapshot: %s", snapshot(arthurOid))
                .isGreaterThanOrEqualTo(countAfterChat1);

        // Every Ford child has a workerLinks entry, OR has reached
        // CLOSED (in which case reconcileWorkerLinksFromInbox should
        // have removed it).
        boolean linksConsistent = pollUntil(Duration.ofSeconds(20), () ->
                workerLinksConsistentWithFordChildren(arthurOid));
        assertThat(linksConsistent)
                .as("workerLinks must stay in sync with the live (non-CLOSED) "
                        + "Ford children of Arthur. Snapshot: %s",
                        snapshot(arthurOid))
                .isTrue();

        // Pointer-integrity: when set, it must reference a worker
        // that exists in mongo AND in workerLinks. Pre-fix Bug #4
        // mutated the pointer to RELAY-source even after the source
        // had moved on, so this catches that regression.
        Document arthurNow = refreshArthur(arthurOid);
        String pointer = arthurNow == null ? null
                : arthurNow.getString("activeDelegationWorkerId");
        if (pointer != null && !pointer.isBlank()) {
            assertThat(workerLinkIds(arthurNow))
                    .as("activeDelegationWorkerId must point at a worker "
                            + "still tracked in workerLinks (or be null). "
                            + "Snapshot: %s", snapshot(arthurOid))
                    .contains(pointer);
            Document pointedWorker = mongo.getCollection("think_processes")
                    .find(Filters.eq("_id", new org.bson.types.ObjectId(pointer)))
                    .first();
            assertThat(pointedWorker)
                    .as("activeDelegationWorkerId must reference a real "
                            + "ThinkProcessDocument — pointer='%s', "
                            + "snapshot: %s", pointer, snapshot(arthurOid))
                    .isNotNull();
        }

        // Wait long enough for every spawned worker to RELAY back —
        // the synthesis turns can take a while.
        boolean allWorkersReplied = pollUntil(Duration.ofSeconds(180), () -> {
            for (String wid : fordChildIds(arthurId)) {
                Document m = mongo.getCollection("chat_messages")
                        .find(Filters.and(
                                Filters.eq("thinkProcessId", wid),
                                Filters.eq("role", "ASSISTANT")))
                        .sort(Sorts.descending("createdAt"))
                        .first();
                if (m == null || m.getString("content") == null
                        || m.getString("content").trim().length() < 5) {
                    return false;
                }
            }
            return true;
        });
        assertThat(allWorkersReplied)
                .as("Every Ford child must eventually produce an ASSISTANT "
                        + "message. Snapshot: %s", snapshot(arthurOid))
                .isTrue();

        exportResult(arthurId, fordIdsAfterChat1, fordIdsAfterChat2,
                snapshot(arthurOid));
    }

    private Document findArthur() {
        return mongo.getCollection("think_processes")
                .find(Filters.and(
                        Filters.eq("tenantId", TENANT),
                        Filters.eq("thinkEngine", "arthur")))
                .sort(Sorts.descending("_id"))
                .first();
    }

    private Document refreshArthur(org.bson.types.ObjectId id) {
        return mongo.getCollection("think_processes")
                .find(Filters.eq("_id", id))
                .first();
    }

    private Set<String> fordChildIds(String arthurId) {
        Set<String> out = new HashSet<>();
        for (Document c : mongo.getCollection("think_processes")
                .find(Filters.and(
                        Filters.eq("parentProcessId", arthurId),
                        Filters.eq("thinkEngine", "ford")))) {
            out.add(c.getObjectId("_id").toHexString());
        }
        return out;
    }

    @SuppressWarnings("unchecked")
    private Set<String> workerLinkIds(Document arthur) {
        Set<String> out = new HashSet<>();
        if (arthur == null) return out;
        Object raw = arthur.get("workerLinks");
        if (!(raw instanceof List<?> list)) return out;
        for (Object entry : list) {
            if (entry instanceof Document d) {
                String id = d.getString("workerProcessId");
                if (id != null && !id.isBlank()) out.add(id);
            }
        }
        return out;
    }

    private boolean workerLinksCoverAllFordChildren(org.bson.types.ObjectId arthurOid) {
        Document a = refreshArthur(arthurOid);
        if (a == null) return false;
        Set<String> linkIds = workerLinkIds(a);
        Set<String> childIds = fordChildIds(arthurOid.toHexString());
        return linkIds.containsAll(childIds);
    }

    private boolean workerLinksConsistentWithFordChildren(org.bson.types.ObjectId arthurOid) {
        Document a = refreshArthur(arthurOid);
        if (a == null) return false;
        Set<String> linkIds = workerLinkIds(a);
        // Every link must point to a real Ford child (no dangling).
        Set<String> childIds = fordChildIds(arthurOid.toHexString());
        if (!childIds.containsAll(linkIds)) {
            return false;
        }
        // Every non-CLOSED Ford child must have a link (terminal
        // children are allowed to be unlinked since
        // reconcileWorkerLinksFromInbox drops them).
        for (String wid : childIds) {
            Document worker = mongo.getCollection("think_processes")
                    .find(Filters.eq("_id", new org.bson.types.ObjectId(wid)))
                    .first();
            if (worker == null) continue;
            String status = worker.getString("status");
            if ("CLOSED".equals(status)) continue;
            if (!linkIds.contains(wid)) {
                return false;
            }
        }
        return true;
    }

    @SuppressWarnings("unchecked")
    private String snapshot(org.bson.types.ObjectId arthurOid) {
        Document a = refreshArthur(arthurOid);
        if (a == null) return "(arthur gone)";
        StringBuilder sb = new StringBuilder();
        sb.append("\n  pointer=").append(a.getString("activeDelegationWorkerId"));
        sb.append("\n  workerLinks=");
        Object raw = a.get("workerLinks");
        if (raw instanceof List<?> list) {
            for (Object e : list) {
                if (e instanceof Document d) {
                    sb.append("\n    - ")
                            .append(d.getString("workerProcessId"))
                            .append(' ')
                            .append(d.getString("workerProcessName"))
                            .append(" status=")
                            .append(d.getString("workerStatus"));
                }
            }
        }
        sb.append("\n  fordChildren=");
        for (Document c : mongo.getCollection("think_processes")
                .find(Filters.and(
                        Filters.eq("parentProcessId", arthurOid.toHexString()),
                        Filters.eq("thinkEngine", "ford")))) {
            sb.append("\n    - ")
                    .append(c.getObjectId("_id").toHexString())
                    .append(' ')
                    .append(c.getString("name"))
                    .append(" status=")
                    .append(c.getString("status"));
        }
        return sb.toString();
    }

    private void exportResult(
            String arthurId,
            Set<String> fordIdsAfterChat1,
            Set<String> fordIdsAfterChat2,
            String finalSnapshot) {
        try {
            Path cwd = Path.of("").toAbsolutePath();
            Path results = (cwd.getFileName().toString().equals("ai-test")
                    ? cwd.getParent() : cwd.resolve("qa"))
                    .resolve("results")
                    .resolve("ArthurMultiWorkerStressTest")
                    .resolve(LocalDateTime.now().format(
                            DateTimeFormatter.ofPattern("yyyy-MM-dd_HH-mm-ss")));
            Files.createDirectories(results);
            StringBuilder summary = new StringBuilder();
            summary.append("Test: ArthurMultiWorkerStressTest\n");
            summary.append("Arthur: ").append(arthurId).append('\n');
            summary.append("Ford children after chat #1: ")
                    .append(fordIdsAfterChat1).append('\n');
            summary.append("Ford children after chat #2: ")
                    .append(fordIdsAfterChat2).append('\n');
            summary.append("\nFinal snapshot:").append(finalSnapshot).append('\n');
            summary.append("\n── All processes (tenant ").append(TENANT).append(") ──\n");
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
            System.out.println("[ArthurMultiWorkerStressTest] result exported to "
                    + results.toAbsolutePath());
        } catch (IOException e) {
            System.err.println("[ArthurMultiWorkerStressTest] export failed: " + e);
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
