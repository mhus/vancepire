package de.mhus.vance.brain.thinkengine.action;

import de.mhus.vance.api.thinkprocess.ProcessMode;
import de.mhus.vance.brain.thinkengine.SteerMessage;
import de.mhus.vance.shared.thinkprocess.ThinkProcessDocument;
import dev.langchain4j.agent.tool.ToolExecutionRequest;
import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.data.message.ChatMessage;
import dev.langchain4j.data.message.TextContent;
import dev.langchain4j.data.message.ToolExecutionResultMessage;
import dev.langchain4j.data.message.UserMessage;
import java.util.ArrayList;
import java.util.List;
import java.util.stream.Collectors;
import org.jspecify.annotations.Nullable;

/**
 * Static helpers shared by every engine that wires
 * {@link ActionLoopJudgeService} into its action-loop fallback path.
 * Pulled out of {@code ArthurEngine} once a second consumer ({@code
 * EddieEngine}) needed the same logic; further engines should reuse
 * these rather than re-derive.
 */
public final class ActionLoopJudgeHelpers {

    /**
     * Iteration budget granted on each judge-approved extension. Kept a
     * fraction of the typical initial {@code maxIters} — roughly half — so
     * the judge re-evaluates the loop's health after a short round rather
     * than handing out a full fresh budget each time.
     *
     * <p>Raised 6 -> 10 on 2026-08-06 to hold that ratio. It was half of
     * the then-current Arthur budget of 12; once the budget moved to 20 the
     * unchanged 6 had quietly become under a third, which is a tighter
     * supervision cadence than anyone chose — and every extra round is an
     * extra judge LLM call on top of the turn.
     *
     * <p>There is deliberately <b>no</b> absolute extension ceiling: as
     * long as the judge keeps deciding {@code extend} (i.e. it still
     * judges the loop healthy / progressing) the engine keeps granting
     * these rounds without end. The bound on a genuinely stuck run is
     * the judge flipping to {@code synthesize}; the bounds on a runaway
     * are the user pressing ESC / {@code /pause} (honoured mid-loop by
     * {@link StructuredActionEngine#runStructuredActionLoop}) and the
     * per-turn wallclock safety net.
     *
     * <p>Shared by Arthur and Eddie; both sit at an initial budget of 20,
     * so the half-the-base ratio holds for either engine.
     */
    public static final int JUDGE_EXTENSION_ITERS = 10;

    private static final int JUDGE_EARLIER_ASKS = 3;
    private static final int JUDGE_BEFORE_MAX_CHARS = 8_000;
    private static final int JUDGE_NEW_MAX_CHARS = 16_000;
    private static final int JUDGE_USER_MAX_CHARS = 2_000;
    private static final int JUDGE_TEXT_MAX_CHARS = 1_000;
    private static final int JUDGE_ARGS_MAX_CHARS = 200;
    private static final int JUDGE_RESULT_MAX_CHARS = 600;

    private ActionLoopJudgeHelpers() {}

    /**
     * True when a max-iters fallback would be handled by an engine's
     * plan-mode-yield branch (multi-turn continuation) rather than by
     * the user-facing fallback. The judge skips this case — plan-mode
     * already has its own recovery via subsequent turns.
     */
    public static boolean isPlanModeYieldCase(
            ThinkProcessDocument process, StructuredActionEngine.ActionLoopResult loopResult) {
        if (!"max-iters".equals(loopResult.fallbackReason())) {
            return false;
        }
        if (!loopResult.madeProgress()) {
            return false;
        }
        ProcessMode mode = process.getMode();
        return mode == ProcessMode.EXECUTING || mode == ProcessMode.EXPLORING || mode == ProcessMode.PLANNING;
    }

    /**
     * Most-recent user-chat-input text from the current turn's inbox.
     * Falls back to {@code process.getGoal()} when the turn was
     * triggered by a non-UCI event (worker reply, scheduler, …) so the
     * judge still has SOMETHING to anchor its decision on. Returns
     * empty string rather than null — the recipe template doesn't
     * need to handle absent vars.
     */
    public static String lastUserGoal(List<SteerMessage> inbox, ThinkProcessDocument process) {
        for (int i = inbox.size() - 1; i >= 0; i--) {
            SteerMessage m = inbox.get(i);
            if (m instanceof SteerMessage.UserChatInput uci
                    && uci.content() != null
                    && !uci.content().isBlank()) {
                return uci.content().trim();
            }
        }
        String goal = process.getGoal();
        return goal == null ? "" : goal.trim();
    }

