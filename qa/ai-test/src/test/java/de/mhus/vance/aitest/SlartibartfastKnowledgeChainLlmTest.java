package de.mhus.vance.aitest;

import static org.assertj.core.api.Assertions.assertThat;

import com.mongodb.client.model.Filters;
import de.mhus.vance.shared.settings.SettingWriteOrigin;
import de.mhus.vance.api.kit.KitImportMode;
import de.mhus.vance.api.kit.KitImportRequestDto;
import de.mhus.vance.api.kit.KitInheritDto;
import de.mhus.vance.brain.VanceBrainApplication;
import de.mhus.vance.brain.kit.KitService;
import de.mhus.vance.brain.slartibartfast.SlartibartfastEngine;
import de.mhus.vance.brain.thinkengine.ThinkEngineService;
import de.mhus.vance.shared.session.SessionService;
import de.mhus.vance.shared.thinkprocess.ThinkProcessDocument;
import de.mhus.vance.shared.thinkprocess.ThinkProcessService;
import de.mhus.vance.shared.user.UserService;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Stream;
import org.bson.Document;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Disabled;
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
 * End-to-end test of the Slartibartfast knowledge-gathering block
 * (FRAMING → CONFIRMING → GATHERING → CLASSIFYING) against the
 * real LLM provider, using the {@code essay-slart} kit. Verifies
 * that the planner can:
 *
 * <ol>
 *   <li>frame a free-text request into stated + assumed criteria
 *       (FRAMING — covered in detail by SlartibartfastFramingLlmTest);</li>
 *   <li>partition assumed criteria by confidence threshold and
 *       build the unified acceptanceCriteria working set
 *       (CONFIRMING);</li>
 *   <li>read every manual under {@code manuals/} into evidence
 *       sources (GATHERING);</li>
 *   <li>extract atomic claims from each source and classify them
 *       FACT/EXAMPLE/OPINION/OUTDATED with rationales for the
 *       non-FACT cases (CLASSIFYING).</li>
 * </ol>
 *
 * <p>Downstream phases (DECOMPOSING → PERSISTING) are still
 * stubbed, so the run reaches DONE without producing a real
 * recipe — but every artifact this test asserts on comes from a
 * real LLM call.
 *
 * <p>Cost: 1 FRAMING + N CLASSIFYING calls (one per manual; the
 * essay-slart kit has 3) = ~4 calls ≈ $0.005 on Gemini Flash.
 * Latency: 20-60s typical.
 */
@SpringBootTest(
        classes = VanceBrainApplication.class,
        webEnvironment = SpringBootTest.WebEnvironment.DEFINED_PORT)
@ActiveProfiles("aitest")
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@Disabled("Model-limited with the aitest model (deepseek-v4-pro): GATHERING "
        + "reads only 1 of the kit's 3 manuals, so the hasSize(3) evidence "
        + "assertion fails. The Slartibartfast pipeline itself is validated "
        + "green by the other Slart tests (Framing/Ambiguous/Grpc/NullableScan/"
        + "MarvinRecipe/ProjectArchitect/FullPipeline). Re-enable with a "
        + "stronger model. See planning/code-review-2-e2e-validation.md.")
@Tag("llm")
class SlartibartfastKnowledgeChainLlmTest {

    private static final String TENANT = "acme";
    private static final String PROJECT = "instant-hole-slart-knowledge";
    private static final String USERNAME = "wile.coyote";

    private static final Path KIT_FIXTURE = Path.of(
                    "..", "kits", "essay-slart")
            .toAbsolutePath().normalize();

    /** Wallclock cap for the full chain — 4 LLM calls plus
     *  scheduling overhead. */
    private static final Duration RUN_TIMEOUT = Duration.ofMinutes(3);

    @Autowired private MongoTemplate mongo;
    @Autowired private KitService kitService;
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
    void setUp() throws Exception {
        assertThat(Files.isDirectory(KIT_FIXTURE))
                .as("essay-slart kit fixture must exist at %s", KIT_FIXTURE)
                .isTrue();

        if (projectService.findByTenantAndName(TENANT, PROJECT).isEmpty()) {
            projectService.create(
                    TENANT, PROJECT, /*title*/ "Slartibartfast knowledge test",
                    /*projectGroupId*/ null, /*teamIds*/ null);
        }

        Path scratch = Path.of("target", "ai-test", "essay-slart-knowledge-kit-source")
                .toAbsolutePath().normalize();
        copyTree(KIT_FIXTURE, scratch);

        KitImportRequestDto req = new KitImportRequestDto();
        req.setProjectId(PROJECT);
        req.setMode(KitImportMode.INSTALL);
        KitInheritDto src = new KitInheritDto();
        src.setUrl(scratch.toUri().toString());
        req.setSource(src);
        kitService.install(TENANT, req, USERNAME, SettingWriteOrigin.USER);
    }

