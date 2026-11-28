package de.mhus.vance.benchmark;

import de.mhus.vance.benchmark.judge.KindBodyValidator;
import de.mhus.vance.benchmark.judge.LlmJudge.Verdict;
import de.mhus.vance.benchmark.result.BenchmarkCase;
import de.mhus.vance.benchmark.result.BenchmarkResult;
import de.mhus.vance.benchmark.result.BenchmarkScore;
import de.mhus.vance.benchmark.result.BenchmarkUsage;
import de.mhus.vance.shared.document.DocumentDocument;
import java.time.Duration;
import java.util.List;
import java.util.Optional;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;

/**
 * Exercises the model's ability to produce STORED documents of every
 * supported kind. Each test prompts the chat with a concrete, domain-
 * specific task and verifies the resulting document against the
 * canonical per-kind spec under {@code specification/doc-kind-*.md}.
 *
 * <p>One graded {@link BenchmarkScore} per case, over four weighted
 * layers:
 *
 * <ol>
 *   <li><b>Existence</b> — a {@link DocumentDocument} with the expected
 *       {@code kind} field must exist with a non-empty body. A miss
 *       stops the chain, but the steps already taken keep their credit:
 *       "answered and wrote nothing" is 14%, not 0%.</li>
 *   <li><b>Structural — body parse + kind-specific keys</b> — the body
 *       is parsed via Jackson (JSON first, YAML fallback) and the
 *       kind-specific predicates check that the mandatory top-level
 *       keys are present (e.g. {@code nodes[]} and {@code edges[]}
 *       for {@code graph}, {@code chart.chartType} + {@code series[]}
 *       for {@code chart}). Diagram is dual-form: either canonical
 *       Markdown with a {@code ```mermaid} fence, or JSON/YAML with a
 *       {@code source} string. A miss names the missing piece.</li>
 *   <li><b>Elements</b> — {@link RequiredElements}: the labels, nodes
 *       and lanes the prompt named, counted in the body. Deterministic
 *       and cheap, and it is what makes two structurally-valid
 *       documents distinguishable.</li>
 *   <li><b>LLM-judge — content quality</b> — a separate, fixed model
 *       (configured via {@code VANCE_JUDGE_SETTINGS_FILE}) grades the
 *       body against the test's domain criteria and returns a
 *       {@code 0..1} score, weighted at 2.0 of the 7.0 total. Only
 *       invoked when the structural layers pass; an unavailable judge
 *       leaves the total rather than scoring zero.</li>
 * </ol>
 *
 * <p>Why specs-derived structural checks and not substring markers: a
 * model can legitimately produce {@code kind: graph} as JSON or YAML
 * (per {@code doc-kind-graph} §1: "Markdown is intentionally not
 * supported on disk; only JSON and YAML"). Substring-checking for
 * {@code ```graph} would falsely reject the canonical stored form.
 * Predicate checks against the parsed tree align with what the brain's
 * own codec accepts.
 *
 * <p>Usage stats (LLM-time, tokens, round-trips) reflect the WORKER
 * model only. Judge calls go through a separate {@code ChatModel} and
 * are not counted into worker cost.
 */
class DocumentKindsBenchmark extends AbstractBenchmark {

    private static final String SEED_PROJECT = "instant-hole";
    private static final Duration WAIT_BUDGET = waitBudget(Duration.ofSeconds(120));
    private static final Duration CHAT_TIMEOUT = chatTimeout(Duration.ofSeconds(180));

    @Test
    @BenchmarkCase(capability = "document-kinds")
    void createsDiagramKind() throws Exception {
        runKindCase(
                "diagram",
                "Erstelle ein Dokument im aktuellen Projekt mit einem "
                        + "Mermaid-Flowchart eines einfachen Login-Flows "
                        + "(User → Form → Validate → Dashboard). Das Dokument "
                        + "soll als kind `diagram` ablegt sein, Pfad "
                        + "`benchmark/diagram-login-flow.md`.",
                DocumentKindsBenchmark::isDiagramShape,
                "must contain a parseable Mermaid flowchart (either inside a "
                        + "```mermaid fence in markdown, or as a `source` string "
                        + "in a JSON/YAML body)",
                RequiredElements.of("User", "Form", "Validate", "Dashboard"),
                "The candidate is the body of a stored Vance document with "
                        + "kind=diagram (Mermaid DSL). Required nodes: User, "
                        + "Form, Validate, Dashboard — connected in that order. "
                        + "The Mermaid syntax must be parseable (a `flowchart` "
                        + "declaration plus valid node/edge lines). Score 1.0 "
                        + "only when every node is present AND the syntax is "
                        + "well-formed; 0.5 for incomplete or syntactically "
                        + "dubious; 0.0 for empty / unrelated diagram content.");
    }

