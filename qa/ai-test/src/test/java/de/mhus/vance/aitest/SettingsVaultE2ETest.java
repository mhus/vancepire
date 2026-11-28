package de.mhus.vance.aitest;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import de.mhus.vance.brain.VanceBrainApplication;
import de.mhus.vance.shared.settings.SecretAccessDeniedException;
import de.mhus.vance.toolpack.ToolInvocationContext;
import de.mhus.vance.toolpack.core.SecretResolver;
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
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;

/**
 * E2E for the <b>settings-backed vault</b> — the default provider when no
 * {@code vault.type} is configured. No LLM: reads go through the wired
 * {@link SecretResolver}, writes through MCP {@code tools/call}, so the
 * whole chain (resolver → VaultService → SettingsVaultProvider → SettingService)
 * runs for real.
 *
 * <p>The point of testing this end-to-end rather than only in unit tests is that
 * the failure modes live in the <em>seams</em>. Two of them bit already:
 *
 * <ul>
 *   <li>{@code VaultService} wrapped every {@code RuntimeException} into
 *       {@code VaultException}, and {@code SettingsSecretResolver} fails those
 *       closed to the empty string — so the named "re-type it to HIDDEN" denial
 *       silently became an opaque 401 on the {@code vault:} path only. A unit
 *       test on either class passes while the composition is broken.</li>
 *   <li>The gate only holds while the provider reads through the reference path.
 *       A slip to {@code getDecryptedPassword} would make
 *       {@code vault:ai.provider.…} readable again, and nothing below the seam
 *       would notice.</li>
 * </ul>
 *
 * <p>No {@code vault.*} setting is written anywhere in here — that absence is
 * the subject: it must select the settings vault instead of failing.
 */
@SpringBootTest(classes = VanceBrainApplication.class, webEnvironment = SpringBootTest.WebEnvironment.DEFINED_PORT)
@ActiveProfiles("aitest")
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@Tag("it")
class SettingsVaultE2ETest {

    private static final String TENANT = "acme";
    /** Tenant-admin: the MCP write path enforces per-target authorization. */
    private static final String USERNAME = "marvin.acme";

    private static final String PASSWORD = "toon-boss";
    private static final String PROJECT_ID = "giant-slingshot";
    private static final String BASE_URL = AitestPorts.HTTP;

    private final ObjectMapper json = JsonMapper.builder().build();
    private final HttpClient http =
            HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();
    private BrainAuthClient auth;
    private String mcpUrl;

