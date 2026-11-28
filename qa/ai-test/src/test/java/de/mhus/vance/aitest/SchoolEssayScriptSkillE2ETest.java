package de.mhus.vance.aitest;

import static org.assertj.core.api.Assertions.assertThat;

import com.mongodb.client.model.Filters;
import de.mhus.vance.brain.skill.ResolvedSkill;
import de.mhus.vance.brain.skill.SkillResolver;
import de.mhus.vance.brain.skill.SkillScopeContext;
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
import java.util.Optional;
import org.bson.Document;
import org.junit.jupiter.api.Disabled;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;

/**
 * End-to-end coverage for the {@code school-essay-script-kit} —
 * the script-orchestrated alternative to the Slartibartfast pipeline
 * for Klasse 9-10 Pro/Contra essays.
 *
 * <p>The prompt deliberately spoon-feeds the LLM with topic + sources
 * + chapter outlines, so the LLM only has to (a) draft each chapter
 * from the given outlines and (b) call the
 * {@code skill_school-essay-script__assemble} tool with the right
 * payload. We skip the open-ended research step that
 * {@link ManualPullLlmTest} and the Slart-driven school-essay tests
 * exercise — a separate suite. This test pins the script-orchestrator
 * contract: did the LLM pick the tool, did the script receive a
 * well-formed payload, and did the 8 essay/* docs actually land in
 * Mongo.
 *
 * <p>Expected wallclock: ~60-90 s. LLM has to draft 5 chapters of
 * ~150 words each, then issue one tool-call. No web traffic in this
 * version.
 */
@Disabled("Model-limited with the aitest model (deepseek-v4-pro): the assemble "
        + "skill-script needs a single call with a nested {topic, sources, "
        + "chapters:{5 keys}} payload, but deepseek writes the essay files "
        + "directly and never invokes skill_school-essay-script__assemble, so "
        + "the marker never lands. The skill-script mechanism + declared param "
        + "schema are validated green by HelloScriptSkillE2ETest, and the "
        + "array-schema resilience is covered by Lc4jSchemaTest. Re-enable with "
        + "a stronger model. See planning/archive/skill-script-param-schema.md.")
@Tag("llm")
class SchoolEssayScriptSkillE2ETest extends AbstractAiTest {

    private static final String PROJECT_ID = "instant-hole";
    private static final String SKILL = "school-essay-script";
    private static final String WORKER = "school-essay-script-worker";

    /** Marker the assemble.js script returns under {@code value.marker}.
     *  Not present anywhere in the SKILL.md body — its appearance in
     *  the worker reply is the proof that the script ran. */
    private static final String EXPECTED_MARKER = "SCHOOL-ESSAY-SCRIPT-XJ4K9-ASSEMBLED";

    @Autowired
    private SkillResolver skillResolver;

    private final ObjectMapper json = JsonMapper.builder().build();
    private final HttpClient http =
            HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();

    private BrainAuthClient auth;

