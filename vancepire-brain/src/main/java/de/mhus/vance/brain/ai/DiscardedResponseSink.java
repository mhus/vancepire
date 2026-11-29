package de.mhus.vance.brain.ai;

import dev.langchain4j.model.chat.request.ChatRequest;
import dev.langchain4j.model.chat.response.ChatResponse;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Told about a completed model response that the resilient retry layer throws
 * away: an empty reply it retries or hands to the next chain entry. The caller
 * only ever sees the reply that survives, but the discarded one cost tokens
 * too. The usage ledger books every attempt on its own
 * ({@link UsageAccountingChatModel}); this is for whoever shows a running total
 * to a person.
 *
 * <p>Fired exactly once per discarded response: the layer that replaces it
 * reports it, a layer that delivers it does not.
 */
@FunctionalInterface
public interface DiscardedResponseSink {

    /**
     * @param modelLabel label of the chain entry that produced the response
     * @param request    the request as issued
     * @param response   the discarded response, token usage included
     */
    void onDiscarded(String modelLabel, ChatRequest request, ChatResponse response);

    /** Invokes {@code sink} when present; a failing sink never disturbs the call. */
    static void fire(
            @Nullable DiscardedResponseSink sink, String modelLabel, ChatRequest request, ChatResponse response) {
        if (sink == null) return;
        try {
            sink.onDiscarded(modelLabel, request, response);
        } catch (RuntimeException e) {
            Logger log = LoggerFactory.getLogger(DiscardedResponseSink.class);
            log.warn("discarded-response sink threw for '{}': {}", modelLabel, e.toString());
        }
    }
}
