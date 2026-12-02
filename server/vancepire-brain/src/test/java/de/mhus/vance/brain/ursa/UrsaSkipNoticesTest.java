package de.mhus.vance.brain.ursa;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.Test;

class UrsaSkipNoticesTest {

    private final AtomicLong millis = new AtomicLong(1_000_000L);
    private final Clock clock = new Clock() {
        @Override
        public ZoneId getZone() {
            return ZoneOffset.UTC;
        }

        @Override
        public Clock withZone(ZoneId zone) {
            return this;
        }

        @Override
        public Instant instant() {
            return Instant.ofEpochMilli(millis.get());
        }
    };
    private final UrsaSkipNotices notices = new UrsaSkipNotices(clock);

    @Test
    void theFirstSkipIsReportedAtOnce() {
        assertThat(notices.note("k", "why"))
                .hasValueSatisfying(n -> assertThat(n).contains("why").contains("1 run skipped"));
    }

    @Test
    void laterSkipsAreCountedAndCarriedByTheNextNoticeAfterAnHour() {
        notices.note("k", "why");
        millis.addAndGet(Duration.ofMinutes(10).toMillis());
        assertThat(notices.note("k", "why")).isEmpty();
        assertThat(notices.note("k", "why")).isEmpty();

        millis.addAndGet(Duration.ofMinutes(51).toMillis());

        assertThat(notices.note("k", "why"))
                .hasValueSatisfying(n -> assertThat(n).contains("3 runs skipped"));
    }

    @Test
    void keysAreThrottledIndependently() {
        notices.note("a", "why");

        assertThat(notices.note("b", "why")).isPresent();
    }
}
