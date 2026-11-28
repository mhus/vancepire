package de.mhus.vance.brain.tools.ursascheduler;

import de.mhus.vance.api.megadodo.MegadodoRefType;
import de.mhus.vance.brain.recipe.RecipeResolver;
import de.mhus.vance.brain.ursascheduler.UrsaSchedulerService;
import de.mhus.vance.shared.document.DocumentDocument;
import de.mhus.vance.shared.document.DocumentService;
import de.mhus.vance.shared.megadodo.MegadodoService;
import de.mhus.vance.shared.ursascheduler.ResolvedUrsaScheduler;
import de.mhus.vance.shared.ursascheduler.UrsaSchedulerLoader;
import de.mhus.vance.toolpack.ToolException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.jspecify.annotations.Nullable;
import org.springframework.stereotype.Component;

/**
 * Shared helpers for the {@code scheduler_*} agent tools. Centralises
 * path conventions, name validation and the read-shape used by both
 * the tool layer and the REST controller.
 */
@Component
@RequiredArgsConstructor
@Slf4j
class UrsaSchedulerToolSupport {

    private static final java.util.regex.Pattern NAME_PATTERN =
            java.util.regex.Pattern.compile("^[a-z0-9][a-z0-9_-]{0,63}$");

    private final DocumentService documentService;
    private final UrsaSchedulerLoader loader;
    private final MegadodoService megadodoService;
    private final UrsaSchedulerService schedulerService;
    private final RecipeResolver recipeResolver;
    private final de.mhus.vance.shared.settings.TimezoneResolver timezoneResolver;
    private final de.mhus.vance.brain.permission.SecurityContextFactory contextFactory;
    private final de.mhus.vance.shared.permission.PermissionService permissionService;

    /**
     * Authorize + build the write actor for a scheduler-tool document write.
     * Scheduler YAML lives under the server-owned {@code _vance/scheduler/}
     * namespace, which is SYSTEM-only at the document chokepoint (a plain
     * user-actor write is denied regardless of role). As the dedicated authoring
     * tool for that namespace, this support owns the policy: it enforces
     * project-ADMIN here, then writes as a trusted SYSTEM operation with the
     * caller's real subject kept for audit. A non-admin therefore cannot plant a
     * (possibly {@code runAs}-carrying) scheduler; a headless caller (null
     * userId → SYSTEM subject) passes the ADMIN gate as an internal actor.
     */
    private de.mhus.vance.shared.permission.WriteActor adminSystemActor(
            String tenantId, String projectId, @org.jspecify.annotations.Nullable String userId) {
        de.mhus.vance.shared.permission.SecurityContext subject = contextFactory.forToolSubject(tenantId, userId);
        permissionService.enforce(
                subject,
                new de.mhus.vance.shared.permission.Resource.Project(tenantId, projectId),
                de.mhus.vance.shared.permission.Action.ADMIN);
        return de.mhus.vance.shared.permission.WriteActor.system(subject);
    }

    /**
     * Pin the scheduler to the author's display timezone when the YAML
     * body omits an explicit {@code timezone:}. Resolves the user →
     * tenant timezone cascade and defers to
     * {@link UrsaSchedulerLoader#applyDefaultTimezone}. When no timezone
     * is configured anywhere the body is returned verbatim (the loader
     * then defaults cron/at interpretation to UTC as before).
     */
    String applyDefaultTimezone(String tenantId, @Nullable String userId, String yaml) {
        String tz = timezoneResolver.findTimezone(tenantId, userId);
        return loader.applyDefaultTimezone(yaml, tz);
    }

    static String normalizeName(String name) {
        if (name == null) {
            throw new ToolException("'name' is required");
        }
        String trimmed = name.trim().toLowerCase(Locale.ROOT);
        if (trimmed.isBlank()) {
            throw new ToolException("'name' must be a non-empty string");
        }
        if (!NAME_PATTERN.matcher(trimmed).matches()) {
            throw new ToolException("'name' must match " + NAME_PATTERN.pattern() + " — got '" + name + "'");
        }
        return trimmed;
    }

    static String pathFor(String name) {
        return UrsaSchedulerLoader.SCHEDULER_PATH_PREFIX + name + UrsaSchedulerLoader.SCHEDULER_PATH_SUFFIX;
    }

    /**
     * Refuse the call when an existing scheduler with this name (in the
     * cascade) is locked against LLM mutation. Called by every mutating
     * tool ({@code create}/{@code update}/{@code delete}) before any
     * write. See {@code specification/public/scheduler.md} §10b.
     *
     * <p>The check intentionally operates on the cascade-resolved
     * scheduler, not on a project-local row, so the LLM cannot bypass a
     * protected tenant-level entry by creating a project-level override
     * with the same name.
     *
     * <p>{@code HIDDEN} entries reveal their existence on this path —
     * the alternative would be silently letting writes through, which
     * defeats the lock. The leak is acceptable: the LLM must guess the
     * exact name first, and the {@code allowedToolsRemove} recipe
     * facility is the right hammer when even-name-knowledge is
     * unacceptable.
     */
    void guardMutation(String tenantId, String projectId, String name) {
        loader.load(tenantId, projectId, name)
                .filter(de.mhus.vance.shared.ursascheduler.ResolvedUrsaScheduler::isLlmLocked)
                .ifPresent(r -> {
                    throw new ToolException("scheduler '" + name + "' is locked (lockMode="
                            + r.lockMode().name().toLowerCase(Locale.ROOT)
                            + ") and cannot be modified by LLM tools");
                });
    }

