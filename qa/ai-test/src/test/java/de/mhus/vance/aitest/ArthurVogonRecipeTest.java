package de.mhus.vance.aitest;

import static org.assertj.core.api.Assertions.assertThat;

import com.mongodb.client.model.Filters;
import com.mongodb.client.model.Sorts;
import de.mhus.vance.shared.inbox.MaximegalonDocument;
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
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

/**
 * End-to-end test: Arthur picks up a phased-execution request and
 * delegates it to the Vogon-engine recipe {@code waterfall-feature}. The
 * user message asks for a multi-phase software task with explicit gates,
 * which the {@code waterfall-feature} recipe is purpose-built for.
 *
 * <p>What is verified:
 * <ul>
 *   <li>{@code /session-create} brings up an Arthur chat-process.</li>
 *   <li>Arthur's tool call lands a child process with
 *       {@code thinkEngine = "vogon"} and {@code parentProcessId = arthur.id}.</li>
 *   <li>The recipe is a Vogon-family one — bundled today: {@code zaphod}'s
 *       counterpart catalog has a single Vogon recipe ({@code waterfall-feature}),
 *       so we pin to that name. The default Vogon recipe ({@code vogon},
 *       if it ever ships) would also be acceptable.</li>
 *   <li>The Vogon process records a {@code workflowRunId} in its
 *       {@code engineParams} — proof that {@code VogonEngine.start} ran.</li>
 * </ul>
 *
 * <p>LLM-driven; tune the user message or the recipe description if Arthur
 * picks the wrong path.
 */
@Tag("llm")
class ArthurVogonRecipeTest extends AbstractAiTest {

    /**
     * Topic markers for the 'hello' REST-endpoint feature task — the
     * phase-worker output must mention either the asked feature
     * (hello/rest/endpoint/api) or the waterfall vocabulary
     * (plan/phase/implement/review/feature).
     */
    private static final List<String> VOGON_TOPIC_MARKERS = List.of(
            "hello",
            "rest",
            "endpoint",
            "api",
            "controller",
            "spring",
            "http",
            "feature",
            "plan",
            "planning",
            "phase",
            "implement",
            "implementation",
            "review");

    @Test
    void arthurDelegatesPhasedTaskToWaterfallFeature() throws Exception {
        // Workflows have NO bundled/resource tier (specification/public/
        // workflows.md §6 — bundled examples ship via kits, which copy
        // their workflow docs into the project). The bundled
        // waterfall-feature recipe references the 'waterfall' plan by
        // name, so this test plays the kit's role: seed the shipped
        // example into the project before Arthur delegates — without
        // it Vogon fails spawn with "no such plan here".
        seedWaterfallWorkflow("instant-hole");

        String arthurId = connectAndCreateSession("instant-hole");

        // Phrase the request so Arthur clearly recognises a multi-phase
        // task with planning + implementation + review stages — the exact
        // shape `waterfall-feature` is for.
        FootProcess.InputResult chat = foot.chat("Please plan and execute a small feature in waterfall fashion: "
                + "a 'hello' REST endpoint. Use a strategy that goes through "
                + "planning, implementation and review with checkpoints. "
                + "Use the waterfall-feature recipe.");
        assertThat(chat.kind()).isEqualTo("CHAT");

        Document vogonWorker = pollForOne(
                "think_processes",
                Filters.and(
                        Filters.eq("tenantId", TENANT),
                        Filters.eq("thinkEngine", "vogon"),
                        Filters.eq("parentProcessId", arthurId)),
                Duration.ofSeconds(150));
        assertThat(vogonWorker)
                .as("Arthur should spawn a Vogon-engine child within 150s — " + "see "
                        + foot.workdir().resolve("foot.log") + " on failure")
                .isNotNull();

        String recipe = vogonWorker.getString("recipeName");
        assertThat(recipe)
                .as("Arthur should pick a Vogon-family recipe — got '%s'", recipe)
                .isIn("waterfall-feature", "vogon");

        // Vogon starts a run and writes its id back onto the process —
        // the only link between the owning process and the plan below it.
        // The plan's own shape is not pinned here: different recipes
        // choose different plans.
        boolean planStarted = pollUntil(Duration.ofSeconds(60), () -> {
            Document fresh = findOne("think_processes", Filters.eq("_id", vogonWorker.getObjectId("_id")));
            if (fresh == null) {
                return false;
            }
            Document params = fresh.get("engineParams", Document.class);
            return params != null && params.getString("workflowRunId") != null;
        });
        assertThat(planStarted)
                .as("VogonEngine.start should record engineParams.workflowRunId within 60s")
                .isTrue();

        String vogonId = vogonWorker.getObjectId("_id").toHexString();
        Document freshVogon = findOne("think_processes", Filters.eq("_id", vogonWorker.getObjectId("_id")));
        String workflowRunId = freshVogon.get("engineParams", Document.class).getString("workflowRunId");

        // The run must actually have entered a state, not just been
        // created — a journal with only a StartRecord is a plan that never
        // moved.
        boolean runAdvanced = pollUntil(
                Duration.ofSeconds(60),
                () -> mongo.getCollection("magrathea_journal")
                                .countDocuments(Filters.eq("workflowRunId", workflowRunId))
                        > 1);
        assertThat(runAdvanced)
                .as("the run should have journalled more than its start within 60s")
                .isTrue();

        // ─── Phase-worker output: Vogon must spawn a child for the
        //     initial phase, and that child must produce substantive
        //     content. A spawned-but-empty worker is the "grün aber leer"
        //     pattern.
        // Workers a plan spawns are parented to nothing (the run owns
        // them, not the process — AgentTaskExecutor spawns with
        // parentProcessId=null), and counting session members instead
        // would trivially match Arthur, who shares the session. The
        // run's task documents carry the spawned worker's id in
        // subProcessId — that is the authoritative link.
        boolean phaseWorkerSpawned = pollUntil(
                Duration.ofSeconds(120),
                () -> mongo.getCollection("magrathea_tasks")
                                .countDocuments(Filters.and(
                                        Filters.eq("workflowRunId", workflowRunId), Filters.exists("subProcessId")))
                        > 0);
        assertThat(phaseWorkerSpawned)
                .as("Vogon should spawn a phase-worker within 120s")
                .isTrue();

        Document taskRow = mongo.getCollection("magrathea_tasks")
                .find(Filters.and(Filters.eq("workflowRunId", workflowRunId), Filters.exists("subProcessId")))
                .sort(Sorts.ascending("_id"))
                .first();
        assertThat(taskRow).isNotNull();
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
                        "Phase-worker '%s' (recipe=%s) should produce a " + "substantive ASSISTANT message within 120s",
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

        // ─── If Vogon already created an APPROVAL inbox-item for the
        //     first checkpoint, validate its title (Vogon stores the
        //     user-facing prompt there; body=null is intentional).
        Document approval = findOne(
                MaximegalonDocument.COLLECTION,
                Filters.and(
                        Filters.eq("tenantId", TENANT),
                        Filters.eq("originProcessId", vogonId),
                        Filters.eq("type", "APPROVAL")));
        if (approval != null) {
            String title = approval.getString("title");
            assertThat(title == null ? 0 : title.length())
                    .as("APPROVAL inbox-item title must be ≥ 10 chars")
                    .isGreaterThanOrEqualTo(10);
            String approvalTopicMiss = LlmReplyAssertions.missingTopicShortcoming(title, VOGON_TOPIC_MARKERS);
            assertThat(approvalTopicMiss)
                    .as("APPROVAL title must mention the feature topic / phase. " + "Title='%s'", title)
                    .isNull();
        }

        // ─── Persist artifacts for human inspection.
        exportResult(
                arthurId,
                vogonId,
                phaseWorkerId,
                phaseWorker.getString("recipeName"),
                phaseContent,
                workflowRunId,
                approval);
    }

