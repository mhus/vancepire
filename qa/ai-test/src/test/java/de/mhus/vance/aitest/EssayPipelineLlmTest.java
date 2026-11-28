package de.mhus.vance.aitest;

import static org.assertj.core.api.Assertions.assertThat;

import com.mongodb.client.model.Filters;
import com.mongodb.client.model.Sorts;
import de.mhus.vance.api.kit.KitImportMode;
import de.mhus.vance.api.kit.KitImportRequestDto;
import de.mhus.vance.api.kit.KitInheritDto;
import de.mhus.vance.brain.VanceBrainApplication;
import de.mhus.vance.brain.kit.KitService;
import de.mhus.vance.shared.inbox.MaximegalonDocument;
import de.mhus.vance.shared.settings.SettingWriteOrigin;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;
import org.bson.Document;
import org.bson.conversions.Bson;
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
 * End-to-end Essay-Pipeline-Test gegen den echten LLM-Provider. Ziel
 * ist ein <b>empirischer Befund</b>: läuft die Pipeline mit Gemini /
 * Anthropic durch, und wo ist sie brüchig?
 *
 * <p>Setup: Brain (in-process) + Foot (subprocess) + Mongo-Testcontainer.
 * Default-AI-Provider kommt aus {@code confidential/init-settings.yaml}
 * (gleicher Pfad den {@code ArthurVogonTest} schon nutzt). KEIN Mock.
 *
 * <p>Ablauf:
 * <ol>
 *   <li>essay-Kit aus {@code qa/kits/essay/} ins
 *       Test-Project installieren.</li>
 *   <li>Foot connecten + Session anlegen.</li>
 *   <li>Arthur per Chat den Essay-Auftrag geben (depressiver Roboter,
 *       Adams-Stil, 3 Kapitel).</li>
 *   <li>Großzügig polling, bis irgendeine Termination eintritt
 *       (Process-DONE / Inbox-Notification / Timeout).</li>
 *   <li>Snapshot der entstandenen Artefakte und Process-Hierarchie
 *       zur Inspektion in {@code System.out} kippen.</li>
 * </ol>
 *
 * <p>Der Test verzichtet bewusst auf strenge Pass/Fail-Asserts auf das
 * Endergebnis — Real-LLM-Runs sind non-deterministisch, und die echte
 * Erkenntnis ist <i>was passiert</i>, nicht ob es exakt einem Schema
 * entspricht. Loose Asserts: irgendein Marvin-Process ist gespawnt,
 * irgendeine Aktivität auf der Vogon/Ford-Ebene fand statt.
 *
 * <p>Laufzeit: typisch 3–10 Minuten je nach Provider-Latenz und
 * Pipeline-Tiefe. Kosten: Cents pro Run.
 */
@SpringBootTest(classes = VanceBrainApplication.class, webEnvironment = SpringBootTest.WebEnvironment.DEFINED_PORT)
@ActiveProfiles("aitest")
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@Tag("llm")
class EssayPipelineLlmTest {

    private static final String TENANT = "acme";
    private static final String PROJECT = "instant-hole";
    private static final String USERNAME = "wile.coyote";

    /** Pfad zum essay-Kit im Workbench. Test kopiert den nach
     *  target/ai-test/essay-kit-source und installiert von dort. */
    private static final Path KIT_FIXTURE = Path.of("..", "kits", "essay")
            .toAbsolutePath()
            .normalize();

    /** Wallclock-Cap für die ganze Pipeline. Gemini-Calls sind je
     *  ~3-10s, mit Marvin → Vogon → Ford-Hierarchie kommen schnell
     *  20+ Calls zusammen. */
    private static final Duration PIPELINE_TIMEOUT = Duration.ofMinutes(15);

