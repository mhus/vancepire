package de.mhus.vance.benchmark.result;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import org.jspecify.annotations.Nullable;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * Aggregates ALL {@code *.json} reports under the benchmark results
 * directory into a single {@code index.html}. Called from
 * {@link BenchmarkExtension#afterAll} after the per-class
 * {@link BenchmarkRunCollector#writeReport()} has finished — that way
 * the JVM's own report is already on disk and gets picked up alongside
 * every earlier run's reports. Also runnable stand-alone via
 * {@code scripts/qa.sh benchmark-report}, which is the normal way to re-render
 * after changing the weights or the colour scale: nothing here needs a
 * model call.
 *
 * <h2>How a run is scored</h2>
 *
 * Three levels, deliberately not one average over everything:
 *
 * <ol>
 *   <li><b>Test value</b> — mean {@code effectiveScore} over every run
 *       of that {@code (model, test)} pair. Score rather than pass-rate
 *       because it is the finer signal and carries the graded
 *       sub-checks (see {@link BenchmarkScore}).</li>
 *   <li><b>Category value</b> — unweighted mean of the test values in
 *       that capability. This is the distortion fix: capabilities hold
 *       between 2 and 13 tests, and tests have been run between 5 and
 *       23 times, so a flat mean over all samples silently weighs
 *       {@code voice-style} at 19% of the total and
 *       {@code script-python} at 3%. Averaging in two steps makes each
 *       category count once, whatever its test count.</li>
 *   <li><b>Run value</b> — weighted mean of the category values using
 *       {@link #CAPABILITY_WEIGHTS}, over the categories that have data.
 *       Missing categories stay out of the denominator; a model that
 *       only ran three classes must not look like it failed the other
 *       nine. The {@code cov} column says how many it actually ran.</li>
 * </ol>
 *
 * <h2>Colour</h2>
 *
 * Eleven buckets: {@code 0-9, 10-19, … 90-99} and {@code 100}. Only a
 * clean 100% gets the full green — the point is to make the difference
 * between 70% and 90% visible, which a three-step red/yellow/green
 * scale cannot do.
 *
 * <h2>Two score generations</h2>
 *
 * Binary samples ({@code pass → 1.0}, {@code fail → 0.0}) and graded
 * samples (weighted sub-checks) do not measure the same thing. Per test
 * column the newest generation present anywhere wins, and samples of
 * the older one are excluded from every table rather than averaged in
 * rather than averaged in. See {@link #scaleByTest}.
 *
 * <p>Pure HTML/CSS — no JS, no external assets. Opens from
 * {@code file://} with no build step.
 */
public final class SummaryReportBuilder {

    private SummaryReportBuilder() {}

    // ─── Scenario mapping ───────────────────────────────────────────────
    //
    // Two evaluation scenarios — same underlying tests, different lens:
    //
    //  - CHAT  (eddie / arthur) — front-of-house chat / audio2audio
    //          agent. Decides, delegates, never executes deep work
    //          itself. Penalised correctly only on capabilities a chat
    //          agent SHOULD handle: action choice, anti-hallucination,
    //          discovery reflex, learning, inline rendering.
    //
    //  - WORKER (ford, marvin, vogon, zaphod, ...) — the executor side.
    //          Penalised on production tasks: typed documents, code
    //          execution, mermaid generation, tool-family targeting.
    //
    // Some capabilities count for BOTH (anti-hallucination, tool-family)
    // because every agent has tool-call discipline. Others are mutually
    // exclusive. The mapping is intentionally centralised here so it
    // can be iterated without touching test code — re-rendering the
    // index re-bins existing JSONs against the new mapping.
    private static final String SCENARIO_CHAT = "chat";
    private static final String SCENARIO_WORKER = "worker";

    private static final Map<String, Set<String>> CAPABILITY_TO_SCENARIOS = scenarioMap();

    private static Map<String, Set<String>> scenarioMap() {
        Map<String, Set<String>> m = new LinkedHashMap<>();
        // Both: every agent must avoid hallucinated tool names + pick
        // the right tool family.
        m.put("anti-hallucination", Set.of(SCENARIO_CHAT, SCENARIO_WORKER));
        m.put("phantom-tool-result", Set.of(SCENARIO_CHAT, SCENARIO_WORKER));
        m.put("tool-family", Set.of(SCENARIO_CHAT, SCENARIO_WORKER));
        // Chat-only: action-choice / behavioural / stylistic patterns
        // that live in the arthur_action / eddie_action vocabulary.
        // Voice-mode is also chat-only — workers don't talk to users.
        m.put("how-do-i-reflex", Set.of(SCENARIO_CHAT));
        m.put("url-import-discovery", Set.of(SCENARIO_CHAT));
        m.put("learn-action", Set.of(SCENARIO_CHAT));
        m.put("inline-kinds", Set.of(SCENARIO_CHAT));
        m.put("voice-style", Set.of(SCENARIO_CHAT));
        // Worker-only: production tasks a chat agent would normally
        // DELEGATE rather than execute directly.
        m.put("document-kinds", Set.of(SCENARIO_WORKER));
        m.put("mermaid-variety", Set.of(SCENARIO_WORKER));
        // Scripts: one-shot inline execution is documented as a chat-
        // direct-work pattern (`execute_javascript` / `execute_python`
        // mid-turn), and workers also use it heavily — count for both.
        m.put("script-javascript", Set.of(SCENARIO_CHAT, SCENARIO_WORKER));
        m.put("script-python", Set.of(SCENARIO_CHAT, SCENARIO_WORKER));
        return java.util.Collections.unmodifiableMap(m);
    }

    private static boolean inScenario(String capability, String scenario) {
        Set<String> scenarios = CAPABILITY_TO_SCENARIOS.get(capability);
        return scenarios != null && scenarios.contains(scenario);
    }

    // ─── Capability weights ─────────────────────────────────────────────
    //
    // How much each capability contributes to the weighted run value.
    // Range 0..1; a category at 0 is measured and displayed but does not
    // move the total.
    //
    // Two things drive a number down: the capability being narrower than
    // the headline ones, and the category having so few tests that its
    // percentage moves in coarse jumps (script-python has 2 tests, so it
    // can only ever read 0 / 50 / 100 and would otherwise inject its own
    // quantisation noise into the total).
    //
    // Lives here, next to the scenario mapping, for the same reason:
    // re-rendering the index re-weighs every existing JSON, so tuning
    // these costs a `scripts/qa.sh benchmark-report` and no model calls.
    private static final double DEFAULT_WEIGHT = 1.0;

    private static final Map<String, Double> CAPABILITY_WEIGHTS = capabilityWeights();

    private static Map<String, Double> capabilityWeights() {
        Map<String, Double> m = new LinkedHashMap<>();
        // Full weight: hallucination discipline and tool targeting are
        // the properties that decide whether an agent is usable at all.
        m.put("anti-hallucination", 1.0); // invented tool names
        m.put("phantom-tool-result", 1.0); // invented tool RESULTS
        m.put("tool-family", 1.0); // picks the right family, 10 tests
        // Production capability — judge-backed, still central.
        m.put("document-kinds", 0.8);
        // Tool calling plus execution.
        m.put("script-javascript", 0.7);
        // Narrower reflexes and rendering surfaces.
        m.put("how-do-i-reflex", 0.6);
        m.put("inline-kinds", 0.6);
        m.put("mermaid-variety", 0.5);
        m.put("learn-action", 0.5);
        m.put("script-python", 0.5); // only 2 tests → coarse steps
        m.put("url-import-discovery", 0.5); // 3 tests, one routing path
        // Engine-contract classes (Phase 1-3 of the harness-compliance
        // plan): routing and the worker contracts decide whether an
        // agent can do its job at all — same weight class as
        // tool-family. Plan mode is the agentic backbone, slightly
        // below the routing pair.
        m.put("delegation", 1.0); // DELEGATE/ASK_USER discipline
        m.put("plan-todo", 0.9); // START_PLAN → TODO_UPDATE loop
        m.put("ford-worker", 0.9); // default worker contract
        m.put("coding-worker", 0.9); // surgical edit + hash chain
        m.put("response-quality", 0.7); // language + substance floor
        m.put("vogon-worker", 0.6); // workflow orchestration
        m.put("marvin-worker", 0.5); // deep-think tree, specialist path
        // Deliberately damped: 13 tests would otherwise make voice
        // discipline a fifth of the total score.
        m.put("voice-style", 0.3);
        return java.util.Collections.unmodifiableMap(m);
    }

    private static double weightFor(String capability) {
        Double w = CAPABILITY_WEIGHTS.get(capability);
        return w == null ? DEFAULT_WEIGHT : w;
    }

    /** True when the capability has no explicit weight — rendered with a
     *  marker so a newly added capability silently inheriting
     *  {@link #DEFAULT_WEIGHT} is visible rather than assumed. */
    private static boolean weightIsDefaulted(String capability) {
        return !CAPABILITY_WEIGHTS.containsKey(capability);
    }

    private static final String SCORE_MODEL_GRADED = "v2-graded";
    private static final String SCORE_MODEL_BINARY = "v1-binary";

    // ─── Site identity ──────────────────────────────────────────────────

    /** The project, and the backlink target. */
    private static final String SITE_URL = "https://github.com/mhus/vancepire";

    /**
     * The project's favicon, the mark of the web UI.
     *
     * <p>Inlined as a {@code data:} URI rather than referenced from the
     * website: this file is read from {@code file://} after every run, and
     * a remote {@code <link rel=icon>} would leave the tab blank offline.
     * Kept as readable markup rather than a base64 blob so a change is
     * visible in a diff.
     */
    private static final String FAVICON_SVG = """
            <?xml version="1.0" encoding="UTF-8"?>
            <svg xmlns="http://www.w3.org/2000/svg" viewBox="0 0 1024 1024">
              <rect width="1024" height="1024" rx="180" fill="#ffffff"/>
              <path fill="#1e3a8a"
                    transform="matrix(1.576 0 0 -1.576 131.4 871.3)"
                    d="M474 456H426L299 96H296L170 455H9L174 0H311ZM270 42H204L73 412H139Z"/>
            </svg>
            """;

    /**
     * Base64 rather than a percent-encoded SVG payload: the markup carries
     * {@code #}, {@code "} and {@code <}, and every one of them has to be
     * escaped correctly in a URI that also lives inside an HTML attribute.
     * Base64 has one encoding step and no attribute-context trap.
     */
    private static String faviconDataUri() {
        return "data:image/svg+xml;base64,"
                + java.util.Base64.getEncoder()
                        .encodeToString(FAVICON_SVG.getBytes(java.nio.charset.StandardCharsets.UTF_8));
    }

    /**
     * Stand-alone entry point: {@code java SummaryReportBuilder
     * <results-dir>} (or no argument to default to {@code results/}
     * in the current directory). Used by {@code scripts/qa.sh benchmark-report}
     * to rebuild the matrix without running any tests.
     */
    public static void main(String[] args) {
        Path dir = args.length > 0 ? Path.of(args[0]) : Path.of("results");
        Path abs = dir.toAbsolutePath();
        System.out.println("Rebuilding benchmark matrix from " + abs);
        rebuild(abs);
        System.out.println("Wrote " + abs.resolve("index.html"));
    }

    /**
     * Scans {@code resultsDir} for {@code *.json} reports and writes
     * {@code resultsDir/index.html}. Safe to call repeatedly — fully
     * rebuilds from disk each time so multiple concurrent invocations
     * just converge on the same content.
     */
    public static void rebuild(Path resultsDir) {
        try {
            List<RunReport> runs = loadAllRuns(resultsDir);
            if (runs.isEmpty()) {
                return;
            }
            String html = renderHtml(runs);
            Files.writeString(resultsDir.resolve("index.html"), html, java.nio.charset.StandardCharsets.UTF_8);
        } catch (IOException e) {
            throw new UncheckedIOException("benchmark summary rebuild failed", e);
        }
    }

    // ─── Scan + parse ───────────────────────────────────────────────────

    private static List<RunReport> loadAllRuns(Path dir) throws IOException {
        List<RunReport> out = new ArrayList<>();
        if (!Files.isDirectory(dir)) {
            return out;
        }
        JsonMapper mapper = JsonMapper.builder().build();
        try (DirectoryStream<Path> stream = Files.newDirectoryStream(dir, "*.json")) {
            for (Path p : stream) {
                try {
                    JsonNode root = mapper.readTree(Files.readString(p));
                    String modelSlug = root.path("modelSlug").asString("unknown");
                    String startedAt = root.path("startedAt").asString("");
                    String completedAt = root.path("completedAt").asString("");
                    JsonNode tests = root.path("tests");
                    if (!tests.isArray()) continue;
                    String mdName = p.getFileName().toString().replaceFirst("\\.json$", ".md");
                    List<TestResult> testRows = new ArrayList<>();
                    for (JsonNode t : tests) {
                        List<CheckData> checks = checksFromJson(t.path("checks"));
                        testRows.add(new TestResult(
                                t.path("className").asString(""),
                                t.path("methodName").asString(""),
                                t.path("capability").asString("other"),
                                t.path("pass").asBoolean(false),
                                nullableDouble(t.path("score")),
                                t.path("effectiveScore").asDouble(0.0),
                                t.path("reason").asString(""),
                                // A sample is graded iff it carries checks.
                                // The run-level `scoreModel` field is the
                                // human-readable header; this is the fact.
                                checks.isEmpty() ? SCORE_MODEL_BINARY : SCORE_MODEL_GRADED,
                                checks,
                                usageFromJson(t.path("usage"))));
                    }
                    out.add(new RunReport(modelSlug, startedAt, completedAt, mdName, testRows));
                } catch (Exception ignored) {
                    // A single malformed file shouldn't break the whole
                    // matrix — skip it and keep aggregating the rest.
                }
            }
        }
        return out;
    }

    private static List<CheckData> checksFromJson(JsonNode node) {
        if (!node.isArray()) return List.of();
        List<CheckData> out = new ArrayList<>();
        for (JsonNode c : node) {
            out.add(new CheckData(
                    c.path("name").asString(""),
                    c.path("kind").asString(""),
                    c.path("weight").asDouble(0.0),
                    c.path("earned").asDouble(0.0),
                    c.path("got").asInt(0),
                    c.path("want").asInt(0),
                    c.path("skipped").asBoolean(false),
                    c.path("dropped").asBoolean(false)));
        }
        return out;
    }

    private static @Nullable Double nullableDouble(JsonNode n) {
        if (n.isNull() || n.isMissingNode()) return null;
        return n.asDouble();
    }

    private static UsageData usageFromJson(JsonNode u) {
        return new UsageData(
                u.path("available").asBoolean(false),
                u.path("roundTrips").asLong(0),
                u.path("elapsedMs").asLong(0),
                u.path("tokensIn").asLong(0),
                u.path("tokensOut").asLong(0),
                u.path("totalInputTokens").asLong(0));
    }

    // ─── Score-model selection ──────────────────────────────────────────

    /**
     * The scoring generation in force per test method: graded as soon as
     * ANY run of that test anywhere produced sub-checks.
     *
     * <p>Chosen per <em>test</em> and not per model on purpose. The
     * alternative — letting each model keep whatever scale its own last
     * run used — would put a binary column and a graded column next to
     * each other under one heading, and the comparison the matrix exists
     * for would be meaningless. Runs on the older scale stay on disk
     * (git keeps the history) but no longer carry a report section of
     * their own — every tracked lane is measured on the graded model.
     */
    private static Map<String, String> scaleByTest(List<RunReport> runs) {
        Map<String, String> out = new TreeMap<>();
        for (RunReport run : runs) {
            for (TestResult t : run.tests()) {
                out.merge(
                        t.methodName(),
                        t.scoreModel(),
                        (a, b) -> SCORE_MODEL_GRADED.equals(a) || SCORE_MODEL_GRADED.equals(b)
                                ? SCORE_MODEL_GRADED
                                : SCORE_MODEL_BINARY);
            }
        }
        return out;
    }

    private static boolean onCurrentScale(TestResult t, Map<String, String> scaleByTest) {
        String scale = scaleByTest.get(t.methodName());
        return scale == null || scale.equals(t.scoreModel());
    }

    /** Runs reduced to the samples on the current scale. A run whose
     *  every sample is off-scale drops out entirely. */
    private static List<RunReport> onCurrentScale(List<RunReport> runs, Map<String, String> scaleByTest) {
        List<RunReport> out = new ArrayList<>();
        for (RunReport run : runs) {
            List<TestResult> kept = run.tests().stream()
                    .filter(t -> onCurrentScale(t, scaleByTest))
                    .toList();
            if (!kept.isEmpty()) {
                out.add(new RunReport(run.modelSlug(), run.startedAt(), run.completedAt(), run.mdFile(), kept));
            }
        }
        return out;
    }

    // ─── Matrix construction ────────────────────────────────────────────

    private static Matrix buildMatrix(List<RunReport> runs) {
        // model -> testKey -> latest cell
        Map<String, Map<String, Cell>> rowsByModel = new TreeMap<>();
        // testKey -> capability (for column grouping)
        Map<String, String> capabilityByTest = new TreeMap<>();
        for (RunReport run : runs) {
            for (TestResult t : run.tests()) {
                String testKey = t.methodName();
                capabilityByTest.put(testKey, t.capability());
                Map<String, Cell> row = rowsByModel.computeIfAbsent(run.modelSlug(), k -> new TreeMap<>());
                Cell existing = row.get(testKey);
                Cell candidate = new Cell(run, t);
                if (existing == null || isNewer(candidate, existing)) {
                    row.put(testKey, candidate);
                }
            }
        }

        // Columns sorted by (capability, testKey)
        List<String> columns = new ArrayList<>(capabilityByTest.keySet());
        columns.sort(
                Comparator.comparing((String t) -> capabilityByTest.get(t)).thenComparing(Comparator.naturalOrder()));

        return new Matrix(columns, capabilityByTest, rowsByModel);
    }

    private static boolean isNewer(Cell a, Cell b) {
        // startedAt is ISO-8601 — lexical compare matches chronology.
        String sa = a.run().startedAt();
        String sb = b.run().startedAt();
        return sa.compareTo(sb) > 0;
    }

    // ─── HTML rendering ─────────────────────────────────────────────────

    private static String renderHtml(List<RunReport> allRuns) {
        Map<String, String> scales = scaleByTest(allRuns);
        List<RunReport> runs = onCurrentScale(allRuns, scales);
        Matrix m = buildMatrix(runs);
        Map<String, Map<String, Aggregate>> agg = aggregateAcrossRuns(runs);

        StringBuilder sb = new StringBuilder();
        sb.append("<!DOCTYPE html>\n");
        sb.append("<html lang=\"en\"><head><meta charset=\"utf-8\">\n");
        sb.append("<meta name=\"viewport\" content=\"width=device-width, initial-scale=1\">\n");
        sb.append("<title>Vance Benchmark Matrix</title>\n");
        sb.append("<link rel=\"icon\" type=\"image/svg+xml\" href=\"")
                .append(faviconDataUri())
                .append("\">\n");
        sb.append("<style>\n").append(CSS).append("</style>\n");
        sb.append("</head><body>\n");
        sb.append("<header class=\"site\">");
        sb.append("<a class=\"brand\" href=\"")
                .append(SITE_URL)
                .append("\" title=\"Vancepire\"><img src=\"")
                .append(faviconDataUri())
                .append("\" alt=\"\" width=\"28\" height=\"28\"></a>");
        sb.append("<h1>Vance Benchmark</h1>");
        sb.append("</header>\n");
        sb.append("<p class=\"meta\">Generated ")
                .append(Instant.now())
                .append(" &mdash; ")
                .append(m.rowsByModel().size())
                .append(" models, ")
                .append(m.columns().size())
                .append(" tests, ")
                .append(countSamples(runs))
                .append(" samples");
        sb.append(".</p>\n");
        appendColourLegend(sb);

        appendCategoryScores(sb, agg);
        appendLatestMatrix(sb, m);
        appendPerModelSummary(sb, m);
        appendAggregatedMatrix(sb, agg, m.columns(), m.capabilityByTest());
        appendModelStability(sb, agg);
        appendRunHistory(sb, runs);

        sb.append("<footer class=\"site\">");
        sb.append("<a href=\"").append(SITE_URL).append("\">");
        sb.append("<img src=\"").append(faviconDataUri()).append("\" alt=\"\" width=\"16\" height=\"16\">");
        sb.append("github.com/mhus/vancepire</a>");
        sb.append("<span> &middot; Vancepire benchmark suite &middot; ")
                .append("regenerate with <code>scripts/qa.sh benchmark-report</code></span>");
        sb.append("</footer>\n");
        sb.append("</body></html>\n");
        return sb.toString();
    }

    private static int countSamples(List<RunReport> runs) {
        int n = 0;
        for (RunReport r : runs) n += r.tests().size();
        return n;
    }

    // ─── Colour scale ───────────────────────────────────────────────────

    /**
     * CSS class for a 0..1 value: {@code p0} … {@code p9} for the ten
     * ten-point bands, {@code p100} for a clean 100%.
     *
     * <p>The 100% band is its own class rather than the top of the 90s
     * band because "everything worked" and "one case in ten failed" are
     * the distinction most worth seeing at a glance, and a linear ramp
     * hides it.
     */
    private static String bucketClass(double fraction) {
        double pct = fraction * 100.0;
        if (pct >= 99.95) return "p100";
        int band = (int) Math.floor(pct / 10.0);
        if (band < 0) band = 0;
        if (band > 9) band = 9;
        return "p" + band;
    }

    /** Percent cell: coloured background plus the number. */
    private static void appendPercentCell(StringBuilder sb, @Nullable Double fraction) {
        appendPercentCell(sb, fraction, "", "");
    }

    private static void appendPercentCell(StringBuilder sb, @Nullable Double fraction, String sub, String title) {
        if (fraction == null) {
            sb.append("<td class=\"empty\">&mdash;</td>");
            return;
        }
        sb.append("<td class=\"pct ").append(bucketClass(fraction)).append("\"");
        if (!title.isBlank()) {
            sb.append(" title=\"").append(escape(title)).append("\"");
        }
        sb.append("><div class=\"pct-val\">")
                .append(String.format("%.0f%%", fraction * 100))
                .append("</div>");
        if (!sub.isBlank()) {
            sb.append("<div class=\"pct-sub\">").append(sub).append("</div>");
        }
        sb.append("</td>");
    }

    private static void appendColourLegend(StringBuilder sb) {
        sb.append("<div class=\"legend\"><span class=\"legend-label\">scale</span>");
        for (int band = 0; band <= 9; band++) {
            sb.append("<span class=\"swatch p")
                    .append(band)
                    .append("\">")
                    .append(band * 10)
                    .append("</span>");
        }
        sb.append("<span class=\"swatch p100\">100</span>");
        sb.append("<span class=\"legend-label\">only a clean 100% is full green</span>");
        sb.append("</div>\n");
    }

    // ─── Level 2 + 3: category and weighted run value ───────────────────

    /**
     * Per model, per capability: the unweighted mean of that
     * capability's test values, where a test value is the mean over all
     * its runs.
     */
    private static Map<String, Map<String, CategoryScore>> categoryScores(Map<String, Map<String, Aggregate>> agg) {
        Map<String, Map<String, CategoryScore>> out = new TreeMap<>();
        for (var modelEntry : agg.entrySet()) {
            // capability -> per-test means
            Map<String, List<Double>> perCapability = new TreeMap<>();
            Map<String, Integer> samplesPerCapability = new TreeMap<>();
            for (Aggregate a : modelEntry.getValue().values()) {
                if (a.n() == 0) continue;
                perCapability
                        .computeIfAbsent(a.capability(), k -> new ArrayList<>())
                        .add(a.scoreMean());
                samplesPerCapability.merge(a.capability(), a.n(), Integer::sum);
            }
            Map<String, CategoryScore> byCap = new TreeMap<>();
            for (var e : perCapability.entrySet()) {
                List<Double> values = e.getValue();
                double mean = values.stream()
                        .mapToDouble(Double::doubleValue)
                        .average()
                        .orElse(0);
                byCap.put(
                        e.getKey(),
                        new CategoryScore(mean, values.size(), samplesPerCapability.getOrDefault(e.getKey(), 0)));
            }
            out.put(modelEntry.getKey(), byCap);
        }
        return out;
    }

    /**
     * Weighted mean of the category values, restricted to
     * {@code scenario} when given. Returns {@code null} when no category
     * in scope has data — an honest gap beats a 0% that reads as failure.
     */
    private static @Nullable Double weightedScore(Map<String, CategoryScore> byCapability, @Nullable String scenario) {
        double num = 0;
        double den = 0;
        for (var e : byCapability.entrySet()) {
            if (scenario != null && !inScenario(e.getKey(), scenario)) continue;
            double w = weightFor(e.getKey());
            num += w * e.getValue().value();
            den += w;
        }
        return den <= 0 ? null : num / den;
    }

    private static void appendCategoryScores(StringBuilder sb, Map<String, Map<String, Aggregate>> agg) {
        Map<String, Map<String, CategoryScore>> byModel = categoryScores(agg);
        // Column set: every capability seen, ordered by weight desc then
        // name — the columns that move the total come first.
        Set<String> capSet = new TreeSet<>();
        for (var m : byModel.values()) capSet.addAll(m.keySet());
        List<String> caps = new ArrayList<>(capSet);
        caps.sort(Comparator.comparingDouble((String c) -> -weightFor(c)).thenComparing(Comparator.naturalOrder()));

        sb.append("<h2>Category score (all runs, weighted)</h2>\n");
        sb.append("<p class=\"meta\">Per cell: mean score of that capability's tests, "
                + "each test first averaged over its own runs &mdash; so a capability "
                + "with 13 tests does not outweigh one with 2. "
                + "<b>total</b> is the weighted mean over the categories that have data "
                + "(factor in the column header); <b>cov</b> is how many of the "
                + "categories this model actually ran &mdash; rows measured on less "
                + "than half of them are greyed, because a high total over two "
                + "categories is not a result. Sub-line in a cell is "
                + "<code>tests&times;samples</code>.</p>\n");

        sb.append("<div class=\"scroll-x\">\n<table class=\"summary cat\">\n<thead><tr>");
        sb.append("<th class=\"modelname\">model</th>");
        sb.append("<th class=\"total-col\">total</th>");
        sb.append("<th>chat</th><th>worker</th><th>cov</th>");
        for (String c : caps) {
            sb.append("<th class=\"capcol\"><span>")
                    .append(escape(c))
                    .append("<br><em>&times;")
                    .append(trimWeight(weightFor(c)))
                    .append(weightIsDefaulted(c) ? "?" : "")
                    .append("</em></span></th>");
        }
        sb.append("</tr></thead>\n<tbody>\n");

        // Strongest first — the ranking is the point of this table.
        List<Map.Entry<String, Map<String, CategoryScore>>> rows = new ArrayList<>(byModel.entrySet());
        rows.sort((a, b) -> {
            Double sa = weightedScore(a.getValue(), null);
            Double sb2 = weightedScore(b.getValue(), null);
            return Double.compare(sb2 == null ? -1 : sb2, sa == null ? -1 : sa);
        });

        for (var row : rows) {
            Map<String, CategoryScore> byCap = row.getValue();
            // A model measured on two categories can top the ranking on
            // a total that says nothing about the other ten. The sort
            // stays honest (one rule: total desc) and the row is greyed
            // instead, so thin evidence is visible without inventing a
            // cutoff that silently reorders rows.
            boolean thin = byCap.size() * 2 < caps.size();
            sb.append(thin ? "<tr class=\"thin\">" : "<tr>")
                    .append("<th class=\"modelname\">")
                    .append(escape(row.getKey()))
                    .append("</th>");
            appendPercentCell(sb, weightedScore(byCap, null));
            appendPercentCell(sb, weightedScore(byCap, SCENARIO_CHAT));
            appendPercentCell(sb, weightedScore(byCap, SCENARIO_WORKER));
            sb.append("<td class=\"cov\">")
                    .append(byCap.size())
                    .append("/")
                    .append(caps.size())
                    .append("</td>");
            for (String c : caps) {
                CategoryScore cs = byCap.get(c);
                if (cs == null) {
                    sb.append("<td class=\"empty\">&mdash;</td>");
                    continue;
                }
                appendPercentCell(
                        sb,
                        cs.value(),
                        cs.tests() + "&times;" + cs.samples(),
                        c + ": " + cs.tests() + " tests, " + cs.samples() + " samples");
            }
            sb.append("</tr>\n");
        }
        sb.append("</tbody>\n</table>\n</div>\n");
    }

    private static String trimWeight(double w) {
        String s = String.format("%.1f", w);
        return s.endsWith(".0") ? s.substring(0, s.length() - 2) : s;
    }

    // ─── Latest matrix ──────────────────────────────────────────────────

    private static void appendLatestMatrix(StringBuilder sb, Matrix m) {
        sb.append("<h2>Latest run per test</h2>\n");
        sb.append("<p class=\"meta\">Newest result for each (model, test); the cell is "
                + "shaded by its score, so partial credit is visible. Click for the "
                + "run's .md report.</p>\n");
        sb.append("<div class=\"scroll-x\">\n<table class=\"matrix\">\n<thead>\n");

        // First header row: capability group spans
        sb.append("<tr><th class=\"corner\" rowspan=\"2\">model \\ test</th>");
        String prevCap = null;
        List<String> capOrder = new ArrayList<>();
        Map<String, Integer> capSpan = new LinkedHashMap<>();
        for (String col : m.columns()) {
            String cap = m.capabilityByTest().get(col);
            if (!cap.equals(prevCap)) {
                capOrder.add(cap);
                capSpan.put(cap, 1);
                prevCap = cap;
            } else {
                capSpan.merge(cap, 1, Integer::sum);
            }
        }
        for (String cap : capOrder) {
            sb.append("<th class=\"capgroup\" colspan=\"")
                    .append(capSpan.get(cap))
                    .append("\">")
                    .append(escape(cap))
                    .append("</th>");
        }
        sb.append("</tr>\n");

        // Second header row: test names
        sb.append("<tr>");
        for (String col : m.columns()) {
            sb.append("<th class=\"testname\"><span>").append(escape(col)).append("</span></th>");
        }
        sb.append("</tr>\n</thead>\n<tbody>\n");

        for (Map.Entry<String, Map<String, Cell>> row : m.rowsByModel().entrySet()) {
            sb.append("<tr><th class=\"modelname\">")
                    .append(escape(row.getKey()))
                    .append("</th>");
            for (String col : m.columns()) {
                Cell c = row.getValue().get(col);
                if (c == null) {
                    sb.append("<td class=\"empty\">-</td>");
                    continue;
                }
                TestResult t = c.test();
                String href = c.run().mdFile();
                String title = t.reason() + checkTooltip(t);
                UsageData u = t.usage();
                String stat = u.available()
                        ? formatMs(u.elapsedMs())
                                + "<br>" + formatTokens(u.totalInputTokens())
                                + " &rarr; " + formatTokens(u.tokensOut())
                        : "-";
                // Companion log files live next to the .md with
                // .brain.log / .foot.log suffixes — see
                // BenchmarkExtension.snapshotLogs.
                String brainLog = href.replaceFirst("\\.md$", ".brain.log");
                String footLog = href.replaceFirst("\\.md$", ".foot.log");
                sb.append("<td class=\"pct ")
                        .append(bucketClass(t.effectiveScore()))
                        .append("\">")
                        .append("<a href=\"")
                        .append(escape(href))
                        .append("\" title=\"")
                        .append(escape(title))
                        .append("\">")
                        .append("<span class=\"pct-val\">")
                        .append(String.format("%.0f%%", t.effectiveScore() * 100))
                        .append("</span>")
                        .append("<br><span class=\"stat\">")
                        .append(stat)
                        .append("</span>")
                        .append("</a>")
                        .append("<div class=\"logs\">")
                        .append("<a href=\"")
                        .append(escape(brainLog))
                        .append("\" title=\"brain log\">brain</a> &middot; ")
                        .append("<a href=\"")
                        .append(escape(footLog))
                        .append("\" title=\"foot log\">foot</a>")
                        .append("</div>")
                        .append("</td>");
            }
            sb.append("</tr>\n");
        }
        sb.append("</tbody>\n</table>\n</div>\n");
    }

    /**
     * The sub-checks of a graded sample, appended to the cell's tooltip.
     * Empty for a binary sample — there is nothing behind the number to
     * show, which is exactly the difference the graded model removes.
     */
    private static String checkTooltip(TestResult t) {
        if (t.checks().isEmpty()) return "";
        StringBuilder sb = new StringBuilder("\n");
        for (CheckData c : t.checks()) {
            sb.append('\n')
                    .append(c.dropped() ? "–" : c.earnedFraction() >= 0.999 ? "✓" : "✗")
                    .append(' ')
                    .append(c.name());
            if ("COUNTED".equals(c.kind()) && c.want() > 0) {
                sb.append(" (").append(c.got()).append('/').append(c.want()).append(')');
            } else if (c.skipped()) {
                sb.append(" (skipped)");
            } else if (c.dropped()) {
                sb.append(" (not counted)");
            }
        }
        return sb.toString();
    }

    // ─── Per-model summary (latest run) ─────────────────────────────────

    private static void appendPerModelSummary(StringBuilder sb, Matrix m) {
        sb.append("<h2>Per-model summary (latest run per test)</h2>\n");
        sb.append("<p class=\"meta\">Same three-level maths as the category table, but "
                + "over the latest result per test instead of all runs &mdash; this is "
                + "the snapshot, the table at the top is the trend. "
                + "<b>chat</b> = subset relevant for chat / audio2audio agents "
                + "(arthur, eddie); <b>worker</b> = subset relevant for worker agents "
                + "(ford, marvin, vogon, …). Some capabilities count for both.</p>\n");
        sb.append("<div class=\"scroll-x\">\n<table class=\"summary\">\n");
        sb.append("<thead><tr><th>model</th>"
                + "<th class=\"total-col\">total</th><th>chat</th><th>worker</th>"
                + "<th>tests</th><th>pass</th><th>fail</th><th>missing</th>"
                + "<th>duration</th></tr></thead>\n<tbody>\n");

        record Row(
                String model,
                @Nullable Double total,
                @Nullable Double chat,
                @Nullable Double worker,
                int tests,
                int pass,
                int fail,
                int missing,
                long durationMs) {}
        List<Row> rows = new ArrayList<>();

        for (Map.Entry<String, Map<String, Cell>> row : m.rowsByModel().entrySet()) {
            int pass = 0, fail = 0, missing = 0;
            // capability -> test scores of the latest run
            Map<String, List<Double>> perCapability = new TreeMap<>();
            // De-dup runs by startedAt — every cell of a single test
            // class run shares the same RunReport. Summing per unique
            // run gives the model's total wallclock (boot, judge calls,
            // polling overhead — everything covered).
            Map<String, RunReport> uniqueRuns = new java.util.HashMap<>();
            for (String col : m.columns()) {
                Cell c = row.getValue().get(col);
                if (c == null) {
                    missing++;
                    continue;
                }
                if (c.test().pass()) pass++;
                else fail++;
                uniqueRuns.put(c.run().startedAt(), c.run());
                perCapability
                        .computeIfAbsent(m.capabilityByTest().get(col), k -> new ArrayList<>())
                        .add(c.test().effectiveScore());
            }
            Map<String, CategoryScore> byCap = new TreeMap<>();
            for (var e : perCapability.entrySet()) {
                double mean = e.getValue().stream()
                        .mapToDouble(Double::doubleValue)
                        .average()
                        .orElse(0);
                byCap.put(
                        e.getKey(),
                        new CategoryScore(
                                mean, e.getValue().size(), e.getValue().size()));
            }
            rows.add(new Row(
                    row.getKey(),
                    weightedScore(byCap, null),
                    weightedScore(byCap, SCENARIO_CHAT),
                    weightedScore(byCap, SCENARIO_WORKER),
                    pass + fail,
                    pass,
                    fail,
                    missing,
                    sumRunDurationsMs(uniqueRuns.values())));
        }
        rows.sort((a, b) -> Double.compare(b.total() == null ? -1 : b.total(), a.total() == null ? -1 : a.total()));

        for (Row r : rows) {
            sb.append("<tr><th class=\"modelname\">").append(escape(r.model())).append("</th>");
            appendPercentCell(sb, r.total());
            appendPercentCell(sb, r.chat());
            appendPercentCell(sb, r.worker());
            sb.append("<td>").append(r.tests()).append("</td>");
            sb.append("<td class=\"pass\">").append(r.pass()).append("</td>");
            sb.append("<td class=\"fail\">").append(r.fail()).append("</td>");
            sb.append("<td class=\"empty\">").append(r.missing()).append("</td>");
            sb.append("<td>").append(formatDuration(r.durationMs())).append("</td></tr>\n");
        }
        sb.append("</tbody>\n</table>\n</div>\n");
    }

    // ─── Aggregation across runs ────────────────────────────────────────

    /** Aggregate across all runs: per (model, methodName) collect
     *  pass/fail counts and effectiveScore samples. */
    private static Map<String, Map<String, Aggregate>> aggregateAcrossRuns(List<RunReport> runs) {
        Map<String, Map<String, List<TestResult>>> samples = new TreeMap<>();
        for (RunReport run : runs) {
            for (TestResult t : run.tests()) {
                samples.computeIfAbsent(run.modelSlug(), k -> new TreeMap<>())
                        .computeIfAbsent(t.methodName(), k -> new ArrayList<>())
                        .add(t);
            }
        }
        Map<String, Map<String, Aggregate>> out = new TreeMap<>();
        for (var modelEntry : samples.entrySet()) {
            Map<String, Aggregate> perTest = new TreeMap<>();
            for (var testEntry : modelEntry.getValue().entrySet()) {
                perTest.put(testEntry.getKey(), Aggregate.of(testEntry.getValue()));
            }
            out.put(modelEntry.getKey(), perTest);
        }
        return out;
    }

    private static void appendAggregatedMatrix(
            StringBuilder sb,
            Map<String, Map<String, Aggregate>> agg,
            List<String> columns,
            Map<String, String> capabilityByTest) {
        sb.append("<h2>Aggregated matrix (all runs)</h2>\n");
        sb.append("<p class=\"meta\">Mean score per (model, test) over <em>all</em> runs of "
                + "that combination &mdash; this is the test value the category table is "
                + "built from. Sub-line is <code>n runs</code> and, from two runs on, the "
                + "standard deviation: a high &sigma; means the model is inconsistent "
                + "rather than weak.</p>\n");

        // Reuse the same column layout as the latest-matrix above so
        // visual diffing between "latest" and "aggregated" is easy.
        sb.append("<div class=\"scroll-x\">\n<table class=\"matrix agg\">\n");
        sb.append("<thead>\n");
        String currentCap = null;
        int capSpan = 0;
        StringBuilder capRow = new StringBuilder("<tr><th class=\"corner\"></th>");
        for (String col : columns) {
            String cap = capabilityByTest.get(col);
            if (!cap.equals(currentCap)) {
                if (currentCap != null) {
                    capRow.append("<th class=\"capgroup\" colspan=\"")
                            .append(capSpan)
                            .append("\">")
                            .append(escape(currentCap))
                            .append("</th>");
                }
                currentCap = cap;
                capSpan = 0;
            }
            capSpan++;
        }
        if (currentCap != null) {
            capRow.append("<th class=\"capgroup\" colspan=\"")
                    .append(capSpan)
                    .append("\">")
                    .append(escape(currentCap))
                    .append("</th>");
        }
        sb.append(capRow).append("</tr>\n");
        sb.append("<tr><th class=\"corner\"></th>");
        for (String col : columns) {
            sb.append("<th class=\"testname\"><span>").append(escape(col)).append("</span></th>");
        }
        sb.append("</tr>\n</thead>\n<tbody>\n");

        for (var modelEntry : agg.entrySet()) {
            sb.append("<tr><th class=\"modelname\">")
                    .append(escape(modelEntry.getKey()))
                    .append("</th>");
            for (String col : columns) {
                Aggregate a = modelEntry.getValue().get(col);
                if (a == null || a.n() == 0) {
                    sb.append("<td class=\"empty\">&mdash;</td>");
                    continue;
                }
                String sub = "n=" + a.n() + (a.n() >= 2 ? "<br>&sigma;=" + String.format("%.2f", a.scoreStddev()) : "");
                appendPercentCell(
                        sb,
                        a.scoreMean(),
                        sub,
                        "pass " + a.passCount() + "/" + a.n() + ", mean " + String.format("%.2f", a.scoreMean()));
            }
            sb.append("</tr>\n");
        }
        sb.append("</tbody>\n</table>\n</div>\n");
    }

    private static void appendModelStability(StringBuilder sb, Map<String, Map<String, Aggregate>> agg) {
        sb.append("<h2>Model stability (across runs)</h2>\n");
        sb.append("<p class=\"meta\">Sample-level rollup, kept next to the category table "
                + "on purpose: <em>score</em> here is the flat mean over every "
                + "(test, run) data-point, so comparing it with the weighted total above "
                + "shows how much of a model's number comes from the capabilities it was "
                + "measured on most often. <em>pass-rate</em> is the binary verdict for "
                + "reference. Score &mu; is Winsorized (10% top + bottom trimmed) from "
                + "five samples on; &sigma; is over the raw samples.</p>\n");
        sb.append("<div class=\"scroll-x\">\n<table class=\"summary\">\n");
        sb.append("<thead><tr><th>model</th>"
                + "<th>tests</th><th>samples</th>"
                + "<th>score</th><th>pass-rate</th><th>pass / n</th>"
                + "<th>&mu; trimmed</th><th>&sigma;</th></tr></thead>\n<tbody>\n");

        List<Map.Entry<String, Map<String, Aggregate>>> sorted = new ArrayList<>(agg.entrySet());
        sorted.sort((a, b) -> Double.compare(sampleScoreMean(b.getValue()), sampleScoreMean(a.getValue())));

        for (var modelEntry : sorted) {
            Map<String, Aggregate> perTest = modelEntry.getValue();
            int totalPass = 0, totalN = 0;
            double trimmedSum = 0;
            List<Double> allScoreSamples = new ArrayList<>();
            for (Aggregate a : perTest.values()) {
                totalPass += a.passCount();
                totalN += a.n();
                trimmedSum += a.scoreMeanTrimmed() * a.n();
                allScoreSamples.addAll(a.scoreSamples());
            }
            double passRate = totalN == 0 ? 0 : totalPass / (double) totalN;
            double trimmedMean = totalN == 0 ? 0 : trimmedSum / totalN;

            sb.append("<tr><th class=\"modelname\">")
                    .append(escape(modelEntry.getKey()))
                    .append("</th>");
            sb.append("<td>").append(perTest.size()).append("</td>");
            sb.append("<td>").append(totalN).append("</td>");
            appendPercentCell(sb, sampleScoreMean(perTest));
            appendPercentCell(sb, passRate);
            sb.append("<td>").append(totalPass).append("/").append(totalN).append("</td>");
            sb.append("<td>").append(String.format("%.2f", trimmedMean)).append("</td>");
            sb.append("<td>")
                    .append(String.format("%.2f", stddev(allScoreSamples)))
                    .append("</td>");
            sb.append("</tr>\n");
        }
        sb.append("</tbody>\n</table>\n</div>\n");
    }

    /** Flat mean over every sample — the number the category table
     *  deliberately does NOT use, kept for comparison. */
    private static double sampleScoreMean(Map<String, Aggregate> perTest) {
        double sum = 0;
        int n = 0;
        for (Aggregate a : perTest.values()) {
            for (double v : a.scoreSamples()) {
                sum += v;
                n++;
            }
        }
        return n == 0 ? 0 : sum / n;
    }

    private static double stddev(List<Double> samples) {
        if (samples.size() < 2) return 0;
        double mean =
                samples.stream().mapToDouble(Double::doubleValue).average().orElse(0);
        double sum = 0;
        for (double v : samples) sum += (v - mean) * (v - mean);
        return Math.sqrt(sum / (samples.size() - 1));
    }

    private static void appendRunHistory(StringBuilder sb, List<RunReport> allRuns) {
        sb.append("<h2>Run history</h2>\n");
        // Group runs by modelSlug, then sort each group by startedAt desc.
        Map<String, List<RunReport>> byModel = new TreeMap<>();
        for (RunReport r : allRuns) {
            byModel.computeIfAbsent(r.modelSlug(), k -> new ArrayList<>()).add(r);
        }
        for (List<RunReport> list : byModel.values()) {
            list.sort((a, b) -> b.startedAt().compareTo(a.startedAt()));
        }
        for (var entry : byModel.entrySet()) {
            String model = entry.getKey();
            List<RunReport> runs = entry.getValue();
            String latestStarted = runs.isEmpty() ? "—" : runs.get(0).startedAt();
            sb.append("<details class=\"history\">\n");
            sb.append("<summary>")
                    .append(escape(model))
                    .append(" &mdash; ")
                    .append(runs.size())
                    .append(" run")
                    .append(runs.size() == 1 ? "" : "s")
                    .append(" (latest ")
                    .append(escape(latestStarted))
                    .append(")")
                    .append("</summary>\n");
            sb.append("<div class=\"scroll-x\">\n<table class=\"history\">\n");
            sb.append("<thead><tr><th>started</th><th>class</th><th>score</th>"
                    + "<th>pass</th><th>fail</th><th>duration</th><th>report</th>"
                    + "</tr></thead>\n<tbody>\n");
            for (RunReport run : runs) {
                int p = 0, f = 0;
                double sum = 0;
                for (TestResult t : run.tests()) {
                    if (t.pass()) p++;
                    else f++;
                    sum += t.effectiveScore();
                }
                double mean = run.tests().isEmpty() ? 0 : sum / run.tests().size();
                long durationMs = singleRunDurationMs(run);
                String className = run.tests().isEmpty()
                        ? "—"
                        : shortClassName(run.tests().get(0).className());
                sb.append("<tr>");
                sb.append("<td>").append(escape(run.startedAt())).append("</td>");
                sb.append("<td>").append(escape(className)).append("</td>");
                sb.append("<td class=\"pct ")
                        .append(bucketClass(mean))
                        .append("\">")
                        .append(String.format("%.0f%%", mean * 100))
                        .append("</td>");
                sb.append("<td class=\"pass\">").append(p).append("</td>");
                sb.append("<td class=\"fail\">").append(f).append("</td>");
                sb.append("<td>").append(formatDuration(durationMs)).append("</td>");
                sb.append("<td><a href=\"").append(escape(run.mdFile())).append("\">md</a></td>");
                sb.append("</tr>\n");
            }
            sb.append("</tbody>\n</table>\n</div>\n");
            sb.append("</details>\n");
        }
    }

    private static long singleRunDurationMs(RunReport run) {
        String s = run.startedAt(), e = run.completedAt();
        if (!s.isBlank() && !e.isBlank()) {
            try {
                long ms = java.time.Duration.between(Instant.parse(s), Instant.parse(e))
                        .toMillis();
                if (ms > 0) return ms;
            } catch (RuntimeException ignored) {
                // fall through
            }
        }
        long sum = 0;
        for (TestResult t : run.tests()) sum += t.usage().elapsedMs();
        return sum;
    }

    private static String shortClassName(String fqcn) {
        int dot = fqcn.lastIndexOf('.');
        return dot < 0 ? fqcn : fqcn.substring(dot + 1);
    }

    private static String formatMs(long ms) {
        if (ms < 1000) return ms + "ms";
        return String.format("%.1fs", ms / 1000.0);
    }

    /**
     * Sum of {@code completedAt - startedAt} per run. Falls back to the
     * sum of per-test {@code usage.elapsedMs} when a run has no
     * {@code completedAt} (older reports written before that field was
     * added). The fallback under-counts (no judge / boot overhead) but
     * still gives a meaningful number for legacy data.
     */
    private static long sumRunDurationsMs(java.util.Collection<RunReport> runs) {
        long total = 0;
        for (RunReport run : runs) {
            String startedAt = run.startedAt();
            String completedAt = run.completedAt();
            if (!startedAt.isBlank() && !completedAt.isBlank()) {
                try {
                    long ms = java.time.Duration.between(Instant.parse(startedAt), Instant.parse(completedAt))
                            .toMillis();
                    if (ms > 0) {
                        total += ms;
                        continue;
                    }
                } catch (RuntimeException ignored) {
                    // Fall through to per-test sum.
                }
            }
            for (TestResult t : run.tests()) {
                total += t.usage().elapsedMs();
            }
        }
        return total;
    }

    /** Human-readable wall-clock duration: ms, s, or m:ss. */
    private static String formatDuration(long ms) {
        if (ms <= 0) return "—";
        if (ms < 1000) return ms + "ms";
        if (ms < 60_000) return String.format("%.1fs", ms / 1000.0);
        long totalSec = ms / 1000;
        long min = totalSec / 60;
        long sec = totalSec % 60;
        if (min < 60) return String.format("%d:%02d", min, sec);
        long hr = min / 60;
        long minRem = min % 60;
        return String.format("%d:%02d:%02d", hr, minRem, sec);
    }

    private static String formatTokens(long count) {
        if (count < 1000) return String.valueOf(count);
        if (count < 1_000_000) return String.format("%.1fk", count / 1000.0);
        return String.format("%.2fM", count / 1_000_000.0);
    }

    private static String escape(String s) {
        return s.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;").replace("\"", "&quot;");
    }

    // ─── Data types ─────────────────────────────────────────────────────

    private record RunReport(
            String modelSlug, String startedAt, String completedAt, String mdFile, List<TestResult> tests) {}

    private record TestResult(
            String className,
            String methodName,
            String capability,
            boolean pass,
            @Nullable Double score,
            double effectiveScore,
            String reason,
            String scoreModel,
            List<CheckData> checks,
            UsageData usage) {}

    private record CheckData(
            String name,
            String kind,
            double weight,
            double earned,
            int got,
            int want,
            boolean skipped,
            boolean dropped) {

        double earnedFraction() {
            return weight <= 0 ? 0 : earned / weight;
        }
    }

    private record UsageData(
            boolean available, long roundTrips, long elapsedMs, long tokensIn, long tokensOut, long totalInputTokens) {}

    private record Cell(RunReport run, TestResult test) {}

    private record Matrix(
            List<String> columns, Map<String, String> capabilityByTest, Map<String, Map<String, Cell>> rowsByModel) {}

    /** A capability's value for one model, with the sample base behind
     *  it: {@code tests} feeds the mean, {@code samples} says how much
     *  evidence each of those test values rests on. */
    private record CategoryScore(double value, int tests, int samples) {}

    /**
     * Aggregate stats across N runs of one {@code (model, methodName)}
     * pair. {@link #scoreMean()} is the plain mean and the value the
     * category rollup uses — the two-level averaging already damps
     * outliers, and trimming binary samples distorts more than it
     * fixes. {@link #scoreMeanTrimmed()} keeps the Winsorized variant
     * for the stability table.
     */
    private record Aggregate(
            int passCount,
            int failCount,
            double scoreMean,
            double scoreMeanTrimmed,
            double scoreStddev,
            List<Double> scoreSamples,
            String capability) {

        int n() {
            return passCount + failCount;
        }

        static Aggregate of(List<TestResult> results) {
            int p = 0, f = 0;
            List<Double> scores = new ArrayList<>(results.size());
            String cap = "";
            for (TestResult t : results) {
                if (t.pass()) p++;
                else f++;
                scores.add(t.effectiveScore());
                if (cap.isEmpty()) cap = t.capability();
            }
            double mean =
                    scores.stream().mapToDouble(Double::doubleValue).average().orElse(0);
            return new Aggregate(
                    p,
                    f,
                    mean,
                    trimmedMean(scores),
                    stddevOf(scores),
                    java.util.Collections.unmodifiableList(scores),
                    cap);
        }

        /** 10%-top + 10%-bottom Winsorized mean when n ≥ 5; raw mean
         *  for smaller samples (trimming a 4-sample series throws away
         *  half the signal). */
        private static double trimmedMean(List<Double> samples) {
            if (samples.isEmpty()) return 0;
            if (samples.size() < 5) {
                return samples.stream()
                        .mapToDouble(Double::doubleValue)
                        .average()
                        .orElse(0);
            }
            List<Double> sorted = new ArrayList<>(samples);
            java.util.Collections.sort(sorted);
            int trim = Math.max(1, sorted.size() / 10);
            return sorted.subList(trim, sorted.size() - trim).stream()
                    .mapToDouble(Double::doubleValue)
                    .average()
                    .orElse(0);
        }

        private static double stddevOf(List<Double> samples) {
            if (samples.size() < 2) return 0;
            double mean =
                    samples.stream().mapToDouble(Double::doubleValue).average().orElse(0);
            double sum = 0;
            for (double v : samples) sum += (v - mean) * (v - mean);
            return Math.sqrt(sum / (samples.size() - 1));
        }
    }

    private static final String CSS = """
            /* Suppress trackpad horizontal-swipe back/forward navigation —
               the matrix is wide and a stray scroll otherwise pulls the
               whole page out of view.

               MUST be on `html` alone. Two ways to get this wrong, both
               tried and both broken:

                 - adding `body` to the selector. The viewport takes its
                   overscroll-behavior from ONE element, and which one
                   depends on the overflow propagation below — a
                   body-side rule does not add a second line of defence,
                   it competes for the same slot.
                 - `overflow-x: hidden` on `body`. HTML propagates the
                   BODY's overflow to the viewport whenever the root's
                   overflow is `visible` (the default). That hands the
                   viewport role to body and displaces the rule above,
                   which is precisely how the gesture came back.

               The wide content scrolls inside its own container instead
               (.scroll-x, one per table), so the document never needs a
               horizontal range and body's overflow stays untouched. */
            html { overscroll-behavior-x: none; }
            .scroll-x { overflow-x: auto; overscroll-behavior-x: none; max-width: 100%; }
            body { font-family: -apple-system, BlinkMacSystemFont, "Segoe UI", Roboto, sans-serif; margin: 2rem; color: #222; }

            /* Site identity — mark links back to where this is published. */
            header.site { display: flex; align-items: center; gap: 0.6rem; margin-bottom: 0.25rem; }
            header.site .brand { display: inline-flex; }
            header.site img { display: block; border-radius: 5px; }
            footer.site { margin: 3rem 0 1rem 0; padding-top: 0.9rem; border-top: 1px solid #ddd; color: #666; font-size: 12px; display: flex; align-items: center; gap: 0.5rem; flex-wrap: wrap; }
            footer.site a { display: inline-flex; align-items: center; gap: 0.35rem; color: #2858a8; text-decoration: none; font-weight: 600; }
            footer.site a:hover { text-decoration: underline; }
            footer.site code { background: #f0f0f4; padding: 0 3px; border-radius: 2px; }
            h1 { margin: 0; font-size: 1.5rem; }
            .meta { color: #666; margin-top: 0; max-width: 70rem; line-height: 1.45; }
            .meta code { background: #f0f0f4; padding: 0 2px; border-radius: 2px; }
            table { border-collapse: collapse; margin: 1rem 0; }
            th, td { border: 1px solid #ccc; padding: 0.4rem 0.55rem; vertical-align: middle; }
            th.corner, th.capgroup, th.testname, th.modelname, th.capcol { background: #f4f4f8; }
            th.capgroup { font-weight: 600; text-align: center; color: #555; }
            th.testname { font-family: ui-monospace, SFMono-Regular, Menlo, monospace; font-size: 11px; font-weight: 500; text-align: left; }
            th.testname span { writing-mode: vertical-rl; transform: rotate(180deg); white-space: nowrap; padding: 0.5rem 0; display: inline-block; }
            th.modelname { font-family: ui-monospace, SFMono-Regular, Menlo, monospace; font-size: 12px; text-align: left; white-space: nowrap; }
            th.capcol { font-size: 11px; font-weight: 500; }
            th.capcol span { writing-mode: vertical-rl; transform: rotate(180deg); white-space: nowrap; padding: 0.5rem 0; display: inline-block; text-align: left; }
            th.capcol em { font-style: normal; color: #777; font-size: 10px; }
            td { text-align: center; min-width: 4.5rem; font-size: 11px; }
            td.empty { background: #f8f8f8; color: #aaa; }
            td.cov { font-family: ui-monospace, SFMono-Regular, Menlo, monospace; color: #555; }
            td a { text-decoration: none; color: inherit; display: block; }
            td a:hover { text-decoration: underline; }
            td .stat { color: #444; font-size: 10px; font-family: ui-monospace, SFMono-Regular, Menlo, monospace; }
            td .logs { font-size: 9px; margin-top: 2px; opacity: 0.6; }
            td .logs a { color: inherit; text-decoration: underline; display: inline; }
            td .logs a:hover { opacity: 1; }
            td .pct-val { font-size: 13px; font-weight: 600; font-family: ui-monospace, SFMono-Regular, Menlo, monospace; }
            td .pct-sub { font-size: 9.5px; color: #444; margin-top: 1px; line-height: 1.2; font-family: ui-monospace, SFMono-Regular, Menlo, monospace; }
            table.summary td.pass { background: none; color: #1b6e2c; font-weight: 600; }
            table.summary td.fail { background: none; color: #a3221e; font-weight: 600; }
            table.summary td.empty { background: none; color: #888; }
            table.summary th.total-col, table.matrix th.total-col { background: #ebebf4; }
            table.cat tr.thin th.modelname { color: #999; font-style: italic; }
            table.cat tr.thin td.pct { opacity: 0.5; }
            h2 { margin-top: 2.25rem; }
            details.history { margin: 0.25rem 0; }
            details.history summary { cursor: pointer; padding: 0.4rem 0.6rem; background: #f4f4f8; border: 1px solid #ccc; font-family: ui-monospace, SFMono-Regular, Menlo, monospace; font-size: 12px; }
            details.history[open] summary { background: #ebebf4; }
            table.history { margin: 0 0 1rem 1.5rem; font-size: 11px; }
            table.history td, table.history th { padding: 0.25rem 0.5rem; font-family: ui-monospace, SFMono-Regular, Menlo, monospace; }
            table.history td.pass { background: none; color: #1b6e2c; font-weight: 600; }
            table.history td.fail { background: none; color: #a3221e; font-weight: 600; }
            table.history a { color: #2858a8; text-decoration: none; }
            table.history a:hover { text-decoration: underline; }

            /* Eleven-step scale, red → yellow (50) → green, with 100%
               as its own band. The ramp is perceptual rather than a raw
               hue interpolation: a straight 0→120 hue sweep in HSL puts
               a bright yellow-green at 70%, which reads as "fine" for a
               score that is not. */
            .legend { display: flex; align-items: center; gap: 0; margin: 0.75rem 0 1.5rem 0; flex-wrap: wrap; }
            .legend-label { color: #666; font-size: 11px; margin: 0 0.6rem; }
            .swatch { display: inline-block; min-width: 2.2rem; text-align: center; padding: 0.2rem 0.3rem; font-size: 10px; font-family: ui-monospace, SFMono-Regular, Menlo, monospace; border: 1px solid rgba(0,0,0,0.12); border-right: none; }
            .swatch.p100 { border-right: 1px solid rgba(0,0,0,0.12); }
            td.pct { font-variant-numeric: tabular-nums; }
            .p0   { background: #c9372c; color: #fff; }
            .p1   { background: #dc5a48; color: #fff; }
            .p2   { background: #e97f5c; color: #fff; }
            .p3   { background: #f2a072; color: #33231a; }
            .p4   { background: #f8c088; color: #33231a; }
            .p5   { background: #fadf9b; color: #3a3218; }
            .p6   { background: #e9de96; color: #33351a; }
            .p7   { background: #cfd894; color: #2c3618; }
            .p8   { background: #aecd8f; color: #24350f; }
            .p9   { background: #86bd85; color: #16300f; }
            .p100 { background: #2f9e4f; color: #fff; }
            """;
}
