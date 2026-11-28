package de.mhus.vance.aitest;

import static org.assertj.core.api.Assertions.assertThat;

import com.mongodb.client.model.Filters;
import com.mongodb.client.model.Sorts;
import de.mhus.vance.shared.settings.SettingWriteOrigin;
import de.mhus.vance.api.kit.KitImportMode;
import de.mhus.vance.api.kit.KitImportRequestDto;
import de.mhus.vance.api.kit.KitInheritDto;
import de.mhus.vance.brain.VanceBrainApplication;
import de.mhus.vance.brain.kit.KitService;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.Duration;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.stream.Stream;
import org.jspecify.annotations.Nullable;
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
 * E2E test for the Caller-Migration: Arthur's DELEGATE-action with
 * {@code preset} omitted should route through
 * {@code process_create_delegate}, not the classic
 * {@code process_spawn}.
 *
 * <p>Flow:
 * <ol>
 *   <li>User sends an ambiguous prompt that doesn't obviously match
 *       any specific recipe (so Arthur should NOT use a known
 *       preset like 'web-research' / 'analyze').</li>
 *   <li>Arthur emits {@code DELEGATE} without {@code preset}.</li>
 *   <li>{@code ArthurEngine.handleDelegate} routes to
 *       {@code process_create_delegate}.</li>
 *   <li>The selector picks a recipe (or fires Slart fallback) and
 *       spawns a worker.</li>
 * </ol>
 *
 * <p>Empirical: we don't enforce a specific recipe (the LLM may
 * still find a plausible explicit preset). What we DO assert is
 * that <strong>some</strong> worker got spawned under Arthur, and
 * — when the selector path was taken — the brain.log carries
 * Arthur's {@code DELEGATE via selector} marker.
 *
 * <p>Cost: 1 Arthur turn + selector + maybe Slart-fallback +
 * spawned worker turn. Latency 60-180s. Wallclock cap 5min.
 */
@SpringBootTest(
        classes = VanceBrainApplication.class,
        webEnvironment = SpringBootTest.WebEnvironment.DEFINED_PORT)
@ActiveProfiles("aitest")
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@Tag("llm")
class ArthurSelectorDelegateLlmTest {

    private static final String TENANT = "acme";
    private static final String PROJECT = "instant-hole";
    private static final String USERNAME = "wile.coyote";

    /** essay-kit gives us essay-pipeline + outline_loop etc. — but
     *  we will deliberately phrase the request so none of those is
     *  the obvious match. */
    private static final Path KIT_FIXTURE = Path.of(
                    "..", "kits", "essay")
            .toAbsolutePath().normalize();

    private static final Duration ARTHUR_TURN_TIMEOUT = Duration.ofMinutes(2);
    private static final Duration WORKER_SPAWN_TIMEOUT = Duration.ofMinutes(5);

    private final FootProcess foot = new FootProcess();

    @Autowired private MongoTemplate mongo;
    @Autowired private KitService kitService;

    @DynamicPropertySource
    static void mongoProperties(DynamicPropertyRegistry registry) {
        AbstractAiTest.wipeAiTestArtifacts();
        MongoFixture.start();
        registry.add("spring.mongodb.uri", MongoFixture::uri);
        registry.add("spring.mongodb.database", () -> MongoFixture.DATABASE);
    }

    @BeforeAll
    void setUp() throws Exception {
        assertThat(Files.isDirectory(KIT_FIXTURE))
                .as("essay-kit fixture must exist at %s", KIT_FIXTURE).isTrue();
        Path scratch = Path.of("target", "ai-test", "arthur-selector-kit-source")
                .toAbsolutePath().normalize();
        copyTree(KIT_FIXTURE, scratch);

        KitImportRequestDto req = new KitImportRequestDto();
        req.setProjectId(PROJECT);
        req.setMode(KitImportMode.INSTALL);
        KitInheritDto src = new KitInheritDto();
        src.setUrl(scratch.toUri().toString());
        req.setSource(src);
        kitService.install(TENANT, req, USERNAME, SettingWriteOrigin.USER);

        foot.start("foot-application-aitest.yaml");
        boolean up = foot.waitForHealth(Duration.ofSeconds(60));
        assertThat(up)
                .as("foot should expose /debug/health within 60s — see %s",
                        foot.workdir().resolve("foot.log"))
                .isTrue();
    }

