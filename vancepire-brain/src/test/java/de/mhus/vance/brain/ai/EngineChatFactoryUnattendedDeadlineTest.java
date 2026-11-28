package de.mhus.vance.brain.ai;

import static org.assertj.core.api.Assertions.assertThat;

import de.mhus.vance.api.action.TriggerKind;
import de.mhus.vance.shared.thinkprocess.ThinkProcessDocument;
import de.mhus.vance.shared.thinkprocess.TriggerOrigin;
import java.time.Duration;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

class EngineChatFactoryUnattendedDeadlineTest {

    private static final Duration BUDGET = Duration.ofSeconds(60);

    @ParameterizedTest
    @EnumSource(
            value = TriggerKind.class,
            names = {"SCHEDULER", "EVENT", "WORKFLOW", "HOOK"})
    void unattendedTriggersGetTheBudget(TriggerKind kind) {
        assertThat(EngineChatFactory.unattendedDeadlineFor(processFrom(kind), BUDGET))
                .isEqualTo(BUDGET);
    }

    @ParameterizedTest
    @EnumSource(
            value = TriggerKind.class,
            names = {"USER", "TOOL"})
    void triggersWithAPersonBehindThemStayUnbounded(TriggerKind kind) {
        assertThat(EngineChatFactory.unattendedDeadlineFor(processFrom(kind), BUDGET))
                .isNull();
    }

    @Test
    void aProcessWithoutOriginIsInteractive() {
        assertThat(EngineChatFactory.unattendedDeadlineFor(new ThinkProcessDocument(), BUDGET))
                .isNull();
    }

    @Test
    void anOriginWithoutKindIsNotUnattended() {
        ThinkProcessDocument process = new ThinkProcessDocument();
        process.setTriggerOrigin(TriggerOrigin.builder().build());
        assertThat(EngineChatFactory.unattendedDeadlineFor(process, BUDGET)).isNull();
    }

    @Test
    void zeroOrNegativeOrMissingSwitchesItOff() {
        ThinkProcessDocument process = processFrom(TriggerKind.SCHEDULER);
        assertThat(EngineChatFactory.unattendedDeadlineFor(process, Duration.ZERO))
                .isNull();
        assertThat(EngineChatFactory.unattendedDeadlineFor(process, Duration.ofSeconds(-1)))
                .isNull();
        assertThat(EngineChatFactory.unattendedDeadlineFor(process, null)).isNull();
    }

    @Test
    void defaultIsSixtySeconds() {
        assertThat(EngineChatFactory.DEFAULT_UNATTENDED_DEADLINE).isEqualTo(Duration.ofSeconds(60));
    }

    private static ThinkProcessDocument processFrom(TriggerKind kind) {
        ThinkProcessDocument process = new ThinkProcessDocument();
        process.setTriggerOrigin(TriggerOrigin.builder().kind(kind).build());
        return process;
    }
}
