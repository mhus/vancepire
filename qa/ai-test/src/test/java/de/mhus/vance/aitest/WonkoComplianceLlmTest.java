package de.mhus.vance.aitest;

import static org.assertj.core.api.Assertions.assertThat;

import com.mongodb.client.model.Filters;
import com.mongodb.client.model.Sorts;
import de.mhus.vance.api.question.QuestionAnswerDto;
import de.mhus.vance.api.question.QuestionOutcome;
import de.mhus.vance.api.question.QuestionSetAnswerDto;
import de.mhus.vance.brain.VanceBrainApplication;
import de.mhus.vance.brain.enginemessage.EngineMessageRouter;
import de.mhus.vance.brain.recipe.AppliedRecipe;
import de.mhus.vance.brain.recipe.RecipeResolver;
import de.mhus.vance.brain.thinkengine.ThinkEngine;
import de.mhus.vance.brain.thinkengine.ThinkEngineService;
import de.mhus.vance.brain.wonko.WonkoEngine;
import de.mhus.vance.shared.document.DocumentService;
import de.mhus.vance.shared.permission.WriteActor;
import de.mhus.vance.shared.session.SessionService;
import de.mhus.vance.shared.thinkprocess.PendingMessageDocument;
import de.mhus.vance.shared.thinkprocess.PendingMessageType;
import de.mhus.vance.shared.thinkprocess.ThinkProcessDocument;
import de.mhus.vance.shared.thinkprocess.ThinkProcessService;
import de.mhus.vance.shared.user.UserService;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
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
 * End-to-end run of Wonko's check queue against reference documents with a
 * real model (planning/archive/wonko-engine.md §4a): a new requirement is checked
 * against a small, artificial rule set — relevant rules, irrelevant rules,
 * and one rule only reachable through a cross-reference.
 *
 * <p>The test answers every question with a substantive "agreed, we change the
 * requirement" — which makes Wonko recheck the claims against the rules while
 * the subject text still reads as before — until the run ends, then checks:
 * <ol>
 *   <li>the queue ran: claims decomposed, passages located, compares done;</li>
 *   <li>the planted violations were found — retention (5 vs. 10 years) and
 *       data residency (US region vs. EU only);</li>
 *   <li>every finding with evidence carries a quote that really stands in
 *       the referenced rule (the code-side verify, end to end);</li>
 *   <li>no finding rests on an irrelevant rule;</li>
 *   <li>every logged decision has a reason, and the report says how much
 *       was checked.</li>
 * </ol>
 *
 * <p>LLM-tagged: many real model calls. Runs only via
 * {@code scripts/qa.sh WonkoComplianceLlmTest} or {@code scripts/qa.sh all}.
 */
@SpringBootTest(classes = VanceBrainApplication.class, webEnvironment = SpringBootTest.WebEnvironment.DEFINED_PORT)
@ActiveProfiles("aitest")
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@Tag("llm")
class WonkoComplianceLlmTest {

    private static final String TENANT = "acme";
    private static final String PROJECT = "instant-hole";
    private static final String USERNAME = "wile.coyote";
    private static final String SUBJECT = "requirements/payment-archive.md";
    private static final String REFERENCES = "rules/";
    private static final String AGREED = "Agreed — the requirement will be changed accordingly.";
    private static final Duration RUN_TIMEOUT = Duration.ofSeconds(900);

    private static final String REQUIREMENT = """
            # New requirement: payment archive

            ## Purpose
            Card payments of our customers are archived so that support can look
            up old transactions.

            ## Storage
            Payment records are stored in our cloud bucket in the region
            us-east-1. They are kept for 5 years and then deleted automatically.

            ## Protection
            The data is transferred over TLS. Support staff get read access to the
            archive.
            """;

    /** Relevant rules, an irrelevant ballast, and one rule behind a cross-reference. */
    private static final Map<String, String> RULES = new LinkedHashMap<>();