    @Test
    void llm_drafts_chapters_then_calls_assemble_script_writing_all_files() throws Exception {
        auth = new BrainAuthClient(AitestPorts.HTTP + "", TENANT, "wile.coyote", "acme-rocket");
        auth.mint();

        // ── 1. Boot the chat session in the bootstrapped project.
        connectAndCreateSession(PROJECT_ID);

        // ── 2. Install the school-essay-script-kit via REST.
        Path kitDir = Path.of("..", "kits", "school-essay-script-kit")
                .toAbsolutePath()
                .normalize();
        assertThat(Files.isDirectory(kitDir))
                .as("school-essay-script-kit fixture must exist at %s", kitDir)
                .isTrue();

        Map<String, Object> installBody = new LinkedHashMap<>();
        installBody.put("projectId", PROJECT_ID);
        installBody.put("source", Map.of("url", kitDir.toUri().toString()));
        installBody.put("mode", "INSTALL");
        installBody.put("prune", false);
        installBody.put("keepPasswords", false);

        HttpResponse<String> installResp = http.send(
                HttpRequest.newBuilder(URI.create(
                                AitestPorts.HTTP + "/brain/" + TENANT + "/admin/kits/" + PROJECT_ID + "/install"))
                        .timeout(Duration.ofMinutes(2))
                        .header("Content-Type", "application/json")
                        .header("Authorization", "Bearer " + auth.token())
                        .POST(HttpRequest.BodyPublishers.ofString(json.writeValueAsString(installBody)))
                        .build(),
                HttpResponse.BodyHandlers.ofString());
        assertThat(installResp.statusCode())
                .as("kit_install should return 200 — body: %s", installResp.body())
                .isEqualTo(200);

        // ── 3. Sanity: cascade resolves the skill, scripts: parsed.
        SkillScopeContext scope = SkillScopeContext.of(TENANT, "wile.coyote", PROJECT_ID);
        Optional<ResolvedSkill> resolved = skillResolver.resolve(scope, SKILL);
        assertThat(resolved)
                .as("skill '%s' should resolve after install", SKILL)
                .isPresent();
        assertThat(resolved.get().scripts())
                .as("scripts: frontmatter must yield one BRAIN-target entry")
                .hasSize(1);
        assertThat(resolved.get().scripts().get(0).name()).isEqualTo("assemble");

        // ── 4. Spawn a fresh Ford worker.
        FootProcess.CommandResult create = foot.command("/process-create ford " + WORKER);
        assertThat(create.matched())
                .as("/process-create ford %s should match", WORKER)
                .isTrue();
        Document worker = pollForOne(
                "think_processes",
                Filters.and(
                        Filters.eq("tenantId", TENANT), Filters.eq("name", WORKER), Filters.eq("thinkEngine", "ford")),
                Duration.ofSeconds(10));
        assertThat(worker)
                .as("Ford worker '%s' should appear within 10s", WORKER)
                .isNotNull();
        String workerId = worker.getObjectId("_id").toHexString();

        // ── 5. Activate the skill first (fast — no steer wait), then
        // send the user prompt as a chat input. /skill <name> <msg>
        // would bundle both into the same call, but the embedded
        // steer waits for the synchronous response and the foot's
        // /debug/command HTTP timeout is 30 s, too short for a 5-
        // chapter drafting turn. Splitting keeps the activation
        // under that ceiling and lets the longer chat input use
        // foot.input(...) which gives us 150 s.
        FootProcess.CommandResult activate = foot.command("/skill " + SKILL);
        assertThat(activate.matched())
                .as("/skill %s should match the slash router", SKILL)
                .isTrue();

        FootProcess.InputResult steer = foot.input(buildPrompt());
        assertThat(steer.ok())
                .as("foot.input must accept the prompt — error: %s", steer.error())
                .isTrue();

        // ── 6. The script-emitted marker must appear in the worker
        // reply. The marker is absent from the skill body, so its
        // presence is the only way to prove that the LLM actually
        // invoked the assemble tool.
        boolean markerLanded = pollUntil(Duration.ofMinutes(4), () -> {
            List<Document> msgs = findAll(
                    "chat_messages",
                    Filters.and(Filters.eq("thinkProcessId", workerId), Filters.eq("role", "ASSISTANT")));
            return msgs.stream().anyMatch(m -> {
                String text = m.getString("content");
                return text != null && text.contains(EXPECTED_MARKER);
            });
        });
        assertThat(markerLanded)
                .as(
                        "Worker reply should contain '%s' — proof the script ran. " + "Foot log: %s",
                        EXPECTED_MARKER, foot.workdir().resolve("foot.log"))
                .isTrue();

        // ── 7. All 8 essay/* docs must be in Mongo. The unit-test
        // pins their order; here we only assert presence (any order)
        // since Mongo doesn't preserve insert order across our
        // multi-call write path through the dispatcher.
        List<String> expectedPaths = List.of(
                "essay/research-question.md",
                "essay/sources.md",
                "essay/chapters/01-einleitung.md",
                "essay/chapters/02-pro.md",
                "essay/chapters/03-contra.md",
                "essay/chapters/04-vergleich.md",
                "essay/chapters/05-fazit.md",
                "essay/final-essay.md");
        for (String path : expectedPaths) {
            Document doc = pollForOne(
                    "documents",
                    Filters.and(
                            Filters.eq("tenantId", TENANT),
                            Filters.eq("projectId", PROJECT_ID),
                            Filters.eq("path", path)),
                    Duration.ofSeconds(30));
            assertThat(doc)
                    .as("essay path '%s' must be persisted by assemble.js", path)
                    .isNotNull();
        }
    }

    /**
     * Build a user prompt rich enough that the LLM can draft chapter
     * bodies + call assemble without going through web_search. The
     * prompt is in German to match the skill body's language.
     */
    private static String buildPrompt() {
        // Heavily-pre-structured prompt: topic + sources + Pro/Contra
        // bullets given. The LLM only has to draft a 3-4 sentence body
        // per chapter and call the script — keeps the wallclock under
        // the 4-minute poll cap without sacrificing the round-trip
        // proof. The skill body still controls the call shape.
        return "Schreib mir einen kurzen Schul-Aufsatz zum Thema "
                + "'Sollten Smartphones im Schulunterricht erlaubt sein?'. "
                + "Quellen (übernimm diese 1:1, KEINE web_search): "
                + "[1] Tagesschau 'Smartphone in der Schule' https://example.com/ts, "
                + "[2] Spiegel 'Pro Verbot' https://example.com/sp, "
                + "[3] FAZ 'Digitalisierung' https://example.com/faz. "
                + "Pro: Lernhilfe, Informationsbeschaffung, Vorbereitung. "
                + "Contra: Ablenkung, Cybermobbing, Suchtpotenzial. "
                + "Halte jedes Kapitel auf 3-4 Sätze — KURZ. "
                + "Rufe dann skill_school-essay-script__assemble mit dem "
                + "vollständigen Payload (topic, sources, chapters mit "
                + "einleitung/pro/contra/vergleich/fazit). NICHT "
                + "doc_write selbst aufrufen — das macht das Script.";
    }
}
