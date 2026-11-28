package de.mhus.vance.aitest;

import static org.assertj.core.api.Assertions.assertThat;

import com.mongodb.client.model.Filters;
import de.mhus.vance.brain.VanceBrainApplication;
import de.mhus.vance.shared.permission.WriteActor;
import java.time.Duration;
import java.util.List;
import org.bson.Document;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.jspecify.annotations.Nullable;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.data.mongodb.core.MongoTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

/**
 * End-to-end (real foot subprocess ↔ in-process brain, no LLM) coverage of the
 * <b>prompt-macro</b> skill shape: {@code lifecycle: shot} plus declared
 * {@code arguments:}.
 *
 * <p>Choreography — one {@code /skill <name> <args>} from the real CLI:
 * <ol>
 *   <li>Foot ships the trailing text as {@code ProcessSkillRequest.args} and
 *       sends <b>no</b> follow-up chat message of its own.</li>
 *   <li>The brain renders the skill body (its turn-prompt, since a shot skill
 *       never registers) through Pebble with {@code args} bound, and injects it
 *       as one USER turn.</li>
 *   <li>The skill does <b>not</b> land in {@code activeSkills} — the macro left
 *       nothing behind.</li>
 * </ol>
 *
 * <p>Guards the wire contract that used to be client-owned: previously each
 * client decided what to do with the trailing text (foot sent an extra steer
 * message, the web UI dropped it silently). Determinism: the {@code arthur}
 * chat recipe points at the {@link ScriptedAiProvider}, so no real model runs.
 */
@SpringBootTest(
        classes = {VanceBrainApplication.class, ScriptedAiProvider.class},
        webEnvironment = SpringBootTest.WebEnvironment.DEFINED_PORT)
@ActiveProfiles("aitest")
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@Tag("it")
class SkillPromptMacroFootE2ETest {

    private static final String TENANT = "acme";
    private static final String VANCE_SYSTEM_PROJECT = "_tenant";
    private static final String PROJECT = "instant-hole";
    private static final String CHAT_PROCESS_NAME = "chat";
    private static final String MODEL_KEY = "chat";
    private static final String SKILL = "scope-macro";

    private final FootProcess foot = new FootProcess();

    @Autowired private MongoTemplate mongo;
    @Autowired private de.mhus.vance.shared.document.DocumentService documentService;
    @Autowired private de.mhus.vance.shared.settings.SettingService settingService;

    private String chatId;

    @DynamicPropertySource
    static void mongoProperties(DynamicPropertyRegistry registry) {
        AbstractAiTest.wipeAiTestArtifacts();
        MongoFixture.start();
        registry.add("spring.mongodb.uri", MongoFixture::uri);
        registry.add("spring.mongodb.database", () -> MongoFixture.DATABASE);
    }

    @BeforeAll
    void setUp() throws Exception {
        ScriptedAiProvider.resetReplies();
        ScriptedAiProvider.setDefaultReply(MODEL_KEY, "ok");
        settingService.setEncryptedPassword(
                TENANT, "project", VANCE_SYSTEM_PROJECT,
                "ai.provider.scripted.apiKey", "test-dummy-key");
        documentService.createText(
                TENANT, VANCE_SYSTEM_PROJECT, "_vance/recipes/arthur.yaml",
                /*title*/ null, /*tags*/ null,
                """
                name: arthur
                description: Scripted chat for the skill prompt-macro E2E.
                engine: arthur
                params:
                  model: scripted:chat
                  validation: false
                """,
                /*createdBy*/ null, WriteActor.SYSTEM);

        // A prompt macro: no action:, so the body is the turn-prompt, and a
        // declared argument places the caller's text inside it.
        documentService.createText(
                TENANT, VANCE_SYSTEM_PROJECT, "_vance/skills/" + SKILL + "/SKILL.md",
                /*title*/ null, /*tags*/ null,
                """
                ---
                title: Scope Macro
                description: Fire a scoped one-off prompt
                version: 1.0.0
                lifecycle: shot
                arguments:
                  - name: scope
                    type: string
                    required: true
                ---
                Inspect MACRO-SCOPE={{ args.scope }} and report back.
                """,
                /*createdBy*/ null, WriteActor.SYSTEM);

        foot.start("foot-application-aitest.yaml");
        assertThat(foot.waitForHealth(Duration.ofSeconds(60)))
                .as("foot should expose /debug/health within 60s")
                .isTrue();
        assertThat(foot.command("/connect").matched()).as("/connect should match").isTrue();
        assertThat(pollUntil(Duration.ofSeconds(30),
                () -> Boolean.TRUE.equals(foot.state().get("connectionOpen"))))
                .as("WebSocket should reach connectionOpen=true").isTrue();
        assertThat(foot.command("/session-create " + PROJECT).matched())
                .as("/session-create should match").isTrue();

        Document chat = pollForOne("think_processes",
                Filters.and(Filters.eq("tenantId", TENANT), Filters.eq("name", CHAT_PROCESS_NAME)),
                Duration.ofSeconds(15));
        assertThat(chat).as("chat process should appear after /session-create").isNotNull();
        chatId = chat.getObjectId("_id").toHexString();
    }

