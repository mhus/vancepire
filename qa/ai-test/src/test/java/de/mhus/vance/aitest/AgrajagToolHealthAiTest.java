package de.mhus.vance.aitest;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.mongodb.client.model.Filters;
import de.mhus.vance.brain.VanceBrainApplication;
import de.mhus.vance.brain.tools.ToolDispatcher;
import de.mhus.vance.brain.tools.ToolSource;
import de.mhus.vance.shared.toolhealth.ToolHealthService;
import de.mhus.vance.toolpack.Tool;
import de.mhus.vance.toolpack.ToolException;
import de.mhus.vance.toolpack.ToolInvocationContext;
import java.net.ConnectException;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import org.bson.Document;
import org.bson.conversions.Bson;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.data.mongodb.core.MongoTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

/**
 * End-to-end coverage of the tool-not-available pipeline: a mock
 * ToolSource is injected as a Spring bean so each test can register a
 * fake tool whose {@code invoke()} throws a controlled exception. The
 * test then calls {@link ToolDispatcher} directly and asserts what the
 * synchronous {@code AgrajagChecker} (and, for UNCLEAR cases, the
 * asynchronous LLM-driven {@code AgrajagEngine}) wrote to the
 * {@code tool_health} Mongo collection.
 *
 * <p>The LLM path costs real provider credits — keys come from
 * {@code confidential/init-settings.yaml}, same as every other ai-test.
 * Without keys the LLM-dependent test ({@code unclear_5xx_*}) will
 * fall back to the engine's DEGRADED fallback path, which still
 * exercises the spawn pipeline.
 */
@SpringBootTest(
        classes = VanceBrainApplication.class,
        webEnvironment = SpringBootTest.WebEnvironment.DEFINED_PORT)
@ActiveProfiles("aitest")
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@Import(AgrajagToolHealthAiTest.MockToolConfig.class)
@Tag("it")
class AgrajagToolHealthAiTest {

    private static final String TENANT = "acme";
    private static final String PROJECT = "instant-hole";
    private static final String USER = "wile.coyote";
    private static final String SESSION = "sess-test-toolhealth";
    private static final String PROCESS = "proc-test-toolhealth";

    @DynamicPropertySource
    static void mongoProperties(DynamicPropertyRegistry registry) {
        MongoFixture.start();
        registry.add("spring.mongodb.uri", MongoFixture::uri);
        registry.add("spring.mongodb.database", () -> MongoFixture.DATABASE);
    }

    @Autowired private ToolDispatcher dispatcher;
    @Autowired private ToolHealthService healthService;
    @Autowired private MongoTemplate mongo;
    @Autowired private MockToolSource mockTools;

    @BeforeEach
    void wipeHealth() {
        mongo.getCollection("tool_health").drop();
        // Also wipe think_processes: the LLM-classify test spawns real
        // agrajag diagnose processes, and the sync-path tests assert
        // spawnedAgrajagProcesses().isEmpty(). Without this drop those
        // leftover processes leak across methods (PER_CLASS instance +
        // shared Mongo) and fail the sync-path tests depending on JUnit
        // method order.
        mongo.getCollection("think_processes").drop();
        mockTools.reset();
    }

    // ───────────────────────────────────────────────────────────── 1) Sync path

    @Test
    void connectException_writesProjectScopeDownDirectly_noLlm() throws Exception {
        mockTools.register("mock_connect_refused", params -> {
            throw new ToolException("MCP connect failed",
                    new ConnectException("Connection refused"));
        });

        assertThatThrownBy(() -> dispatcher.invoke(
                "mock_connect_refused", Map.of(), ctx()))
                .isInstanceOf(ToolException.class);

        Document doc = pollForOne("tool_health",
                Filters.and(
                        Filters.eq("tenantId", TENANT),
                        Filters.eq("toolName", "mock_connect_refused")),
                Duration.ofSeconds(10));

        assertThat(doc).as("health entry should exist after ConnectException").isNotNull();
        assertThat(doc.getString("status")).isEqualTo("DOWN");
        assertThat(doc.getString("scope")).isEqualTo("PROJECT");
        assertThat(doc.getString("scopeId")).isEqualTo(PROJECT);
        assertThat(doc.getString("lastClassification"))
                .isEqualTo("TECHNICALLY_BROKEN");
        // No Agrajag process should have been spawned for this clear case.
        assertThat(spawnedAgrajagProcesses()).isEmpty();
    }