    @AfterAll
    void stopFoot() {
        foot.stop();
    }

    @Test
    void arthur_delegateWithoutPreset_routesThroughSelector() throws Exception {
        FootProcess.CommandResult connect = foot.command("/connect");
        assertThat(connect.matched()).isTrue();
        boolean opened = pollUntil(Duration.ofSeconds(30),
                () -> Boolean.TRUE.equals(foot.state().get("connectionOpen")));
        assertThat(opened).as("WebSocket open").isTrue();

        FootProcess.CommandResult create = foot.command("/session-create " + PROJECT);
        assertThat(create.matched()).as("/session-create").isTrue();

        boolean arthurUp = pollUntil(Duration.ofSeconds(20),
                () -> findOne("think_processes",
                        Filters.and(
                                Filters.eq("tenantId", TENANT),
                                Filters.eq("thinkEngine", "arthur"))) != null);
        assertThat(arthurUp).as("Arthur process spawned").isTrue();
        Document arthur = mongo.getCollection("think_processes")
                .find(Filters.and(
                        Filters.eq("tenantId", TENANT),
                        Filters.eq("thinkEngine", "arthur")))
                .sort(Sorts.descending("_id"))
                .first();
        String arthurId = arthur.getObjectId("_id").toHexString();
        long workersBefore = mongo.getCollection("think_processes")
                .countDocuments(Filters.and(
                        Filters.eq("tenantId", TENANT),
                        Filters.eq("parentProcessId", arthurId)));

        // Deliberately ambiguous prompt — none of the recipe names
        // (essay-pipeline, web-research, analyze, code-read,
        // marvin-worker, default, council-*) is an obvious match.
        // Plus an explicit nudge to NOT preselect a preset, to bias
        // Arthur towards the selector path.
        String userPrompt =
                "Ich brauche einen kurzen, kreativen Geburtstagsgruß "
                        + "für meine Kollegin Sarah, eine Software-Architektin. "
                        + "Etwa 80-100 Wörter, lockerer Ton, ein kleiner "
                        + "fachlicher Insider-Witz darf rein. Bitte "
                        + "delegate die Aufgabe an einen Worker — "
                        + "falls kein vorgegebenes Recipe perfekt passt, "
                        + "lass das System die Auswahl treffen.";
        System.out.println("[ArthurSelectorDelegate] prompt: " + userPrompt);
        FootProcess.InputResult chat = foot.chat(userPrompt);
        assertThat(chat.ok())
                .as("/debug/chat should succeed; error: %s", chat.error())
                .isTrue();

        boolean workerSpawned = pollUntil(WORKER_SPAWN_TIMEOUT, () -> {
            long count = mongo.getCollection("think_processes")
                    .countDocuments(Filters.and(
                            Filters.eq("tenantId", TENANT),
                            Filters.eq("parentProcessId", arthurId)));
            return count > workersBefore;
        });
        assertThat(workerSpawned)
                .as("Arthur should have spawned at least one worker via "
                        + "DELEGATE — neither preset path nor selector "
                        + "path produced a child process within %s",
                        WORKER_SPAWN_TIMEOUT)
                .isTrue();

        // Check brain.log for the selector-path marker. If found,
        // we've empirically demonstrated the new code path. If not,
        // Arthur picked an explicit preset — also valid, but the
        // migration's value-add wasn't exercised here.
        Path brainLog = Path.of("target", "ai-test", "brain.log")
                .toAbsolutePath().normalize();
        boolean selectorPathTaken = false;
        if (Files.exists(brainLog)) {
            String log = Files.readString(brainLog);
            selectorPathTaken = log.contains("DELEGATE via selector");
        }
        System.out.println("[ArthurSelectorDelegate] selector path taken: "
                + selectorPathTaken);

        // ─── Worker output: the spawned worker (selector OR preset path)
        //     must produce a substantive birthday greeting. The user
        //     asked for ~80-100 words, casual tone, software-architect
        //     insider joke. We assert non-trivial content and topic
        //     mention; exact tone is LLM-art and not pinnable.
        Document worker = mongo.getCollection("think_processes")
                .find(Filters.eq("parentProcessId", arthurId))
                .sort(Sorts.ascending("_id"))
                .first();
        assertThat(worker)
                .as("Worker process should be reachable for content check")
                .isNotNull();
        String workerId = worker.getObjectId("_id").toHexString();
        Document workerReply = waitForSubstantiveAssistant(
                workerId, Duration.ofMinutes(3));
        assertThat(workerReply)
                .as("Worker '%s' (recipe=%s) should produce a substantive "
                        + "ASSISTANT reply within 3 min for the birthday-"
                        + "greeting task", worker.getString("name"),
                        worker.getString("recipeName"))
                .isNotNull();
        String workerContent = workerReply.getString("content");
        assertThat(workerContent == null ? 0 : workerContent.length())
                .as("Worker reply must be ≥ 200 chars (asked for ~80-100 "
                        + "words). Got: %s",
                        workerContent == null ? "(null)" : workerContent)
                .isGreaterThanOrEqualTo(200);
        String workerTopicMiss = LlmReplyAssertions.missingTopicShortcoming(
                workerContent, GREETING_TOPIC_MARKERS);
        assertThat(workerTopicMiss)
                .as("Worker reply must mention the greeting topic — sarah / "
                        + "geburtstag / birthday / architect / software / "
                        + "code-related. Reply was:\n%s", workerContent)
                .isNull();

        printSnapshot(arthurId);
        exportResult(arthurId, workerId, worker.getString("recipeName"),
                workerContent, selectorPathTaken);
    }

