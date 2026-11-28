package de.mhus.vance.aitest;

import static org.assertj.core.api.Assertions.assertThat;

import com.mongodb.client.model.Filters;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.bson.Document;
import org.bson.types.ObjectId;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.MethodOrderer;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestMethodOrder;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;

/**
 * End-to-end test for the task-scoped skill lifecycle ({@code lifecycle:
 * turn}, the default — skills.md §2a, planning/archive/skill-activation-levels.md
 * §8) on the user route:
 *
 * <ol>
 *   <li>{@link #step1_turnSkillAppliesToTheNextTurnOnly} — {@code /skill
 *       kiwi-marker <question>} activates a skill without a lifecycle
 *       declaration; the reply to that question carries the skill's marker,
 *       and afterwards the skill is gone from {@code activeSkills}.</li>
 *   <li>{@link #step2_followingTurnRunsWithoutTheSkill} — the next plain
 *       message is answered without the marker: nothing stayed in the
 *       prompt.</li>
 *   <li>{@link #step3_stickyKeepsATurnSkill} — {@code --sticky} keeps the
 *       same skill active beyond its turn (persisted, not one-shot).</li>
 * </ol>
 */
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
@Tag("llm")
class SkillTurnLifecycleE2ETest extends AbstractAiTest {

    private static final String PROJECT_ID = "instant-hole";
    private static final String SKILL = "kiwi-marker";
    private static final String WORKER = "kiwi-worker";
    private static final String MARKER = "KIWI-MARKER-74";
    /** A phrase only the skill body carries — present in a prompt iff the skill is. */
    private static final String BODY_MARK = "kiwi-marker mode";

    private final ObjectMapper json = JsonMapper.builder().build();
    private final HttpClient http =
            HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();

    private BrainAuthClient auth;
    private String workerId;

    @BeforeAll
    void seed() throws Exception {
        auth = new BrainAuthClient(AitestPorts.HTTP + "", TENANT, "wile.coyote", "acme-rocket");
        auth.mint();
        // No lifecycle field: the default 'turn'.
        createSkill("""
                ---
                name: kiwi-marker
                title: Kiwi Marker (Test)
                version: 1.0.0
                description: Test skill — forces a marker token for one task.
                tags: [test]
                enabled: true
                ---

                You are operating in **kiwi-marker mode**. CRITICAL RULE: your
                reply MUST start with the literal token `%s` on its own line,
                then answer in one short sentence.
                """.formatted(MARKER));
        connectAndCreateSession(PROJECT_ID);
        foot.command("/process-create ford " + WORKER);
        Document worker = pollForOne(
                "think_processes",
                Filters.and(Filters.eq("tenantId", TENANT), Filters.eq("name", WORKER)),
                Duration.ofSeconds(15));
        assertThat(worker).as("worker '%s' should appear", WORKER).isNotNull();
        workerId = worker.getObjectId("_id").toHexString();
    }

    @Test
    @Order(1)
    void step1_turnSkillAppliesToTheNextTurnOnly() throws Exception {
        long before = assistantCount();
        foot.command("/skill " + SKILL + " In one short sentence: what is two plus two?");

        assertThat(awaitReply(before)).as("worker should answer").isTrue();
        assertThat(lastPrompt())
                .as("the turn skill's body is in the prompt of the turn its activation started")
                .contains(BODY_MARK);
        assertThat(lastReply()).as("and the model followed it").contains(MARKER);
        assertThat(pollUntil(Duration.ofSeconds(30), () -> activeSkill() == null))
                .as("a turn skill clears itself after its turn")
                .isTrue();
    }

    @Test
    @Order(2)
    void step2_followingTurnRunsWithoutTheSkill() throws Exception {
        long before = assistantCount();
        foot.chat("In one short sentence: what is three plus three?");

        assertThat(awaitReply(before)).as("worker should answer").isTrue();
        // Checked on the prompt, not the reply: the reply may still echo the
        // marker — the model sees its own marked answer in the history and
        // continues the pattern. What the lifecycle governs is the prompt.
        assertThat(lastPrompt())
                .as("nothing of the turn skill stays in the prompt")
                .doesNotContain(BODY_MARK);
    }

    @Test
    @Order(3)
    void step3_stickyKeepsATurnSkill() throws Exception {
        long before = assistantCount();
        foot.command("/skill " + SKILL + " --sticky In one short sentence: what is four plus four?");

        assertThat(awaitReply(before)).as("worker should answer").isTrue();
        // On the prompt again — the reply follows the history as much as the
        // instruction (an unmarked answer sits right before it).
        assertThat(lastPrompt()).as("the sticky skill is in this turn's prompt").contains(BODY_MARK);
        // The turn has ended (reply persisted) — a sticky activation survives it.
        Thread.sleep(2000);
        Document ref = activeSkill();
        assertThat(ref).as("--sticky keeps the skill beyond its turn").isNotNull();
        assertThat(ref.getBoolean("oneShot")).isFalse();
    }

    // ──────────────────── helpers ────────────────────

    private long assistantCount() {
        return mongo.getCollection("chat_messages")
                .countDocuments(Filters.and(Filters.eq("thinkProcessId", workerId), Filters.eq("role", "ASSISTANT")));
    }

    private boolean awaitReply(long before) throws Exception {
        return pollUntil(Duration.ofSeconds(150), () -> assistantCount() > before);
    }

    private String lastReply() {
        List<Document> msgs = findAll(
                "chat_messages", Filters.and(Filters.eq("thinkProcessId", workerId), Filters.eq("role", "ASSISTANT")));
        String text = msgs.isEmpty() ? null : msgs.get(msgs.size() - 1).getString("content");
        return text == null ? "" : text;
    }

    /**
     * The last LLM request the brain traced (AiTraceLogger,
     * {@code de.mhus.vance.brain.ai.trace: TRACE} in the aitest profile).
     */
    private static String lastPrompt() throws Exception {
        String log = java.nio.file.Files.readString(
                java.nio.file.Path.of("target", "ai-test", "brain.log").toAbsolutePath());
        int start = log.lastIndexOf(">>> [");
        assertThat(start)
                .as("brain.log must carry traced prompts (ai.trace: TRACE)")
                .isGreaterThanOrEqualTo(0);
        int end = log.indexOf("<<< [", start);
        return end < 0 ? log.substring(start) : log.substring(start, end);
    }

    private Document activeSkill() {
        Document p = findOne("think_processes", Filters.eq("_id", new ObjectId(workerId)));
        Object active = p == null ? null : p.get("activeSkills");
        if (!(active instanceof List<?> list)) return null;
        for (Object item : list) {
            if (item instanceof Document d && SKILL.equals(d.getString("name"))) return d;
        }
        return null;
    }

    private void createSkill(String markdown) throws Exception {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("path", "_vance/skills/" + SKILL + "/SKILL.md");
        body.put("inlineText", markdown);
        body.put("mimeType", "text/markdown");
        HttpResponse<String> response = http.send(
                HttpRequest.newBuilder(
                                URI.create(AitestPorts.HTTP + "/brain/" + TENANT + "/documents?projectId=_tenant"))
                        .timeout(Duration.ofSeconds(15))
                        .header("Content-Type", "application/json")
                        .header("Authorization", "Bearer " + auth.token())
                        .POST(HttpRequest.BodyPublishers.ofString(json.writeValueAsString(body)))
                        .build(),
                HttpResponse.BodyHandlers.ofString());
        assertThat(response.statusCode())
                .as("POST skill — body: %s", response.body())
                .isEqualTo(201);
    }
}