    /**
     * Verifies the YAML parses to a valid scheduler before writing.
     * Throws {@link ToolException} with a field-level message on
     * malformed input.
     */
    ResolvedUrsaScheduler parseOrThrow(String name, String yaml) {
        if (yaml == null || yaml.isBlank()) {
            throw new ToolException("'yaml' must be a non-empty string");
        }
        try {
            return loader.validateYaml(name, yaml);
        } catch (UrsaSchedulerLoader.SchedulerParseException ex) {
            throw new ToolException(ex.getMessage(), ex);
        }
    }

    /**
     * Cross-reference checks the tool layer surfaces back to the LLM as
     * non-fatal warnings — the scheduler is still saved and registered,
     * but the caller knows about dangling references before the first
     * cron tick. Today: recipe-name existence (the most common
     * hallucination). Workflow / script targets are not checked here —
     * their resolution paths surface failures differently.
     *
     * <p>An empty list means "no warnings"; an LLM seeing this in the
     * tool result should self-correct (typically by creating the
     * referenced recipe, or by setting {@code enabled: false} until the
     * referenced object exists).
     */
    List<String> crossReferenceWarnings(String tenantId, String projectId, ResolvedUrsaScheduler r) {
        List<String> warnings = new ArrayList<>();
        if (r.recipe() != null && !r.recipe().isBlank()) {
            boolean exists =
                    recipeResolver.resolve(tenantId, projectId, r.recipe()).isPresent();
            if (!exists) {
                warnings.add("recipe '" + r.recipe()
                        + "' is not defined in this project's cascade — "
                        + "scheduler will fail on fire until the recipe is created "
                        + "(see _vance/recipes/<name>.yaml) or the scheduler's "
                        + "'recipe:' field is corrected");
            }
        }
        return warnings;
    }

    /**
     * Persist the YAML body. If the doc exists at the same path it is
     * updated inline; otherwise a new doc is created. Returns the
     * persisted document.
     */
    DocumentDocument upsert(String tenantId, String projectId, String name, String yaml, @Nullable String createdBy) {
        // Persisted scheduler documents carry their kind ($meta.kind:
        // vance-scheduler) so they stay typed on the document layer —
        // listable by kind, rendered with the scheduler form view, and
        // covered by the UrsaSchedulerKindHandler validation.
        String stamped = UrsaSchedulerLoader.ensureKindMeta(yaml);
        String path = pathFor(name);
        Optional<DocumentDocument> existing = documentService.findByPath(tenantId, projectId, path);
        if (existing.isPresent()) {
            return documentService.update(
                    existing.get().getId(),
                    /*newTitle*/ null,
                    /*newTags*/ null,
                    /*newInlineText*/ stamped,
                    /*newPath*/ null,
                    adminSystemActor(tenantId, projectId, createdBy));
        }
        return documentService.createText(
                tenantId,
                projectId,
                path,
                /*title*/ "Scheduler: " + name,
                /*tags*/ null,
                stamped,
                createdBy,
                adminSystemActor(tenantId, projectId, createdBy));
    }

    void deleteByPath(String tenantId, String projectId, String name, @Nullable String userId) {
        String path = pathFor(name);
        documentService
                .findByPath(tenantId, projectId, path)
                .ifPresent(doc -> documentService.delete(doc.getId(), adminSystemActor(tenantId, projectId, userId)));
    }

    /** Compact list-shape for the read tools and REST list endpoint. */
    Map<String, Object> shape(String tenantId, String projectId, ResolvedUrsaScheduler r) {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("name", r.name());
        out.put("description", r.description());
        if (r.cron() != null) out.put("cron", r.cron());
        if (r.at() != null) out.put("at", r.at());
        out.put("recipe", r.recipe());
        out.put("enabled", r.enabled());
        out.put("source", r.source().name());
        if (r.timezone() != null) out.put("timezone", r.timezone());
        if (r.runAs() != null) out.put("runAs", r.runAs());
        if (r.effectiveRunAs() != null) out.put("effectiveRunAs", r.effectiveRunAs());
        if (r.overlap() != null) out.put("overlap", r.overlap().name());
        if (r.lockMode() != null && r.lockMode() != de.mhus.vance.api.ursascheduler.LockMode.FULL) {
            out.put("lockMode", r.lockMode().name().toLowerCase(Locale.ROOT));
            out.put("locked", Boolean.TRUE);
        }
        if (!r.tags().isEmpty()) out.put("tags", r.tags());

        megadodoService
                .latestForRef(tenantId, projectId, MegadodoRefType.SCHEDULER, r.name())
                .ifPresent(e -> {
                    Map<String, Object> lastRun = new LinkedHashMap<>();
                    lastRun.put("at", e.getTimestamp());
                    // Outcome once the run closed; the phase while it is open, so
                    // the model can tell "running" from "finished ok".
                    lastRun.put(
                            "outcome",
                            e.getOutcome() != null
                                    ? e.getOutcome()
                                    : e.getPhase().name().toLowerCase());
                    if (e.getMessage() != null) lastRun.put("message", e.getMessage());
                    lastRun.put("runId", e.getTraceId());
                    out.put("lastRun", lastRun);
                });
        Instant next = schedulerService.nextFireFor(tenantId, projectId, r.name());
        if (next != null) out.put("nextRunAt", next);
        return out;
    }

    Map<String, Object> shapeFull(String tenantId, String projectId, ResolvedUrsaScheduler r) {
        Map<String, Object> out = shape(tenantId, projectId, r);
        out.put("yaml", r.yaml());
        if (r.params() != null && !r.params().isEmpty()) out.put("params", r.params());
        if (r.initialMessage() != null) out.put("initialMessage", r.initialMessage());
        return out;
    }
}
