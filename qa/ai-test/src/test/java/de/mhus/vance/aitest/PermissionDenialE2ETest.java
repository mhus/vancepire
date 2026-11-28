package de.mhus.vance.aitest;

import static org.assertj.core.api.Assertions.assertThat;

import de.mhus.vance.brain.VanceBrainApplication;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.Map;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.TestPropertySource;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;

/**
 * Deterministic (no-LLM) probe that REST authorization actually denies —
 * closing a real E2E gap: the whole ai-test suite runs with <b>allow-all</b>
 * roles ({@code AitestAllowAllPermissionConfig}), so no other test ever
 * exercises a 403. The full inbound chain (filter →
 * {@code SecurityContextFactory} → {@code PermissionService.enforce} →
 * {@code PermissionDeniedException} → {@code PermissionExceptionAdvice}) is
 * validated here end-to-end.
 *
 * <p>This test excludes the allow-all roles <b>for this context only</b>
 * (via {@code spring.autoconfigure.exclude}), so the stored roles count, as
 * the Acme bootstrap seeds them: {@code marvin.acme} is TENANT_ADMIN,
 * everybody else holds USER plus their project memberships.
 *
 * <ul>
 *   <li>non-admin {@code wile.coyote} → {@code POST /admin/ai-models/refresh}
 *       (tenant configuration, TENANT_ADMIN) → <b>403</b>
 *       {@code permission_denied} / {@code action=ADMIN};</li>
 *   <li>admin {@code marvin.acme} → same call → <b>2xx</b> (positive control);</li>
 *   <li>{@code GET /me} reports the seeded roles;</li>
 *   <li>no bearer token → <b>401</b>.</li>
 * </ul>
 */
@SpringBootTest(classes = VanceBrainApplication.class, webEnvironment = SpringBootTest.WebEnvironment.DEFINED_PORT)
@ActiveProfiles("aitest")
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@TestPropertySource(
        properties = "spring.autoconfigure.exclude=de.mhus.vance.aitest.support.AitestAllowAllPermissionConfig")
@Tag("it")
class PermissionDenialE2ETest {

    private static final String TENANT = "acme";
    private static final String ADMIN_USER = "marvin.acme";
    private static final String ADMIN_PASS = "toon-boss";
    private static final String NON_ADMIN_USER = "wile.coyote";
    private static final String NON_ADMIN_PASS = "acme-rocket";

    @Value("${server.port}")
    int serverPort;

    private final ObjectMapper json = JsonMapper.builder().build();
    private final HttpClient http =
            HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();

    private String baseUrl;

    @DynamicPropertySource
    static void mongoProperties(DynamicPropertyRegistry registry) {
        AbstractAiTest.wipeAiTestArtifacts();
        MongoFixture.start();
        registry.add("spring.mongodb.uri", MongoFixture::uri);
        registry.add("spring.mongodb.database", () -> MongoFixture.DATABASE);
    }

    @BeforeAll
    void setUp() {
        baseUrl = "http://localhost:" + serverPort;
    }

    @Test
    void nonAdmin_adminEndpoint_isForbidden() throws Exception {
        String jwt = new BrainAuthClient(baseUrl, TENANT, NON_ADMIN_USER, NON_ADMIN_PASS).mint();
        HttpResponse<String> r = refresh(jwt);

        assertThat(r.statusCode())
                .as("a non-admin must be denied the ADMIN-scoped model-refresh: %s", r.body())
                .isEqualTo(403);
        Map<String, Object> body = parse(r.body());
        assertThat(body).containsEntry("error", "permission_denied");
        assertThat(body).containsEntry("action", "ADMIN");
    }

    @Test
    void admin_adminEndpoint_succeeds() throws Exception {
        String jwt = new BrainAuthClient(baseUrl, TENANT, ADMIN_USER, ADMIN_PASS).mint();
        HttpResponse<String> r = refresh(jwt);

        assertThat(r.statusCode())
                .as("the tenant admin must pass the ADMIN check (positive control): %s", r.body())
                .isBetween(200, 299);
    }

    @Test
    void me_reportsTheSeededRoles() throws Exception {
        String adminJwt = new BrainAuthClient(baseUrl, TENANT, ADMIN_USER, ADMIN_PASS).mint();
        String userJwt = new BrainAuthClient(baseUrl, TENANT, NON_ADMIN_USER, NON_ADMIN_PASS).mint();

        assertThat(parse(me(adminJwt, null).body())).containsEntry("tenantRole", "TENANT_ADMIN");
        Map<String, Object> mine = parse(me(userJwt, "instant-hole").body());
        assertThat(mine).containsEntry("tenantRole", "USER");
        // wile holds MEMBER on instant-hole.
        assertThat(mine).containsEntry("project", "instant-hole").containsEntry("projectRole", "MEMBER");
    }

    @Test
    void noBearer_isUnauthorized() throws Exception {
        HttpResponse<String> r = refresh(/*jwt*/ null);
        assertThat(r.statusCode())
                .as("no bearer token must be rejected before enforcement")
                .isEqualTo(401);
    }

    private HttpResponse<String> refresh(@Nullable String jwt) throws Exception {
        HttpRequest.Builder b = HttpRequest.newBuilder(
                        URI.create(baseUrl + "/brain/" + TENANT + "/admin/ai-models/refresh"))
                .timeout(Duration.ofSeconds(30))
                .POST(HttpRequest.BodyPublishers.noBody());
        if (jwt != null) {
            b.header("Authorization", "Bearer " + jwt);
        }
        return http.send(b.build(), HttpResponse.BodyHandlers.ofString());
    }

    private HttpResponse<String> me(String jwt, @Nullable String project) throws Exception {
        String query = project == null ? "" : "?project=" + project;
        HttpRequest request = HttpRequest.newBuilder(URI.create(baseUrl + "/brain/" + TENANT + "/me" + query))
                .timeout(Duration.ofSeconds(30))
                .header("Authorization", "Bearer " + jwt)
                .GET()
                .build();
        return http.send(request, HttpResponse.BodyHandlers.ofString());
    }

    @SuppressWarnings("unchecked")
    private Map<String, Object> parse(String body) {
        return json.readValue(body, Map.class);
    }
}
