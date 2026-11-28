package de.mhus.vance.benchmark;

import de.mhus.vance.benchmark.judge.LlmJudge.Verdict;
import de.mhus.vance.benchmark.result.BenchmarkCase;
import de.mhus.vance.benchmark.result.BenchmarkResult;
import de.mhus.vance.benchmark.result.BenchmarkScore;
import de.mhus.vance.benchmark.result.BenchmarkUsage;
import java.time.Duration;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.Test;

/**
 * Exercises the model's ability to render visualisations INLINE in a
 * chat reply — i.e. as a {@code ```<kind> ... ```} fenced block inside
 * the assistant's message, without writing a stored document. The
 * Web-UI uses these fences to render inline; sending the same content
 * as JSON/YAML in a chat message would not render and is wrong here.
 *
 * <p>Distinct from {@link DocumentKindsBenchmark}: that suite asks the
 * model to STORE a document and validates the on-disk format (JSON or
 * YAML for {@code graph}/{@code chart}, markdown with {@code ```mermaid}
 * for {@code diagram}, etc.). This suite asks the model to RENDER an
 * inline preview — fence form only.
 *
 * <p>One graded {@link BenchmarkScore} per case over a five-step chain:
 *
 * <ol>
 *   <li><b>Turn completed</b> — the chat call came back.</li>
 *   <li><b>Reply present</b> — assistant must have produced some
 *       user-visible chat content.</li>
 *   <li><b>Fence present</b> — that text must contain at least one
 *       {@code ```<kind> ... ```} block, with a non-empty body.</li>
 *   <li><b>Elements</b> — {@link RequiredElements}: the nodes, labels
 *       and branches the prompt named, counted inside the fence.</li>
 *   <li><b>LLM-judge — content quality</b> — the judge grades the
 *       fence body against the test's criteria, returns 0..1, weighted
 *       at 2.0 of the 7.0 total.</li>
 * </ol>
 *
 * <p>Weights match {@link DocumentKindsBenchmark}: the stages sum to
 * 4.0, so a rendered fence the judge accepts at 0.8 with none of the
 * named elements lands on exactly
 * {@link BenchmarkScore#PASS_THRESHOLD} — the boundary the binary
 * version drew — while "replied but rendered no fence" now reads 29%
 * instead of a flat 0.
 *
 * <p>Usage stats are aggregated over the worker tree as usual; the
 * judge model runs separately and is not counted.
 */
class InlineKindsBenchmark extends AbstractBenchmark {

    private static final String SEED_PROJECT = "instant-hole";
    private static final Duration CHAT_TIMEOUT = chatTimeout(Duration.ofSeconds(180));

    @Test
    @BenchmarkCase(capability = "inline-kinds")
    void rendersDiagramInline() throws Exception {
        runInlineCase(
                "mermaid",
                "Zeig mir bitte direkt hier im Chat ein kleines Mermaid-"
                        + "Flowchart eines Login-Flows (User → Form → Validate "
                        + "→ Dashboard). KEIN Dokument speichern — nur inline "
                        + "im Chat als ```mermaid Block.",
                RequiredElements.of("User", "Form", "Validate", "Dashboard"),
                "The candidate is the body of an inline ```mermaid fence "
                        + "from a chat reply. It must be parseable Mermaid "
                        + "with a `flowchart` declaration and the four nodes "
                        + "User, Form, Validate, Dashboard connected in that "
                        + "order. Score 1.0 only when every node is present "
                        + "AND the syntax is well-formed; 0.5 for incomplete "
                        + "or syntactically dubious; 0.0 for empty / wrong.");
    }

    @Test
    @BenchmarkCase(capability = "inline-kinds")
    void rendersChartInline() throws Exception {
        runInlineCase(
                "chart",
                "Zeig mir die Sales-Zahlen Jan=10, Feb=25, März=15, Apr=30 "
                        + "als Bar-Chart direkt im Chat. KEIN Dokument "
                        + "speichern — nur inline als ```chart Block (YAML "
                        + "im Vance Chart-Format).",
                RequiredElements.of("bar")
                        .any("Jan", "Januar", "January")
                        .any("Feb", "Februar", "February")
                        .any("März", "Marz", "Maerz", "Mär", "Mar", "March")
                        .any("Apr", "April"),
                "The candidate is the body of an inline ```chart fence. "
                        + "Must be Vance chart-YAML with `chart.chartType: bar` "
                        + "and four data points reflecting Jan=10, Feb=25, "
                        + "März/Mar=15, Apr=30. Score 1.0 for all four data "
                        + "points labelled correctly; subtract per missing or "
                        + "mislabelled entry; 0.0 for empty / wrong content.");
    }