    @org.springframework.beans.factory.annotation.Autowired
    private SecretResolver secrets;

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
        mcpUrl = BASE_URL + "/brain/" + TENANT + "/mcp?projectId=" + PROJECT_ID;
    }

    // ─────────────── happy path ───────────────

    @Test
    void vaultReference_resolvesAgainstAHiddenSetting_withoutAnyVaultConfigured() throws Exception {
        putSetting("e2e-happy-token", "HIDDEN", "s3cr3t-happy");

        assertThat(resolve("e2e-happy-token")).isEqualTo("GOT=[s3cr3t-happy]");
    }

    // ─────────────── non-happy paths ───────────────

    @Test
    void vaultReference_toAPasswordSetting_failsWithTheNamedDenial_notAnEmptySubstitution() throws Exception {
        // The regression test for the wrapping bug described in the class javadoc.
        // "Denied" must not be indistinguishable from "missing".
        putSetting("e2e-server-internal", "PASSWORD", "must-not-leak");

        assertThatThrownBy(() -> resolve("e2e-server-internal"))
                .isInstanceOf(SecretAccessDeniedException.class)
                .hasMessageContaining("HIDDEN")
                .hasMessageNotContaining("must-not-leak");
    }

    @Test
    void vaultReference_toAMissingKey_failsClosedWithoutInjecting() {
        // Genuinely absent → the fail-closed rule applies: nothing is substituted
        // and nothing is thrown.
        assertThat(resolve("e2e-does-not-exist")).isEqualTo("GOT=[]");
    }

    @Test
    void vaultReference_toAPlainStringSetting_doesNotResolve() throws Exception {
        // A STRING setting is not a secret. It must not become readable through the
        // secret channel just because the key matches.
        putSetting("e2e-plain", "STRING", "not-a-secret");

        assertThat(resolve("e2e-plain")).isEqualTo("GOT=[]");
    }

    // ─────────────── write path ───────────────

    @Test
    void vaultSecretSet_storesAHiddenSetting_thatAReferenceCanThenResolve() throws Exception {
        // Round-trip: a vault secret exists to be resolved by the very agents and
        // scripts that create it, so it is written HIDDEN and the same reference
        // resolves it afterwards. (A connector credential would be PASSWORD — the
        // type follows the use.)
        Map<String, Object> call =
                toolCall("vault_secret_set", "{\"key\":\"e2e-written\",\"value\":\"written-by-tool\"}");
        assertThat(call).as("tools/call should not error: %s", call).doesNotContainKey("error");

        assertThat(resolve("e2e-written")).isEqualTo("GOT=[written-by-tool]");
    }

    @Test
    void vaultSecretSet_toAReservedKey_isRefused() throws Exception {
        // W3: an agent must not be able to create an infrastructure credential it
        // could then read back through a reference, for this session and every
        // later one. Default deny-list is ai.provider.*,vault.*.
        Map<String, Object> call =
                toolCall("vault_secret_set", "{\"key\":\"ai.provider.default.apiKey\",\"value\":\"sk-agent-chosen\"}");

        assertThat(json.writeValueAsString(call))
                .as("must be refused, naming operator configuration — body: %s", call)
                .containsIgnoringCase("reserved for operator configuration");
    }

    @Test
    void vaultSecretSet_cannotOverwriteAnExistingPasswordSetting() throws Exception {
        // W1: the real credential must survive. Confidentiality would hold either
        // way (the agent reads back its own value), but the credential would be gone.
        putSetting("e2e-existing-password", "PASSWORD", "the-real-one");

        Map<String, Object> call =
                toolCall("vault_secret_set", "{\"key\":\"e2e-existing-password\",\"value\":\"agent-value\"}");

        assertThat(json.writeValueAsString(call))
                .as("must be refused — body: %s", call)
                .containsIgnoringCase("cannot be overwritten by an agent");
    }

    // ─────────────── helpers ───────────────

    private void putSetting(String key, String type, String value) throws Exception {
        String body = json.writeValueAsString(Map.of("value", value, "type", type));
        HttpResponse<String> response = http.send(
                HttpRequest.newBuilder(URI.create(
                                BASE_URL + "/brain/" + TENANT + "/admin/settings/project/" + PROJECT_ID + "/" + key))
                        .timeout(Duration.ofSeconds(20))
                        .header("Content-Type", "application/json")
                        .header("Authorization", "Bearer " + auth.token())
                        .PUT(HttpRequest.BodyPublishers.ofString(body))
                        .build(),
                HttpResponse.BodyHandlers.ofString());
        assertThat(response.statusCode())
                .as("seed %s setting should return 200 — body: %s", type, response.body())
                .isEqualTo(200);
    }

    /** Invokes a built-in tool through the MCP endpoint — no LLM in the loop. */
    @SuppressWarnings("unchecked")
    private Map<String, Object> toolCall(String tool, String argumentsJson) throws Exception {
        String body = "{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"tools/call\"," + "\"params\":{\"name\":\"" + tool
                + "\",\"arguments\":" + argumentsJson + "}}";
        HttpResponse<String> response = http.send(
                HttpRequest.newBuilder(URI.create(mcpUrl))
                        .timeout(Duration.ofSeconds(30))
                        .header("Content-Type", "application/json")
                        .header("Accept", "application/json, text/event-stream")
                        .header("Authorization", "Bearer " + auth.token())
                        .POST(HttpRequest.BodyPublishers.ofString(body))
                        .build(),
                HttpResponse.BodyHandlers.ofString());
        assertThat(response.statusCode())
                .as("tools/call transport should be 200 — body: %s", response.body())
                .isEqualTo(200);
        return json.readValue(response.body(), Map.class);
    }

    /** Substitutes a {@code vault:} reference the way a tool or script would. */
    private @Nullable String resolve(String key) {
        return secrets.substitute(
                "GOT=[{{secret:vault:" + key + "}}]",
                new ToolInvocationContext(TENANT, PROJECT_ID, null, null, USERNAME));
    }
}
