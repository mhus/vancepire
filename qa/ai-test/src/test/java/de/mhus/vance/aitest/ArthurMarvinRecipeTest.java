package de.mhus.vance.aitest;

import static org.assertj.core.api.Assertions.assertThat;

import com.mongodb.client.model.Filters;
import com.mongodb.client.model.Sorts;
import java.io.IOException;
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
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.jspecify.annotations.Nullable;

/**
 * End-to-end test: Arthur picks up a decomposable analysis request and
 * delegates it to the Marvin-engine recipe {@code marvin}. Marvin's
 * defining property is the dynamic, persistent task-tree it builds in the
 * {@code marvin_nodes} collection — so the assertion is "did Marvin start
 * growing a tree?", not "what's in it".
 *
 * <p>What is verified:
 * <ul>
 *   <li>{@code /session-create} brings up an Arthur chat-process.</li>
 *   <li>Arthur's tool call lands a child process with
 *       {@code thinkEngine = "marvin"} and {@code parentProcessId = arthur.id}.</li>
 *   <li>The recipe is the bundled {@code marvin}.</li>
 *   <li>{@code marvin_nodes} carries at least the root node for that
 *       Marvin process within a generous window
 *       (Marvin's PLAN root is created by {@code Marvin.start}).</li>
 * </ul>
 *
 * <p>LLM-driven; tune the user message or the recipe description if Arthur
 * picks the wrong path. See specification/public/marvin-engine.md §1, §2.
 */
@Tag("llm")
class ArthurMarvinRecipeTest extends AbstractAiTest {

    /**
     * Topic markers for the "Java records vs Lombok @Value" analysis —
     * a substantive Marvin worker / aggregate output must mention at
     * least one. The list intentionally covers German + English phrasing
     * since the LLM can pick either.
     */
    private static final List<String> TOPIC_MARKERS = List.of(
            "record", "records",
            "lombok", "@value",
            "java", "immutab",
            "boilerplate", "getter", "setter",
            "constructor",
            "datenklasse", "datenstruktur");