    /**
     * Topic markers for the asked story (depressive robot losing screws,
     * Adams style, 3 chapters). The pipeline's final output (or any
     * intermediate worker reply) must mention at least one — proves
     * the LLMs actually engaged with the asked subject.
     */
    private static final List<String> ESSAY_TOPIC_MARKERS = List.of(
            "roboter",
            "robot",
            "schrauben",
            "schraube",
            "screws",
            "screw",
            "depressiv",
            "depressed",
            "depression",
            "douglas",
            "adams",
            "kapitel",
            "chapter");

    private final FootProcess foot = new FootProcess();

    @Autowired
    private MongoTemplate mongo;

    @Autowired
    private KitService kitService;

    @DynamicPropertySource
    static void mongoProperties(DynamicPropertyRegistry registry) {
        AbstractAiTest.wipeAiTestArtifacts();
        MongoFixture.start();
        registry.add("spring.mongodb.uri", MongoFixture::uri);
        registry.add("spring.mongodb.database", () -> MongoFixture.DATABASE);
    }

    @BeforeAll
    void setUp() throws Exception {
        // Stage and install the essay-kit.
        assertThat(Files.isDirectory(KIT_FIXTURE))
                .as("essay-kit fixture must exist at %s", KIT_FIXTURE)
                .isTrue();
        Path scratch = Path.of("target", "ai-test", "essay-kit-source")
                .toAbsolutePath()
                .normalize();
        copyTree(KIT_FIXTURE, scratch);

        KitImportRequestDto req = new KitImportRequestDto();
        req.setProjectId(PROJECT);
        req.setMode(KitImportMode.INSTALL);
        KitInheritDto src = new KitInheritDto();
        src.setUrl(scratch.toUri().toString());
        req.setSource(src);
        kitService.install(TENANT, req, USERNAME, SettingWriteOrigin.USER);

        // Foot subprocess.
        foot.start("foot-application-aitest.yaml");
        boolean up = foot.waitForHealth(Duration.ofSeconds(60));
        assertThat(up)
                .as(
                        "foot should expose /debug/health within 60s — see %s",
                        foot.workdir().resolve("foot.log"))
                .isTrue();
    }

    @AfterAll
    void stopFoot() {
        foot.stop();
    }

