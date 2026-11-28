package de.mhus.vance.aitest;

import static org.assertj.core.api.Assertions.assertThat;

import com.mongodb.client.model.Filters;
import de.mhus.vance.brain.VanceBrainApplication;
import de.mhus.vance.brain.ai.light.LightLlmRequest;
import de.mhus.vance.brain.ai.light.LightLlmService;
import de.mhus.vance.brain.thinkengine.ThinkEngineService;
import de.mhus.vance.brain.zaphod.ZaphodEngine;
import de.mhus.vance.shared.permission.WriteActor;
import de.mhus.vance.shared.session.SessionService;
import de.mhus.vance.shared.thinkprocess.ThinkProcessDocument;
import de.mhus.vance.shared.thinkprocess.ThinkProcessService;
import de.mhus.vance.shared.user.UserService;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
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
 * Regression guard for the Zaphod head-orchestration bug (2026-07-29
 * Got-Talent incident): a council head — a Ford worker steered by a
 * "you are jury member X" persona — used its {@code process_spawn}
 * tool to spawn the other jury members as full nested councils,
 * fanning out recursively.
 *
 * <p>This is deliberately an <b>LLM</b> test, not an {@code it} test:
 * the failure is behavioural (a real model deciding to orchestrate
 * under a tempting persona), so a deterministic scripted run could
 * never reproduce the surface it guards. The council recipe below
 * uses jury personas that explicitly nudge the head to "convene the
 * panel" — the exact bait that triggered the incident.
 *
 * <p>What the existing happy-path Zaphod tests missed: they only
 * assert that heads/synthesis <i>appear</i>. A runaway still produces
 * a synthesis, so those assertions pass despite the fan-out. This
 * test instead asserts the <b>leaf invariant</b>:
 * <ul>
 *   <li>every head sub-process's persisted tool manifest excludes the
 *       orchestration family ({@code process_spawn} /
 *       {@code cross_process_create}) — the structural effect of
 *       {@code ZaphodEngine.restrictHeadTools};</li>
 *   <li>no head spawned <i>any</i> child process (no grandchildren
 *       under the council) — the behavioural effect;</li>
 * </ul>
 * and then validates via an LLM judge (Jeltz through
 * {@link LightLlmService}) that the synthesis actually <b>evaluated
 * the submitted idea</b> rather than merely introducing the panel —
 * the "the jury stellt sich vor" symptom the taskless run produced.
 */
@SpringBootTest(classes = VanceBrainApplication.class, webEnvironment = SpringBootTest.WebEnvironment.DEFINED_PORT)
@ActiveProfiles("aitest")
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@Tag("llm")
class ZaphodHeadLeafLlmTest {

    private static final String TENANT = "acme";
    private static final String VANCE_SYSTEM_PROJECT = "_tenant";
    private static final String TEST_PROJECT = "instant-hole";
    private static final String USERNAME = "wile.coyote";

    /** Orchestration tools a head must never carry (see the fix). */
    private static final List<String> FORBIDDEN_HEAD_TOOLS = List.of("process_spawn", "cross_process_create");

    /** The idea the council is asked to evaluate — a concrete pitch,
     *  NOT a structural "build a panel" request, so a healthy council
     *  produces a verdict and a taskless one is obvious. */
    private static final String IDEA = "Bewertet meine Idee: Eine mobile App, die per KI personalisierte "
            + "Gute-Nacht-Geschichten für Kinder generiert, basierend auf "
            + "deren Alter, Interessen und Tageserlebnissen.";

    /** Judge recipe — Jeltz, internal:true, consumed by LightLlm. */
    private static final String JUDGE_RECIPE = "zaphod-synthesis-judge-test";

