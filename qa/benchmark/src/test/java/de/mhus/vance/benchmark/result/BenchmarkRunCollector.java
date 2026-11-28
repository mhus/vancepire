package de.mhus.vance.benchmark.result;

import de.mhus.vance.benchmark.AbstractBenchmark;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.OptionalDouble;
import java.util.TreeMap;
import org.jspecify.annotations.Nullable;
import tools.jackson.databind.SerializationFeature;
import tools.jackson.databind.json.JsonMapper;

/**
 * Per-JVM collector that accumulates {@link BenchmarkResult}s during a test
 * run and writes a markdown + json report at JVM shutdown. Each JVM is one
 * test class (surefire {@code reuseForks=false}), so one report file is one
 * benchmark class' worth of results - by design.
 *
 * <p>The file slug is {@code <provider>-<model>-<class>-<timestamp>} so a
 * full {@code scripts/qa.sh benchmark} run produces one file per benchmark class
 * with stable, diffable filenames per (model, class) pair across runs.
 *
 * <p>Model identification: the collector reads {@code ai.default.provider}
 * and {@code ai.default.model} from the boot environment via system
 * properties set by the test harness, falling back to {@code "unknown"} if
 * neither is available. Tenants of the benchmark module configure these at
 * brain-boot time via the standard settings mechanism.
 */
public final class BenchmarkRunCollector {

    private static final DateTimeFormatter STAMP =
            DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss").withZone(ZoneOffset.UTC);

    /**
     * Keyed by {@code "<className>::<methodName>"}. {@link TreeMap} so the
     * markdown table reads in a stable, alphabetical order regardless of
     * JUnit's method-discovery order.
     */
    private final Map<String, Entry> entries = new TreeMap<>();

    private final Instant startedAt = Instant.now();
    private @Nullable Path resultsDir;
    private @Nullable String modelSlug;
    private @Nullable String lastSlug;

    public synchronized void record(String className, String methodName, String capability, BenchmarkResult result) {
        String key = className + "::" + methodName;
        entries.put(key, new Entry(className, methodName, capability, result));
    }

    public synchronized void setResultsDir(Path dir) {
        this.resultsDir = dir;
    }

    public synchronized void setModelSlug(String slug) {
        this.modelSlug = slug;
    }

    /**
     * Writes the markdown + json report. Called by the extension's
     * {@code afterAll} hook so the file is on disk before the JVM exits;
     * a second call is a no-op if no entries were collected since.
     */
    public synchronized void writeReport() {
        if (entries.isEmpty()) {
            return;
        }
        Path dir = resolveResultsDir();
        try {
            Files.createDirectories(dir);
        } catch (IOException e) {
            throw new UncheckedIOException("could not create benchmark results dir " + dir, e);
        }
        String slug = slugForRun();
        this.lastSlug = slug;
        Path md = dir.resolve(slug + ".md");
        Path json = dir.resolve(slug + ".json");
        try {
            Files.writeString(md, renderMarkdown(), StandardCharsets.UTF_8);
            Files.writeString(json, renderJson(), StandardCharsets.UTF_8);
        } catch (IOException e) {
            throw new UncheckedIOException("could not write benchmark report " + slug, e);
        }
        // Drop the entries so a re-invocation of writeReport() from a second
        // afterAll path is idempotent.
        entries.clear();
    }

    /**
     * Public read of the configured results directory. Used by
     * {@link SummaryReportBuilder} to find sibling JSON reports for
     * the cross-run HTML matrix.
     */
    public synchronized Path resolvedResultsDir() {
        return resolveResultsDir();
    }

    /**
     * Returns the file-name slug used for the most recent
     * {@link #writeReport()} call ({@code <model>-<class>-<timestamp>}),
     * or {@code null} when no report has been written yet. Used by
     * {@link BenchmarkExtension} to drop brain.log + foot.log next to
     * the report files with matching names.
     */
    public synchronized @Nullable String lastSlug() {
        return lastSlug;
    }

    private Path resolveResultsDir() {
        if (resultsDir != null) {
            return resultsDir;
        }
        String configured = System.getProperty("vance.benchmark.results-dir");
        if (configured == null || configured.isBlank()) {
            return Path.of("results").toAbsolutePath();
        }
        return Path.of(configured).toAbsolutePath();
    }

    private String slugForRun() {
        String model = modelSlug != null ? modelSlug : detectModelSlug();
        String classSlug = entries.values().iterator().next().className();
        // Strip package prefix - only the simple class name matters in the
        // file slug. Keeps filenames short.
        int dot = classSlug.lastIndexOf('.');
        if (dot >= 0) {
            classSlug = classSlug.substring(dot + 1);
        }
        return model + "-" + classSlug + "-" + STAMP.format(startedAt);
    }

