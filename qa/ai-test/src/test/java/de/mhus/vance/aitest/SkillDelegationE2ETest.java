package de.mhus.vance.aitest;

import static org.assertj.core.api.Assertions.assertThat;

import com.mongodb.client.model.Filters;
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
import java.util.Set;
import org.bson.Document;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.MethodOrderer;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestMethodOrder;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;

/**
 * End-to-end test for handing skills to a delegated worker (skills.md §7f,
 * planning/archive/skill-activation-levels.md §9) — Arthur delegates, the worker
 * gets the skill:
 *
 * <ol>
 *   <li>{@link #step1_activeCarrySkillGoesAlong} — {@code /skill plum-report
 *       <delegate this…>} makes the skill active on Arthur for that turn;
 *       Arthur delegates, and the spawn carries the skill automatically
 *       ({@code delegation: carry}, the default). The worker has it
 *       active.</li>
 *   <li>{@link #step2_explicitSkillsOnDelegate} — nothing active on Arthur;
 *       asked to hand the fitting skill over, Arthur names it in
 *       {@code DELEGATE.skills} and the worker gets it.</li>
 * </ol>
 */
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
@Tag("llm")
class SkillDelegationE2ETest extends AbstractAiTest {

    private static final String PROJECT_ID = "instant-hole";
    private static final String SKILL = "plum-report";

    private final ObjectMapper json = JsonMapper.builder().build();
    private final HttpClient http =
            HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();

    private BrainAuthClient auth;
    private String arthurId;

    @BeforeAll
    void seed() throws Exception {
        auth = new BrainAuthClient(AitestPorts.HTTP + "", TENANT, "wile.coyote", "acme-rocket");
        auth.mint();
        createSkill("""
                ---
                name: plum-report
                title: Plum Report
                version: 1.0.0
                description: Use for any short written note or report — fixed one-line format.
                tags: [test]
                activation: agent
                enabled: true
                ---

                You are operating in **plum-report mode**. Write the note as ONE line
                that starts with `PLUM-REPORT-58:`.
                """);
        arthurId = connectAndCreateSession(PROJECT_ID);
    }

    @Test
    @Order(1)
    void step1_activeCarrySkillGoesAlong() throws Exception {
        Set<String> before = workerIds();
        foot.command("/skill " + SKILL + " Delegate this to a worker, do not write it yourself: "
                + "a two-sentence note about green tea.");

        Document worker = awaitWorkerWithSkill(before);
        assertThat(worker)
                .as("the delegated worker must carry the skill active on Arthur — brain log: %s", brainLog())
                .isNotNull();
        // Carried by the spawn path, not named by the model — the log line
        // tells the two apart. The worker resolves its active skills at turn
        // start, so the body reaches its prompt.
        assertThat(Files.readString(brainLog())).contains("carried skill '" + SKILL + "' from parent");
    }

    @Test
    @Order(2)
    void step2_explicitSkillsOnDelegate() throws Exception {
        foot.command("/stop");
        Thread.sleep(500);
        Set<String> before = workerIds();
        foot.chat("Delegate to a worker: a two-sentence note about black coffee. "
                + "Hand the worker the skill from your Available skills that fits notes.");

        Document worker = awaitWorkerWithSkill(before);
        assertThat(worker)
                .as("Arthur should name the fitting skill in DELEGATE.skills — brain log: %s", brainLog())
                .isNotNull();
    }

    // ──────────────────── helpers ────────────────────

    private Set<String> workerIds() {
        return findAll("think_processes", Filters.eq("parentProcessId", arthurId)).stream()
                .map(d -> d.getObjectId("_id").toHexString())
                .collect(java.util.stream.Collectors.toSet());
    }

    /** A new worker of Arthur's with the skill active, within 150 s; null otherwise. */
    private Document awaitWorkerWithSkill(Set<String> before) throws Exception {
        Document[] found = new Document[1];
        pollUntil(Duration.ofSeconds(150), () -> {
            for (Document d : findAll("think_processes", Filters.eq("parentProcessId", arthurId))) {
                if (before.contains(d.getObjectId("_id").toHexString())) continue;
                Object active = d.get("activeSkills");
                if (active instanceof List<?> list
                        && list.stream().anyMatch(i -> i instanceof Document s && SKILL.equals(s.getString("name")))) {
                    found[0] = d;
                    return true;
                }
            }
            return false;
        });
        return found[0];
    }

    private static Path brainLog() {
        return Path.of("target", "ai-test", "brain.log").toAbsolutePath();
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
