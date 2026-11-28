package de.mhus.vance.aitest;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.ByteArrayOutputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;

/**
 * End-to-end coverage for the bulk / folder document operations through the
 * real REST stack — deliberately <em>not</em> LLM-driven, these are
 * deterministic server behaviours:
 *
 * <ul>
 *   <li>{@code POST /documents/{id}/unpack} — server-side ZIP extraction into a
 *       sibling folder, preserving substructure and blocking zip-slip.</li>
 *   <li>{@code POST /documents/move-chunk} — client-driven, cursor-paged folder
 *       move: preserves the folder name under the target, drains across chunks,
 *       and skips name collisions.</li>
 *   <li>{@code POST /documents/trash-chunk} — the delete counterpart, draining a
 *       folder into the trash across chunks.</li>
 * </ul>
 *
 * <p>Runs against the shared aitest brain via a JWT for {@code acme/wile.coyote}.
 * No AI provider needed. Documents are set up over REST; results are asserted
 * in-process through {@link AbstractAiTest#readDocContent}.
 */
@Tag("it")
class DocumentBulkOpsE2ETest extends AbstractAiTest {

    private static final String BASE = AitestPorts.HTTP + "";

    private final ObjectMapper json = JsonMapper.builder().build();
    private final HttpClient http =
            HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();
    private BrainAuthClient auth;

    private BrainAuthClient auth() throws Exception {
        if (auth == null) {
            auth = new BrainAuthClient(BASE, TENANT, "wile.coyote", "acme-rocket");
            auth.mint();
        }
        return auth;
    }

    // ──────────────────── unpack ────────────────────

    @Test
    void unpack_extractsTree_intoSiblingFolder_andBlocksZipSlip() throws Exception {
        String project = "bulk-unpack-" + System.currentTimeMillis();
        byte[] zip = makeZip(Map.of(
                "readme.md", "# hello\n",
                "nested/data.txt", "payload\n",
                "../evil.txt", "escaped\n")); // zip-slip attempt

        String zipId = uploadBinary(project, "inbox/bundle.zip", zip, "application/zip");

        Map<String, Object> res =
                postJson("/brain/" + TENANT + "/documents/" + zipId + "/unpack?projectId=" + project, Map.of());
        assertThat(intOf(res, "extracted"))
                .as("two safe entries extracted: %s", res)
                .isEqualTo(2);
        assertThat((String) res.get("targetFolder")).isEqualTo("inbox/bundle");
        @SuppressWarnings("unchecked")
        List<String> failed = (List<String>) res.get("failed");
        assertThat(failed).as("zip-slip entry rejected").contains("../evil.txt");

        // Extracted content lands under the sibling folder, substructure kept.
        assertThat(readDocContent(project, "inbox/bundle/readme.md")).isEqualTo("# hello\n");
        assertThat(readDocContent(project, "inbox/bundle/nested/data.txt")).isEqualTo("payload\n");
        // The traversal target must NOT have been written anywhere.
        assertThat(readDocContent(project, "inbox/evil.txt")).isNull();
        assertThat(readDocContent(project, "evil.txt")).isNull();
    }

    // ──────────────────── move-chunk ────────────────────

    @Test
    void moveFolder_preservesStructure_acrossChunks() throws Exception {
        String project = "bulk-move-" + System.currentTimeMillis();
        createTextDoc(project, "movesrc/a.md", "A");
        createTextDoc(project, "movesrc/b.md", "B");
        createTextDoc(project, "movesrc/sub/c.md", "C");

        // limit=2 over 3 docs forces at least two chunks (cursor paging).
        ChunkTotals t = runMoveLoop(project, List.of(), List.of("movesrc/"), "movedst", 2);

        assertThat(t.processed).as("all three moved").isEqualTo(3);
        assertThat(t.rounds).as("cursor paging took more than one chunk").isGreaterThan(1);

        // Folder name preserved under the target; substructure intact.
        assertThat(readDocContent(project, "movedst/movesrc/a.md")).isEqualTo("A");
        assertThat(readDocContent(project, "movedst/movesrc/b.md")).isEqualTo("B");
        assertThat(readDocContent(project, "movedst/movesrc/sub/c.md")).isEqualTo("C");
        // Originals gone.
        assertThat(readDocContent(project, "movesrc/a.md")).isNull();
        assertThat(readDocContent(project, "movesrc/sub/c.md")).isNull();
    }

    @Test
    void moveFolder_skipsCollisions() throws Exception {
        String project = "bulk-move-collide-" + System.currentTimeMillis();
        createTextDoc(project, "col/a.md", "A");
        createTextDoc(project, "col/b.md", "B");
        // Pre-occupy the destination for a.md → that one must be skipped.
        createTextDoc(project, "dst/col/a.md", "OCCUPIED");

        ChunkTotals t = runMoveLoop(project, List.of(), List.of("col/"), "dst", 10);

        assertThat(t.processed).as("only b.md moves").isEqualTo(1);
        assertThat(t.skipped).as("a.md collides and is skipped").isGreaterThanOrEqualTo(1);
        // Collision target untouched; source a.md stays; b.md moved.
        assertThat(readDocContent(project, "dst/col/a.md")).isEqualTo("OCCUPIED");
        assertThat(readDocContent(project, "col/a.md")).isEqualTo("A");
        assertThat(readDocContent(project, "dst/col/b.md")).isEqualTo("B");
        assertThat(readDocContent(project, "col/b.md")).isNull();
    }