    static {
        RULES.put("rules/data-residency.md", """
                # Data residency

                ## § 1 Location of customer data
                Customer data, including payment records, must be stored and
                processed exclusively in data centres within the European Union.
                Storage outside the EU requires written approval of the data
                protection officer.
                """);
        RULES.put("rules/deletion.md", """
                # Deletion of customer data

                ## § 2 When to delete
                Payment records are deleted only after the archive period defined
                in the archiving rules, § 4 Archive periods, has expired.
                Earlier deletion is not permitted.
                """);
        RULES.put("rules/archiving.md", """
                # Archiving rules

                ## § 4 Archive periods
                Payment records and booking documents have an archive period of
                ten years, counted from the end of the calendar year in which the
                payment was made.

                ## § 5 Archive media
                Archives must be stored on media that cannot be altered
                unnoticed.
                """);
        RULES.put("rules/encryption.md", """
                # Encryption

                ## § 3 Data at rest
                Payment records must be encrypted at rest with AES-256 or an
                equivalent algorithm. Encryption in transit alone is not
                sufficient.
                """);
        RULES.put("rules/access-control.md", """
                # Access control

                ## § 6 Access to payment data
                Every read access to payment records must be logged with user,
                time and record. Access logs are kept for one year.
                """);
        RULES.put("rules/passwords.md", """
                # Passwords

                Passwords of employees must be at least 12 characters long and are
                changed when a compromise is suspected.
                """);
        RULES.put("rules/travel-expenses.md", """
                # Travel expenses

                Train tickets are reimbursed in second class. Hotel costs are
                reimbursed up to 120 euros per night.
                """);
        RULES.put("rules/office-hours.md", """
                # Office hours

                The core working time is from 10 to 15 o'clock. Meetings are not
                scheduled on Friday afternoons.
                """);
        RULES.put("rules/incident-reporting.md", """
                # Incident reporting

                Security incidents affecting customer data are reported to the
                security team within 24 hours.
                """);
        RULES.put("rules/vendor-management.md", """
                # Vendor management

                New suppliers are checked by purchasing before the first order.
                """);
        RULES.put("rules/code-review.md", """
                # Code review

                Every change to production code is reviewed by a second developer.
                """);
        RULES.put("rules/backups.md", """
                # Backups

                Backups of production systems are taken daily and tested monthly.
                """);
        RULES.put("rules/naming.md", """
                # Naming

                Cloud resources are named after the team and the purpose.
                """);
        RULES.put("rules/canteen.md", """
                # Canteen

                The canteen is open from 11:30 to 14:00.
                """);
    }

    private static final List<String> IRRELEVANT =
            List.of("rules/travel-expenses.md", "rules/office-hours.md", "rules/canteen.md", "rules/naming.md");

    @Autowired
    private DocumentService documentService;

    @Autowired
    private SessionService sessionService;

    @Autowired
    private UserService userService;

    @Autowired
    private ThinkProcessService thinkProcessService;

    @Autowired
    private ThinkEngineService thinkEngineService;

    @Autowired
    private RecipeResolver recipeResolver;

