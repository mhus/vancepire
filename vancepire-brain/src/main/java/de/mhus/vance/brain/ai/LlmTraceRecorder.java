package de.mhus.vance.brain.ai;

import de.mhus.vance.shared.llmtrace.LlmTraceDirection;
import de.mhus.vance.shared.llmtrace.LlmTraceDocument;
import de.mhus.vance.shared.llmtrace.LlmTraceService;
import de.mhus.vance.shared.thinkprocess.ThinkProcessDocument;
import dev.langchain4j.agent.tool.ToolExecutionRequest;
import dev.langchain4j.agent.tool.ToolSpecification;
import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.data.message.ChatMessage;
import dev.langchain4j.data.message.SystemMessage;
import dev.langchain4j.data.message.ToolExecutionResultMessage;
import dev.langchain4j.data.message.UserMessage;
import dev.langchain4j.model.chat.request.ChatRequest;
import dev.langchain4j.model.chat.response.ChatResponse;
import dev.langchain4j.model.output.TokenUsage;
import java.util.List;
import java.util.UUID;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Splits a langchain4j {@link ChatRequest}/{@link ChatResponse} pair
 * into per-leg {@link LlmTraceDocument} rows and writes them via
 * {@link LlmTraceService}. Engines build a {@link LlmTraceWriter}
 * Lambda that calls into here, closing over their {@code process},
 * {@code engineName} and a fresh {@code turnId}.
 *
 * <p>Layout per round-trip:
 * <ul>
 *   <li>One {@link LlmTraceDirection#INPUT} row per system / user
 *       message in the request.</li>
 *   <li>One {@link LlmTraceDirection#TOOL_RESULT} row per tool-result
 *       message in the request (i.e. results that fed back into this
 *       call).</li>
 *   <li>One {@link LlmTraceDirection#OUTPUT} row for the assistant's
 *       reply text — also carries token-usage and elapsed-ms.</li>
 *   <li>One {@link LlmTraceDirection#TOOL_CALL} row per tool-execution
 *       request the assistant emitted.</li>
 * </ul>
 *
 * <p>All rows of one round-trip share the same {@code turnId} and are
 * sequenced by {@code sequence} so the UI can render them in order.
 * Failures from {@link LlmTraceService#record} are swallowed inside
 * the service — callers don't need to wrap.
 */
public final class LlmTraceRecorder {

    private static final Logger LOG = LoggerFactory.getLogger(LlmTraceRecorder.class);

    private LlmTraceRecorder() {}

    /**
     * Persist one full round-trip. Safe to call with {@code response ==
     * null} (e.g. on streaming error) — only the input messages are
     * recorded in that case.
     *
     * <p>A fresh {@code turnId} is minted per call, so the same engine
     * Lambda can be reused for every round-trip in a tool-loop without
     * accidentally collapsing them into one row group.
     */
    public static void record(
            LlmTraceService service,
            ThinkProcessDocument process,
            String engineName,
            String chatName,
            ChatRequest request,
            @Nullable ChatResponse response,
            long elapsedMs) {
        if (service == null || process == null || request == null) {
            return;
        }
        String turnId = UUID.randomUUID().toString();
        // The provider serializes the tools array ahead of every message, so
        // surface drift between turns of one process is the prompt-cache
        // killer (see planning/archive/tool-surface-stability.md). Count and size
        // travel on the first row of the turn — one query per process shows
        // whether the surface moved.
        Integer toolsCount = null;
        Integer toolsBytes = null;
        List<ToolSpecification> specs = request.toolSpecifications();
        if (specs != null && !specs.isEmpty()) {
            toolsCount = specs.size();
            toolsBytes = estimateToolsBytes(specs);
        }
        String modelAlias =
                request.parameters() == null ? null : request.parameters().modelName();
        // The estimate is computed once per attempt, in the cache-aware
        // normalization layer, and travels on the usage — this reads it off
        // (and falls back to the estimator for wires without that layer).
        Integer implicitCache = response == null
                ? null
                : (int) ImplicitCacheEstimator.implicitCacheReads(request, response.tokenUsage());
        try {
            int seq = 0;
            for (ChatMessage msg : safeMessages(request)) {
                seq = recordRequestMessage(
                        service, process, engineName, chatName, modelAlias, turnId, seq, msg, toolsCount, toolsBytes);
            }
            if (response != null) {
                recordResponse(
                        service,
                        process,
                        engineName,
                        chatName,
                        modelAlias,
                        turnId,
                        seq,
                        response,
                        implicitCache,
                        elapsedMs,
                        toolsCount,
                        toolsBytes);
            }
        } catch (RuntimeException e) {
            LOG.warn(
                    "LlmTraceRecorder.record failed for process='{}' turn='{}': {}",
                    process.getId(),
                    turnId,
                    e.toString());
        }
    }

    private static List<ChatMessage> safeMessages(ChatRequest request) {
        List<ChatMessage> messages = request.messages();
        return messages == null ? List.of() : messages;
    }

    private static int recordRequestMessage(
            LlmTraceService service,
            ThinkProcessDocument process,
            String engineName,
            String chatName,
            @Nullable String modelAlias,
            String turnId,
            int seq,
            ChatMessage msg,
            @Nullable Integer toolsCount,
            @Nullable Integer toolsBytes) {
        boolean firstRow = seq == 0;
        if (msg instanceof ToolExecutionResultMessage trm) {
            service.record(baseEntry(process, engineName, chatName, modelAlias, turnId, seq)
                    .direction(LlmTraceDirection.TOOL_RESULT)
                    .role("tool")
                    .toolName(trm.toolName())
                    .toolCallId(trm.id())
                    .content(trm.text())
                    .toolsCount(firstRow ? toolsCount : null)
                    .toolsBytes(firstRow ? toolsBytes : null)
                    .build());
            return seq + 1;
        }
        // Treat AiMessage in the request (e.g. replayed history) as an
        // INPUT — it's part of what the model sees, not a fresh OUTPUT.
        service.record(baseEntry(process, engineName, chatName, modelAlias, turnId, seq)
                .direction(LlmTraceDirection.INPUT)
                .role(roleOf(msg))
                .content(textOf(msg))
                .toolsCount(firstRow ? toolsCount : null)
                .toolsBytes(firstRow ? toolsBytes : null)
                .build());
        return seq + 1;
    }

    private static int recordResponse(
            LlmTraceService service,
            ThinkProcessDocument process,
            String engineName,
            String chatName,
            @Nullable String modelAlias,
            String turnId,
            int seq,
            ChatResponse response,
            @Nullable Integer implicitCache,
            long elapsedMs,
            @Nullable Integer toolsCount,
            @Nullable Integer toolsBytes) {
        AiMessage ai = response.aiMessage();
        TokenUsage usage = response.tokenUsage();
        Integer tokensIn = usage == null ? null : usage.inputTokenCount();
        Integer tokensOut = usage == null ? null : usage.outputTokenCount();
        Integer cacheCreate = null;
        Integer cacheRead = null;
        if (usage instanceof CacheAwareTokenUsage cau) {
            cacheCreate = (int) cau.cacheCreationInputTokens();
            cacheRead = (int) cau.cacheReadInputTokens();
        }

        // OUTPUT row — assistant reply text. Always written even for
        // empty replies so the operator can tell "model said nothing"
        // from "model wasn't called".
        service.record(baseEntry(process, engineName, chatName, modelAlias, turnId, seq)
                .direction(LlmTraceDirection.OUTPUT)
                .role("assistant")
                .content(ai == null ? null : safeText(ai))
                .tokensIn(tokensIn)
                .tokensOut(tokensOut)
                .cacheCreationInputTokens(cacheCreate)
                .cacheReadInputTokens(cacheRead)
                .implicitCacheReadTokens(implicitCache)
                .toolsCount(seq == 0 ? toolsCount : null)
                .toolsBytes(seq == 0 ? toolsBytes : null)
                .elapsedMs(elapsedMs)
                .build());
        seq++;

        // One TOOL_CALL row per request the assistant emitted.
        if (ai != null && ai.hasToolExecutionRequests()) {
            for (ToolExecutionRequest req : ai.toolExecutionRequests()) {
                service.record(baseEntry(process, engineName, chatName, modelAlias, turnId, seq)
                        .direction(LlmTraceDirection.TOOL_CALL)
                        .role("assistant")
                        .toolName(req.name())
                        .toolCallId(req.id())
                        .content(req.arguments())
                        .build());
                seq++;
            }
        }
        return seq;
    }

    private static LlmTraceDocument.LlmTraceDocumentBuilder baseEntry(
            ThinkProcessDocument process,
            String engineName,
            String chatName,
            @Nullable String modelAlias,
            String turnId,
            int seq) {
        return LlmTraceDocument.builder()
                .tenantId(process.getTenantId() == null ? "" : process.getTenantId())
                .sessionId(process.getSessionId())
                .processId(process.getId() == null ? "" : process.getId())
                .engine(engineName)
                .providerModel(chatName)
                .modelAlias(modelAlias)
                .turnId(turnId)
                .sequence(seq);
    }

    private static String roleOf(ChatMessage m) {
        if (m instanceof SystemMessage) return "system";
        if (m instanceof UserMessage) return "user";
        if (m instanceof AiMessage) return "assistant";
        if (m instanceof ToolExecutionResultMessage) return "tool";
        return m.getClass().getSimpleName();
    }

    /** Text of a request message for volume purposes — shared with {@link ImplicitCacheEstimator}. */
    static String textOf(ChatMessage m) {
        if (m instanceof SystemMessage s) return safeOrEmpty(s.text());
        if (m instanceof UserMessage u) {
            try {
                return safeOrEmpty(u.singleText());
            } catch (RuntimeException e) {
                return "(multimodal user message)";
            }
        }
        if (m instanceof AiMessage a) return safeText(a);
        if (m instanceof ToolExecutionResultMessage t) return safeOrEmpty(t.text());
        return m.toString();
    }

    private static String safeText(AiMessage a) {
        StringBuilder sb = new StringBuilder();
        if (a.text() != null && !a.text().isEmpty()) sb.append(a.text());
        if (a.hasToolExecutionRequests()) {
            for (ToolExecutionRequest req : a.toolExecutionRequests()) {
                if (sb.length() > 0) sb.append('\n');
                sb.append("[tool-call ").append(req.name()).append("] ").append(req.arguments());
            }
        }
        return sb.toString();
    }

    private static String safeOrEmpty(@Nullable String s) {
        return s == null ? "" : s;
    }

    /**
     * Estimated UTF-8 size of the {@code tools} array: name + description +
     * parameters {@code toString} per spec, plus small per-field separators.
     * Not the exact wire encoding — but equal surfaces produce equal
     * numbers, and it is drift, not absolute size, that busts the prefix
     * cache.
     */
    static int estimateToolsBytes(List<ToolSpecification> specs) {
        int bytes = 0;
        for (ToolSpecification spec : specs) {
            bytes += utf8Length(spec.name()) + 2;
            bytes += utf8Length(spec.description()) + 2;
            if (spec.parameters() != null) {
                bytes += utf8Length(String.valueOf(spec.parameters())) + 2;
            }
        }
        return bytes;
    }

    private static int utf8Length(@Nullable String s) {
        return s == null ? 0 : s.getBytes(java.nio.charset.StandardCharsets.UTF_8).length;
    }
}