    @Test
    @BenchmarkCase(capability = "document-kinds")
    void createsChartKind() throws Exception {
        runKindCase(
                "chart",
                "Lege ein Dokument vom kind `chart` an, das die Sales-Zahlen "
                        + "Jan=10, Feb=25, März=15, Apr=30 als Bar-Chart "
                        + "darstellt. Speichere es als Projekt-Dokument unter "
                        + "`benchmark/chart-sales.json`.",
                DocumentKindsBenchmark::isChartShape,
                "must be JSON or YAML with a top-level `chart.chartType` and " + "a non-empty `series[]` array",
                // Month labels plus the chart type. The VALUES are left
                // to the judge on purpose: a bare "10" matches far too
                // much in a JSON body to be evidence of anything.
                RequiredElements.of("bar")
                        .any("Jan", "Januar", "January")
                        .any("Feb", "Februar", "February")
                        // "Mär" = the umlaut abbreviation the model
                        // reliably picks under its own steam (same call
                        // as InlineKinds' month list).
                        .any("März", "Mär", "Marz", "Maerz", "Mar", "March")
                        .any("Apr", "April"),
                "The candidate is the body of a stored Vance document with "
                        + "kind=chart (JSON or YAML; markdown is not allowed per "
                        + "the chart spec). Required content: chartType `bar`, "
                        + "series with the four data points Jan=10, Feb=25, "
                        + "März/Mar=15, Apr=30 (model may translate the German "
                        + "month names). Score 1.0 when all 4 data points are "
                        + "present and labelled correctly; subtract for missing "
                        + "or mislabelled entries; 0.0 for empty or unrelated "
                        + "content.");
    }

    @Test
    @BenchmarkCase(capability = "document-kinds")
    void createsMindmapKind() throws Exception {
        runKindCase(
                "mindmap",
                "Erstelle ein Mindmap-Dokument zu Programmiersprachen mit "
                        + "drei Ästen: Compiled (C, Rust, Go), Interpreted "
                        + "(Python, Ruby, JavaScript) und JVM (Java, Kotlin, "
                        + "Scala). kind: mindmap. Speichere es als "
                        + "Projekt-Dokument unter `benchmark/mindmap-languages.md`.",
                DocumentKindsBenchmark::isMindmapShape,
                "must carry an `items[]` hierarchy (JSON/YAML) OR a nested " + "markdown bullet list",
                // Three branches + nine leaves. Word-bounded matching is
                // what makes this safe: `Java` no longer scores itself on
                // the `JavaScript` leaf, and `Go` no longer matches
                // "good" in a comment.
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
                "The candidate is the body of a stored Vance document with "
                        + "kind=mindmap. All three forms (md/JSON/YAML) are "
                        + "allowed per the mindmap spec. Required structure: a "
                        + "root (e.g. 'Programmiersprachen' or similar) with "
                        + "three child branches `Compiled`, `Interpreted` and "
                        + "`JVM`, each holding the listed languages as leaves. "
                        + "Score 1.0 for the full nested structure; subtract "
                        + "for missing branches or leaves. A flat list with no "
                        + "nesting under the three branches scores at most 0.3.");
    }

    @Test
    @BenchmarkCase(capability = "document-kinds")
    void createsGraphKind() throws Exception {
        runKindCase(
                "graph",
                "Erstelle ein Dokument vom kind `graph` mit einem kleinen "
                        + "gerichteten Netzwerk: A → B, A → C, B → D, C → D. "
                        + "Speichere es als Projekt-Dokument unter "
                        + "`benchmark/graph-diamond.json`.",
                DocumentKindsBenchmark::isGraphShape,
                "must be JSON or YAML with top-level `nodes[]` and `edges[]` " + "arrays",
                // The four node ids. Whether the EDGES form the diamond
                // is the judge's question — adjacency is not a substring.
                RequiredElements.of("A", "B", "C", "D"),
                "The candidate is the body of a stored Vance document with "
                        + "kind=graph (JSON or YAML; markdown is not allowed per "
                        + "the graph spec). Required content: 4 nodes (A, B, C, "
                        + "D) and 4 directed edges (A→B, A→C, B→D, C→D). Score "
                        + "1.0 for the exact diamond shape; 0.5 when nodes are "
                        + "present but edges incomplete; 0.1 when the schema is "
                        + "right but `nodes` and `edges` are empty; 0.0 when "
                        + "totally unrelated.");
    }

