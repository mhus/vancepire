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
import org.junit.jupiter.api.Test;
import tools.jackson.databind.json.JsonMapper;

/**
 * A correction budget of 0 means: prose without an action call is the answer.
 * It does not mean that a broken or rejected action gets no second try.
 */
class StructuredActionEngineCorrectionBudgetTest {

    private final ScriptedEngine engine = new ScriptedEngine();
    private final ThinkProcessDocument process = ThinkProcessDocument.builder()
            .id("p1")
            .tenantId("acme")
            .projectId("proj")
            .sessionId("s1")
            .build();
    private final ThinkEngineContext ctx = mock(ThinkEngineContext.class, org.mockito.Mockito.RETURNS_DEEP_STUBS);

    @Test
    void zeroBudget_takesProseAsTheAnswerWithoutAnotherRound() {
        engine.replies.add(AiMessage.from("The board has three cards."));
        engine.replies.add(AiMessage.from("never requested"));

        StructuredActionEngine.ActionLoopResult result = run(0);

        assertThat(result.action().params().get("message")).isEqualTo("The board has three cards.");
        assertThat(engine.replies).hasSize(1);
    }

    @Test
    void zeroBudget_stillRetriesAnInvalidAction() {
        engine.replies.add(action("NOPE"));
        engine.replies.add(action("ANSWER"));

        assertThat(run(0).action().type()).isEqualTo("ANSWER");
    }

    @Test
    void zeroBudget_stillRetriesARejectedAction() {
        engine.rejectWait = true;
        engine.replies.add(action("WAIT"));
        engine.replies.add(action("ANSWER"));

        assertThat(run(0).action().type()).isEqualTo("ANSWER");
    }

    @Test
    void positiveBudget_asksForTheActionAfterProse() {
        engine.replies.add(AiMessage.from("The board has three cards."));
        engine.replies.add(action("ANSWER"));

        assertThat(run(2).action().reason()).isEqualTo("r");
    }

    @Test
    void aModelThatNeedsIt_isMadeToCallATool_everyoneElseKeepsTheProviderDefault() {
        engine.replies.add(action("ANSWER"));
        AiChat demanding = mock(AiChat.class);
        org.mockito.Mockito.when(demanding.toolChoicePolicy())
                .thenReturn(de.mhus.vance.brain.ai.ToolChoicePolicy.REQUIRED);
        run(demanding, 0);

        engine.replies.add(action("ANSWER"));
        run(mock(AiChat.class), 0);

        assertThat(engine.requests).hasSize(2);
        assertThat(engine.requests.get(0).toolChoice())
                .isEqualTo(dev.langchain4j.model.chat.request.ToolChoice.REQUIRED);
        assertThat(engine.requests.get(1).toolChoice()).isNull();
    }

    @Test
    void aModelThatDemandsOnlyOnCorrection_isLeftFree_thenOfferedTheActionToolAlone() {
        engine.replies.add(AiMessage.from("The board has three cards."));
        engine.replies.add(action("ANSWER"));
        AiChat correcting = mock(AiChat.class);
        org.mockito.Mockito.when(correcting.toolChoicePolicy())
                .thenReturn(de.mhus.vance.brain.ai.ToolChoicePolicy.CORRECTION);
        run(correcting, 2);

        assertThat(engine.requests).hasSize(2);
        assertThat(engine.requests.get(0).toolChoice()).isNull();
        assertThat(engine.requests.get(1).toolChoice())
                .isEqualTo(dev.langchain4j.model.chat.request.ToolChoice.REQUIRED);
        assertThat(engine.requests.get(1).toolSpecifications())
                .extracting(dev.langchain4j.agent.tool.ToolSpecification::name)
                .containsExactly("test_action");
    }

    @Test
    void aMissingField_isAskedFor_andTheHandlerStillGetsTheActionWhenItStaysMissing() {
        engine.required = Map.of("ANSWER", List.of("content"));
        engine.replies.add(action("ANSWER"));
        engine.replies.add(action("ANSWER"));

        StructuredActionEngine.ActionLoopResult result = run(1);

        assertThat(engine.requests).hasSize(2);
        assertThat(result.action().type()).isEqualTo("ANSWER");
        assertThat(result.action().params().get("message")).isEqualTo("ok");
    }

    private static AiMessage action(String type) {
        return AiMessage.from(ToolExecutionRequest.builder()
                .id("call-1")
                .name("test_action")
                .arguments("{\"type\": \"" + type + "\", \"reason\": \"r\", \"message\": \"ok\"}")
                .build());
    }

    private StructuredActionEngine.ActionLoopResult run(int maxCorrections) {
        return run(mock(AiChat.class), maxCorrections);
    }

    private StructuredActionEngine.ActionLoopResult run(AiChat chat, int maxCorrections) {
        return engine.runStructuredActionLoop(
                chat,
                tools -> List.of(),
                new ArrayList<>(List.of(dev.langchain4j.data.message.UserMessage.from("hello"))),
                ctx,
                process,
                5,
                "default:fast",
                maxCorrections,
                System.currentTimeMillis() + 60_000L);
    }

    /** Engine whose LLM rounds are the queued replies, in order. */
    private static final class ScriptedEngine extends StructuredActionEngine {

        private final Deque<AiMessage> replies = new ArrayDeque<>();
        private final List<dev.langchain4j.model.chat.request.ChatRequest> requests = new ArrayList<>();
        private boolean rejectWait;
        private Map<String, List<String>> required = Map.of();

        @Override
        protected Map<String, List<String>> requiredActionFields() {
            return required;
        }

        @Override
        protected EngineAction answerActionFromText(String text) {
            return new EngineAction("ANSWER", "wrapped", Map.of("message", text));
        }

        @Override
        protected String validateActionSemantics(
                EngineAction action, ThinkProcessDocument process, ThinkEngineContext ctx) {
            return rejectWait && "WAIT".equals(action.type()) ? "WAIT is not allowed here" : null;
        }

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
            requests.add(request);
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
