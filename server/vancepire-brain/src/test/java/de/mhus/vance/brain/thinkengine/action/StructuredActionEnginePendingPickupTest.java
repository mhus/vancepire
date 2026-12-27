package de.mhus.vance.brain.thinkengine.action;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import de.mhus.vance.brain.ai.AiChat;
import de.mhus.vance.brain.events.StreamingProperties;
import de.mhus.vance.brain.guard.ShootyGuardService;
import de.mhus.vance.brain.progress.LlmCallTracker;
import de.mhus.vance.brain.thinkengine.SteerMessage;
import de.mhus.vance.brain.thinkengine.SystemPromptComposer;
import de.mhus.vance.brain.thinkengine.ThinkEngineContext;
import de.mhus.vance.brain.thinkengine.TurnContextHandler;
import de.mhus.vance.brain.thinkengine.TurnContextHandlerRegistry;
import de.mhus.vance.shared.thinkprocess.ThinkProcessDocument;
import de.mhus.vance.shared.thinkprocess.ThinkProcessService;
import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.data.message.ChatMessage;
import dev.langchain4j.data.message.UserMessage;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.json.JsonMapper;

/**
 * Take-up of queued input inside a running turn ("active message queue").
 *
 * <p>The contract under test: what arrives while the turn is running joins the
 * conversation before the next LLM call. The turn is not cut short — only Stop
 * and Pause do that — and engines that did not opt in leave the queue alone.
 */
class StructuredActionEnginePendingPickupTest {

    private ScriptedEngine engine;
    private ThinkProcessDocument process;
    private ThinkEngineContext ctx;

    @BeforeEach
    void setUp() {
        engine = new ScriptedEngine();
        process = ThinkProcessDocument.builder()
                .id("p1")
                .tenantId("acme")
                .projectId("proj")
                .sessionId("s1")
                .build();
        ctx = mock(ThinkEngineContext.class);
    }

    @Test
    void queuedInputMidTurn_joinsTheRunningTurn() {
        ScriptedEngine pickup = new PickupEngine();
        when(ctx.hasPending()).thenReturn(false, true, false);
        List<ChatMessage> conversation = conversation();

        runOn(pickup, conversation, 3, () -> takenUp(UserMessage.from("and also the tests")));

        assertThat(pickup.llmRounds)
                .as("queued input does not end the turn — the budget runs on")
                .isEqualTo(3);
        assertThat(conversation)
                .filteredOn(m -> m instanceof UserMessage u && u.singleText().equals("and also the tests"))
                .hasSize(1);
    }

    @Test
    void queuedInput_isSeenByTheVeryNextLlmCall() {
        ScriptedEngine pickup = new PickupEngine();
        when(ctx.hasPending()).thenReturn(false, true, false);

        runOn(pickup, conversation(), 2, () -> takenUp(UserMessage.from("<process-event/>")));

        assertThat(pickup.lastRequest)
                .anyMatch(m -> m instanceof UserMessage u && u.singleText().equals("<process-event/>"));
    }

    @Test
    void pickupDisabled_leavesTheQueueAlone() {
        when(ctx.hasPending()).thenReturn(true);
        List<String> taken = new ArrayList<>();

        runOn(engine, conversation(), 3, () -> {
            taken.add("drained");
            return takenUp();
        });

        assertThat(taken)
                .as("deterministic runners and workers keep turn-atomic processing")
                .isEmpty();
        assertThat(engine.llmRounds).isEqualTo(3);
    }

    @Test
    void noQueuedInput_drainsNothing() {
        ScriptedEngine pickup = new PickupEngine();
        when(ctx.hasPending()).thenReturn(false);
        List<String> taken = new ArrayList<>();

        runOn(pickup, conversation(), 3, () -> {
            taken.add("drained");
            return takenUp();
        });

        assertThat(taken).isEmpty();
        assertThat(pickup.llmRounds).isEqualTo(3);
    }

    @Test
    void wallclockExceeded_leavesTheQueueForTheNextTurn() {
        ScriptedEngine pickup = new PickupEngine();
        when(ctx.hasPending()).thenReturn(true);
        List<String> taken = new ArrayList<>();

        pickup.runStructuredActionLoop(
                mock(AiChat.class),
                tools -> List.of(),
                conversation(),
                ctx,
                process,
                3,
                "default:fast",
                /*maxCorrections*/ 2,
                System.currentTimeMillis() - 1,
                Set.of(),
                null,
                () -> {
                    taken.add("drained");
                    return takenUp();
                });

        assertThat(taken)
                .as("no LLM call follows — draining would swallow the message")
                .isEmpty();
        assertThat(pickup.llmRounds).isZero();
    }

