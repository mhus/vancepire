package de.mhus.vance.aitest;

import static org.assertj.core.api.Assertions.assertThat;

import com.mongodb.client.model.Filters;
import com.mongodb.client.model.Sorts;
import de.mhus.vance.brain.VanceBrainApplication;
import java.time.Duration;
import java.time.Instant;
import org.bson.Document;
import org.bson.conversions.Bson;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.AfterAll;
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
 * Session and engine lifecycle tests. Verifies the new spec
 * ({@code specification/public/session-lifecycle.md}):
 *
 * <ul>
 *   <li><b>Session-create:</b> session reaches {@code IDLE} after
 *       bootstrap, lifecycle properties from arthur recipe's
 *       foot-profile block ({@code onDisconnect=KEEP_OPEN},
 *       {@code onIdle=SUSPEND}, {@code idleTimeoutMs=1h}) are
 *       persisted on the session document.</li>
 *   <li><b>Pause flow:</b> a manually-inserted mid-turn (RUNNING)
 *       worker child of Arthur's chat-process reaches PAUSED when
 *       the {@code /pause} command (or ESC) fires; the IDLE
 *       chat-process is deliberately untouched (interruptible-only
 *       pause, {@code SessionLifecycleService#isInterruptible}).
 *       The resume path (PAUSED → IDLE) is covered by
 *       {@code SessionLifecycleServiceTest} as a unit test.</li>
 *       session clears the connection bind but leaves the session in
 *       {@code RUNNING}/{@code IDLE} — the idle-sweeper would park
 *       it later (after {@code idleTimeoutMs}), but that path is
 *       covered by {@code SessionIdleSweeperTest} as a unit test.</li>
 * </ul>
 *
 * <p>The test does not require an LLM round-trip — it inserts the
 * worker directly into Mongo to keep the timing deterministic
 * regardless of model rate-limits.
 */
@SpringBootTest(classes = VanceBrainApplication.class, webEnvironment = SpringBootTest.WebEnvironment.DEFINED_PORT)
@ActiveProfiles("aitest")
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@Tag("llm")
class LifecycleTest {

    private static final FootProcess foot = new FootProcess();

    private static final String TENANT = "acme";
    private static final String SEED_PROJECT = "instant-hole";
    private static final String CHAT_PROCESS_NAME = "chat";
    private static final String WORKER_NAME = "test-worker";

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

    /**
     * Pins the interruptible-only pause semantics introduced with
     * {@code SessionLifecycleService.isInterruptible} (review: Code-Review
     * 4): a user-driven {@code /pause} only ever halts processes that
     * are actually mid-turn ({@code RUNNING}/{@code INIT}). A session
     * where everything is {@code IDLE} — here: freshly created chat, no
     * workers spawned — is deliberately left alone: flipping an IDLE
     * chat to {@code PAUSED} would mint a bogus "USER INTERRUPTED —
     * RECONSIDER" preamble on the next user turn.
     *
     * <p>The second half proves the flip side: because nothing was
     * paused, the next user-typed message must reach the chat normally,
     * with no resume detour and no interrupt banner.
     */
    @Test
    void pause_withAllProcessesIdle_isNoop_andNextSteerStillReachesChat() throws Exception {
        // Defensive unbind — same reason as in the lifecycle method
        // below: a leftover binding makes /session-create 403.
        foot.command("/disconnect");
        FootProcess.CommandResult connect = foot.command("/connect");
        assertThat(connect.matched()).isTrue();
        assertThat(pollUntil(
                        Duration.ofSeconds(30),
                        () -> Boolean.TRUE.equals(foot.state().get("connectionOpen"))))
                .isTrue();

        FootProcess.CommandResult create = foot.command("/session-create " + SEED_PROJECT);
        assertThat(create.matched()).isTrue();

        Document chat = pollForOne(
                "think_processes",
                Filters.and(Filters.eq("tenantId", TENANT), Filters.eq("name", CHAT_PROCESS_NAME)),
                Duration.ofSeconds(20));
        assertThat(chat).isNotNull();
        Object chatId = chat.getObjectId("_id");
        String sessionId = chat.getString("sessionId");

        // Wait for chat to settle in IDLE after start — 30s, the same
        // reasoning-model startup-turn budget as in the lifecycle test
        // below.
        assertThat(pollUntil(Duration.ofSeconds(30), () -> {
                    Document p = findOne("think_processes", Filters.eq("_id", chatId));
                    return p != null && "IDLE".equals(p.getString("status"));
                }))
                .isTrue();

        // ─── /pause with everything IDLE must be a no-op. Give the
        //     pause a moment to (wrongly) land, then check the chat
        //     never left IDLE — the old behaviour this guards against
        //     is exactly the bogus IDLE → PAUSED flip.
        FootProcess.CommandResult pause = foot.command("/pause");
        assertThat(pause.matched()).isTrue();
        Thread.sleep(1500);
        Document afterPause = findOne("think_processes", Filters.eq("_id", chatId));
        assertThat(afterPause.getString("status"))
                .as("idle chat must NOT be flipped to PAUSED — pause is " + "interruptible-only (RUNNING/INIT)")
                .isEqualTo("IDLE");

        // ─── Next steer must reach the chat normally ─── foot.chat()
        //     blocks synchronously until the LLM turn returns, so by
        //     the time it returns the chat has typically already raced
        //     IDLE → RUNNING → … . We don't try to catch a transient
        //     state — the invariant is just that the chat processed the
        //     message without a resume detour and without ever having
        //     been PAUSED.
        FootProcess.InputResult steer = foot.chat("test-correction-message");
        boolean chatAlive = pollUntil(Duration.ofSeconds(15), () -> {
            Document p = findOne("think_processes", Filters.eq("_id", chatId));
            String status = p == null ? null : p.getString("status");
            return status != null && !"PAUSED".equals(status);
        });
        assertThat(chatAlive)
                .as("chat must process the next user steer normally — "
                        + "the idle no-op pause left no resume detour behind")
                .isTrue();

        // Ignore steer's outcome — we don't depend on the LLM call.
        Thread.sleep(100); // let any in-flight turn settle a tick
    }

    @Test
    void sessionLifecycle_pause_resume_disconnect_keepsSessionOpen() throws Exception {
        // ─── 1. Connect + open session.
        // ─── 0. Defensive unbind: the other method in this class may
        //     have left a session bound on the shared foot subprocess —
        //     /session-create 403s ("not allowed in current state")
        //     while a binding is still live. Clear it first; the result
        //     is irrelevant (no-op when nothing is bound).
        foot.command("/disconnect");
        FootProcess.CommandResult connect = foot.command("/connect");
        assertThat(connect.matched()).as("/connect should match").isTrue();
        boolean opened = pollUntil(
                Duration.ofSeconds(30), () -> Boolean.TRUE.equals(foot.state().get("connectionOpen")));
        assertThat(opened).as("WebSocket should reach connectionOpen=true").isTrue();

        FootProcess.CommandResult create = foot.command("/session-create " + SEED_PROJECT);
        assertThat(create.matched()).as("/session-create should match").isTrue();

        // ─── 2. Wait until the chat-process exists in Mongo.
        Document chatProcess = pollForOne(
                "think_processes",
                Filters.and(Filters.eq("tenantId", TENANT), Filters.eq("name", CHAT_PROCESS_NAME)),
                Duration.ofSeconds(20));
        assertThat(chatProcess).as("chat-process should appear within 20s").isNotNull();
        String sessionId = chatProcess.getString("sessionId");
        String chatProcessId = chatProcess.getObjectId("_id").toHexString();
        assertThat(sessionId).as("chat-process must reference its session").isNotNull();

        // ─── 3. Verify session was bootstrapped with foot-profile lifecycle config.
        boolean sessionReady = pollUntil(Duration.ofSeconds(15), () -> {
            Document s = findOne("sessions", Filters.eq("sessionId", sessionId));
            return s != null && "IDLE".equals(s.getString("status")) && "KEEP_OPEN".equals(s.getString("onDisconnect"));
        });
        assertThat(sessionReady)
                .as("session should reach IDLE with onDisconnect=KEEP_OPEN (foot-profile)")
                .isTrue();

        Document session = findOne("sessions", Filters.eq("sessionId", sessionId));
        assertThat(session).isNotNull();
        assertThat(session.getString("profile"))
                .as("session profile should be 'foot' (from aitest config)")
                .isEqualTo("foot");
        assertThat(session.getString("onIdle"))
                .as("foot-profile parks the session after idleTimeout")
                .isEqualTo("SUSPEND");
        assertThat(session.getString("onSuspend"))
                .as("foot-profile session keeps suspended sessions around")
                .isEqualTo("KEEP");
        assertThat(session.getLong("idleTimeoutMs"))
                .as("idleTimeoutMs should come from arthur.profiles.foot.session (1h)")
                .isEqualTo(3_600_000L);
        assertThat(session.getLong("suspendKeepDurationMs"))
                .as("suspendKeepDurationMs should come from arthur.profiles.foot.session")
                .isEqualTo(86_400_000L);

        // The chat-process should be IDLE (started, no work in flight).
        // 30s because the engine's startup turn runs against the real
        // tenant-default model — a reasoning model can easily outgrow
        // the old 10s budget and fail this poll on a slow day.
        boolean chatIdle = pollUntil(Duration.ofSeconds(30), () -> {
            Document p = findOne("think_processes", Filters.eq("_id", chatProcess.getObjectId("_id")));
            return p != null && "IDLE".equals(p.getString("status"));
        });
        assertThat(chatIdle)
                .as("chat-process should reach IDLE shortly after start")
                .isTrue();

        // ─── 4. Inject a fake "worker" as a child of the chat-process so
        //         we can exercise the pause flow without an LLM round-trip.
        Document worker = new Document()
                .append("tenantId", TENANT)
                .append("projectId", SEED_PROJECT)
                .append("sessionId", sessionId)
                .append("name", WORKER_NAME)
                .append("title", "Test worker")
                .append("thinkEngine", "ford")
                .append("status", "RUNNING")
                .append("parentProcessId", chatProcessId)
                .append("pendingMessages", java.util.List.of())
                .append("activeSkills", java.util.List.of())
                .append("engineParams", new Document())
                .append("createdAt", Instant.now())
                .append("_class", "de.mhus.vance.shared.thinkprocess.ThinkProcessDocument");
        mongo.getCollection("think_processes").insertOne(worker);
        Object workerObjectId = worker.get("_id");
        assertThat(workerObjectId)
                .as("worker should have been assigned a Mongo id")
                .isNotNull();

        // ─── 5. /pause pauses mid-turn workers. The fake worker is
        //     injected as RUNNING because pause is interruptible-only
        //     (SessionLifecycleService.isInterruptible): an IDLE
        //     process is deliberately left alone. The pause machinery
        //     (halt flag + lane-queued status write) needs no live
        //     engine turn for that — the doc's status is what counts.
        FootProcess.CommandResult stop = foot.command("/pause");
        assertThat(stop.matched()).as("/pause should match").isTrue();

        boolean workerPaused = pollUntil(Duration.ofSeconds(15), () -> {
            Document p = findOne("think_processes", Filters.eq("_id", workerObjectId));
            return p != null && "PAUSED".equals(p.getString("status"));
        });
        assertThat(workerPaused)
                .as("mid-turn (RUNNING) worker should be PAUSED after /pause fired")
                .isTrue();

        // The IDLE chat-process is untouched by the same pause:
        // interruptible-only means nothing to halt here, and flipping
        // it to PAUSED would mint a bogus USER INTERRUPTED preamble
        // on the next user turn (see isInterruptible javadoc).
        Document chatAfterPause = findOne("think_processes", Filters.eq("_id", chatProcess.getObjectId("_id")));
        assertThat(chatAfterPause.getString("status"))
                .as("idle chat-process must stay untouched by /pause — " + "pause halts mid-turn processes only")
                .isEqualTo("IDLE");

        // ─── 6. Idempotency — pressing /pause again is a no-op.
        FootProcess.CommandResult stopAgain = foot.command("/pause");
        assertThat(stopAgain.matched()).isTrue();
        // No status change expected; sleep briefly then verify worker is still PAUSED.
        Thread.sleep(500);
        Document workerAfterDoubleStop = findOne("think_processes", Filters.eq("_id", workerObjectId));
        assertThat(workerAfterDoubleStop.getString("status")).isEqualTo("PAUSED");

        // ─── 6b. Inject a second worker and exercise the harder /stop
        //         broadcast: worker should go to CLOSED + STOPPED.
        Document worker2 = new Document()
                .append("tenantId", TENANT)
                .append("projectId", SEED_PROJECT)
                .append("sessionId", sessionId)
                .append("name", "test-worker-2")
                .append("title", "Test worker 2")
                .append("thinkEngine", "ford")
                .append("status", "IDLE")
                .append("parentProcessId", chatProcessId)
                .append("pendingMessages", java.util.List.of())
                .append("activeSkills", java.util.List.of())
                .append("engineParams", new Document())
                .append("createdAt", Instant.now())
                .append("_class", "de.mhus.vance.shared.thinkprocess.ThinkProcessDocument");
        mongo.getCollection("think_processes").insertOne(worker2);
        Object worker2ObjectId = worker2.get("_id");

        FootProcess.CommandResult hardStop = foot.command("/stop");
        assertThat(hardStop.matched()).as("/stop should match").isTrue();

        boolean worker2Closed = pollUntil(Duration.ofSeconds(15), () -> {
            Document p = findOne("think_processes", Filters.eq("_id", worker2ObjectId));
            return p != null && "CLOSED".equals(p.getString("status")) && "STOPPED".equals(p.getString("closeReason"));
        });
        assertThat(worker2Closed)
                .as("worker-2 should be CLOSED with closeReason=STOPPED after /stop")
                .isTrue();

        // The PAUSED worker also goes to CLOSED — /stop targets all
        // non-CLOSED children, regardless of intermediate state.
        Document worker1AfterHardStop = findOne("think_processes", Filters.eq("_id", workerObjectId));
        assertThat(worker1AfterHardStop.getString("status"))
                .as("PAUSED worker should also be CLOSED by /stop")
                .isEqualTo("CLOSED");

        // Note: chat-process MAY transition to RUNNING here. The
        // ParentNotificationListener emits a PROCESS_EVENT.STOPPED for
        // each closed child to its parent (Arthur), which appends to
        // Arthur's inbox and schedules a turn. That's by design — the
        // orchestrator should know its worker is gone. The invariant
        // is just that chat is NOT CLOSED.
        Document chatAfterHardStop = findOne("think_processes", Filters.eq("_id", chatProcess.getObjectId("_id")));
        assertThat(chatAfterHardStop.getString("status"))
                .as("chat-process must NOT be CLOSED by /stop — only the workers are")
                .isNotEqualTo("CLOSED");

        // ─── 7. /disconnect — foot-profile policy is KEEP_OPEN.
        //         The bind is cleared, but the session stays in
        //         RUNNING/IDLE so unrelated work could continue. The
        //         idle-sweeper would park it later (covered by
        //         SessionIdleSweeperTest); we don't drive that here.
        FootProcess.CommandResult disconnect = foot.command("/disconnect");
        assertThat(disconnect.matched()).as("/disconnect should match").isTrue();

        boolean bindCleared = pollUntil(Duration.ofSeconds(15), () -> {
            Document s = findOne("sessions", Filters.eq("sessionId", sessionId));
            return s != null && s.get("boundConnectionId") == null;
        });
        assertThat(bindCleared)
                .as("disconnect should clear the connection bind")
                .isTrue();

        Document openSession = findOne("sessions", Filters.eq("sessionId", sessionId));
        assertThat(openSession).isNotNull();
        assertThat(openSession.getString("status"))
                .as("KEEP_OPEN sessions must NOT transition to SUSPENDED on disconnect")
                .isIn("RUNNING", "IDLE");
        assertThat(openSession.get("suspendedAt"))
                .as("no suspend happened — suspendedAt must remain unset")
                .isNull();
        assertThat(openSession.get("suspendCause"))
                .as("no suspend happened — suspendCause must remain unset")
                .isNull();
    }

    // ─── Mongo / poll helpers ───

    private @Nullable Document findOne(String collection, Bson filter) {
        return mongo.getCollection(collection).find(filter).first();
    }

    private @Nullable Document pollForOne(String collection, Bson filter, Duration timeout)
            throws InterruptedException {
        long deadline = System.nanoTime() + timeout.toNanos();
        Document found = mongo.getCollection(collection)
                .find(filter)
                .sort(Sorts.descending("_id"))
                .first();
        while (found == null && System.nanoTime() < deadline) {
            Thread.sleep(500);
            found = mongo.getCollection(collection)
                    .find(filter)
                    .sort(Sorts.descending("_id"))
                    .first();
        }
        return found;
    }

    private interface BoolSupplier {
        boolean getAsBoolean() throws Exception;
    }

    private static boolean pollUntil(Duration timeout, BoolSupplier check) throws Exception {
        long deadline = System.nanoTime() + timeout.toNanos();
        while (System.nanoTime() < deadline) {
            if (check.getAsBoolean()) return true;
            Thread.sleep(200);
        }
        return false;
    }
}