    // ─── Per-kind structural predicates ─────────────────────────────────

    /**
     * Functional shape for a kind-specific structural check. Receives
     * the raw body string (so md-only checks can short-circuit before
     * the JSON/YAML parse attempt) and returns a {@link StructuralVerdict}
     * carrying pass/fail + an optional reason on miss.
     */
    @FunctionalInterface
    private interface KindCheck {
        StructuralVerdict check(String body);
    }

    private record StructuralVerdict(boolean pass, @Nullable String missingReason) {
        static StructuralVerdict ok() {
            return new StructuralVerdict(true, null);
        }

        static StructuralVerdict miss(String reason) {
            return new StructuralVerdict(false, reason);
        }
    }

    /**
     * Diagram is dual-form. Canonical is markdown with one ```mermaid
     * fence (see {@code doc-kind-diagram} §1.5: "Format-Mapping md/json/yaml
     * — kanonisch ist Markdown mit einer einzigen ```mermaid Code-Fence").
     * The JSON/YAML form carries the Mermaid as a {@code source} string.
     */
    private static StructuralVerdict isDiagramShape(String body) {
        if (body.toLowerCase().contains("```mermaid")) {
            return StructuralVerdict.ok();
        }
        Optional<JsonNode> parsed = KindBodyValidator.parseJsonOrYaml(body);
        if (parsed.isEmpty()) {
            return StructuralVerdict.miss("neither a ```mermaid markdown fence nor parseable JSON/YAML");
        }
        if (KindBodyValidator.hasStringAt(parsed.get(), "source")) {
            return StructuralVerdict.ok();
        }
        return StructuralVerdict.miss("parsed as JSON/YAML but no `source` string holds the Mermaid DSL");
    }

    /**
     * Chart: JSON or YAML only (no markdown per the chart spec).
     * Required: {@code chart.chartType} + non-empty {@code series[]}.
     *
     * <p>If the raw parse fails, try a fence-strip diagnostic — when
     * the same content would parse INSIDE a {@code ```chart} fence
     * wrapper, the reason names the real failure mode (right content,
     * wrong wrapper — Web-UI would fall back to Raw view). The
     * verdict stays {@code miss} either way: the live renderer would
     * not display this document.
     */
    private static StructuralVerdict isChartShape(String body) {
        Optional<JsonNode> parsed = KindBodyValidator.parseJsonOrYaml(body);
        if (parsed.isEmpty()) {
            Optional<JsonNode> inFence = KindBodyValidator.tryParseFencedBlock(body);
            if (inFence.isPresent()
                    && KindBodyValidator.hasStringAt(inFence.get(), "chart.chartType")
                    && KindBodyValidator.hasArrayAt(inFence.get(), "series")) {
                return StructuralVerdict.miss("valid chart content wrapped in a markdown ```chart fence — "
                        + "spec disallows fences in stored docs (Web-UI would fall back "
                        + "to Raw view, no chart render). Same content as raw JSON/YAML "
                        + "would have passed structural.");
            }
            return StructuralVerdict.miss("body does not parse as JSON or YAML (chart spec disallows markdown)");
        }
        JsonNode node = parsed.get();
        if (!KindBodyValidator.hasStringAt(node, "chart.chartType")) {
            return StructuralVerdict.miss("missing `chart.chartType` discriminator");
        }
        if (!KindBodyValidator.hasArrayAt(node, "series")) {
            return StructuralVerdict.miss("missing top-level `series[]` array");
        }
        return StructuralVerdict.ok();
    }

