package de.mhus.vance.aitest;

import static org.assertj.core.api.Assertions.assertThat;

import com.mongodb.client.model.Filters;
import com.mongodb.client.model.Sorts;
import de.mhus.vance.brain.VanceBrainApplication;
import de.mhus.vance.brain.ford.Ford;
import de.mhus.vance.brain.skill.SkillSteerProcessor;
import de.mhus.vance.brain.thinkengine.ThinkEngineService;
import de.mhus.vance.shared.session.SessionService;
import de.mhus.vance.shared.thinkprocess.ThinkProcessDocument;
import de.mhus.vance.shared.thinkprocess.ThinkProcessService;
import de.mhus.vance.shared.user.UserService;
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

/**
 * Verifies the skill {@code action:} field end-to-end (deterministic, no
 * real LLM): activating a skill that carries an {@code action:} prompt
 * fires exactly one engine turn on the process — the prompt is appended to
 * the pending queue and a lane turn is scheduled — with no user chat input
 * of any kind. The scripted assistant reply must land as an ASSISTANT
 * chat-message, proving {@code SkillSteerProcessor.fireAction} drove the
 * full chain: appendPending → scheduleTurn → engine runTurn → model call →
 * persisted reply.
 *
 * <p>Uses the bundled {@code code-review} skill (RESOURCE tier, visible in
 * any scope) so the test also exercises that the shipped skill parses its
 * {@code action:} frontmatter. The chat process runs Ford with
 * {@code validation: false} pointing at the {@link ScriptedAiProvider}, the
 * same free-and-deterministic setup {@link VogonInlinePlanTest} uses.
 */
@SpringBootTest(
        classes = {VanceBrainApplication.class, ScriptedAiProvider.class},
        webEnvironment = SpringBootTest.WebEnvironment.DEFINED_PORT)
@ActiveProfiles("aitest")
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@Tag("it")
class SkillActionTurnE2ETest {

    private static final String TENANT = "acme";
    private static final String VANCE_SYSTEM_PROJECT = "_tenant";
    private static final String TEST_PROJECT = "instant-hole";
    private static final String USERNAME = "wile.coyote";

    private static final String MODEL_KEY = "chat";
    private static final String MODEL_FULL = "scripted:chat";
    private static final String ACTION_MARKER = "ACTION-TURN-RAN-OK";

    @Autowired private MongoTemplate mongo;
    @Autowired private de.mhus.vance.shared.settings.SettingService settingService;
    @Autowired private SessionService sessionService;
    @Autowired private UserService userService;
    @Autowired private ThinkProcessService thinkProcessService;
    @Autowired private ThinkEngineService thinkEngineService;
    @Autowired private SkillSteerProcessor skillSteerProcessor;

    @DynamicPropertySource
    static void mongoProperties(DynamicPropertyRegistry registry) {
        AbstractAiTest.wipeAiTestArtifacts();
        MongoFixture.start();
        registry.add("spring.mongodb.uri", MongoFixture::uri);
        registry.add("spring.mongodb.database", () -> MongoFixture.DATABASE);
    }

    @BeforeAll
    void setUp() {
        ScriptedAiProvider.resetReplies();
        // Dummy key so ChatBehaviorBuilder accepts the scripted provider config.
        settingService.setEncryptedPassword(
                TENANT, "project", VANCE_SYSTEM_PROJECT,
                "ai.provider.scripted.apiKey", "test-dummy-key");
    }

