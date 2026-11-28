package de.mhus.vance.aitest;

import static org.assertj.core.api.Assertions.assertThat;

import com.mongodb.client.model.Filters;
import de.mhus.vance.brain.VanceBrainApplication;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.Map;
import org.bson.Document;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.data.mongodb.core.MongoTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;

/**
 * Deterministic (no-LLM) end-to-end coverage of the password-security wiring
 * through the real REST stack. Boots brain standalone (no foot subprocess),
 * uses the suite's allow-all {@code PermissionResolver} so {@code marvin.acme}
 * passes the admin gate, and drives the three surfaces the feature added —
 * emphasis on the <b>failure</b> paths, not just the happy path:
 *
 * <ul>
 *   <li><b>Admin policy enforcement</b> — {@code POST /admin/users} and
 *       {@code PUT /admin/users/{name}/password} reject too-short and
 *       common passwords with 400, accept a strong one.</li>
 *   <li><b>Self-service change</b> — {@code PUT /profile/password} rejects a
 *       wrong current password and a policy-violating new one (both 400),
 *       accepts a valid change, after which the new password logs in and the
 *       old one does not.</li>
 *   <li><b>Brute-force lockout</b> — repeated wrong passwords increment the
 *       counter, a success resets it, crossing the threshold locks the account
 *       (a subsequent <em>correct</em> password is refused), and an admin
 *       password reset clears the lock.</li>
 * </ul>
 *
 * <p>Password constants are all ≥10 chars, ASCII (&lt;72 bytes) and absent from
 * the bundled common-password blocklist, so they satisfy the policy; the
 * rejected samples are intentionally short or common.
 */
@SpringBootTest(
        classes = VanceBrainApplication.class,
        webEnvironment = SpringBootTest.WebEnvironment.DEFINED_PORT)
@ActiveProfiles("aitest")
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@Tag("it")
class PasswordPolicyLockoutE2ETest {

    private static final String TENANT = "acme";
    private static final String ADMIN_USER = "marvin.acme";
    private static final String ADMIN_PASS = "toon-boss";

    // Policy-compliant sample passwords (≥10 chars, uncommon, ASCII).
    private static final String STRONG_A = "Zephyr-Mint-42-Loom";
    private static final String STRONG_B = "Basalt-River-88-Quill";
    private static final String SELF_OLD = "Cobalt-Ivy-71-Maple";
    private static final String SELF_NEW = "Marble-Fern-59-Drift";
    private static final String LOCK_PASS = "Lantern-Sage-33-Brook";
    private static final String LOCK_RESET = "Harbor-Flint-27-Vale";

    @Value("${server.port}")
    int serverPort;

    @Autowired
    MongoTemplate mongo;

