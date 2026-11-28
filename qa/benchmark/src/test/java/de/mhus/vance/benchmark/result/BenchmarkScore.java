package de.mhus.vance.benchmark.result;

import java.util.ArrayList;
import java.util.List;
import org.jspecify.annotations.Nullable;

/**
 * A graded verdict built from weighted sub-checks — the replacement for
 * the binary {@code pass}/{@code fail} pair on tests that verify more
 * than one thing.
 *
 * <p><b>Why.</b> Almost every benchmark case checks a chain of
 * conditions and returns on the first miss: the turn completed, the
 * document exists at the requested path, it carries the right kind, the
 * body parses, the required elements are present. Collapsing that chain
 * into one boolean throws the interesting part away — a model that
 * writes a correct document at the right path but names one node wrong
 * scored exactly the same 0.0 as a model that did nothing at all. Over
 * 68 cases the matrix became a wall of red and green cells with almost
 * nothing in between (measured: 780 samples at 1.0, 298 at 0.0, 95
 * anywhere else), which is unusable for comparing two models.
 *
 * <p><b>The four primitives</b>, in decreasing order of how much they
 * should carry:
 *
 * <ul>
 *   <li>{@link Builder#stage} — a step in a <em>sequential</em> chain.
 *       Earns its weight when passed. The first failing stage stops the
 *       chain: every later check is recorded as {@code skipped} and
 *       earns nothing, but still counts against the total. This is the
 *       early-return chain, expressed so the steps that DID succeed keep
 *       their credit.</li>
 *   <li>{@link Builder#check} — an independent boolean. Does not stop
 *       the chain.</li>
 *   <li>{@link Builder#counted} — {@code got} of {@code want} required
 *       elements found. Earns {@code weight * got/want}. This is where
 *       "how far did it get" actually comes from: the prompts name
 *       concrete elements (four data points, five timeline entries, four
 *       nodes and four edges) and counting them needs no judge.</li>
 *   <li>{@link Builder#judged} — a {@link JudgeVerdict}, weighted.
 *       Earns {@code weight * verdict.score()}. <b>An unavailable judge
 *       is dropped from the total entirely</b> rather than scored 0 — a
 *       judge outage must not read as a model failure, which is the
 *       behaviour the hand-rolled predecessors had.</li>
 * </ul>
 *
 * <p><b>Score</b> is {@code earned / declared}, where {@code declared}
 * sums the weights of every check except dropped ones. Skipped checks
 * are in the denominator on purpose: stopping early must not round up
 * to a perfect score.
 *
 * <p><b>Pass</b> is {@code score >= }{@value #PASS_THRESHOLD}. Test
 * classes are expected to choose weights so the outcomes that passed
 * under the binary regime still land at or above that line — {@code
 * pass} feeds the run-history table and a silent redefinition would
 * make old and new rows incomparable. The graded {@code score} is what
 * the matrix and the weighted category rollups use.
 *
 * <p>Instances are immutable; build via {@link #builder()}.
 */
public final class BenchmarkScore {

    /** A {@link #score()} at or above this counts as {@link #pass()}. */
    public static final double PASS_THRESHOLD = 0.8;

    private final double score;
    private final List<BenchmarkCheck> checks;

    private BenchmarkScore(double score, List<BenchmarkCheck> checks) {
        this.score = score;
        this.checks = List.copyOf(checks);
    }

    public static Builder builder() {
        return new Builder();
    }

    public double score() {
        return score;
    }

    public boolean pass() {
        return score >= PASS_THRESHOLD;
    }

    public List<BenchmarkCheck> checks() {
        return checks;
    }

    /**
     * One-line summary of the checks for the report's reason column:
     * {@code "3/5 checks · missed: kind-correct, opener"}. Names the
     * misses rather than the hits — a reader scanning the matrix wants
     * to know what broke, and the hits are implied by the score.
     */
    public String summary() {
        int full = 0;
        int counted = 0;
        List<String> missed = new ArrayList<>();
        for (BenchmarkCheck c : checks) {
            if (c.dropped()) continue;
            counted++;
            if (c.earnedFraction() >= 0.999) {
                full++;
            } else {
                // Mutually exclusive: a skipped counted check never ran,
                // so its 0-of-n would read as "found nothing" instead of
                // "never looked".
                missed.add(c.name() + (c.skipped()
                        ? "(skipped)"
                        : c.kind() == CheckKind.COUNTED
                                ? "(" + c.got() + "/" + c.want() + ")"
                                : ""));
            }
        }
        StringBuilder sb = new StringBuilder();
        sb.append(String.format("%.0f%%", score * 100))
                .append(" — ").append(full).append('/').append(counted).append(" checks");
        if (!missed.isEmpty()) {
            sb.append(" · missed: ").append(String.join(", ", missed));
        }
        return sb.toString();
    }

