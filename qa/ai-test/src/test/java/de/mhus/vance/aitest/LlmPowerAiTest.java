package de.mhus.vance.aitest;

import org.springframework.context.annotation.Primary;
import de.mhus.vance.aitest.support.AdminOnlyRoles;
import de.mhus.vance.shared.role.LocalPermissionProvider;
import de.mhus.vance.shared.role.RoleAssignmentService;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.mongodb.client.model.Filters;
import de.mhus.vance.api.insights.LlmPowerStatusDto;
import de.mhus.vance.api.thinkprocess.ThinkProcessStatus;
import de.mhus.vance.brain.ai.AiChat;
import de.mhus.vance.brain.ai.AiChatConfig;
import de.mhus.vance.brain.ai.AiChatOptions;
import de.mhus.vance.brain.ai.AiModelResolver;
import de.mhus.vance.brain.ai.AiModelService;
import de.mhus.vance.brain.ai.ChatBehaviorBuilder;
import de.mhus.vance.brain.ai.power.LlmPowerOffException;
import de.mhus.vance.shared.llmusage.CallAttribution;
import de.mhus.vance.shared.llmusage.LlmPowerService;
import de.mhus.vance.shared.permission.Action;
import de.mhus.vance.shared.session.SessionService;
import de.mhus.vance.shared.settings.SettingService;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import org.bson.Document;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.MethodOrderer;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestMethodOrder;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.test.context.TestPropertySource;

/**
 * The LLM power switch against the real default model: an admin switches the
 * tenant or a user off over the REST surface of the Insights tab, and the next
 * model call is refused before it reaches the provider — switched back on, the
 * same call is answered.
 *
 * <p>Real model, real settings, real REST; nothing in the chain is mocked,
 * because what can go wrong is the integration: the write path has to apply on
 * the server at once, the refusal has to win over the fallback chain, the user
 * has to be found through the session, and a refused session turn has to end
 * visibly instead of hanging.
 */
@Tag("llm")
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
@TestPropertySource(
        properties = "spring.autoconfigure.exclude=de.mhus.vance.aitest.support.AitestAllowAllPermissionConfig")
@Import(LlmPowerAiTest.AdminOnlyRolesConfig.class)
class LlmPowerAiTest extends AbstractAiTest {

    private static final String ADMIN_USER = "marvin.acme";

    /**
     * The suite-wide allow-all roles would let every user flip the switch, so
     * the 403 cases could never fail. This context runs with roles that give
     * {@link Action#ADMIN} to the tenant admin only.
     */
    @TestConfiguration
    static class AdminOnlyRolesConfig {
        @Bean
        @Primary
        LocalPermissionProvider adminOnlyForTenantAdmin(RoleAssignmentService assignments) {
            return new AdminOnlyRoles(assignments, ADMIN_USER);
        }
    }

    private static final String BASE = AitestPorts.HTTP + "";
    private static final String PROJECT = "power-e2e";
    private static final String SESSION_PROJECT = "instant-hole";
    private static final String QUESTION = "Reply with the single word: pong";
    /** The foot user of the ai-test profile. */
    private static final String FOOT_USER = "wile.coyote";

    private static final String OTHER_USER = "road.runner";

    @Autowired
    private AiModelService aiModelService;

    @Autowired
    private AiModelResolver aiModelResolver;

    @Autowired
    private SettingService settingService;

    @Autowired
    private SessionService sessionService;

    @Autowired
    private LlmPowerService powerService;

    private final HttpClient http =
            HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();
    private final tools.jackson.databind.ObjectMapper json =
            tools.jackson.databind.json.JsonMapper.builder().build();

    private BrainAuthClient admin;
    private BrainAuthClient footUser;

    @BeforeAll
    void mintAdmin() throws Exception {
        admin = new BrainAuthClient(BASE, TENANT, ADMIN_USER, "toon-boss");
        admin.mint();
        footUser = new BrainAuthClient(BASE, TENANT, FOOT_USER, "acme-rocket");
        footUser.mint();
    }

