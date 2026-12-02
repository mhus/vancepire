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

/** The idle-stuck net of the action loop: the same read batch over and over ends the turn. */
class StructuredActionEngineIdleNetTest {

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
    void theSameReadAgainAndAgain_endsTheTurn() {
        for (int i = 0; i < 5; i++) engine.replies.add(AiMessage.from(read("doc_read")));

        StructuredActionEngine.ActionLoopResult result = run(20);

        assertThat(result.fallbackReason()).isEqualTo("idle-stuck");
    }

    @Test
    void aFifthReadThatComesWithAnAction_keepsTheAction() {
        for (int i = 0; i < 4; i++) engine.replies.add(AiMessage.from(read("doc_read")));
        engine.replies.add(AiMessage.from(java.util.List.of(
                read("doc_read"),
                action("ANSWER", "done").toolExecutionRequests().get(0))));
        // A failed read would ask for the action once more.
        engine.replies.add(action("ANSWER", "done"));

        StructuredActionEngine.ActionLoopResult result = run(20);

        assertThat(result.action()).isNotNull();
    }

    @Test
    void pollingAStatus_isNotStuck() {
        for (int i = 0; i < 8; i++) engine.replies.add(AiMessage.from(read("process_status")));
        engine.replies.add(action("ANSWER", "done"));

        assertThat(run(20).action()).isNotNull();
    }

    private static ToolExecutionRequest read(String tool) {
        return ToolExecutionRequest.builder()
                .id("read-1")
                .name(tool)
                .arguments("{}")
                .build();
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