    // ──────────────────── trash-chunk ────────────────────

    @Test
    void trashFolder_drainsAcrossChunks() throws Exception {
        String project = "bulk-trash-" + System.currentTimeMillis();
        createTextDoc(project, "tmp/x.md", "X");
        createTextDoc(project, "tmp/y.md", "Y");

        ChunkTotals t = runTrashLoop(project, List.of(), List.of("tmp/"), 1);

        assertThat(t.processed).as("both trashed").isEqualTo(2);
        assertThat(t.rounds).as("limit=1 → multiple chunks").isGreaterThan(1);
        // Gone from their live paths.
        assertThat(readDocContent(project, "tmp/x.md")).isNull();
        assertThat(readDocContent(project, "tmp/y.md")).isNull();
    }

    // ──────────────────── rename-chunk ────────────────────

    @Test
    void renameFile_changesBasename() throws Exception {
        String project = "bulk-rename-file-" + System.currentTimeMillis();
        createTextDoc(project, "notes/foo.md", "FOO");

        ChunkTotals t = runRenameLoop(project, "notes/foo.md", "bar.md", 10);

        assertThat(t.processed).as("one file renamed").isEqualTo(1);
        assertThat(readDocContent(project, "notes/bar.md")).isEqualTo("FOO");
        assertThat(readDocContent(project, "notes/foo.md")).isNull();
    }

    @Test
    void renameFolder_rewritesPrefix_acrossChunks() throws Exception {
        String project = "bulk-rename-folder-" + System.currentTimeMillis();
        createTextDoc(project, "rn/a.md", "A");
        createTextDoc(project, "rn/b.md", "B");
        createTextDoc(project, "rn/sub/c.md", "C");

        ChunkTotals t = runRenameLoop(project, "rn/", "rn2", 2);

        assertThat(t.processed).as("all three rewritten").isEqualTo(3);
        assertThat(t.rounds).as("cursor paging took more than one chunk").isGreaterThan(1);
        assertThat(readDocContent(project, "rn2/a.md")).isEqualTo("A");
        assertThat(readDocContent(project, "rn2/b.md")).isEqualTo("B");
        assertThat(readDocContent(project, "rn2/sub/c.md")).isEqualTo("C");
        assertThat(readDocContent(project, "rn/a.md")).isNull();
        assertThat(readDocContent(project, "rn/sub/c.md")).isNull();
    }

    // ──────────────────── chunk loops (mirror the client) ────────────────────

    private record ChunkTotals(int processed, int skipped, int rounds) {}

    private ChunkTotals runMoveLoop(String project, List<String> ids, List<String> folders, String target, int limit)
            throws Exception {
        int processed = 0;
        int skipped = 0;
        int rounds = 0;
        String cursor = null;
        boolean done = false;
        while (!done) {
            assertThat(++rounds).as("move loop must terminate").isLessThan(1000);
            Map<String, Object> body = new LinkedHashMap<>();
            body.put("ids", ids);
            body.put("folders", folders);
            body.put("targetFolder", target);
            body.put("limit", limit);
            if (cursor != null) body.put("cursor", cursor);
            Map<String, Object> r = postJson("/brain/" + TENANT + "/documents/move-chunk?projectId=" + project, body);
            processed += intOf(r, "moved");
            skipped += intOf(r, "skipped");
            cursor = (String) r.get("cursor");
            done = Boolean.TRUE.equals(r.get("done"));
        }
        return new ChunkTotals(processed, skipped, rounds);
    }

    private ChunkTotals runTrashLoop(String project, List<String> ids, List<String> folders, int limit)
            throws Exception {
        int processed = 0;
        int skipped = 0;
        int rounds = 0;
        String cursor = null;
        boolean done = false;
        while (!done) {
            assertThat(++rounds).as("trash loop must terminate").isLessThan(1000);
            Map<String, Object> body = new LinkedHashMap<>();
            body.put("ids", ids);
            body.put("folders", folders);
            body.put("limit", limit);
            if (cursor != null) body.put("cursor", cursor);
            Map<String, Object> r = postJson("/brain/" + TENANT + "/documents/trash-chunk?projectId=" + project, body);
            processed += intOf(r, "trashed");
            skipped += intOf(r, "skipped");
            cursor = (String) r.get("cursor");
            done = Boolean.TRUE.equals(r.get("done"));
        }
        return new ChunkTotals(processed, skipped, rounds);
    }