    @Test
    void framingThroughClassifying_producesAuditedKnowledge() throws Exception {
        var user = userService.findByTenantAndName(TENANT, USERNAME).orElseThrow();
        var session = sessionService.create(
                TENANT, user.getId(), PROJECT,
                "slart-knowledge-test", "default", "ai-test", null);

        Map<String, Object> engineParams = new LinkedHashMap<>();
        engineParams.put(SlartibartfastEngine.USER_DESCRIPTION_KEY,
                "Schreib mir ein kurzes Essay im Stil von Douglas Adams "
                        + "über einen depressiven Roboter, der seine "
                        + "Schrauben verloren hat.");
        engineParams.put(SlartibartfastEngine.OUTPUT_SCHEMA_TYPE_KEY,
                "marvin-recipe");
        engineParams.put(SlartibartfastEngine.PLAN_ONLY_KEY, true);

        ThinkProcessDocument process = thinkProcessService.create(
                TENANT, PROJECT, session.getSessionId(),
                "slartibartfast-knowledge",
                SlartibartfastEngine.NAME, SlartibartfastEngine.VERSION,
                "Slartibartfast knowledge-chain test",
                "Frame, confirm, gather, classify against essay-slart kit",
                /*parentProcessId*/ null,
                engineParams, /*recipeName*/ null,
                /*promptOverride*/ null,
                /*promptOverrideAppend*/ null,
                /*promptMode*/ null, /*dataRelayCorrectionOverride*/ null,
                /*allowedToolsOverride*/ null,
                /*connectionProfile*/ null,
                /*defaultActiveSkills*/ List.of(),
                /*allowedSkillsOverride*/ null);

        thinkEngineService.start(process);

        boolean done = pollUntil(RUN_TIMEOUT, () -> {
            Document fresh = readProcess(process.getId());
            if (fresh == null) return false;
            return "CLOSED".equals(fresh.getString("status"));
        });
        assertThat(done)
                .as("Slartibartfast must reach a terminal status within %s",
                        RUN_TIMEOUT)
                .isTrue();

        Document fresh = readProcess(process.getId());
        @SuppressWarnings("unchecked")
        Map<String, Object> ep = (Map<String, Object>) fresh.get("engineParams");
        @SuppressWarnings("unchecked")
        Map<String, Object> state = (Map<String, Object>) ep.get(
                SlartibartfastEngine.STATE_KEY);
        printSnapshot(state);

        assertThat(state.get("status"))
                .as("knowledge chain must reach DONE; if FAILED, see failureReason")
                .isEqualTo("DONE");

        // ─── FRAMING signature: stated + assumed criteria present
        @SuppressWarnings("unchecked")
        Map<String, Object> goal = (Map<String, Object>) state.get("goal");
        assertThat(goal).as("FRAMING populated goal").isNotNull();
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> stated = (List<Map<String, Object>>) goal.get("statedCriteria");
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> assumed = (List<Map<String, Object>>) goal.get("assumedCriteria");
        assertThat(stated).isNotEmpty();
        assertThat(assumed).isNotEmpty();

        // ─── CONFIRMING signature: acceptanceCriteria built
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> accepted = (List<Map<String, Object>>) state.get("acceptanceCriteria");
        assertThat(accepted)
                .as("CONFIRMING built the working acceptanceCriteria set")
                .isNotEmpty();
        assertThat(accepted.size())
                .as("acceptanceCriteria must contain every statedCriteria entry")
                .isGreaterThanOrEqualTo(stated.size());

        // ─── GATHERING signature: 3 manuals from essay-slart kit
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> sources = (List<Map<String, Object>>) state.get("evidenceSources");
        assertThat(sources)
                .as("GATHERING must read the kit's 3 manuals "
                        + "(STYLE.md, STRUCTURE.md, OUTPUT.md)")
                .hasSize(3);
        assertThat(sources)
                .extracting(s -> (String) s.get("path"))
                .allMatch(p -> p.startsWith("manuals/"));
        assertThat(sources)
                .extracting(s -> (String) s.get("type"))
                .containsOnly("MANUAL");
        assertThat(sources)
                .allSatisfy(s -> {
                    assertThat(s.get("gatheringRationaleId")).isNotNull();
                    assertThat(((String) s.get("content"))).isNotBlank();
                });

        // ─── CLASSIFYING signature: claims extracted with linkage
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> claims = (List<Map<String, Object>>) state.get("evidenceClaims");
        assertThat(claims)
                .as("CLASSIFYING must extract claims from at least one manual")
                .isNotEmpty();
        Set<String> sourceIds = sources.stream()
                .map(s -> (String) s.get("id"))
                .collect(java.util.stream.Collectors.toSet());
        assertThat(claims)
                .allSatisfy(c -> {
                    assertThat(c.get("sourceId"))
                            .as("claim '%s' sourceId must resolve in evidenceSources",
                                    c.get("text"))
                            .isIn(sourceIds);
                    String classification = (String) c.get("classification");
                    assertThat(classification)
                            .isIn("FACT", "EXAMPLE", "OPINION", "OUTDATED");
                });

        // Non-FACT claims carry a classificationRationaleId.
        assertThat(claims)
                .filteredOn(c -> !"FACT".equals(c.get("classification")))
                .allSatisfy(c -> assertThat(c.get("classificationRationaleId"))
                        .as("non-FACT claim '%s' (cl=%s) requires rationaleId",
                                c.get("text"), c.get("classification"))
                        .isNotNull());

        // Every classificationRationaleId resolves in the rationales pool.
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> rationales = (List<Map<String, Object>>) state.get("rationales");
        Set<String> rationaleIds = rationales.stream()
                .map(r -> (String) r.get("id"))
                .collect(java.util.stream.Collectors.toSet());
        claims.stream()
                .map(c -> (String) c.get("classificationRationaleId"))
                .filter(java.util.Objects::nonNull)
                .forEach(rid -> assertThat(rationaleIds)
                        .as("classification rationaleId '%s' must exist", rid)
                        .contains(rid));

        // ─── Audit chain: iterations cover all 4 real phases
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> iterations = (List<Map<String, Object>>) state.get("iterations");
        Set<String> phasesSeen = iterations.stream()
                .map(it -> (String) it.get("phase"))
                .collect(java.util.stream.Collectors.toSet());
        assertThat(phasesSeen)
                .contains("FRAMING", "CONFIRMING", "GATHERING", "CLASSIFYING");
        // No phase iteration is FAILED.
        assertThat(iterations)
                .extracting(it -> (String) it.get("outcome"))
                .doesNotContain("FAILED");

        // LLM call records: at least 1 FRAMING + 1 CLASSIFYING per source.
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> calls = (List<Map<String, Object>>) state.get("llmCallRecords");
        long framingCalls = calls.stream()
                .filter(c -> "FRAMING".equals(c.get("phase"))).count();
        long classifyingCalls = calls.stream()
                .filter(c -> "CLASSIFYING".equals(c.get("phase"))).count();
        assertThat(framingCalls).isGreaterThanOrEqualTo(1);
        assertThat(classifyingCalls)
                .as("CLASSIFYING runs once per evidence source (3 manuals)")
                .isGreaterThanOrEqualTo(3);
    }

