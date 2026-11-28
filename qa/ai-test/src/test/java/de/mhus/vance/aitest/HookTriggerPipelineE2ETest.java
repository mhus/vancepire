package de.mhus.vance.aitest;

import static org.assertj.core.api.Assertions.assertThat;

import de.mhus.vance.api.megadodo.MegadodoPhase;
import de.mhus.vance.api.megadodo.MegadodoRefType;
import de.mhus.vance.api.ursahooks.UrsaHookEventName;
import de.mhus.vance.brain.VanceBrainApplication;
import de.mhus.vance.brain.ursahooks.*;
import de.mhus.vance.shared.megadodo.MegadodoEventDocument;
import de.mhus.vance.shared.megadodo.MegadodoService;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

/**
 * End-to-end check for the post-unification hook pipeline (Item #7 of
 * {@code planning/archive/trigger-pipeline-consolidation.md}): a lifecycle
 * {@link UrsaHookFireableEvent} is published, the {@code HookDispatcher}
 * routes it through {@code ActionExecutorRegistry} as
 * {@code TriggerKind.HOOK}, and both event-log rows
 * ({@code TRIGGERED} + terminal {@code COMPLETED}/{@code FAILED}) land
 * under {@code source = "hook:<event>:<name>"}.
 *
 * <h2>What this test exercises</h2>
 * <ul>
 *   <li>{@code HookYamlParser} accepts a {@code recipe:}-action hook
 *       and rejects the pre-unification {@code type: js|llm} form.</li>
 *   <li>{@code HookRegistry} returns the hook on
 *       {@code hooksFor(tenant, project, event)} after save.</li>
 *   <li>{@code HookDispatcher.onHookFireable(...)} runs async on its
 *       pool and dispatches via {@code ActionExecutorRegistry}.</li>
 *   <li>{@code SpawnActionExecutor} validates the recipe name and
 *       writes a {@code FAILED} terminal row when the recipe is
 *       unknown — proving the full pipeline ran without needing an
 *       actual ThinkProcess spawn (no LLM cost).</li>
 * </ul>
 *
 * <h2>Why an intentionally-unknown recipe?</h2>
 * <p>A successful recipe-spawn would trigger a real LLM call (Ford
 * boots, asks the model to do something). Using a non-existent recipe
 * exercises every link in the pipeline (parse → registry → dispatch
 * → executor → event-log) but stops short at the recipe-resolution
 * step — strictly a unit-cost test, no provider tokens consumed.
 *
 * <p>Coverage gap closed by this test: prior to the unification,
 * no ai-test fired an actual Hook through the dispatcher. Spec
 * change in commit {@code 6f87c92} removed the bespoke runners; this
 * test pins the new dispatcher's behaviour.
 */
@SpringBootTest(
        classes = VanceBrainApplication.class,
        webEnvironment = SpringBootTest.WebEnvironment.DEFINED_PORT)
@ActiveProfiles("aitest")
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@Tag("it")
class HookTriggerPipelineE2ETest {

    private static final String TENANT = "acme";
    private static final String PROJECT = "hook-pipeline-e2e";
    private static final String HOOK_NAME = "pipeline-verifier";
    /** Recipe name guaranteed to be unknown — the spawn must fail strict,
     *  producing a FAILED event-log row without ever talking to an LLM. */
    private static final String UNKNOWN_RECIPE = "__nonexistent-recipe-zxqv__";

