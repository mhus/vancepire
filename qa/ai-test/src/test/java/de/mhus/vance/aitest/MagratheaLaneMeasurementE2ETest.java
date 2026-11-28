package de.mhus.vance.aitest;

import static org.assertj.core.api.Assertions.assertThat;

import de.mhus.vance.api.magrathea.MagratheaProcessDto;
import de.mhus.vance.api.magrathea.MagratheaRunStatus;
import de.mhus.vance.brain.VanceBrainApplication;
import de.mhus.vance.brain.magrathea.MagratheaWorkflowService;
import de.mhus.vance.brain.project.ProjectLifecycleService;
import de.mhus.vance.brain.tools.ToolSource;
import de.mhus.vance.shared.document.DocumentService;
import de.mhus.vance.shared.magrathea.MagratheaStateProjector;
import de.mhus.vance.shared.permission.WriteActor;
import de.mhus.vance.toolpack.Tool;
import de.mhus.vance.toolpack.ToolInvocationContext;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import org.bson.Document;
import org.junit.jupiter.api.BeforeAll;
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
 * Measures what the single-thread project lane costs (planning/archive/magrathea-praxistauglichkeit.md §3.5, §8.2 E).
 *
 * <p>Every synchronous Magrathea step of a project — a tool call, a condition, the writing of a
 * result — runs on one thread per project. This test does not judge that; it measures it, so the
 * decision whether to change it rests on numbers. It prints a table and asserts only that every
 * run ended {@code DONE}. {@code manual}: run it by name ({@code scripts/qa.sh MagratheaLaneMeasurementE2ETest}),
 * it is not part of any lane. No LLM, only Mongo and the in-process Brain.
 *
 * <ol>
 *   <li><b>Blocking:</b> how long does a trivial run wait while a slow tool call holds the lane of its
 *       project — and, as a control, while the same call holds the lane of <em>another</em> project.</li>
 *   <li><b>Fast steps:</b> runs per second for runs that touch no outside service, all in one project
 *       against spread over six.</li>
 *   <li><b>Integration calls:</b> twenty runs that each call a service taking half a second, all in one
 *       project against spread over six (the n8n pattern: many small runs, each waiting on an API).</li>
 * </ol>
 */
@SpringBootTest(classes = VanceBrainApplication.class, webEnvironment = SpringBootTest.WebEnvironment.DEFINED_PORT)
@ActiveProfiles("aitest")
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@Import(MagratheaLaneMeasurementE2ETest.ProbeConfig.class)
@Tag("manual")
class MagratheaLaneMeasurementE2ETest {

    private static final String TENANT = "acme";
    private static final List<String> PROJECTS = List.of(
            "giant-slingshot",
            "instant-hole",
            "dehydrated-boulders",
            "rocket-powered-skates",
            "invisible-paint",
            "iron-seed");
    private static final Duration WAIT = Duration.ofMinutes(3);

    private static final String FAST_YAML = """
            description: two steps, nothing outside (lane measurement)
            start: first
            states:
              first:
                type: condition_task
                transitions:
                  - else: done
              done:
                type: terminal
                outcome: success
            """;

    private static final String CALL_YAML = """
            description: one call to a service that takes its time (lane measurement)
            start: call
            states:
              call:
                type: tool_task
                tool: lane_probe_sleep
                params:
                  ms: "${params.ms}"
                on:
                  success: done
              done:
                type: terminal
                outcome: success
            """;

    @Autowired
    private MongoTemplate mongo;

    @Autowired
    private DocumentService documentService;

    @Autowired
    private MagratheaWorkflowService workflowService;

    @Autowired
    private MagratheaStateProjector projector;

    @Autowired
    private ProjectLifecycleService projectLifecycleService;

    @DynamicPropertySource
    static void mongoProperties(DynamicPropertyRegistry registry) {
        AbstractAiTest.wipeAiTestArtifacts();
        MongoFixture.start();
        registry.add("spring.mongodb.uri", MongoFixture::uri);
        registry.add("spring.mongodb.database", () -> MongoFixture.DATABASE);
    }

    @BeforeAll
    void setUp() {
        mongo.getCollection("magrathea_journal").deleteMany(new Document());
        mongo.getCollection("magrathea_tasks").deleteMany(new Document());
        mongo.getCollection("magrathea_timers").deleteMany(new Document());
        for (String project : PROJECTS) {
            projectLifecycleService.bring(TENANT, project);
            define(project, "lane-fast", FAST_YAML);
            define(project, "lane-call", CALL_YAML);
        }
    }

