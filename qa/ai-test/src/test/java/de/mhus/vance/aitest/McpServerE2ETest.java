package de.mhus.vance.aitest;

import static org.assertj.core.api.Assertions.assertThat;

import de.mhus.vance.brain.VanceBrainApplication;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.jspecify.annotations.Nullable;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;

/**
 * End-to-end smoke test for the MCP server endpoint
 * {@code POST /brain/{tenant}/mcp}. Verifies the <b>protocol basics</b>
 * against a real booted brain — not every tool:
 *
 * <ul>
 *   <li>{@code initialize} negotiates a protocol version + advertises the
 *       tools capability,</li>
 *   <li>{@code tools/list} returns a non-empty catalogue in MCP shape
 *       ({@code name}/{@code description}/{@code inputSchema}),</li>
 *   <li>{@code tools/call} of one trivial built-in ({@code current_time})
 *       runs through {@code ToolDispatcher} and returns text content,</li>
 *   <li>an unknown method yields a JSON-RPC {@code -32601} error,</li>
 *   <li>a request without a bearer token is rejected with {@code 401}.</li>
 * </ul>
 *
 * <p>No foot subprocess, no LLM — pure REST against the endpoint. Uses the
 * bootstrapped {@code marvin.acme} tenant-admin so {@code tools/call}'s
 * {@code Action.EXECUTE} check on the {@code _tenant} project passes.
 * See {@code specification/public/mcp-server.md}.
 */
@SpringBootTest(
        classes = VanceBrainApplication.class,
        webEnvironment = SpringBootTest.WebEnvironment.DEFINED_PORT)
@ActiveProfiles("aitest")
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@Tag("it")
class McpServerE2ETest {

    private static final String TENANT = "acme";
    private static final String USERNAME = "marvin.acme";
    private static final String PASSWORD = "toon-boss";

    @Value("${server.port}")
    int serverPort;

    private final ObjectMapper json = JsonMapper.builder().build();
    private final HttpClient http = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(5))
            .build();

    private String mcpUrl;
    private String token;

    @DynamicPropertySource
    static void mongoProperties(DynamicPropertyRegistry registry) {
        MongoFixture.start();
        registry.add("spring.mongodb.uri", MongoFixture::uri);
        registry.add("spring.mongodb.database", () -> MongoFixture.DATABASE);
    }

    @BeforeAll
    void mintToken() throws Exception {
        String baseUrl = "http://localhost:" + serverPort;
        mcpUrl = baseUrl + "/brain/" + TENANT + "/mcp?projectId=_tenant";
        token = new BrainAuthClient(baseUrl, TENANT, USERNAME, PASSWORD).mint();
    }

    @Test
    void initialize_negotiatesProtocolAndAdvertisesTools() throws Exception {
        Map<String, Object> result = resultOf(rpc(
                "{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"initialize\","
                        + "\"params\":{\"protocolVersion\":\"2025-06-18\","
                        + "\"capabilities\":{},\"clientInfo\":{\"name\":\"e2e\"}}}",
                token));

        assertThat(result.get("protocolVersion")).isEqualTo("2025-06-18");
        assertThat(asMap(result.get("capabilities"))).containsKey("tools");
        assertThat(asMap(result.get("serverInfo"))).containsEntry("name", "vance-brain");
    }

    @Test
    void toolsList_returnsNonEmptyCatalogueInMcpShape() throws Exception {
        Map<String, Object> result = resultOf(rpc(
                "{\"jsonrpc\":\"2.0\",\"id\":2,\"method\":\"tools/list\"}", token));

        @SuppressWarnings("unchecked")
        List<Map<String, Object>> tools = (List<Map<String, Object>>) result.get("tools");
        assertThat(tools).as("catalogue should not be empty").isNotEmpty();

        Map<String, Object> currentTime = tools.stream()
                .filter(t -> "current_time".equals(t.get("name")))
                .findFirst()
                .orElseThrow(() -> new AssertionError(
                        "built-in current_time should be exposed via tools/list"));
        assertThat(currentTime.get("description")).asString().isNotBlank();
        assertThat(asMap(currentTime.get("inputSchema")))
                .as("MCP requires an object inputSchema")
                .containsEntry("type", "object")
                .containsKey("properties");
    }

    @Test
    void toolsCall_currentTime_returnsTextContentWithoutError() throws Exception {
        Map<String, Object> result = resultOf(rpc(
                "{\"jsonrpc\":\"2.0\",\"id\":3,\"method\":\"tools/call\","
                        + "\"params\":{\"name\":\"current_time\",\"arguments\":{}}}",
                token));

        assertThat(result).containsEntry("isError", false);
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> content = (List<Map<String, Object>>) result.get("content");
        assertThat(content).hasSize(1);
        assertThat(content.get(0)).containsEntry("type", "text");
        // current_time returns {iso, epochSeconds, zone} — serialised as JSON text.
        assertThat(content.get(0).get("text")).asString().contains("iso").contains("epochSeconds");
    }

    @Test
    void unknownMethod_yieldsMethodNotFound() throws Exception {
        HttpResponse<String> r = rpc(
                "{\"jsonrpc\":\"2.0\",\"id\":4,\"method\":\"resources/list\"}", token);
        assertThat(r.statusCode()).isEqualTo(200);

        Map<String, Object> body = parse(r.body());
        Map<String, Object> error = asMap(body.get("error"));
        assertThat(error).as("unknown method must be a JSON-RPC error").isNotNull();
        assertThat(((Number) error.get("code")).intValue()).isEqualTo(-32601);
    }

    @Test
    void request_withoutBearer_isRejected() throws Exception {
        HttpResponse<String> r = rpc(
                "{\"jsonrpc\":\"2.0\",\"id\":5,\"method\":\"tools/list\"}", /*bearer*/ null);
        assertThat(r.statusCode())
                .as("MCP endpoint must require authentication")
                .isEqualTo(401);
    }

    // ──────────────────── helpers ────────────────────

    private HttpResponse<String> rpc(String body, @Nullable String bearer) throws Exception {
        HttpRequest.Builder b = HttpRequest.newBuilder(URI.create(mcpUrl))
                .timeout(Duration.ofSeconds(20))
                .header("Content-Type", "application/json")
                .header("Accept", "application/json, text/event-stream")
                .POST(HttpRequest.BodyPublishers.ofString(body));
        if (bearer != null) {
            b.header("Authorization", "Bearer " + bearer);
        }
        return http.send(b.build(), HttpResponse.BodyHandlers.ofString());
    }

    private Map<String, Object> resultOf(HttpResponse<String> r) {
        assertThat(r.statusCode())
                .as("expected 200, body=%s", r.body())
                .isEqualTo(200);
        Map<String, Object> body = parse(r.body());
        assertThat(body)
                .as("JSON-RPC response should carry a result, not an error: %s", r.body())
                .doesNotContainKey("error");
        return asMap(body.get("result"));
    }

    @SuppressWarnings("unchecked")
    private Map<String, Object> parse(String body) {
        return json.readValue(body, Map.class);
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> asMap(Object value) {
        return (Map<String, Object>) value;
    }
}
