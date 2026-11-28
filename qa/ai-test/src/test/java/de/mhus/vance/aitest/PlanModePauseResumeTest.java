package de.mhus.vance.aitest;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import com.mongodb.client.model.Filters;
import java.time.Duration;
import java.util.List;
import org.bson.Document;
import org.bson.types.ObjectId;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

/**
 * Stress test #1 — Pause + Resume mid-EXECUTING.
 *
 * <p>Exercises the user-pressed-ESC path: Arthur enters Plan-Mode,
 * begins {@code EXECUTING}, the user sends {@code /pause}, Arthur
 * transitions to {@code PAUSED} at the next safe boundary (halt-flag
 * +/} lane-task), the persistent TodoList survives the freeze, and a
 * follow-up chat message auto-resumes via {@code ProcessSteerHandler}.
 *
 * <p>What this test pins down:
 * <ul>
 *   <li>{@code /pause} reaches the chat-process — status flips to
 *       {@code PAUSED} and the halt-flag is honored.</li>
 *   <li>The {@code todos} array on the persistent document is
 *       <em>not</em> wiped by the pause-task (no implicit reset).</li>
 *   <li>A user follow-up chat reaches the auto-resume branch in
 *       {@code ProcessSteerHandler} → status goes back to a drainable
 *       state and the plan moves forward.</li>
 * </ul>
 *
 * <p>LLM-driven — costs API tokens. Aborts cleanly when no default
 * AI provider is configured. Cheaper to run against
 * {@code gemini-2.5-flash} (set as the default in
 * {@code init-settings.yaml}) than against pro.
 *
 * <p>Run via {@code scripts/qa.sh -Dtest=PlanModePauseResumeTest}.
 */
@Tag("llm")
class PlanModePauseResumeTest extends AbstractAiTest {

    /**
     * Host access here is agent-driven: the model decides which files it
     * reads and which commands it runs, so an allow-list cannot be
     * enumerated up front without a full LLM suite run. Opting out keeps
     * the previous behaviour and makes the exception greppable — convert
     * to {@link #footPolicyResource()} the next time this test is run
     * against a real model and its actual tool calls can be read off.
     */
    @Override
    protected boolean footSandboxEnabled() {
        return false;
    }

    /** Window for Arthur to reach EXECUTING after the initial chat. */
    private static final Duration EXEC_TIMEOUT = Duration.ofMinutes(3);

    /**
     * Window for {@code haltRequested=true} to materialise on the
     * persistent record. {@code ProcessPauseHandler} writes the flag
     * synchronously before queueing the lane-task, so this is just
     * "the PROCESS_PAUSE frame reached brain" — bounded by WS
     * round-trip latency, not by Arthur's current LLM call.
     */
    private static final Duration HALT_FLAG_TIMEOUT = Duration.ofSeconds(60);

    /**
     * Window for the lane-task to flip {@code status=PAUSED}. Generous
     * because the pause-task can sit behind an in-flight LLM call /
     * tool-call timeout (30-60 s in worst case for client_file_list).
     */
    private static final Duration PAUSE_TIMEOUT = Duration.ofMinutes(3);

    /** Window for the auto-resume to flip the chat-process off PAUSED. */
    private static final Duration RESUME_TIMEOUT = Duration.ofMinutes(2);

