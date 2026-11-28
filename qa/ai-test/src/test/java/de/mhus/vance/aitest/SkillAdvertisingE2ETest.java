package de.mhus.vance.aitest;

import static org.assertj.core.api.Assertions.assertThat;

import com.mongodb.client.model.Filters;
import de.mhus.vance.brain.skill.SkillLevelResolver;
import de.mhus.vance.brain.skill.SkillTurnSupport;
import de.mhus.vance.shared.thinkprocess.ThinkProcessDocument;
import de.mhus.vance.shared.thinkprocess.ThinkProcessService;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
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
import org.springframework.beans.factory.annotation.Autowired;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;

/**
 * End-to-end test for the activation levels v2 (planning/archive/skill-activation-levels.md
 * §7, {@code skills.md} §4g/§7e): the recipe says which skills are
 * <em>relevant</em> ({@code relevantSkills}), the skill says how it is
 * offered there ({@code activation:}). Three ordered phases:
 *
 * <ol>
 *   <li>{@link #step1_relevantAgentSkillIsListed_notActivated} — a recipe
 *       with {@code relevantSkills: ["@limelab"]} spawns a worker
 *       (deterministically via {@code /process-create <recipe>}). The
 *       {@code limelab}-tagged {@code agent} skill is listed under
 *       "Available skills"; the decoy is {@code agent} too but tagged
 *       differently, so it is hidden here. Nothing is active — relevance
 *       never activates.</li>
 *   <li>{@link #step2_excludingRecipeHidesTheSameSkill} — a second recipe
 *       excludes the label ({@code "!@limelab"}): on its worker the same
 *       skill is {@code hidden} and missing from the list, while the decoy
 *       is listed.</li>
 *   <li>{@link #step3_agentActivatesTheListedSkill} — back on the first
 *       worker, a task that fits the listed skill's description makes the
 *       model call {@code skill_activate} itself (no triggers, so nothing
 *       else could have activated it). The instructions come back as the
 *       tool result, so the same turn's reply follows them; the skill has
 *       the default {@code lifecycle: turn} and is gone after the turn.</li>
 * </ol>
 */
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
@Tag("llm")
class SkillAdvertisingE2ETest extends AbstractAiTest {

    private static final String PROJECT_ID = "instant-hole";

    private static final String OFFERED_SKILL = "lime-verse";
    private static final String DECOY_SKILL = "pear-prose";
    private static final String RECIPE = "recipe-lime-offer";
    private static final String WORKER = "lime-worker";
    private static final String MARKER = "LIME-VERSE-31";
    private static final String HIDING_RECIPE = "recipe-lime-hide";
    private static final String HIDING_WORKER = "lime-hide-worker";

    @Autowired
    private SkillTurnSupport skillTurnSupport;

    @Autowired
    private ThinkProcessService thinkProcessService;

    @Autowired
    private SkillLevelResolver skillLevelResolver;

    private final ObjectMapper json = JsonMapper.builder().build();
    private final HttpClient http =
            HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();

    private BrainAuthClient auth;
    private String workerId;

    @BeforeAll
    void seedDocuments() throws Exception {
        auth = new BrainAuthClient(AitestPorts.HTTP + "", TENANT, "wile.coyote", "acme-rocket");
        auth.mint();

        // Offered skill: agent level, tagged with the recipe's label, no
        // triggers — only skill_activate can switch it on.
        createDocument("_vance/skills/" + OFFERED_SKILL + "/SKILL.md", """
                ---
                name: lime-verse
                title: Limerick Writing
                version: 1.0.0
                description: Rules for writing limericks — activate it before writing any limerick.
                tags: [test, limelab]
                activation: agent
                enabled: true
                ---

                You are operating in **lime-verse mode**. A limerick has
                exactly five lines with the rhyme scheme AABBA. CRITICAL
                RULE: your reply MUST start with the literal token
                `LIME-VERSE-31` on its own line.
                """, "text/markdown");

        // Decoy: agent level too, but tagged with a label the first recipe
        // does not select — relevance, not the level, keeps it off the list.
        createDocument("_vance/skills/" + DECOY_SKILL + "/SKILL.md", """
                ---
                name: pear-prose
                title: Pear Prose
                version: 1.0.0
                description: Test decoy — listed only where pearlab skills are relevant.
                tags: [test, pearlab]
                activation: agent
                enabled: true
                ---

                You are operating in **pear-prose mode**.
                """, "text/markdown");

        createDocument("_vance/recipes/" + RECIPE + ".yaml", """
                description: |
                  Test recipe — only skills labelled `limelab` are relevant.
                engine: ford
                relevantSkills:
                  - "@limelab"
                params:
                  model: default:fast
                  validation: false
                  maxIterations: 4
                promptPrefix: |
                  You are a brief tester worker. Answer in at most five lines.
                tags: [test]
                """, "text/yaml");

        createDocument("_vance/recipes/" + HIDING_RECIPE + ".yaml", """
                description: |
                  Test recipe — everything but the `limelab` skills is relevant.
                engine: ford
                relevantSkills:
                  - "!@limelab"
                params:
                  model: default:fast
                  validation: false
                  maxIterations: 2
                tags: [test]
                """, "text/yaml");

        connectAndCreateSession(PROJECT_ID);
    }