    @Test
    void userMessage_restartsTheIterationCount() {
        ScriptedEngine pickup = new PickupEngine();
        when(ctx.hasPending()).thenReturn(false, false, true, false);

        pickup.runStructuredActionLoop(
                mock(AiChat.class),
                tools -> List.of(),
                conversation(),
                ctx,
                process,
                3,
                "default:fast",
                // Enough that prose replies do not end the loop before its budget does.
                /*maxCorrections*/ 10,
                System.currentTimeMillis() + 60_000L,
                Set.of(),
                null,
                () -> new StructuredActionEngine.TakenUp(List.of(UserMessage.from("one more thing")), 3));

        assertThat(pickup.llmRounds)
                .as("two rounds spent, then a fresh budget of three")
                .isEqualTo(5);
    }

    private static StructuredActionEngine.TakenUp takenUp(ChatMessage... messages) {
        return new StructuredActionEngine.TakenUp(List.of(messages), 0);
    }

    private static List<ChatMessage> conversation() {
        return new ArrayList<>(List.of(UserMessage.from("hello")));
    }

    private StructuredActionEngine.ActionLoopResult runOn(
            ScriptedEngine target,
            List<ChatMessage> messages,
            int maxIters,
            StructuredActionEngine.MidTurnInbox midTurnInbox) {
        return target.runStructuredActionLoop(
                mock(AiChat.class),
                tools -> List.of(),
                messages,
                ctx,
                process,
                maxIters,
                "default:fast",
                /*maxCorrections*/ 2,
                System.currentTimeMillis() + 60_000L,
                Set.of(),
                null,
                midTurnInbox);
    }

    /**
     * Scripted engine: every LLM round returns free text and no tool calls,
     * so the loop runs into the next iteration (where the loop-head checks
     * live) until the budget ends.
     */
    private static class ScriptedEngine extends StructuredActionEngine {

        private int llmRounds = 0;
        private List<ChatMessage> lastRequest = List.of();
        private final String replyText = "working on it";

        ScriptedEngine() {
            super(
                    new StreamingProperties(),
                    mock(LlmCallTracker.class),
                    JsonMapper.builder().build(),
                    mock(SystemPromptComposer.class),
                    mock(ShootyGuardService.class),
                    mock(ActionLoopJudgeService.class),
                    mock(ThinkProcessService.class),
                    new TurnContextHandlerRegistry(List.<TurnContextHandler>of()),
                    mock(de.mhus.vance.brain.ai.attachment.AttachedUserMessageComposer.class));
        }

        @Override
        protected AiMessage streamOneIteration(
                AiChat aiChat,
                dev.langchain4j.model.chat.request.ChatRequest request,
                ThinkEngineContext ctx,
                ThinkProcessDocument process,
                String modelAlias) {
            llmRounds++;
            lastRequest = List.copyOf(request.messages());
            return AiMessage.from(replyText);
        }

        @Override
        public String name() {
            return "scripted-engine";
        }

        @Override
        public String title() {
            return name();
        }

        @Override
        public String description() {
            return name();
        }

        @Override
        public String version() {
            return "0.0.1";
        }

        @Override
        public void start(ThinkProcessDocument p, ThinkEngineContext ctx) {
            // stub
        }

        @Override
        public void resume(ThinkProcessDocument p, ThinkEngineContext ctx) {
            // stub
        }

        @Override
        public void suspend(ThinkProcessDocument p, ThinkEngineContext ctx) {
            // stub
        }

        @Override
        public void stop(ThinkProcessDocument p, ThinkEngineContext ctx) {
            // stub
        }

        @Override
        public void steer(ThinkProcessDocument p, ThinkEngineContext ctx, SteerMessage message) {
            // stub
        }

        @Override
        protected String actionToolName() {
            return "test_action";
        }

        @Override
        protected String actionToolDescription() {
            return "test";
        }

        @Override
        protected Map<String, Object> actionToolSchema() {
            return Map.of();
        }

        @Override
        protected Set<String> supportedActionTypes() {
            return Set.of();
        }

        @Override
        protected ActionTurnOutcome handleAction(
                EngineAction action, ThinkProcessDocument process, ThinkEngineContext ctx) {
            return new ActionTurnOutcome("done", true);
        }
    }

    /** Opted-in engine — the Arthur/Eddie posture. */
    private static final class PickupEngine extends ScriptedEngine {

        @Override
        protected boolean pickupPendingMidLoop(ThinkProcessDocument process) {
            return true;
        }
    }
}
