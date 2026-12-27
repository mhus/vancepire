package de.mhus.vance.brain.slartibartfast;

import dev.langchain4j.model.chat.response.ChatResponse;
import dev.langchain4j.model.output.FinishReason;

/**
 * A phase got an unusable reply because the model hit its output-token limit.
 * Asking again with the same limit ends the same way, so the run fails at once
 * instead of spending the correction rounds.
 */
public class ReplyTruncatedException extends RuntimeException {

    private ReplyTruncatedException(String message) {
        super(message);
    }

    /** Throws if {@code response} stopped at the output-token limit. Call once parsing has failed. */
    public static void throwIfTruncated(ChatResponse response, String phase, String modelAlias) {
        if (response.finishReason() != FinishReason.LENGTH) {
            return;
        }
        Integer out =
                response.tokenUsage() == null ? null : response.tokenUsage().outputTokenCount();
        throw new ReplyTruncatedException(phase + " failed: the reply of " + modelAlias
                + " was cut off at the output-token limit"
                + (out == null ? "" : " (" + out + " tokens)")
                + ". Raise 'defaultMaxOutputTokens' for this model or choose another model.");
    }
}
