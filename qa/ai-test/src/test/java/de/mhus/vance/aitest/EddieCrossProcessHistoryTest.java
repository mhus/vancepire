package de.mhus.vance.aitest;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import com.mongodb.client.model.Filters;
import com.mongodb.client.model.Sorts;
import de.mhus.vance.brain.VanceBrainApplication;
import de.mhus.vance.shared.chat.ChatMessageService;
import de.mhus.vance.shared.thinkprocess.ThinkProcessService;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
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
 * Cross-process history v2 end-to-end test. Sets up the
 * Eddie → Arthur parent/child topology, makes the worker write a file,
 * then asserts that:
 *
 * <ol>
 *   <li>The worker's edit lands as a {@code FILE_EDIT} tag on its own
 *       {@code chat_messages} row (the v1 dispatcher hook still
 *       fires for workers).</li>
 *   <li>{@code ThinkProcessService.findDescendantIds} returns Eddie +
 *       the worker — proving the BFS over {@code parentProcessId}
 *       reaches the new project.</li>
 *   <li>{@code ChatMessageService.distinctResourceKeys} with the
 *       descendant set finds the worker's resource key from Eddie's
 *       point of view — the actual v2 query path.</li>
 * </ol>
 *
 * <p>Driven by an LLM — Eddie picks {@code project_create} +
 * {@code project_chat_send} via her structured action loop. Aborts
 * cleanly when no AI provider key is configured.
 *
 * <p>Run via {@code scripts/qa.sh verify -Dtest=EddieCrossProcessHistoryTest}.
 * See {@code planning/archive/process-history-search.md} v2 §7.1a.
 */
@SpringBootTest(
        classes = VanceBrainApplication.class,
        webEnvironment = SpringBootTest.WebEnvironment.DEFINED_PORT)
@ActiveProfiles("aitest")
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@Tag("llm")
class EddieCrossProcessHistoryTest {

    private static final FootProcess foot = new FootProcess();

    private static final String TENANT = "acme";
    private static final String USER_LOGIN = "wile.coyote";
    private static final String HUB_PROJECT = "_user_" + USER_LOGIN;
    private static final String WORKER_PROJECT = "cross-history-probe";
    private static final String TARGET_FILE = "probe.md";
    private static final Duration SPAWN_TIMEOUT = Duration.ofSeconds(120);
    /**
     * Generous window for the full Eddie → Arthur → (possibly Ford-worker)
     * chain to land a file. Arthur's default recipe is delegation-
     * oriented (his ALLOWED_TOOLS + recipe @read-only does not include
     * work_file_write), so the leaf that actually calls work_file_write
     * is typically a Ford-worker spawned via process_create_delegate.
     */
    private static final Duration WRITE_TIMEOUT = Duration.ofSeconds(300);

    @Autowired private MongoTemplate mongo;
    @Autowired private ChatMessageService chatMessageService;
    @Autowired private ThinkProcessService thinkProcessService;

    @DynamicPropertySource
    static void mongoProperties(DynamicPropertyRegistry registry) {
        MongoFixture.start();
        registry.add("spring.mongodb.uri", MongoFixture::uri);
        registry.add("spring.mongodb.database", () -> MongoFixture.DATABASE);
        InProcessRunner.configure(registry);
    }

