package de.mhus.vance.aitest;

import com.mongodb.client.model.Filters;
import com.mongodb.client.model.Sorts;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.bson.Document;
import org.springframework.data.mongodb.core.MongoTemplate;

/**
 * Writes the live essay artefacts of an essay-pipeline test out to
 * {@code qa/results/<test>/<timestamp>/} so a human can validate the
 * actual content the pipeline produced. The folder is gitignored —
 * each run gets its own timestamped subdirectory so historic runs
 * remain available for comparison.
 *
 * <p>Exports:
 * <ul>
 *   <li>every {@code essay/**} document (inline body verbatim);</li>
 *   <li>{@code _summary.txt} — process tree, document inventory,
 *       inbox items, recipe path;</li>
 *   <li>{@code _recipe.yaml} — present when the test passes a recipe
 *       body (Slartibartfast-generated Marvin recipes);</li>
 * </ul>
 */
final class EssayResultExporter {

    private static final DateTimeFormatter STAMP =
            DateTimeFormatter.ofPattern("yyyy-MM-dd_HH-mm-ss");

    private EssayResultExporter() {}

    static Path export(
            String testName,
            MongoTemplate mongo,
            String tenantId,
            String projectId,
            String summary,
            Map<String, String> extraFiles) {
        Path root = resolveResultsRoot()
                .resolve(testName)
                .resolve(LocalDateTime.now().format(STAMP));
        try {
            Files.createDirectories(root);
            writeEssayDocs(root, mongo, tenantId, projectId);
            Files.writeString(root.resolve("_summary.txt"),
                    summary == null ? "" : summary,
                    StandardCharsets.UTF_8);
            for (Map.Entry<String, String> e : extraFiles.entrySet()) {
                Path target = root.resolve(e.getKey());
                Files.createDirectories(target.getParent() == null ? root : target.getParent());
                Files.writeString(target,
                        e.getValue() == null ? "" : e.getValue(),
                        StandardCharsets.UTF_8);
            }
            System.out.println("[EssayResultExporter] wrote " + root.toAbsolutePath());
        } catch (IOException e) {
            // Test-side helper — surfacing the path matters more than
            // a hard failure; the rest of the assertions stay green
            // either way.
            System.err.println("[EssayResultExporter] failed to write "
                    + root + ": " + e);
        }
        return root;
    }

    private static void writeEssayDocs(
            Path root, MongoTemplate mongo, String tenantId, String projectId)
            throws IOException {
        List<Document> docs = new ArrayList<>();
        mongo.getCollection("documents")
                .find(Filters.and(
                        Filters.eq("tenantId", tenantId),
                        Filters.eq("projectId", projectId),
                        Filters.regex("path", "^essay/")))
                .sort(Sorts.ascending("path"))
                .into(docs);
        for (Document d : docs) {
            String path = d.getString("path");
            String inline = d.getString("inlineText");
            if (path == null) continue;
            Path target = root.resolve(path);
            Files.createDirectories(target.getParent() == null ? root : target.getParent());
            if (inline != null) {
                Files.writeString(target, inline, StandardCharsets.UTF_8);
            } else {
                // Storage-backed (>32K) — note in the file rather than
                // pulling the blob via internal services from the test.
                Long size = d.getLong("size");
                Files.writeString(target,
                        "[storage-backed document, size=" + size
                                + " — read from MongoDB GridFS / chunks "
                                + "if needed]\n",
                        StandardCharsets.UTF_8);
            }
        }
    }

    /**
     * Resolves {@code <workbench-root>/qa/results/}. The test process
     * runs from {@code qa/ai-test/}, so two parents up lands at
     * {@code qa/}, and we append {@code results/}.
     */
    private static Path resolveResultsRoot() {
        Path cwd = Path.of("").toAbsolutePath();
        // qa/ai-test → qa
        Path qa = cwd.getFileName().toString().equals("ai-test")
                ? cwd.getParent()
                : cwd.resolve("qa");
        return qa.resolve("results");
    }
}