    /** Topic markers for the birthday-greeting task. */
    private static final List<String> GREETING_TOPIC_MARKERS = List.of(
            "sarah",
            "geburtstag", "birthday", "happy birthday",
            "architect", "architekt",
            "software", "code", "programm",
            "glückwunsch", "alles gute");

    /**
     * Polls Mongo for the first ASSISTANT message under {@code processId}
     * that is non-empty, non-refusal and ≥ 30 words.
     */
    private @Nullable Document waitForSubstantiveAssistant(
            String processId, Duration timeout) throws Exception {
        long deadline = System.nanoTime() + timeout.toNanos();
        while (System.nanoTime() < deadline) {
            for (Document msg : mongo.getCollection("chat_messages")
                    .find(Filters.and(
                            Filters.eq("thinkProcessId", processId),
                            Filters.eq("role", "ASSISTANT")))) {
                if (LlmReplyAssertions.substantiveShortcoming(
                        msg.getString("content"), 30) == null) {
                    return msg;
                }
            }
            Thread.sleep(2_000);
        }
        return null;
    }

    /**
     * Writes worker reply + a delegate-path summary to
     * {@code qa/results/ArthurSelectorDelegateLlmTest/<ts>/}.
     */
    private void exportResult(
            String arthurId, String workerId, @Nullable String recipe,
            @Nullable String workerContent, boolean selectorPathTaken) {
        try {
            Path qa = Path.of("").toAbsolutePath();
            Path results = (qa.getFileName().toString().equals("ai-test")
                    ? qa.getParent() : qa.resolve("qa"))
                    .resolve("results")
                    .resolve("ArthurSelectorDelegateLlmTest")
                    .resolve(LocalDateTime.now().format(
                            DateTimeFormatter.ofPattern("yyyy-MM-dd_HH-mm-ss")));
            Files.createDirectories(results);

            Files.writeString(results.resolve("worker-reply.md"),
                    "# Worker birthday-greeting reply (recipe: " + recipe + ")\n\n"
                            + (workerContent == null ? "" : workerContent),
                    StandardCharsets.UTF_8);

            StringBuilder s = new StringBuilder();
            s.append("Test:               ArthurSelectorDelegateLlmTest\n");
            s.append("Tenant:             ").append(TENANT).append('\n');
            s.append("Arthur:             ").append(arthurId).append('\n');
            s.append("Worker:             ").append(workerId).append('\n');
            s.append("Recipe:             ").append(recipe).append('\n');
            s.append("Selector path taken: ").append(selectorPathTaken)
                    .append(" (informational — preset path is also valid)\n");
            s.append("Worker word count:  ")
                    .append(LlmReplyAssertions.wordCount(workerContent)).append('\n');
            s.append("\n── Arthur subprocess tree ──\n");
            List<Document> children = new ArrayList<>();
            mongo.getCollection("think_processes")
                    .find(Filters.eq("parentProcessId", arthurId))
                    .sort(Sorts.ascending("_id"))
                    .into(children);
            for (Document p : children) {
                s.append(String.format(
                        "  %-12s %-30s status=%s recipe=%s%n",
                        p.getString("thinkEngine"),
                        p.getString("name"),
                        p.getString("status"),
                        p.getString("recipeName")));
            }
            Files.writeString(results.resolve("_summary.txt"),
                    s.toString(), StandardCharsets.UTF_8);

            System.out.println("[ArthurSelectorDelegate] result exported to "
                    + results.toAbsolutePath());
        } catch (IOException e) {
            System.err.println("[ArthurSelectorDelegate] result export failed: " + e);
        }
    }

