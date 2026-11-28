package de.mhus.vance.aitest;

import static org.assertj.core.api.Assertions.assertThat;

import de.mhus.vance.brain.VanceBrainApplication;
import de.mhus.vance.shared.project.ProjectService;
import de.mhus.vance.shared.projectgroup.ProjectGroupService;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.Map;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.AfterAll;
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
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;

/**
 * Deterministic (no-LLM) probe of archive and unarchive through the admin
 * REST.
 *
 * <ul>
 *   <li>Archiving a <b>suspended</b> project closes it. Suspend
 *       leaves the folder where it is, so archive is what removes it — and
 *       unarchive brings the project back with an empty one.</li>
 *   <li>Archive moves the project to the {@code archived} group and remembers
 *       where it came from; unarchive moves it back.</li>
 * </ul>
 *
 * <p>The cross-process race (a remote release outliving the archiving server's
 * timeout) needs two brains and stays with {@code ProjectLifecycleCloseTest}.
 */
@SpringBootTest(classes = VanceBrainApplication.class, webEnvironment = SpringBootTest.WebEnvironment.DEFINED_PORT)
@ActiveProfiles("aitest")
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@Tag("it")
class ProjectArchiveE2ETest {

    private static final String TENANT = "acme";
    private static final String ADMIN_USER = "marvin.acme";
    private static final String ADMIN_PASS = "toon-boss";
    private static final String GROUP = "arch-group";
    private static final String PROJECT = "arch-a";
    private static final String IDLE_PROJECT = "arch-idle";

    @Value("${server.port}")
    int serverPort;

    @Autowired
    private ProjectService projectService;

    @Autowired
    private ProjectGroupService projectGroupService;

    private final ObjectMapper json = JsonMapper.builder().build();
    private final HttpClient http =
            HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();

    private String baseUrl;
    private String jwt;

    @DynamicPropertySource
    static void mongoProperties(DynamicPropertyRegistry registry) {
        AbstractAiTest.wipeAiTestArtifacts();
        MongoFixture.start();
        registry.add("spring.mongodb.uri", MongoFixture::uri);
        registry.add("spring.mongodb.database", () -> MongoFixture.DATABASE);
    }

    @BeforeAll
    void setUp() throws Exception {
        baseUrl = "http://localhost:" + serverPort;
        jwt = new BrainAuthClient(baseUrl, TENANT, ADMIN_USER, ADMIN_PASS).mint();
        if (!projectGroupService.existsByTenantAndName(TENANT, GROUP)) {
            projectGroupService.create(TENANT, GROUP, "archive probe");
        }
    }

    @AfterAll
    void cleanUp() throws Exception {
        // Leave them CLOSED.
        for (String name : new String[] {PROJECT, IDLE_PROJECT}) {
            projectService.findByTenantAndName(TENANT, name).ifPresent(p -> {
                if (!"CLOSED".equals(p.getStatus().name())) {
                    try {
                        send("DELETE", "/admin/projects/" + name, null);
                    } catch (Exception e) {
                        throw new IllegalStateException(e);
                    }
                }
            });
        }
        if (projectGroupService.existsByTenantAndName(TENANT, GROUP)) {
            projectGroupService.delete(TENANT, GROUP);
        }
    }

    @Test
    void archiveClosesTheProject_andUnarchiveBringsItBack() throws Exception {
        HttpResponse<String> created =
                send("POST", "/admin/projects", Map.of("name", PROJECT, "projectGroupId", GROUP));
        assertThat(created.statusCode()).as("create: %s", created.body()).isEqualTo(201);

        HttpResponse<String> suspended = send("POST", "/admin/projects/" + PROJECT + "/suspend", null);
        assertThat(suspended.statusCode()).as("suspend: %s", suspended.body()).isEqualTo(200);
        // Archive.
        HttpResponse<String> archived = send("DELETE", "/admin/projects/" + PROJECT, null);
        assertThat(archived.statusCode()).as("archive: %s", archived.body()).isEqualTo(200);
        Map<String, Object> closed = parse(archived.body());
        assertThat(closed)
                .containsEntry("status", "CLOSED")
                .containsEntry("projectGroupId", ProjectGroupService.ARCHIVED_GROUP_NAME)
                .containsEntry("archivedFromGroupId", GROUP);

        // Unarchive brings it back into its group.
        HttpResponse<String> reopened = send("POST", "/admin/projects/" + PROJECT + "/unarchive", null);
        assertThat(reopened.statusCode()).as("unarchive: %s", reopened.body()).isEqualTo(200);
        Map<String, Object> back = parse(reopened.body());
        assertThat(back.get("status")).isNotEqualTo("CLOSED");
        assertThat(back).containsEntry("projectGroupId", GROUP);
    }

    @Test
    void idleEndpoint_reportsDesiredAndActualState_andResumeWakesIt() throws Exception {
        HttpResponse<String> created =
                send("POST", "/admin/projects", Map.of("name", IDLE_PROJECT, "projectGroupId", GROUP));
        assertThat(created.statusCode()).as("create: %s", created.body()).isEqualTo(201);
        assertThat(parse(created.body())).containsEntry("status", "RUNNING").containsEntry("actualState", "RUNNING");

        HttpResponse<String> idle = send("POST", "/admin/projects/" + IDLE_PROJECT + "/idle", null);
        assertThat(idle.statusCode()).as("idle: %s", idle.body()).isEqualTo(200);
        assertThat(parse(idle.body()))
                .as("the system stopped it: desired IDLE, and no server runs it")
                .containsEntry("status", "IDLE")
                .containsEntry("actualState", "STOPPED");

        HttpResponse<String> resumed = send("POST", "/admin/projects/" + IDLE_PROJECT + "/resume", null);
        assertThat(resumed.statusCode()).as("resume: %s", resumed.body()).isEqualTo(200);
        assertThat(parse(resumed.body())).containsEntry("status", "RUNNING").containsEntry("actualState", "RUNNING");
    }

    // ─── helpers ────────────────────────────────────────────────────────────

    private HttpResponse<String> send(String method, String path, @Nullable Map<String, ?> body) throws Exception {
        HttpRequest.Builder b = HttpRequest.newBuilder(URI.create(baseUrl + "/brain/" + TENANT + path))
                .timeout(Duration.ofSeconds(60))
                .header("Authorization", "Bearer " + jwt)
                .header("Content-Type", "application/json");
        HttpRequest.BodyPublisher publisher = body == null
                ? HttpRequest.BodyPublishers.noBody()
                : HttpRequest.BodyPublishers.ofString(json.writeValueAsString(body));
        return http.send(b.method(method, publisher).build(), HttpResponse.BodyHandlers.ofString());
    }

    @SuppressWarnings("unchecked")
    private Map<String, Object> parse(String body) {
        return json.readValue(body, Map.class);
    }
}
