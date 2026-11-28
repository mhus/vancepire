package de.mhus.vance.aitest;

import static org.assertj.core.api.Assertions.assertThat;

import com.mongodb.client.model.Filters;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.Map;
import org.bson.Document;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;

/**
 * End-to-end: Ford's tool loop with a real LLM, in both modes
 * (specification/public/ford-engine.md §4/§4a).
 *
 * <ul>
 *   <li><b>Chat</b> — a tool-using turn ends by natural stop: a real answer,
 *       the process goes {@code IDLE} (an answer is not a question), nothing
 *       is closed.</li>
 *   <li><b>Chat + safety net</b> — a recipe with the opt-in
 *       {@code maxIterations: 1} forces a deterministic net after the first
 *       tool round: the reply is the chat stop text, the process stays
 *       {@code BLOCKED} (continuable), not closed.</li>
 *   <li><b>Worker + safety net</b> — the same recipe spawned by Arthur: the
 *       worker reply is the "⚠️ TASK FAILED" stop text and the worker closes
 *       {@code INCOMPLETE}, so the parent learns the task did not finish.</li>
 * </ul>
 *
 * <p>The unit-level policy (every net, polling exemption, drain loop) is
 * pinned by {@code FordLoopTest} in vance-brain; this test proves the nets
 * and both exits against a real provider. The prompts demand a tool call
 * before answering — the capped cases depend on the model doing one tool
 * round first.
 *
 * <p>LLM-driven — requires {@code confidential/init-settings.yaml} with a
 * working provider. Tag {@code llm}: runs in {@code scripts/qa.sh all} / per-name.
 */
@Tag("llm")
class FordLoopLlmTest extends AbstractAiTest {

    private static final String PROJECT_ID = "instant-hole";

    /** Tenant recipe: Ford with the opt-in round cap of 1. */
    private static final String CAPPED_RECIPE = "ford-e2e-capped";

    private static final String TOOL_FIRST_TASK = "First call the current_time tool — do not answer before "
            + "you have called it. Then tell me the current year in one short sentence.";

    private final ObjectMapper json = JsonMapper.builder().build();
    private final HttpClient http =
            HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();
    private @Nullable BrainAuthClient auth;
    private boolean cappedRecipeCreated;

    @Test
    void chat_toolTurnEndsByNaturalStop_andGoesIdle() throws Exception {
        String processId = bootstrap("ford", TOOL_FIRST_TASK);

        Document reply = awaitAssistantReply(processId);
        String content = reply.getString("content");
        assertThat(content)
                .as("a healthy tool turn ends by natural stop, not by a safety net")
                .doesNotStartWith("⚠️");
        assertThat(LlmReplyAssertions.substantiveShortcoming(content, 1))
                .as("ford reply should carry substance")
                .isNull();
        assertThat(awaitStatus(processId, "IDLE"))
                .as("an answer leaves a chat-mode Ford IDLE — BLOCKED is reserved for obstacles")
                .isTrue();
        assertThat(processDoc(processId).get("closeReason")).isNull();
    }

    @Test
    void chat_safetyStopParksBlockedWithAContinuableStopText() throws Exception {
        ensureCappedRecipe();
        String processId = bootstrap(CAPPED_RECIPE, TOOL_FIRST_TASK);

        Document reply = awaitAssistantReply(processId);
        assertThat(reply.getString("content"))
                .as("the opt-in cap ends the turn with the chat stop text")
                .startsWith("⚠️ I stopped this turn")
                .contains("continue");
        assertThat(awaitStatus(processId, "BLOCKED"))
                .as("a chat-mode safety stop parks BLOCKED — continuable, never closed")
                .isTrue();
        assertThat(processDoc(processId).get("closeReason")).isNull();
    }

    @Test
    void worker_safetyStopClosesIncomplete_withTheFailureAsReply() throws Exception {
        ensureCappedRecipe();
        foot.command("/disconnect");
        // The returned id is not used as a filter: the earlier methods'
        // bootstraps left chat processes with the same name behind, so the
        // name lookup can hand back a stale one. The recipe is unique to
        // this test — filter on it and check the parent below.
        connectAndCreateSession(PROJECT_ID);

        FootProcess.InputResult chat = foot.chat(
                "Please delegate this to a worker using recipe " + CAPPED_RECIPE + ": '" + TOOL_FIRST_TASK + "'");
        assertThat(chat.kind()).isEqualTo("CHAT");

        Document worker = pollForOne(
                "think_processes",
                Filters.and(
                        Filters.eq("tenantId", TENANT),
                        Filters.eq("recipeName", CAPPED_RECIPE),
                        Filters.exists("parentProcessId", true)),
                Duration.ofSeconds(180));
        assertThat(worker)
                .as(
                        "Arthur should spawn a %s worker within 180s — see %s and target/ai-test/brain.log",
                        CAPPED_RECIPE, foot.workdir().resolve("foot.log"))
                .isNotNull();
        String workerId = worker.getObjectId("_id").toHexString();
        Document parent = processDoc(worker.getString("parentProcessId"));
        assertThat(parent.getString("thinkEngine"))
                .as("the capped worker's parent should be the Arthur chat process")
                .isEqualTo("arthur");

        Document reply = awaitAssistantReply(workerId);
        assertThat(reply.getString("content"))
                .as("the worker's reply is the failure report — the parent's only reliable signal")
                .startsWith("⚠️ TASK FAILED")
                .contains("step limit");
        boolean closed = pollUntil(Duration.ofSeconds(30), () -> {
            Document p = processDoc(workerId);
            return "CLOSED".equals(p.getString("status")) && "INCOMPLETE".equals(p.getString("closeReason"));
        });
        assertThat(closed)
                .as(
                        "a worker safety stop closes INCOMPLETE (never parks BLOCKED) — last state: %s",
                        processDoc(workerId).toJson())
                .isTrue();
    }