    /**
     * Polls Mongo for the first ASSISTANT message under {@code processId}
     * that is non-empty, non-refusal and ≥ 30 words.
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
     * Writes phase-worker reply, strategy state JSON, and approval (if
     * any) to {@code qa/results/ArthurVogonRecipeTest/<ts>/}.
     */
    private void exportResult(
            String arthurId,
            String vogonId,
            String phaseWorkerId,
            @Nullable String phaseRecipe,
            @Nullable String phaseContent,
            String workflowRunId,
            @Nullable Document approval) {
        try {
            Path qa = Path.of("").toAbsolutePath();
            Path results = (qa.getFileName().toString().equals("ai-test") ? qa.getParent() : qa.resolve("qa"))
                    .resolve("results")
                    .resolve("ArthurVogonRecipeTest")
                    .resolve(LocalDateTime.now().format(DateTimeFormatter.ofPattern("yyyy-MM-dd_HH-mm-ss")));
            Files.createDirectories(results);

            Files.writeString(
                    results.resolve("phase-worker-reply.md"),
                    "# Vogon phase-worker reply (recipe: " + phaseRecipe + ")\n\n"
                            + (phaseContent == null ? "" : phaseContent),
                    StandardCharsets.UTF_8);
            Files.writeString(
                    results.resolve("run-journal.json"),
                    mongo.getCollection("magrathea_journal")
                            .find(Filters.eq("workflowRunId", workflowRunId))
                            .into(new ArrayList<>())
                            .toString(),
                    StandardCharsets.UTF_8);
            if (approval != null) {
                Files.writeString(
                        results.resolve("approval.md"),
                        "# Approval inbox-item from Vogon\n\n"
                                + "Title: " + approval.getString("title") + "\n\n"
                                + "Payload: " + approval.get("payload") + "\n",
                        StandardCharsets.UTF_8);
            }

            StringBuilder summary = new StringBuilder();
            summary.append("Test:    ArthurVogonRecipeTest\n");
            summary.append("Tenant:  ").append(TENANT).append('\n');
            summary.append("Arthur:  ").append(arthurId).append('\n');
            summary.append("Vogon:   ").append(vogonId).append('\n');
            summary.append("Phase-worker: ").append(phaseWorkerId).append('\n');
            summary.append("\n── workflowRunId ──\n  ");
            summary.append(workflowRunId).append('\n');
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
            System.out.println("[ArthurVogonRecipeTest] result exported to " + results.toAbsolutePath());
        } catch (IOException e) {
            System.err.println("[ArthurVogonRecipeTest] result export failed: " + e);
        }
    }

    /**
     * Seeds the bundled waterfall workflow example into the project's
     * document layer — the role a kit would play (workflows have no
     * resource tier, see specification/public/workflows.md §6).
     */
    private void seedWaterfallWorkflow(String projectId) throws IOException {
        try (java.io.InputStream in =
                getClass().getClassLoader().getResourceAsStream("vance-defaults/_vance/workflows/waterfall.yaml")) {
            assertThat(in)
                    .as("bundled waterfall workflow example must be on the classpath")
                    .isNotNull();
            String body = new String(in.readAllBytes(), java.nio.charset.StandardCharsets.UTF_8);
            documentService.upsertText(
                    TENANT,
                    projectId,
                    "_vance/workflows/waterfall.yaml",
                    "Waterfall",
                    null,
                    body,
                    "test",
                    de.mhus.vance.shared.permission.WriteActor.SYSTEM);
        }
    }
}