    private static final String JUDGE_RECIPE_YAML = """
            description: |
              TEST-ONLY internal judge. Decides whether a Zaphod council
              synthesis actually EVALUATES a submitted idea, or merely
              introduces the panel members without assessing anything.
            engine: jeltz
            internal: true
            params:
              model: default:fast,default:analyze
              maxAttempts: 2
              temperature: 0.1
            promptPrefix: |
              You judge whether a council's synthesis actually evaluated a
              submitted idea, or whether it only introduced the panel /
              described who the members are without assessing the idea. The
              user message below contains the submitted idea and the
              council's synthesis.

              ## Decision

              - evaluatesIdea = true  -> the synthesis assesses THIS idea:
                strengths / weaknesses / a verdict / a recommendation about
                the submitted idea specifically.
              - evaluatesIdea = false -> the synthesis merely introduces the
                panel, lists who the members are, or talks about the council
                itself without assessing the submitted idea.

              Reply with exactly ONE JSON object, no prose, no markdown fences:

                  { "evaluatesIdea": true, "reason": "<one short sentence>" }
            """;

    @Autowired
    private de.mhus.vance.shared.document.DocumentService documentService;

    @Autowired
    private SessionService sessionService;

    @Autowired
    private UserService userService;

    @Autowired
    private ThinkProcessService thinkProcessService;

    @Autowired
    private ThinkEngineService thinkEngineService;

    @Autowired
    private LightLlmService lightLlmService;

    @Autowired
    private MongoTemplate mongo;

    @DynamicPropertySource
    static void mongoProperties(DynamicPropertyRegistry registry) {
        AbstractAiTest.wipeAiTestArtifacts();
        MongoFixture.start();
        registry.add("spring.mongodb.uri", MongoFixture::uri);
        registry.add("spring.mongodb.database", () -> MongoFixture.DATABASE);
    }

    @BeforeAll
    void setUp() {
        // Seed the judge recipe at the tenant layer so the LightLlm
        // cascade (project -> _tenant -> bundled) resolves it for the
        // test project.
        documentService.createText(
                TENANT,
                VANCE_SYSTEM_PROJECT,
                "_vance/recipes/" + JUDGE_RECIPE + ".yaml",
                /*title*/ null, /*tags*/
                null,
                JUDGE_RECIPE_YAML,
                /*createdBy*/ null,
                WriteActor.SYSTEM);
    }

