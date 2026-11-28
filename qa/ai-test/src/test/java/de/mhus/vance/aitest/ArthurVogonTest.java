package de.mhus.vance.aitest;

import static org.assertj.core.api.Assertions.assertThat;

import com.mongodb.client.model.Filters;
import com.mongodb.client.model.Sorts;
import de.mhus.vance.brain.VanceBrainApplication;
import de.mhus.vance.shared.inbox.MaximegalonDocument;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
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
 * Arthur + Vogon end-to-end test. The user asks Arthur for a
 * structured multi-phase deliverable. Arthur picks the
 * {@code waterfall-feature} recipe and spawns a Vogon-process that
 * runs the {@code waterfall} strategy. Vogon then sequentially
 * spawns one Ford-worker per phase (planning/implementation/review)
 * and pauses at approval-checkpoints by creating inbox items.
 *
 * <p>Asserted shape:
 * <ul>
 *   <li>Arthur is the chat-process (instant-hole = NORMAL project).</li>
 *   <li>A Vogon-process exists with {@code parentProcessId = arthur.id},
 *       {@code thinkEngine = vogon}, and {@code engineParams.strategyState}
 *       carrying the strategy snapshot.</li>
 *   <li>At least one phase-worker (Ford) was spawned by Vogon
 *       ({@code parentProcessId = vogon.id}).</li>
 *   <li>An {@code APPROVAL} inbox item is created for the user as a
 *       checkpoint (might race with phase progression; we accept
 *       "either approval-item exists or vogon already moved past
 *       planning").</li>
 * </ul>
 */
@SpringBootTest(classes = VanceBrainApplication.class, webEnvironment = SpringBootTest.WebEnvironment.DEFINED_PORT)
@ActiveProfiles("aitest")
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@Tag("llm")
class ArthurVogonTest {

    private static final FootProcess foot = new FootProcess();

    private static final String TENANT = "acme";
    private static final String SEED_PROJECT = "instant-hole";

    /**
     * Markers that prove the multi-phase output is about the asked
     * feature ("Logging-Dashboard") and not unrelated noise. Either
     * the dish (logging/dashboard) or the workflow vocabulary
     * (planung/implementierung/review/feature) is acceptable since
     * the LLM might rephrase.
     */
    private static final List<String> VOGON_TOPIC_MARKERS = List.of(
            "logging",
            "dashboard",
            "feature",
            "planung",
            "planning",
            "plan",
            "implementierung",
            "implementation",
            "implement",
            "review",
            "approval",
            "freigabe",
            "phase");

    @Autowired
    private MongoTemplate mongo;

    @Autowired
    private de.mhus.vance.shared.document.DocumentService documentService;

    @DynamicPropertySource
    static void mongoProperties(DynamicPropertyRegistry registry) {
        MongoFixture.start();
        registry.add("spring.mongodb.uri", MongoFixture::uri);
        registry.add("spring.mongodb.database", () -> MongoFixture.DATABASE);
    }

    @BeforeAll
    void startFoot() throws Exception {
        // Workflows have NO bundled/resource tier (specification/
        // public/workflows.md §6: bundled examples ship via kits,
        // a kit copies its workflow docs into the project's document
        // layer). The bundled waterfall-feature recipe references the
        // 'waterfall' plan by name, so this test plays the kit's role
        // and seeds the plan document from the shipped example into
        // the project — without it Vogon fails spawn with "no such
        // plan here".
        seedWaterfallWorkflow();
        foot.start("foot-application-aitest.yaml");
        boolean up = foot.waitForHealth(Duration.ofSeconds(60));
        assertThat(up).isTrue();
    }

    private void seedWaterfallWorkflow() throws IOException {
        try (InputStream in =
                getClass().getClassLoader().getResourceAsStream("vance-defaults/_vance/workflows/waterfall.yaml")) {
            assertThat(in)
                    .as("bundled waterfall workflow example must be on the classpath")
                    .isNotNull();
            String body = new String(in.readAllBytes(), StandardCharsets.UTF_8);
            documentService.upsertText(
                    TENANT,
                    SEED_PROJECT,
                    "_vance/workflows/waterfall.yaml",
                    "Waterfall",
                    null,
                    body,
                    "test",
                    de.mhus.vance.shared.permission.WriteActor.SYSTEM);
        }
    }

    @AfterAll
    void stopFoot() {
        foot.stop();
    }

    @Test
    void arthurDelegatesToVogonStrategy() throws Exception {
        FootProcess.CommandResult connect = foot.command("/connect");
        assertThat(connect.matched()).isTrue();
        boolean opened = pollUntil(
                Duration.ofSeconds(30), () -> Boolean.TRUE.equals(foot.state().get("connectionOpen")));
        assertThat(opened).isTrue();

        FootProcess.CommandResult create = foot.command("/session-create " + SEED_PROJECT);
        assertThat(create.matched()).isTrue();

        boolean arthurAppeared = pollUntil(Duration.ofSeconds(15), () -> {
            Document p = findOne(
                    "think_processes",
                    Filters.and(Filters.eq("tenantId", TENANT), Filters.eq("thinkEngine", "arthur")));
            return p != null;
        });
        assertThat(arthurAppeared).isTrue();

        Document arthur = mongo.getCollection("think_processes")
                .find(Filters.and(Filters.eq("tenantId", TENANT), Filters.eq("thinkEngine", "arthur")))
                .sort(Sorts.descending("_id"))
                .first();
        assertThat(arthur).isNotNull();
        String arthurId = arthur.getObjectId("_id").toHexString();

        // Ask for a multi-phase task. The phrasing nudges toward the
        // waterfall-feature recipe — strict phases + approval gates.
        FootProcess.InputResult chat = foot.chat("Ich möchte ein neues Feature 'Logging-Dashboard' nach einem "
                + "strikten Plan umsetzen — erst Planung, dann Implementierung, "
                + "dann Review, mit meiner Freigabe zwischen den Phasen. "
                + "Bitte spawne dafür das `waterfall-feature` Recipe.");
        assertThat(chat.ok())
                .as("/debug/chat should succeed; error: %s", chat.error())
                .isTrue();

        // Vogon-process should appear as Arthur's child.
        boolean vogonSpawned = pollUntil(Duration.ofSeconds(120), () -> {
            long count = mongo.getCollection("think_processes")
                    .countDocuments(
                            Filters.and(Filters.eq("parentProcessId", arthurId), Filters.eq("thinkEngine", "vogon")));
            return count >= 1;
        });
        assertThat(vogonSpawned)
                .as("Arthur should spawn a Vogon-process within 120s. "
                        + "Check brain.log for 'tool_use process_spawn' with engine=vogon.")
                .isTrue();

        Document vogon = mongo.getCollection("think_processes")
                .find(Filters.and(Filters.eq("parentProcessId", arthurId), Filters.eq("thinkEngine", "vogon")))
                .sort(Sorts.descending("_id"))
                .first();
        assertThat(vogon).isNotNull();
        String vogonId = vogon.getObjectId("_id").toHexString();

        // The plan reference must be persisted on the Vogon process.
        // Param name is 'workflow' (VogonEngine.PARAM_WORKFLOW) — the
        // old 'strategy' key died with the Magrathea rename.
        Object engineParamsRaw = vogon.get("engineParams");
        assertThat(engineParamsRaw).as("Vogon engineParams must be present").isInstanceOf(Map.class);
        @SuppressWarnings("unchecked")
        Map<String, Object> engineParams = (Map<String, Object>) engineParamsRaw;
        assertThat(engineParams)
                .as("engineParams should carry 'workflow' identifying the plan")
                .containsKey("workflow");

        // Vogon spawns a phase-worker (Ford) sometime after start.
        // Don't pin which phase — could be planning, or already moved on if
        // the LLM is fast and approval auto-resolved. Run-spawned workers
        // are parented to NOTHING (AgentTaskExecutor passes null), so the
        // authoritative link is the run's task document: poll for
        // workflowRunId on the process, then for a magrathea_tasks row
        // carrying subProcessId.
        boolean runIdRecorded = pollUntil(Duration.ofSeconds(60), () -> {
            Document fresh = findOne("think_processes", Filters.eq("_id", vogon.getObjectId("_id")));
            return fresh != null && fresh.get("engineParams", Document.class).containsKey("workflowRunId");
        });
        assertThat(runIdRecorded)
                .as("Vogon should record engineParams.workflowRunId within 60s")
                .isTrue();
        Document freshVogon = findOne("think_processes", Filters.eq("_id", vogon.getObjectId("_id")));
        String workflowRunId = freshVogon.get("engineParams", Document.class).getString("workflowRunId");
        boolean phaseWorkerSpawned = pollUntil(
                Duration.ofSeconds(120),
                () -> mongo.getCollection("magrathea_tasks")
                                .countDocuments(Filters.and(
                                        Filters.eq("workflowRunId", workflowRunId), Filters.exists("subProcessId")))
                        > 0);
        assertThat(phaseWorkerSpawned)
                .as("Vogon should spawn at least one phase-worker within 120s. "
                        + "If false: check the magrathea_journal for the run.")
                .isTrue();

        // Cross-check: at least one of {approval-inbox-item exists,
        // strategyState.flags shows progress past planning}.
        // Inbox items have originProcessId pointing to the Vogon process.
        boolean checkpointSurfaced = pollUntil(Duration.ofSeconds(60), () -> {
            // Approval inbox-item from Vogon.
            Document inboxApproval = findOne(
                    MaximegalonDocument.COLLECTION,
                    Filters.and(
                            Filters.eq("tenantId", TENANT),
                            Filters.eq("originProcessId", vogonId),
                            Filters.eq("type", "APPROVAL")));
            if (inboxApproval != null) return true;

            // Or the run already advanced past its start record —
            // the journal is the progress truth now (the in-process
            // strategyState snapshot no longer exists).
            return mongo.getCollection("magrathea_journal").countDocuments(Filters.eq("workflowRunId", workflowRunId))
                    > 1;
        });
        assertThat(checkpointSurfaced)
                .as("Either an APPROVAL inbox item should exist for the user, "
                        + "or the run should have journalled progress. Check the "
                        + "magrathea_journal for the run.")
                .isTrue();

        // ─── Phase-worker output: the planning Ford-worker (or whichever
        //     phase ran first) must have produced substantive content.
        //     A spawned-but-empty worker is the very "grün aber leer"
        //     pattern we're hardening against. Run-spawned workers are
        //     parented to nothing — resolve the id from the run's task
        //     document (subProcessId).
        Document taskRow = mongo.getCollection("magrathea_tasks")
                .find(Filters.and(Filters.eq("workflowRunId", workflowRunId), Filters.exists("subProcessId")))
                .sort(Sorts.ascending("_id"))
                .first();
        assertThat(taskRow)
                .as("Vogon should have a phase-worker task to inspect")
                .isNotNull();
        String phaseWorkerId = taskRow.getString("subProcessId");
        Document phaseWorker = mongo.getCollection("think_processes")
                .find(Filters.eq("_id", new org.bson.types.ObjectId(phaseWorkerId)))
                .first();
        assertThat(phaseWorker)
                .as("phase-worker %s from magrathea_tasks must exist as a think-process", phaseWorkerId)
                .isNotNull();

        Document phaseReply = waitForSubstantiveAssistant(phaseWorkerId, Duration.ofSeconds(120));
        assertThat(phaseReply)
                .as(
                        "Phase-worker '%s' should produce a substantive ASSISTANT " + "message within 120s — recipe=%s",
                        phaseWorker.getString("name"), phaseWorker.getString("recipeName"))
                .isNotNull();
        String phaseContent = phaseReply.getString("content");
        assertThat(phaseContent == null ? 0 : phaseContent.length())
                .as("Phase-worker reply must be ≥ 100 chars; got: %s", phaseContent == null ? "(null)" : phaseContent)
                .isGreaterThanOrEqualTo(100);
        String topicMiss = LlmReplyAssertions.missingTopicShortcoming(phaseContent, VOGON_TOPIC_MARKERS);
        assertThat(topicMiss)
                .as("Phase-worker reply must mention the feature topic. Reply was:\n%s", phaseContent)
                .isNull();

        // ─── Run-progress quality: prove Vogon is actually running the
        //     plan, not just sitting on a stub. The old in-process
        //     strategyState/currentPhasePath snapshot no longer exists —
        //     the run's progress lives in the journal now, so require
        //     more than the bare start record.
        boolean runAdvanced = pollUntil(
                Duration.ofSeconds(60),
                () -> mongo.getCollection("magrathea_journal")
                                .countDocuments(Filters.eq("workflowRunId", workflowRunId))
                        > 1);
        assertThat(runAdvanced)
                .as("the run should have journalled more than its start within 60s")
                .isTrue();

        // ─── If an APPROVAL inbox-item was created, validate its
        //     title (Vogon stores the user-facing prompt there; body
        //     is intentionally null — payload holds options/default).
        Document approval = findOne(
                MaximegalonDocument.COLLECTION,
                Filters.and(
                        Filters.eq("tenantId", TENANT),
                        Filters.eq("originProcessId", vogonId),
                        Filters.eq("type", "APPROVAL")));
        if (approval != null) {
            String title = approval.getString("title");
            assertThat(title == null ? 0 : title.length())
                    .as("APPROVAL inbox-item title must be ≥ 10 chars " + "(Vogon stores the user-facing prompt here)")
                    .isGreaterThanOrEqualTo(10);
            // Title must reference the feature topic OR the phase name —
            // the fallback title is "Checkpoint: <phase>", which still
            // contains the phase name even if the LLM produced a blank
            // message.
            String approvalTopicMiss = LlmReplyAssertions.missingTopicShortcoming(title, VOGON_TOPIC_MARKERS);
            assertThat(approvalTopicMiss)
                    .as(
                            "APPROVAL title must mention the feature topic or a " + "phase name. Title='%s' payload=%s",
                            title, approval.get("payload"))
                    .isNull();
        }

        // ─── Persist the artifacts for human inspection.
        exportResult(
                arthurId,
                vogonId,
                phaseWorkerId,
                phaseWorker.getString("recipeName"),
                phaseContent,
                engineParams,
                approval);
    }

    /**
     * Polls Mongo for the first ASSISTANT message under {@code processId}
     * that is non-empty, non-refusal and ≥ 30 words. Returns {@code null}
     * on timeout.
     */
    private @Nullable Document waitForSubstantiveAssistant(String processId, Duration timeout) throws Exception {
        long deadline = System.nanoTime() + timeout.toNanos();
        while (System.nanoTime() < deadline) {
            for (Document msg : mongo.getCollection("chat_messages")
                    .find(Filters.and(Filters.eq("thinkProcessId", processId), Filters.eq("role", "ASSISTANT")))) {
                if (LlmReplyAssertions.substantiveShortcoming(msg.getString("content"), 30) == null) {
                    return msg;
                }
            }
            Thread.sleep(2_000);
        }
        return null;
    }

    /**
     * Writes the phase-worker output, the Vogon engineParams (plan
     * and run reference), and the approval inbox-item (if any) to
     * {@code qa/results/ArthurVogonTest/<ts>/}.
     */
    private void exportResult(
            String arthurId,
            String vogonId,
            String phaseWorkerId,
            @Nullable String phaseRecipe,
            @Nullable String phaseContent,
            Map<String, Object> engineParams,
            @Nullable Document approval) {
        try {
            Path qa = Path.of("").toAbsolutePath();
            Path results = (qa.getFileName().toString().equals("ai-test") ? qa.getParent() : qa.resolve("qa"))
                    .resolve("results")
                    .resolve("ArthurVogonTest")
                    .resolve(LocalDateTime.now().format(DateTimeFormatter.ofPattern("yyyy-MM-dd_HH-mm-ss")));
            Files.createDirectories(results);

            Files.writeString(
                    results.resolve("phase-worker-reply.md"),
                    "# Vogon phase-worker reply (recipe: " + phaseRecipe + ")\n\n"
                            + (phaseContent == null ? "" : phaseContent),
                    StandardCharsets.UTF_8);
            Files.writeString(
                    results.resolve("engine-params.json"), new Document(engineParams).toJson(), StandardCharsets.UTF_8);
            if (approval != null) {
                Files.writeString(
                        results.resolve("approval.md"),
                        "# Approval inbox-item from Vogon\n\n"
                                + "Title: " + approval.getString("title") + "\n\n"
                                + "Body:\n\n"
                                + (approval.getString("body") == null ? "(empty)" : approval.getString("body")),
                        StandardCharsets.UTF_8);
            }

            StringBuilder summary = new StringBuilder();
            summary.append("Test:    ArthurVogonTest\n");
            summary.append("Tenant:  ").append(TENANT).append('\n');
            summary.append("Project: ").append(SEED_PROJECT).append('\n');
            summary.append("Arthur:  ").append(arthurId).append('\n');
            summary.append("Vogon:   ").append(vogonId).append('\n');
            summary.append("Phase-worker: ").append(phaseWorkerId).append('\n');
            summary.append("\n── Vogon engineParams ──\n  ");
            summary.append(engineParams).append('\n');
            summary.append("\n── All processes (this tenant) ──\n");
            List<Document> procs = new ArrayList<>();
            mongo.getCollection("think_processes")
                    .find(Filters.eq("tenantId", TENANT))
                    .into(procs);
            for (Document p : procs) {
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
            System.out.println("[ArthurVogonTest] result exported to " + results.toAbsolutePath());
        } catch (IOException e) {
            System.err.println("[ArthurVogonTest] result export failed: " + e);
        }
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
