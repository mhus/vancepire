package de.mhus.vance.benchmark.judge;

import dev.langchain4j.data.message.SystemMessage;
import dev.langchain4j.data.message.UserMessage;
import dev.langchain4j.model.chat.ChatModel;
import dev.langchain4j.model.chat.response.ChatResponse;
import org.jspecify.annotations.Nullable;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * Standalone benchmark judge — runs its own {@link ChatModel} configured
 * via {@link JudgeConfig}, completely decoupled from the brain's
 * settings cascade and recipe system.
 *
 * <p>Why standalone: when we benchmark a worker model (say,
 * {@code deepseek-v3.2}) the judge MUST be a different, fixed model
 * (typically Claude / GPT-4). Otherwise weaker workers would judge their
 * own output more leniently and the cross-model comparison becomes
 * noise. The judge here knows nothing about Vance recipes, tenants or
 * setting overrides.
 *
 * <p>Verdict contract — the judge replies with a single JSON object:
 *
 * <pre>
 * { "pass": true|false, "score": 0.0..1.0, "reason": "&lt;short text&gt;" }
 * </pre>
 *
 * Malformed replies degrade to {@link Verdict#unavailable(String)} so
 * the calling test can fall back to the structural verdict alone.
 */
public final class LlmJudge {

    private static final String SYSTEM_PROMPT = """
            You are a strict, deterministic benchmark judge. You evaluate
            a single candidate output against a set of criteria and reply
            with one JSON object — no markdown fences, no prose, no
            explanation outside the JSON.

            Reply schema:
              {
                "pass":   <true | false>,
                "score":  <number between 0.0 and 1.0>,
                "reason": "<one short sentence, ASCII only>"
              }

            Rules:
            - Be strict on the criteria — partial credit only when the
              criteria explicitly allow it.
            - score=1.0 only when every criterion is fully met.
            - score=0.0 when the candidate is empty, off-topic, or
              completely wrong.
            - Never quote large parts of the candidate back in `reason`;
              one short factual remark is enough.
            """;

    private final JudgeConfig config;
    private final ChatModel chat;
    private final JsonMapper mapper = JsonMapper.builder().build();

    public LlmJudge(JudgeConfig config) {
        this.config = config;
        this.chat = JudgeChatModelFactory.build(config);
    }

    /** The slug used by reports to identify which judge produced the verdicts. */
    public String judgeSlug() {
        return config.slug();
    }

    /**
     * Asks the judge to grade {@code candidate} against {@code criteria}.
     * {@code extraContext} is an optional free-text block (e.g. the
     * expected output schema, the prompt that produced the candidate)
     * appended to the user message. Returns a {@link Verdict} —
     * {@link Verdict#available} is {@code false} when the judge call
     * itself failed (network, malformed reply, etc.) so the caller can
     * fall back gracefully.
     */
    public Verdict judge(String criteria, String candidate, @Nullable String extraContext) {
        String userMessage = buildUserMessage(criteria, candidate, extraContext);
        try {
            ChatResponse response = chat.chat(
                    SystemMessage.from(SYSTEM_PROMPT),
                    UserMessage.from(userMessage));
            String text = response.aiMessage().text();
            return parseVerdict(text);
        } catch (RuntimeException e) {
            return Verdict.unavailable("judge call failed: " + e.getMessage());
        }
    }

    private String buildUserMessage(String criteria, String candidate, @Nullable String extra) {
        StringBuilder sb = new StringBuilder();
        sb.append("## CRITERIA\n").append(criteria).append("\n\n");
        if (extra != null && !extra.isBlank()) {
            sb.append("## CONTEXT\n").append(extra).append("\n\n");
        }
        sb.append("## CANDIDATE\n").append(candidate).append("\n");
        return sb.toString();
    }

    private Verdict parseVerdict(@Nullable String reply) {
        if (reply == null || reply.isBlank()) {
            return Verdict.unavailable("empty judge reply");
        }
        String trimmed = stripJsonFence(reply.trim());
        try {
            JsonNode root = mapper.readTree(trimmed);
            JsonNode passNode = root.path("pass");
            JsonNode scoreNode = root.path("score");
            JsonNode reasonNode = root.path("reason");
            if (passNode.isMissingNode() || !passNode.isBoolean()) {
                return Verdict.unavailable("malformed verdict (missing/non-boolean 'pass'): " + trimmed);
            }
            if (scoreNode.isMissingNode() || !scoreNode.isNumber()) {
                return Verdict.unavailable("malformed verdict (missing/non-numeric 'score'): " + trimmed);
            }
            double score = scoreNode.asDouble();
            if (score < 0.0 || score > 1.0) {
                return Verdict.unavailable("score out of [0,1]: " + score);
            }
            String reason = reasonNode.isMissingNode() ? "" : reasonNode.asString("");
            return new Verdict(true, passNode.asBoolean(false), score, reason);
        } catch (Exception e) {
            return Verdict.unavailable("could not parse JSON verdict: " + e.getMessage()
                    + " — body: " + trimmed);
        }
    }

    /**
     * Some models wrap their JSON in ```json … ``` despite the system
     * prompt telling them not to. Strip the fence so parsing succeeds.
     */
    private static String stripJsonFence(String s) {
        if (s.startsWith("```")) {
            int firstNl = s.indexOf('\n');
            if (firstNl > 0) {
                s = s.substring(firstNl + 1);
            }
            if (s.endsWith("```")) {
                s = s.substring(0, s.length() - 3);
            }
        }
        return s.trim();
    }

    /**
     * Implements {@link de.mhus.vance.benchmark.result.JudgeVerdict} so
     * {@link de.mhus.vance.benchmark.result.BenchmarkScore.Builder#judged}
     * can weigh a verdict without the {@code result} package having to
     * know this class.
     */
    public record Verdict(boolean available, boolean pass, double score, String reason)
            implements de.mhus.vance.benchmark.result.JudgeVerdict {
        public static Verdict unavailable(String reason) {
            return new Verdict(false, false, 0.0, reason);
        }
    }
}
