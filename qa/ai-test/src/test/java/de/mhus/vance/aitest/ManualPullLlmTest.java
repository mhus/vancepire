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
 * End-to-end verification of the "short-skill + on-demand-manual"
 * pattern: when a skill is active, does the LLM actually call
 * {@code manual_read} and pull in the manual content?
 *
 * <p>Fixture: {@code qa/kits/manual-pull-test/} —
 * a minimal kit with one skill ({@code pull-the-manual}) and one
 * manual ({@code announcement}). The skill's body forces the worker
 * to call {@code manual_read} before answering and quote the
 * announcement verbatim. The manual carries a unique marker token.
 *
 * <p>Test flow:
 * <ol>
 *   <li>Boot foot subprocess + Mongo + Brain (via {@link AbstractAiTest}).</li>
 *   <li>{@code /connect} + {@code /session-create &lt;projectId&gt;}.</li>
 *   <li>{@code POST /admin/kits/&lt;projectId&gt;/install} with the kit URL —
 *       installs the skill (with {@code manualPaths: [manuals/pull-test]})
 *       and the manual into the test project.</li>
 *   <li>Sanity: cascade-resolves the skill, asserts the {@code manualPaths}
 *       field carries the test-paths.</li>
 *   <li>{@code /process-create ford &lt;worker&gt;} to spawn a fresh worker
 *       — Ford bypasses Arthur's recipe-routing so the test stays
 *       focused on skill / manual mechanics.</li>
 *   <li>{@code /skill pull-the-manual &lt;user input&gt;} — activates the
 *       skill on the worker and steers it.</li>
 *   <li>Poll {@code chat_messages} for an ASSISTANT message containing
 *       the marker. Marker presence proves:
 *     <ul>
 *       <li>Skill activated.</li>
 *       <li>Skill's {@code manualPaths} reached the tool layer
 *           (Step A of the brain extensions in
 *           {@code planning/archive/kit-skill-manual-pattern.md}).</li>
 *       <li>LLM honoured the skill body and called
 *           {@code manual_read('announcement')}.</li>
 *       <li>{@code manual_read} resolved the manual via the document
 *           cascade and returned its body.</li>
 *       <li>LLM included the marker verbatim in its reply.</li>
 *     </ul>
 *   </li>
 * </ol>
 *
 * <p>Latency: ~2-3 minutes per run because of LLM calls. Run with
 * {@code -Dtest=ManualPullLlmTest} via {@code scripts/qa.sh} so the foot
 * subprocess + mongo + brain pipeline boots.
 */
@Tag("llm")
class ManualPullLlmTest extends AbstractAiTest {

    /** Bootstrapped test project (provisioned by the aitest profile). */
    private static final String PROJECT_ID = "instant-hole";

    private static final String SKILL = "pull-the-manual";
    private static final String WORKER = "manual-pull-worker";
    /** Distinctive token; no false-positive risk from generic LLM output. */
    private static final String MARKER = "HALLELUJA-XF7341-MANUAL-PULLED";

    @Autowired
    private SkillResolver skillResolver;

    private final ObjectMapper json = JsonMapper.builder().build();
    private final HttpClient http =
            HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();

    private BrainAuthClient auth;

    @Test
    void pullsManualAndQuotesMarker() throws Exception {
        auth = new BrainAuthClient(AitestPorts.HTTP + "", TENANT, "wile.coyote", "acme-rocket");
        auth.mint();

        // ── 1. Boot the chat session in the test project (lazily
        // creates the project row).
        connectAndCreateSession(PROJECT_ID);

        // ── 2. Install the qa kit via the kit_install REST API.
        // The kit fixture lives in the workbench's vance-kits repo;
        // CWD during surefire is qa/ai-test/, so two ../ jumps reach
        // the workbench root.
        Path kitDir = Path.of("..", "kits", "manual-pull-test")
                .toAbsolutePath()
                .normalize();
        assertThat(Files.isDirectory(kitDir))
                .as(
                        "manual-pull-test kit fixture must exist at %s — "
                                + "check that qa/kits is checked out",
                        kitDir)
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
        // tier, the manualPaths field carries the test-paths, and
        // the tools list grants manual_read.
        SkillScopeContext scope = SkillScopeContext.of(TENANT, "wile.coyote", PROJECT_ID);
        Optional<ResolvedSkill> resolved = skillResolver.resolve(scope, SKILL);
        assertThat(resolved)
                .as("skill '%s' should resolve from the project layer after install", SKILL)
                .isPresent();
        assertThat(resolved.get().manualPaths())
                .as("skill manualPaths should include the test path " + "(Step A of the brain extension)")
                .anyMatch(p -> p.contains("manuals/pull-test"));
        assertThat(resolved.get().tools())
                .as("skill must grant manual_read so the LLM can pull the manual")
                .contains("manual_read");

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
        // user input. The user input deliberately doesn't mention the
        // skill name or the marker — the only way the marker can land
        // in the reply is via the skill body forcing manual_read and
        // the manual carrying it.
        FootProcess.CommandResult activate = foot.command("/skill " + SKILL + " What is two plus two?");
        assertThat(activate.matched())
                .as("/skill %s ... should match the slash router", SKILL)
                .isTrue();

        // ── 6. Worker reply must carry the marker.
        boolean markerLanded = pollUntil(Duration.ofSeconds(180), () -> {
            List<Document> msgs = findAll(
                    "chat_messages",
                    Filters.and(Filters.eq("thinkProcessId", workerId), Filters.eq("role", "ASSISTANT")));
            return msgs.stream().anyMatch(m -> {
                String text = m.getString("content");
                return text != null && text.contains(MARKER);
            });
        });
        assertThat(markerLanded)
                .as(
                        "Ford worker should emit '%s' in an ASSISTANT message — "
                                + "the absence proves the skill body did NOT reach "
                                + "the LLM, OR the LLM didn't honour the call-the-"
                                + "manual rule, OR the skill manualPaths didn't merge "
                                + "into the tool's effective folder list, OR "
                                + "manual_read couldn't resolve the manual. "
                                + "Foot log: %s",
                        MARKER, foot.workdir().resolve("foot.log"))
                .isTrue();
    }
}
