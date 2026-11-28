package de.mhus.vance.benchmark.result;

/**
 * Performance and cost numbers for a single benchmark case. All fields are
 * "best-effort" — a benchmark that cannot determine usage (e.g. because no
 * trace records exist yet) attaches {@link #unavailable()} and the report
 * renders dashes for the columns.
 *
 * <p>{@code elapsedMs} is the sum of {@code LlmTraceDocument.elapsedMs}
 * over every LLM call in the chat-process tree (chat + spawned workers).
 * It is the pure model-thinking time, not wall-clock — wall-clock would
 * include polling intervals and harness overhead and would not be
 * comparable across runs.
 *
 * <p>{@code roundTrips} counts how many LLM calls the model needed —
 * a strong signal beyond raw tokens (a weak model may use few tokens
 * per call but rack up many tool-use turns).
 */
public record BenchmarkUsage(
        boolean available,
        long roundTrips,
        long elapsedMs,
        long tokensIn,
        long tokensOut,
        long cacheReadTokens,
        long cacheCreationTokens) {

    public static BenchmarkUsage unavailable() {
        return new BenchmarkUsage(false, 0, 0, 0, 0, 0, 0);
    }

    public static BenchmarkUsage of(
            long roundTrips,
            long elapsedMs,
            long tokensIn,
            long tokensOut,
            long cacheReadTokens,
            long cacheCreationTokens) {
        return new BenchmarkUsage(
                true, roundTrips, elapsedMs, tokensIn, tokensOut,
                cacheReadTokens, cacheCreationTokens);
    }

    /** Total input billed (fresh + cache-creation + cache-read). */
    public long totalInputTokens() {
        return tokensIn + cacheCreationTokens + cacheReadTokens;
    }
}