    private ChunkTotals runRenameLoop(String project, String path, String newName, int limit) throws Exception {
        int processed = 0;
        int skipped = 0;
        int rounds = 0;
        String cursor = null;
        boolean done = false;
        while (!done) {
            assertThat(++rounds).as("rename loop must terminate").isLessThan(1000);
            Map<String, Object> body = new LinkedHashMap<>();
            body.put("path", path);
            body.put("newName", newName);
            body.put("limit", limit);
            if (cursor != null) body.put("cursor", cursor);
            Map<String, Object> r = postJson("/brain/" + TENANT + "/documents/rename-chunk?projectId=" + project, body);
            processed += intOf(r, "renamed");
            skipped += intOf(r, "skipped");
            cursor = (String) r.get("cursor");
            done = Boolean.TRUE.equals(r.get("done"));
        }
        return new ChunkTotals(processed, skipped, rounds);
    }

    // ──────────────────── REST helpers ────────────────────

    private String createTextDoc(String projectId, String path, String content) throws Exception {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("path", path);
        body.put("inlineText", content);
        body.put("mimeType", "text/markdown");
        HttpResponse<String> r =
                send(HttpRequest.newBuilder(URI.create(BASE + "/brain/" + TENANT + "/documents?projectId=" + projectId))
                        .header("Content-Type", "application/json")
                        .header("Authorization", "Bearer " + auth().token())
                        .POST(HttpRequest.BodyPublishers.ofString(json.writeValueAsString(body)))
                        .build());
        assertThat(r.statusCode()).as("POST /documents: %s", r.body()).isBetween(200, 299);
        return (String) readMap(r.body()).get("id");
    }

    private String uploadBinary(String projectId, String path, byte[] bytes, String mime) throws Exception {
        String boundary = "vanceTestBoundary" + System.nanoTime();
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        String slash = path.contains("/") ? path.substring(path.lastIndexOf('/') + 1) : path;
        writeAscii(out, "--" + boundary + "\r\n");
        writeAscii(out, "Content-Disposition: form-data; name=\"file\"; filename=\"" + slash + "\"\r\n");
        writeAscii(out, "Content-Type: " + mime + "\r\n\r\n");
        out.write(bytes);
        writeAscii(out, "\r\n--" + boundary + "\r\n");
        writeAscii(out, "Content-Disposition: form-data; name=\"path\"\r\n\r\n" + path + "\r\n");
        writeAscii(out, "--" + boundary + "\r\n");
        writeAscii(out, "Content-Disposition: form-data; name=\"mimeType\"\r\n\r\n" + mime + "\r\n");
        writeAscii(out, "--" + boundary + "--\r\n");

        HttpResponse<String> r = send(HttpRequest.newBuilder(
                        URI.create(BASE + "/brain/" + TENANT + "/documents/upload?projectId=" + projectId))
                .header("Content-Type", "multipart/form-data; boundary=" + boundary)
                .header("Authorization", "Bearer " + auth().token())
                .POST(HttpRequest.BodyPublishers.ofByteArray(out.toByteArray()))
                .build());
        assertThat(r.statusCode()).as("POST /documents/upload: %s", r.body()).isBetween(200, 299);
        return (String) readMap(r.body()).get("id");
    }

    private Map<String, Object> postJson(String path, Map<String, Object> body) throws Exception {
        HttpResponse<String> r = send(HttpRequest.newBuilder(URI.create(BASE + path))
                .header("Content-Type", "application/json")
                .header("Authorization", "Bearer " + auth().token())
                .POST(HttpRequest.BodyPublishers.ofString(json.writeValueAsString(body)))
                .build());
        assertThat(r.statusCode()).as("POST %s: %s", path, r.body()).isBetween(200, 299);
        return readMap(r.body());
    }

    private static void writeAscii(ByteArrayOutputStream out, String s) throws Exception {
        out.write(s.getBytes(StandardCharsets.UTF_8));
    }

    private static byte[] makeZip(Map<String, String> entries) throws Exception {
        // Deterministic ordering so assertions on the archive are stable.
        List<String> names = new ArrayList<>(entries.keySet());
        names.sort(String::compareTo);
        ByteArrayOutputStream baos = new ByteArrayOutputStream();
        try (ZipOutputStream zos = new ZipOutputStream(baos)) {
            for (String name : names) {
                zos.putNextEntry(new ZipEntry(name));
                zos.write(entries.get(name).getBytes(StandardCharsets.UTF_8));
                zos.closeEntry();
            }
        }
        return baos.toByteArray();
    }

    private static int intOf(Map<String, Object> m, String key) {
        return ((Number) m.get(key)).intValue();
    }

    @SuppressWarnings("unchecked")
    private Map<String, Object> readMap(String body) {
        return json.readValue(body, Map.class);
    }

    private HttpResponse<String> send(HttpRequest req) throws Exception {
        return http.send(req, HttpResponse.BodyHandlers.ofString());
    }
}
