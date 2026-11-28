package de.mhus.vance.brain.project;

import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

/**
 * What this process has actually started.
 *
 * <p>Two things answer "is this project live", and they must not be conflated:
 *
 * <ul>
 *   <li><b>Intent</b> — {@code ProjectDocument.status}: should it be live at
 *       all. Persistent.</li>
 *   <li><b>Activation</b> — this registry: what this process started. Lives
 *       exactly as long as the JVM, because that is how long the in-memory
 *       schedulers, hooks and tool scopes live.</li>
 * </ul>
 *
 * <p>Activation cannot be read from Mongo: after a restart the stored status
 * still says {@code RUNNING}, and nothing has been started yet.
 *
 * <p>Deliberately not persisted and deliberately not reconstructed at boot: a
 * fresh JVM has started nothing, and that is the truth we want it to tell.
 */
@Component
@Slf4j
public class ProjectActivationRegistry {

    /** {@code tenantId + '/' + projectName} — the key used everywhere else too. */
    private final Set<String> active = ConcurrentHashMap.newKeySet();

    public static String key(String tenantId, String projectName) {
        return tenantId + "/" + projectName;
    }

    /** Records that the project has been brought up. Idempotent. */
    public void activate(String tenantId, String projectName) {
        active.add(key(tenantId, projectName));
    }

    /** Forgets the project. Idempotent; returns whether it had been active. */
    public boolean deactivate(String tenantId, String projectName) {
        return active.remove(key(tenantId, projectName));
    }

    public boolean isActive(String tenantId, String projectName) {
        return active.contains(key(tenantId, projectName));
    }

    /** Snapshot of {@code tenant/project} keys, safe to iterate. */
    public Set<String> snapshot() {
        return Set.copyOf(active);
    }

    /** How many projects are active. */
    public int size() {
        return active.size();
    }
}