    @AfterEach
    void everythingBackOn() throws Exception {
        put("llm-power", true);
        put("llm-power/users/" + FOOT_USER, true);
        put("llm-power/users/" + OTHER_USER, true);
    }

    @Test
    @Order(1)
    void tenantOff_refusesTheNextCall_beforeTheWire_andOnAnswersAgain() throws Exception {
        assertThat(chat(null, null).ask(QUESTION)).isNotBlank();

        LlmPowerStatusDto off = put("llm-power", false);
        assertThat(off.isEnabled()).isFalse();
        assertThat(off.isEffectiveEnabled())
                .as("the writing server applies at once")
                .isFalse();
        assertThat(off.getNote()).contains("marvin.acme");

        long callsBefore = callsToday();
        assertThatThrownBy(() -> chat(null, null).ask(QUESTION))
                .satisfies(
                        e -> assertThat(causeOf(e, LlmPowerOffException.class)).isNotNull())
                .hasMessageContaining("switched off for this tenant");
        assertThat(callsToday())
                .as("a refused call never reached the provider and books nothing")
                .isEqualTo(callsBefore);

        put("llm-power", true);
        assertThat(chat(null, null).ask(QUESTION)).isNotBlank();
    }

    @Test
    @Order(2)
    void userOff_refusesThatUser_byNameAndThroughItsSession_andNobodyElse() throws Exception {
        put("llm-power/users/" + OTHER_USER, false);

        assertThatThrownBy(() -> chat(OTHER_USER, null).ask(QUESTION))
                .satisfies(
                        e -> assertThat(causeOf(e, LlmPowerOffException.class)).isNotNull())
                .hasMessageContaining("'" + OTHER_USER + "'");

        var session = sessionService.create(TENANT, OTHER_USER, PROJECT, "power-e2e", "default", "ai-test", null);
        assertThatThrownBy(() -> chat(null, session.getSessionId()).ask(QUESTION))
                .satisfies(
                        e -> assertThat(causeOf(e, LlmPowerOffException.class)).isNotNull());

        assertThat(chat(FOOT_USER, null).ask(QUESTION)).isNotBlank();
        assertThat(chat(null, null).ask(QUESTION))
                .as("a call without a user is only subject to the main switch")
                .isNotBlank();

        LlmPowerStatusDto status = get();
        assertThat(status.getUsers())
                .filteredOn(u -> OTHER_USER.equals(u.getUserId()))
                .singleElement()
                .satisfies(u -> {
                    assertThat(u.isEnabled()).isFalse();
                    assertThat(u.isEffectiveEnabled()).isFalse();
                    assertThat(u.getSince()).isNotNull();
                });
        assertThat(status.getVerifyAt()).isAfter(status.getServerTime());
        assertThat(Duration.between(status.getServerTime(), status.getVerifyAt()))
                .as("next full minute plus the grace")
                .isLessThanOrEqualTo(Duration.ofSeconds(62));
    }

    @Test
    @Order(3)
    void sessionTurn_ofASwitchedOffUser_endsWithAVisibleMessage_notAHangingTurn() throws Exception {
        String chatProcessId = connectAndCreateSession(SESSION_PROJECT);
        FootProcess.InputResult first = foot.chat(QUESTION);
        assertThat(first.ok()).as("first turn: %s", first.error()).isTrue();

        put("llm-power/users/" + FOOT_USER, false);
        foot.chat("And once more: " + QUESTION, Duration.ofSeconds(120));

        boolean visible = pollUntil(
                Duration.ofSeconds(60),
                () -> foot.tailOutput(200).stream().anyMatch(line -> line.contains("LLM access is switched off")));
        assertThat(visible)
                .as("the refusal must reach the client — foot output:%n%s", String.join("\n", foot.tailOutput(60)))
                .isTrue();

        Document process = findOne("think_processes", Filters.eq("_id", new org.bson.types.ObjectId(chatProcessId)));
        assertThat(process).isNotNull();
        assertThat(process.getString("status"))
                .as("the chat process must not stay RUNNING after the refused turn")
                .isNotEqualTo(ThinkProcessStatus.RUNNING.name());
        assertThat(powerService.load(TENANT).userOn(FOOT_USER)).isFalse();
    }