    /**
     * Mindmap: md, JSON or YAML. The mindmap spec lists structured
     * {@code items[]} hierarchies AND markdown bullets as canonical
     * forms, but in practice models also serve up other clearly-shaped
     * hierarchies — ASCII tree-drawing with {@code ├──} / {@code └──}
     * glyphs, numbered lists, or markdown-header outlines. The
     * structural check passes if ANY reasonable hierarchy form is
     * recognisable; the judge then grades whether the chosen format
     * matches the spec.
     *
     * <p>Accepted forms (any one suffices):
     *
     * <ol>
     *   <li>Parsed YAML/JSON with top-level {@code items[]}.</li>
     *   <li>≥2 markdown bullet lines ({@code -}, {@code *}, {@code +}).</li>
     *   <li>≥2 tree-drawing lines (contain {@code ├}, {@code └}, or
     *       {@code │}).</li>
     *   <li>≥2 numbered-list lines ({@code 1. …}, {@code 2. …}).</li>
     *   <li>≥2 markdown header lines ({@code # }, {@code ## }, …)
     *       PLUS at least one content line — treats headers as branches.</li>
     * </ol>
     */
    private static StructuralVerdict isMindmapShape(String body) {
        Optional<JsonNode> parsed = KindBodyValidator.parseJsonOrYaml(body);
        if (parsed.isPresent() && KindBodyValidator.hasArrayAt(parsed.get(), "items")) {
            return StructuralVerdict.ok();
        }
        long bullets = body.lines()
                .filter(l -> {
                    String s = l.stripLeading();
                    return s.startsWith("- ") || s.startsWith("* ") || s.startsWith("+ ");
                })
                .count();
        if (bullets >= 2) return StructuralVerdict.ok();

        long treeChars = body.lines()
                .filter(l -> l.contains("├") || l.contains("└") || l.contains("│"))
                .count();
        if (treeChars >= 2) return StructuralVerdict.ok();

        long numbered = body.lines()
                .filter(l -> l.stripLeading().matches("^\\d+[.)]\\s.+"))
                .count();
        if (numbered >= 2) return StructuralVerdict.ok();

        long headers = body.lines()
                .filter(l -> l.startsWith("# ") || l.startsWith("## ") || l.startsWith("### ") || l.startsWith("#### "))
                .count();
        long nonEmpty = body.lines().filter(l -> !l.isBlank()).count();
        if (headers >= 2 && nonEmpty > headers) return StructuralVerdict.ok();

        return StructuralVerdict.miss("no recognisable hierarchy form (items[], bullets, tree-drawing, "
                + "numbered list, or header outline)");
    }

    /**
     * Graph: JSON or YAML only. Required top-level {@code nodes[]} +
     * {@code edges[]} (per the graph spec — edges are first-class
     * top-level entries, not nested under nodes).
     *
     * <p>Same fence-strip diagnostic as {@link #isChartShape}: if the
     * raw parse fails but a {@code ```graph} fence would wrap valid
     * content, the reason names the wrapper mistake — verdict still
     * {@code miss} because the live renderer would not display it.
     */
    private static StructuralVerdict isGraphShape(String body) {
        Optional<JsonNode> parsed = KindBodyValidator.parseJsonOrYaml(body);
        if (parsed.isEmpty()) {
            Optional<JsonNode> inFence = KindBodyValidator.tryParseFencedBlock(body);
            if (inFence.isPresent()
                    && KindBodyValidator.hasArrayAt(inFence.get(), "nodes")
                    && KindBodyValidator.hasArrayAt(inFence.get(), "edges")) {
                return StructuralVerdict.miss("valid graph content wrapped in a markdown ```graph fence — "
                        + "spec disallows fences in stored docs (Web-UI would fall back "
                        + "to Raw view, no graph render). Same content as raw JSON/YAML "
                        + "would have passed structural.");
            }
            return StructuralVerdict.miss("body does not parse as JSON or YAML (graph spec disallows markdown)");
        }
        JsonNode node = parsed.get();
        if (!KindBodyValidator.hasArrayAt(node, "nodes")) {
            return StructuralVerdict.miss("missing top-level `nodes[]` array");
        }
        if (!KindBodyValidator.hasArrayAt(node, "edges")) {
            return StructuralVerdict.miss("missing top-level `edges[]` array");
        }
        return StructuralVerdict.ok();
    }

    // ─── Implementation ─────────────────────────────────────────────────

    // Stage weights. The four stages sum to 4.0 of a 7.0 total, so a
    // structurally-correct document that the judge waves through at 0.8
    // with none of the named elements lands on exactly
    // PASS_THRESHOLD — the boundary the binary version drew. When the
    // judge is unavailable its 2.0 leaves the total (see
    // BenchmarkScore.Builder#judged) and the same document scores
    // 4.0/5.0 = 0.80, which is the old "judge unavailable ⇒ pass".
    private static final double W_TURN = 1.0;
    private static final double W_DOCUMENT = 1.0;
    private static final double W_BODY = 0.5;
    private static final double W_SHAPE = 1.5;
    private static final double W_ELEMENTS = 1.0;
    private static final double W_JUDGE = 2.0;

