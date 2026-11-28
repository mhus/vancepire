package de.mhus.vance.shared.worktarget;

import java.util.LinkedHashMap;
import java.util.Map;
import org.jspecify.annotations.Nullable;

/**
 * Identifies the file/exec backend a worker process currently
 * operates against. Persisted as a Map under
 * {@code ThinkProcessDocument.engineParams[KEY]} so the standard
 * recipe-param-copy mechanism at spawn time carries it through
 * without schema changes.
 *
 * <p>Use {@link #toMap()} / {@link #fromMap(Map)} to round-trip
 * through {@code engineParams}.
 *
 * <p>{@code targetName} is a kind-dependent qualifier:
 * <ul>
 *   <li>{@link WorkTargetKind#CLIENT} — ignored. Foot operates
 *       against its own configured {@code --workdir}, not against a
 *       Brain-side RootDir.</li>
 *   <li>{@link WorkTargetKind#RUNNER} — the RootDir name on the runner;
 *       {@code null} resolves to the process's temp RootDir there.</li>
 *   <li>{@link WorkTargetKind#DAEMON} — the (required) name of a
 *       {@code profile=daemon} Foot registered in the same project.</li>
 * </ul>
 */
public record WorkTarget(WorkTargetKind kind, @Nullable String targetName) {

    /** {@code engineParams} key under which the persisted Map lives. */
    public static final String KEY = "workTarget";

    /** Sub-key for {@link #kind()} in the persisted Map. */
    public static final String FIELD_KIND = "kind";

    /** Sub-key for {@link #targetName()} in the persisted Map. */
    public static final String FIELD_TARGET_NAME = "targetName";

    public WorkTarget {
        if (kind == null) {
            throw new IllegalArgumentException("WorkTarget.kind is required");
        }
        if (kind == WorkTargetKind.DAEMON && (targetName == null || targetName.isBlank())) {
            throw new IllegalArgumentException("WorkTarget.targetName (the daemon name) is required for kind=DAEMON");
        }
    }

    /** Shortcut for the user-local Foot-CLI surface bound to the session. */
    public static WorkTarget client() {
        return new WorkTarget(WorkTargetKind.CLIENT, null);
    }

    /**
     * Named {@code profile=daemon} Foot in the same project. Routes the
     * {@code client_*} backend tools over the daemon's WebSocket.
     */
    public static WorkTarget daemon(String daemonName) {
        return new WorkTarget(WorkTargetKind.DAEMON, daemonName);
    }

    /**
     * The registered runner's RootDir surface. {@code dirName == null} resolves to
     * the process's temp RootDir on the runner at dispatch time.
     */
    public static WorkTarget runner(@Nullable String dirName) {
        return new WorkTarget(WorkTargetKind.RUNNER, dirName);
    }

    /** No surface — see {@link WorkTargetKind#NONE}. */
    public static WorkTarget none() {
        return new WorkTarget(WorkTargetKind.NONE, null);
    }

    /** Round-trips into the form persisted on {@code engineParams[KEY]}. */
    public Map<String, Object> toMap() {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put(FIELD_KIND, kind.name());
        if (targetName != null && !targetName.isBlank()) {
            out.put(FIELD_TARGET_NAME, targetName);
        }
        return out;
    }

    /**
     * Inverse of {@link #toMap()}. Tolerates lowercase /
     * mixed-case {@code kind} strings; throws {@link IllegalArgumentException}
     * on missing or unparseable input so a malformed recipe /
     * engineParams surfaces cleanly.
     */
    public static WorkTarget fromMap(@Nullable Map<String, Object> raw) {
        if (raw == null) {
            throw new IllegalArgumentException("WorkTarget map is null");
        }
        Object rawKind = raw.get(FIELD_KIND);
        if (!(rawKind instanceof String kindStr) || kindStr.isBlank()) {
            throw new IllegalArgumentException("WorkTarget map missing '" + FIELD_KIND + "'");
        }
        WorkTargetKind k;
        try {
            k = WorkTargetKind.valueOf(kindStr.trim().toUpperCase(java.util.Locale.ROOT));
        } catch (IllegalArgumentException ex) {
            throw new IllegalArgumentException("Unknown WorkTargetKind: '" + kindStr + "'", ex);
        }
        Object rawName = raw.get(FIELD_TARGET_NAME);
        String name = rawName instanceof String s && !s.isBlank() ? s : null;
        return new WorkTarget(k, name);
    }
}
