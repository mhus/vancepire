package de.mhus.vance.aitest;

import static org.assertj.core.api.Assertions.assertThat;

import de.mhus.vance.api.scripts.ScriptExecutionStatus;
import de.mhus.vance.brain.VanceBrainApplication;
import de.mhus.vance.brain.script.cortex.ScriptCortexExecutionService;
import de.mhus.vance.shared.document.DocumentDocument;
import de.mhus.vance.shared.document.DocumentService;
import de.mhus.vance.shared.permission.WriteActor;
import java.time.Duration;
import java.util.Optional;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

/**
 * End-to-end probe for the Script Cortex execute pipeline — the new
 * surface introduced by {@code planning/archive/script-cortex.md}.
 *
 * <p>No LLM involved. The test
 *
 * <ol>
 *   <li>persists a hand-written {@code .js} document with
 *       {@code kind="script"} through {@link DocumentService},</li>
 *   <li>submits it to {@link ScriptCortexExecutionService} with
 *       {@code args={"n":7}},</li>
 *   <li>polls {@link ScriptCortexExecutionService#getStatus} until the
 *       execution terminates, and</li>
 *   <li>asserts the captured result is {@code 49} and that
 *       {@code console.log} output landed in the buffered log
 *       channel.</li>
 * </ol>
 *
 * <p>Doesn't go through the HTTP layer — Spring's beans are wired
 * up by {@code @SpringBootTest} and we drive them in-process, so the
 * test avoids the JWT-auth dance. The REST controller layer is a
 * thin shim over these services; if this test passes the controller
 * will too.
 *
 * <p>Latency: ~5s — Spring context boot dominates.
 */
@SpringBootTest(
        classes = VanceBrainApplication.class,
        webEnvironment = SpringBootTest.WebEnvironment.DEFINED_PORT)
@ActiveProfiles("aitest")
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@Tag("it")
class ScriptCortexExecuteE2ETest {

    private static final String TENANT = "acme";
    private static final String PROJECT = "instant-hole-script-cortex";
    private static final String USERNAME = "wile.coyote";

    private static final Duration RUN_TIMEOUT = Duration.ofSeconds(30);

    @Autowired private DocumentService documentService;
    @Autowired private ScriptCortexExecutionService executionService;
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
                    TENANT, PROJECT, "Script Cortex execute probe", null, null);
        }
    }

    @Test
    void cortex_executesPersistedScriptAndReturnsValue() throws Exception {
        String code = """
                console.log('about to square', args.n);
                var result = args.n * args.n;
                console.log('squared =', result);
                result;
                """;

        DocumentDocument doc = documentService.createText(
                TENANT, PROJECT, "math/square.js",
                "Square",
                java.util.List.of(),
                code,
                USERNAME, WriteActor.SYSTEM);
        documentService.setKind(doc.getId(), "script", WriteActor.SYSTEM);

        ScriptCortexExecutionService.StartRequest req =
                new ScriptCortexExecutionService.StartRequest(
                        TENANT, PROJECT, USERNAME,
                        code,
                        doc.getPath(),
                        java.util.Map.of("n", 7),
                        /*timeoutMs*/ 10_000L);
        String executionId = executionService.start(req);

        boolean done = pollUntil(RUN_TIMEOUT, () -> {
            Optional<ScriptExecutionStatus> st = executionService.getStatus(executionId);
            return st.isPresent()
                    && !"running".equals(st.get().getState());
        });
        assertThat(done)
                .as("Cortex execution must terminate within %s", RUN_TIMEOUT)
                .isTrue();

        ScriptExecutionStatus status = executionService.getStatus(executionId).orElseThrow();

        // ── Final state: finished (not failed, not cancelled).
        assertThat(status.getState())
                .as("Execution must finish cleanly — errorMessage='%s'",
                        status.getErrorMessage())
                .isEqualTo("finished");

        // ── Result roundtrips through GraalJS as a Number (Long/Integer
        // depending on the value), mapped to a JSON-friendly Java object.
        Object value = status.getResultValue();
        assertThat(value)
                .as("Result must be numeric — was %s (class %s)",
                        value, value == null ? "null" : value.getClass())
                .isInstanceOfAny(Long.class, Integer.class, Double.class);
        long numeric = ((Number) value).longValue();
        assertThat(numeric)
                .as("args.n=7 squared should be 49 — captured logs: %s",
                        status.getLogBuffer())
                .isEqualTo(49L);

        // ── Console.log lines were captured and tagged with the stream
        // name. We logged twice in the script, so the buffer should
        // carry both lines.
        assertThat(status.getLogBuffer())
                .as("console.log must be captured into the log buffer")
                .anyMatch(line -> line.contains("about to square"))
                .anyMatch(line -> line.contains("squared = 49"));
    }

    @Test
    void cortex_cancelInterruptsLongRunningScript() throws Exception {
        // Long-running loop. GraalJS enforces a per-execution statement
        // budget (default 1M, configurable via @statements pragma) and
        // simply terminates the script once it's exhausted — that would
        // race the cancel() call to "failed" before the test gets to
        // interrupt. Raise the budget to the configured max so the loop
        // genuinely runs longer than the test's wait window, giving
        // cancel() a real running execution to interrupt.
        String code = """
                /**
                 * @statements 100000000
                 */
                var i = 0;
                while (true) {
                    i++;
                    if (i % 1000000 === 0) {
                        // give the watchdog a chance to interrupt
                    }
                }
                """;

        ScriptCortexExecutionService.StartRequest req =
                new ScriptCortexExecutionService.StartRequest(
                        TENANT, PROJECT, USERNAME,
                        code,
                        "infinite.js",
                        java.util.Map.of(),
                        /*timeoutMs*/ 30_000L);
        String executionId = executionService.start(req);

        // Wait for the worker to actually reach "running" rather than
        // sleeping a fixed wall-clock — a cold JVM with GraalJS init
        // and engine warm-up can blow past 500 ms before the eval
        // starts.
        boolean running = pollUntil(Duration.ofSeconds(10), () -> {
            Optional<ScriptExecutionStatus> st =
                    executionService.getStatus(executionId);
            return st.isPresent() && "running".equals(st.get().getState());
        });
        assertThat(running)
                .as("Execution should reach 'running' before we cancel")
                .isTrue();

        boolean cancelled = executionService.cancel(executionId);
        assertThat(cancelled)
                .as("cancel() must report success while the script is still running")
                .isTrue();

        boolean done = pollUntil(Duration.ofSeconds(10), () -> {
            Optional<ScriptExecutionStatus> st = executionService.getStatus(executionId);
            return st.isPresent()
                    && !"running".equals(st.get().getState());
        });
        assertThat(done)
                .as("Cancelled execution must reach a terminal state quickly")
                .isTrue();

        ScriptExecutionStatus status = executionService.getStatus(executionId).orElseThrow();
        assertThat(status.getState())
                .as("Cancelled execution should land in 'cancelled' (preferred) "
                        + "or 'failed' (GraalJS sometimes reports the interrupt "
                        + "as a regular ScriptExecutionException) — actual: %s, "
                        + "error='%s'",
                        status.getState(), status.getErrorMessage())
                .isIn("cancelled", "failed");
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