    @Test
    void arthurDelegatesDecompositionToMarvin() throws Exception {
        String arthurId = connectAndCreateSession("instant-hole");

        // Phrase the request so Arthur reaches for Marvin: a goal that
        // genuinely benefits from decomposition + sub-task delegation +
        // synthesis. Mention the recipe by name so the test stays focused
        // on the spawn pipeline rather than on Arthur's recipe-selection
        // intelligence (that gets its own test later).
        FootProcess.InputResult chat = foot.chat(
                "Please decompose this task and work through it: produce a brief "
                + "structured analysis (intro / two distinct angles / short "
                + "conclusion) on whether Java records replace Lombok @Value. "
                + "Use the marvin recipe so the work is split into subtasks "
                + "and synthesised at the end.");
        assertThat(chat.kind()).isEqualTo("CHAT");

        Document marvinWorker = pollForOne(
                "think_processes",
                Filters.and(
                        Filters.eq("tenantId", TENANT),
                        Filters.eq("thinkEngine", "marvin"),
                        Filters.eq("parentProcessId", arthurId)),
                Duration.ofSeconds(150));
        assertThat(marvinWorker)
                .as("Arthur should spawn a Marvin-engine child within 150s — "
                        + "see " + foot.workdir().resolve("foot.log") + " on failure")
                .isNotNull();

        String recipe = marvinWorker.getString("recipeName");
        assertThat(recipe)
                .as("Arthur should pick the bundled 'marvin' recipe — got '%s'", recipe)
                .isEqualTo("marvin");

        // Marvin v2 .start() creates the root node in marvin_nodes
        // (always taskKind=WORKER). That row is the ground truth
        // that Marvin is alive and using its task-tree machinery.
        String marvinId = marvinWorker.getObjectId("_id").toHexString();
        Document rootNode = pollForOne(
                "marvin_nodes",
                Filters.eq("processId", marvinId),
                Duration.ofSeconds(60));
        assertThat(rootNode)
                .as("Marvin.start should create a root node in marvin_nodes within 60s")
                .isNotNull();
        assertThat(rootNode.getString("processId"))
                .as("root node must carry the Marvin process id")
                .isEqualTo(marvinId);
        assertThat(rootNode.get("parentId"))
                .as("the first node Marvin creates is a root (parentId == null)")
                .isNull();
        assertThat(rootNode.getString("taskKind"))
                .as("Marvin v2 root is always WORKER")
                .isEqualTo("WORKER");

        // ─── State-machine activity: the root worker must record at
        //     least one phase iteration. The 5-phase loop (SCOPE → ...
        //     → CONCLUDE → VALIDATE) leaves PhaseIteration entries in
        //     node.phaseHistory; absence means runTurn never ran.
        boolean phaseHistoryGrew = pollUntil(Duration.ofMinutes(4), () -> {
            Document fresh = mongo.getCollection("marvin_nodes")
                    .find(Filters.eq("processId", marvinId))
                    .first();
            if (fresh == null) return false;
            Object hist = fresh.get("phaseHistory");
            return hist instanceof List<?> l && !l.isEmpty();
        });
        assertThat(phaseHistoryGrew)
                .as("root worker must record at least one phase iteration "
                        + "within 4 minutes — that proves the 5-phase loop ran")
                .isTrue();

        // ─── Substantive artifact: at least one node must have reached
        //     DONE with a non-trivial result/summary. This is the
        //     "real output produced" proof — not just plumbing.
        Document doneWithArtifact = waitForSubstantiveDoneNode(
                marvinId, Duration.ofMinutes(5));
        assertThat(doneWithArtifact)
                .as("at least one Marvin node must reach DONE with a "
                        + "substantive artifact within 5 min — that's what "
                        + "proves the work actually got done")
                .isNotNull();

        Map<String, Object> artifacts = artifactsOf(doneWithArtifact);
        String content = preferredArtifactContent(artifacts);
        String shortcoming = LlmReplyAssertions.substantiveShortcoming(content, 30);
        assertThat(shortcoming)
                .as("DONE node '%s' artifact must be substantive — got: %s\n"
                        + "Artifact was:\n%s",
                        doneWithArtifact.getString("goal"),
                        shortcoming,
                        content == null ? "(null)" : content)
                .isNull();
        String topicMiss = LlmReplyAssertions.missingTopicShortcoming(
                content, TOPIC_MARKERS);
        assertThat(topicMiss)
                .as("DONE node artifact must mention the analysis topic. "
                        + "Goal='%s' artifact=%s",
                        doneWithArtifact.getString("goal"), content)
                .isNull();

        // ─── Persist the tree + artifacts so a human can inspect what
        //     Marvin actually produced.
        exportResult(arthurId, marvinId);
    }

