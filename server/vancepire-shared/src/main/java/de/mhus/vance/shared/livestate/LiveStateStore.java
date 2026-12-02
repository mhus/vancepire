package de.mhus.vance.shared.livestate;

import de.mhus.vance.api.projects.RunnerPhase;
import de.mhus.vance.api.projects.RunnerStatusDto;
import de.mhus.vance.shared.messaging.MessagingService;
import java.time.Duration;
import java.time.Instant;
import java.util.Map;
import java.util.Optional;
import lombok.extern.slf4j.Slf4j;
import org.jspecify.annotations.Nullable;
import org.springframework.stereotype.Service;
import tools.jackson.databind.json.JsonMapper;

/**
 * The one place that reads and writes the live state of runners: one key per runner, with a TTL
 * that its writer keeps refreshing — a writer that dies simply stops refreshing, and the state
 * turns {@code UNKNOWN} on its own instead of showing an old value.
 *
 * <p>Information only: a failed write is logged at debug level and not reported to the caller.
 */
@Service
@Slf4j
public class LiveStateStore {

    /** Pub/sub channel on which runner entries are announced to the brain. */
    public static final String RUNNER_CHANNEL = "runner-live";

    private static final String FIELD = "v";

    private final MessagingService messaging;
    private final JsonMapper json = JsonMapper.builder().build();

    public LiveStateStore(MessagingService messaging) {
        this.messaging = messaging;
    }

    // ─── runners ────────────────────────────────────────────────────────

    /**
     * Records the state of a runner and announces it on {@link #RUNNER_CHANNEL}. Written by
     * whoever manages the runner.
     */
    public RunnerStatusDto putRunner(
            String tenantId,
            String runnerId,
            RunnerPhase phase,
            int restarts,
            @Nullable Instant lastSeenAt,
            Duration ttl) {
        long now = Instant.now().toEpochMilli();
        RunnerStatusDto dto = RunnerStatusDto.builder()
                .runnerId(runnerId)
                .phase(phase)
                .restarts(restarts)
                .lastSeenAtMs(lastSeenAt == null ? null : lastSeenAt.toEpochMilli())
                .observedAtMs(now)
                .expiresAtMs(now + ttl.toMillis())
                .build();
        try {
            String body = json.writeValueAsString(dto);
            messaging.hashPut(tenantId, runnerKey(runnerId), FIELD, body, ttl);
            messaging.publish(tenantId, RUNNER_CHANNEL, body);
        } catch (RuntimeException e) {
            log.debug("live state write failed for runner '{}/{}': {}", tenantId, runnerId, e.toString());
        }
        return dto;
    }

    /** The runner's entry; empty when missing, expired or unreadable. */
    public Optional<RunnerStatusDto> getRunner(String tenantId, String runnerId) {
        return read(tenantId, runnerKey(runnerId), RunnerStatusDto.class)
                .filter(e -> e.getExpiresAtMs() != null && e.getExpiresAtMs() > System.currentTimeMillis());
    }

    /** Decodes a body announced on {@link #RUNNER_CHANNEL}; empty when it is not a runner entry. */
    public Optional<RunnerStatusDto> decodeRunner(String body) {
        try {
            return Optional.of(json.readValue(body, RunnerStatusDto.class));
        } catch (RuntimeException e) {
            return Optional.empty();
        }
    }

    // ─── plumbing ───────────────────────────────────────────────────────

    private <T> Optional<T> read(String tenantId, String key, Class<T> type) {
        try {
            Map<String, String> fields = messaging.hashGetAll(tenantId, key);
            String body = fields.get(FIELD);
            if (body == null) {
                return Optional.empty();
            }
            return Optional.of(json.readValue(body, type));
        } catch (RuntimeException e) {
            log.debug("live state read failed for '{}/{}': {}", tenantId, key, e.toString());
            return Optional.empty();
        }
    }

    static String projectKey(String project) {
        return "live:project:" + project;
    }

    static String runnerKey(String runnerId) {
        return "live:runner:" + runnerId;
    }
}