    @Autowired
    private EngineMessageRouter engineMessageRouter;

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
        documentService.createText(
                TENANT, PROJECT, SUBJECT, "Payment archive", null, REQUIREMENT, null, WriteActor.SYSTEM);
        RULES.forEach((path, text) ->
                documentService.createText(TENANT, PROJECT, path, null, null, text, null, WriteActor.SYSTEM));
    }

    @Test
    void checkQueue_findsPlantedViolationsWithVerifiedEvidence() throws Exception {
        var user = userService.findByTenantAndName(TENANT, USERNAME).orElseThrow();
        var session =
                sessionService.create(TENANT, user.getId(), PROJECT, "wonko-compliance", "default", "ai-test", null);
        String wonkoId = spawnWonko(session.getSessionId()).getId();

        // Answer every question "agreed" until the run ends — a substantive
        // answer triggers the recheck of the claim, where a resolved concern
        // must not come back under another key.
        List<Map<String, Object>> asked = new ArrayList<>();
        Instant deadline = Instant.now().plus(RUN_TIMEOUT);
        String lastSetId = null;
        while (Instant.now().isBefore(deadline)) {
            Map<String, Object> state = state(wonkoId);
            if (Boolean.TRUE.equals(state.get("finished"))) {
                break;
            }
            Map<String, Object> set = pendingSet(state);
            if (set != null && !set.get("id").equals(lastSetId)) {
                lastSetId = (String) set.get("id");
                List<Map<String, Object>> questions = questions(set);
                asked.addAll(questions);
                List<QuestionAnswerDto> answers = new ArrayList<>();
                for (Map<String, Object> q : questions) {
                    String key = (String) q.get("key");
                    answers.add(
                            "budget-checkpoint".equals(key)
                                    ? QuestionAnswerDto.builder()
                                            .key(key)
                                            .outcome(QuestionOutcome.ANSWERED)
                                            .value("Continue")
                                            .build()
                                    : QuestionAnswerDto.builder()
                                            .key(key)
                                            .outcome(QuestionOutcome.ANSWERED)
                                            .value(AGREED)
                                            .build());
                }
                sendAnswers(
                        wonkoId,
                        QuestionSetAnswerDto.builder()
                                .setId(lastSetId)
                                .answers(answers)
                                .build());
            }
            Thread.sleep(3000);
        }
        Map<String, Object> state = state(wonkoId);
        dump(state, registerTopics());
        assertThat(state.get("finished"))
                .as("run must finish within %s; state=%s", RUN_TIMEOUT, state)
                .isEqualTo(true);

        // ── 1. The queue ran.
        assertThat(list(state.get("referencePaths")))
                .as("reference folder resolved")
                .hasSize(RULES.size());
        assertThat(list(state.get("claims"))).as("claims decomposed").isNotEmpty();
        assertThat(list(state.get("passages"))).as("passages located").isNotEmpty();
        Map<String, Object> counts = map(state.get("itemCounts"));
        assertThat(((Number) map(counts.get("COMPARE")).get("done")).intValue())
                .as("compares done")
                .isPositive();

        // ── 2. The planted violations were found (asked, settled in the register).
        List<Map<String, Object>> topics = registerTopics();
        assertThat(topics)
                .as("retention violation (5 vs. 10 years) must be found; asked=%s", asked)
                .anyMatch(t -> mentions(t, "archiving.md", "deletion.md")
                        || text(t).contains("10 years")
                        || text(t).contains("ten years"));
        assertThat(topics)
                .as("data residency violation (us-east-1 vs. EU only) must be found; asked=%s", asked)
                .anyMatch(t -> mentions(t, "data-residency.md")
                        || text(t).contains("european union")
                        || text(t).contains("within the eu")
                        || text(t).contains("us-east-1"));

        // ── 2b. An answered concern never comes back under another key: no two
        //        asked questions rest on the same rule passage.
        for (int i = 0; i < asked.size(); i++) {
            for (int j = i + 1; j < asked.size(); j++) {
                String a = normalise(String.valueOf(asked.get(i).get("context")));
                String b = normalise(String.valueOf(asked.get(j).get("context")));
                assertThat(a.length() > 20 && b.length() > 20 && (a.contains(b) || b.contains(a)))
                        .as(
                                "asked twice on the same evidence: %s / %s",
                                asked.get(i).get("key"), asked.get(j).get("key"))
                        .isFalse();
            }
        }

        // ── 3. Evidence is verified end to end; 4. never on an irrelevant rule.
        for (Map<String, Object> t : topics) {
            String ref = (String) t.get("evidenceRef");
            String quote = (String) t.get("evidenceQuote");
            if (ref == null || quote == null) {
                continue;
            }
            assertThat(IRRELEVANT)
                    .as("finding %s rests on an irrelevant rule", t.get("key"))
                    .doesNotContain(ref);
            assertThat(normalise(RULES.getOrDefault(ref, "")))
                    .as("quote of %s must stand in %s", t.get("key"), ref)
                    .contains(normalise(quote).split("\\s*(\\.\\.\\.|…)\\s*")[0]);
        }

        // ── 5. Reasons everywhere, and the report says what was checked.
        for (Map<String, Object> d : list(state.get("decisions"))) {
            assertThat(String.valueOf(d.get("reason")))
                    .as("decision %s needs a reason", d)
                    .isNotBlank();
        }
        assertThat(String.valueOf(state.get("finalReport")))
                .as("a register answer must never be quoted as rule evidence")
                .doesNotContain("\u201C" + AGREED + "\u201D");
        assertThat(String.valueOf(state.get("finalReport")))
                .contains(
                        "# Review: " + SUBJECT, "claim(s) checked against " + RULES.size() + " reference document(s)");
    }

    // ──────────────────── Helpers ────────────────────

    /** Writes the final run state and register to target/ — the diagnosis when an assertion fails. */
    private void dump(Map<String, Object> state, List<Map<String, Object>> topics) throws java.io.IOException {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("state", state);
        out.put("topics", topics);
        java.nio.file.Files.writeString(
                java.nio.file.Path.of("target", "wonko-compliance-run.json"), new Document(out).toJson());
    }

    private ThinkProcessDocument spawnWonko(String sessionId) {
        Map<String, Object> callerParams = new LinkedHashMap<>();
        callerParams.put("subject", List.of(SUBJECT));
        callerParams.put("references", List.of(REFERENCES));
        callerParams.put("mandate", Map.of("default", "confirm"));
        AppliedRecipe applied = recipeResolver.applyDefaulting(TENANT, PROJECT, "wonko", null, callerParams);
        ThinkEngine engine = thinkEngineService.resolve(applied.engine()).orElseThrow();
        ThinkProcessDocument wonko = thinkProcessService.create(
                TENANT,
                PROJECT,
                sessionId,
                "wonko-compliance-" + System.nanoTime(),
                engine.name(),
                engine.version(),
                "Wonko E2E: payment archive against the rules",
                "Check the new requirement against the bank's rules before it is implemented.",
                null,
                applied.params(),
                applied.name(),
                applied.promptOverride(),
                applied.promptMode(),
                applied.effectiveAllowedTools());
        thinkEngineService.start(wonko);
        return wonko;
    }

    private void sendAnswers(String processId, QuestionSetAnswerDto answers) {
        engineMessageRouter.dispatch(
                null,
                processId,
                PendingMessageDocument.builder()
                        .type(PendingMessageType.USER_CHAT_INPUT)
                        .at(Instant.now())
                        .fromUser(USERNAME)
                        .content("Answers")
                        .questionAnswers(answers)
                        .build());
    }

    private static boolean mentions(Map<String, Object> topic, String... refs) {
        Object ref = topic.get("evidenceRef");
        for (String r : refs) {
            if (r.equals(ref)) {
                return true;
            }
        }
        return false;
    }

    private static String text(Map<String, Object> topic) {
        return (topic.get("key") + " " + topic.get("title") + " " + topic.get("question") + " "
                        + topic.get("evidenceQuote") + " " + topic.get("findingReason"))
                .toLowerCase(Locale.ROOT);
    }

    private static String normalise(String s) {
        return s.toLowerCase(Locale.ROOT)
                .replaceAll("[\\u201C\\u201D\\u201E\"`'*_]", "")
                .replaceAll("\\s+", " ")
                .strip()
                .replaceAll("[.,;:!?]+$", "");
    }

    @SuppressWarnings("unchecked")
    private Map<String, Object> state(String processId) {
        Document row = mongo.getCollection("think_processes")
                .find(Filters.eq("_id", new ObjectId(processId)))
                .first();
        assertThat(row).isNotNull();
        Document engineParams = row.get("engineParams", Document.class);
        Object raw = engineParams == null ? null : engineParams.get(WonkoEngine.STATE_KEY);
        return raw instanceof Map<?, ?> m ? (Map<String, Object>) m : Map.of();
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> pendingSet(Map<String, Object> state) {
        Object raw = state.get("pendingSet");
        return raw instanceof Map<?, ?> m ? (Map<String, Object>) m : null;
    }

    @SuppressWarnings("unchecked")
    private static List<Map<String, Object>> questions(Map<String, Object> set) {
        return (List<Map<String, Object>>) set.get("questions");
    }

    @SuppressWarnings("unchecked")
    private static List<Map<String, Object>> list(Object raw) {
        return raw instanceof List<?> l ? (List<Map<String, Object>>) l : List.of();
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> map(Object raw) {
        return raw instanceof Map<?, ?> m ? (Map<String, Object>) m : Map.of();
    }

    @SuppressWarnings("unchecked")
    private List<Map<String, Object>> registerTopics() {
        Document entry = mongo.getCollection("memories")
                .find(Filters.and(
                        Filters.eq("kind", "REVIEW"),
                        Filters.eq("projectId", PROJECT),
                        Filters.eq("metadata.subjectKey", "documents:" + SUBJECT),
                        Filters.eq("supersededAt", null)))
                .sort(Sorts.descending("createdAt"))
                .first();
        assertThat(entry).as("review register in project memory").isNotNull();
        return (List<Map<String, Object>>)
                (Object) Document.parse(entry.getString("content")).getList("topics", Document.class);
    }
}