    @AfterAll
    void tearDown() {
        foot.stop();
    }

    @Test
    void shotSkillWithArgs_firesRenderedBodyAsOneTurn_andStaysInactive() throws Exception {
        assertThat(foot.command("/skill " + SKILL + " src/main/java").matched())
                .as("/skill with trailing args should match").isTrue();

        // Poll for the injected turn itself — the session bootstrap may have
        // produced chat messages of its own, so counting them proves nothing.
        assertThat(pollUntil(Duration.ofSeconds(30), () -> macroTurn() != null))
                .as("the macro's rendered body must be injected as a USER turn")
                .isTrue();

        assertThat(macroTurn().getString("content"))
                .as("the declared argument must be rendered into the body")
                .isEqualTo("Inspect MACRO-SCOPE=src/main/java and report back.");

        assertThat(pollUntil(Duration.ofSeconds(15), () -> assistantCount() >= 1))
                .as("the injected turn must actually run and reply")
                .isTrue();

        assertThat(macroArgTurnCount())
                .as("exactly one turn carries the argument text. A second one would mean "
                        + "the trailing text was also delivered as its own user message")
                .isEqualTo(1);

        assertThat(activeSkillNames())
                .as("a shot skill never registers — nothing to clear afterwards")
                .doesNotContain(SKILL);
    }

    private List<String> activeSkillNames() {
        Document chat = findChat();
        if (chat == null) return List.of();
        Object raw = chat.get("activeSkills");
        if (!(raw instanceof List<?> list)) return List.of();
        return list.stream()
                .filter(e -> e instanceof Document)
                .map(e -> ((Document) e).getString("name"))
                .filter(n -> n != null)
                .toList();
    }

    private long assistantCount() {
        return mongo.getCollection("chat_messages").countDocuments(Filters.and(
                Filters.eq("thinkProcessId", chatId),
                Filters.eq("role", "ASSISTANT")));
    }

    /** The USER turn carrying the rendered macro body, or {@code null}. */
    private @Nullable Document macroTurn() {
        return mongo.getCollection("chat_messages")
                .find(Filters.and(
                        Filters.eq("thinkProcessId", chatId),
                        Filters.eq("role", "USER"),
                        Filters.regex("content", "MACRO-SCOPE")))
                .first();
    }

    /** How many USER turns mention the caller's argument text. */
    private long macroArgTurnCount() {
        return mongo.getCollection("chat_messages").countDocuments(Filters.and(
                Filters.eq("thinkProcessId", chatId),
                Filters.eq("role", "USER"),
                Filters.regex("content", "src/main/java")));
    }

    private @Nullable Document findChat() {
        return mongo.getCollection("think_processes")
                .find(Filters.eq("_id", new org.bson.types.ObjectId(chatId)))
                .first();
    }

    private @Nullable Document pollForOne(String collection, org.bson.conversions.Bson filter,
            Duration timeout) throws InterruptedException {
        long deadline = System.nanoTime() + timeout.toNanos();
        Document found = mongo.getCollection(collection).find(filter).first();
        while (found == null && System.nanoTime() < deadline) {
            Thread.sleep(400);
            found = mongo.getCollection(collection).find(filter).first();
        }
        return found;
    }

    private static boolean pollUntil(Duration timeout, BoolCheck check) throws Exception {
        long deadline = System.nanoTime() + timeout.toNanos();
        while (System.nanoTime() < deadline) {
            if (check.test()) return true;
            Thread.sleep(300);
        }
        return false;
    }

    @FunctionalInterface
    private interface BoolCheck { boolean test() throws Exception; }
}