    /** The worker writes its files on the runner, which accepts tokens signed with the system key. */
    @BeforeAll
    void trustInProcessRunner(@Autowired de.mhus.vance.shared.keystore.KeyService keyService) {
        InProcessRunner.trust(keyService);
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
    void scopeChildren_findsWorkerEditFromEddiePerspective() throws Exception {
        assumeAiProviderConfigured();

        // ─── 1. Login + hub session. Login mints the _user_ home project
        //         and SessionChatBootstrapper starts Eddie there.
        FootProcess.CommandResult connect = foot.command("/connect");
        assertThat(connect.matched()).isTrue();
        boolean opened = pollUntil(Duration.ofSeconds(30),
                () -> Boolean.TRUE.equals(foot.state().get("connectionOpen")));
        assertThat(opened).isTrue();

        FootProcess.CommandResult create = foot.command("/session-create " + HUB_PROJECT);
        assertThat(create.matched()).isTrue();

        boolean eddieAppeared = pollUntil(Duration.ofSeconds(15), () -> {
            Document p = findOne("think_processes",
                    Filters.and(
                            Filters.eq("tenantId", TENANT),
                            Filters.eq("thinkEngine", "eddie")));
            return p != null;
        });
        assertThat(eddieAppeared).isTrue();

        Document eddieProcess = findOne("think_processes",
                Filters.and(
                        Filters.eq("tenantId", TENANT),
                        Filters.eq("thinkEngine", "eddie")));
        assertThat(eddieProcess).isNotNull();
        String eddieProcessId = eddieProcess.getObjectId("_id").toHexString();

        // Clean up any prior worker project from previous test runs
        // (shared mongo container — best-effort).
        mongo.getCollection("projects").deleteMany(
                Filters.and(
                        Filters.eq("tenantId", TENANT),
                        Filters.eq("name", WORKER_PROJECT)));

        // ─── 2. Tell Eddie to spawn a worker AND task the worker with
        //         a workspace write — both in one user turn so the
        //         action loop has the right intent.
        FootProcess.InputResult chat = foot.chat(
                "Bitte leg ein neues Projekt mit dem exakten Namen `"
                        + WORKER_PROJECT + "` an. Ziel: history-tag probe.\n"
                        + "\n"
                        + "WICHTIG: Übergib dem Worker als initialPrompt diesen "
                        + "wörtlichen Auftrag:\n"
                        + "\n"
                        + "  \"Lege bitte im Workspace eine Datei '" + TARGET_FILE
                        + "' an mit dem Inhalt 'cross-process probe'. "
                        + "Falls du selbst kein Schreib-Tool hast, delegiere die "
                        + "Aufgabe an einen Worker mit Schreibrechten "
                        + "(z.B. ford-recipe). Bestätige danach kurz, dass die "
                        + "Datei geschrieben wurde.\"");
        assertThat(chat.ok())
                .as("/debug/chat should succeed; error: %s", chat.error())
                .isTrue();

        // ─── 3. Worker project + Arthur chat-process must materialise.
        Document workerProject = pollForOne("projects",
                Filters.and(
                        Filters.eq("tenantId", TENANT),
                        Filters.eq("name", WORKER_PROJECT)),
                SPAWN_TIMEOUT);
        assertThat(workerProject)
                .as("Eddie should call project_create within %ds",
                        SPAWN_TIMEOUT.toSeconds())
                .isNotNull();

        Document workerSession = pollForOne("sessions",
                Filters.eq("projectId", WORKER_PROJECT),
                Duration.ofSeconds(30));
        assertThat(workerSession).isNotNull();

        Document workerArthur = pollForOne("think_processes",
                Filters.and(
                        Filters.eq("sessionId", workerSession.getString("sessionId")),
                        Filters.eq("name", "chat"),
                        Filters.eq("thinkEngine", "arthur")),
                Duration.ofSeconds(30));
        assertThat(workerArthur).isNotNull();
        assertThat(workerArthur.getString("parentProcessId"))
                .as("Worker Arthur's parentProcessId must point back to Eddie")
                .isEqualTo(eddieProcessId);
        String workerArthurId = workerArthur.getObjectId("_id").toHexString();

        // ─── 4. Wait for FILE_EDIT to land somewhere in Eddie's
        //         descendant tree. Could be on the worker Arthur OR on
        //         a Ford-worker that Arthur delegates the write to —
        //         either path proves the cross-process tag chain works.
        boolean tagged = pollUntil(WRITE_TIMEOUT, () -> {
            Set<String> descendants =
                    thinkProcessService.findDescendantIds(eddieProcessId);
            Document hit = findOne("chat_messages",
                    Filters.and(
                            Filters.eq("tenantId", TENANT),
                            Filters.in("thinkProcessId", descendants),
                            Filters.eq("role", "ASSISTANT"),
                            Filters.in("tags", "FILE_EDIT")));
            return hit != null;
        });
        if (!tagged) {
            dumpDescendantHistoryOnFailure(eddieProcessId);
        }
        assertThat(tagged)
                .as("Eddie's descendant tree should contain at least one "
                        + "ASSISTANT message tagged FILE_EDIT within %ds. "
                        + "Worker Arthur typically delegates the write to a "
                        + "Ford-worker, so the FILE_EDIT may land on the "
                        + "grand-child process. If this fails: check the "
                        + "diagnostic dump above.",
                        WRITE_TIMEOUT.toSeconds())
                .isTrue();

        // Re-resolve descendants once after the wait so the grand-child
        // (Ford-worker spawned mid-poll) is included.
        Set<String> descendantIds = thinkProcessService.findDescendantIds(eddieProcessId);
        Document workerTaggedMsg = findOne("chat_messages",
                Filters.and(
                        Filters.eq("tenantId", TENANT),
                        Filters.in("thinkProcessId", descendantIds),
                        Filters.eq("role", "ASSISTANT"),
                        Filters.in("tags", "FILE_EDIT")));
        @SuppressWarnings("unchecked")
        List<String> workerTags = (List<String>) workerTaggedMsg.get("tags");
        String actualWriterProcessId = workerTaggedMsg.getString("thinkProcessId");

        // ─── 5. Descendant resolution: Eddie's descendant set must
        //         include Eddie + worker Arthur + (if used) Ford-worker.
        assertThat(descendantIds)
                .as("findDescendantIds(eddie) must contain Eddie + worker Arthur")
                .contains(eddieProcessId, workerArthurId);
        assertThat(descendantIds)
                .as("findDescendantIds(eddie) must contain the actual file-"
                        + "writing process (%s)", actualWriterProcessId)
                .contains(actualWriterProcessId);

        // ─── 6. The actual v2 contract: cross-process distinct query
        //         from Eddie's perspective finds the worker's workspace edit
        //         in the descendant tree ending with our TARGET_FILE.
        //         work_file_write is history-tagged WORKSPACE:<processId>/<path>
        //         (the "workspace" label → HistoryTagBuilder.LABEL_WORKSPACE),
        //         so the key is WORKSPACE:<workerProcessId>/probe.md.
        List<String> resourcesFromEddie = chatMessageService.distinctResourceKeys(
                TENANT, descendantIds, /*since*/ null);
        assertThat(resourcesFromEddie)
                .as("From Eddie's scope=children query, the worker's WORKSPACE "
                        + "resource ending in '%s' must appear in the distinct list. "
                        + "Got: %s", TARGET_FILE, resourcesFromEddie)
                .anyMatch(k -> k.startsWith("WORKSPACE:")
                        && k.endsWith(TARGET_FILE));

        // ─── 7. Negative control: a process-local query on Eddie alone
        //         must NOT see the descendant's resource — the widening
        //         is load-bearing.
        List<String> resourcesEddieAlone = chatMessageService.distinctResourceKeys(
                TENANT, Set.of(eddieProcessId), /*since*/ null);
        assertThat(resourcesEddieAlone)
                .as("Eddie's process-local distinct query must NOT include "
                        + "the descendant's SCRATCH resource — that's what "
                        + "makes scope=children non-trivial. Got: %s",
                        resourcesEddieAlone)
                .noneMatch(k -> k.startsWith("WORKSPACE:")
                        && k.endsWith(TARGET_FILE));

        // ─── 8. Persist artefact for human inspection — file list + tags.
        exportResult(eddieProcessId, workerArthurId, resourcesFromEddie, workerTags);
    }

    private void exportResult(
            String eddieProcessId,
            String workerArthurId,
            List<String> resourcesFromEddie,
            List<String> workerTags) {
        try {
            Path qa = Path.of("").toAbsolutePath();
            Path results = (qa.getFileName().toString().equals("ai-test")
                    ? qa.getParent() : qa.resolve("qa"))
                    .resolve("results")
                    .resolve("EddieCrossProcessHistoryTest")
                    .resolve(LocalDateTime.now().format(
                            DateTimeFormatter.ofPattern("yyyy-MM-dd_HH-mm-ss")));
            Files.createDirectories(results);

            StringBuilder s = new StringBuilder();
            s.append("# EddieCrossProcessHistoryTest\n\n");
            s.append("Eddie process:    ").append(eddieProcessId).append('\n');
            s.append("Worker process:   ").append(workerArthurId).append('\n');
            s.append("Worker tags:      ").append(workerTags).append('\n');
            s.append("\n## Resources visible from Eddie's scope=children\n\n");
            for (String r : resourcesFromEddie) {
                s.append("- `").append(r).append("`\n");
            }
            Files.writeString(results.resolve("summary.md"),
                    s.toString(), StandardCharsets.UTF_8);

            // Worker's full chat
            StringBuilder hist = new StringBuilder();
            hist.append("# Worker Arthur chat (").append(workerArthurId).append(")\n\n");
            int idx = 0;
            for (Document msg : mongo.getCollection("chat_messages")
                    .find(Filters.eq("thinkProcessId", workerArthurId))
                    .sort(Sorts.ascending("createdAt"))) {
                hist.append("## [").append(idx++).append("] ")
                        .append(msg.getString("role")).append("\n\n");
                Object tags = msg.get("tags");
                if (tags != null) hist.append("Tags: ").append(tags).append("\n\n");
                String c = msg.getString("content");
                hist.append(c == null ? "(null)" : c).append("\n\n");
            }
            Files.writeString(results.resolve("worker-history.md"),
                    hist.toString(), StandardCharsets.UTF_8);

            System.out.println("[EddieCrossProcessHistoryTest] result exported to "
                    + results.toAbsolutePath());
        } catch (IOException e) {
            System.err.println("[EddieCrossProcessHistoryTest] export failed: " + e);
        }
    }

    /**
     * On poll-timeout: dump every chat_message belonging to a process
     * in Eddie's descendant tree, with role + tags + content snippet.
     * Goes to stdout so surefire captures it — makes the failure
     * actionable instead of "FILE_EDIT not found within 300s".
     */
    private void dumpDescendantHistoryOnFailure(String eddieProcessId) {
        try {
            Set<String> descendants = thinkProcessService.findDescendantIds(eddieProcessId);
            System.out.println("[EddieCrossProcessHistoryTest] timeout diagnostic — "
                    + "descendants of Eddie (" + eddieProcessId + "): " + descendants);
            for (String pid : descendants) {
                Document proc = findOne("think_processes",
                        Filters.eq("_id", new org.bson.types.ObjectId(pid)));
                String engine = proc == null ? "?" : proc.getString("thinkEngine");
                String name = proc == null ? "?" : proc.getString("name");
                System.out.println("  process " + pid + " engine=" + engine + " name=" + name);
                int n = 0;
                for (Document msg : mongo.getCollection("chat_messages")
                        .find(Filters.eq("thinkProcessId", pid))
                        .sort(Sorts.ascending("createdAt"))) {
                    String role = msg.getString("role");
                    Object tags = msg.get("tags");
                    String c = msg.getString("content");
                    String preview = c == null ? "(null)"
                            : (c.length() > 200 ? c.substring(0, 200) + "…" : c);
                    System.out.println(String.format(
                            "    [%d] role=%s tags=%s\n        %s",
                            n++, role, tags, preview));
                }
            }
        } catch (RuntimeException e) {
            System.out.println("[EddieCrossProcessHistoryTest] dump failed: " + e);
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
