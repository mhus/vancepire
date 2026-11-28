package de.mhus.vance.aitest;

import static org.assertj.core.api.Assertions.assertThat;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;

/**
 * End-to-end coverage for document versioning through the real REST stack
 * (controller → {@code DocumentService} → {@code DocumentArchiveService} →
 * storage → Mongo). Deliberately <em>not</em> LLM-driven — the version
 * operations are deterministic server behaviour, so this test asserts them
 * exactly instead of inheriting the flake risk of the Eddie/Arthur tests.
 *
 * <p>Flow on one live document {@code notes/foo.yaml}:
 * <ol>
 *   <li>Create with content A, manual snapshot → a version is created
 *       ({@code created=true, reason=CREATED}).</li>
 *   <li>Change content to B, manual snapshot again → a second version
 *       (bypasses the min-interval cooldown, content differs).</li>
 *   <li>List → exactly two versions (the {@code PUT} did not auto-archive:
 *       the 600 s default cooldown swallows it inside the test window).</li>
 *   <li>Snapshot once more with no change → {@code created=false,
 *       reason=UNCHANGED}: the content-diff guard prevents duplicate
 *       versions.</li>
 *   <li>Restore the <em>oldest</em> version (content A) <b>into a new file</b>
 *       — the auto-generated name is {@code foo-version-1-<date>.yaml}, the new
 *       file carries content A, and the live document is untouched (still B)
 *       with its version list unchanged.</li>
 * </ol>
 *
 * <p>Runs against the shared aitest brain (Mongo from {@link MongoFixture}) via
 * a JWT for {@code acme/wile.coyote}. No AI provider needed.
 */
@Tag("it")
class DocumentVersioningE2ETest extends AbstractAiTest {

    private static final String BASE = AitestPorts.HTTP + "";
    private final String project = "version-e2e-" + System.currentTimeMillis();
    private static final String DOC_PATH = "notes/foo.yaml";
    private static final String MIME = "application/yaml";
    private static final String CONTENT_A = "value: A\n";
    private static final String CONTENT_B = "value: B\n";

    private final ObjectMapper json = JsonMapper.builder().build();
    private final HttpClient http =
            HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();
    private BrainAuthClient auth;

    @Test
    void snapshot_dedup_and_restoreIntoNewFile() throws Exception {
        auth = new BrainAuthClient(BASE, TENANT, "wile.coyote", "acme-rocket");
        auth.mint();

        // 1. Create the live document (content A) + first manual snapshot.
        String docId = createDocument(project, DOC_PATH, CONTENT_A, MIME);

        Map<String, Object> snap1 = postSnapshot(docId);
        assertThat(snap1.get("created")).as("first snapshot: %s", snap1).isEqualTo(true);
        assertThat(snap1.get("reason")).isEqualTo("CREATED");

        // 2. Change content to B + snapshot again → second version.
        putContent(docId, CONTENT_B, MIME);
        Map<String, Object> snap2 = postSnapshot(docId);
        assertThat(snap2.get("created")).as("second snapshot: %s", snap2).isEqualTo(true);
        assertThat(snap2.get("reason")).isEqualTo("CREATED");

        // 3. Exactly two versions — the PUT did not auto-archive (cooldown).
        Map<String, Object> list = getArchives(docId);
        assertThat(((Number) list.get("totalCount")).intValue())
                .as("two manual snapshots → two versions: %s", list)
                .isEqualTo(2);
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> items = (List<Map<String, Object>>) list.get("items");
        // Newest-first: items[0] = B, items[last] = the oldest (content A).
        Map<String, Object> oldest = items.get(items.size() - 1);
        String oldestArchiveId = (String) oldest.get("id");
        assertThat(getArchiveContent(docId, oldestArchiveId))
                .as("oldest version must hold content A")
                .isEqualTo(CONTENT_A);

        // 4. Content-diff guard: snapshot with no change → UNCHANGED, no dup.
        Map<String, Object> snap3 = postSnapshot(docId);
        assertThat(snap3.get("created")).as("no-change snapshot: %s", snap3).isEqualTo(false);
        assertThat(snap3.get("reason")).isEqualTo("UNCHANGED");
        assertThat(((Number) getArchives(docId).get("totalCount")).intValue())
                .as("UNCHANGED must not add a version")
                .isEqualTo(2);

        // 5. Restore the oldest version (A) INTO A NEW FILE.
        Map<String, Object> copy = restoreCopy(docId, oldestArchiveId);
        String newId = (String) copy.get("id");
        String newPath = (String) copy.get("path");
        assertThat(newId).as("copy must be a distinct document").isNotEqualTo(docId);
        assertThat(newPath)
                .as("auto-generated name: foo-version-<N>-<date>.yaml")
                .matches("notes/foo-version-1-\\d{8}-\\d{6}\\.yaml");

        // 6. New file carries A; the live document is untouched (still B) and
        //    its version history is unchanged.
        assertThat(readDocContent(project, newPath)).as("restored copy content").isEqualTo(CONTENT_A);
        assertThat(readDocContent(project, DOC_PATH))
                .as("live document must be untouched by restore-as-copy")
                .isEqualTo(CONTENT_B);
        assertThat(((Number) getArchives(docId).get("totalCount")).intValue())
                .as("restore-as-copy must not touch the source's version list")
                .isEqualTo(2);
    }

