package de.mhus.vance.aitest;

import static org.assertj.core.api.Assertions.assertThat;

import com.mongodb.client.model.Filters;
import de.mhus.vance.brain.VanceBrainApplication;
import de.mhus.vance.shared.project.ProjectService;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.bson.Document;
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
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;

/**
 * End-to-end test for the git-backed kit import path. Companion to
 * {@link KitImportTest} (which exercises the folder-source path with
 * static fixtures under {@code qa/kits/}).
 *
 * <p>Source: the public repo {@code https://github.com/mhus/vance-kits.git},
 * subdir {@code qa/test1}. The {@code qa-test1} kit declares two
 * inherits — {@code qa/base1} and {@code qa/base2} in the
 * same repo — so a successful install exercises the full git-clone +
 * inherits-cascade pipeline against a real remote.
 *
 * <p>Asserts:
 * <ul>
 *   <li>both base layers' documents and settings land in the project;</li>
 *   <li>{@code qa-test1}'s own document, setting, and tool land too;</li>
 *   <li>the install record distinguishes top-layer artefacts from each
 *       inherit's contributions.</li>
 * </ul>
 *
 * <p>The test needs network access to clone the public repo. It is
 * deliberately scoped to one INSTALL — update/prune/export are already
 * covered by {@link KitImportTest} and don't change shape just because
 * the source comes from git.
 */
@SpringBootTest(classes = VanceBrainApplication.class, webEnvironment = SpringBootTest.WebEnvironment.DEFINED_PORT)
@ActiveProfiles("aitest")
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@Tag("it")
class GitKitImportTest {

    private static final String TENANT = "acme";
    private static final String USERNAME = "wile.coyote";
    private static final String PASSWORD = "acme-rocket";
    private static final String PROJECT_ID = "qa-git-kit-test";

    private static final String BASE_URL = AitestPorts.HTTP + "";

    private static final String KITS_REPO_URL = "https://github.com/mhus/vance-kits.git";
    private static final String KITS_REPO_BRANCH = "main";
    private static final String TEST1_PATH = "qa/test1";

    @Autowired
    private MongoTemplate mongo;

    @Autowired
    private ProjectService projectService;