    @Test
    void activatingActionSkill_firesOneTurnWithoutUserInput() throws Exception {
        // Evergreen fallback so an extra format round-trip never starves;
        // the distinctive reply proves the action turn actually ran.
        ScriptedAiProvider.setDefaultReply(MODEL_KEY, "ok");
        ScriptedAiProvider.enqueueReply(MODEL_KEY, ACTION_MARKER);

        var user = userService.findByTenantAndName(TENANT, USERNAME).orElseThrow();
        var session = sessionService.create(
                TENANT, user.getId(), TEST_PROJECT,
                "skill-action-turn-test", "default", "ai-test", null);

        // Model + validation go straight onto engineParams — the raw
        // thinkProcessService.create bypasses RecipeResolver.applyDefaulting
        // (only the spawn tools apply a recipe), and ChatBehaviorBuilder
        // reads the model spec from process.getEngineParams(), not the recipe.
        Map<String, Object> engineParams = new LinkedHashMap<>();
        engineParams.put("model", MODEL_FULL);
        engineParams.put("validation", false);

        ThinkProcessDocument chat = thinkProcessService.create(
                TENANT, TEST_PROJECT, session.getSessionId(),
                "chat",
                Ford.NAME, Ford.VERSION,
                "Skill action chat", "Chat process for the skill-action E2E.",
                /*parentProcessId*/ null,
                engineParams,
                /*recipeName*/ null,
                /*promptOverride*/ null,
                /*promptOverrideAppend*/ null,
                /*promptMode*/ null,
                /*dataRelayCorrectionOverride*/ null,
                /*allowedToolsOverride*/ null,
                /*connectionProfile*/ null,
                /*defaultActiveSkills*/ List.of(),
                /*allowedSkillsOverride*/ null);

        thinkEngineService.start(chat);

        // Baseline: Ford emits no greeting, so before activation there is no
        // ASSISTANT message at all. The only trigger for the turn below is
        // the skill activation — never a user chat message.
        long assistantBefore = countAssistant(chat.getId());
        assertThat(assistantBefore)
                .as("Ford must not produce an assistant message on start")
                .isZero();

        ThinkProcessDocument fresh = thinkProcessService.findById(chat.getId()).orElseThrow();
        SkillSteerProcessor.ActivationResult result =
                skillSteerProcessor.activate(fresh, "code-review", /*oneShot*/ true);
        assertThat(result.newlyActivated())
                .as("code-review should activate fresh")
                .isTrue();
        assertThat(result.skill().action())
                .as("bundled code-review skill must carry an action: prompt")
                .isNotNull();

        // The action turn runs asynchronously on the process lane.
        boolean replied = pollUntil(Duration.ofSeconds(25), () -> {
            Document reply = mongo.getCollection("chat_messages")
                    .find(Filters.and(
                            Filters.eq("thinkProcessId", chat.getId()),
                            Filters.eq("role", "ASSISTANT")))
                    .sort(Sorts.descending("createdAt"))
                    .first();
            return reply != null
                    && reply.getString("content") != null
                    && reply.getString("content").contains(ACTION_MARKER);
        });
        assertThat(replied)
                .as("activating the action skill (no user input) must produce the "
                        + "scripted ASSISTANT reply '%s' within 25s", ACTION_MARKER)
                .isTrue();

        // And the injected action prompt must have reached the conversation
        // as a USER-role turn — proving fireAction's pending injection, not
        // just some stray assistant text.
        Document userTurn = mongo.getCollection("chat_messages")
                .find(Filters.and(
                        Filters.eq("thinkProcessId", chat.getId()),
                        Filters.eq("role", "USER")))
                .sort(Sorts.descending("createdAt"))
                .first();
        assertThat(userTurn)
                .as("the action: prompt should be injected as a USER turn")
                .isNotNull();
        assertThat(userTurn.getString("content"))
                .as("injected USER turn should carry the code-review action prompt")
                .contains("Review the current code changes");
    }

    private long countAssistant(String processId) {
        return mongo.getCollection("chat_messages")
                .countDocuments(Filters.and(
                        Filters.eq("thinkProcessId", processId),
                        Filters.eq("role", "ASSISTANT")));
    }

    private static boolean pollUntil(Duration timeout, BoolCheck check) throws Exception {
        long deadline = System.nanoTime() + timeout.toNanos();
        while (System.nanoTime() < deadline) {
            if (check.test()) return true;
            Thread.sleep(200);
        }
        return false;
    }

    @FunctionalInterface
    private interface BoolCheck { boolean test() throws Exception; }
}
