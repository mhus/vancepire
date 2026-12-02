package de.mhus.vance.shared.livestate;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import de.mhus.vance.api.projects.RunnerPhase;
import de.mhus.vance.api.projects.RunnerStatusDto;
import de.mhus.vance.shared.messaging.MessagingService;
import java.time.Duration;
import java.time.Instant;
import java.util.Map;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

/** Missing, expired or unreadable entries are "unknown" — never an error and never an old value. */
class LiveStateStoreTest {

    private MessagingService messaging;
    private LiveStateStore store;

    @BeforeEach
    void setUp() {
        messaging = mock(MessagingService.class);
        store = new LiveStateStore(messaging);
    }

    @Test
    void aRunnerEntryIsStoredAndAnnouncedOnTheRunnerChannel() {
        ArgumentCaptor<String> published = ArgumentCaptor.forClass(String.class);

        store.putRunner(
                "acme",
                "runner-acme",
                RunnerPhase.READY,
                2,
                Instant.parse("2026-11-01T10:00:00Z"),
                Duration.ofSeconds(90));

        verify(messaging)
                .hashPut(eq("acme"), eq("live:runner:runner-acme"), eq("v"), any(), eq(Duration.ofSeconds(90)));
        verify(messaging).publish(eq("acme"), eq(LiveStateStore.RUNNER_CHANNEL), published.capture());
        RunnerStatusDto decoded = store.decodeRunner(published.getValue()).orElseThrow();
        assertThat(decoded.getRunnerId()).isEqualTo("runner-acme");
        assertThat(decoded.getPhase()).isEqualTo(RunnerPhase.READY);
        assertThat(decoded.getRestarts()).isEqualTo(2);
    }

    @Test
    void aRunnerEntryThatRanOutIsUnknown() {
        long past = Instant.now().minusSeconds(1).toEpochMilli();
        when(messaging.hashGetAll("acme", "live:runner:r1"))
                .thenReturn(Map.of("v", "{\"runnerId\":\"r1\",\"phase\":\"READY\",\"expiresAtMs\":" + past + "}"));

        assertThat(store.getRunner("acme", "r1")).isEmpty();
    }

    @Test
    void aBrokenMessagingNeverFailsTheWriter() {
        org.mockito.Mockito.doThrow(new IllegalStateException("down"))
                .when(messaging)
                .hashPut(any(), any(), any(), any(), any());

        assertThat(store.putRunner("acme", "r1", RunnerPhase.READY, 0, null, Duration.ofMinutes(1)))
                .isNotNull();
    }
}
