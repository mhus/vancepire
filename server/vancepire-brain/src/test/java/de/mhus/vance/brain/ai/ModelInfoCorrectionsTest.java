package de.mhus.vance.brain.ai;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.Set;
import org.junit.jupiter.api.Test;

class ModelInfoCorrectionsTest {

    @Test
    void zeroIsKept() {
        assertThat(corrections(0)).isZero();
    }

    @Test
    void negativeMeansNotSet() {
        assertThat(corrections(-1)).isEqualTo(ModelInfo.DEFAULT_ACTION_LOOP_CORRECTIONS);
    }

    private static int corrections(int configured) {
        return new ModelInfo(
                        "p",
                        "m",
                        8192,
                        4096,
                        ModelSize.LARGE,
                        Set.of(),
                        ModelInfo.DEFAULT_TIMEOUT_SECONDS,
                        configured,
                        false,
                        null,
                        null,
                        OutputTokenParam.MAX_TOKENS,
                        Set.of(),
                        null)
                .actionLoopCorrections();
    }
}
