package de.mhus.vance.brain.ai;

import dev.langchain4j.agent.tool.ToolExecutionRequest;
import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.model.chat.response.ChatResponse;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Stops a model that gets stuck <em>inside one reply</em>: it emits the same tool call over and over until the
 * output-token cap ends it, and every copy would run (observed 2026-11-28: about 180 calendar queries, four
 * variants taking turns). Of each distinct call — same tool, same arguments — the first
 * {@link #MAX_IDENTICAL} stay in the reply, further copies are removed before any engine sees them.
 *
 * <p>This is no limit on how many tools a reply or a turn may use; only exact repeats are cut. Repeats across
 * replies are the idle-stuck net of the tool loops
 * ({@link de.mhus.vance.brain.thinkengine.loop.ToolLoopSafetyNet}).
 */
public final class RepeatedToolCalls {

    /** How often one identical call may appear in a single reply. */
    static final int MAX_IDENTICAL = 5;

    private static final Logger log = LoggerFactory.getLogger(RepeatedToolCalls.class);

    private RepeatedToolCalls() {}

    /** {@code response} itself when nothing repeats, otherwise a copy without the surplus calls. */
    static ChatResponse trim(String modelLabel, ChatResponse response) {
        AiMessage message = response == null ? null : response.aiMessage();
        if (message == null || !message.hasToolExecutionRequests()) {
            return response;
        }
        List<ToolExecutionRequest> calls = message.toolExecutionRequests();
        Map<String, Integer> seen = new HashMap<>();
        List<ToolExecutionRequest> kept = new ArrayList<>(calls.size());
        for (ToolExecutionRequest call : calls) {
            String key = call.name() + '\u0000' + call.arguments();
            if (seen.merge(key, 1, Integer::sum) <= MAX_IDENTICAL) {
                kept.add(call);
            }
        }
        if (kept.size() == calls.size()) {
            return response;
        }
        log.warn(
                "'{}': reply repeated identical tool calls — dropped {} of {}",
                modelLabel,
                calls.size() - kept.size(),
                calls.size());
        // Said in the reply itself, so the model reads it in the next round: dropping calls silently would leave
        // it believing that all of them ran.
        String note = "[system note: " + (calls.size() - kept.size()) + " further copies of identical tool calls"
                + " were not executed — an identical call runs at most " + MAX_IDENTICAL + " times per reply]";
        String text = message.text() == null || message.text().isBlank() ? note : message.text() + "\n\n" + note;
        return response.toBuilder()
                .aiMessage(message.toBuilder()
                        .text(text)
                        .toolExecutionRequests(kept)
                        .build())
                .build();
    }
}