    @Test
    void runEssayPipelineWithRealLlm() throws Exception {
        // 1. Connect + session.
        FootProcess.CommandResult connect = foot.command("/connect");
        assertThat(connect.matched()).isTrue();
        boolean opened = pollUntil(
                Duration.ofSeconds(30), () -> Boolean.TRUE.equals(foot.state().get("connectionOpen")));
        assertThat(opened).as("WebSocket open").isTrue();

        FootProcess.CommandResult create = foot.command("/session-create " + PROJECT);
        assertThat(create.matched()).as("/session-create").isTrue();

        // 2. Arthur should appear as the chat-process.
        boolean arthurUp = pollUntil(
                Duration.ofSeconds(20),
                () -> findOne(
                                "think_processes",
                                Filters.and(Filters.eq("tenantId", TENANT), Filters.eq("thinkEngine", "arthur")))
                        != null);
        assertThat(arthurUp).as("Arthur process spawned").isTrue();
        Document arthur = mongo.getCollection("think_processes")
                .find(Filters.and(Filters.eq("tenantId", TENANT), Filters.eq("thinkEngine", "arthur")))
                .sort(Sorts.descending("_id"))
                .first();
        String arthurId = arthur.getObjectId("_id").toHexString();

        // 3. Issue the user request — same wording a human would type.
        String userPrompt = "Schreib mir eine kurze Geschichte über einen depressiven Roboter, "
                + "der seine Schrauben verloren hat. Stil: Douglas Adams. "
                + "Genau 3 Kapitel. Bitte spawne dafür das `essay-pipeline` "
                + "Recipe — das Kit ist im Project installiert.";
        System.out.println("[EssayPipelineLlmTest] user prompt: " + userPrompt);
        FootProcess.InputResult chat = foot.chat(userPrompt);
        assertThat(chat.ok())
                .as("/debug/chat should succeed; error: %s", chat.error())
                .isTrue();

        // 4. Poll for any Marvin spawn under Arthur — primary signal that
        //    Arthur picked up `essay-pipeline`. Generous timeout: discovery
        //    + first turn can take 30-60s on Gemini.
        boolean marvinSpawned = pollUntil(Duration.ofMinutes(3), () -> {
            long count = mongo.getCollection("think_processes")
                    .countDocuments(
                            Filters.and(Filters.eq("parentProcessId", arthurId), Filters.eq("thinkEngine", "marvin")));
            return count >= 1;
        });
        if (!marvinSpawned) {
            // Maybe Arthur picked something else — log what spawned and
            // bail out without failing the assertion (we're empirical).
            System.out.println("[EssayPipelineLlmTest] WARN: no Marvin spawn within 3min");
        } else {
            System.out.println("[EssayPipelineLlmTest] Marvin spawned, watching pipeline…");
        }

        // 5. Wait for either a final-essay.md document to appear, an
        //    inbox-notification from the aggregator, or the wallclock to
        //    expire. Whatever happens first ends the run.
        // Without a Marvin there is nothing to wait for: no final-essay.md, NOTICE or
        // terminal Marvin can follow, and the full wait would only burn the cap.
        long deadline = System.nanoTime() + (marvinSpawned ? PIPELINE_TIMEOUT.toNanos() : 0L);
        String terminationReason = null;
        while (System.nanoTime() < deadline) {
            // Aggregator's final document.
            Document finalEssay = findOne(
                    "documents",
                    Filters.and(
                            Filters.eq("tenantId", TENANT),
                            Filters.eq("projectId", PROJECT),
                            Filters.eq("path", "essay/final-essay.md")));
            if (finalEssay != null) {
                terminationReason = "final-essay.md created";
                break;
            }
            // Inbox notification from the aggregator.
            Document notice = findOne(
                    MaximegalonDocument.COLLECTION,
                    Filters.and(Filters.eq("tenantId", TENANT), Filters.eq("type", "NOTICE")));
            if (notice != null) {
                terminationReason = "inbox NOTICE posted";
                break;
            }
            // Marvin on a closed status (DONE/STALE/STOPPED). IDLE
            // means "waiting for child events" — must NOT count as
            // terminated, otherwise we cut async pipelines short.
            long terminalMarvin = mongo.getCollection("think_processes")
                    .countDocuments(Filters.and(
                            Filters.eq("parentProcessId", arthurId),
                            Filters.eq("thinkEngine", "marvin"),
                            Filters.in("status", "CLOSED", "STALE", "STOPPED", "DONE", "FAILED")));
            if (marvinSpawned && terminalMarvin >= 1) {
                terminationReason = "Marvin process reached terminal status";
                break;
            }
            Thread.sleep(2_000);
        }
        if (terminationReason == null) {
            terminationReason =
                    marvinSpawned ? "TIMEOUT after " + PIPELINE_TIMEOUT : "no Marvin spawned — nothing to wait for";
        }
        System.out.println("[EssayPipelineLlmTest] termination: " + terminationReason);

        // 6. Snapshot — empirical inspection. Always print, regardless
        //    of test outcome.
        printSnapshot(arthurId);

        // 7. Loose asserts: the pipeline at least started up.
        assertThat(marvinSpawned)
                .as("Arthur should have picked the essay-pipeline recipe — "
                        + "if false: check brain.log for tool_use process_spawn "
                        + "and recipe-discovery decisions")
                .isTrue();
        // Marvin v2 runs its nodes itself (kind=WORKER inside the task tree) —
        // it spawns no vogon/ford processes for them. Proof that the pipeline
        // machinery turned over is a task tree: at least the root node. Whether
        // the root splits into children is the model's call (a stronger model
        // appends chapters, a weaker one writes the story in the root), so the
        // size is not pinned; the output checks below judge the result.
        Document marvin = mongo.getCollection("think_processes")
                .find(Filters.and(Filters.eq("parentProcessId", arthurId), Filters.eq("thinkEngine", "marvin")))
                .sort(Sorts.ascending("_id"))
                .first();
        assertThat(marvin).as("the Marvin process spawned by Arthur").isNotNull();
        long marvinNodeCount = mongo.getCollection("marvin_nodes")
                .countDocuments(
                        Filters.eq("processId", marvin.getObjectId("_id").toHexString()));
        assertThat(marvinNodeCount)
                .as("Marvin must have created its task tree (at least the root node)")
                .isGreaterThan(0L);

        // 7a. The "did anything real come out" guard. The pipeline can
        //     finish through several paths (final-essay.md / inbox NOTICE
        //     / Marvin terminal), but in every path SOMETHING must carry
        //     real content. The test stays "loose" — we don't pin which
        //     artefact, just that one of the three exists with substance:
        //       (a) an essay/* document with non-trivial inline text, or
        //       (b) a Marvin task-tree node DONE with a substantive
        //           artifact, or
        //       (c) a worker chat-message ≥ 200 chars from the spawn tree.
        //     None-of-the-above is the very "grün aber leer" mode.
        OutputProof proof = findAnySubstantiveOutput(arthurId);
        assertThat(proof.kind)
                .as(
                        "pipeline must produce SOMETHING substantive — no "
                                + "essay document, no DONE Marvin node with "
                                + "artifact, and no worker chat-message ≥ 200 "
                                + "chars exists. Termination=%s. Snapshot above.",
                        terminationReason)
                .isNotNull();
        // Topic-mention on whichever proof we found — guards against
        // "produced output but on the wrong subject".
        String topicMiss = LlmReplyAssertions.missingTopicShortcoming(proof.content, ESSAY_TOPIC_MARKERS);
        assertThat(topicMiss)
                .as(
                        "output proof '%s' must mention the asked subject "
                                + "(robot/screws/Adams/chapter). Content sample:\n%s",
                        proof.kind,
                        proof.content == null
                                ? "(null)"
                                : (proof.content.length() > 400
                                        ? proof.content.substring(0, 400) + "…"
                                        : proof.content))
                .isNull();
        System.out.println("[EssayPipelineLlmTest] output-proof source: "
                + proof.kind + " (" + (proof.content == null ? 0 : proof.content.length())
                + " chars)");

        StringBuilder summary = new StringBuilder();
        summary.append("Test:        EssayPipelineLlmTest\n");
        summary.append("Tenant:      ").append(TENANT).append('\n');
        summary.append("Project:     ").append(PROJECT).append('\n');
        summary.append("Termination: ").append(terminationReason).append('\n');
        summary.append("Marvin spawned: ").append(marvinSpawned).append('\n');
        summary.append("Marvin node count: ").append(marvinNodeCount).append('\n');
        summary.append('\n');
        summary.append("── Documents under essay/ ──\n");
        for (Document d : mongo.getCollection("documents")
                .find(Filters.and(
                        Filters.eq("tenantId", TENANT),
                        Filters.eq("projectId", PROJECT),
                        Filters.regex("path", "^essay/")))) {
            summary.append("  ")
                    .append(d.getString("path"))
                    .append("  size=")
                    .append(d.getLong("size"))
                    .append('\n');
        }
        summary.append('\n');
        summary.append("── Inbox items (tenant=").append(TENANT).append(") ──\n");
        for (Document item : mongo.getCollection(MaximegalonDocument.COLLECTION).find(Filters.eq("tenantId", TENANT))) {
            summary.append("  type=")
                    .append(item.getString("type"))
                    .append(" status=")
                    .append(item.getString("status"))
                    .append(" title=")
                    .append(item.getString("title"))
                    .append('\n');
        }
        EssayResultExporter.export(
                "EssayPipelineLlmTest", mongo, TENANT, PROJECT, summary.toString(), java.util.Map.of());
    }