    /** What kind of evidence a check carries. Kept in the report so a
     *  reader can tell a counted partial from a judge opinion. */
    public enum CheckKind {
        STAGE,
        CHECK,
        COUNTED,
        JUDGED
    }

    /**
     * One graded sub-check.
     *
     * @param earned  weight actually earned (0..weight)
     * @param got     elements found — {@link CheckKind#COUNTED} only, else 0
     * @param want    elements required — {@link CheckKind#COUNTED} only, else 0
     * @param skipped the chain stopped before this check ran
     * @param dropped excluded from the score entirely (unavailable judge)
     */
    public record BenchmarkCheck(
            String name,
            CheckKind kind,
            double weight,
            double earned,
            int got,
            int want,
            boolean skipped,
            boolean dropped,
            String detail) {

        public double earnedFraction() {
            return weight <= 0 ? 0 : earned / weight;
        }
    }

    /** Accumulates checks; see the class javadoc for the semantics. */
    public static final class Builder {

        private final List<BenchmarkCheck> checks = new ArrayList<>();
        private boolean chainStopped;

        private Builder() {}

        /**
         * A step in the sequential chain. The first failing stage stops
         * every later check.
         */
        public Builder stage(String name, double weight, boolean ok) {
            return stage(name, weight, ok, "");
        }

        public Builder stage(String name, double weight, boolean ok, String detail) {
            if (chainStopped) {
                return skipped(name, CheckKind.STAGE, weight, "chain stopped earlier");
            }
            if (!ok) {
                chainStopped = true;
            }
            checks.add(new BenchmarkCheck(name, CheckKind.STAGE, weight,
                    ok ? weight : 0.0, 0, 0, false, false, detail));
            return this;
        }

        /** An independent boolean — never stops the chain. */
        public Builder check(String name, double weight, boolean ok) {
            return check(name, weight, ok, "");
        }

        public Builder check(String name, double weight, boolean ok, String detail) {
            if (chainStopped) {
                return skipped(name, CheckKind.CHECK, weight, "chain stopped earlier");
            }
            checks.add(new BenchmarkCheck(name, CheckKind.CHECK, weight,
                    ok ? weight : 0.0, 0, 0, false, false, detail));
            return this;
        }

        /**
         * {@code got} of {@code want} required elements were found.
         * A {@code want} of zero declares nothing to find and is
         * recorded as fully earned — a case with no countable elements
         * must not be punished for it.
         */
        public Builder counted(String name, double weight, int got, int want) {
            return counted(name, weight, got, want, "");
        }

        public Builder counted(String name, double weight, int got, int want, String detail) {
            if (chainStopped) {
                return skipped(name, CheckKind.COUNTED, weight, "chain stopped earlier");
            }
            int clamped = Math.max(0, Math.min(got, want));
            double earned = want <= 0 ? weight : weight * clamped / (double) want;
            checks.add(new BenchmarkCheck(name, CheckKind.COUNTED, weight,
                    earned, clamped, want, false, false, detail));
            return this;
        }

        /**
         * A judge verdict. An unavailable judge drops the check from the
         * score instead of scoring it zero — the run says nothing about
         * the model in that case.
         */
        public Builder judged(String name, double weight, JudgeVerdict verdict) {
            if (chainStopped) {
                return skipped(name, CheckKind.JUDGED, weight, "chain stopped earlier");
            }
            if (!verdict.available()) {
                checks.add(new BenchmarkCheck(name, CheckKind.JUDGED, weight,
                        0.0, 0, 0, false, true,
                        "judge unavailable: " + verdict.reason()));
                return this;
            }
            checks.add(new BenchmarkCheck(name, CheckKind.JUDGED, weight,
                    weight * verdict.score(), 0, 0, false, false, verdict.reason()));
            return this;
        }

        /** True once a {@link #stage} has failed — lets a caller skip
         *  expensive work (a judge call) it would only record as
         *  skipped anyway. */
        public boolean stopped() {
            return chainStopped;
        }

        private Builder skipped(String name, CheckKind kind, double weight, String detail) {
            checks.add(new BenchmarkCheck(name, kind, weight,
                    0.0, 0, 0, true, false, detail));
            return this;
        }

        public BenchmarkScore build() {
            double declared = 0;
            double earned = 0;
            for (BenchmarkCheck c : checks) {
                if (c.dropped()) continue;
                declared += c.weight();
                earned += c.earned();
            }
            double score = declared <= 0 ? 0.0 : earned / declared;
            // Clamp: a rounding artefact must never leave [0,1] — the
            // report renders this as a percentage and BenchmarkResult
            // validates the range.
            score = Math.max(0.0, Math.min(1.0, score));
            return new BenchmarkScore(score, checks);
        }
    }
}