    @Test
    @Order(4)
    void switchedOffUser_cannotSwitchThemselvesBackOn_norReadTheState() throws Exception {
        put("llm-power/users/" + FOOT_USER, false);

        assertThat(send(footUser, "llm-power/users/" + FOOT_USER, "{\"enabled\":true}")
                        .statusCode())
                .as("a non-admin must not flip their own switch")
                .isEqualTo(403);
        assertThat(send(footUser, "llm-power", "{\"enabled\":true}").statusCode())
                .isEqualTo(403);
        assertThat(http.send(request(footUser, "llm-power").GET().build(), HttpResponse.BodyHandlers.ofString())
                        .statusCode())
                .isEqualTo(403);
        assertThat(powerService.load(TENANT).userOn(FOOT_USER))
                .as("the refused request changed nothing")
                .isFalse();
    }

    @Test
    @Order(5)
    void updateWithoutEnabled_isRejected_insteadOfSwitchingOff() throws Exception {
        HttpResponse<String> response = send(admin, "llm-power", "{}");

        assertThat(response.statusCode()).as("body: %s", response.body()).isEqualTo(400);
        assertThat(powerService.load(TENANT).tenantOn()).isTrue();
    }

    // ──────────────────── helpers ────────────────────

    /** A fresh chat on the tenant default for {@code userId} / {@code sessionId}. */
    private AiChat chat(@Nullable String userId, @Nullable String sessionId) {
        AiChatOptions options = AiChatOptions.builder()
                .tenantId(TENANT)
                .temperature(null)
                .maxTokens(2048)
                .build();
        return aiModelService.createChat(
                defaultConfig(),
                options,
                new CallAttribution(TENANT, PROJECT, sessionId, null, "arthur", null, userId));
    }

    private AiChatConfig defaultConfig() {
        return ChatBehaviorBuilder.resolveOne(null, TENANT, PROJECT, null, settingService, aiModelResolver);
    }

    /** Ledger rows of the test project — every attempt that reached a provider books one. */
    private long callsToday() {
        return mongo.getCollection("llm_usage_records")
                .countDocuments(Filters.and(Filters.eq("tenantId", TENANT), Filters.eq("projectId", PROJECT)));
    }

    private LlmPowerStatusDto get() throws Exception {
        HttpResponse<String> response =
                http.send(request("llm-power").GET().build(), HttpResponse.BodyHandlers.ofString());
        assertThat(response.statusCode())
                .as("GET llm-power — body: %s", response.body())
                .isEqualTo(200);
        return json.readValue(response.body(), LlmPowerStatusDto.class);
    }

    private LlmPowerStatusDto put(String path, boolean enabled) throws Exception {
        HttpResponse<String> response = send(admin, path, "{\"enabled\":" + enabled + "}");
        assertThat(response.statusCode())
                .as("PUT %s — body: %s", path, response.body())
                .isEqualTo(200);
        return json.readValue(response.body(), LlmPowerStatusDto.class);
    }

    /** A raw {@code PUT} as {@code who}, status unchecked. */
    private HttpResponse<String> send(BrainAuthClient who, String path, String body) throws Exception {
        return http.send(
                request(who, path)
                        .header("Content-Type", "application/json")
                        .PUT(HttpRequest.BodyPublishers.ofString(body))
                        .build(),
                HttpResponse.BodyHandlers.ofString());
    }

    private HttpRequest.Builder request(String path) throws Exception {
        return request(admin, path);
    }

    private HttpRequest.Builder request(BrainAuthClient who, String path) throws Exception {
        return HttpRequest.newBuilder(URI.create(BASE + "/brain/" + TENANT + "/" + path))
                .timeout(Duration.ofSeconds(15))
                .header("Authorization", "Bearer " + who.token());
    }

    private static <T extends Throwable> @Nullable T causeOf(Throwable error, Class<T> type) {
        for (Throwable t = error; t != null; t = t.getCause()) {
            if (type.isInstance(t)) {
                return type.cast(t);
            }
        }
        return null;
    }
}
