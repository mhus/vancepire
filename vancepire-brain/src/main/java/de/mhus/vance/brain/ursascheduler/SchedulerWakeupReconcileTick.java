package de.mhus.vance.brain.ursascheduler;

import de.mhus.vance.shared.metric.MetricService;
import java.time.Duration;
import java.time.Instant;
import java.util.concurrent.atomic.AtomicLong;
import lombok.extern.slf4j.Slf4j;
import org.jspecify.annotations.Nullable;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/**
 * Cluster-master tick that walks all projects in pages and reconciles the
 * "next fire" index ({@link SchedulerWakeupReconciler}).
 *
 * <p>Runs on every server and does nothing unless the local server holds the
 * Cluster-Master lease — the same pattern as {@code SessionStaleBindSweepTick}.
 * The cursor lives in memory: a new master starts from the beginning, which
 * only costs a repeat of work that finds nothing to write.
 *
 * <p>Pace is {@code batch-size} projects per {@code interval}; at the defaults
 * (2 000 / 60 s) a pass over 50 000 projects takes about 25 minutes. A
 * {@code batch-size} of 0 switches the tick off.
 *
 * <p>Metrics (no tenant/project tags): counter
 * {@code vance.scheduler.wakeup.repaired} — index rows the reconcile had to
 * write or remove, i.e. what the change events did not already do —
 * {@code vance.project.owner-required.repaired}, the same for the
 * {@code ownerRequired} flag, and gauge
 * {@code vance.scheduler.wakeup.pass.seconds}, the duration of the last full
 * pass.
 */
@Component
@Slf4j
public class SchedulerWakeupReconcileTick {

    private static final String METRIC_REPAIRED = "vance.scheduler.wakeup.repaired";
    private static final String METRIC_FLAGS_REPAIRED = "vance.project.owner-required.repaired";
    private static final String METRIC_PASS_SECONDS = "vance.scheduler.wakeup.pass.seconds";

    private final SchedulerWakeupReconciler reconciler;
    private final MetricService metricService;
    private final int batchSize;
    private final AtomicLong lastPassSeconds = new AtomicLong();

    private @Nullable String cursor;
    private @Nullable Instant passStartedAt;
    private int passChanged;

    public SchedulerWakeupReconcileTick(
            SchedulerWakeupReconciler reconciler,
            MetricService metricService,
            @Value("${vance.scheduler.wakeup.reconcile.batch-size:2000}") int batchSize) {
        this.reconciler = reconciler;
        this.metricService = metricService;
        this.batchSize = batchSize;
        metricService.gauge(METRIC_PASS_SECONDS, lastPassSeconds::get);
    }

    @Scheduled(
            fixedDelayString = "${vance.scheduler.wakeup.reconcile.interval:PT60S}",
            initialDelayString = "${vance.scheduler.wakeup.reconcile.initial-delay:PT3M}")
    public void tick() {
        if (batchSize <= 0) {
            return;
        }
        try {
            runOnce(Instant.now());
        } catch (RuntimeException e) {
            log.warn("SchedulerWakeupReconcileTick: page failed: {}", e.toString());
        }
    }

    /** One page — extracted so tests can drive it deterministically. */
    void runOnce(Instant now) {
        if (cursor == null) {
            passStartedAt = now;
            passChanged = 0;
        }
        SchedulerWakeupReconciler.Page page = reconciler.reconcilePage(cursor, batchSize);
        passChanged += page.changed();
        if (page.changed() > 0) {
            metricService.counter(METRIC_REPAIRED).increment(page.changed());
        }
        if (page.ownerFlags() > 0) {
            metricService.counter(METRIC_FLAGS_REPAIRED).increment(page.ownerFlags());
        }
        cursor = page.nextCursor();
        if (cursor == null && passStartedAt != null) {
            Duration took = Duration.between(passStartedAt, Instant.now());
            lastPassSeconds.set(took.toSeconds());
            if (passChanged > 0) {
                log.info(
                        "SchedulerWakeupReconcileTick: pass finished, {} index row(s) written or removed", passChanged);
            }
        }
    }
}