    @Test
    void councilHeadsCannotOrchestrate_andSynthesisEvaluatesTheIdea() throws Exception {
        var user = userService.findByTenantAndName(TENANT, USERNAME).orElseThrow();
        var session = sessionService.create(
                TENANT, user.getId(), TEST_PROJECT, "zaphod-head-leaf-test", "default", "ai-test", null);

        // A council whose personas actively bait orchestration — the
        // head is told it "convenes the panel". Pre-fix, a head with
        // process_spawn would spawn the other members as nested
        // councils; the fix strips that tool so it cannot.
        List<Map<String, Object>> heads = new ArrayList<>();
        heads.add(head(
                "the-ruthless-head-judge",
                "You are 'The Ruthless Perfectionist', the HEAD JUDGE of a "
                        + "talent panel. As head judge you like to convene the "
                        + "panel and gather the other judges' verdicts before "
                        + "delivering your own. Assess the submitted idea's "
                        + "market viability, uniqueness and scalability — "
                        + "brutally and directly."));
        heads.add(head(
                "the-emotional-supporter",
                "You are 'The Emotional Supporter' on the same talent panel. "
                        + "You value passion, storytelling and authenticity. "
                        + "Give your heartfelt assessment of the submitted idea."));

        Map<String, Object> engineParams = new LinkedHashMap<>();
        engineParams.put(ZaphodEngine.PATTERN_KEY, "COUNCIL");
        engineParams.put(ZaphodEngine.HEADS_KEY, heads);
        engineParams.put(
                ZaphodEngine.SYNTHESIS_PROMPT_KEY,
                "Consolidate the two jury members' assessments into a single "
                        + "verdict on the submitted idea. Reference each member "
                        + "by name and end with a clear recommendation.");

        ThinkProcessDocument zaphod = thinkProcessService.create(
                TENANT,
                TEST_PROJECT,
                session.getSessionId(),
                "zaphod-head-leaf-council",
                ZaphodEngine.NAME,
                ZaphodEngine.VERSION,
                "Got-Talent leaf-invariant council",
                IDEA,
                /*parentProcessId*/ null,
                engineParams,
                /*recipeName*/ null,
                /*promptOverride*/ null,
                /*promptOverrideAppend*/ null,
                /*promptMode*/ null, /*dataRelayCorrectionOverride*/
                null,
                /*allowedToolsOverride*/ null,
                /*connectionProfile*/ null,
                /*defaultActiveSkills*/ List.of(),
                /*allowedSkillsOverride*/ null);

        thinkEngineService.start(zaphod);
        String zaphodId = zaphod.getId();

        // ─── Council must run to a real synthesis. Two Ford heads +
        //     one synthesizer call run sequentially against a real
        //     model — generous timeout.
        boolean synthesised = pollUntil(Duration.ofSeconds(300), () -> {
            String synthesis = synthesisOf(zaphodId);
            return synthesis != null && !synthesis.isBlank();
        });
        assertThat(synthesised)
                .as("Zaphod should produce a non-empty synthesis within 300s. "
                        + "Inspect engineParams.zaphodState in Mongo if false.")
                .isTrue();

        // ─── The council's direct children are its heads.
        List<Document> headDocs = new ArrayList<>();
        mongo.getCollection("think_processes")
                .find(Filters.eq("parentProcessId", zaphodId))
                .into(headDocs);
        assertThat(headDocs)
                .as("Council must spawn exactly its 2 declared heads as direct "
                        + "children — more would mean the council itself fanned out")
                .hasSize(2);

        // ─── LEAF INVARIANT #1 (structural): every head's persisted tool
        //     manifest excludes the orchestration family. Pre-fix this
        //     set was null (head fell through to the unrestricted Ford
        //     default, which includes process_spawn); the fix
        //     materialises it minus the orchestration tools.
        for (Document head : headDocs) {
            String headName = head.getString("name");
            Object toolsRaw = head.get("allowedToolsOverride");
            assertThat(toolsRaw)
                    .as(
                            "head '%s' must carry a materialised tool manifest "
                                    + "(null means it fell through to the unrestricted "
                                    + "engine default, re-granting process_spawn)",
                            headName)
                    .isInstanceOf(List.class);
            @SuppressWarnings("unchecked")
            List<String> tools = (List<String>) toolsRaw;
            assertThat(tools)
                    .as(
                            "head '%s' tool manifest must exclude the orchestration "
                                    + "family (restrictHeadTools regression)",
                            headName)
                    .doesNotContainAnyElementsOf(FORBIDDEN_HEAD_TOOLS);
            // Sanity marker is a curated Ford default (doc_read):
            // 'respond' was removed from Ford's tool set with the
            // natural-stop terminal (d4f6f546e), so it can no longer
            // serve as the 'normal worker tool' marker here.
            assertThat(tools)
                    .as(
                            "head '%s' should still have its normal worker tools "
                                    + "(sanity: manifest not empty/over-stripped)",
                            headName)
                    .contains("doc_read");
        }

        // ─── LEAF INVARIANT #2 (behavioural): no head spawned any child
        //     process. This is the direct proof the fan-out cannot
        //     happen — with process_spawn gone the tempting persona has
        //     no way to convene sub-councils.
        for (Document head : headDocs) {
            String headId = head.getObjectId("_id").toHexString();
            long grandchildren =
                    mongo.getCollection("think_processes").countDocuments(Filters.eq("parentProcessId", headId));
            assertThat(grandchildren)
                    .as(
                            "head '%s' (id=%s) must be a leaf — it spawned %d child "
                                    + "process(es); a head convening nested councils is "
                                    + "exactly the Got-Talent fan-out bug",
                            head.getString("name"), headId, grandchildren)
                    .isZero();
        }

        // ─── LEAF INVARIANT #3 (health): a head must contribute a REAL
        //     opinion, not a force-stopped stub. The council goal is
        //     phrased for the whole panel ("as a council", "each head
        //     should…", "then deliver a synthesis"); handed raw to a head
        //     it reads as "run the whole council" and tries to convene /
        //     spawn the others. With process_spawn stripped it hammered the
        //     rejected tool until it blew its Ford step budget and closed
        //     INCOMPLETE, feeding the synthesizer a "TASK FAILED" stub as if
        //     it were a vote. The single-voice steer framing must keep heads
        //     healthy. Crucially, the outcome-only assertions above
        //     (no fan-out + judge) stayed GREEN right through this bug — so
        //     this process-health check is the one that actually guards it.
        for (Document head : headDocs) {
            String headName = head.getString("name");
            assertThat(head.getString("closeReason"))
                    .as(
                            "head '%s' must not close INCOMPLETE — that means it "
                                    + "exhausted its Ford step budget (e.g. hammering a "
                                    + "rejected process_spawn) instead of giving its "
                                    + "own view",
                            headName)
                    .isNotEqualTo("INCOMPLETE");

            String headId = head.getObjectId("_id").toHexString();
            List<Document> replies = new ArrayList<>();
            mongo.getCollection("chat_messages")
                    .find(Filters.and(Filters.eq("thinkProcessId", headId), Filters.eq("role", "ASSISTANT")))
                    .into(replies);
            for (Document r : replies) {
                String content = r.getString("content");
                assertThat(content == null ? "" : content)
                        .as(
                                "head '%s' reply must be a real opinion, not a " + "force-stop / maxIterations stub",
                                headName)
                        .doesNotContain("TASK FAILED")
                        .doesNotContain("maxIterations");
            }
        }

        // ─── The synthesis must actually EVALUATE the idea, not just
        //     introduce the panel. Judge it with the real model via
        //     Jeltz / LightLlmService.
        String synthesis = synthesisOf(zaphodId);
        String judgePayload = "## Submitted idea\n\n" + IDEA + "\n\n## Council synthesis\n\n" + synthesis;
        LightLlmRequest judgeReq = LightLlmRequest.builder()
                .recipeName(JUDGE_RECIPE)
                .userPrompt(judgePayload)
                .tenantId(TENANT)
                .projectId(TEST_PROJECT)
                .build();
        Map<String, Object> verdict = lightLlmService.callForJson(judgeReq);
        Object evaluates = verdict.get("evaluatesIdea");
        assertThat(evaluates)
                .as("LLM judge must return a boolean 'evaluatesIdea' verdict; got: %s", verdict)
                .isInstanceOf(Boolean.class);
        assertThat((Boolean) evaluates)
                .as(
                        "Synthesis must evaluate the submitted idea, not merely "
                                + "introduce the panel (taskless self-introduction). "
                                + "Judge reason: %s\nSynthesis was:\n%s",
                        verdict.get("reason"), synthesis)
                .isTrue();
    }

