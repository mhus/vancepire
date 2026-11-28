package de.mhus.vance.aitest;

import static org.assertj.core.api.Assertions.assertThat;

import de.mhus.vance.api.projects.WorkspaceNodeType;
import de.mhus.vance.api.projects.WorkspaceTreeNodeDto;
import de.mhus.vance.brain.VanceBrainApplication;
import de.mhus.vance.brain.tools.runner.RunnerWork;
import de.mhus.vance.shared.keystore.KeyService;
import de.mhus.vance.shared.project.ProjectService;
import de.mhus.vance.toolpack.ToolInvocationContext;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import tools.jackson.databind.json.JsonMapper;

/**
 * The web UI's file browser over a real runner: {@code GET …/projects/{project}/workspace/tree} and
 * {@code …/file} against the in-process runner the brain uses as its central fallback. No LLM.
 * The RootDir is made and filled through the brain's own runner client — the same path the agent
 * tools take.
 */
@SpringBootTest(classes = VanceBrainApplication.class, webEnvironment = SpringBootTest.WebEnvironment.DEFINED_PORT)
@ActiveProfiles("aitest")
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@Tag("it")
class RunnerFilesE2ETest {

    private static final String TENANT = "acme";
    private static final String USERNAME = "marvin.acme";
    private static final String PASSWORD = "toon-boss";
    private static final String PROJECT = "runner-files-probe";

    @Value("${server.port}")
    int serverPort;

    @Autowired
    private RunnerWork runner;

    @Autowired
    private KeyService keyService;

    @Autowired
    private ProjectService projectService;

    private final tools.jackson.databind.ObjectMapper json =
            JsonMapper.builder().build();
    private final HttpClient http =
            HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();

    private String base;
    private String jwt;
    private String dirName;

    @DynamicPropertySource
    static void mongoProperties(DynamicPropertyRegistry registry) {
        MongoFixture.start();
        registry.add("spring.mongodb.uri", MongoFixture::uri);
        registry.add("spring.mongodb.database", () -> MongoFixture.DATABASE);
        InProcessRunner.configure(registry);
    }

    @BeforeAll
    void setUp() throws Exception {
        InProcessRunner.trust(keyService);
        base = "http://localhost:" + serverPort;
        jwt = new BrainAuthClient(base, TENANT, USERNAME, PASSWORD).mint();
        if (projectService.findByTenantAndName(TENANT, PROJECT).isEmpty()) {
            projectService.create(TENANT, PROJECT, "runner file browser probe", null, List.of());
        }
        ToolInvocationContext ctx = new ToolInvocationContext(TENANT, PROJECT, null, null, USERNAME);
        dirName = (String) runner.call(
                        ctx, "root.create", Map.of("type", "temp", "creatorProcessId", "p-files", "label", "browse"))
                .get("dirName");
        runner.call(ctx, "file.write", Map.of("dirName", dirName, "path", "src/a.txt", "content", "hello"));
        runner.callBinary(
                ctx, "file.put", Map.of("dirName", dirName, "path", "blob.bin"), new byte[] {0, 1, (byte) 0xff});
    }

    @Test
    void theTree_listsTheRootDirs_thenOneLevelAtATime() throws Exception {
        WorkspaceTreeNodeDto root = tree(null);
        assertThat(root.getChildren()).extracting(WorkspaceTreeNodeDto::getPath).contains(dirName);

        WorkspaceTreeNodeDto dir = tree(dirName);
        assertThat(dir.getChildren()).extracting(WorkspaceTreeNodeDto::getName).containsExactly("blob.bin", "src");
        assertThat(dir.getChildren().get(1).getType()).isEqualTo(WorkspaceNodeType.DIR);

        WorkspaceTreeNodeDto src = tree(dirName + "/src");
        assertThat(src.getChildren()).hasSize(1);
        assertThat(src.getChildren().get(0).getPath()).isEqualTo(dirName + "/src/a.txt");
        assertThat(src.getChildren().get(0).getSize()).isEqualTo(5L);
    }

    @Test
    void aFile_isServedWithItsBytes_binaryIncluded() throws Exception {
        assertThat(get("/file?path=" + enc(dirName + "/src/a.txt")).body())
                .isEqualTo("hello".getBytes(StandardCharsets.UTF_8));
        assertThat(get("/file?path=" + enc(dirName + "/blob.bin")).body()).containsExactly(0, 1, (byte) 0xff);
    }

    @Test
    void anUnknownFile_is404() throws Exception {
        assertThat(get("/file?path=" + enc(dirName + "/nope.txt")).statusCode()).isEqualTo(404);
        assertThat(get("/file?path=" + enc("no-such-dir/x.txt")).statusCode()).isEqualTo(404);
    }

    private WorkspaceTreeNodeDto tree(String path) throws Exception {
        HttpResponse<byte[]> response = get("/tree" + (path == null ? "" : "?path=" + enc(path)));
        assertThat(response.statusCode())
                .as(new String(response.body(), StandardCharsets.UTF_8))
                .isEqualTo(200);
        return json.readValue(response.body(), WorkspaceTreeNodeDto.class);
    }

    private HttpResponse<byte[]> get(String suffix) throws Exception {
        HttpRequest request = HttpRequest.newBuilder(
                        URI.create(base + "/brain/" + TENANT + "/projects/" + PROJECT + "/workspace" + suffix))
                .timeout(Duration.ofSeconds(30))
                .header("Authorization", "Bearer " + jwt)
                .GET()
                .build();
        return http.send(request, HttpResponse.BodyHandlers.ofByteArray());
    }

    private static String enc(String value) {
        return java.net.URLEncoder.encode(value, StandardCharsets.UTF_8);
    }
}
