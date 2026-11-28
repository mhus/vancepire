package de.mhus.vance.aitest;

import static com.mongodb.client.model.Filters.eq;
import static org.assertj.core.api.Assertions.assertThat;

import de.mhus.vance.api.inbox.MaximegalonStatus;
import de.mhus.vance.api.inbox.MaximegalonType;
import de.mhus.vance.brain.VanceBrainApplication;
import de.mhus.vance.brain.session.SessionChatBootstrapper;
import de.mhus.vance.brain.trillian.TrillianSessionBootstrapper;
import de.mhus.vance.brain.trillian.exposure.TrillianExposureService;
import de.mhus.vance.shared.document.DocumentDocument;
import de.mhus.vance.shared.document.DocumentService;
import de.mhus.vance.shared.home.HomeBootstrapService;
import de.mhus.vance.shared.inbox.MaximegalonDocument;
import de.mhus.vance.shared.inbox.MaximegalonService;
import de.mhus.vance.shared.permission.WriteActor;
import de.mhus.vance.shared.project.ProjectDocument;
import de.mhus.vance.shared.project.ProjectService;
import de.mhus.vance.shared.session.SessionDocument;
import de.mhus.vance.shared.session.SessionService;
import de.mhus.vance.shared.settings.SettingService;
import de.mhus.vance.shared.thinkprocess.ThinkProcessDocument;
import de.mhus.vance.shared.thinkprocess.ThinkProcessService;
import java.io.ByteArrayInputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.function.Supplier;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;

/**
 * End-to-end of the agents door {@code POST /brain/{tenant}/agents}
 * ({@code specification/public/trillian-exposure.md}): a real HTTP client
 * with a real integration token of profile {@code agents}, through the real
 * filter chain, against an exposed colin whose head answers through the
 * scripted model.
 *
 * <p>What only this level can show: that the {@code agents} token passes
 * exactly the door and nothing else, that a conversation opened at the door
 * wakes a head and the long-poll carries its answer back, and that a revoked
 * counterpart is refused on a running conversation once the hub document
 * changes (the change event evicts the exposure cache).
 *
 * <p>The head's reply is its answer — the engine posts it into the thread —
 * so the scripted model answers with plain text and needs no thread id.
 */
@SpringBootTest(
        classes = {VanceBrainApplication.class, ScriptedAiProvider.class},
        webEnvironment = SpringBootTest.WebEnvironment.DEFINED_PORT)
@ActiveProfiles("aitest")
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@Tag("it")
class TrillianExposureDoorE2ETest {

    private static final String TENANT = "acme";
    private static final String OWNER = "wile.coyote";
    private static final String COUNTERPART = "road.runner";
    private static final String COUNTERPART_PASSWORD = "beep-beep";
    private static final String HEAD_MODEL = "head";
    private static final String LOOP_MODEL = "loop";
    private static final String CONTROL_MODEL = "control";
    private static final Duration WAIT = Duration.ofSeconds(25);

    @Value("${server.port}")
    int serverPort;

    @Autowired
    private com.mongodb.client.MongoClient mongoClient;

    @Autowired
    private ProjectService projectService;

    @Autowired
    private SessionService sessionService;

    @Autowired
    private ThinkProcessService thinkProcessService;

    @Autowired
    private SessionChatBootstrapper sessionChatBootstrapper;

    @Autowired
    private MaximegalonService threads;

    @Autowired
    private SettingService settingService;

    @Autowired
    private DocumentService documentService;

    private final ObjectMapper json = JsonMapper.builder().build();
    private final HttpClient http =
            HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();

    private String baseUrl;
    private String agentsToken;
    private Colin colin;

    @DynamicPropertySource
    static void mongoProperties(DynamicPropertyRegistry registry) {
        AbstractAiTest.wipeAiTestArtifacts();
        MongoFixture.start();
        registry.add("spring.mongodb.uri", MongoFixture::uri);
        registry.add("spring.mongodb.database", () -> MongoFixture.DATABASE);
        registry.add("vance.trillian.head.sweep-interval-ms", () -> "1000");
    }

