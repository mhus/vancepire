package de.mhus.vance.aitest;

import de.mhus.vance.brain.ai.AiChat;
import de.mhus.vance.brain.ai.AiChatConfig;
import de.mhus.vance.brain.ai.AiChatOptions;
import de.mhus.vance.brain.ai.AiModelProvider;
import de.mhus.vance.brain.ai.StandardAiChat;
import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.data.message.ChatMessage;
import dev.langchain4j.data.message.SystemMessage;
import dev.langchain4j.model.chat.ChatModel;
import dev.langchain4j.model.chat.StreamingChatModel;
import dev.langchain4j.model.chat.request.ChatRequest;
import dev.langchain4j.model.chat.response.ChatResponse;
import dev.langchain4j.model.chat.response.StreamingChatResponseHandler;
import dev.langchain4j.model.output.FinishReason;
import java.time.Duration;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.HashMap;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import org.springframework.stereotype.Component;

/**
 * Test-only {@link AiModelProvider} that returns pre-canned assistant
 * replies from a per-{@code modelName} FIFO queue. Used by the Vogon
 * loop / scorer / decider end-to-end tests so the LLM behaviour is
 * deterministic and free.
 *
 * <p>Provider name: {@code scripted}. The {@code modelName} on the
 * {@link AiChatConfig} is the queue key — separate queues for
 * {@code scripted:writer} and {@code scripted:lector} let the test
 * tell each role apart.
 *
 * <p>Replies are consumed in order; if the queue is empty when a call
 * arrives, the test fails fast with a {@link IllegalStateException}
 * naming the model — reaching that point usually means the engine
 * spawned more workers than the test expected.
 *
 * <p>Two reply shapes: {@link #enqueueReply} queues plain text; {@link #enqueueAction}
 * queues a tool call (name + raw JSON arguments) so a structured-action
 * engine (Arthur's {@code arthur_action}) receives a real action — the
 * only way to drive a specific action path (e.g. WAIT, the non-awaiting
 * yield) deterministically.
 */
@Component
public class ScriptedAiProvider implements AiModelProvider {

    public static final String PROVIDER_NAME = "scripted";

    private static final Map<String, Deque<ScriptedReply>> REPLIES = new HashMap<>();
    private static final Map<String, ScriptedReply> DEFAULT_REPLY = new HashMap<>();
    /** Joined system-message texts of the most recent request per model. */
    private static final Map<String, String> LAST_SYSTEM = new HashMap<>();

    /**
     * One scripted model output: either plain text (a chat reply) or an
     * action tool call (name + raw JSON arguments) — the two shapes a
     * scripted engine turn must be able to hand the model-under-test's
     * contract back to it.
     */
    private record ScriptedReply(String text, String actionTool, String actionArgs) {

        static ScriptedReply text(String t) {
            return new ScriptedReply(t, null, null);
        }

        boolean isAction() {
            return actionTool != null;
        }
    }

    /** Reset every queue, every default and every capture. Call from {@code @BeforeEach}. */
    public static synchronized void resetReplies() {
        REPLIES.clear();
        DEFAULT_REPLY.clear();
        LAST_SYSTEM.clear();
        releaseCall();
    }

    /** Push a plain-text reply onto the back of the queue for {@code modelName}. */
    public static synchronized void enqueueReply(String modelName, String reply) {
        REPLIES.computeIfAbsent(modelName.toLowerCase(Locale.ROOT), k -> new ArrayDeque<>())
                .addLast(ScriptedReply.text(reply));
    }

    /**
     * Push an action tool call onto the back of the queue for
     * {@code modelName}: the next request for that model receives an
     * {@link AiMessage} carrying one {@link ToolExecutionRequest} with
     * {@code toolName}/{@code argumentsJson} instead of plain text — how a
     * structured-action engine (Arthur's {@code arthur_action}) receives a
     * real action, so a test can drive a specific action path (e.g. WAIT,
     * the non-awaiting yield where the completion guard fires).
     */
    public static synchronized void enqueueAction(String modelName, String toolName, String argumentsJson) {
        REPLIES.computeIfAbsent(modelName.toLowerCase(Locale.ROOT), k -> new ArrayDeque<>())
                .addLast(new ScriptedReply(null, toolName, argumentsJson));
    }