    private String detectModelSlug() {
        // Explicit identity override (env VANCE_BENCHMARK_MODEL, propagated
        // as a system property by AbstractBenchmark). Named model routes
        // hide the actual model behind gateway aliases — a run through
        // 'my-gateway/coding-pro' must not file its results
        // under the gateway name, because the comparison matrix is about
        // model capability, not about infrastructure. Set it to the
        // model that actually answers (e.g. 'glm-5.3-nvfp4').
        String override = System.getProperty("vance.benchmark.model", "");
        String base;
        if (!override.isBlank()) {
            base = override.trim().toLowerCase().replaceAll("[^a-z0-9._-]+", "-");
        } else {
            String provider = System.getProperty("ai.default.provider", "");
            String model = System.getProperty("ai.default.model", "");
            if (provider.isBlank() && model.isBlank()) {
                return "unknown";
            }
            String slug = (provider.isBlank() ? "unknown" : provider) + "-" + (model.isBlank() ? "unknown" : model);
            base = slug.toLowerCase().replaceAll("[^a-z0-9._-]+", "-");
        }
        // Tag the slug with an optional variant — used to keep runs of
        // the same base model with a LoRA / adapter loaded (e.g.
        // tuning-v10) separate from the bare baseline in the matrix.
        // Joined with a double-underscore so it's visually distinct
        // from the dashes inside the model name.
        String variant = variantTag();
        if (variant != null) {
            base = base + "__" + variant;
        }
        return base;
    }

    /**
     * The runtime knobs that were in force for this run, or an empty map
     * when everything ran on the class defaults.
     *
     * <p>Recorded because they change what a result <em>means</em>: a
     * benchmark that polled 300s for a document is not comparable with one
     * that polled 30s, and the archive holds both side by side. The model
     * slug and the variant tag already travel with the run; a timeout
     * silently did not, which made two rows in the same matrix look like the
     * same experiment.
     *
     * <p>Read from the environment rather than from the resolved {@link
     * java.time.Duration}s: the class defaults live in the benchmark
     * classes and only the ones actually loaded in this JVM would be
     * visible here. But the raw string is not what ran — it is filtered
     * through {@link AbstractBenchmark#acceptedOverrideSeconds}, so a typo
     * or a non-positive value is recorded as what it was: nothing. A run
     * that fell back to the class defaults must not carry a knob claiming
     * otherwise.
     *
     * <p>{@code waitBudgetMinS} is named for what the override does — the
     * budget can only be raised, never lowered, and the class defaults
     * differ by a factor of four. Calling it {@code waitBudgetS} would
     * assert one effective value for a run that had several.
     */
    private static Map<String, Object> runKnobs() {
        Map<String, Object> knobs = new LinkedHashMap<>();
        putKnob(knobs, "chatTimeoutS", "VANCE_BENCHMARK_CHAT_TIMEOUT_S", "vance.benchmark.chat-timeout-s");
        putKnob(knobs, "waitBudgetMinS", "VANCE_BENCHMARK_WAIT_BUDGET_S", "vance.benchmark.wait-budget-s");
        return knobs;
    }

    private static void putKnob(Map<String, Object> knobs, String key, String envName, String propName) {
        Long accepted = AbstractBenchmark.acceptedOverrideSeconds(envName, propName);
        if (accepted != null) {
            knobs.put(key, accepted);
        }
    }

    /**
     * {@code "v2-graded"} as soon as any test in this run carried
     * weighted sub-checks, else {@code "v1-binary"}.
     *
     * <p>Any, not all, on purpose: a class is converted as a unit, and
     * during a conversion a run with one graded case is already on the
     * new scale for that case. The report decides per test column
     * anyway — this field is the human-readable header.
     */
    private String scoreModel() {
        for (Entry e : entries.values()) {
            if (!e.result().checks().isEmpty()) {
                return "v2-graded";
            }
        }
        return "v1-binary";
    }

    /** Returns the normalised {@code VANCE_BENCHMARK_VARIANT} value or
     *  {@code null} when the env var is unset / blank. */
    static @Nullable String variantTag() {
        String env = System.getenv("VANCE_BENCHMARK_VARIANT");
        if (env == null || env.isBlank()) return null;
        return env.toLowerCase().replaceAll("[^a-z0-9._-]+", "-");
    }