    @Test
    void http403_setsUserScopeCooldown_noStatusUpdate_noLlm() throws Exception {
        mockTools.register("mock_jira_create", params -> {
            throw new ToolException("Forbidden (HTTP 403) — caller lacks scope");
        });

        assertThatThrownBy(() -> dispatcher.invoke(
                "mock_jira_create", Map.of(), ctx()))
                .isInstanceOf(ToolException.class);

        // Cooldown lives on a USER-scope doc (since classification was
        // USER_PERMISSION). No status change — the doc may exist purely
        // to hold the cooldown entry.
        Document doc = pollForOne("tool_health",
                Filters.and(
                        Filters.eq("tenantId", TENANT),
                        Filters.eq("toolName", "mock_jira_create"),
                        Filters.eq("scope", "USER")),
                Duration.ofSeconds(10));
        assertThat(doc).as("USER-scope doc with cooldown should be present")
                .isNotNull();
        assertThat(doc.getString("status")).isEqualTo("OK");
        @SuppressWarnings("unchecked")
        List<Document> cooldowns = (List<Document>) doc.get("cooldowns");
        assertThat(cooldowns).isNotEmpty();
        assertThat(cooldowns.get(0).getString("errorSignature")).isEqualTo("http-403");
        assertThat(cooldowns.get(0).getString("userId")).isEqualTo(USER);

        assertThat(spawnedAgrajagProcesses()).isEmpty();
    }

    @Test
    void successfulCall_clearsPreviousCooldownAndStatus() throws Exception {
        // Seed a DOWN entry the same way a real failure would.
        healthService.markUnavailable(
                TENANT, de.mhus.vance.api.toolhealth.ToolHealthScope.PROJECT,
                PROJECT, "mock_ok",
                de.mhus.vance.api.toolhealth.ToolHealthClassification.TECHNICALLY_BROKEN,
                null, "seeded", "test");
        mockTools.register("mock_ok", params -> Map.of("ok", true));

        Map<String, Object> result = dispatcher.invoke(
                "mock_ok", Map.of(), ctx());
        assertThat(result).containsEntry("ok", true);

        Document doc = pollUntilCondition("tool_health",
                Filters.and(
                        Filters.eq("tenantId", TENANT),
                        Filters.eq("toolName", "mock_ok"),
                        Filters.eq("scope", "PROJECT")),
                d -> "OK".equals(d.getString("status")),
                Duration.ofSeconds(10));
        assertThat(doc).as("status should flip to OK after successful call").isNotNull();
    }

    // ───────────────────────────────────────────────────────── 2) UNCLEAR → LLM

    @Test
    void unclear_5xx_spawnsAgrajagAndLlmClassifies() throws Exception {
        mockTools.register("mock_unclear_5xx", params -> {
            throw new ToolException("Tool 'mock_unclear_5xx' failed: HTTP 502 bad gateway");
        });

        assertThatThrownBy(() -> dispatcher.invoke(
                "mock_unclear_5xx", Map.of(), ctx()))
                .isInstanceOf(ToolException.class);

        // The checker has classified this as UNCLEAR (http-5xx pattern)
        // and pushed an Agrajag spawn. The engine writes a verdict
        // asynchronously — give the LLM call generous slack.
        Document doc = pollUntilCondition("tool_health",
                Filters.and(
                        Filters.eq("tenantId", TENANT),
                        Filters.eq("toolName", "mock_unclear_5xx")),
                d -> d.getString("lastClassification") != null
                        && !"OK".equals(d.getString("status")),
                Duration.ofSeconds(180));

        assertThat(doc)
                .as("Agrajag should have written a verdict within 3 minutes")
                .isNotNull();
        assertThat(doc.getString("status")).isIn("DOWN", "DEGRADED");
        assertThat(doc.getString("lastClassification")).isNotBlank();
        assertThat(doc.getString("lastNote")).isNotBlank();

        // Verify at least one Agrajag process was created — the spawner
        // names them "diagnose-<toolName>-<uuid>".
        List<Document> agrajagProcs = spawnedAgrajagProcesses();
        assertThat(agrajagProcs)
                .as("a fook/agrajag diagnostic process should exist")
                .isNotEmpty();
        Document proc = agrajagProcs.get(0);
        assertThat(proc.getString("name")).startsWith("diagnose-mock_unclear_5xx-");
        assertThat(proc.getString("thinkEngine")).isEqualTo("agrajag");
    }