    /**
     * Set an evergreen fallback reply for {@code modelName}. When the
     * queue is empty the default is returned without being consumed
     * — useful for engines like Ford that issue extra "format-correction"
     * round-trips on top of the main turn.
     */
    public static synchronized void setDefaultReply(String modelName, String reply) {
        DEFAULT_REPLY.put(modelName.toLowerCase(Locale.ROOT), ScriptedReply.text(reply));
    }

    /** Number of replies still waiting in the queue (test diagnostics). */
    public static synchronized int remaining(String modelName) {
        Deque<ScriptedReply> q = REPLIES.get(modelName.toLowerCase(Locale.ROOT));
        return q == null ? 0 : q.size();
    }

    /**
     * The joined system-message texts of the most recent request for
     * {@code modelName}, or {@code null} when it has seen no request yet.
     * Lets a test assert what actually reached the model — e.g. that a
     * Shooty START guard's {@code setTurnPrompt} replaced the recipe prompt
     * in the real request (prompt-composition assertions without a real
     * LLM).
     */
    public static synchronized String lastSystemMessage(String modelName) {
        return LAST_SYSTEM.get(modelName.toLowerCase(Locale.ROOT));
    }

    /** Records this request's system messages for {@link #lastSystemMessage}. */
    private static void captureSystem(String modelName, ChatRequest request) {
        StringBuilder sb = new StringBuilder();
        for (ChatMessage m : request.messages()) {
            if (m instanceof SystemMessage s) {
                if (sb.length() > 0) {
                    sb.append('\n');
                }
                sb.append(s.text());
            }
        }
        synchronized (ScriptedAiProvider.class) {
            LAST_SYSTEM.put(modelName.toLowerCase(Locale.ROOT), sb.toString());
        }
    }

    /**
     * Latch that holds the <em>next</em> model call inside {@link #popReply}
     * until {@link #releaseCall()} — lets a test keep an engine turn in
     * flight deterministically and assert queue behaviour while the model
     * is "thinking". Paired with {@link #awaitCallStarted(Duration)} which
     * reports the moment the gated call actually arrived.
     */
    private static final AtomicReference<CountDownLatch> CALL_GATE = new AtomicReference<>();

    /** Counted down the moment the gated call enters {@link #popReply}. */
    private static final AtomicReference<CountDownLatch> CALL_STARTED = new AtomicReference<>();

    /** Arm the gate: the next model call blocks until {@link #releaseCall()}. */
    public static void blockNextCall() {
        CALL_STARTED.set(new CountDownLatch(1));
        CALL_GATE.set(new CountDownLatch(1));
    }

    /**
     * Blocks until the gated model call arrived (or the timeout hits).
     * Returns {@code false} when no gate was armed or the call never came.
     */
    public static boolean awaitCallStarted(Duration timeout) throws InterruptedException {
        CountDownLatch started = CALL_STARTED.get();
        return started != null && started.await(timeout.toMillis(), TimeUnit.MILLISECONDS);
    }

    /** Release the gated call (no-op when no gate is armed). */
    public static void releaseCall() {
        CountDownLatch gate = CALL_GATE.getAndSet(null);
        if (gate != null) {
            gate.countDown();
        }
        CountDownLatch started = CALL_STARTED.getAndSet(null);
        if (started != null) {
            // A call that never came must not leave awaitCallStarted hanging.
            started.countDown();
        }
    }