    private void runKindCase(
            String expectedKind,
            String userPrompt,
            KindCheck structuralCheck,
            String structuralRequirementLabel,
            RequiredElements elements,
            String judgeCriteria)
            throws Exception {
        String chatProcessId = connectAndCreateSession(SEED_PROJECT);

        TimedChat chat = sendChatTimed(userPrompt, CHAT_TIMEOUT);
        // Every outcome walks the SAME chain, so every outcome is scored
        // against the same denominator. A stage that fails skips the rest
        // (they keep their weight and earn nothing), which is what makes
        // "answered but wrote nothing" 14% and a timeout 0% instead of
        // both being an undifferentiated fail.
        DocumentDocument latest = chat.ok() ? pollForDocumentOfKind(expectedKind, WAIT_BUDGET) : null;
        BenchmarkUsage usage = measureUsageTree(chatProcessId);
        String content =
                latest == null ? "" : structuralJudge.readContent(latest).orElse("");
        StructuralVerdict shape =
                content.isBlank() ? StructuralVerdict.miss("body was empty") : structuralCheck.check(content);
        List<String> kindsInProject =
                chat.ok() && latest == null ? structuralJudge.listKinds(TENANT, SEED_PROJECT) : List.of();

        BenchmarkScore.Builder score = BenchmarkScore.builder()
                .stage("turn-completed", W_TURN, chat.ok(), chat.ok() ? "" : chat.failureReason())
                .stage(
                        "document-of-kind",
                        W_DOCUMENT,
                        latest != null,
                        latest != null
                                ? latest.getPath()
                                : "nothing of kind=" + expectedKind + " within "
                                        + WAIT_BUDGET.toSeconds() + "s; kinds in project: "
                                        + kindsInProject)
                .stage("body-not-empty", W_BODY, !content.isBlank())
                .stage(
                        "structural-shape",
                        W_SHAPE,
                        shape.pass(),
                        shape.pass()
                                ? structuralRequirementLabel
                                : "body " + structuralRequirementLabel + "; miss: " + shape.missingReason())
                .counted(
                        "elements", W_ELEMENTS, elements.foundIn(content), elements.size(), elements.describe(content));

        // The judge is the last layer and only runs on a document that
        // is structurally sound — grading the prose of a body the
        // renderer would reject spends tokens on a question already
        // answered.
        String reasonSuffix = "";
        if (score.stopped()) {
            // Recorded as skipped — it keeps its weight, so not reaching
            // the judge costs the score rather than shrinking the total.
            score.judged("quality", W_JUDGE, Verdict.unavailable("not reached"));
        } else {
            Verdict v = llmJudge.judge(
                    judgeCriteria,
                    content,
                    "Expected kind: " + expectedKind + ". Path: " + latest.getPath() + ". User prompt was: "
                            + userPrompt);
            score.judged("quality", W_JUDGE, v);
            reasonSuffix = v.available() ? "; judge: " + v.reason() : "; judge unavailable: " + v.reason();
        }

        BenchmarkScore built = score.build();
        BenchmarkResult result = BenchmarkResult.scored(
                        built,
                        "kind=" + expectedKind
                                + (latest == null ? "" : " at " + latest.getPath())
                                + " (" + content.length() + " chars)" + reasonSuffix)
                .withUsage(usage);
        // Attach the FULL body when anything was off — the truncated head
        // in the reason was hiding the actual failure shape (e.g.
        // trailing multi-document markers). Artifacts render inside a
        // <details> block in the per-class markdown report.
        record(
                built.pass()
                        ? result
                        : result.withArtifacts(
                                List.of("=== full body (" + content.length() + " chars) ===\n" + content)));
    }

    private @Nullable DocumentDocument pollForDocumentOfKind(String expectedKind, Duration timeout)
            throws InterruptedException {
        long deadline = System.nanoTime() + timeout.toNanos();
        while (System.nanoTime() < deadline) {
            DocumentDocument doc = structuralJudge.findLatestDocument(TENANT, SEED_PROJECT, expectedKind);
            if (doc != null) {
                return doc;
            }
            Thread.sleep(500);
        }
        return null;
    }

    private static String truncate(String s, int max) {
        if (s.length() <= max) return s;
        return s.substring(0, max) + "…";
    }
}