    // ──────────────────── snapshot + helpers ────────────────────

    private Document readProcess(String id) {
        return mongo.getCollection("think_processes")
                .find(Filters.eq("_id", new org.bson.types.ObjectId(id)))
                .first();
    }

    private void printSnapshot(Map<String, Object> state) {
        System.out.println("\n════════════════════════════════════════════════════════════");
        System.out.println("[SlartibartfastKnowledgeChainLlmTest] architectState snapshot");
        System.out.println("════════════════════════════════════════════════════════════");
        System.out.println("status:       " + state.get("status"));
        System.out.println("runId:        " + state.get("runId"));

        @SuppressWarnings("unchecked")
        Map<String, Object> goal = (Map<String, Object>) state.get("goal");
        if (goal != null) {
            @SuppressWarnings("unchecked")
            List<Map<String, Object>> stated =
                    (List<Map<String, Object>>) goal.get("statedCriteria");
            @SuppressWarnings("unchecked")
            List<Map<String, Object>> assumed =
                    (List<Map<String, Object>>) goal.get("assumedCriteria");
            System.out.println("\n── FramedGoal ──");
            System.out.println("framed:  " + goal.get("framed"));
            System.out.println("stated:  " + (stated == null ? 0 : stated.size()));
            System.out.println("assumed: " + (assumed == null ? 0 : assumed.size()));
        }

        @SuppressWarnings("unchecked")
        List<Map<String, Object>> accepted =
                (List<Map<String, Object>>) state.get("acceptanceCriteria");
        System.out.println("\n── CONFIRMING ──");
        System.out.println("acceptanceCriteria: " + (accepted == null ? 0 : accepted.size()));

        @SuppressWarnings("unchecked")
        List<Map<String, Object>> sources =
                (List<Map<String, Object>>) state.get("evidenceSources");
        System.out.println("\n── GATHERING (" + (sources == null ? 0 : sources.size())
                + " sources) ──");
        if (sources != null) {
            for (Map<String, Object> s : sources) {
                String content = (String) s.get("content");
                int len = content == null ? 0 : content.length();
                System.out.println("  " + s.get("id") + ": " + s.get("path")
                        + "  (" + len + " chars)");
            }
        }

        @SuppressWarnings("unchecked")
        List<Map<String, Object>> claims =
                (List<Map<String, Object>>) state.get("evidenceClaims");
        System.out.println("\n── CLASSIFYING (" + (claims == null ? 0 : claims.size())
                + " claims) ──");
        if (claims != null) {
            Map<String, Long> byKind = new LinkedHashMap<>();
            for (Map<String, Object> c : claims) {
                String k = (String) c.get("classification");
                byKind.merge(k, 1L, Long::sum);
            }
            byKind.forEach((k, v) -> System.out.println("  " + k + ": " + v));

            int show = Math.min(claims.size(), 6);
            System.out.println("  (first " + show + " claims)");
            for (int i = 0; i < show; i++) {
                Map<String, Object> c = claims.get(i);
                System.out.println("    • " + c.get("id") + " ["
                        + c.get("classification") + "] from " + c.get("sourceId")
                        + ": " + abbrev((String) c.get("text"), 90));
            }
        }

        @SuppressWarnings("unchecked")
        List<Map<String, Object>> iterations =
                (List<Map<String, Object>>) state.get("iterations");
        System.out.println("\n── Iterations (" + (iterations == null ? 0 : iterations.size())
                + ") ──");
        if (iterations != null) {
            for (Map<String, Object> it : iterations) {
                System.out.println("  " + it.get("phase") + " #"
                        + it.get("iteration") + " (" + it.get("outcome")
                        + "): " + it.get("outputSummary"));
            }
        }

        @SuppressWarnings("unchecked")
        List<Map<String, Object>> calls =
                (List<Map<String, Object>>) state.get("llmCallRecords");
        System.out.println("\n── LLM calls (" + (calls == null ? 0 : calls.size())
                + ") ──");
        if (calls != null) {
            for (Map<String, Object> c : calls) {
                System.out.println("  " + c.get("id") + " phase="
                        + c.get("phase") + " iter=" + c.get("iteration")
                        + " ms=" + c.get("durationMs")
                        + " model=" + c.get("modelAlias"));
            }
        }

        System.out.println("════════════════════════════════════════════════════════════\n");
    }