    @BeforeAll
    void setUp() throws Exception {
        ScriptedAiProvider.resetReplies();
        settingService.setEncryptedPassword(
                TENANT, "project", "_tenant", "ai.provider.scripted.apiKey", "test-dummy-key");
        settingService.setStringValue(
                TENANT, "project", "_tenant", "ai.alias.trillian-head-colin.analyze", "scripted:" + HEAD_MODEL);
        settingService.setStringValue(
                TENANT, "project", "_tenant", "ai.alias.trillian-colin.analyze", "scripted:" + LOOP_MODEL);
        settingService.setStringValue(
                TENANT, "project", "_tenant", "ai.alias.trillian-admin.analyze", "scripted:" + CONTROL_MODEL);
        ScriptedAiProvider.setDefaultReply(LOOP_MODEL, "standby");
        ScriptedAiProvider.setDefaultReply(CONTROL_MODEL, "standby");

        baseUrl = "http://localhost:" + serverPort;
        colin = bootstrapColin("trillian-door");
        writeExposure(List.of(COUNTERPART));

        String access = new BrainAuthClient(baseUrl, TENANT, COUNTERPART, COUNTERPART_PASSWORD).mint();
        agentsToken = mintAgentsToken(access);
    }

    // ──────────────────── The conversation through the door ────────────────────

    @Test
    void aConversationThroughTheDoor_isAnsweredByAHead_andARevokedCounterpartIsRefused() throws Exception {
        // The directory shows colin to an allowed counterpart.
        assertThat(callText("agent_list", Map.of())).contains("\"name\":\"colin\"");

        // Open: the head's reply is its answer — posted into the thread by
        // the engine, so the scripted model needs no thread id.
        String answer = "The docs live in _vance/docs.";
        ScriptedAiProvider.enqueueReply(HEAD_MODEL, answer);
        Map<String, Object> opened =
                callJson("agent_send", Map.of("name", "colin", "text", "Where are the docs?", "waitMs", 30_000));
        assertThat(opened).containsEntry("arrived", true);
        String threadId = String.valueOf(opened.get("conversationId"));
        assertThat(threadId).isEqualTo(openedThreadId());
        assertThat(messages(opened))
                .anySatisfy(m ->
                        // The Trillian speaks under its exposed name, never its service account.
                        assertThat(m).containsEntry("author", "colin").containsEntry("body", answer));
        // The door opened a discussion — the same shape the inbox REST opener produces.
        MaximegalonDocument thread = threads.findById(TENANT, threadId).orElseThrow();
        assertThat(thread.getOriginatorUserId()).isEqualTo(COUNTERPART);
        assertThat(thread.getTags()).contains(MaximegalonService.TAG_DISCUSSION);

        // Contribute: the long-poll carries the head's next answer back.
        String second = "There are 42 of them.";
        ScriptedAiProvider.enqueueReply(HEAD_MODEL, second);
        Map<String, Object> contributed =
                callJson("agent_send", Map.of("conversationId", threadId, "text", "How many?", "waitMs", 30_000));
        assertThat(contributed).containsEntry("arrived", true);
        assertThat(messages(contributed)).extracting(m -> m.get("body")).containsExactly(second);

        // Revoke: the counterpart leaves the allow-list. The change event
        // evicts the cached exposure, and the running conversation refuses —
        // as "not exposed": a refused caller learns nothing agent_list hides.
        writeExposure(List.of("marvin.acme"));
        String refused = pollUntil(() -> {
            String text = callTextUnchecked("agent_read", Map.of("conversationId", threadId, "waitMs", 0));
            return text.contains("agent not exposed") ? text : null;
        });
        assertThat(refused).contains("agent not exposed");
        assertThat(callText("agent_send", Map.of("conversationId", threadId, "text", "Still there?")))
                .contains("agent not exposed");
        assertThat(callText("agent_list", Map.of())).doesNotContain("colin");

        writeExposure(List.of(COUNTERPART));
    }

    // ──────────────────── The credential ────────────────────

