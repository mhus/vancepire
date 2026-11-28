package de.mhus.vance.aitest;

import static org.assertj.core.api.Assertions.assertThat;

import com.mongodb.client.model.Filters;
import de.mhus.vance.brain.VanceBrainApplication;
import de.mhus.vance.brain.hactar.HactarEngine;
import de.mhus.vance.brain.thinkengine.ThinkEngineService;
import de.mhus.vance.shared.document.DocumentDocument;
import de.mhus.vance.shared.document.DocumentService;
import de.mhus.vance.shared.permission.WriteActor;
import de.mhus.vance.shared.session.SessionService;
import de.mhus.vance.shared.thinkprocess.ThinkProcessDocument;
import de.mhus.vance.shared.thinkprocess.ThinkProcessService;
import de.mhus.vance.shared.user.UserService;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.bson.Document;
import org.bson.types.ObjectId;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.data.mongodb.core.MongoTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

/**
 * End-to-end probe for Hactar v2's executor pipeline. Replaces the
 * legacy {@code HactarBasicScriptE2ETest} that exercised the
 * pre-Phase-3 drafting flow — Hactar no longer authors scripts.
 *
 * <p>Flow:
 *
 * <pre>
 *   {scriptRef} → LOADING → EXECUTING → DONE
 * </pre>
 *
 * <p>No LLM involved — the script body is hand-written into a
 * project document, then Hactar is spawned with that path as
 * {@code scriptRef}. The test verifies:
 *
 * <ul>
 *   <li>{@code LoadingPhase} successfully loads the body and passes
 *       the minimal {@code HactarService.validate} gate (parse +
 *       JSDoc header).</li>
 *   <li>{@code ExecutingPhase} runs the body via the GraalJS
 *       executor with {@code args.n=7} as binding.</li>
 *   <li>{@code state.executionResult} carries the squared value
 *       ({@code 49}).</li>
 *   <li>{@code state.status} reaches {@code DONE}.</li>
 * </ul>
 *
 * <p>Latency: ~5-10s — Spring context boot dominates.
 */
@SpringBootTest(
        classes = VanceBrainApplication.class,
        webEnvironment = SpringBootTest.WebEnvironment.DEFINED_PORT)
@ActiveProfiles("aitest")
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@Tag("it")
class HactarExecutorE2ETest {

    private static final String TENANT = "acme";
    private static final String PROJECT = "instant-hole-hactar-v2";
    private static final String USERNAME = "wile.coyote";
    private static final String PROCESS_NAME = "hactar-square";
    private static final String SCRIPT_PATH = "scripts/square.js";

    private static final String SCRIPT_BODY = """
            /**
             * @description Square the number passed in args.n
             * @timeout 30s
             */
            (function () {
                return args.n * args.n;
            })();
            """;

    private static final Duration RUN_TIMEOUT = Duration.ofMinutes(1);

    @Autowired private MongoTemplate mongo;
    @Autowired private DocumentService documentService;
    @Autowired private SessionService sessionService;
    @Autowired private UserService userService;
    @Autowired private ThinkProcessService thinkProcessService;
    @Autowired private ThinkEngineService thinkEngineService;
    @Autowired private de.mhus.vance.shared.project.ProjectService projectService;

    @DynamicPropertySource
    static void mongoProperties(DynamicPropertyRegistry registry) {
        AbstractAiTest.wipeAiTestArtifacts();
        MongoFixture.start();
        registry.add("spring.mongodb.uri", MongoFixture::uri);
        registry.add("spring.mongodb.database", () -> MongoFixture.DATABASE);
    }

    @BeforeAll
    void setUp() {
        if (projectService.findByTenantAndName(TENANT, PROJECT).isEmpty()) {
            projectService.create(
                    TENANT, PROJECT, "Hactar v2 executor probe", null, null);
        }
        // Idempotent — re-runs of the test reuse the same document.
        if (documentService.findByPath(TENANT, PROJECT, SCRIPT_PATH).isEmpty()) {
            DocumentDocument doc = documentService.createText(
                    TENANT, PROJECT, SCRIPT_PATH,
                    "Square",
                    List.of(),
                    SCRIPT_BODY,
                    USERNAME, WriteActor.SYSTEM);
            documentService.setKind(doc.getId(), "script", WriteActor.SYSTEM);
        }
    }