    private static String abbrev(String s, int max) {
        if (s == null) return "";
        return s.length() <= max ? s : s.substring(0, max - 3) + "...";
    }

    private static boolean pollUntil(Duration timeout, java.util.function.BooleanSupplier check)
            throws InterruptedException {
        long deadline = System.nanoTime() + timeout.toNanos();
        while (System.nanoTime() < deadline) {
            if (check.getAsBoolean()) return true;
            Thread.sleep(500);
        }
        return false;
    }

    private static void copyTree(Path src, Path dst) throws IOException {
        if (Files.exists(dst)) {
            try (Stream<Path> walk = Files.walk(dst)) {
                walk.sorted(java.util.Comparator.reverseOrder())
                        .forEach(p -> {
                            try { Files.delete(p); }
                            catch (IOException e) { throw new RuntimeException(e); }
                        });
            }
        }
        Files.createDirectories(dst);
        try (Stream<Path> walk = Files.walk(src)) {
            walk.forEach(p -> {
                try {
                    Path rel = src.relativize(p);
                    Path target = dst.resolve(rel);
                    if (Files.isDirectory(p)) {
                        Files.createDirectories(target);
                    } else {
                        Files.createDirectories(target.getParent());
                        Files.copy(p, target, StandardCopyOption.REPLACE_EXISTING);
                    }
                } catch (IOException e) {
                    throw new RuntimeException(e);
                }
            });
        }
    }
}
