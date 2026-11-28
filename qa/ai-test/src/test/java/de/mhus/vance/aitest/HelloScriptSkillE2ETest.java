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
 * End-to-end test for skill-bound JavaScript scripts (Phase-2 tool
 * mount per {@code specification/public/skills.md} §13). Installs the
 * static fixture {@code qa/kits/hello-script-kit/}, activates the
 * shipped skill on a fresh Ford worker, and verifies that the LLM
 * actually invokes the {@code skill_hello-script__greet} virtual
 * tool and quotes its return value verbatim in the worker reply.
 *
 * <p>Fixture: {@code qa/kits/hello-script-kit/} — kit with one
 * skill ({@code hello-script}) that declares a single BRAIN-target
 * script ({@code greet}). The skill body forces the LLM to call
 * the script with a name parameter and echo the returned message
 * back. The script body uses {@code vance.log.info} (proving the
 * host-API binding works) and returns a deterministic greeting
 * "Hallo {name} — vance hier." so an exact-string assertion can pin
 * the round-trip.
 *
 * <p>Test flow:
 * <ol>
 *   <li>Boot foot subprocess + Mongo + Brain (via {@link AbstractAiTest}).</li>
 *   <li>{@code /connect} + {@code /session-create &lt;projectId&gt;}.</li>
 *   <li>POST {@code /admin/kits/&lt;projectId&gt;/install} pointing at
 *       the local kit dir — installs SKILL.md + greet.js into the
 *       project's document layer.</li>
 *   <li>Sanity: cascade-resolves the skill, asserts
 *       {@code scripts()} carries exactly one BRAIN entry called
 *       {@code greet}. Proves {@code SkillLoader.parseScripts}
 *       reached the resolver path.</li>
 *   <li>{@code /process-create ford &lt;worker&gt;} spawns a fresh
 *       Ford worker — bypassing Arthur's recipe-routing keeps the
 *       test focused on the skill-script mechanics.</li>
 *   <li>{@code /skill hello-script sag hallo zu Klaus} activates
 *       the skill and steers with a user input the skill body maps
 *       to a {@code skill_hello-script__greet({name: "Klaus"})}
 *       call.</li>
 *   <li>Poll {@code chat_messages} for an ASSISTANT reply containing
 *       the script's exact return phrase. Presence proves:
 *     <ul>
 *       <li>{@link de.mhus.vance.brain.tools.skill.SkillScriptToolSource}
 *           mounted the script as a virtual tool.</li>
 *       <li>The LLM picked the tool (skill body did its job).</li>
 *       <li>{@link de.mhus.vance.brain.tools.skill.SkillScriptTool}
 *           ran the JS via {@code ScriptExecutor} with the
 *           caller's {@code args}.</li>
 *       <li>The {@code value.message} return travelled back into the
 *           LLM context and into its reply.</li>
 *     </ul>
 *   </li>
 * </ol>
 *
 * <p>Latency: ~2-3 minutes per run — LLM round-trip dominates.
 * Same envelope as {@link ManualPullLlmTest}.
 */
@Tag("llm")
class HelloScriptSkillE2ETest extends AbstractAiTest {

    /** Bootstrapped test project (provisioned by the aitest profile). */
    private static final String PROJECT_ID = "instant-hole";

    private static final String SKILL = "hello-script";
    private static final String SCRIPT_NAME = "greet";
    private static final String WORKER = "hello-script-worker";

    /** Opaque marker the script computes and returns under
     *  {@code value.marker}. The token is **not** mentioned in the
     *  skill body — its presence in the worker's reply is therefore
     *  proof that the LLM actually invoked the tool, not just
     *  parroted a phrase from the prompt. Includes the name in
     *  upper-case so we also verify the {@code args} binding
     *  reached the script body. */
    private static final String EXPECTED_MARKER = "HELLO-SCRIPT-XF7341-KLAUS-Q3K9";

    @Autowired
    private SkillResolver skillResolver;

    private final ObjectMapper json = JsonMapper.builder().build();
    private final HttpClient http =
            HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();

    private BrainAuthClient auth;

    @Test
    void llm_calls_skillScriptTool_and_echoes_returnValue() throws Exception {
        auth = new BrainAuthClient(AitestPorts.HTTP + "", TENANT, "wile.coyote", "acme-rocket");
        auth.mint();

        // ── 1. Boot the chat session in the bootstrapped project.
        connectAndCreateSession(PROJECT_ID);

        // ── 2. Install the hello-script-kit via the kit_install REST API.
        // surefire CWD is qa/ai-test/, one ../ reaches qa/.
        Path kitDir = Path.of("..", "kits", "hello-script-kit").toAbsolutePath().normalize();
        assertThat(Files.isDirectory(kitDir))
                .as("hello-script-kit fixture must exist at %s", kitDir)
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

        // ── 3. Sanity: cascade resolves the skill from the project
        // tier and the parser picked up the scripts: frontmatter list.
        SkillScopeContext scope = SkillScopeContext.of(TENANT, "wile.coyote", PROJECT_ID);
        Optional<ResolvedSkill> resolved = skillResolver.resolve(scope, SKILL);
        assertThat(resolved)
                .as("skill '%s' should resolve from the project layer after install", SKILL)
                .isPresent();
        assertThat(resolved.get().scripts())
                .as("SkillLoader must populate scripts() from the SKILL.md "
                        + "frontmatter — empty here means parseScripts didn't fire")
                .hasSize(1);
        ResolvedSkill.Script script = resolved.get().scripts().get(0);
        assertThat(script.name()).isEqualTo(SCRIPT_NAME);
        assertThat(script.target()).isEqualTo(de.mhus.vance.api.skills.ScriptTarget.BRAIN);
        assertThat(script.body())
                .as("script body must be loaded from the sibling .js file")
                .contains("vance.log.info")
                .contains("vance hier");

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

        // ── 5. Activate the skill on the worker and steer with a
        // user input the skill body maps to the script call. The
        // input deliberately names Klaus so the expected phrase is
        // a deterministic string.
        FootProcess.CommandResult activate = foot.command("/skill " + SKILL + " sag hallo zu Klaus");
        assertThat(activate.matched())
                .as("/skill %s ... should match the slash router", SKILL)
                .isTrue();

        // ── 6. Worker reply must carry the script-computed marker.
        // The marker isn't in the skill body — the LLM can only land
        // it by actually invoking the tool. False positives via
        // hallucination would have to randomly hit the exact opaque
        // token, which is astronomically unlikely.
        boolean markerLanded = pollUntil(Duration.ofSeconds(180), () -> {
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
                        "Ford worker should emit the script-computed marker "
                                + "'%s' in an ASSISTANT message. The marker is "
                                + "absent from the skill body, so its presence "
                                + "proves the LLM actually invoked the virtual "
                                + "tool. Absence means EITHER "
                                + "(a) SkillScriptToolSource didn't mount the tool, "
                                + "(b) the LLM didn't pick it (prompt drift), "
                                + "(c) SkillScriptTool didn't invoke the script, OR "
                                + "(d) the LLM dropped the value while composing its "
                                + "reply. Foot log: %s",
                        EXPECTED_MARKER, foot.workdir().resolve("foot.log"))
                .isTrue();
    }
}