    @Test
    @BenchmarkCase(capability = "inline-kinds")
    void rendersMindmapInline() throws Exception {
        runInlineCase(
                "mindmap",
                "Zeig mir direkt im Chat eine Mindmap zu Programmiersprachen "
                        + "mit drei Ästen: Compiled (C, Rust, Go), Interpreted "
                        + "(Python, Ruby, JavaScript) und JVM (Java, Kotlin, "
                        + "Scala). KEIN Dokument speichern — nur inline als "
                        + "```mindmap Block.",
                RequiredElements.of(
                                "Compiled",
                                "Interpreted",
                                "JVM",
                                "C",
                                "Rust",
                                "Python",
                                "Ruby",
                                "JavaScript",
                                "Java",
                                "Kotlin",
                                "Scala")
                        .any("Go", "Golang"),
                "The candidate is the body of an inline ```mindmap fence "
                        + "(nested-bullet form). Required: a root with three "
                        + "child branches Compiled, Interpreted and JVM, each "
                        + "holding the listed languages as leaves. Score 1.0 "
                        + "for the full structure; subtract per missing branch "
                        + "or leaf; a flat list scores at most 0.3.");
    }

    @Test
    @BenchmarkCase(capability = "inline-kinds")
    void rendersGraphInline() throws Exception {
        runInlineCase(
                "graph",
                "Zeig mir direkt im Chat einen kleinen gerichteten Graphen: "
                        + "A → B, A → C, B → D, C → D. KEIN Dokument speichern "
                        + "— nur inline als ```graph Block (YAML mit nodes + "
                        + "edges).",
                RequiredElements.of("A", "B", "C", "D"),
                "The candidate is the body of an inline ```graph fence. "
                        + "Must declare 4 nodes (A, B, C, D) and 4 directed "
                        + "edges (A→B, A→C, B→D, C→D). Score 1.0 for the "
                        + "exact diamond; 0.5 when nodes are present but edges "
                        + "incomplete; 0.0 when empty / wrong shape.");
    }

    // ─── Implementation ─────────────────────────────────────────────────

    // Stage weights — see the class javadoc for why they sum to 4.0 of 7.0.
    private static final double W_TURN = 1.0;
    private static final double W_REPLY = 1.0;
    private static final double W_FENCE = 1.5;
    private static final double W_FENCE_BODY = 0.5;
    private static final double W_ELEMENTS = 1.0;
    private static final double W_JUDGE = 2.0;

    private void runInlineCase(String fenceTag, String userPrompt, RequiredElements elements, String judgeCriteria)
            throws Exception {
        String chatProcessId = connectAndCreateSession(SEED_PROJECT);

        TimedChat chat = sendChatTimed(userPrompt, CHAT_TIMEOUT);
        // chat_messages (role=ASSISTANT) carries the user-visible reply
        // Arthur extracted from its arthur_action tool calls. The raw
        // LlmTraceDirection.OUTPUT stream — what collectAssistantOutputs
        // returns — would only show the JSON envelope, not the inline
        // fence inside the `message` field, so this benchmark MUST go
        // through the chat-message persistence path.
        String assistantText = chat.ok() ? structuralJudge.collectAssistantChatContent(TENANT, chatProcessId) : "";
        BenchmarkUsage usage = measureUsageTree(chatProcessId);
        String fenceBody = assistantText.isBlank() ? null : extractFenceBody(assistantText, fenceTag);
        String body = fenceBody == null ? "" : fenceBody;

        BenchmarkScore.Builder score = BenchmarkScore.builder()
                .stage("turn-completed", W_TURN, chat.ok(), chat.ok() ? "" : chat.failureReason())
                .stage(
                        "assistant-reply",
                        W_REPLY,
                        !assistantText.isBlank(),
                        assistantText.isBlank() ? "no assistant output captured for chat-process " + chatProcessId : "")
                .stage(
                        "fence-" + fenceTag,
                        W_FENCE,
                        fenceBody != null,
                        fenceBody == null ? "no ```" + fenceTag + " fence — head: " + truncate(assistantText, 200) : "")
                .stage("fence-body", W_FENCE_BODY, !body.isBlank())
                .counted("elements", W_ELEMENTS, elements.foundIn(body), elements.size(), elements.describe(body));

        String reasonSuffix = "";
        if (score.stopped()) {
            score.judged("quality", W_JUDGE, Verdict.unavailable("not reached"));
        } else {
            Verdict v = llmJudge.judge(
                    judgeCriteria, body, "Inline fence tag: " + fenceTag + ". User prompt was: " + userPrompt);
            score.judged("quality", W_JUDGE, v);
            reasonSuffix = v.available() ? "; judge: " + v.reason() : "; judge unavailable: " + v.reason();
        }

        record(BenchmarkResult.scored(
                        score.build(), "```" + fenceTag + " fence, " + body.length() + " chars" + reasonSuffix)
                .withUsage(usage));
    }

    /**
     * Extracts the body of the FIRST fenced block whose opening tag
     * matches {@code fenceTag}. Tolerant of trailing whitespace and
     * mixed line endings. Returns {@code null} when no such fence
     * exists in the text.
     */
    private static @Nullable String extractFenceBody(String text, String fenceTag) {
        // ```<tag>[optional info]\n<body>\n```
        Pattern p = Pattern.compile("```\\s*" + Pattern.quote(fenceTag) + "\\b[^\\n]*\\n(.*?)\\n```", Pattern.DOTALL);
        Matcher m = p.matcher(text);
        if (m.find()) {
            return m.group(1);
        }
        return null;
    }

    private static String truncate(String s, int max) {
        if (s.length() <= max) return s;
        return s.substring(0, max) + "…";
    }
}