    @Test
    void theAgentsToken_opensTheDoorAndNothingElse() throws Exception {
        assertThat(get("/brain/" + TENANT + "/agents", agentsToken).statusCode())
                .isEqualTo(405);
        assertThat(rpc("{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"tools/list\"}", agentsToken)
                        .statusCode())
                .isEqualTo(200);
        assertThat(post(
                                "/brain/" + TENANT + "/mcp?projectId=_tenant",
                                "{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"tools/list\"}",
                                agentsToken)
                        .statusCode())
                .isEqualTo(401);
        assertThat(get("/brain/" + TENANT + "/inbox", agentsToken).statusCode()).isEqualTo(401);
    }

    @Test
    void aCallerOutsideTheAllowList_isRefusedAtTheDoor_withAStableReason() throws Exception {
        String marvinAccess = new BrainAuthClient(baseUrl, TENANT, "marvin.acme", "toon-boss").mint();

        String text = toolText(rpc(callFrame("agent_send", Map.of("name", "colin", "text", "Hello?")), marvinAccess));

        assertThat(text).contains("agent not exposed");
    }

    // ──────────────────── Notices are no conversations ────────────────────

    @Test
    void aNoticeOnTheTrilliansDesk_wakesNoHead() throws Exception {
        // A share-like notice: carries a body, but nobody opened it to be answered.
        MaximegalonDocument notice = threads.create(MaximegalonDocument.builder()
                .tenantId(TENANT)
                .originatorUserId(OWNER)
                .assignedToUserId(colin.account())
                .type(MaximegalonType.OUTPUT_TEXT)
                .status(MaximegalonStatus.PENDING)
                .requiresAction(false)
                .title("Shared with you")
                .body("Wile shared 'notes/plan.md' with you.")
                .tags(new ArrayList<>())
                .build());

        // Several sweep rounds (1 s each) — neither the listener nor the
        // sweep may give it a head.
        Thread.sleep(3_500);

        assertThat(db().getCollection("think_processes")
                        .find(eq("name", "trillian-head-" + notice.getId()))
                        .first())
                .isNull();
        assertThat(threads.findById(TENANT, notice.getId()).orElseThrow().getMessages())
                .isNullOrEmpty();
    }

    // ──────────────────── Helpers ────────────────────

    private record Colin(String account, String loopId, String controlId) {}

    private Colin bootstrapColin(String projectName) {
        ProjectDocument project = projectService.create(TENANT, projectName, null, null, null);
        SessionDocument control = sessionService.create(
                TENANT, OWNER, project.getName(), "Trillian door E2E", "default", "e2e", "e2e-" + projectName);
        ThinkProcessDocument controlProcess = sessionChatBootstrapper
                .ensureChatProcess(control, null, "trillian-colin")
                .orElseThrow();
        controlProcess = thinkProcessService.findById(controlProcess.getId()).orElseThrow();
        String account = param(controlProcess, TrillianSessionBootstrapper.PARAM_TRILLIAN_USER_NAME);
        assertThat(account).startsWith("_trillian-colin-");
        return new Colin(
                account,
                param(controlProcess, TrillianSessionBootstrapper.PARAM_PEER_PROCESS_ID),
                controlProcess.getId());
    }

    private void writeExposure(List<String> allowed) {
        String yaml = "exposedName: colin\n"
                + "description: Colin, delighted to be talked to.\n"
                + "allowedCounterparts: [" + String.join(", ", allowed) + "]\n"
                + "doors:\n"
                + "  mcp: true\n";
        String hub = HomeBootstrapService.hubProjectName(colin.account());
        DocumentDocument existing = documentService
                .findByPath(TENANT, hub, TrillianExposureService.CONFIG_PATH)
                .orElse(null);
        if (existing == null) {
            documentService.createText(
                    TENANT, hub, TrillianExposureService.CONFIG_PATH, null, null, yaml, OWNER, WriteActor.SYSTEM);
        } else {
            documentService.replaceContent(
                    existing.getId(),
                    new ByteArrayInputStream(yaml.getBytes(StandardCharsets.UTF_8)),
                    null,
                    DocumentService.TOOL_IDENTITY,
                    WriteActor.SYSTEM);
        }
    }

