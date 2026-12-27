package de.mhus.vance.brain.ai;

import de.mhus.vance.brain.ai.power.LlmPowerOffException;
import dev.langchain4j.model.chat.ChatModel;
import dev.langchain4j.model.chat.request.ChatRequest;
import dev.langchain4j.model.chat.response.ChatResponse;
import java.util.OptionalInt;
import java.util.function.IntFunction;
import lombok.extern.slf4j.Slf4j;
import org.jspecify.annotations.Nullable;

/**
 * Asks once more with a larger output cap when a reply stops at the limit; see {@link OutputCap}.
 * Sits outside accounting and the budget gate, so both attempts are booked and gated.
 */
@Slf4j
public class OutputCapChatModel implements ChatModel {

    private final ChatModel delegate;
    private final ModelInfo modelInfo;
    private final int cap;
    private final @Nullable IntFunction<ChatModel> withCap;

    /**
     * @param cap     output cap {@code delegate} was built with
     * @param withCap builds the same model with another cap; {@code null} when the caller chose the
     *                cap, which is then not raised
     */
    public OutputCapChatModel(
            ChatModel delegate, ModelInfo modelInfo, int cap, @Nullable IntFunction<ChatModel> withCap) {
        this.delegate = delegate;
        this.modelInfo = modelInfo;
        this.cap = cap;
        this.withCap = withCap;
    }

    @Override
    public ChatResponse chat(ChatRequest request) {
        ChatResponse response = delegate.chat(request);
        if (!OutputCap.isCutOff(response)) {
            return response;
        }
        OptionalInt larger = withCap == null ? OptionalInt.empty() : OutputCap.largerCap(modelInfo, cap, response);
        if (larger.isPresent()) {
            log.info(
                    "Model '{}/{}': reply cut off at {} output tokens, asking again with {}",
                    modelInfo.provider(),
                    modelInfo.modelName(),
                    cap,
                    larger.getAsInt());
            try {
                response = withCap.apply(larger.getAsInt()).chat(request);
            } catch (LlmPowerOffException e) {
                throw e;
            } catch (RuntimeException e) {
                log.warn(
                        "Model '{}/{}': the attempt with a larger cap failed, keeping the cut-off reply: {}",
                        modelInfo.provider(),
                        modelInfo.modelName(),
                        e.toString());
            }
        }
        if (!OutputCap.isCutOff(response)) {
            return response;
        }
        log.warn(
                "Model '{}/{}': reply stays cut off at the output-token limit",
                modelInfo.provider(),
                modelInfo.modelName());
        return OutputCap.markCutOffToolCalls(response);
    }
}
