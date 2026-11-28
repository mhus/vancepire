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
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;

/**
 * End-to-end coverage for the {@code school-essay-script-loop-kit} —
 * orchestration sits in the skill-script, drafting of each chapter
 * is delegated to its own Ford sub-worker via {@code process_spawn}.
 *
 * <p>Same shape as {@link SchoolEssayScriptSkillE2ETest} but proves
 * the multi-sub-worker path: the outer Ford-worker hands off
 * {topic, sources, pros, contras, styleNotes} to the script; the
 * script spawns one Ford sub-worker per chapter, each fed the
 * accumulated recap of previously-drafted chapters.
 *
 * <p>Higher wallclock budget — five LLM turns instead of one. Poll
 * cap at 5 min.
 */
@Tag("llm")
class SchoolEssayScriptLoopE2ETest extends AbstractAiTest {

    private static final String PROJECT_ID = "instant-hole";
    private static final String SKILL = "school-essay-script-loop";
    private static final String WORKER = "school-essay-script-loop-worker";

    private static final String EXPECTED_MARKER = "SCHOOL-ESSAY-SCRIPT-LOOP-PT8M2-WRITTEN";

    @Autowired
    private SkillResolver skillResolver;

    private final ObjectMapper json = JsonMapper.builder().build();
    private final HttpClient http =
            HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();

    private BrainAuthClient auth;

    @Test
    void llm_calls_script_which_spawns_five_subworkers_and_persists_essay() throws Exception {
        auth = new BrainAuthClient(AitestPorts.HTTP + "", TENANT, "wile.coyote", "acme-rocket");
        auth.mint();

        connectAndCreateSession(PROJECT_ID);

        // ── Install the kit.
        Path kitDir = Path.of("..", "kits", "school-essay-script-loop-kit")
                .toAbsolutePath()
                .normalize();
        assertThat(Files.isDirectory(kitDir))
                .as("school-essay-script-loop-kit fixture must exist at %s", kitDir)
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

        // ── Cascade sanity: skill resolves + carries the scripts/tools.
        SkillScopeContext scope = SkillScopeContext.of(TENANT, "wile.coyote", PROJECT_ID);
        Optional<ResolvedSkill> resolved = skillResolver.resolve(scope, SKILL);
        assertThat(resolved).isPresent();
        assertThat(resolved.get().scripts())
                .as("scripts: frontmatter yields one BRAIN-target entry")
                .hasSize(1);
        assertThat(resolved.get().scripts().get(0).name()).isEqualTo("write");
        assertThat(resolved.get().tools())
                .as("skill must whitelist process_spawn and doc_write "
                        + "for the script's vance.tools.call invocations")
                .contains("process_spawn", "doc_write");

        // ── Spawn the outer Ford worker.
        FootProcess.CommandResult create = foot.command("/process-create ford " + WORKER);
        assertThat(create.matched())
                .as("/process-create ford %s should match", WORKER)
                .isTrue();
        Document worker = pollForOne(
                "think_processes",
                Filters.and(
                        Filters.eq("tenantId", TENANT), Filters.eq("name", WORKER), Filters.eq("thinkEngine", "ford")),
                Duration.ofSeconds(10));
        assertThat(worker).isNotNull();
        String workerId = worker.getObjectId("_id").toHexString();

        // ── Activate the skill, then send the structured prompt.
        FootProcess.CommandResult activate = foot.command("/skill " + SKILL);
        assertThat(activate.matched()).isTrue();

        // Foot's internal CHAT_TIMEOUT is 120 s — too tight for the
        // outer Ford turn that synchronously drives 5 sub-worker
        // turns plus persistence. The HTTP request will come back
        // with steer.ok=false / TimeoutException, but Brain keeps
        // the LLM loop running asynchronously. We deliberately fire
        // the input without asserting on steer.ok and poll Mongo
        // for the actual deliverables.
        try {
            foot.input(buildPrompt(), Duration.ofMinutes(7));
        } catch (java.io.IOException expectedOnSlowOrchestrator) {
            // Same path as steer.ok=false — the request HTTP may
            // also time out at the outer layer when Brain's reply
            // doesn't land within Foot's internal cap. Brain keeps
            // running; mongo polling below is authoritative.
        }

        // ── Marker must land — proves the LLM picked the script
        // tool, the script ran, and the chapter-loop completed.
        boolean markerLanded = pollUntil(Duration.ofMinutes(7), () -> {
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
                        "Worker reply should contain '%s'. Foot log: %s",
                        EXPECTED_MARKER, foot.workdir().resolve("foot.log"))
                .isTrue();

        // ── All 8 essay/* docs must be in Mongo.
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
                    .as("essay path '%s' must be persisted by write.js", path)
                    .isNotNull();
        }

        // ── Each chapter file must have been written by a different
        // sub-worker process — that's the whole point of the loop.
        // We can prove it by inspecting think_processes for the five
        // chapter-<name> rows the script spawned.
        for (String chapter : List.of("einleitung", "pro", "contra", "vergleich", "fazit")) {
            Document subWorker = pollForOne(
                    "think_processes",
                    Filters.and(
                            Filters.eq("tenantId", TENANT),
                            Filters.eq("projectId", PROJECT_ID),
                            Filters.eq("name", "chapter-" + chapter),
                            Filters.eq("thinkEngine", "ford")),
                    Duration.ofSeconds(30));
            assertThat(subWorker)
                    .as("script should have spawned a sub-worker 'chapter-%s'", chapter)
                    .isNotNull();
        }
    }

    private static String buildPrompt() {
        return "Schreib mir einen Schul-Aufsatz zum Thema "
                + "'Sollten Schüler-Tablets im Unterricht Pflicht sein?'. "
                + "Quellen (übernimm diese 1:1, KEINE web_search): "
                + "[1] Tagesschau 'Tablets in der Schule' https://example.com/ts-tabs, "
                + "[2] FAZ 'Pro Tablet-Pflicht' https://example.com/faz-tab, "
                + "[3] SZ 'Contra Digitalisierung' https://example.com/sz-tab. "
                + "Pro: Lernhilfe, Vorbereitung auf digitalen Alltag, individuelle "
                + "Förderung. Contra: Ablenkung, Augenbelastung, soziale Ungleichheit. "
                + "Stilvorgaben: sachlich, ausgewogen, mit (vgl. ..., JJJJ)-Belegen. "
                + "Rufe dann skill_school-essay-script-loop__write mit dem "
                + "Payload (topic, styleNotes, sources, pros, contras). "
                + "Das Script kümmert sich um Kapitel-Drafting + Persistenz — "
                + "NICHT selbst Kapitel schreiben, NICHT doc_write aufrufen.";
    }
}