    /** Dumps process-tree, essay-folder documents, and inbox items to
     *  stdout. Designed to read like a post-run report. */
    private void printSnapshot(String arthurId) {
        StringBuilder sb = new StringBuilder("\n");
        sb.append("════════════════════════════════════════════════════════════\n");
        sb.append("  EssayPipelineLlmTest — Run Snapshot\n");
        sb.append("════════════════════════════════════════════════════════════\n\n");

        // Process tree.
        sb.append("── Process tree (tenant=acme) ──\n");
        List<Document> processes = new ArrayList<>();
        mongo.getCollection("think_processes")
                .find(Filters.eq("tenantId", TENANT))
                .sort(Sorts.ascending("_id"))
                .into(processes);
        for (Document p : processes) {
            String parent = p.getString("parentProcessId");
            String mark = p.getObjectId("_id").toHexString().equals(arthurId) ? " ⭐" : (parent == null ? "" : "");
            sb.append(String.format(
                    "  %s  engine=%-8s  name=%-40s  status=%-10s  parent=%s%s%n",
                    p.getObjectId("_id").toHexString().substring(18),
                    p.getString("thinkEngine"),
                    truncate(p.getString("name"), 38),
                    p.getString("status"),
                    parent == null ? "—" : parent.substring(18),
                    mark));
        }
        sb.append(String.format("  %d process(es) total%n%n", processes.size()));

        // Essay-folder documents.
        sb.append("── Documents under essay/ ──\n");
        List<Document> essayDocs = new ArrayList<>();
        mongo.getCollection("documents")
                .find(Filters.and(
                        Filters.eq("tenantId", TENANT),
                        Filters.eq("projectId", PROJECT),
                        Filters.regex("path", "^essay/")))
                .sort(Sorts.ascending("path"))
                .into(essayDocs);
        if (essayDocs.isEmpty()) {
            sb.append("  (none — no essay artefacts created)\n");
        } else {
            for (Document d : essayDocs) {
                String path = d.getString("path");
                Long size = d.getLong("size");
                sb.append(String.format("  %-40s  size=%s%n", path, size == null ? "?" : size));
                String inlineText = d.getString("inlineText");
                if (inlineText != null) {
                    String preview = inlineText.length() > 200 ? inlineText.substring(0, 200) + "…" : inlineText;
                    for (String line : preview.split("\n")) {
                        sb.append("      | ").append(line).append("\n");
                    }
                }
            }
        }
        sb.append("\n");

        // Inbox items.
        sb.append("── Inbox items (tenant=acme) ──\n");
        List<Document> inbox = new ArrayList<>();
        mongo.getCollection(MaximegalonDocument.COLLECTION)
                .find(Filters.eq("tenantId", TENANT))
                .sort(Sorts.descending("_id"))
                .into(inbox);
        if (inbox.isEmpty()) {
            sb.append("  (none)\n");
        } else {
            for (Document i : inbox) {
                sb.append(String.format(
                        "  type=%-10s  status=%-8s  title=%s%n",
                        i.getString("type"), i.getString("status"), truncate(i.getString("title"), 60)));
            }
        }
        sb.append("\n");

        sb.append("════════════════════════════════════════════════════════════\n");
        System.out.println(sb.toString());
    }