    /**
     * What the judge reads. Earlier turns only contribute the last few user messages; the
     * running turn is rendered with calls and (shortened) results. From the second check on,
     * {@code previousVerdict} is placed at {@code checkedUpTo}, so the judge decides on what
     * happened since then instead of on the same history again.
     *
     * @param turnStart   index of the message that opened this turn
     * @param checkedUpTo number of messages the previous check had seen; {@code 0} on the first
     */
    public static String transcript(
            List<ChatMessage> messages, int turnStart, int checkedUpTo, @Nullable String previousVerdict) {
        List<String> earlier = new ArrayList<>();
        for (int i = 0; i < turnStart; i++) {
            if (messages.get(i) instanceof UserMessage user) {
                earlier.add("USER: " + clip(textOf(user), JUDGE_TEXT_MAX_CHARS));
            }
        }
        if (earlier.size() > JUDGE_EARLIER_ASKS) {
            earlier.subList(0, earlier.size() - JUDGE_EARLIER_ASKS).clear();
        }
        List<String> before = new ArrayList<>();
        List<String> since = new ArrayList<>();
        for (int i = Math.max(0, turnStart); i < messages.size(); i++) {
            String entry = entryOf(messages.get(i));
            if (entry != null) (i < checkedUpTo ? before : since).add(entry);
        }
        StringBuilder out = new StringBuilder();
        if (!earlier.isEmpty()) {
            out.append("--- earlier requests (background) ---\n");
            earlier.forEach(e -> out.append(e).append('\n'));
        }
        out.append("--- this turn ---\n");
        if (checkedUpTo > 0) {
            appendNewest(out, before, JUDGE_BEFORE_MAX_CHARS);
            out.append("--- your last check: extend (")
                    .append(previousVerdict == null ? "" : previousVerdict)
                    .append("). New since then ---\n");
        }
        appendNewest(out, since, JUDGE_NEW_MAX_CHARS);
        return out.toString().strip();
    }

    /** The newest entries up to {@code maxChars}; user messages are always kept. */
    private static void appendNewest(StringBuilder out, List<String> entries, int maxChars) {
        boolean[] keep = new boolean[entries.size()];
        int used = 0;
        boolean full = false;
        for (int i = entries.size() - 1; i >= 0; i--) {
            full |= used + entries.get(i).length() > maxChars;
            keep[i] = !full || entries.get(i).startsWith("USER: ");
            if (keep[i]) used += entries.get(i).length();
        }
        boolean omitted = false;
        for (int i = 0; i < entries.size(); i++) {
            if (!keep[i]) {
                omitted = true;
                continue;
            }
            if (omitted) out.append("[… older entries omitted …]\n");
            omitted = false;
            out.append(entries.get(i)).append('\n');
        }
    }

    private static @Nullable String entryOf(ChatMessage message) {
        if (message instanceof UserMessage user) {
            return "USER: " + clip(textOf(user), JUDGE_USER_MAX_CHARS);
        }
        if (message instanceof ToolExecutionResultMessage result) {
            return "RESULT " + result.toolName() + ": " + clip(result.text(), JUDGE_RESULT_MAX_CHARS);
        }
        if (!(message instanceof AiMessage ai)) return null;
        List<String> lines = new ArrayList<>();
        if (ai.text() != null && !ai.text().isBlank()) {
            lines.add("ASSISTANT: " + clip(ai.text(), JUDGE_TEXT_MAX_CHARS));
        }
        if (ai.hasToolExecutionRequests()) {
            for (ToolExecutionRequest call : ai.toolExecutionRequests()) {
                lines.add("CALL " + call.name() + "(" + clip(call.arguments(), JUDGE_ARGS_MAX_CHARS) + ")");
            }
        }
        return lines.isEmpty() ? null : String.join("\n", lines);
    }

    private static String textOf(UserMessage user) {
        return user.contents().stream()
                .filter(TextContent.class::isInstance)
                .map(content -> ((TextContent) content).text())
                .collect(Collectors.joining("\n"));
    }

    private static String clip(@Nullable String text, int max) {
        if (text == null) return "";
        return text.length() <= max ? text : text.substring(0, max) + "…";
    }
}