    @Test
    void measure() throws Exception {
        // Warm up: class loading, Mongo connections, first lane threads.
        runAll(spread(List.of(PROJECTS.get(0)), "lane-fast", 20, Map.of()));
        runAll(spread(List.of(PROJECTS.get(0)), "lane-call", 2, Map.of("ms", 50)));

        StringBuilder out = new StringBuilder();
        out.append("\n=== Magrathea lane measurement ===\n");
        out.append("cores=")
                .append(Runtime.getRuntime().availableProcessors())
                .append(" java=")
                .append(System.getProperty("java.version"))
                .append("\n\n");

        // 1. Blocking
        long slowMs = 3000;
        out.append("1. A trivial run while a ").append(slowMs).append(" ms tool call holds a lane\n");
        long sameProject = blockedLatency(PROJECTS.get(0), PROJECTS.get(0), slowMs);
        long otherProject = blockedLatency(PROJECTS.get(1), PROJECTS.get(2), slowMs);
        out.append(String.format("   same project   : trivial run took %5d ms%n", sameProject));
        out.append(String.format("   other project  : trivial run took %5d ms   (control)%n%n", otherProject));

        // 2. Fast steps
        int fast = 300;
        out.append("2. ").append(fast).append(" runs of two trivial steps\n");
        Result one = runAll(spread(List.of(PROJECTS.get(0)), "lane-fast", fast, Map.of()));
        Result six = runAll(spread(PROJECTS, "lane-fast", fast, Map.of()));
        out.append(line("   one project    ", one));
        out.append(line("   six projects   ", six)).append("\n");

        // 3. Integration calls
        int calls = 20;
        long callMs = 500;
        out.append("3. ")
                .append(calls)
                .append(" runs, each calling a service that takes ")
                .append(callMs)
                .append(" ms\n");
        Result callsOne = runAll(spread(List.of(PROJECTS.get(0)), "lane-call", calls, Map.of("ms", callMs)));
        Result callsSix = runAll(spread(PROJECTS, "lane-call", calls, Map.of("ms", callMs)));
        out.append(line("   one project    ", callsOne));
        out.append(line("   six projects   ", callsSix));
        out.append(String.format("   (serial lower bound for one project: %d ms)%n", calls * callMs));

        System.out.println(out);
        assertThat(one.failed() + six.failed() + callsOne.failed() + callsSix.failed())
                .isZero();
    }

    // ──────────── measurements ────────────

    /** Latency of a trivial run in {@code fastIn} while a slow call holds the lane of {@code slowIn}. */
    private long blockedLatency(String slowIn, String fastIn, long slowMs) throws Exception {
        String slow = workflowService.start(TENANT, slowIn, "lane-call", Map.of("ms", slowMs), "measure");
        Thread.sleep(300); // the slow call is on the lane by now
        Instant t0 = Instant.now();
        String fast = workflowService.start(TENANT, fastIn, "lane-fast", Map.of(), "measure");
        awaitDone(fastIn, fast);
        long latency = Duration.between(t0, terminatedAt(fastIn, fast)).toMillis();
        awaitDone(slowIn, slow);
        return latency;
    }

    /** What one batch of runs did. */
    private record Result(int runs, long wallMs, long p50, long p95, long max, int failed) {}

    private record Started(String project, String runId, Instant requestedAt) {}

    private static String line(String label, Result r) {
        return String.format(
                "%s: %4d runs in %6d ms  = %6.1f runs/s   latency p50 %5d  p95 %5d  max %5d ms%n",
                label, r.runs(), r.wallMs(), r.runs() * 1000.0 / Math.max(1, r.wallMs()), r.p50(), r.p95(), r.max());
    }

    /**
     * Start {@code count} runs of {@code workflow}, spread round-robin over {@code projects}, all requested
     * at once from separate threads — a start itself waits for its project's lane.
     */
    private List<Future<Started>> spread(
            List<String> projects, String workflow, int count, Map<String, Object> params) {
        ExecutorService starters = Executors.newFixedThreadPool(Math.min(count, 64));
        List<Future<Started>> futures = new ArrayList<>();
        for (int i = 0; i < count; i++) {
            String project = projects.get(i % projects.size());
            futures.add(starters.submit(() -> {
                Instant requested = Instant.now();
                String runId = workflowService.start(TENANT, project, workflow, params, "measure");
                return new Started(project, runId, requested);
            }));
        }
        starters.shutdown();
        return futures;
    }