    private void printSnapshot(String arthurId) {
        System.out.println("\n────── Arthur subprocess tree ──────");
        for (Document p : mongo.getCollection("think_processes")
                .find(Filters.eq("parentProcessId", arthurId))
                .sort(Sorts.ascending("_id"))) {
            System.out.printf("  %s  engine=%-10s  recipe=%-20s  status=%s%n",
                    p.getObjectId("_id").toHexString().substring(18),
                    p.getString("thinkEngine"),
                    String.valueOf(p.getString("recipeName")),
                    p.getString("status"));
        }
    }

    private Document findOne(String coll, org.bson.conversions.Bson filter) {
        return mongo.getCollection(coll).find(filter).first();
    }

    private static boolean pollUntil(Duration timeout, BoolCheck check) throws Exception {
        long deadline = System.nanoTime() + timeout.toNanos();
        while (System.nanoTime() < deadline) {
            if (check.test()) return true;
            Thread.sleep(1_000);
        }
        return false;
    }

    @FunctionalInterface
    private interface BoolCheck { boolean test() throws Exception; }

    private static void copyTree(Path src, Path dst) throws IOException {
        if (Files.exists(dst)) {
            try (Stream<Path> walk = Files.walk(dst)) {
                walk.sorted(Comparator.reverseOrder())
                        .forEach(p -> {
                            try { Files.delete(p); }
                            catch (IOException e) { throw new RuntimeException(e); }
                        });
            }
        }
        Files.createDirectories(dst);
        try (Stream<Path> walk = Files.walk(src)) {
            walk.forEach(p -> {
                try {
                    Path rel = src.relativize(p);
                    Path target = dst.resolve(rel);
                    if (Files.isDirectory(p)) {
                        Files.createDirectories(target);
                    } else {
                        Files.createDirectories(target.getParent());
                        Files.copy(p, target, StandardCopyOption.REPLACE_EXISTING);
                    }
                } catch (IOException e) {
                    throw new RuntimeException(e);
                }
            });
        }
    }
}