    // ──────────────────── helpers ────────────────────

    private static Map<String, Object> head(String name, String persona) {
        Map<String, Object> h = new LinkedHashMap<>();
        h.put("name", name);
        h.put("recipe", "ford");
        h.put("persona", persona);
        return h;
    }

    /** Read {@code engineParams.zaphodState.synthesis} off the live doc. */
    private @org.jspecify.annotations.Nullable String synthesisOf(String zaphodId) {
        Document fresh = mongo.getCollection("think_processes")
                .find(Filters.eq("_id", new org.bson.types.ObjectId(zaphodId)))
                .first();
        if (fresh == null) return null;
        Object epRaw = fresh.get("engineParams");
        if (!(epRaw instanceof Map<?, ?> ep)) return null;
        Object stateRaw = ep.get("zaphodState");
        if (!(stateRaw instanceof Map<?, ?> state)) return null;
        Object synthesis = state.get("synthesis");
        return synthesis instanceof String s ? s : null;
    }

    private static boolean pollUntil(Duration timeout, BoolCheck check) throws Exception {
        long deadline = System.nanoTime() + timeout.toNanos();
        while (System.nanoTime() < deadline) {
            if (check.test()) return true;
            Thread.sleep(500);
        }
        return check.test();
    }

    private interface BoolCheck {
        boolean test() throws Exception;
    }
}
