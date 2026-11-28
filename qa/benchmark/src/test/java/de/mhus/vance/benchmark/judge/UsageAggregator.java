package de.mhus.vance.benchmark.judge;

import de.mhus.vance.benchmark.result.BenchmarkUsage;
import de.mhus.vance.shared.llmtrace.LlmTraceDirection;
import de.mhus.vance.shared.llmtrace.LlmTraceDocument;
import de.mhus.vance.shared.llmtrace.LlmTraceService;
import de.mhus.vance.shared.thinkprocess.ThinkProcessService;
import java.util.Set;
import org.springframework.data.domain.Page;

/**
 * Walks the chat-process tree and aggregates per-call LLM-trace numbers
 * (roundTrips, elapsedMs, tokensIn/Out, cache tokens) into a single
 * {@link BenchmarkUsage} record.
 *
 * <p>Used by the benchmark harness AFTER the model has produced its
 * response — typically called from a test class once the structural
 * verification settles. The traversal goes:
 *
 * <ol>
 *   <li>{@link ThinkProcessService#findDescendantIds} for the root chat-
 *       process — yields the chat-process itself plus every worker any
 *       engine spawned during the turn.</li>
 *   <li>For each id, {@link LlmTraceService#listByProcess} pages through
 *       the {@code OUTPUT}-direction traces (the LLM responses carry the
 *       usage stats) and the accumulator sums them.</li>
 * </ol>
 *
 * <p>Tree-wide aggregation is the right default: a weak model that
 * delegates aggressively would understate its cost if we only counted
 * the chat-process' own calls.
 */
public final class UsageAggregator {

    private final ThinkProcessService thinkProcessService;
    private final LlmTraceService llmTraceService;

    public UsageAggregator(
            ThinkProcessService thinkProcessService,
            LlmTraceService llmTraceService) {
        this.thinkProcessService = thinkProcessService;
        this.llmTraceService = llmTraceService;
    }

    /**
     * Returns usage for the entire process-tree rooted at
     * {@code rootProcessId}. If the root does not exist or has no
     * traces yet, returns {@link BenchmarkUsage#unavailable()}.
     */
    public BenchmarkUsage aggregateTree(String tenantId, String rootProcessId) {
        Set<String> ids = thinkProcessService.findDescendantIds(rootProcessId);
        if (ids.isEmpty()) {
            return BenchmarkUsage.unavailable();
        }
        long roundTrips = 0;
        long elapsedMs = 0;
        long tokensIn = 0;
        long tokensOut = 0;
        long cacheRead = 0;
        long cacheCreation = 0;
        boolean sawAny = false;

        for (String processId : ids) {
            int page = 0;
            while (true) {
                Page<LlmTraceDocument> p = llmTraceService.listByProcess(tenantId, processId, page, 200);
                for (LlmTraceDocument doc : p.getContent()) {
                    if (doc.getDirection() != LlmTraceDirection.OUTPUT) {
                        continue;
                    }
                    sawAny = true;
                    roundTrips++;
                    if (doc.getElapsedMs() != null) {
                        elapsedMs += doc.getElapsedMs();
                    }
                    if (doc.getTokensIn() != null) {
                        tokensIn += doc.getTokensIn();
                    }
                    if (doc.getTokensOut() != null) {
                        tokensOut += doc.getTokensOut();
                    }
                    if (doc.getCacheReadInputTokens() != null) {
                        cacheRead += doc.getCacheReadInputTokens();
                    }
                    if (doc.getCacheCreationInputTokens() != null) {
                        cacheCreation += doc.getCacheCreationInputTokens();
                    }
                }
                if (!p.hasNext()) {
                    break;
                }
                page++;
            }
        }
        if (!sawAny) {
            return BenchmarkUsage.unavailable();
        }
        return BenchmarkUsage.of(
                roundTrips, elapsedMs, tokensIn, tokensOut, cacheRead, cacheCreation);
    }
}
