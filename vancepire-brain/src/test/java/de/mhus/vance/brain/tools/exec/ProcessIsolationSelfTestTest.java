package de.mhus.vance.brain.tools.exec;

import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.nio.file.Path;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * {@link ProcessIsolationSelfTest}: a wrapper that cannot start {@code true} aborts
 * the start with {@code mode=off} and only warns with {@code local}. {@code false}
 * as the "wrapper" fails every child; {@code env} passes it through.
 */
class ProcessIsolationSelfTestTest {

    @TempDir
    Path homesRoot;

    private ExecProperties props;
    private ProcessIsolationSelfTest selfTest;

    @BeforeEach
    void setUp() {
        props = new ExecProperties();
        props.getIsolation().setMode("custom");
        SealedProcessLauncher launcher =
                new SealedProcessLauncher(new ExecEnvironmentBuilder(props, ExecTestHomes.homes(homesRoot)), props);
        selfTest = new ProcessIsolationSelfTest(launcher, props);
    }

    @Test
    void failingWrapper_onAStrictServer_abortsTheStart() {
        props.getIsolation().setProcessWrapper("false");
        props.getIsolation().setStrict(true);

        assertThatThrownBy(selfTest::verify)
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("exit 1");
    }

    @Test
    void missingWrapperBinary_onAStrictServer_abortsTheStart() {
        props.getIsolation().setProcessWrapper("/nonexistent/bwrap");
        props.getIsolation().setStrict(true);

        assertThatThrownBy(selfTest::verify)
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("cannot start");
    }

    @Test
    void failingWrapper_onANonStrictServer_onlyWarns() {
        props.getIsolation().setProcessWrapper("false");
        props.getIsolation().setStrict(false);

        assertThatCode(selfTest::verify).doesNotThrowAnyException();
    }

    @Test
    void workingWrapper_onAStrictServer_passes() {
        props.getIsolation().setProcessWrapper("env");
        props.getIsolation().setStrict(true);

        assertThatCode(selfTest::verify).doesNotThrowAnyException();
    }

    @Test
    void noWrapper_onAStrictServer_passesWithAWarning() {
        props.getIsolation().setStrict(true);

        assertThatCode(selfTest::verify).doesNotThrowAnyException();
    }
}