    @Test
    @Order(1)
    void step1_relevantAgentSkillIsListed_notActivated() throws Exception {
        FootProcess.CommandResult create = foot.command("/process-create " + RECIPE + " " + WORKER);
        assertThat(create.matched()).isTrue();

        Document worker = pollForOne(
                "think_processes",
                Filters.and(
                        Filters.eq("tenantId", TENANT), Filters.eq("name", WORKER), Filters.eq("recipeName", RECIPE)),
                Duration.ofSeconds(15));
        assertThat(worker)
                .as(
                        "worker '%s' with recipe '%s' should appear within 15s — foot log: %s",
                        WORKER, RECIPE, foot.workdir().resolve("foot.log"))
                .isNotNull();
        workerId = worker.getObjectId("_id").toHexString();

        assertThat(findActiveSkillByName(worker, OFFERED_SKILL))
                .as("relevance offers the skill, it must not activate it")
                .isNull();

        ThinkProcessDocument process = thinkProcessService.findById(workerId).orElseThrow();
        String section = skillTurnSupport.advertiseSection(process, skillTurnSupport.resolveActive(process));
        assertThat(section)
                .as("the relevant agent skill must produce an Available-skills section")
                .isNotNull();
        assertThat(section)
                .contains("Available skills — activate with the skill_activate tool")
                .contains("- " + OFFERED_SKILL + ": Rules for writing limericks")
                .doesNotContain(DECOY_SKILL);
    }

    @Test
    @Order(2)
    void step2_excludingRecipeHidesTheSameSkill() throws Exception {
        FootProcess.CommandResult create = foot.command("/process-create " + HIDING_RECIPE + " " + HIDING_WORKER);
        assertThat(create.matched()).isTrue();
        Document worker = pollForOne(
                "think_processes",
                Filters.and(
                        Filters.eq("tenantId", TENANT),
                        Filters.eq("name", HIDING_WORKER),
                        Filters.eq("recipeName", HIDING_RECIPE)),
                Duration.ofSeconds(15));
        assertThat(worker)
                .as("worker '%s' should appear within 15s", HIDING_WORKER)
                .isNotNull();

        ThinkProcessDocument process = thinkProcessService
                .findById(worker.getObjectId("_id").toHexString())
                .orElseThrow();
        String section = skillTurnSupport.advertiseSection(process, skillTurnSupport.resolveActive(process));
        assertThat(section)
                .as("the decoy is relevant on this recipe and stays listed")
                .isNotNull()
                .contains("- " + DECOY_SKILL + ":")
                .doesNotContain(OFFERED_SKILL);
        assertThat(skillLevelResolver.hiddenSkillNames(process.getId()))
                .as("the excluded label makes the skill hidden on this process")
                .contains(OFFERED_SKILL)
                .doesNotContain(DECOY_SKILL);

        // Back to the first worker for the LLM phase.
        foot.command("/process " + WORKER);
    }

    @Test
    @Order(3)
    void step3_agentActivatesTheListedSkill() throws Exception {
        assertThat(workerId).as("phase 1 must have spawned the worker").isNotNull();

        // /process-create made the worker the active process — plain chat
        // steers it. The wording avoids the skill's name so the model has
        // to map the task to the listed description.
        FootProcess.InputResult chat = foot.chat(
                "Write a limerick about a cat that loves rain. Use the skill " + "offered for this kind of task.");
        assertThat(chat.kind()).isEqualTo("CHAT");

        // The model activates the listed skill itself; the instructions come
        // back as the tool result, so the marker lands in THIS turn's reply.
        boolean markerLanded = pollUntil(
                Duration.ofSeconds(150),
                () -> findAll(
                                "chat_messages",
                                Filters.and(Filters.eq("thinkProcessId", workerId), Filters.eq("role", "ASSISTANT")))
                        .stream()
                        .anyMatch(m -> m.getString("content") != null
                                && m.getString("content").contains(MARKER)));
        Path brainLog = Path.of("target", "ai-test", "brain.log").toAbsolutePath();
        String log = Files.exists(brainLog) ? Files.readString(brainLog) : "";
        assertThat(log)
                .as("the model should activate '%s' via skill_activate from the Available-skills list", OFFERED_SKILL)
                .contains("SkillActivateTool skill='" + OFFERED_SKILL + "'");
        assertThat(markerLanded)
                .as(
                        "the instructions came back as the tool result — the reply of the same turn must carry '%s'",
                        MARKER)
                .isTrue();

        // A turn skill (no lifecycle → the default) clears itself after the
        // turn — nothing stays in the prompt once the task is done.
        boolean cleared = pollUntil(Duration.ofSeconds(60), () -> {
            Document u = findOne("think_processes", Filters.eq("_id", new ObjectId(workerId)));
            return u != null && findActiveSkillByName(u, OFFERED_SKILL) == null;
        });
        assertThat(cleared).as("the one-turn skill must be gone after the turn").isTrue();
        Document after = findOne("think_processes", Filters.eq("_id", new ObjectId(workerId)));
        assertThat(findActiveSkillByName(after, DECOY_SKILL))
                .as("the decoy was never offered and must stay inactive")
                .isNull();
    }

    // ──────────────────── helpers ────────────────────

    /** Returns the {@code activeSkills} entry for {@code name} or null. */
    private static Document findActiveSkillByName(Document process, String name) {
        Object active = process.get("activeSkills");
        if (!(active instanceof List<?> list)) return null;
        for (Object item : list) {
            if (item instanceof Document d && name.equals(d.getString("name"))) {
                return d;
            }
        }
        return null;
    }

    private void createDocument(String path, String inlineText, String mimeType) throws Exception {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("path", path);
        body.put("inlineText", inlineText);
        body.put("mimeType", mimeType);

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
                .as("POST _tenant %s — body: %s", path, response.body())
                .isEqualTo(201);
    }
}