    private final ObjectMapper json = JsonMapper.builder().build();
    private final HttpClient http =
            HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10)).build();

    private BrainAuthClient auth;

    @DynamicPropertySource
    static void mongoProperties(DynamicPropertyRegistry registry) {
        AbstractAiTest.wipeAiTestArtifacts();
        MongoFixture.start();
        registry.add("spring.mongodb.uri", MongoFixture::uri);
        registry.add("spring.mongodb.database", () -> MongoFixture.DATABASE);
    }

    @BeforeAll
    void setUp() throws Exception {
        auth = new BrainAuthClient(BASE_URL, TENANT, USERNAME, PASSWORD);
        auth.mint();
        // The kit-install endpoint rejects unknown projects with a 400.
        // BootstrapBrainService doesn't seed `qa-git-kit-test`, so create
        // it here. Idempotent because the test class re-uses the same
        // Mongo container only within its JVM.
        if (projectService.findByTenantAndName(TENANT, PROJECT_ID).isEmpty()) {
            projectService.create(TENANT, PROJECT_ID, "Git kit import target", null, null);
        }
    }

    @Test
    void installFromGitMergesBothBaseInherits() throws Exception {
        Map<String, Object> source = new LinkedHashMap<>();
        source.put("url", KITS_REPO_URL);
        source.put("path", TEST1_PATH);
        source.put("branch", KITS_REPO_BRANCH);

        Map<String, Object> body = new LinkedHashMap<>();
        body.put("projectId", PROJECT_ID);
        body.put("source", source);
        body.put("mode", "INSTALL");
        body.put("prune", false);
        body.put("keepPasswords", false);

        Map<String, Object> result = postKit("install", body);

        assertThat(result.get("kitName")).isEqualTo("qa-test1");
        assertThat(asList(result.get("documentsAdded")))
                .as("install pulls test1's own doc plus both bases' docs")
                .anyMatch(p -> ((String) p).endsWith("test1-overview.md"))
                .anyMatch(p -> ((String) p).endsWith("base1-readme.md"))
                .anyMatch(p -> ((String) p).endsWith("base2-readme.md"));
        assertThat(asList(result.get("settingsAdded"))).contains("test1_endpoint", "base1_setting", "base2_setting");
        // Tools are documents now — toolsAdded is always empty. The
        // tool-landing path is fully covered by KitImportTest (file://);
        // this test only proves the Git-based inherit chain works.
        assertThat(asList(result.get("toolsAdded"))).isEmpty();
        assertThat(asList(result.get("inheritedKits")))
                .as("both base kits should be reported as inherited")
                .anyMatch(s -> ((String) s).contains("base1"))
                .anyMatch(s -> ((String) s).contains("base2"));

        // Mongo: every artefact landed in the project.
        assertThat(documentAt("test1-overview.md")).isNotNull();
        assertThat(documentAt("base1-readme.md")).isNotNull();
        assertThat(documentAt("base2-readme.md")).isNotNull();
        assertThat(documentAt(recordPath(result))).isNotNull();
        assertThat(settingAt("test1_endpoint")).isNotNull();
        assertThat(settingAt("base1_setting")).isNotNull();
        assertThat(settingAt("base2_setting")).isNotNull();

        // Per-layer ownership: every artefact carries the layer that won
        // last-writer-wins, so test1's own entries and each base's are
        // distinguishable inside one list.
        Map<String, Object> record = readRecordYaml(recordPath(result));
        @SuppressWarnings("unchecked")
        Map<String, Object> kitMeta = (Map<String, Object>) record.get("kit");
        assertThat(kitMeta.get("name")).isEqualTo("qa-test1");
        assertThat(record.get("id")).isEqualTo(result.get("kitId"));

        // The record must be self-describing without the network: the
        // original kit.yaml rides along.
        @SuppressWarnings("unchecked")
        Map<String, Object> descriptor = (Map<String, Object>) record.get("descriptor");
        assertThat(descriptor).as("record carries the authored kit.yaml").isNotNull();
        assertThat(descriptor.get("name")).isEqualTo("qa-test1");
        assertThat(asList(descriptor.get("inherits")))
                .as("descriptor keeps the inherits list verbatim")
                .hasSize(2);

        Map<String, String> documentLayers = artefactLayers(record, "documents", "path");
        assertThat(documentLayers)
                .as("top-layer = test1's own only — the kit also carries a "
                        + "_vance/server-tools/test1_lookup.yaml side-document for "
                        + "tool authoring, included as a document because "
                        + "vance treats kit subfolders uniformly")
                .containsEntry("test1-overview.md", "qa-test1")
                .containsEntry("_vance/server-tools/test1_lookup.yaml", "qa-test1")
                .containsEntry("base1-readme.md", "qa-base1")
                .containsEntry("base2-readme.md", "qa-base2");

        Map<String, String> settingLayers = artefactLayers(record, "settings", "key");
        assertThat(settingLayers)
                .containsEntry("test1_endpoint", "qa-test1")
                .containsEntry("base1_setting", "qa-base1")
                .containsEntry("base2_setting", "qa-base2");

        // Every artefact carries the hash that lets a later update tell
        // "still ours" from "the user edited this".
        assertThat(artefactHash(record, "documents", "path", "test1-overview.md"))
                .startsWith("sha256:");

        // Installing is not authoring: no manifest unless someone asks.
        assertThat(documentAt("_vance/kits/manifest.yaml"))
                .as("a plain install must not mark the project as a kit source")
                .isNull();
    }

    // ──────────────────── helpers ────────────────────

    private Map<String, Object> postKit(String operation, Map<String, Object> body) throws Exception {
        HttpResponse<String> response = http.send(
                HttpRequest.newBuilder(URI.create(adminBaseUrl() + "/" + operation))
                        .timeout(Duration.ofMinutes(3))
                        .header("Content-Type", "application/json")
                        .header("Authorization", "Bearer " + auth.token())
                        .POST(HttpRequest.BodyPublishers.ofString(json.writeValueAsString(body)))
                        .build(),
                HttpResponse.BodyHandlers.ofString());
        assertThat(response.statusCode())
                .as("/%s should return 200 — body: %s", operation, response.body())
                .isEqualTo(200);
        Map<String, Object> result = json.readValue(response.body(), Map.class);
        System.out.println("[GitKitImportTest." + operation + "] " + result);
        return result;
    }

    private String adminBaseUrl() {
        return BASE_URL + "/brain/" + TENANT + "/admin/kits/" + PROJECT_ID;
    }

    private Document documentAt(String path) {
        return mongo.getCollection("documents")
                .find(Filters.and(
                        Filters.eq("tenantId", TENANT), Filters.eq("projectId", PROJECT_ID), Filters.eq("path", path)))
                .first();
    }

    private Document settingAt(String key) {
        return mongo.getCollection("settings")
                .find(Filters.and(
                        Filters.eq("tenantId", TENANT),
                        Filters.eq("referenceType", "project"),
                        Filters.eq("referenceId", PROJECT_ID),
                        Filters.eq("key", key)))
                .first();
    }

    @SuppressWarnings("unchecked")
    private static List<Object> asList(Object o) {
        return (o instanceof List<?> l) ? (List<Object>) l : List.of();
    }

    private static String recordPath(Map<String, Object> installResult) {
        Object kitId = installResult.get("kitId");
        assertThat(kitId).as("install result must name the record it wrote").isNotNull();
        return "_vance/kits/installed/" + kitId + ".yaml";
    }

    /** artefact id → owning layer, for one section of the record. */
    private static Map<String, String> artefactLayers(Map<String, Object> record, String section, String idField) {
        Map<String, String> out = new LinkedHashMap<>();
        for (Object entry : artefactSection(record, section)) {
            if (entry instanceof Map<?, ?> m) {
                out.put(String.valueOf(m.get(idField)), String.valueOf(m.get("layer")));
            }
        }
        return out;
    }

    private static String artefactHash(Map<String, Object> record, String section, String idField, String id) {
        for (Object entry : artefactSection(record, section)) {
            if (entry instanceof Map<?, ?> m && id.equals(String.valueOf(m.get(idField)))) {
                return String.valueOf(m.get("hash"));
            }
        }
        throw new AssertionError("no artefact '" + id + "' in section " + section);
    }

    @SuppressWarnings("unchecked")
    private static List<Object> artefactSection(Map<String, Object> record, String section) {
        Object artefacts = record.get("artefacts");
        if (!(artefacts instanceof Map<?, ?> m)) return List.of();
        return asList(((Map<String, Object>) m).get(section));
    }

    @SuppressWarnings("unchecked")
    private Map<String, Object> readRecordYaml(String path) throws Exception {
        Document manifestDoc = mongo.getCollection("documents")
                .find(Filters.and(
                        Filters.eq("tenantId", TENANT), Filters.eq("projectId", PROJECT_ID), Filters.eq("path", path)))
                .first();
        assertThat(manifestDoc)
                .as("install record %s should exist in the project", path)
                .isNotNull();
        // Content is a (possibly compressed) blob, not inlineText — read via
        // the content endpoint.
        String id = manifestDoc.get("_id").toString();
        HttpResponse<String> resp = http.send(
                HttpRequest.newBuilder(URI.create(BASE_URL + "/brain/" + TENANT + "/documents/" + id + "/content"))
                        .header("Authorization", "Bearer " + auth.token())
                        .GET()
                        .build(),
                HttpResponse.BodyHandlers.ofString());
        assertThat(resp.statusCode())
                .as("record content fetch — body: %s", resp.body())
                .isEqualTo(200);
        String yaml = resp.body();
        assertThat(yaml).as("record content should be non-empty").isNotBlank();
        return (Map<String, Object>) new org.yaml.snakeyaml.Yaml().load(yaml);
    }
}
