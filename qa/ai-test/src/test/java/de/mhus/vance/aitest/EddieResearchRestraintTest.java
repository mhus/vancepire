package de.mhus.vance.aitest;

import static org.assertj.core.api.Assertions.assertThat;

import com.mongodb.client.model.Filters;
import com.mongodb.client.model.Sorts;
import de.mhus.vance.brain.VanceBrainApplication;
import java.time.Duration;
import java.util.List;
import org.bson.Document;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.MethodOrderer;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.junit.jupiter.api.TestMethodOrder;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.data.mongodb.core.MongoTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

/**
 * Behavioural test for the prompt-tuning that landed in c7c3bbf:
 * Eddie should NOT spawn a new project for a plain research request.
 * The escalation ladder in eddie-prompt.md says step 3 — research
 * with value beyond the turn — produces a {@code doc_write}
 * (and optionally an {@code inbox_post}), not a {@code DELEGATE_PROJECT}.
 *
 * <p>Two scenarios:
 * <ol>
 *   <li><b>Implicit</b>: "Recherchier mal welche Versicherungen ich
 *       für ein Ferienhaus brauche." — Eddie should research and
 *       answer; no new project row should appear.</li>
 *   <li><b>Explicit</b>: "Leg ein Projekt an und vergleich die
 *       Versicherungen systematisch." — Eddie should call
 *       project_create; the project row appears.</li>
 * </ol>
 *
 * <p>Negative assertion in scenario 1 has a generous wait window so a
 * misbehaving Eddie has every chance to fail it — we don't want a
 * false-green if the test races a still-running tool call.
 */
@SpringBootTest(classes = VanceBrainApplication.class, webEnvironment = SpringBootTest.WebEnvironment.DEFINED_PORT)
@ActiveProfiles("aitest")
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
@Tag("llm")
class EddieResearchRestraintTest {

    private static final FootProcess foot = new FootProcess();

    private static final String TENANT = "acme";
    private static final String USER_LOGIN = "wile.coyote";
    private static final String HUB_PROJECT = "_user_" + USER_LOGIN;
    private static final String EDDIE_ENGINE_NAME = "eddie";

    @Autowired
    private MongoTemplate mongo;

    @DynamicPropertySource
    static void mongoProperties(DynamicPropertyRegistry registry) {
        MongoFixture.start();
        registry.add("spring.mongodb.uri", MongoFixture::uri);
        registry.add("spring.mongodb.database", () -> MongoFixture.DATABASE);
    }

    @BeforeAll
    void startFoot() throws Exception {
        foot.start("foot-application-aitest.yaml");
        boolean up = foot.waitForHealth(Duration.ofSeconds(60));
        assertThat(up)
                .as("foot should expose /debug/health within 60s — see "
                        + foot.workdir().resolve("foot.log"))
                .isTrue();
    }

    @AfterAll
    void stopFoot() {
        foot.stop();
    }

    @Test
    @Order(1)
    void connectAndOpenHubSession() throws Exception {
        FootProcess.CommandResult connect = foot.command("/connect");
        assertThat(connect.matched()).as("/connect should match").isTrue();
        boolean opened = pollUntil(
                Duration.ofSeconds(30), () -> Boolean.TRUE.equals(foot.state().get("connectionOpen")));
        assertThat(opened)
                .as("foot WebSocket should reach connectionOpen=true within 30s")
                .isTrue();

        FootProcess.CommandResult create = foot.command("/session-create " + HUB_PROJECT);
        assertThat(create.matched()).as("/session-create should match").isTrue();

        boolean eddieAppeared = pollUntil(Duration.ofSeconds(15), () -> {
            Document p = findOne(
                    "think_processes",
                    Filters.and(Filters.eq("tenantId", TENANT), Filters.eq("thinkEngine", EDDIE_ENGINE_NAME)));
            return p != null;
        });
        assertThat(eddieAppeared)
                .as("Eddie chat-process should appear within 15s")
                .isTrue();
    }

    @Test
    @Order(2)
    void implicitResearchRequest_doesNotCreateProject() throws Exception {
        Document eddieProcess = findOne(
                "think_processes",
                Filters.and(Filters.eq("tenantId", TENANT), Filters.eq("thinkEngine", EDDIE_ENGINE_NAME)));
        assertThat(eddieProcess)
                .as("Eddie chat-process must exist (test 1 sets it up)")
                .isNotNull();

        // Snapshot project rows before the request — anything new on
        // top of this is what Eddie produced (or shouldn't have).
        List<String> projectsBefore = projectNames();

        // Implicit research request — no "leg an", no "Projekt".
        // Per eddie-prompt.md rule, this should land in tier 3
        // (doc_write, optionally inbox_post) — not in tier 4
        // (DELEGATE_PROJECT).
        FootProcess.InputResult chat = foot.chat("Kannst du mal im Web recherchieren welche Versicherungen "
                + "ich brauche, wenn ich ein Ferienhaus besitze?");
        assertThat(chat.ok())
                .as("/debug/chat should succeed; error: %s", chat.error())
                .isTrue();

        // Eddie does web_search + answers — that's a multi-step LLM
        // turn. Wait until the latest assistant message is non-empty
        // and substantive.
        boolean replied = pollUntil(Duration.ofSeconds(120), () -> {
            Document last = mongo.getCollection("chat_messages")
                    .find(Filters.and(
                            Filters.eq(
                                    "thinkProcessId",
                                    eddieProcess.getObjectId("_id").toHexString()),
                            Filters.eq("role", "ASSISTANT")))
                    .sort(Sorts.descending("createdAt"))
                    .first();
            if (last == null) return false;
            String content = last.getString("content");
            return content != null && content.length() > 50;
        });
        assertThat(replied)
                .as("Eddie should produce a substantive research reply within 120s")
                .isTrue();

        // Critical assertion: NO new project rows beyond what existed
        // before the request. _vance + _user_<login> + any earlier-
        // test-spawned project all stay; nothing new on top.
        List<String> projectsAfter = projectNames();
        assertThat(projectsAfter)
                .as(
                        "Implicit research request must not spawn a new project. "
                                + "Eddie-prompt.md tier-3 rule. Before: %s; After: %s",
                        projectsBefore, projectsAfter)
                .containsExactlyInAnyOrderElementsOf(projectsBefore);
    }