    // ── helpers ──────────────────────────────────────────────────────

    /** Bootstraps a fresh session whose process runs {@code recipe} on {@code task}. */
    private String bootstrap(String recipe, String task) throws Exception {
        // Session-bootstrap is only allowed while unbound — drop any
        // binding a previous method left behind.
        foot.command("/disconnect");
        FootProcess.CommandResult connect = foot.command("/connect");
        assertThat(connect.matched()).as("/connect should match").isTrue();
        boolean opened = pollUntil(
                Duration.ofSeconds(30), () -> Boolean.TRUE.equals(foot.state().get("connectionOpen")));
        assertThat(opened).as("WebSocket should reach connectionOpen=true").isTrue();

        // Retry: right after /disconnect+/connect the send path can still be
        // settling, and a bootstrap lost there leaves no process behind.
        Document process = null;
        for (int attempt = 1; attempt <= 3 && process == null; attempt++) {
            FootProcess.CommandResult boot =
                    foot.command("/session-bootstrap " + PROJECT_ID + " " + recipe + " -- " + task);
            assertThat(boot.matched())
                    .as(
                            "/session-bootstrap %s should match — see %s",
                            recipe, foot.workdir().resolve("foot.log"))
                    .isTrue();
            process = pollForOne(
                    "think_processes",
                    Filters.and(
                            Filters.eq("tenantId", TENANT),
                            Filters.eq("recipeName", recipe),
                            Filters.exists("parentProcessId", false)),
                    Duration.ofSeconds(20));
        }
        assertThat(process)
                .as(
                        "a %s process should appear within 3 bootstrap attempts — see %s",
                        recipe, foot.workdir().resolve("foot.log"))
                .isNotNull();
        return process.getObjectId("_id").toHexString();
    }

    private Document awaitAssistantReply(String processId) throws Exception {
        // Interim notes share the collection — the reply is the non-interim one.
        Document reply = pollForOne(
                "chat_messages",
                Filters.and(
                        Filters.eq("thinkProcessId", processId),
                        Filters.eq("role", "ASSISTANT"),
                        Filters.ne("meta.kind", "interim")),
                Duration.ofSeconds(150));
        assertThat(reply)
                .as(
                        "process %s should produce an assistant reply within 150s — see target/ai-test/brain.log",
                        processId)
                .isNotNull();
        return reply;
    }

    private boolean awaitStatus(String processId, String status) throws Exception {
        return pollUntil(
                Duration.ofSeconds(30),
                () -> status.equals(processDoc(processId).getString("status")));
    }

    private Document processDoc(String processId) {
        Document p = findOne("think_processes", Filters.eq("_id", new org.bson.types.ObjectId(processId)));
        assertThat(p).as("process %s must exist", processId).isNotNull();
        return p;
    }

    /** Drops the capped Ford recipe into the tenant's {@code _vance} project once per class. */
    private void ensureCappedRecipe() throws Exception {
        if (cappedRecipeCreated) return;
        if (auth == null) {
            auth = new BrainAuthClient(AitestPorts.HTTP + "", TENANT, "wile.coyote", "acme-rocket");
            auth.mint();
        }
        String yaml = """
                description: |
                  Ford with the opt-in round cap of 1 — FordLoopLlmTest forces a
                  deterministic safety stop after the first tool round.
                engine: ford
                params:
                  model: default:fast
                  maxIterations: 1
                tags:
                  - test
                """;
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("path", "_vance/recipes/" + CAPPED_RECIPE + ".yaml");
        body.put("inlineText", yaml);
        body.put("mimeType", "text/yaml");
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
                .as("POST /documents %s — body: %s", CAPPED_RECIPE, response.body())
                .isEqualTo(201);
        cappedRecipeCreated = true;
    }
}