    // ──────────────── helpers ────────────────

    /** Tag + content of whichever pipeline output we found first. */
    private record OutputProof(
            @Nullable String kind, @Nullable String content) {}

    /**
     * Walks the three places the essay-pipeline can drop content and
     * returns the first non-trivial one. Order: essay/* documents
     * (≥ 200 chars) → DONE marvin_node artifacts (≥ 200 chars) →
     * worker chat-messages (≥ 200 chars). Returns an empty {@code
     * OutputProof(null, null)} when nothing qualifies.
     */
    private OutputProof findAnySubstantiveOutput(String arthurId) {
        // (a) essay/* documents.
        for (Document d : mongo.getCollection("documents")
                .find(Filters.and(
                        Filters.eq("tenantId", TENANT),
                        Filters.eq("projectId", PROJECT),
                        Filters.regex("path", "^essay/")))) {
            String inline = d.getString("inlineText");
            if (inline != null && inline.length() >= 200 && LlmReplyAssertions.refusalShortcoming(inline) == null) {
                return new OutputProof("essay-doc:" + d.getString("path"), inline);
            }
        }
        // (b) Marvin node artifacts. Scan all marvin processes spawned
        //     under Arthur (might be one nesting level deeper if Vogon
        //     introduced an intermediate parent).
        for (Document p : mongo.getCollection("think_processes")
                .find(Filters.and(Filters.eq("tenantId", TENANT), Filters.eq("thinkEngine", "marvin")))) {
            String pid = p.getObjectId("_id").toHexString();
            for (Document n : mongo.getCollection("marvin_nodes")
                    .find(Filters.and(Filters.eq("processId", pid), Filters.eq("status", "DONE")))) {
                String c = artifactText(n);
                if (c != null && c.length() >= 200 && LlmReplyAssertions.refusalShortcoming(c) == null) {
                    return new OutputProof("marvin-node:" + n.getString("goal"), c);
                }
            }
        }
        // (c) Any worker ASSISTANT chat-message in the tenant — captures
        //     vogon-spawned ford workers that produced an essay chunk
        //     even when no marvin_node carried it as artifact.
        for (Document p : mongo.getCollection("think_processes")
                .find(Filters.and(Filters.eq("tenantId", TENANT), Filters.in("thinkEngine", "ford", "vogon")))) {
            String pid = p.getObjectId("_id").toHexString();
            Document last = mongo.getCollection("chat_messages")
                    .find(Filters.and(Filters.eq("thinkProcessId", pid), Filters.eq("role", "ASSISTANT")))
                    .sort(Sorts.descending("createdAt"))
                    .first();
            if (last == null) continue;
            String c = last.getString("content");
            if (c != null && c.length() >= 200 && LlmReplyAssertions.refusalShortcoming(c) == null) {
                return new OutputProof("worker-chat:" + p.getString("name"), c);
            }
        }
        return new OutputProof(null, null);
    }