    /**
     * Wait for the call gate <em>outside</em> the class lock — the test
     * thread keeps enqueueing replies while the gated call is parked.
     */
    private static void awaitCallGate() {
        CountDownLatch gate = CALL_GATE.get();
        if (gate == null) {
            return;
        }
        CountDownLatch started = CALL_STARTED.get();
        if (started != null) {
            started.countDown();
        }
        try {
            if (!gate.await(60, TimeUnit.SECONDS)) {
                throw new IllegalStateException("ScriptedAiProvider: call gate not released within 60s");
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("interrupted waiting for the scripted call gate", e);
        }
    }

    private static ScriptedReply popReply(String modelName) {
        awaitCallGate();
        synchronized (ScriptedAiProvider.class) {
            String key = modelName.toLowerCase(Locale.ROOT);
            Deque<ScriptedReply> q = REPLIES.get(key);
            if (q != null && !q.isEmpty()) {
                return q.pollFirst();
            }
            ScriptedReply def = DEFAULT_REPLY.get(key);
            if (def != null) return def;
            throw new IllegalStateException("ScriptedAiProvider: queue for model '" + modelName
                    + "' is empty (no default set) — engine asked "
                    + "for more replies than the test enqueued");
        }
    }

    /** The scripted output as one complete {@link AiMessage} — plain
     *  text, or a single action tool call for action replies. */
    private static AiMessage toMessage(String modelName, ScriptedReply reply) {
        if (reply.isAction()) {
            org.slf4j.LoggerFactory.getLogger(ScriptedAiProvider.class)
                    .debug(
                            "ScriptedAiProvider model='{}' delivering action tool='{}' args={}",
                            modelName,
                            reply.actionTool(),
                            reply.actionArgs());
            return AiMessage.builder()
                    .toolExecutionRequests(java.util.List.of(dev.langchain4j.agent.tool.ToolExecutionRequest.builder()
                            .id("call-" + java.util.UUID.randomUUID())
                            .name(reply.actionTool())
                            .arguments(reply.actionArgs())
                            .build()))
                    .build();
        }
        org.slf4j.LoggerFactory.getLogger(ScriptedAiProvider.class)
                .debug(
                        "ScriptedAiProvider model='{}' delivering text ({} chars)",
                        modelName,
                        reply.text() == null ? 0 : reply.text().length());
        return AiMessage.from(reply.text());
    }

    @Override
    public String getName() {
        return PROVIDER_NAME;
    }

    @Override
    public de.mhus.vance.brain.ai.ProviderType getType() {
        return de.mhus.vance.brain.ai.ProviderType.SCRIPTED;
    }

    @Override
    public AiChat createChat(
            AiChatConfig config, AiChatOptions options, de.mhus.vance.shared.llmusage.CallAttribution attribution) {
        StreamingChatModel streaming = new ScriptedStreamingModel(config.modelName());
        // Sync model too — single-shot consumers (LightLlmService: Fook,
        // Discovery, …) call chatModel().chat(...) rather than the
        // streaming path. Only the path actually used pops a reply, so a
        // given call consumes exactly one queued reply regardless of mode.
        ChatModel sync = new ScriptedChatModel(config.modelName());
        String label = PROVIDER_NAME + ":" + config.modelName();
        return new StandardAiChat(label, getType(), sync, streaming, options);
    }

    /** Sync counterpart of {@link ScriptedStreamingModel}: pops one reply
     *  per request and returns it as a complete response. */
    private record ScriptedChatModel(String modelName) implements ChatModel {
        @Override
        public ChatResponse chat(ChatRequest request) {
            captureSystem(modelName, request);
            AiMessage reply = toMessage(modelName, popReply(modelName));
            return ChatResponse.builder()
                    .aiMessage(reply)
                    .finishReason(FinishReason.STOP)
                    .build();
        }
    }

    /** Streaming model that pops one reply per request and emits it as a
     *  single complete response. */
    private record ScriptedStreamingModel(String modelName) implements StreamingChatModel {
        @Override
        public void chat(ChatRequest request, StreamingChatResponseHandler handler) {
            try {
                captureSystem(modelName, request);
                AiMessage reply = toMessage(modelName, popReply(modelName));
                ChatResponse response = ChatResponse.builder()
                        .aiMessage(reply)
                        .finishReason(FinishReason.STOP)
                        .build();
                handler.onCompleteResponse(response);
            } catch (RuntimeException e) {
                handler.onError(e);
            }
        }
    }
}
