package de.mhus.vance.brain.thinkengine.action;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;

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
import dev.langchain4j.agent.tool.ToolExecutionRequest;
import dev.langchain4j.data.message.AiMessage;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.json.JsonMapper;

/**
 * Prose of a reply that skipped the action call must survive the correction
 * round: it streamed to the user as the answer, and the follow-up action often
 * only refers to it ("as explained above"). Without folding it back, the
 * committed chat message replaces the stream and the answer is gone.
 */
class StructuredActionEngineDroppedProseTest {

    private static final String ANSWER_PROSE = "## Flash loans\n\n"
            + "A flash loan is borrowed and repaid within one block. "
                    .repeat(12)
                    .strip();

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
        ctx = mock(ThinkEngineContext.class, org.mockito.Mockito.RETURNS_DEEP_STUBS);
    }

    @Test
    void summaryActionAfterProse_keepsTheProseInFrontOfTheMessage() {
        engine.replies.add(AiMessage.from(ANSWER_PROSE));
        engine.replies.add(action("ASK_USER", "As explained above. What next?"));

        StructuredActionEngine.ActionLoopResult result = run(2);

        assertThat(result.droppedProse()).isEqualTo(ANSWER_PROSE);
        assertThat(compose("As explained above. What next?", result).chatMessage())
                .isEqualTo(ANSWER_PROSE + "\n\nAs explained above. What next?");
    }

    @Test
    void reemittedProse_isNotShownTwice() {
        String rewrapped = ANSWER_PROSE.replace("\n\n", "\n");
        engine.replies.add(AiMessage.from(ANSWER_PROSE));
        engine.replies.add(action("ANSWER", rewrapped));

        StructuredActionEngine.ActionLoopResult result = run(2);

        assertThat(result.droppedProse()).isNull();
        assertThat(compose(rewrapped, result).chatMessage()).isEqualTo(rewrapped);
    }

    @Test
    void shortPreamble_isDropped() {
        engine.replies.add(AiMessage.from("Let me think about that."));
        engine.replies.add(action("ANSWER", "42"));

        assertThat(run(2).droppedProse()).isNull();
    }

    @Test
    void inlineReasoning_isNotTreatedAsProse() {
        engine.replies.add(AiMessage.from("<think>" + ANSWER_PROSE + "</think>"));
        engine.replies.add(action("ANSWER", "42"));

        assertThat(run(2).droppedProse()).isNull();
    }

    @Test
    void actionWrittenAsText_isNotTreatedAsProse() {
        engine.replies.add(
                AiMessage.from("{\"type\": \"ANSWER\", \"reason\": \"r\", \"message\": \"" + "x".repeat(500) + "\"}"));
        engine.replies.add(action("ANSWER", "42"));

        assertThat(run(2).droppedProse()).isNull();
    }

    @Test
    void silentOutcome_surfacesTheProseAlone() {
        engine.replies.add(AiMessage.from(ANSWER_PROSE));
        engine.replies.add(action("WAIT", null));

        StructuredActionEngine.ActionLoopResult result = run(2);
        StructuredActionEngine.ActionTurnOutcome outcome = compose(null, result);

        assertThat(outcome.chatMessage()).isEqualTo(ANSWER_PROSE);
        assertThat(outcome.awaitingUserInput()).isTrue();
    }

    @Test
    void renderedMessageAlreadyCarryingTheProse_staysUntouched() {
        engine.replies.add(AiMessage.from(ANSWER_PROSE));
        engine.replies.add(action("WAIT", null));

        StructuredActionEngine.ActionLoopResult result = run(2);
        String relayed = "Worker says:\n\n" + ANSWER_PROSE;

        assertThat(compose(relayed, result).chatMessage()).isEqualTo(relayed);
    }

    private static StructuredActionEngine.ActionTurnOutcome compose(
            String chatMessage, StructuredActionEngine.ActionLoopResult result) {
        return StructuredActionEngine.withDroppedProse(
                new StructuredActionEngine.ActionTurnOutcome(chatMessage, true), result);
    }

    private static AiMessage action(String type, String message) {
        String args = "{\"type\": \"" + type + "\", \"reason\": \"r\""
                + (message == null
                        ? ""
                        : ", \"message\": " + JsonMapper.builder().build().writeValueAsString(message))
                + "}";
        return AiMessage.from(ToolExecutionRequest.builder()
                .id("call-1")
                .name("test_action")
                .arguments(args)
                .build());
    }

    private StructuredActionEngine.ActionLoopResult run(int maxIters) {
        return engine.runStructuredActionLoop(
                mock(AiChat.class),
                tools -> List.of(),
                new ArrayList<>(List.of(dev.langchain4j.data.message.UserMessage.from("hello"))),
                ctx,
                process,
                maxIters,
                "default:fast",
                /*maxCorrections*/ 2,
                System.currentTimeMillis() + 60_000L);
    }

    /** Engine whose LLM rounds are the queued replies, in order. */
    private static final class ScriptedEngine extends StructuredActionEngine {

        private final Deque<AiMessage> replies = new ArrayDeque<>();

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
            return replies.removeFirst();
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
            return Set.of("ANSWER", "ASK_USER", "WAIT");
        }

        @Override
        protected ActionTurnOutcome handleAction(
                EngineAction action, ThinkProcessDocument process, ThinkEngineContext ctx) {
            return new ActionTurnOutcome("done", true);
        }
    }
}