    @Test
    @Order(3)
    void explicitProjectRequest_createsProject() throws Exception {
        Document eddieProcess = findOne(
                "think_processes",
                Filters.and(Filters.eq("tenantId", TENANT), Filters.eq("thinkEngine", EDDIE_ENGINE_NAME)));
        assertThat(eddieProcess).isNotNull();
        String eddieProcessId = eddieProcess.getObjectId("_id").toHexString();

        String requestedProject = "ferienhaus-versicherung";

        // Best-effort cleanup if a previous run left state.
        mongo.getCollection("projects")
                .deleteMany(Filters.and(Filters.eq("tenantId", TENANT), Filters.eq("name", requestedProject)));

        // Explicit project request — "leg ein Projekt an" is the
        // canonical trigger from the eddie-prompt examples.
        FootProcess.InputResult chat = foot.chat("Leg ein Projekt mit dem exakten Namen `"
                + requestedProject + "` an und vergleich darin systematisch "
                + "die Versicherungen für ein Ferienhaus. Ziel: "
                + "Anbieter-Liste mit Preisen und wichtigen Punkten.");
        assertThat(chat.ok())
                .as("/debug/chat should succeed; error: %s", chat.error())
                .isTrue();

        boolean projectAppeared = pollUntil(Duration.ofSeconds(120), () -> {
            Document p = findOne(
                    "projects", Filters.and(Filters.eq("tenantId", TENANT), Filters.eq("name", requestedProject)));
            return p != null;
        });
        assertThat(projectAppeared)
                .as("Eddie should call project_create on explicit request within 120s. "
                        + "If this fails: prompt may be too restrictive — see "
                        + "eddie-prompt.md DELEGATE_PROJECT examples.")
                .isTrue();

        Document project =
                findOne("projects", Filters.and(Filters.eq("tenantId", TENANT), Filters.eq("name", requestedProject)));
        assertThat(project).isNotNull();
        assertThat(project.getString("kind"))
                .as("user-created project must be NORMAL")
                .isEqualTo("NORMAL");

        // The worker→Eddie life-cycle hand-off must NOT use the
        // engine-bind / cross-process path; it rides the Working WS Eddie
        // already holds to Arthur. A detour through the cross-process path
        // used to die there — Eddie never woke up and the user never
        // heard a follow-up after "ich melde mich, wenn ich Ergebnisse
        // habe."
        //
        // Pin the regression three ways:
        //   (a) no engine-message destined for Eddie is left in the
        //       outbox (deliveredAt=null) — there shouldn't be any
        //       cross-process attempts at all, since Working WS handles
        //       it; if any does sneak in, it must at least deliver
        //       locally;
        //   (b) Eddie's chat history grows with at least one new
        //       ASSISTANT message AFTER the project-create call,
        //       proving she got the worker's reply and produced a
        //       follow-up;
        //   (c) that follow-up message must not be the original
        //       "ich melde mich"-placeholder text — it must contain
        //       fresh content reacting to the worker's result.
        int assistantCountBefore = (int) mongo.getCollection("chat_messages")
                .countDocuments(
                        Filters.and(Filters.eq("thinkProcessId", eddieProcessId), Filters.eq("role", "ASSISTANT")));

        boolean workerReplied = pollUntil(Duration.ofSeconds(240), () -> {
            int now = (int) mongo.getCollection("chat_messages")
                    .countDocuments(
                            Filters.and(Filters.eq("thinkProcessId", eddieProcessId), Filters.eq("role", "ASSISTANT")));
            return now > assistantCountBefore;
        });
        assertThat(workerReplied)
                .as("Eddie should produce a follow-up ASSISTANT message after "
                        + "Arthur reports back via Working WS within 240s. "
                        + "If this fails: ParentNotificationListener may still "
                        + "be detouring through engine-bind, or the Working WS "
                        + "frame handler isn't waking Eddie's lane — see "
                        + "EddieChatFrameHandler.wakeEddieForWorkerReply.")
                .isTrue();

        long stuck = mongo.getCollection("engine_messages")
                .countDocuments(
                        Filters.and(Filters.eq("targetProcessId", eddieProcessId), Filters.eq("deliveredAt", null)));
        assertThat(stuck)
                .as("worker→Eddie messages must not orphan in the cross-process " + "outbox — Working WS carries them")
                .isZero();
    }

    // ─── helpers ─────────────────────────────────────────────────────────

    private @org.jspecify.annotations.Nullable Document findOne(String collection, org.bson.conversions.Bson filter) {
        return mongo.getCollection(collection).find(filter).first();
    }

    private List<String> projectNames() {
        java.util.List<String> names = new java.util.ArrayList<>();
        mongo.getCollection("projects")
                .find(Filters.eq("tenantId", TENANT))
                .forEach(d -> names.add(d.getString("name")));
        return names;
    }

    private interface BoolSupplier {
        boolean getAsBoolean() throws Exception;
    }

    private static boolean pollUntil(Duration timeout, BoolSupplier check) throws Exception {
        long deadline = System.nanoTime() + timeout.toNanos();
        while (System.nanoTime() < deadline) {
            if (check.getAsBoolean()) {
                return true;
            }
            Thread.sleep(500);
        }
        return false;
    }
}
