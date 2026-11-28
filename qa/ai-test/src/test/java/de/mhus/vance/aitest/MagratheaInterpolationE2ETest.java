package de.mhus.vance.aitest;

import static org.assertj.core.api.Assertions.assertThat;

import com.mongodb.client.model.Filters;
import de.mhus.vance.api.inbox.AnswerOutcome;
import de.mhus.vance.api.inbox.AnswerPayload;
import de.mhus.vance.api.inbox.ResolvedBy;
import de.mhus.vance.api.magrathea.MagratheaProcessDto;
import de.mhus.vance.api.magrathea.MagratheaRunStatus;
import de.mhus.vance.brain.VanceBrainApplication;
import de.mhus.vance.brain.magrathea.MagratheaWorkflowService;
import de.mhus.vance.brain.project.ProjectLifecycleService;
import de.mhus.vance.shared.document.DocumentService;
import de.mhus.vance.shared.permission.WriteActor;
import de.mhus.vance.shared.inbox.MaximegalonDocument;
import de.mhus.vance.shared.inbox.MaximegalonService;
import de.mhus.vance.shared.magrathea.MagratheaStateProjector;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.bson.Document;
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
 * End-to-end test for Magrathea's {@code ${params.X}}/{@code ${state.X}}
 * placeholder interpolation — the task-to-task dataflow that the code-review
 * (Phase 2 HIGH #2) found documented in every executor's javadoc but
 * <b>never implemented</b>: placeholders leaked verbatim. The existing
 * Magrathea E2E suite passed anyway because no test used a single {@code ${…}}
 * placeholder — every workflow fed static values and only exercised
 * SpEL {@code condition_task} routing. This test closes that gap so a
 * regression of the interpolation pass fails loudly.
 *
 * <p>The workflow drives a {@code gate_task} → {@code terminal} chain:
 * <ol>
 *   <li>The gate's {@code inbox.title} embeds {@code ${params.subject}} — the
 *       exact failure mode from the review ({@code title: "PR ${params.pr_url}"}
 *       showed literally). We assert the <b>created inbox item's title</b> is
 *       the resolved value, not the raw placeholder.</li>
 *   <li>The gate answer is captured via {@code storeAs: gate_answer}, feeding
 *       {@code ${state.gate_answer}} into the terminal — proving the {@code
 *       state.*} branch, i.e. real task-to-task dataflow.</li>
 *   <li>The {@code terminal.result} map mixes {@code ${params.subject}}, an
 *       embedded placeholder, the {@code ${state.*}} reference and a missing
 *       key. We assert every value resolved and none still contains {@code $&#123;}.</li>
 * </ol>
 *
 * <p>Deterministic: no LLM, no workspace — the gate is answered in-test via
 * {@link MaximegalonService#answer}, the same path the REST controller uses.
 */
@SpringBootTest(
        classes = VanceBrainApplication.class,
        webEnvironment = SpringBootTest.WebEnvironment.DEFINED_PORT)
@ActiveProfiles("aitest")
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@Tag("it")
class MagratheaInterpolationE2ETest {

    private static final String TENANT = "acme";
    private static final String PROJECT_ID = "giant-slingshot";

    private static final String WORKFLOW_NAME = "interp-flow";

    /** The param value threaded through inbox title + terminal result. */
    private static final String SUBJECT = "acme-rocket";
    /** Distinctive marker carried in the gate answer → state → result. */
    private static final String STATE_MARKER = "wile-e-coyote-42";

    private static final String WORKFLOW_YAML = """
            description: Interpolation dataflow test (Magrathea code-review Phase 2 HIGH #2)
            start: gate
            parameters:
              subject:
                type: string
                required: true
            states:
              gate:
                type: gate_task
                storeAs: gate_answer
                inbox:
                  kind: APPROVAL
                  title: "Review ${params.subject}?"
                  body: "Interpolation check for subject ${params.subject}."
                  assignedTo: wile.coyote
                  criticality: LOW
                  tags: [magrathea, ai-test]
                on:
                  approved: finish
                  rejected: aborted
              finish:
                type: terminal
                outcome: success
                result:
                  from_param: "${params.subject}"
                  embedded: "run-for-${params.subject}-end"
                  from_state: "${state.gate_answer}"
                  missing: "${params.does_not_exist}"
              aborted:
                type: terminal
                outcome: failure
            """;

    @Autowired private MongoTemplate mongo;
    @Autowired private DocumentService documentService;
    @Autowired private MagratheaWorkflowService workflowService;
    @Autowired private MagratheaStateProjector projector;
    @Autowired private MaximegalonService inboxItemService;
    @Autowired private ProjectLifecycleService projectLifecycleService;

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
        mongo.getCollection(MaximegalonDocument.COLLECTION).deleteMany(new Document());
        projectLifecycleService.bring(TENANT, PROJECT_ID);

        documentService.createText(
                TENANT, PROJECT_ID,
                "_vance/workflows/" + WORKFLOW_NAME + ".yaml",
                "Magrathea interpolation (ai-test)",
                List.of("magrathea", "ai-test"),
                WORKFLOW_YAML,
                "ai-test", WriteActor.SYSTEM);
    }

    @Test
    void interpolation_resolves_params_in_inbox_title_and_state_in_result() throws Exception {
        String runId = workflowService.start(
                TENANT, PROJECT_ID, WORKFLOW_NAME,
                Map.of("subject", SUBJECT),
                "ai-test");
        assertThat(runId).hasSize(32);

        // 1) ${params.subject} in the gate's inbox.title must resolve — this is
        //    the exact review failure mode (title showed "${params...}" literally).
        MaximegalonDocument item = waitForInboxItem(runId, Duration.ofSeconds(15));
        assertThat(item.getTitle())
                .as("gate inbox.title must interpolate ${params.subject}, not leak the placeholder")
                .isEqualTo("Review " + SUBJECT + "?")
                .doesNotContain("${");
        assertThat(item.getBody()).doesNotContain("${");

        // Answer approved=true, carrying a marker the terminal reads back via
        // ${state.gate_answer} — proving the state.* dataflow branch.
        AnswerPayload answer = new AnswerPayload();
        answer.setOutcome(AnswerOutcome.DECIDED);
        Map<String, Object> value = new LinkedHashMap<>();
        value.put("approved", true);
        value.put("note", "decision:" + STATE_MARKER);
        answer.setValue(value);
        answer.setAnsweredBy("wile.coyote");
        inboxItemService.answer(TENANT, item.getId(), answer, ResolvedBy.USER);

        boolean terminal = pollUntil(Duration.ofSeconds(15), () -> {
            Optional<MagratheaProcessDto> snap = projector.project(TENANT, PROJECT_ID, runId);
            return snap.isPresent() && snap.get().getStatus() == MagratheaRunStatus.DONE;
        });
        assertThat(terminal).as("run %s should reach DONE within 15s", runId).isTrue();

        MagratheaProcessDto dto = projector.project(TENANT, PROJECT_ID, runId).orElseThrow();
        assertThat(dto.getCurrentState()).isEqualTo("finish");

        Map<String, Object> result = dto.getResult();
        // 2) ${params.subject} — standalone and embedded.
        assertThat(result).containsEntry("from_param", SUBJECT);
        assertThat(result).containsEntry("embedded", "run-for-" + SUBJECT + "-end");
        // 3) ${state.gate_answer} — the answer captured via storeAs flowed in.
        assertThat(String.valueOf(result.get("from_state")))
                .as("${state.gate_answer} must carry the answer captured via storeAs")
                .contains(STATE_MARKER);
        // 4) Missing key resolves to empty string (substitutor contract), not a leak.
        assertThat(result).containsEntry("missing", "");

        // Nothing anywhere in the result still holds a raw placeholder.
        result.values().forEach(v ->
                assertThat(String.valueOf(v))
                        .as("no result value may leak a raw ${...} placeholder")
                        .doesNotContain("${"));
    }

    private MaximegalonDocument waitForInboxItem(String runId, Duration timeout) throws Exception {
        long deadline = System.nanoTime() + timeout.toNanos();
        while (System.nanoTime() < deadline) {
            Document doc = mongo.getCollection(MaximegalonDocument.COLLECTION).find(
                    Filters.eq("payload.workflowRunId", runId)).first();
            if (doc != null) {
                return inboxItemService.findById(TENANT, doc.getObjectId("_id").toHexString())
                        .orElseThrow();
            }
            Thread.sleep(500);
        }
        throw new AssertionError("No inbox item produced for run " + runId);
    }

    private static boolean pollUntil(Duration timeout, BoolSupplier check) throws Exception {
        long deadline = System.nanoTime() + timeout.toNanos();
        while (System.nanoTime() < deadline) {
            if (check.getAsBoolean()) return true;
            Thread.sleep(500);
        }
        return false;
    }

    private interface BoolSupplier {
        boolean getAsBoolean() throws Exception;
    }
}