    private String mintAgentsToken(String access) throws Exception {
        HttpResponse<String> r = post(
                "/brain/" + TENANT + "/integration-tokens",
                "{\"scopeProfiles\":[\"agents\"],\"label\":\"door-e2e\",\"expiresInDays\":1}",
                access);
        assertThat(r.statusCode()).as(r.body()).isEqualTo(200);
        return String.valueOf(parse(r.body()).get("token"));
    }

    /** The thread the door opened for the counterpart, once it exists. */
    private String openedThreadId() {
        return threads.listForUser(TENANT, colin.account(), null).stream()
                .filter(t -> COUNTERPART.equals(t.getOriginatorUserId()))
                .map(MaximegalonDocument::getId)
                .findFirst()
                .orElse(null);
    }

    private Map<String, Object> callJson(String tool, Map<String, Object> args) throws Exception {
        return parse(callText(tool, args));
    }

    private String callText(String tool, Map<String, Object> args) throws Exception {
        return toolText(rpc(callFrame(tool, args), agentsToken));
    }

    private String callTextUnchecked(String tool, Map<String, Object> args) {
        try {
            return callText(tool, args);
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    private String callFrame(String tool, Map<String, Object> args) {
        return json.writeValueAsString(Map.of(
                "jsonrpc", "2.0", "id", 1, "method", "tools/call", "params", Map.of("name", tool, "arguments", args)));
    }

    @SuppressWarnings("unchecked")
    private String toolText(HttpResponse<String> response) {
        assertThat(response.statusCode()).as(response.body()).isEqualTo(200);
        Map<String, Object> result =
                (Map<String, Object>) parse(response.body()).get("result");
        List<Map<String, Object>> content = (List<Map<String, Object>>) result.get("content");
        return String.valueOf(content.get(0).get("text"));
    }

    @SuppressWarnings("unchecked")
    private static List<Map<String, Object>> messages(Map<String, Object> reply) {
        return (List<Map<String, Object>>) reply.get("messages");
    }

    private HttpResponse<String> rpc(String body, String token) throws Exception {
        return post("/brain/" + TENANT + "/agents", body, token);
    }

    private HttpResponse<String> post(String path, String body, String token) throws Exception {
        HttpRequest request = HttpRequest.newBuilder(URI.create(baseUrl + path))
                .timeout(Duration.ofSeconds(60))
                .header("Authorization", "Bearer " + token)
                .header("Content-Type", "application/json")
                .header("Accept", "application/json, text/event-stream")
                .POST(HttpRequest.BodyPublishers.ofString(body))
                .build();
        return http.send(request, HttpResponse.BodyHandlers.ofString());
    }

    private HttpResponse<String> get(String path, String token) throws Exception {
        HttpRequest request = HttpRequest.newBuilder(URI.create(baseUrl + path))
                .timeout(Duration.ofSeconds(10))
                .header("Authorization", "Bearer " + token)
                .GET()
                .build();
        return http.send(request, HttpResponse.BodyHandlers.ofString());
    }

    @SuppressWarnings("unchecked")
    private Map<String, Object> parse(String body) {
        return json.readValue(body, Map.class);
    }

    private static String param(ThinkProcessDocument process, String key) {
        Object v = process.getEngineParams() == null
                ? null
                : process.getEngineParams().get(key);
        return v == null ? null : v.toString();
    }

    private com.mongodb.client.MongoDatabase db() {
        return mongoClient.getDatabase(MongoFixture.DATABASE);
    }

    private <T> T pollUntil(Supplier<T> probe) throws InterruptedException {
        Instant deadline = Instant.now().plus(WAIT);
        T last = null;
        while (Instant.now().isBefore(deadline)) {
            last = probe.get();
            if (last != null && (!(last instanceof Boolean b) || b)) {
                return last;
            }
            Thread.sleep(200);
        }
        throw new AssertionError("Condition not met within " + WAIT + " — last observation: " + last);
    }
}
