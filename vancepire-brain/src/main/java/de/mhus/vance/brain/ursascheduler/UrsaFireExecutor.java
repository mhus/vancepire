package de.mhus.vance.brain.ursascheduler;

import de.mhus.vance.shared.metric.MetricService;
import jakarta.annotation.PreDestroy;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/**
 * Where scheduler runs execute — separate from the thread that ticks.
 *
 * <p>A cron tick used to run the whole fire on the {@code TaskScheduler}
 * thread. A fire is not short: starting the engine can take the whole LLM
 * call (single-shot engines such as {@code jeltz} do their work inside
 * {@code start()}), and a failing backend turns that into minutes of retries.
 * With a handful of such runs the shared scheduler pool was full and every
 * other tick starved behind it. Now the tick thread only <em>queues</em> the
 * run here and returns.
 *
 * <p><b>Bounded on both axes, on purpose.</b> {@code pool-size} limits how
 * many runs execute at once; {@code queue-capacity} limits how many wait. When
 * both are exhausted the submit is <em>rejected</em> and the caller records a
 * dropped run — the alternative, running it on the ticking thread ("caller
 * runs"), would bring the starvation back, and an unbounded queue would only
 * move the failure into memory. Missed cron ticks are not caught up anyway
 * (specification {@code scheduler.md} §3), so a rejected run is the same
 * outcome the system already accepts under overload, just visible.
 *
 * <p>Metrics (no tenant/project tags): {@code vance.ursascheduler.fire.queue},
 * {@code vance.ursascheduler.fire.active}, and the counter
 * {@code vance.ursascheduler.fire.rejected}.
 */
@Component
@Slf4j
public class UrsaFireExecutor {

    private static final String METRIC_QUEUE = "vance.ursascheduler.fire.queue";
    private static final String METRIC_ACTIVE = "vance.ursascheduler.fire.active";
    private static final String METRIC_REJECTED = "vance.ursascheduler.fire.rejected";

    private final ThreadPoolExecutor executor;
    private final MetricService metricService;

    /**
     * @param poolSize runs executing at the same time; one run holds its thread
     *     for the whole engine start, so this is the concurrency of LLM calls
     *     made by scheduler runs
     * @param queueCapacity runs waiting for a free thread
     */
    public UrsaFireExecutor(
            MetricService metricService,
            @Value("${vance.scheduler.fire.pool-size:128}") int poolSize,
            @Value("${vance.scheduler.fire.queue-capacity:20000}") int queueCapacity) {
        if (poolSize < 1 || queueCapacity < 1) {
            throw new IllegalArgumentException("vance.scheduler.fire.pool-size and .queue-capacity must be >= 1");
        }
        this.metricService = metricService;
        this.executor = new ThreadPoolExecutor(
                poolSize,
                poolSize,
                60,
                TimeUnit.SECONDS,
                new LinkedBlockingQueue<>(queueCapacity),
                new FireThreadFactory(),
                new ThreadPoolExecutor.AbortPolicy());
        // A server with few schedulers should not hold 128 idle threads.
        this.executor.allowCoreThreadTimeOut(true);
        metricService.gauge(METRIC_QUEUE, () -> executor.getQueue().size());
        metricService.gauge(METRIC_ACTIVE, executor::getActiveCount);
    }

    /**
     * Queues a run.
     *
     * @throws RejectedExecutionException when all threads are busy and the queue is full
     */
    public void execute(Runnable run) {
        try {
            executor.execute(run);
        } catch (RejectedExecutionException e) {
            metricService.counter(METRIC_REJECTED).increment();
            throw e;
        }
    }

    @PreDestroy
    void shutdown() {
        executor.shutdownNow();
    }

    private static final class FireThreadFactory implements ThreadFactory {
        private final AtomicInteger n = new AtomicInteger();

        @Override
        public Thread newThread(Runnable r) {
            Thread t = new Thread(r, "vance-ursa-fire-" + n.incrementAndGet());
            t.setDaemon(true);
            return t;
        }
    }
}
