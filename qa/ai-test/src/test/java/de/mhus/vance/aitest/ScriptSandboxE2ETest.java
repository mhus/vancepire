package de.mhus.vance.aitest;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assumptions.assumeThat;

import de.mhus.vance.api.scripts.ScriptExecutionStatus;
import de.mhus.vance.brain.VanceBrainApplication;
import de.mhus.vance.brain.script.ScriptEngineProperties;
import de.mhus.vance.brain.script.ScriptSandboxLimits;
import de.mhus.vance.brain.script.cortex.ScriptCortexExecutionService;
import de.mhus.vance.shared.net.SsrfGuard;
import java.time.Duration;
import java.util.Map;
import java.util.Optional;
import org.graalvm.polyglot.Engine;
import org.graalvm.polyglot.HostAccess;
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
 * End-to-end probe for the script hardening of {@code planning/multi-tenant-isolation.md}
 * Part 1, through the real Script Cortex pipeline with the production Spring wiring
 * (shared engine, shared HostAccess, {@code vance.script.limits.*} defaults, the egress
 * guard as configured at boot).
 *
 * <ul>
 *   <li>CPU limit: a busy loop is stopped by {@code @maxCpuTime}, not by the wall clock.</li>
 *   <li>Heap limit: an allocation loop is stopped by {@code @maxHeapMemory} — only on a
 *       runtime that supports it (Oracle GraalVM); skipped elsewhere.</li>
 *   <li>String limit: one huge string fails with a {@code RangeError}.</li>
 *   <li>The startup self-test passes against the context's engine.</li>
 *   <li>Network through tools: a script that points {@code web_fetch} at the cloud
 *       metadata address is refused by the egress guard.</li>
 * </ul>
 *
 * <p>No LLM involved. Latency: Spring boot plus a few seconds of deliberately burnt CPU.
 */
@SpringBootTest(classes = VanceBrainApplication.class, webEnvironment = SpringBootTest.WebEnvironment.DEFINED_PORT)
@ActiveProfiles("aitest")
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@Tag("it")
class ScriptSandboxE2ETest {

    private static final String TENANT = "acme";
    private static final String PROJECT = "instant-hole-script-sandbox";
    private static final String USERNAME = "wile.coyote";

    private static final Duration RUN_TIMEOUT = Duration.ofSeconds(60);

    @Autowired
    private ScriptCortexExecutionService executionService;

    @Autowired
    private de.mhus.vance.shared.project.ProjectService projectService;

    @Autowired
    private Engine engine;

    @Autowired
    private HostAccess hostAccess;

    @Autowired
    private ScriptEngineProperties scriptProperties;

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
            projectService.create(TENANT, PROJECT, "Script sandbox probe", null, null);
        }
    }

    @Test
    void cpuLimit_stopsBusyLoopBeforeTheWallClock() throws Exception {
        // Each iteration is one statement but milliseconds of CPU inside a
        // builtin, so the statement limit cannot be what stops the loop.
        String code = """
                /**
                 * @statements 100000000
                 * @maxCpuTime 2s
                 */
                const s = 'abcdefghij'.repeat(20000);
                while (true) { s.split('').reverse().join(''); }
                """;

        long start = System.nanoTime();
        ScriptExecutionStatus status = runToEnd(code, Duration.ofSeconds(30));
        Duration took = Duration.ofNanos(System.nanoTime() - start);

        assertThat(status.getState()).isEqualTo("failed");
        // The wording differs per runtime ("CPU time" on Oracle GraalVM, an
        // interrupt on Temurin); the duration shows which limit fired.
        assertThat(status.getErrorMessage()).contains("resource limit");
        assertThat(took)
                .as("stopped by the 2s CPU limit, well before the 30s wall clock")
                .isBetween(Duration.ofSeconds(2), Duration.ofSeconds(20));
    }

    @Test
    void heapLimit_stopsAllocationLoop() throws Exception {
        assumeThat(ScriptSandboxLimits.detect(engine, hostAccess, scriptProperties)
                        .heapLimitSupported())
                .as("heap limit needs the Oracle GraalVM runtime")
                .isTrue();
        String code = """
                /**
                 * @statements 100000000
                 * @maxHeapMemory 32MB
                 */
                const a = [];
                while (true) { a.push({ s: 'x' + a.length }); }
                """;

        ScriptExecutionStatus status = runToEnd(code, Duration.ofSeconds(30));

        assertThat(status.getState()).isEqualTo("failed");
        assertThat(status.getErrorMessage()).contains("heap memory");
    }

    @Test
    void stringLimit_hugeStringRaisesRangeError() throws Exception {
        ScriptExecutionStatus status = runToEnd("'x'.repeat(64 * 1024 * 1024).length", Duration.ofSeconds(30));

        assertThat(status.getState()).isEqualTo("failed");
        assertThat(status.getErrorMessage()).contains("Invalid string length");
    }

    @Test
    void selfTest_passesOnTheContextEngine() {
        ScriptSandboxLimits.SelfTestResult result = ScriptSandboxLimits.selfTest(engine, hostAccess);

        assertThat(result.cpuLimitEnforced()).isTrue();
        assertThat(result.passed()).isTrue();
    }

    @Test
    void webFetchToMetadataAddress_isRefusedByTheEgressGuard() throws Exception {
        String code = """
                let out;
                try {
                    vance.tools.call('web_fetch', { url: 'http://169.254.169.254/latest/meta-data/' });
                    out = 'fetched';
                } catch (e) {
                    out = String(e);
                }
                out;
                """;

        // The aitest profile opens the guard (allow-private) so the mock servers on 127.0.0.1 are
        // reachable; this probe is about the guard itself, so close it for the run and restore it.
        boolean allowPrivate = SsrfGuard.isAllowPrivate();
        SsrfGuard.setAllowPrivate(false);
        ScriptExecutionStatus status;
        try {
            status = runToEnd(code, Duration.ofSeconds(30));
        } finally {
            SsrfGuard.setAllowPrivate(allowPrivate);
        }

        assertThat(status.getState())
                .as("the script catches the refusal itself — errorMessage='%s'", status.getErrorMessage())
                .isEqualTo("finished");
        assertThat(String.valueOf(status.getResultValue())).contains("blocked address");
    }

    private ScriptExecutionStatus runToEnd(String code, Duration scriptTimeout) throws Exception {
        String executionId = executionService.start(new ScriptCortexExecutionService.StartRequest(
                TENANT, PROJECT, USERNAME, code, "sandbox-probe.js", Map.of(), scriptTimeout.toMillis()));
        boolean done = pollUntil(RUN_TIMEOUT, () -> {
            Optional<ScriptExecutionStatus> st = executionService.getStatus(executionId);
            return st.isPresent() && !"running".equals(st.get().getState());
        });
        assertThat(done).as("execution must terminate within %s", RUN_TIMEOUT).isTrue();
        return executionService.getStatus(executionId).orElseThrow();
    }

    private static boolean pollUntil(Duration timeout, java.util.function.BooleanSupplier check)
            throws InterruptedException {
        long deadline = System.nanoTime() + timeout.toNanos();
        while (System.nanoTime() < deadline) {
            if (check.getAsBoolean()) return true;
            Thread.sleep(250);
        }
        return false;
    }
}
