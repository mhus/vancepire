package de.mhus.vance.aitest;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import de.mhus.vance.age.AgeCipher;
import de.mhus.vance.age.AgeKeys;
import de.mhus.vance.age.AgeSecrets;
import de.mhus.vance.brain.tools.ToolDispatcher;
import de.mhus.vance.shared.project.ProjectService;
import de.mhus.vance.toolpack.ToolException;
import de.mhus.vance.toolpack.ToolInvocationContext;
import java.io.ByteArrayOutputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.springframework.beans.factory.annotation.Autowired;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;

/**
 * End-to-end coverage of the age document feature through the real REST
 * stack and the real tool dispatcher — deliberately deterministic, no AI
 * provider needed:
 *
 * <ul>
 *   <li>Upload path: a {@code .age} file sent as {@code application/octet-stream}
 *       (what browsers label unknown extensions) is typed age by the server,
 *       and its bytes survive storage untouched.</li>
 *   <li>Armor guard: a plaintext PUT onto an age document is rejected with a
 *       named error; an armored PUT succeeds and keeps the age markers.</li>
 *   <li>Tool refusals: {@code doc_read} / {@code doc_write} on an age document
 *       fail with the named messages instead of surfacing ciphertext.</li>
 *   <li>{@code doc_encrypt} both modes: the created {@code .age} twin is
 *       decrypted right here through the same vance-age facade foot uses —
 *       the agent's encryption round trip is verified with the matching
 *       identity, and the source stays untouched.</li>
 * </ul>
 *
 * <p>Runs against the shared aitest brain via a JWT for {@code acme/wile.coyote}.
 */