    // ──────────────────── REST helpers ────────────────────

    private String createDocument(String projectId, String path, String content, String mime) throws Exception {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("path", path);
        body.put("inlineText", content);
        body.put("mimeType", mime);
        HttpResponse<String> r =
                send(HttpRequest.newBuilder(URI.create(BASE + "/brain/" + TENANT + "/documents?projectId=" + projectId))
                        .header("Content-Type", "application/json")
                        .header("Authorization", "Bearer " + auth.token())
                        .POST(HttpRequest.BodyPublishers.ofString(json.writeValueAsString(body)))
                        .build());
        assertThat(r.statusCode()).as("POST /documents: %s", r.body()).isEqualTo(201);
        return (String) readMap(r.body()).get("id");
    }

    private void putContent(String id, String content, String mime) throws Exception {
        HttpResponse<String> r =
                send(HttpRequest.newBuilder(URI.create(BASE + "/brain/" + TENANT + "/documents/" + id + "/content"))
                        .header("Content-Type", mime)
                        .header("Authorization", "Bearer " + auth.token())
                        .PUT(HttpRequest.BodyPublishers.ofString(content))
                        .build());
        assertThat(r.statusCode()).as("PUT content: %s", r.body()).isEqualTo(200);
    }

    private Map<String, Object> postSnapshot(String id) throws Exception {
        HttpResponse<String> r =
                send(HttpRequest.newBuilder(URI.create(BASE + "/brain/" + TENANT + "/documents/" + id + "/archives"))
                        .header("Authorization", "Bearer " + auth.token())
                        .POST(HttpRequest.BodyPublishers.noBody())
                        .build());
        assertThat(r.statusCode()).as("POST snapshot: %s", r.body()).isEqualTo(200);
        return readMap(r.body());
    }

    private Map<String, Object> getArchives(String id) throws Exception {
        HttpResponse<String> r =
                send(HttpRequest.newBuilder(URI.create(BASE + "/brain/" + TENANT + "/documents/" + id + "/archives"))
                        .header("Authorization", "Bearer " + auth.token())
                        .GET()
                        .build());
        assertThat(r.statusCode()).as("GET archives: %s", r.body()).isEqualTo(200);
        return readMap(r.body());
    }

    private String getArchiveContent(String id, String archiveId) throws Exception {
        HttpResponse<String> r = send(HttpRequest.newBuilder(URI.create(
                        BASE + "/brain/" + TENANT + "/documents/" + id + "/archives/" + archiveId + "/content"))
                .header("Authorization", "Bearer " + auth.token())
                .GET()
                .build());
        assertThat(r.statusCode()).as("GET archive content: %s", r.body()).isEqualTo(200);
        return r.body();
    }

    private Map<String, Object> restoreCopy(String id, String archiveId) throws Exception {
        HttpResponse<String> r = send(HttpRequest.newBuilder(URI.create(
                        BASE + "/brain/" + TENANT + "/documents/" + id + "/archives/" + archiveId + "/restore-copy"))
                .header("Authorization", "Bearer " + auth.token())
                .POST(HttpRequest.BodyPublishers.noBody())
                .build());
        assertThat(r.statusCode()).as("POST restore-copy: %s", r.body()).isEqualTo(200);
        return readMap(r.body());
    }

    @SuppressWarnings("unchecked")
    private Map<String, Object> readMap(String body) {
        return json.readValue(body, Map.class);
    }

    private HttpResponse<String> send(HttpRequest req) throws Exception {
        return http.send(req, HttpResponse.BodyHandlers.ofString());
    }
}