    // ───────────────────────────────────────────────────────── helpers

    private ToolInvocationContext ctx() {
        return new ToolInvocationContext(TENANT, PROJECT, SESSION, PROCESS, USER);
    }

    private @Nullable Document pollForOne(
            String collection, Bson filter, Duration timeout) throws InterruptedException {
        long deadline = System.nanoTime() + timeout.toNanos();
        Document found = mongo.getCollection(collection).find(filter).first();
        while (found == null && System.nanoTime() < deadline) {
            Thread.sleep(500);
            found = mongo.getCollection(collection).find(filter).first();
        }
        return found;
    }

    private @Nullable Document pollUntilCondition(
            String collection, Bson filter,
            java.util.function.Predicate<Document> predicate,
            Duration timeout) throws InterruptedException {
        long deadline = System.nanoTime() + timeout.toNanos();
        while (System.nanoTime() < deadline) {
            Document d = mongo.getCollection(collection).find(filter).first();
            if (d != null && predicate.test(d)) return d;
            Thread.sleep(500);
        }
        return mongo.getCollection(collection).find(filter).first();
    }

    private List<Document> spawnedAgrajagProcesses() {
        List<Document> out = new java.util.ArrayList<>();
        mongo.getCollection("think_processes").find(
                        Filters.and(
                                Filters.eq("tenantId", TENANT),
                                Filters.eq("thinkEngine", "agrajag")))
                .into(out);
        return out;
    }

    // ───────────────────────────────────────────────────────── mock tools

    /**
     * Per-test mock {@link ToolSource}. Tests call {@link #register} from
     * inside the test method to install a tool whose invocation runs the
     * given callback (typically throwing a controlled exception).
     */
    static class MockToolSource implements ToolSource {

        private final Map<String, MockTool> byName = new ConcurrentHashMap<>();

        @Override public String sourceId() { return "aitest-mock"; }

        @Override public List<Tool> tools(ToolInvocationContext ctx) {
            return List.copyOf(byName.values());
        }

        @Override public Optional<Tool> find(String name, ToolInvocationContext ctx) {
            return Optional.ofNullable(byName.get(name));
        }

        void register(String name, ToolBody body) {
            byName.put(name, new MockTool(name, body));
        }

        void reset() {
            byName.clear();
        }
    }

    interface ToolBody {
        Map<String, Object> invoke(Map<String, Object> params);
    }

    static class MockTool implements Tool {
        private final String name;
        private final ToolBody body;
        MockTool(String name, ToolBody body) { this.name = name; this.body = body; }
        @Override public String name() { return name; }
        @Override public String description() { return "Mock tool for ai-test (always controlled outcome)."; }
        @Override public boolean primary() { return true; }
        @Override public Map<String, Object> paramsSchema() {
            return Map.of("type", "object", "properties", new LinkedHashMap<>(), "required", List.of());
        }
        @Override
        public Map<String, Object> invoke(Map<String, Object> params, ToolInvocationContext ctx) {
            return body.invoke(params);
        }
    }

    @TestConfiguration
    static class MockToolConfig {
        @Bean
        MockToolSource mockToolSource() {
            return new MockToolSource();
        }
    }
}