    @Autowired private UrsaHookService ursaHookService;
    @Autowired private MegadodoService megadodoService;
    @Autowired private ApplicationEventPublisher eventPublisher;
    @Autowired private de.mhus.vance.shared.project.ProjectService projectService;
    @Autowired private de.mhus.vance.brain.project.ProjectLifecycleService projectLifecycle;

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
                    TENANT, PROJECT, "Hook trigger pipeline E2E",
                    null, null);
        }
        // Bring the project up, as a session create does. The hook registry is refreshed by
        // UrsaHookDocumentListener, which is activation-gated (ProjectActivationRegistry): without
        // a bring the hook never lands in the registry and the fire below finds nothing to
        // dispatch.
        projectLifecycle.bring(TENANT, PROJECT);

        // Install a recipe-action hook that intentionally references an
        // unknown recipe. The SpawnActionExecutor will reject it; the
        // dispatcher writes FAILED — exactly the terminal row we
        // assert on below.
        String yaml = """
                description: pipeline verifier — fires on process.completed
                recipe: %s
                """.formatted(UNKNOWN_RECIPE);
        UrsaHookDef def = ursaHookService.save(
                TENANT, PROJECT,
                UrsaHookEventName.PROCESS_COMPLETED,
                HOOK_NAME, yaml,
                /*createdBy*/ "system:test",
                de.mhus.vance.shared.permission.WriteActor.SYSTEM);
        assertThat(def.actionType())
                .as("HookYamlParser must classify a `recipe:`-action hook as actionType=recipe")
                .isEqualTo("recipe");
    }

    @Test
    void hookFireable_routesThroughActionExecutorRegistry_andWritesTheFeed() throws Exception {
        // 1. Publish a HookFireableEvent — the HookDispatcher subscribes
        //    via @EventListener @Async and fans out on its thread pool.
        UrsaHookFireableEvent fired = UrsaHookFireableEvent.of(
                TENANT, PROJECT, UrsaHookEventName.PROCESS_COMPLETED,
                Map.of("process",
                        Map.of("id", "proc-xyz",
                                "name", "completed-probe",
                                "status", "DONE")));
        eventPublisher.publishEvent(fired);

        // 2. Poll the activity feed until both the START and the END row
        //    of the hook run appear.
        List<MegadodoEventDocument> rows = pollFeed(Duration.ofSeconds(10));
        assertThat(rows)
                .as("dispatcher must emit a START + an END row for hook '%s' "
                        + "within 10s — see brain.log on failure", HOOK_NAME)
                .hasSizeGreaterThanOrEqualTo(2);

        MegadodoEventDocument start = rows.stream()
                .filter(r -> r.getPhase() == MegadodoPhase.START)
                .findFirst().orElseThrow();
        MegadodoEventDocument terminal = rows.stream()
                .filter(r -> r.getPhase() == MegadodoPhase.END)
                .findFirst().orElseThrow();

        // 3. Same traceId across the run — that is what makes the two rows
        //    one operation in the feed.
        assertThat(terminal.getTraceId())
                .as("START + END rows must share a traceId")
                .isEqualTo(start.getTraceId());
        assertThat(start.getTraceId())
                .as("traceId must follow the hook_<uuid> convention")
                .startsWith("hook_");

        // 5. Terminal row is FAILED with the unknown-recipe message —
        //    this is the load-bearing assertion: the spawn went all the
        //    way into SpawnActionExecutor which rejected the recipe
        //    strict. If the dispatcher had bypassed the registry, the
        //    error message would look different.
        assertThat(terminal.getOutcome())
                .as("Unknown recipe must surface as a failure, not a success")
                .isEqualTo("failure");
        assertThat(terminal.getMessage())
                .as("The feed row must carry the SpawnActionExecutor error string "
                        + "(proves the executor ran) — a failure line without a "
                        + "cause is the one thing the feed must never produce")
                .containsIgnoringCase("unknown recipe '" + UNKNOWN_RECIPE + "'");
    }

    @Test
    void legacyJsHook_failsAtLoad_withMigrationHint() {
        // Validates the parser's pre-unification migration guard. A
        // legacy `type: js`-hook YAML must NOT load successfully —
        // the parser emits a HookParseException that points users at
        // the unified TriggerAction schema.
        String legacyYaml = """
                type: js
                description: legacy slack notifier
                script: |
                  http.post("https://example.com/x", { foo: 1 });
                """;
        Throwable thrown = catchOf(() -> ursaHookService.save(
                TENANT, PROJECT,
                UrsaHookEventName.PROCESS_COMPLETED,
                "legacy-attempt", legacyYaml, "system:test",
                de.mhus.vance.shared.permission.WriteActor.SYSTEM));
        assertThat(thrown)
                .as("legacy `type: js` hook must be rejected at load")
                .isInstanceOf(UrsaHookParseException.class);
        assertThat(thrown.getMessage())
                .as("error must guide users to the new TriggerAction schema")
                .contains("Hook schema changed")
                .contains("recipe:")
                .contains("script:")
                .contains("workflow:");
    }

    private List<MegadodoEventDocument> pollFeed(Duration timeout) throws InterruptedException {
        long deadline = System.nanoTime() + timeout.toNanos();
        while (System.nanoTime() < deadline) {
            List<MegadodoEventDocument> rows = feedRows();
            boolean hasStart = rows.stream().anyMatch(r -> r.getPhase() == MegadodoPhase.START);
            boolean hasEnd = rows.stream().anyMatch(r -> r.getPhase() == MegadodoPhase.END);
            if (hasStart && hasEnd) return rows;
            Thread.sleep(100);
        }
        // Return whatever's there so the assertion message is informative.
        return feedRows();
    }

    private List<MegadodoEventDocument> feedRows() {
        return megadodoService.listForRef(
                TENANT, PROJECT, MegadodoRefType.HOOK, HOOK_NAME, 10);
    }

    private static Throwable catchOf(Runnable r) {
        try {
            r.run();
            return null;
        } catch (Throwable t) {
            return t;
        }
    }
}
