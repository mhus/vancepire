package de.mhus.vance.benchmark.result;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.OptionalDouble;
import org.jspecify.annotations.Nullable;

/**
 * Outcome of a single benchmark test method. Always carries a {@code pass}
 * verdict and a human-readable reason; the numeric {@code score} is optional
 * — many capability checks are binary ("did the model produce a document of
 * kind diagram?") and a score adds no information beyond {@code pass}.
 *
 * <p>When a test does NOT supply a score, the collector derives it from the
 * verdict: {@code pass=true → 1.0}, {@code pass=false → 0.0}. Tests that
 * want a more nuanced rating (e.g. an LLM-judge content score from 0..1)
 * call {@link #pass(String, double, String)} or
 * {@link #fail(String, double, String)} instead.
 *
 * <p>Instances are immutable. Use the static factory methods. Artifacts is a
 * free-form list of strings the report can render verbatim (model output
 * snippets, generated content paths, tool-call traces, …).
 *
 * <p>{@link #usage()} carries per-test cost/timing. The base factories
 * attach {@link BenchmarkUsage#unavailable()}; tests that measured usage
 * decorate via {@link #withUsage(BenchmarkUsage)}.
 *
 * <p><b>Graded results.</b> {@link #scored(BenchmarkScore)} is the
 * preferred factory for any test that verifies more than one condition:
 * it carries the weighted sub-checks through to the report, so a matrix
 * cell can say "60% — missed: opener" instead of a bare FAIL. The binary
 * factories stay for genuinely single-condition cases. {@link #checks()}
 * is empty for those, which is also what the report reads to tell the
 * two scoring generations apart (see {@code scoreModel} in the JSON).
 */
public final class BenchmarkResult {

    private final boolean pass;
    private final String reason;
    private final OptionalDouble score;
    private final List<String> artifacts;
    private final BenchmarkUsage usage;
    private final List<BenchmarkScore.BenchmarkCheck> checks;

    private BenchmarkResult(
            boolean pass,
            String reason,
            OptionalDouble score,
            List<String> artifacts,
            BenchmarkUsage usage,
            List<BenchmarkScore.BenchmarkCheck> checks) {
        this.pass = pass;
        this.reason = reason;
        this.score = score;
        this.artifacts = List.copyOf(artifacts);
        this.usage = usage;
        this.checks = List.copyOf(checks);
    }

    /**
     * Builds a graded result from a {@link BenchmarkScore}: verdict and
     * score come from the weighted checks, and the checks themselves
     * travel into the report.
     */
    public static BenchmarkResult scored(BenchmarkScore score) {
        return new BenchmarkResult(
                score.pass(),
                score.summary(),
                OptionalDouble.of(score.score()),
                List.of(),
                BenchmarkUsage.unavailable(),
                score.checks());
    }

    /**
     * Graded result with a leading context line — use when the checks
     * alone would not tell a reader <em>which</em> artefact was graded
     * (a path, a fence tag, the tool that fired).
     */
    public static BenchmarkResult scored(BenchmarkScore score, String reason) {
        return new BenchmarkResult(
                score.pass(),
                reason.isBlank() ? score.summary() : reason + " — " + score.summary(),
                OptionalDouble.of(score.score()),
                List.of(),
                BenchmarkUsage.unavailable(),
                score.checks());
    }

    public static BenchmarkResult pass(String reason) {
        return new BenchmarkResult(true, reason, OptionalDouble.empty(),
                List.of(), BenchmarkUsage.unavailable(), List.of());
    }

    public static BenchmarkResult pass(String reason, double score, @Nullable String detail) {
        validateScore(score);
        return new BenchmarkResult(
                true,
                detail == null ? reason : reason + " — " + detail,
                OptionalDouble.of(score),
                List.of(),
                BenchmarkUsage.unavailable(),
                List.of());
    }

    public static BenchmarkResult fail(String reason) {
        return new BenchmarkResult(false, reason, OptionalDouble.empty(),
                List.of(), BenchmarkUsage.unavailable(), List.of());
    }

    public static BenchmarkResult fail(String reason, double score, @Nullable String detail) {
        validateScore(score);
        return new BenchmarkResult(
                false,
                detail == null ? reason : reason + " — " + detail,
                OptionalDouble.of(score),
                List.of(),
                BenchmarkUsage.unavailable(),
                List.of());
    }

    /** Returns a copy with the given artifacts attached for the report. */
    public BenchmarkResult withArtifacts(List<String> additional) {
        List<String> merged = new ArrayList<>(this.artifacts);
        merged.addAll(additional);
        return new BenchmarkResult(pass, reason, score, merged, usage, checks);
    }

    /** Returns a copy with usage numbers attached. */
    public BenchmarkResult withUsage(BenchmarkUsage usage) {
        return new BenchmarkResult(pass, reason, score, artifacts, usage, checks);
    }

    /**
     * Returns a copy marked failed, with {@code note} appended to the
     * reason — for a test that recorded its verdict and then threw.
     *
     * <p>Score, checks, artifacts and usage all survive on purpose.
     * Rebuilding the sample through {@link #fail(String)} would leave it
     * with an empty check list, which marks it {@code v1-binary}; the
     * report keeps one scale per test column and excludes the older
     * generation rather than averaging it in, so the sample would
     * silently drop out of the model's row instead of showing up as the
     * failure it is.
     */
    public BenchmarkResult failedWith(String note) {
        return new BenchmarkResult(
                false, reason + " — " + note, score, artifacts, usage, checks);
    }

    public boolean pass() {
        return pass;
    }

    public String reason() {
        return reason;
    }

    public OptionalDouble score() {
        return score;
    }

    /** Score with the implicit fallback applied: pass=1.0, fail=0.0. */
    public double effectiveScore() {
        if (score.isPresent()) {
            return score.getAsDouble();
        }
        return pass ? 1.0 : 0.0;
    }

    public List<String> artifacts() {
        return Collections.unmodifiableList(artifacts);
    }

    /**
     * The weighted sub-checks behind {@link #score()}, or empty for a
     * binary result. Non-empty marks this sample as graded
     * ({@code scoreModel=v2-graded} in the report).
     */
    public List<BenchmarkScore.BenchmarkCheck> checks() {
        return Collections.unmodifiableList(checks);
    }

    public BenchmarkUsage usage() {
        return usage;
    }

    private static void validateScore(double score) {
        if (!(score >= 0.0 && score <= 1.0)) {
            throw new IllegalArgumentException("score must be in [0.0, 1.0], got " + score);
        }
    }
}