    private String renderMarkdown() {
        List<Entry> rows = new ArrayList<>(entries.values());
        rows.sort(Comparator.comparing(Entry::capability)
                .thenComparing(Entry::className)
                .thenComparing(Entry::methodName));

        int total = rows.size();
        long passed = rows.stream().filter(e -> e.result().pass()).count();
        double avg = rows.stream()
                .mapToDouble(e -> e.result().effectiveScore())
                .average()
                .orElse(0.0);

        long sumElapsed = 0;
        long sumIn = 0;
        long sumOut = 0;
        long sumCacheRead = 0;
        long sumCacheCreation = 0;
        long sumRoundTrips = 0;
        for (Entry e : rows) {
            BenchmarkUsage u = e.result().usage();
            if (!u.available()) continue;
            sumElapsed += u.elapsedMs();
            sumIn += u.tokensIn();
            sumOut += u.tokensOut();
            sumCacheRead += u.cacheReadTokens();
            sumCacheCreation += u.cacheCreationTokens();
            sumRoundTrips += u.roundTrips();
        }

        StringBuilder sb = new StringBuilder();
        sb.append("# Vance Benchmark - ").append(slugForRun()).append("\n\n");
        sb.append("- **Started:** ").append(startedAt).append("\n");
        String judgeSlug = System.getProperty("vance.benchmark.judge.slug", "");
        if (!judgeSlug.isBlank()) {
            sb.append("- **Judge:** ").append(judgeSlug).append("\n");
        }
        Map<String, Object> knobs = runKnobs();
        if (!knobs.isEmpty()) {
            sb.append("- **Knobs:** ").append(knobs).append("\n");
        }
        sb.append("- **Score model:** ").append(scoreModel()).append("\n");
        sb.append("- **Total tests:** ").append(total).append("\n");
        sb.append("- **Passed:** ")
                .append(passed)
                .append(" / ")
                .append(total)
                .append(" (")
                .append(String.format("%.0f%%", 100.0 * passed / total))
                .append(")\n");
        sb.append("- **Average score:** ").append(String.format("%.3f", avg)).append("\n");
        sb.append("- **Total LLM time:** ").append(formatMs(sumElapsed)).append("\n");
        sb.append("- **Total tokens (in / out):** ")
                .append(formatTokens(sumIn + sumCacheRead + sumCacheCreation))
                .append(" / ")
                .append(formatTokens(sumOut))
                .append(" (")
                .append(sumRoundTrips)
                .append(" round-trips)\n");
        if (sumCacheRead > 0 || sumCacheCreation > 0) {
            sb.append("- **Cache (read / write):** ")
                    .append(formatTokens(sumCacheRead))
                    .append(" / ")
                    .append(formatTokens(sumCacheCreation))
                    .append("\n");
        }
        sb.append("\n");

        String currentCapability = "";
        for (Entry e : rows) {
            if (!e.capability().equals(currentCapability)) {
                currentCapability = e.capability();
                sb.append("\n## ").append(currentCapability).append("\n\n");
                sb.append("| Test | Pass | Score | Time | In | Out | Calls | Reason |\n");
                sb.append("|------|------|-------|------|----|-----|-------|--------|\n");
            }
            BenchmarkResult r = e.result();
            BenchmarkUsage u = r.usage();
            sb.append("| `").append(e.methodName()).append("` ");
            sb.append("| ").append(r.pass() ? "OK" : "FAIL").append(" ");
            // Score column always carries a number — explicit when the
            // test supplied one, otherwise the effective pass=1.0 /
            // fail=0.0 fallback. Showing "-" was misleading because the
            // collector still uses effectiveScore for the suite average
            // at the top of the file.
            sb.append("| ").append(String.format("%.2f", r.effectiveScore()));
            if (u.available()) {
                sb.append(" | ").append(formatMs(u.elapsedMs()));
                sb.append(" | ").append(formatTokens(u.totalInputTokens()));
                sb.append(" | ").append(formatTokens(u.tokensOut()));
                sb.append(" | ").append(u.roundTrips());
            } else {
                sb.append(" | - | - | - | -");
            }
            sb.append(" | ").append(escapeCell(r.reason())).append(" |\n");
            if (!r.checks().isEmpty()) {
                sb.append("\n<details><summary>checks</summary>\n\n");
                sb.append("| Check | Kind | Earned | Weight | Note |\n");
                sb.append("|-------|------|--------|--------|------|\n");
                for (BenchmarkScore.BenchmarkCheck c : r.checks()) {
                    String earned = c.dropped()
                            ? "dropped"
                            : c.skipped()
                                    ? "skipped"
                                    : c.kind() == BenchmarkScore.CheckKind.COUNTED
                                            ? c.got() + "/" + c.want()
                                            : String.format("%.2f", c.earned());
                    sb.append("| `").append(c.name()).append("` ");
                    sb.append("| ").append(c.kind().name().toLowerCase()).append(" ");
                    sb.append("| ").append(earned).append(" ");
                    sb.append("| ").append(String.format("%.2f", c.weight())).append(" ");
                    sb.append("| ").append(escapeCell(c.detail())).append(" |\n");
                }
                sb.append("\n</details>\n\n");
            }
            if (!r.artifacts().isEmpty()) {
                sb.append("\n<details><summary>artifacts</summary>\n\n```\n");
                for (String a : r.artifacts()) {
                    sb.append(a).append("\n");
                }
                sb.append("```\n\n</details>\n\n");
            }
        }
        return sb.toString();
    }

