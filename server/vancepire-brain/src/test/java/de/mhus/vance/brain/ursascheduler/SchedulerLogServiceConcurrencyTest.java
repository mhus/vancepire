package de.mhus.vance.brain.ursascheduler;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import de.mhus.vance.shared.document.DocumentDocument;
import de.mhus.vance.shared.document.DocumentService;
import de.mhus.vance.shared.settings.SettingService;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * Pins the concurrency model of {@link SchedulerLogService}: the writes of one run are serialised
 * (and in order), but different runs never wait for each other.
 *
 * <p>The service used to be {@code synchronized} as a whole with the Mongo write inside the lock.
 * A scheduler server fires thousands of runs per minute, so that lock capped it at ~2 000 runs/min and
 * — since every scheduler thread queued on it — kept the cluster heartbeat from running (Hetzner
 * load test, {@code planning/archive/scheduler-wakeup.md} W12).
 */
class SchedulerLogServiceConcurrencyTest {

    private static final long WRITE_MILLIS = 60;

    private DocumentService documents;
    private SchedulerLogService service;
    private final AtomicInteger inFlight = new AtomicInteger();
    private final AtomicInteger maxInFlight = new AtomicInteger();
    private final List<String> writtenBodies = java.util.Collections.synchronizedList(new ArrayList<>());
    private ExecutorService pool;

    @BeforeEach
    void setUp() {
        documents = mock(DocumentService.class);
        SettingService settings = mock(SettingService.class);
        when(settings.getStringValueCascade(anyString(), any(), any(), anyString()))
                .thenReturn(null);
        when(documents.upsertEphemeralText(
                        anyString(), anyString(), anyString(), any(), any(), anyString(), any(), any(), any()))
                .thenAnswer(invocation -> {
                    int now = inFlight.incrementAndGet();
                    maxInFlight.accumulateAndGet(now, Math::max);
                    try {
                        Thread.sleep(WRITE_MILLIS);
                        writtenBodies.add(invocation.getArgument(5));
                    } finally {
                        inFlight.decrementAndGet();
                    }
                    return mock(DocumentDocument.class);
                });
        service = new SchedulerLogService(documents, settings, 7);
        pool = Executors.newFixedThreadPool(16);
    }

    @AfterEach
    void tearDown() {
        pool.shutdownNow();
    }

    @Test
    void differentRunsWriteInParallel() throws Exception {
        int runs = 12;
        CountDownLatch done = new CountDownLatch(runs);
        for (int i = 0; i < runs; i++) {
            String correlationId = "run_" + i;
            pool.execute(() -> {
                Instant at = Instant.now();
                service.onTriggered("t", "p" + correlationId, "tick", correlationId, "cron", "u", at);
                service.onStarted(correlationId, "sess", "proc", null);
                service.onTerminated(correlationId, "completed", null);
                done.countDown();
            });
        }

        assertThat(done.await(20, TimeUnit.SECONDS)).isTrue();
        // With a service-wide lock the writes would be strictly one after the other (max 1).
        assertThat(maxInFlight.get()).as("runs write concurrently").isGreaterThan(1);
        assertThat(writtenBodies).hasSize(runs * 3);
    }

    @Test
    void writesOfOneRunAreSerialAndInOrder() throws Exception {
        Instant at = Instant.now();
        service.onTriggered("t", "p", "tick", "run_1", "cron", "u", at);
        maxInFlight.set(0);
        writtenBodies.clear();

        CountDownLatch go = new CountDownLatch(1);
        CountDownLatch done = new CountDownLatch(3);
        for (Runnable event : List.<Runnable>of(
                () -> service.onStarted("run_1", "sess", "proc", null),
                () -> service.onBlocked("run_1", "asks the inbox"),
                () -> service.onCancelled("run_1", "old"))) {
            pool.execute(() -> {
                try {
                    go.await();
                    event.run();
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                } finally {
                    done.countDown();
                }
            });
        }
        go.countDown();

        assertThat(done.await(20, TimeUnit.SECONDS)).isTrue();
        assertThat(maxInFlight.get())
                .as("one run is never written twice at the same time")
                .isEqualTo(1);
        // The timeline only ever grows: every body contains the one before it.
        for (int i = 1; i < writtenBodies.size(); i++) {
            assertThat(writtenBodies.get(i).length())
                    .isGreaterThanOrEqualTo(writtenBodies.get(i - 1).length());
        }
    }

    @Test
    void eventsAfterTheTerminalEventAreIgnored() {
        Instant at = Instant.now();
        service.onTriggered("t", "p", "tick", "run_2", "cron", "u", at);
        service.onTerminated("run_2", "completed", null);
        int writes = writtenBodies.size();

        service.onBlocked("run_2", "late");
        service.onStarted("run_2", "sess", "proc", null);
        service.onTerminated("run_2", "failed", null);

        assertThat(writtenBodies).hasSize(writes);
    }
}
