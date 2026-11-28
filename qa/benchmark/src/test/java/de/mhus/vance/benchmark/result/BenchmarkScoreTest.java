package de.mhus.vance.benchmark.result;

import static org.assertj.core.api.Assertions.assertThat;

import de.mhus.vance.benchmark.result.BenchmarkScore.BenchmarkCheck;
import de.mhus.vance.benchmark.result.BenchmarkScore.CheckKind;
import org.junit.jupiter.api.Test;

/**
 * The scoring arithmetic every benchmark class now depends on. Worth
 * pinning because the numbers are load-bearing: the weights in each
 * benchmark were chosen so that outcomes which passed under the binary
 * regime still land at or above {@link BenchmarkScore#PASS_THRESHOLD},
 * and a change to the denominator rules here would silently move every
 * one of those boundaries.
 */
class BenchmarkScoreTest {

    private static JudgeVerdict verdict(boolean available, double score) {
        return new JudgeVerdict() {
            @Override
            public boolean available() {
                return available;
            }

            @Override
            public double score() {
                return score;
            }

            @Override
            public String reason() {
                return "test";
            }
        };
    }

    @Test
    void score_allStagesPassed_isOne() {
        BenchmarkScore score = BenchmarkScore.builder()
                .stage("a", 1.0, true)
                .stage("b", 2.0, true)
                .build();

        assertThat(score.score()).isEqualTo(1.0);
        assertThat(score.pass()).isTrue();
    }

    @Test
    void score_failedStage_keepsCreditForTheStagesBeforeIt() {
        // The whole point of the graded model: reaching step two of four
        // is not the same as never starting.
        BenchmarkScore score = BenchmarkScore.builder()
                .stage("turn", 1.0, true)
                .stage("document", 1.0, false)
                .stage("shape", 1.0, true)
                .stage("content", 1.0, true)
                .build();

        assertThat(score.score()).isEqualTo(0.25);
    }

    @Test
    void failedStage_skipsLaterChecksButKeepsTheirWeight() {
        BenchmarkScore score = BenchmarkScore.builder()
                .stage("turn", 1.0, false)
                .stage("document", 3.0, true)
                .build();

        // Not 0/1: stopping early must not shrink the denominator, or an
        // aborted run would outscore a complete one.
        assertThat(score.score()).isEqualTo(0.0);
        assertThat(score.checks()).hasSize(2);
        assertThat(score.checks().get(1).skipped()).isTrue();
        assertThat(score.checks().get(1).weight()).isEqualTo(3.0);
    }

    @Test
    void countedCheck_earnsTheFoundFraction() {
        BenchmarkScore score = BenchmarkScore.builder()
                .counted("elements", 4.0, 3, 4)
                .build();

        assertThat(score.score()).isEqualTo(0.75);
        BenchmarkCheck c = score.checks().get(0);
        assertThat(c.kind()).isEqualTo(CheckKind.COUNTED);
        assertThat(c.got()).isEqualTo(3);
        assertThat(c.want()).isEqualTo(4);
    }

    @Test
    void countedCheck_nothingRequired_isFullyEarned() {
        // A case with no countable elements must not be punished for it.
        BenchmarkScore score = BenchmarkScore.builder()
                .counted("elements", 2.0, 0, 0)
                .build();

        assertThat(score.score()).isEqualTo(1.0);
    }

    @Test
    void countedCheck_moreFoundThanRequired_clampsToFull() {
        BenchmarkScore score = BenchmarkScore.builder()
                .counted("elements", 2.0, 9, 4)
                .build();

        assertThat(score.score()).isEqualTo(1.0);
        assertThat(score.checks().get(0).got()).isEqualTo(4);
    }

    @Test
    void unavailableJudge_leavesTheTotalInsteadOfScoringZero() {
        // A judge outage is not a model failure. Dropping the check keeps
        // the run comparable with one where the judge answered.
        BenchmarkScore score = BenchmarkScore.builder()
                .stage("structure", 4.0, true)
                .judged("quality", 2.0, verdict(false, 0.0))
                .build();

        assertThat(score.score()).isEqualTo(1.0);
        assertThat(score.checks().get(1).dropped()).isTrue();
    }

    @Test
    void availableJudge_scoresZero_isCountedNotDropped() {
        BenchmarkScore score = BenchmarkScore.builder()
                .stage("structure", 4.0, true)
                .judged("quality", 2.0, verdict(true, 0.0))
                .build();

        assertThat(score.score()).isCloseTo(4.0 / 6.0, org.assertj.core.data.Offset.offset(1e-9));
        assertThat(score.checks().get(1).dropped()).isFalse();
    }

    @Test
    void judgeAfterFailedStage_isSkippedWithItsWeightRetained() {
        BenchmarkScore score = BenchmarkScore.builder()
                .stage("structure", 4.0, false)
                .judged("quality", 2.0, verdict(false, 0.0))
                .build();

        // Skipped, NOT dropped — not reaching the judge has to cost the
        // score, otherwise a structurally broken document would score
        // the same as a good one whose judge was unavailable.
        assertThat(score.score()).isEqualTo(0.0);
        assertThat(score.checks().get(1).skipped()).isTrue();
        assertThat(score.checks().get(1).dropped()).isFalse();
    }

    @Test
    void check_doesNotStopTheChain() {
        BenchmarkScore score = BenchmarkScore.builder()
                .check("independent", 1.0, false)
                .check("later", 1.0, true)
                .build();

        assertThat(score.score()).isEqualTo(0.5);
        assertThat(score.checks().get(1).skipped()).isFalse();
    }

    @Test
    void pass_isTheThresholdNotTheAbsenceOfMisses() {
        BenchmarkScore score = BenchmarkScore.builder()
                .stage("main", 4.0, true)
                .counted("extras", 1.0, 0, 3)
                .build();

        assertThat(score.score()).isEqualTo(0.8);
        assertThat(score.pass()).isTrue();
    }

    @Test
    void summary_namesTheMissesNotTheHits() {
        BenchmarkScore score = BenchmarkScore.builder()
                .stage("turn", 1.0, true)
                .counted("elements", 1.0, 1, 4)
                .build();

        assertThat(score.summary())
                .contains("1/2 checks")
                .contains("missed: elements(1/4)");
    }

    @Test
    void summary_skippedCountedCheck_doesNotClaimItFoundNothing() {
        // "elements(skipped)(0/4)" would read as "looked and found none".
        BenchmarkScore score = BenchmarkScore.builder()
                .stage("opener", 1.0, false)
                .counted("elements", 1.0, 0, 4)
                .build();

        assertThat(score.summary())
                .contains("elements(skipped)")
                .doesNotContain("0/4");
    }

    @Test
    void stopped_reportsWhetherLaterWorkIsWorthDoing() {
        BenchmarkScore.Builder builder = BenchmarkScore.builder()
                .stage("turn", 1.0, true);
        assertThat(builder.stopped()).isFalse();

        builder.stage("document", 1.0, false);
        assertThat(builder.stopped()).isTrue();
    }
}