    private static String formatMs(long ms) {
        if (ms < 1000) return ms + "ms";
        return String.format("%.1fs", ms / 1000.0);
    }

    private static String formatTokens(long count) {
        if (count < 1000) return String.valueOf(count);
        if (count < 1_000_000) return String.format("%.1fk", count / 1000.0);
        return String.format("%.2fM", count / 1_000_000.0);
    }

    private String renderJson() {
        Map<String, Object> root = new LinkedHashMap<>();
        root.put("startedAt", startedAt.toString());
        // completedAt is the wallclock moment writeReport() is fired —
        // close enough to "test class finished" for the per-model
        // duration roll-up in SummaryReportBuilder. Captured here so a
        // re-invocation (second writeReport call after late results)
        // overwrites with the latest finish.
        root.put("completedAt", Instant.now().toString());
        root.put("modelSlug", modelSlug != null ? modelSlug : detectModelSlug());
        // Which scoring generation produced this file. A binary 0.0 and a
        // graded 0.6 are not measurements of the same thing, so the report
        // must not average them into one column; it keys off this field
        // (and the per-test `checks` array) to keep the scales apart
        // instead of silently mixing them.
        root.put("scoreModel", scoreModel());
        // Variant tag — empty / absent when no adapter or test-config
        // dimension separates this run from the bare baseline. Carried
        // alongside modelSlug so the index renderer can show it as a
        // sub-label without re-splitting the slug.
        String variant = variantTag();
        if (variant != null) {
            root.put("variant", variant);
        }
        String judgeSlug = System.getProperty("vance.benchmark.judge.slug", "");
        if (!judgeSlug.isBlank()) {
            root.put("judgeSlug", judgeSlug);
        }
        Map<String, Object> knobs = runKnobs();
        if (!knobs.isEmpty()) {
            root.put("knobs", knobs);
        }
        List<Map<String, Object>> testList = new ArrayList<>();
        for (Entry e : entries.values()) {
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("className", e.className());
            row.put("methodName", e.methodName());
            row.put("capability", e.capability());
            row.put("pass", e.result().pass());
            OptionalDouble s = e.result().score();
            row.put("score", s.isPresent() ? s.getAsDouble() : null);
            row.put("effectiveScore", e.result().effectiveScore());
            row.put("reason", e.result().reason());
            row.put("artifacts", e.result().artifacts());
            // Empty for a binary result — the report reads the presence
            // of this array as "this sample is graded".
            List<Map<String, Object>> checkList = new ArrayList<>();
            for (BenchmarkScore.BenchmarkCheck c : e.result().checks()) {
                Map<String, Object> cm = new LinkedHashMap<>();
                cm.put("name", c.name());
                cm.put("kind", c.kind().name());
                cm.put("weight", c.weight());
                cm.put("earned", c.earned());
                if (c.kind() == BenchmarkScore.CheckKind.COUNTED) {
                    cm.put("got", c.got());
                    cm.put("want", c.want());
                }
                if (c.skipped()) cm.put("skipped", true);
                if (c.dropped()) cm.put("dropped", true);
                if (!c.detail().isBlank()) cm.put("detail", c.detail());
                checkList.add(cm);
            }
            row.put("checks", checkList);
            BenchmarkUsage u = e.result().usage();
            Map<String, Object> usageMap = new LinkedHashMap<>();
            usageMap.put("available", u.available());
            usageMap.put("roundTrips", u.roundTrips());
            usageMap.put("elapsedMs", u.elapsedMs());
            usageMap.put("tokensIn", u.tokensIn());
            usageMap.put("tokensOut", u.tokensOut());
            usageMap.put("cacheReadTokens", u.cacheReadTokens());
            usageMap.put("cacheCreationTokens", u.cacheCreationTokens());
            usageMap.put("totalInputTokens", u.totalInputTokens());
            row.put("usage", usageMap);
            testList.add(row);
        }
        root.put("tests", testList);
        try {
            return JsonMapper.builder()
                    .enable(SerializationFeature.INDENT_OUTPUT)
                    .build()
                    .writeValueAsString(root);
        } catch (Exception e) {
            throw new IllegalStateException("benchmark json serialisation failed", e);
        }
    }

    private static String escapeCell(String raw) {
        return raw.replace("|", "\\|").replace("\n", " ");
    }

    private record Entry(String className, String methodName, String capability, BenchmarkResult result) {}
}
