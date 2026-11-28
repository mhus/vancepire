package de.mhus.vance.brain.ursascheduler;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import de.mhus.vance.shared.metric.MetricService;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;

class UrsaFireExecutorTest {

    private final SimpleMeterRegistry registry = new SimpleMeterRegistry();

    @Test
    void runsOffTheCallingThread() throws Exception {
        UrsaFireExecutor executor = new UrsaFireExecutor(new MetricService(registry), 2, 4);
        try {
            CountDownLatch done = new CountDownLatch(1);
            String[] runner = new String[1];
            executor.execute(() -> {
                runner[0] = Thread.currentThread().getName();
                done.countDown();
            });
            assertThat(done.await(5, TimeUnit.SECONDS)).isTrue();
            assertThat(runner[0])
                    .startsWith("vance-ursa-fire-")
                    .isNotEqualTo(Thread.currentThread().getName());
        } finally {
            executor.shutdown();
        }
    }

    @Test
    void submitReturnsImmediatelyWhileEveryThreadIsBlocked() throws Exception {
        // 1 thread, queue of 2: a blocked run (a hanging LLM call) must neither block the
        // submitter nor be answered by running the next one on the calling thread.
        UrsaFireExecutor executor = new UrsaFireExecutor(new MetricService(registry), 1, 2);
        CountDownLatch release = new CountDownLatch(1);
        CountDownLatch started = new CountDownLatch(1);
        try {
            executor.execute(() -> {
                started.countDown();
                await(release);
            });
            assertThat(started.await(5, TimeUnit.SECONDS)).isTrue();

            long t0 = System.nanoTime();
            executor.execute(() -> {}); // queued
            executor.execute(() -> {}); // queued
            assertThat(TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - t0)).isLessThan(1000);
        } finally {
            release.countDown();
            executor.shutdown();
        }
    }

    @Test
    void aFullQueueRejectsAndCountsInsteadOfRunningOnTheCaller() throws Exception {
        UrsaFireExecutor executor = new UrsaFireExecutor(new MetricService(registry), 1, 1);
        CountDownLatch release = new CountDownLatch(1);
        CountDownLatch started = new CountDownLatch(1);
        try {
            executor.execute(() -> {
                started.countDown();
                await(release);
            });
            assertThat(started.await(5, TimeUnit.SECONDS)).isTrue();
            executor.execute(() -> {}); // fills the queue

            boolean[] ranOnCaller = {false};
            Thread caller = Thread.currentThread();
            assertThatThrownBy(() -> executor.execute(() -> ranOnCaller[0] = Thread.currentThread() == caller))
                    .isInstanceOf(RejectedExecutionException.class);
            assertThat(ranOnCaller[0]).isFalse();
            assertThat(registry.counter("vance.ursascheduler.fire.rejected").count())
                    .isEqualTo(1.0);
        } finally {
            release.countDown();
            executor.shutdown();
        }
    }

    @Test
    void rejectsNonPositiveBounds() {
        MetricService metrics = new MetricService(registry);
        assertThatThrownBy(() -> new UrsaFireExecutor(metrics, 0, 1)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new UrsaFireExecutor(metrics, 1, 0)).isInstanceOf(IllegalArgumentException.class);
    }

    private static void await(CountDownLatch latch) {
        try {
            latch.await(10, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }
}
