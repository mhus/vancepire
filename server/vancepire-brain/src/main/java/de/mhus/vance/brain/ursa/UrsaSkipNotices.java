package de.mhus.vance.brain.ursa;

import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;
import java.time.Clock;
import java.time.Duration;
import java.util.Optional;

/**
 * Throttles the notice that a trigger source skipped a run.
 *
 * <p>A skipped run is not queued and not retried, so someone has to be able to see that it happened — but a
 * source that is over its limit skips again and again, and one feed row per skip would turn the protection into
 * a flood of its own. {@link #note} counts every skip and returns a message for the activity feed at most once
 * per {@link #INTERVAL} and key: the first skip is reported at once, later ones are counted and carried by the
 * next notice.
 *
 * <p>In memory and per server. Keys not skipped for two intervals are forgotten.
 */
public final class UrsaSkipNotices {

    /** At most one notice per key within this span. */
    public static final Duration INTERVAL = Duration.ofHours(1);

    private final Clock clock;

    private final Cache<String, Report> reports = Caffeine.newBuilder()
            .expireAfterAccess(INTERVAL.multipliedBy(2))
            .maximumSize(10_000)
            .build();

    public UrsaSkipNotices() {
        this(Clock.systemUTC());
    }

    public UrsaSkipNotices(Clock clock) {
        this.clock = clock;
    }

    private static final class Report {
        long lastNoticeMillis = Long.MIN_VALUE;
        int skippedSinceNotice;
    }

    /**
     * Count one skip of {@code key}. Returns the message to put into the feed — {@code reason} plus how many
     * skips it stands for — or empty when a notice for this key went out within the last {@link #INTERVAL}.
     */
    public Optional<String> note(String key, String reason) {
        Report report = reports.get(key, k -> new Report());
        long now = clock.millis();
        synchronized (report) {
            report.skippedSinceNotice++;
            if (report.lastNoticeMillis != Long.MIN_VALUE && now - report.lastNoticeMillis < INTERVAL.toMillis()) {
                return Optional.empty();
            }
            int count = report.skippedSinceNotice;
            report.lastNoticeMillis = now;
            report.skippedSinceNotice = 0;
            return Optional.of(
                    reason + " (" + count + (count == 1 ? " run" : " runs") + " skipped since the last notice)");
        }
    }
}