    @Test
    void pauseDuringExecuting_preservesTodos_resumesOnChat() throws Exception {
        assumeAiProviderConfigured();

        String arthurId = connectAndCreateSession("instant-hole");

        // Plan-Mode trigger: a multi-step implementation task. Arthur
        // pauses at PROPOSE_PLAN by design — execution starts on user
        // approval. The hypothetical-design framing keeps the request
        // answerable without filesystem access (same idea as
        // ArthurPlanModeAutoTriggerTest).
        String task =
                "Plane bitte ein neues Feature: einen Vance-Action-Typ "
                + "'NOTIFY_TEAM' für Arthur. Das ist eine "
                + "Architektur-Änderung, die das Action-Schema, einen "
                + "Handler in der Engine und einen Unit-Test berührt. "
                + "Lege mir einen schrittweisen Plan vor (3-5 Phasen). "
                + "Falls du den Quellcode nicht erreichen kannst, "
                + "entwirf den Plan hypothetisch aus deinem Wissen — "
                + "frage nicht nach Klärung, sondern erstelle direkt "
                + "PROPOSE_PLAN.";

        // 1. Send the plan-request synchronously — Arthur should stop
        //    at PROPOSE_PLAN waiting for approval, so the HTTP call
        //    returns within the normal foot.chat() timeout.
        foot.chat(task);

        // 2. Wait for PLANNING mode (PROPOSE_PLAN's handler flips it
        //    atomically along with the TodoList write).
        Document planning = pollForOne(
                "think_processes",
                Filters.and(
                        Filters.eq("_id", new ObjectId(arthurId)),
                        Filters.eq("mode", "PLANNING")),
                EXEC_TIMEOUT);
        assertThat(planning)
                .as("Arthur should reach PLANNING within %ds — see %s",
                        EXEC_TIMEOUT.toSeconds(),
                        foot.workdir().resolve("foot.log"))
                .isNotNull();

        // 3. Approve the plan. Arthur emits START_EXECUTION on user
        //    "ok" / "los" — that flips mode to EXECUTING. Run in a
        //    worker thread because executing the whole plan may exceed
        //    foot.chat()'s default 150 s timeout; we don't need its
        //    return value, only the mode flip.
        Thread executeThread = new Thread(() -> {
            try {
                foot.chat("OK, das passt. Bitte führ den Plan jetzt aus.");
            } catch (Exception ignored) {
                // Long-running execution may time the HTTP call out —
                // we read Mongo, not the response.
            }
        }, "execute-driver");
        executeThread.setDaemon(true);
        executeThread.start();

        // 4. Wait until Arthur has entered EXECUTING with a non-empty
        //    TodoList. Plan-Mode-Service flips the mode + persists the
        //    todos atomically before yielding the lane, so seeing
        //    mode=EXECUTING + non-empty todos is the right couple.
        Document executing = pollForOne(
                "think_processes",
                Filters.and(
                        Filters.eq("_id", new ObjectId(arthurId)),
                        Filters.eq("mode", "EXECUTING")),
                EXEC_TIMEOUT);
        assertThat(executing)
                .as("Arthur should reach EXECUTING within %ds — see %s",
                        EXEC_TIMEOUT.toSeconds(),
                        foot.workdir().resolve("foot.log"))
                .isNotNull();

        @SuppressWarnings("unchecked")
        List<Document> todosBeforePause = executing.getList("todos", Document.class);
        assertThat(todosBeforePause)
                .as("EXECUTING mode must carry a non-empty TodoList")
                .isNotNull()
                .isNotEmpty();
        int todosCountBefore = todosBeforePause.size();

        // 2. Send /pause. The brain's ProcessPauseHandler sets the
        //    out-of-band halt flag immediately and queues a lane-task
        //    to flip status to PAUSED at the next safe boundary.
        FootProcess.CommandResult pause = foot.command("/pause");
        assertThat(pause.matched())
                .as("/pause must dispatch to PauseCommand").isTrue();

        // 3a. First proof that /pause reached the brain: haltRequested
        //     gets written synchronously in pauseActiveInSession, even
        //     before the lane-task can run. The PROCESS_PAUSE WS frame
        //     may queue behind chat-streaming frames on a busy session,
        //     so we allow a generous window. This poll separates "did
        //     the pause arrive" from "did Arthur actually pause".
        Document haltSeen = pollForOne(
                "think_processes",
                Filters.and(
                        Filters.eq("_id", new ObjectId(arthurId)),
                        Filters.eq("haltRequested", true)),
                HALT_FLAG_TIMEOUT);
        assertThat(haltSeen)
                .as("haltRequested=true should appear within %ds — the "
                        + "PROCESS_PAUSE WS frame must reach the brain "
                        + "even with chat streaming traffic in flight",
                        HALT_FLAG_TIMEOUT.toSeconds())
                .isNotNull();

        // 3b. Then the actual transition. The lane-task that flips
        //     status to PAUSED only runs after Arthur's current LLM
        //     call / tool-call finishes (typically 5-60 s; up to a
        //     few minutes if a tool times out and retries).
        Document paused = pollForOne(
                "think_processes",
                Filters.and(
                        Filters.eq("_id", new ObjectId(arthurId)),
                        Filters.eq("status", "PAUSED")),
                PAUSE_TIMEOUT);
        assertThat(paused)
                .as("Arthur should reach PAUSED within %ds after /pause",
                        PAUSE_TIMEOUT.toSeconds())
                .isNotNull();

        // 4. Plan-state must survive the pause. The TodoList is the
        //    canary: if pauseActiveInSession or some halt-handler had
        //    a bug that cleared/reset todos, we'd see it here.
        @SuppressWarnings("unchecked")
        List<Document> todosDuringPause = paused.getList("todos", Document.class);
        assertThat(todosDuringPause)
                .as("pause must not wipe the TodoList — expected %d items, got %s",
                        todosCountBefore, todosDuringPause)
                .hasSize(todosCountBefore);
        assertThat(paused.getString("mode"))
                .as("pause must not change mode — should still be EXECUTING")
                .isEqualTo("EXECUTING");

        // 5. Auto-resume: a regular user chat lands on
        //    ProcessSteerHandler, which flips PAUSED → IDLE and
        //    clears the halt-flag before enqueueing the message.
        //    Run it in a thread again so the test continues polling
        //    even if the chat round-trip is long.
        Thread resumeThread = new Thread(() -> {
            try {
                foot.chat("Mach mit dem nächsten Schritt weiter und schließe den Plan ab.");
            } catch (Exception ignored) {}
        }, "resume-driver");
        resumeThread.setDaemon(true);
        resumeThread.start();

        // 6. Wait for Arthur to leave PAUSED. The status must flip to
        //    IDLE/RUNNING (any drainable state). We poll for "not
        //    PAUSED" — the exact transient state isn't important.
        Document afterResume = pollForOne(
                "think_processes",
                Filters.and(
                        Filters.eq("_id", new ObjectId(arthurId)),
                        Filters.ne("status", "PAUSED")),
                RESUME_TIMEOUT);
        assertThat(afterResume)
                .as("Arthur should auto-resume off PAUSED within %ds after a new chat",
                        RESUME_TIMEOUT.toSeconds())
                .isNotNull();
        // The halt flag must be cleared too — otherwise the next lane
        // turn would immediately bail again.
        assertThat(afterResume.getBoolean("haltRequested", false))
                .as("auto-resume must clear haltRequested")
                .isFalse();

        // TodoList still intact after the resume.
        @SuppressWarnings("unchecked")
        List<Document> todosAfterResume = afterResume.getList("todos", Document.class);
        assertThat(todosAfterResume)
                .as("resume must not wipe the TodoList")
                .hasSize(todosCountBefore);

        // Best-effort: give the resume-thread a moment to settle so
        // its HTTP call doesn't dangle into the next test class
        // (per-class foot subprocess is reused).
        resumeThread.join(Duration.ofSeconds(30).toMillis());
    }

    /**
     * Duplicate of {@code ArthurPlanModeAutoTriggerTest#assumeAiProviderConfigured}
     * — inlined here instead of lifted to {@link AbstractAiTest} so the
     * shared base stays minimal. Skips the test cleanly when no provider
     * is configured (CI without API keys).
     */
    private void assumeAiProviderConfigured() {
        Document providerSetting = findOne("settings", Filters.and(
                Filters.eq("tenantId", "acme"),
                Filters.eq("key", "ai.default.provider")));
        String provider = providerSetting == null
                ? null
                : providerSetting.getString("value");
        assumeTrue(provider != null && !provider.isBlank(),
                "Test requires ai.default.provider to be set — configure "
                        + "an LLM provider in confidential/init-settings.yaml.");

        Document apiKey = findOne("settings", Filters.and(
                Filters.eq("tenantId", "acme"),
                Filters.eq("key", "ai.provider." + provider + ".apiKey")));
        String enc = apiKey == null ? null : apiKey.getString("value");
        assumeTrue(enc != null && !enc.isBlank(),
                "Test requires ai.provider." + provider + ".apiKey "
                        + "to be configured for the active default provider '"
                        + provider + "'");
    }
}