    private final ObjectMapper json = JsonMapper.builder().build();
    private final HttpClient http = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(5))
            .build();

    private String baseUrl;
    private String adminToken;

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
        adminToken = new BrainAuthClient(baseUrl, TENANT, ADMIN_USER, ADMIN_PASS).mint();
    }

    // ──────────────────── admin policy enforcement ────────────────────

    @Test
    void adminCreateAndSetPassword_enforcePolicy() throws Exception {
        String name = "pwpolicy-admin-" + System.currentTimeMillis();

        // Create with a too-short password → 400.
        assertThat(createUser(name, "abc").statusCode())
                .as("create with 3-char password must be rejected")
                .isEqualTo(400);
        // Create with a common (but long enough) password → 400.
        assertThat(createUser(name, "password123").statusCode())
                .as("create with a common password must be rejected")
                .isEqualTo(400);
        // Create with a strong password → 201.
        assertThat(createUser(name, STRONG_A).statusCode())
                .as("create with a strong password must succeed")
                .isEqualTo(201);

        // Admin reset: short → 400, strong → 204.
        assertThat(setPassword(name, "short").statusCode())
                .as("admin set-password with a short value must be rejected")
                .isEqualTo(400);
        assertThat(setPassword(name, STRONG_B).statusCode())
                .as("admin set-password with a strong value must succeed")
                .isEqualTo(204);

        // Proof the accepted password actually works.
        assertThat(loginStatus(name, STRONG_B)).isEqualTo(200);
    }

    @Test
    void adminCreate_passwordlessAccount_isAllowedButCannotLogin() throws Exception {
        String name = "pwpolicy-nopass-" + System.currentTimeMillis();
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("name", name);
        // No password field → passwordless account.
        HttpResponse<String> r = adminPost("/admin/users", body);
        assertThat(r.statusCode()).as("passwordless create must be allowed: %s", r.body())
                .isEqualTo(201);
        // A passwordless account is refused at login (no hash).
        assertThat(loginStatus(name, "anything-goes-here")).isEqualTo(401);
    }

    // ──────────────────── self-service change ────────────────────

    @Test
    void selfServiceChangePassword_verifiesCurrentAndPolicy() throws Exception {
        String name = "pwpolicy-self-" + System.currentTimeMillis();
        assertThat(createUser(name, SELF_OLD).statusCode()).isEqualTo(201);
        String userToken = new BrainAuthClient(baseUrl, TENANT, name, SELF_OLD).mint();

        // Wrong current password → 400.
        assertThat(changePassword(userToken, "definitely-wrong-01", SELF_NEW).statusCode())
                .as("wrong current password must be rejected")
                .isEqualTo(400);
        // Correct current but policy-violating new → 400.
        assertThat(changePassword(userToken, SELF_OLD, "short").statusCode())
                .as("policy-violating new password must be rejected")
                .isEqualTo(400);
        // Old password must still work after the two rejected attempts.
        assertThat(loginStatus(name, SELF_OLD)).as("old password still valid").isEqualTo(200);

        // Valid change → 204.
        assertThat(changePassword(userToken, SELF_OLD, SELF_NEW).statusCode())
                .as("valid self-service change must succeed")
                .isEqualTo(204);
        // New password logs in; old one is now rejected.
        assertThat(loginStatus(name, SELF_NEW)).as("new password valid").isEqualTo(200);
        assertThat(loginStatus(name, SELF_OLD)).as("old password invalidated").isEqualTo(401);
    }

    // ──────────────────── brute-force lockout ────────────────────

    @Test
    void failedLogins_incrementThenResetOnSuccess() throws Exception {
        String name = "pwpolicy-count-" + System.currentTimeMillis();
        assertThat(createUser(name, LOCK_PASS).statusCode()).isEqualTo(201);

        // Two wrong attempts — below the lockout threshold.
        assertThat(loginStatus(name, "wrong-attempt-1x")).isEqualTo(401);
        assertThat(loginStatus(name, "wrong-attempt-2x")).isEqualTo(401);
        Document afterTwo = userDoc(name);
        assertThat(afterTwo.getInteger("failedLoginAttempts", 0))
                .as("counter increments on each miss").isEqualTo(2);
        assertThat(afterTwo.get("lockedUntil")).as("not locked below threshold").isNull();

        // A correct login clears the counter.
        assertThat(loginStatus(name, LOCK_PASS)).isEqualTo(200);
        Document afterSuccess = userDoc(name);
        assertThat(afterSuccess.getInteger("failedLoginAttempts", 0))
                .as("success resets the failure counter").isZero();
        assertThat(afterSuccess.get("lockedUntil")).isNull();
    }

    @Test
    void thresholdFailures_lockAccount_evenForCorrectPassword_thenAdminResetClears()
            throws Exception {
        String name = "pwpolicy-lock-" + System.currentTimeMillis();
        assertThat(createUser(name, LOCK_PASS).statusCode()).isEqualTo(201);

        // Five consecutive misses trip the lockout on the fifth.
        for (int i = 1; i <= 5; i++) {
            assertThat(loginStatus(name, "bad-guess-000" + i))
                    .as("wrong-password attempt %d is 401", i).isEqualTo(401);
        }
        Document locked = userDoc(name);
        assertThat(locked.get("lockedUntil"))
                .as("account is locked after 5 misses").isNotNull();

        // The correct password is now refused while locked.
        assertThat(loginStatus(name, LOCK_PASS))
                .as("correct password is refused while locked").isEqualTo(401);

        // An admin password reset clears the lockout.
        assertThat(setPassword(name, LOCK_RESET).statusCode()).isEqualTo(204);
        Document afterReset = userDoc(name);
        assertThat(afterReset.get("lockedUntil"))
                .as("admin reset clears the lock").isNull();

        // Login with the freshly set password succeeds.
        assertThat(loginStatus(name, LOCK_RESET))
                .as("login works again after reset").isEqualTo(200);
    }

    // ──────────────────── REST + Mongo helpers ────────────────────

    /** POST /admin/users with a name + password. Returns the raw response. */
    private HttpResponse<String> createUser(String name, String password) throws Exception {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("name", name);
        body.put("password", password);
        return adminPost("/admin/users", body);
    }

    /** PUT /admin/users/{name}/password. Returns the raw response. */
    private HttpResponse<String> setPassword(String name, String password) throws Exception {
        return adminPut("/admin/users/" + name + "/password", Map.of("password", password));
    }

    /** PUT /profile/password as the given user. Returns the raw response. */
    private HttpResponse<String> changePassword(
            String userToken, String current, String next) throws Exception {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("currentPassword", current);
        body.put("newPassword", next);
        HttpResponse<String> r = send(HttpRequest.newBuilder(URI.create(
                        baseUrl + "/brain/" + TENANT + "/profile/password"))
                .header("Content-Type", "application/json")
                .header("Authorization", "Bearer " + userToken)
                .PUT(HttpRequest.BodyPublishers.ofString(json.writeValueAsString(body))));
        return r;
    }

    /** Attempts a password login; returns just the HTTP status code. */
    private int loginStatus(String user, String password) throws Exception {
        HttpResponse<String> r = send(HttpRequest.newBuilder(URI.create(
                        baseUrl + "/brain/" + TENANT + "/access/" + user))
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(
                        json.writeValueAsString(Map.of("password", password)))));
        return r.statusCode();
    }

    private HttpResponse<String> adminPost(String path, Map<String, Object> body) throws Exception {
        return send(HttpRequest.newBuilder(URI.create(baseUrl + "/brain/" + TENANT + path))
                .header("Content-Type", "application/json")
                .header("Authorization", "Bearer " + adminToken)
                .POST(HttpRequest.BodyPublishers.ofString(json.writeValueAsString(body))));
    }

    private HttpResponse<String> adminPut(String path, Map<String, Object> body) throws Exception {
        return send(HttpRequest.newBuilder(URI.create(baseUrl + "/brain/" + TENANT + path))
                .header("Content-Type", "application/json")
                .header("Authorization", "Bearer " + adminToken)
                .PUT(HttpRequest.BodyPublishers.ofString(json.writeValueAsString(body))));
    }

    private HttpResponse<String> send(HttpRequest.Builder b) throws Exception {
        return http.send(b.timeout(Duration.ofSeconds(30)).build(),
                HttpResponse.BodyHandlers.ofString());
    }

    /** Reads the user row straight from Mongo to assert lockout state. */
    private Document userDoc(String name) {
        Document doc = mongo.getCollection("users")
                .find(Filters.and(Filters.eq("tenantId", TENANT), Filters.eq("name", name)))
                .first();
        assertThat(doc).as("user row '%s' must exist", name).isNotNull();
        return doc;
    }
}