    private Result runAll(List<Future<Started>> futures) throws Exception {
        Instant t0 = Instant.now();
        List<Started> started = new ArrayList<>();
        for (Future<Started> f : futures) started.add(f.get());
        // Requested at roughly the same moment: the wall clock of the batch starts at the earliest request.
        Instant first = started.stream()
                .map(Started::requestedAt)
                .min(Instant::compareTo)
                .orElse(t0);
        int failed = 0;
        List<Long> latencies = new ArrayList<>();
        Instant last = first;
        for (Started s : started) {
            MagratheaRunStatus status = awaitTerminal(s.project(), s.runId());
            if (status != MagratheaRunStatus.DONE) failed++;
            Instant end = terminatedAt(s.project(), s.runId());
            latencies.add(Duration.between(s.requestedAt(), end).toMillis());
            if (end.isAfter(last)) last = end;
        }
        Collections.sort(latencies);
        long wall = Duration.between(first, last).toMillis();
        return new Result(
                started.size(),
                wall,
                percentile(latencies, 50),
                percentile(latencies, 95),
                latencies.isEmpty() ? 0 : latencies.get(latencies.size() - 1),
                failed);
    }

    private static long percentile(List<Long> sorted, int p) {
        if (sorted.isEmpty()) return 0;
        int index = (int) Math.ceil(p / 100.0 * sorted.size()) - 1;
        return sorted.get(Math.max(0, Math.min(index, sorted.size() - 1)));
    }

    // ──────────── plumbing ────────────

    private void define(String project, String name, String yaml) {
        documentService.createText(
                TENANT,
                project,
                "_vance/workflows/" + name + ".yaml",
                name,
                List.of("magrathea", "ai-test"),
                yaml,
                "ai-test",
                WriteActor.SYSTEM);
    }

    private void awaitDone(String project, String runId) throws Exception {
        assertThat(awaitTerminal(project, runId)).isEqualTo(MagratheaRunStatus.DONE);
    }

    private MagratheaRunStatus awaitTerminal(String project, String runId) throws Exception {
        long deadline = System.nanoTime() + WAIT.toNanos();
        while (System.nanoTime() < deadline) {
            MagratheaRunStatus status = workflowService.currentStatus(TENANT, project, runId);
            if (status == MagratheaRunStatus.DONE
                    || status == MagratheaRunStatus.FAILED
                    || status == MagratheaRunStatus.TERMINATED) {
                return status;
            }
            Thread.sleep(20);
        }
        throw new AssertionError("run " + runId + " did not end within " + WAIT);
    }

    private Instant terminatedAt(String project, String runId) {
        Optional<MagratheaProcessDto> snapshot = projector.project(TENANT, project, runId);
        return snapshot.map(MagratheaProcessDto::getTerminatedAt).orElseThrow();
    }

    // ──────────── the slow service ────────────

    /** A tool that takes its time, standing in for a call to an outside API. */
    @TestConfiguration
    static class ProbeConfig {
        @Bean
        ToolSource laneProbeToolSource() {
            Tool sleep = new Tool() {
                @Override
                public String name() {
                    return "lane_probe_sleep";
                }

                @Override
                public String description() {
                    return "Sleeps for ms milliseconds (lane measurement).";
                }

                @Override
                public boolean primary() {
                    return false;
                }

                @Override
                public Map<String, Object> paramsSchema() {
                    return Map.of("type", "object", "properties", Map.of("ms", Map.of("type", "integer")));
                }

                @Override
                public Map<String, Object> invoke(Map<String, Object> params, ToolInvocationContext ctx) {
                    long ms = params.get("ms") instanceof Number n ? n.longValue() : 0L;
                    try {
                        Thread.sleep(ms);
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                    }
                    return Map.of("slept", ms);
                }
            };
            return new ToolSource() {
                @Override
                public String sourceId() {
                    return "aitest-lane-probe";
                }

                @Override
                public List<Tool> tools(ToolInvocationContext ctx) {
                    return List.of(sleep);
                }

                @Override
                public Optional<Tool> find(String name, ToolInvocationContext ctx) {
                    return "lane_probe_sleep".equals(name) ? Optional.of(sleep) : Optional.empty();
                }
            };
        }
    }
}
