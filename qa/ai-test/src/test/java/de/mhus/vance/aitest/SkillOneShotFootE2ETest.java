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
 * End-to-end (real foot subprocess ↔ in-process brain, no LLM) coverage of
 * the skill {@code action:} field <em>plus</em> the one-shot lifecycle on the
 * <b>real default session chat (Arthur)</b>. Choreography mirrors how a user
 * would drive it:
 *
 * <ol>
 *   <li>{@code /skill-list} → {@code code-review} is available but NOT active.</li>
 *   <li>{@code /skill code-review --once} → activates one-shot; the skill's
 *       {@code action:} prompt fires one Arthur turn (scripted reply).</li>
 *   <li>{@code /skill-list} → {@code code-review} is available and again NOT
 *       active — the one-shot auto-cleared after the turn.</li>
 * </ol>
 *
 * <p>The auto-clear on Arthur is the fix hoisted into
 * {@code StructuredActionEngine.dropOneShotSkills} (previously only Ford/Frankie
 * had it). Determinism: the {@code arthur} chat recipe is overridden to point
 * at the {@link ScriptedAiProvider}, so no real model is called.
 */
@SpringBootTest(
        classes = {VanceBrainApplication.class, ScriptedAiProvider.class},
        webEnvironment = SpringBootTest.WebEnvironment.DEFINED_PORT)
@ActiveProfiles("aitest")
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@Tag("it")
class SkillOneShotFootE2ETest {

    private static final String TENANT = "acme";
    private static final String VANCE_SYSTEM_PROJECT = "_tenant";
    private static final String PROJECT = "instant-hole";
    private static final String CHAT_PROCESS_NAME = "chat";
    private static final String MODEL_KEY = "chat";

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
        // Evergreen fallback — Arthur may issue a format-correction round-trip.
        ScriptedAiProvider.setDefaultReply(MODEL_KEY, "ok");
        settingService.setEncryptedPassword(
                TENANT, "project", VANCE_SYSTEM_PROJECT,
                "ai.provider.scripted.apiKey", "test-dummy-key");
        // Override the default session-chat recipe (arthur) so the chat process
        // runs on the scripted provider — deterministic and free.
        documentService.createText(
                TENANT, VANCE_SYSTEM_PROJECT, "_vance/recipes/arthur.yaml",
                /*title*/ null, /*tags*/ null,
                """
                name: arthur
                description: Scripted chat for the skill one-shot E2E.
                engine: arthur
                params:
                  model: scripted:chat
                  validation: false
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
    void skillOnce_firesActionTurn_thenAutoClearsOnArthur() throws Exception {
        // ── 1. Before: code-review is available but not active ──
        assertThat(activeSkillNames()).doesNotContain("code-review");
        String before = skillListOutput();
        assertThat(before)
                .as("/skill-list should offer code-review as available")
                .contains("code-review");
        assertThat(before)
                .as("no skill active before activation")
                .contains("(no active skills)");

        // ── 2. Activate one-shot → the action: prompt fires one Arthur turn ──
        assertThat(foot.command("/skill code-review --once").matched())
                .as("/skill code-review --once should match").isTrue();

        // The action turn runs asynchronously and must persist an assistant reply.
        assertThat(pollUntil(Duration.ofSeconds(30), () -> assistantCount() >= 1))
                .as("activating the action skill must fire one assistant turn on the chat")
                .isTrue();

        // ── 3. After: the one-shot auto-cleared once the turn completed ──
        boolean cleared = pollUntil(Duration.ofSeconds(30),
                () -> !activeSkillNames().contains("code-review"));
        assertThat(cleared)
                .as("code-review --once must auto-clear after the Arthur turn "
                        + "(StructuredActionEngine.dropOneShotSkills fix)")
                .isTrue();

        String after = skillListOutput();
        assertThat(after)
                .as("/skill-list should still offer code-review as available")
                .contains("code-review");
        assertThat(after)
                .as("code-review must not be active after the one-shot turn")
                .contains("(no active skills)");
    }

    /** Runs {@code /skill-list} and returns its freshly-rendered output block. */
    private String skillListOutput() throws Exception {
        foot.command("/skill-list");
        return String.join("\n", foot.tailOutput(40));
    }

    /** Names of the skills currently active on the chat process (via Mongo). */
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