@Tag("it")
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class AgeEncryptionE2ETest extends AbstractAiTest {

    private static final String BASE = AitestPorts.HTTP + "";
    private static final String USER = "wile.coyote";

    private final ObjectMapper json = JsonMapper.builder().build();
    private final HttpClient http =
            HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();
    private BrainAuthClient auth;

    @Autowired
    private ToolDispatcher dispatcher;

    @Autowired
    private ProjectService projectService;

    /** The one project the tool tests work in — tools resolve the project entity, REST document paths alone would not be enough. */
    private static final String TOOL_PROJECT = "age-e2e-tools";

    /** Fresh key pair per test class — generated, held, discarded in-memory. */
    private final AgeKeys.AgeKeyPair pair = AgeKeys.generateKeyPair();

    private AgeSecrets secrets() {
        return new AgeSecrets(List.of(pair.identity()), List.of());
    }

    @BeforeAll
    void createToolProject() {
        if (projectService.findByTenantAndName(TENANT, TOOL_PROJECT).isEmpty()) {
            projectService.create(TENANT, TOOL_PROJECT, "age encryption e2e", null, null);
        }
    }

    private BrainAuthClient auth() throws Exception {
        if (auth == null) {
            auth = new BrainAuthClient(BASE, TENANT, USER, "acme-rocket");
            auth.mint();
        }
        return auth;
    }

    private ToolInvocationContext ctx(String project) {
        return new ToolInvocationContext(TENANT, project, "sess-age-e2e", "proc-age-e2e", USER);
    }

    // ──────────────────── upload path ────────────────────

    @Test
    void uploadedAgeFile_getsAgeMarkers_andBytesSurviveUnchanged() throws Exception {
        String project = "age-upload-" + System.currentTimeMillis();
        String armored = AgeCipher.encryptArmored("upload round trip\n", List.of(pair.recipient()));

        // No explicit mimeType field — the octet-stream browser label must be
        // enough for the server to type the .age file (step-1 upload mapping).
        String id = uploadOctetStream(project, "notes/age-upload.md.age", armored.getBytes(StandardCharsets.UTF_8));

        Map<String, Object> dto = getJson("/brain/" + TENANT + "/documents/" + id);
        assertThat(dto.get("kind")).as("kind via mime carrier: %s", dto).isEqualTo("age");
        assertThat(dto.get("mimeType")).isEqualTo("application/age+armored");

        String stored = getContent(id);
        assertThat(stored).isEqualTo(armored);
        assertThat(AgeCipher.decryptArmored(stored, secrets())).isEqualTo("upload round trip\n");
    }

    // ──────────────────── armor guard ────────────────────

    @Test
    void plaintextPutOnAgeDoc_isRejected_armoredPutSucceeds() throws Exception {
        String project = "age-guard-" + System.currentTimeMillis();
        String id = createAgeDoc(
                project, "notes/guard.md.age", AgeCipher.encryptArmored("first\n", List.of(pair.recipient())));

        HttpResponse<String> refused = putContent(id, "now plaintext", "application/age+armored");
        assertThat(refused.statusCode()).as("plaintext PUT: %s", refused.body()).isEqualTo(400);
        assertThat(refused.body()).contains("armored ciphertext");

        String freshArmor = AgeCipher.encryptArmored("second\n", List.of(pair.recipient()));
        HttpResponse<String> accepted = putContent(id, freshArmor, "application/age+armored");
        assertThat(accepted.statusCode()).as("armored PUT: %s", accepted.body()).isBetween(200, 299);

        Map<String, Object> dto = getJson("/brain/" + TENANT + "/documents/" + id);
        assertThat(dto.get("kind")).as("kind survives the armored replace").isEqualTo("age");
        assertThat(AgeCipher.decryptArmored(getContent(id), secrets())).isEqualTo("second\n");
    }

    // ──────────────────── tool refusals ────────────────────

    @Test
    void tools_refuseToReadOrOverwriteAgeDocuments() throws Exception {
        String path = "locked-" + System.currentTimeMillis() + ".md.age";
        createAgeDoc(TOOL_PROJECT, path, AgeCipher.encryptArmored("secret\n", List.of(pair.recipient())));
        ToolInvocationContext ctx = ctx(TOOL_PROJECT);

        assertThatThrownBy(() -> dispatcher.invoke("doc_read", Map.of("path", path), ctx))
                .isInstanceOf(ToolException.class)
                .hasMessageContaining("age-encrypted")
                .hasMessageContaining("Ask the user");

        assertThatThrownBy(() -> dispatcher.invoke("doc_write", Map.of("path", path, "content", "plaintext"), ctx))
                .isInstanceOf(ToolException.class)
                .hasMessageContaining("destroy the document");
    }

    // ──────────────────── doc_encrypt ────────────────────

    @Test
    void docEncrypt_fromPath_createsArmoredTwinTheTestCanDecrypt() throws Exception {
        String source = "notes/plain-" + System.currentTimeMillis() + ".md";
        createTextDoc(TOOL_PROJECT, source, "# plain\n");

        Map<String, Object> result = dispatcher.invoke(
                "doc_encrypt", Map.of("fromPath", source, "recipients", List.of(pair.recipient())), ctx(TOOL_PROJECT));

        assertThat(result.get("path")).isEqualTo(source + ".age");
        assertThat(result.get("kind")).isEqualTo("age");
        assertThat(result.get("mimeType")).isEqualTo("application/age+armored");

        String armored = readDocContent(TOOL_PROJECT, source + ".age");
        assertThat(armored).startsWith("-----BEGIN AGE ENCRYPTED FILE-----");
        // The round trip through the very identity that belongs to the
        // recipient the tool was given — same facade foot decrypts with.
        assertThat(AgeCipher.decryptArmored(armored, secrets())).isEqualTo("# plain\n");
        // The source stays untouched.
        assertThat(readDocContent(TOOL_PROJECT, source)).isEqualTo("# plain\n");
    }

    @Test
    void docEncrypt_contentMode_appendsAgeSuffix_andNeverOverwrites() {
        String target = "gen-" + System.currentTimeMillis();

        Map<String, Object> result = dispatcher.invoke(
                "doc_encrypt",
                Map.of("content", "generated secret", "toPath", target, "recipients", List.of(pair.recipient())),
                ctx(TOOL_PROJECT));

        assertThat(result.get("path")).as("missing .age suffix is appended").isEqualTo(target + ".age");
        assertThat(AgeCipher.decryptArmored(readDocContent(TOOL_PROJECT, target + ".age"), secrets()))
                .isEqualTo("generated secret");

        // Second encrypt onto the same target: refused — the agent cannot
        // review what it would destroy.
        assertThatThrownBy(() -> dispatcher.invoke(
                        "doc_encrypt",
                        Map.of("content", "again", "toPath", target + ".age", "recipients", List.of(pair.recipient())),
                        ctx(TOOL_PROJECT)))
                .isInstanceOf(ToolException.class)
                .hasMessageContaining("never overwrites");
    }

    // ──────────────────── REST helpers (DocumentBulkOps pattern) ────────────────────

    private HttpResponse<String> send(HttpRequest request) throws Exception {
        return http.send(request, HttpResponse.BodyHandlers.ofString());
    }

    private Map<String, Object> readMap(String body) {
        return json.readValue(body, Map.class);
    }

    private Map<String, Object> getJson(String path) throws Exception {
        HttpResponse<String> r = send(HttpRequest.newBuilder(URI.create(BASE + path))
                .header("Authorization", "Bearer " + auth().token())
                .GET()
                .build());
        assertThat(r.statusCode()).as("GET %s: %s", path, r.body()).isBetween(200, 299);
        return readMap(r.body());
    }

    private String getContent(String id) throws Exception {
        HttpResponse<String> r =
                send(HttpRequest.newBuilder(URI.create(BASE + "/brain/" + TENANT + "/documents/" + id + "/content"))
                        .header("Authorization", "Bearer " + auth().token())
                        .GET()
                        .build());
        assertThat(r.statusCode()).as("GET content: %s", r.body()).isBetween(200, 299);
        return r.body();
    }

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

    private String createAgeDoc(String projectId, String path, String armored) throws Exception {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("path", path);
        body.put("inlineText", armored);
        body.put("mimeType", "application/age+armored");
        HttpResponse<String> r =
                send(HttpRequest.newBuilder(URI.create(BASE + "/brain/" + TENANT + "/documents?projectId=" + projectId))
                        .header("Content-Type", "application/json")
                        .header("Authorization", "Bearer " + auth().token())
                        .POST(HttpRequest.BodyPublishers.ofString(json.writeValueAsString(body)))
                        .build());
        assertThat(r.statusCode()).as("POST /documents (age): %s", r.body()).isBetween(200, 299);
        return (String) readMap(r.body()).get("id");
    }

    /** Multipart upload with NO mimeType field — the octet-stream label alone must type the .age file. */
    private String uploadOctetStream(String projectId, String path, byte[] bytes) throws Exception {
        String boundary = "vanceTestBoundary" + System.nanoTime();
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        String slash = path.contains("/") ? path.substring(path.lastIndexOf('/') + 1) : path;
        writeAscii(out, "--" + boundary + "\r\n");
        writeAscii(out, "Content-Disposition: form-data; name=\"file\"; filename=\"" + slash + "\"\r\n");
        writeAscii(out, "Content-Type: application/octet-stream\r\n\r\n");
        out.write(bytes);
        writeAscii(out, "\r\n--" + boundary + "\r\n");
        writeAscii(out, "Content-Disposition: form-data; name=\"path\"\r\n\r\n" + path + "\r\n");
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

    private HttpResponse<String> putContent(String id, String body, String mime) throws Exception {
        return send(HttpRequest.newBuilder(URI.create(BASE + "/brain/" + TENANT + "/documents/" + id + "/content"))
                .header("Content-Type", mime + "; charset=utf-8")
                .header("Authorization", "Bearer " + auth().token())
                .PUT(HttpRequest.BodyPublishers.ofString(body))
                .build());
    }

    private static void writeAscii(ByteArrayOutputStream out, String s) {
        out.writeBytes(s.getBytes(StandardCharsets.US_ASCII));
    }
}
