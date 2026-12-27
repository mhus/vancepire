package de.mhus.vance.brain.ai;

import dev.langchain4j.agent.tool.ToolExecutionRequest;
import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.model.chat.response.ChatResponse;
import dev.langchain4j.model.output.FinishReason;
import dev.langchain4j.model.output.TokenUsage;
import java.util.ArrayList;
import java.util.List;
import java.util.OptionalInt;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.json.JsonMapper;

/**
 * What happens when a reply stops at the output-token limit: how much room a second attempt may
 * get, and how a reply that stays cut off is marked so nobody takes it for a finished one.
 */
public final class OutputCap {

    /**
     * Argument that replaces the unparseable arguments of a cut-off tool call. Without it
     * {@link ToolArgumentNormalizer} turns them into {@code {}} and the model only learns that a
     * parameter is missing.
     */
    public static final String CUT_OFF_ARGUMENT = "_cutOffAtOutputLimit";

    /** Tool error the model reads for such a call. */
    public static final String CUT_OFF_TOOL_MESSAGE =
            "Your tool call was cut off at the output-token limit, so its arguments are incomplete and "
                    + "nothing was executed. Send less per call, e.g. write a long document in several parts.";

    /** Appended to a streamed text reply that stays cut off. */
    public static final String CUT_OFF_NOTICE = "\n\n[Reply cut off at the model's output-token limit]";

    /** Upper bound of a second attempt; reported model maxima reach the whole context window. */
    static final int ESCALATION_CEILING = 131_072;

    /** Head-room left in the context window for the difference between counted and real input. */
    private static final int CONTEXT_MARGIN = 1_024;

    private static final JsonMapper MAPPER = JsonMapper.builder()
            .disable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
            .build();

    private OutputCap() {}

    static boolean isCutOff(ChatResponse response) {
        return response.finishReason() == FinishReason.LENGTH;
    }

    /**
     * The output cap for a second attempt, empty when there is no more room to give: the model's
     * maximum is unknown, already used, or the context window is full.
     */
    static OptionalInt largerCap(ModelInfo model, int usedCap, ChatResponse cutOff) {
        if (model.maxOutputTokens() <= 0) {
            return OptionalInt.empty();
        }
        int cap = Math.min(model.maxOutputTokens(), ESCALATION_CEILING);
        TokenUsage usage = cutOff.tokenUsage();
        if (usage != null && usage.inputTokenCount() != null) {
            cap = Math.min(cap, model.contextWindowTokens() - usage.inputTokenCount() - CONTEXT_MARGIN);
        }
        return cap > usedCap ? OptionalInt.of(cap) : OptionalInt.empty();
    }

    /** Replaces the arguments of tool calls that the limit left unparseable. */
    static ChatResponse markCutOffToolCalls(ChatResponse response) {
        AiMessage message = response.aiMessage();
        if (message == null || !message.hasToolExecutionRequests()) {
            return response;
        }
        List<ToolExecutionRequest> requests = new ArrayList<>();
        for (ToolExecutionRequest request : message.toolExecutionRequests()) {
            requests.add(
                    isJsonObject(request.arguments())
                            ? request
                            : ToolExecutionRequest.builder()
                                    .id(request.id())
                                    .name(request.name())
                                    .arguments("{\"" + CUT_OFF_ARGUMENT + "\":true}")
                                    .build());
        }
        return withMessage(
                response, message.toBuilder().toolExecutionRequests(requests).build());
    }

    static ChatResponse withMessage(ChatResponse response, AiMessage message) {
        return ChatResponse.builder()
                .aiMessage(message)
                .metadata(response.metadata())
                .build();
    }

    private static boolean isJsonObject(String arguments) {
        if (arguments == null) {
            return false;
        }
        try {
            return MAPPER.readTree(arguments).isObject();
        } catch (RuntimeException e) {
            return false;
        }
    }
}