    @Test
    void hactar_loadsValidatesExecutesPersistedScript() throws Exception {
        var user = userService.findByTenantAndName(TENANT, USERNAME).orElseThrow();
        var session = sessionService.create(
                TENANT, user.getId(), PROJECT,
                "hactar-exec", "default", "ai-test", null);

        Map<String, Object> engineParams = new LinkedHashMap<>();
        engineParams.put(HactarEngine.SCRIPT_REF_KEY, SCRIPT_PATH);
        engineParams.put(HactarEngine.SCRIPT_PARAMS_KEY, Map.of("n", 7));

        ThinkProcessDocument process = thinkProcessService.create(
                TENANT, PROJECT, session.getSessionId(),
                PROCESS_NAME,
                HactarEngine.NAME, HactarEngine.VERSION,
                "Hactar v2 executor E2E",
                "Run scripts/square.js with args.n=7",
                /*parentProcessId*/ null,
                engineParams, /*recipeName*/ null,
                /*promptOverride*/ null,
                /*promptOverrideAppend*/ null,
                /*promptMode*/ null,
                /*dataRelayCorrectionOverride*/ null,
                /*allowedToolsOverride*/ null,
                /*connectionProfile*/ null,
                /*defaultActiveSkills*/ List.of(),
                /*allowedSkillsOverride*/ null);

        thinkEngineService.start(process);

        boolean closed = pollUntil(RUN_TIMEOUT, () -> {
            Document fresh = readProcess(process.getId());
            return fresh != null && "CLOSED".equals(fresh.getString("status"));
        });
        assertThat(closed)
                .as("Hactar must reach CLOSED status within %s", RUN_TIMEOUT)
                .isTrue();

        Document fresh = readProcess(process.getId());
        @SuppressWarnings("unchecked")
        Map<String, Object> ep = (Map<String, Object>) fresh.get("engineParams");
        @SuppressWarnings("unchecked")
        Map<String, Object> state = (Map<String, Object>) ep.get(
                HactarEngine.STATE_KEY);

        // ── End-state pinned. DONE means: LOADING fetched the body,
        // validate passed, EXECUTING ran the script with args.n=7.
        assertThat(state.get("status"))
                .as("Final Hactar status — failureReason='%s', "
                                + "validationIssues=%s",
                        state.get("failureReason"),
                        state.get("validationIssues"))
                .isEqualTo("DONE");

        // ── Body loaded.
        assertThat(state.get("scriptBody"))
                .asString()
                .as("LOADING must populate scriptBody")
                .contains("args.n * args.n");

        // ── Validation issues empty (no warnings on a clean script).
        Object issues = state.get("validationIssues");
        assertThat(issues)
                .as("Clean script should have no validation issues")
                .isInstanceOf(java.util.List.class);
        assertThat((java.util.List<?>) issues).isEmpty();

        // ── Execution actually happened, args binding worked.
        Object result = state.get("executionResult");
        assertThat(result)
                .as("executionResult must be numeric — value=%s class=%s",
                        result, result == null ? "null" : result.getClass())
                .isInstanceOfAny(Long.class, Integer.class, Double.class);
        long numeric = ((Number) result).longValue();
        assertThat(numeric)
                .as("args.n=7 squared should be 49")
                .isEqualTo(49L);
    }

    // ──────────────────── helpers ────────────────────

    private Document readProcess(String id) {
        return mongo.getCollection("think_processes")
                .find(Filters.eq("_id", new ObjectId(id)))
                .first();
    }

    private static boolean pollUntil(Duration timeout,
            java.util.function.BooleanSupplier check) throws InterruptedException {
        long deadline = System.nanoTime() + timeout.toNanos();
        while (System.nanoTime() < deadline) {
            if (check.getAsBoolean()) return true;
            Thread.sleep(500);
        }
        return false;
    }
}
