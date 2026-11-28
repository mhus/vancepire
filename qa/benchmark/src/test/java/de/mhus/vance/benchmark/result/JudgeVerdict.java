package de.mhus.vance.benchmark.result;

/**
 * The part of a judge verdict the scoring layer needs. Declared here,
 * in the {@code result} package, and implemented by
 * {@code judge.LlmJudge.Verdict} — the dependency runs
 * {@code judge → result} like {@code UsageAggregator → BenchmarkUsage}
 * already does. Declaring it the other way round would make the two
 * packages mutually dependent for no gain.
 *
 * <p>{@link #available()} exists because "the judge did not answer" and
 * "the judge scored zero" are different facts, and
 * {@link BenchmarkScore.Builder#judged} treats them differently: an
 * unavailable verdict is dropped from the score, a zero is counted.
 */
public interface JudgeVerdict {

    /** False when the judge call itself failed (network, malformed reply). */
    boolean available();

    /** Graded quality in {@code [0,1]}; meaningless unless {@link #available()}. */
    double score();

    /** One-line rationale, or the failure cause when unavailable. */
    String reason();
}