    /**
     * Polls {@code marvin_nodes} until at least one node is DONE (or
     * SKIPPED with a result) and carries a non-empty
     * {@code artifacts.result}/{@code artifacts.summary}. Returns the
     * first such node, or {@code null} on timeout.
     */
    private @Nullable Document waitForSubstantiveDoneNode(
            String marvinProcessId, Duration timeout) throws Exception {
        long deadline = System.nanoTime() + timeout.toNanos();
        while (System.nanoTime() < deadline) {
            for (Document n : mongo.getCollection("marvin_nodes")
                    .find(Filters.and(
                            Filters.eq("processId", marvinProcessId),
                            Filters.eq("status", "DONE")))
                    .sort(Sorts.ascending("position"))) {
                Map<String, Object> a = artifactsOf(n);
                String c = preferredArtifactContent(a);
                if (c != null && c.length() >= 50) return n;
            }
            Thread.sleep(2_000);
        }
        return null;
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> artifactsOf(Document node) {
        Object raw = node.get("artifacts");
        if (raw instanceof Map<?, ?> m) {
            return (Map<String, Object>) m;
        }
        return Map.of();
    }

    /** Pick the artifact field that carries the actual content —
     *  AGGREGATE produces {@code summary}, WORKER produces {@code result}. */
    private static @Nullable String preferredArtifactContent(
            Map<String, Object> artifacts) {
        Object summary = artifacts.get("summary");
        if (summary instanceof String s && !s.isBlank()) return s;
        Object result = artifacts.get("result");
        if (result instanceof String s && !s.isBlank()) return s;
        Object partial = artifacts.get("partialResult");
        if (partial instanceof String s && !s.isBlank()) return s;
        return null;
    }

    /**
     * Writes the Marvin tree shape + each DONE node's artifact + a
     * compact summary to {@code qa/results/ArthurMarvinRecipeTest/<ts>/}.
     */
    private void exportResult(String arthurId, String marvinId) {
        try {
            Path qa = Path.of("").toAbsolutePath();
            Path results = (qa.getFileName().toString().equals("ai-test")
                    ? qa.getParent() : qa.resolve("qa"))
                    .resolve("results")
                    .resolve("ArthurMarvinRecipeTest")
                    .resolve(LocalDateTime.now().format(
                            DateTimeFormatter.ofPattern("yyyy-MM-dd_HH-mm-ss")));
            Files.createDirectories(results);

            List<Document> nodes = new ArrayList<>();
            mongo.getCollection("marvin_nodes")
                    .find(Filters.eq("processId", marvinId))
                    .sort(Sorts.ascending("position"))
                    .into(nodes);

            // tree.md — one line per node with status + truncated goal
            // + artifact-content link (if substantive).
            StringBuilder tree = new StringBuilder();
            tree.append("# Marvin tree — ArthurMarvinRecipeTest\n\n");
            tree.append("Process id: ").append(marvinId).append('\n');
            tree.append("Node count: ").append(nodes.size()).append("\n\n");
            for (Document n : nodes) {
                String goal = n.getString("goal");
                String status = n.getString("status");
                String kind = n.getString("taskKind");
                String parentId = n.getString("parentId");
                tree.append("- ").append(status)
                        .append(" / ").append(kind)
                        .append(" / parent=").append(parentId == null ? "ROOT" : parentId)
                        .append("\n  ").append(goal == null ? "" :
                                (goal.length() > 200 ? goal.substring(0, 200) + "…" : goal))
                        .append('\n');
                Map<String, Object> a = artifactsOf(n);
                String c = preferredArtifactContent(a);
                if (c != null && c.length() >= 30) {
                    tree.append("  artifact: ").append(c.length()).append(" chars\n");
                }
            }
            Files.writeString(results.resolve("tree.md"),
                    tree.toString(), StandardCharsets.UTF_8);

            // Per-DONE-node artifact files for substantive content.
            int idx = 0;
            for (Document n : nodes) {
                if (!"DONE".equals(n.getString("status"))) continue;
                String c = preferredArtifactContent(artifactsOf(n));
                if (c == null || c.length() < 30) continue;
                String goal = n.getString("goal");
                String safeGoal = goal == null ? "node"
                        : goal.replaceAll("[^A-Za-z0-9]+", "-")
                              .replaceAll("^-|-$", "");
                if (safeGoal.length() > 60) safeGoal = safeGoal.substring(0, 60);
                String filename = String.format("%02d-%s.md", idx++, safeGoal);
                Files.writeString(results.resolve(filename),
                        "# " + goal + "\n\n"
                                + "Status: " + n.getString("status") + "\n"
                                + "TaskKind: " + n.getString("taskKind") + "\n\n"
                                + "---\n\n" + c,
                        StandardCharsets.UTF_8);
            }

            StringBuilder summary = new StringBuilder();
            summary.append("Test:    ArthurMarvinRecipeTest\n");
            summary.append("Tenant:  ").append(TENANT).append('\n');
            summary.append("Arthur:  ").append(arthurId).append('\n');
            summary.append("Marvin:  ").append(marvinId).append('\n');
            summary.append("Nodes:   ").append(nodes.size()).append('\n');
            int doneCount = 0;
            for (Document n : nodes) {
                if ("DONE".equals(n.getString("status"))) doneCount++;
            }
            summary.append("DONE:    ").append(doneCount).append('\n');
            summary.append("\n── Marvin process status ──\n");
            Document marvin = findOne("think_processes",
                    Filters.eq("_id", new org.bson.types.ObjectId(marvinId)));
            if (marvin != null) {
                summary.append("  status=").append(marvin.getString("status"))
                        .append(" recipe=").append(marvin.getString("recipeName"))
                        .append('\n');
            }
            Files.writeString(results.resolve("_summary.txt"),
                    summary.toString(), StandardCharsets.UTF_8);

            System.out.println("[ArthurMarvinRecipeTest] result exported to "
                    + results.toAbsolutePath());
        } catch (IOException e) {
            System.err.println("[ArthurMarvinRecipeTest] result export failed: " + e);
        }
    }
}