    @SuppressWarnings("unchecked")
    private static @Nullable String artifactText(Document marvinNode) {
        Object raw = marvinNode.get("artifacts");
        if (!(raw instanceof Map<?, ?>)) return null;
        Map<String, Object> a = (Map<String, Object>) raw;
        Object summary = a.get("summary");
        if (summary instanceof String s && !s.isBlank()) return s;
        Object result = a.get("result");
        if (result instanceof String s && !s.isBlank()) return s;
        Object partial = a.get("partialResult");
        if (partial instanceof String s && !s.isBlank()) return s;
        return null;
    }

    private Document findOne(String collection, Bson filter) {
        return mongo.getCollection(collection).find(filter).first();
    }

    private static String truncate(String s, int max) {
        if (s == null) return "";
        return s.length() <= max ? s : s.substring(0, max - 1) + "…";
    }

    private static void copyTree(Path source, Path target) throws IOException {
        if (Files.exists(target)) {
            try (Stream<Path> walk = Files.walk(target)) {
                walk.sorted((a, b) -> b.compareTo(a)).forEach(p -> {
                    try {
                        Files.delete(p);
                    } catch (IOException ignored) {
                    }
                });
            }
        }
        Files.createDirectories(target);
        try (Stream<Path> walk = Files.walk(source)) {
            walk.forEach(src -> {
                Path rel = source.relativize(src);
                Path dst = target.resolve(rel);
                try {
                    if (Files.isDirectory(src)) Files.createDirectories(dst);
                    else Files.copy(src, dst, StandardCopyOption.REPLACE_EXISTING);
                } catch (IOException e) {
                    throw new RuntimeException("kit copy failed: " + src, e);
                }
            });
        }
    }

    private static boolean pollUntil(Duration timeout, BoolCheck check) throws Exception {
        long deadline = System.nanoTime() + timeout.toNanos();
        while (System.nanoTime() < deadline) {
            if (check.test()) return true;
            Thread.sleep(500);
        }
        return false;
    }

    @FunctionalInterface
    private interface BoolCheck {
        boolean test() throws Exception;
    }
}
