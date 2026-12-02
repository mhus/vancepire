package de.mhus.vance.brain.ursahooks;

import de.mhus.vance.api.inbox.Criticality;
import de.mhus.vance.api.inbox.MaximegalonType;
import de.mhus.vance.api.ursahooks.UrsaHookEventName;
import de.mhus.vance.brain.ursa.UrsaQuotaExceededException;
import de.mhus.vance.brain.ursa.UrsaQuotaService;
import de.mhus.vance.shared.document.DocumentService;
import de.mhus.vance.shared.inbox.MaximegalonDocument;
import de.mhus.vance.shared.inbox.MaximegalonService;
import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.jspecify.annotations.Nullable;
import org.springframework.stereotype.Service;

/**
 * Lifecycle owner of the hook subsystem. Mirrors
 * {@code UrsaSchedulerService} on the responsibility axis but does not
 * need the {@code TaskScheduler} thread pool — hooks fire on
 * Spring-event ingress, never on a clock.
 *
 * <p>Responsibilities:
 * <ul>
 *   <li>Project-bootstrap: load every {@code _vance/hooks/<event>/}
 *       document and populate the {@link UrsaHookRegistry}.</li>
 *   <li>Refresh: re-read after a CRUD call edits a document.</li>
 *   <li>CRUD: create / update / delete by event + name, writing the
 *       underlying {@code DocumentDocument} via
 *       {@link DocumentService}.</li>
 *   <li>Validation-error reporting via inbox-item dispatch — the
 *       bootstrap never fails on a single bad document.</li>
 * </ul>
 */
@Service
@RequiredArgsConstructor
@Slf4j
public class UrsaHookService {

    private static final String YAML_MIME = "application/yaml";

    private final UrsaHookLoader loader;
    private final UrsaHookRegistry registry;
    private final UrsaHookYamlParser parser;
    private final DocumentService documentService;
    private final MaximegalonService inboxService;
    private final UrsaQuotaService quotaService;
    private final de.mhus.vance.shared.project.ProjectService projectService;

    // ───────────────────────── Lifecycle ─────────────────────────

    /** Register every hook visible to the project. */
    public int bootstrapProject(String tenantId, String projectId) {
        // EPHEMERAL = only on demand: the project is loaded for a person and runs no hooks of its own.
        if (projectService.isEphemeral(tenantId, projectId)) {
            registry.clear(tenantId, projectId);
            return 0;
        }
        Map<UrsaHookEventName, List<UrsaHookDef>> grouped = loader.groupByEvent(tenantId, projectId);
        registry.replace(tenantId, projectId, grouped);
        int total = grouped.values().stream().mapToInt(List::size).sum();
        log.info(
                "Hooks bootstrap project='{}/{}' registered {} hooks across {} events",
                tenantId,
                projectId,
                total,
                grouped.size());
        return total;
    }

    /** Drop all hooks for this project (project-suspend / server-handoff). */
    public void unloadProject(String tenantId, String projectId) {
        registry.clear(tenantId, projectId);
        log.info("Hooks unload project='{}/{}'", tenantId, projectId);
    }

    /** Full project refresh — re-runs {@link #bootstrapProject}. */
    public int refresh(String tenantId, String projectId) {
        return bootstrapProject(tenantId, projectId);
    }

    /**
     * Refresh exactly one hook. Re-reads from the document layer and
     * replaces the entry in the registry; if the document is gone,
     * the entry is removed.
     *
     * @return {@code true} on live re-registration; {@code false}
     *         when the document is absent
     */
    public boolean refreshOne(String tenantId, String projectId, UrsaHookEventName event, String name) {
        if (projectService.isEphemeral(tenantId, projectId)) {
            return false;
        }
        Optional<UrsaHookDef> reloaded = loader.load(tenantId, projectId, event, name);
        // Re-read every hook of that event so the registry stays
        // consistent with the cascade — a single doc going away may
        // unmask a {@code _tenant}-tier hook of the same name.
        List<UrsaHookDef> remaining = loader.listForEvent(tenantId, projectId, event);
        registry.replaceEvent(tenantId, projectId, event, remaining);
        log.info(
                "Hooks refreshOne '{}/{}/{}/{}' → present={} totalForEvent={}",
                tenantId,
                projectId,
                event.wireName(),
                name,
                reloaded.isPresent(),
                remaining.size());
        return reloaded.isPresent();
    }

    // ───────────────────────── Read side ─────────────────────────

    public List<UrsaHookDef> listAll(String tenantId, String projectId) {
        return registry.allFor(tenantId, projectId);
    }

    public List<UrsaHookDef> listForEvent(String tenantId, String projectId, UrsaHookEventName event) {
        return registry.hooksFor(tenantId, projectId, event);
    }

    public Optional<UrsaHookDef> findOne(String tenantId, String projectId, UrsaHookEventName event, String name) {
        for (UrsaHookDef def : registry.hooksFor(tenantId, projectId, event)) {
            if (name.equals(def.name())) return Optional.of(def);
        }
        return Optional.empty();
    }

    // ───────────────────────── CRUD ─────────────────────────

    /**
     * Create or update a hook document. Validates the YAML before
     * touching the document store — invalid input throws
     * {@link UrsaHookParseException} and nothing is persisted.
     *
     * @return the freshly parsed {@link UrsaHookDef}
     */
    public UrsaHookDef save(
            String tenantId,
            String projectId,
            UrsaHookEventName event,
            String name,
            String yaml,
            @Nullable String createdBy,
            de.mhus.vance.shared.permission.WriteActor actor) {
        // Parse first so a bad YAML never lands on disk.
        UrsaHookDef parsed =
                parser.parse(yaml, event, de.mhus.vance.api.ursahooks.UrsaHookSource.PROJECT, name, createdBy);

        String path = UrsaHookLoader.HOOK_PATH_ROOT + event.wireName() + "/" + name + UrsaHookLoader.HOOK_PATH_SUFFIX;
        Optional<de.mhus.vance.shared.document.DocumentDocument> existing =
                documentService.findByPath(tenantId, projectId, path);
        if (existing.isPresent()) {
            documentService.update(
                    existing.get().getId(),
                    /*newTitle*/ existing.get().getTitle(),
                    /*newTags*/ parsed.tags(),
                    /*newInlineText*/ yaml,
                    /*newPath*/ null,
                    actor);
        } else {
            documentService.create(
                    tenantId,
                    projectId,
                    path,
                    /*title*/ "Hook: " + event.wireName() + "/" + name,
                    parsed.tags(),
                    YAML_MIME,
                    new ByteArrayInputStream(yaml.getBytes(StandardCharsets.UTF_8)),
                    createdBy,
                    actor);
        }
        // refreshOne fires synchronously via the DocumentChangedEvent →
        // UrsaHookDocumentListener chain that documentService.update/create
        // already kicked off.
        return parsed;
    }

    /**
     * Refuses an interactive save that would activate one hook too many for the tenant's count quota. Call it
     * right before {@link #save}; a save that arrives another way (kit apply, restore) is never refused — the
     * quota then keeps the surplus from running instead.
     *
     * @throws UrsaQuotaExceededException when the project is at its limit
     * @throws UrsaHookParseException     when {@code yaml} does not parse
     */
    public void requireQuotaRoom(String tenantId, String projectId, UrsaHookEventName event, String name, String yaml) {
        UrsaHookDef parsed = parser.parse(yaml, event, de.mhus.vance.api.ursahooks.UrsaHookSource.PROJECT, name);
        quotaService.requireRoom(
                tenantId,
                projectId,
                UrsaQuotaService.Kind.HOOK,
                parsed.sourceKey(),
                parsed.enabled(),
                UrsaHookDispatcher.quotaCandidates(listAll(tenantId, projectId)));
    }

    /**
     * Move a hook into the project trash and drop it from the
     * registry. Returns {@code true} when a document was actually
     * trashed.
     */
    public boolean delete(
            String tenantId,
            String projectId,
            UrsaHookEventName event,
            String name,
            de.mhus.vance.shared.permission.WriteActor actor) {
        String path = UrsaHookLoader.HOOK_PATH_ROOT + event.wireName() + "/" + name + UrsaHookLoader.HOOK_PATH_SUFFIX;
        Optional<de.mhus.vance.shared.document.DocumentDocument> existing =
                documentService.findByPath(tenantId, projectId, path);
        if (existing.isEmpty()) {
            return false;
        }
        documentService.trash(existing.get().getId(), actor);
        // documentService.trash publishes a Deleted event for the
        // original path; UrsaHookDocumentListener picks it up and runs
        // refreshOne for us.
        return true;
    }

    // ───────────────────────── Diagnostics ─────────────────────────

    /** Surface every parse failure as an inbox item to {@code createdBy}. */
    public void reportParseErrors(
            String tenantId, String projectId, List<UrsaHookParseException> errors, @Nullable String recipientUserId) {
        if (errors.isEmpty() || recipientUserId == null || recipientUserId.isBlank()) {
            return;
        }
        for (UrsaHookParseException ex : errors) {
            Map<String, Object> payload = new LinkedHashMap<>();
            payload.put("category", "hook-parse-error");
            inboxService.create(MaximegalonDocument.builder()
                    .tenantId(tenantId)
                    .originatorUserId("system:hooks")
                    .assignedToUserId(recipientUserId)
                    .type(MaximegalonType.OUTPUT_TEXT)
                    .criticality(Criticality.NORMAL)
                    .title("Hook parse error")
                    .body(ex.getMessage())
                    .tags(new ArrayList<>(List.of("hooks", "error")))
                    .requiresAction(false)
                    .payload(payload)
                    .build());
        }
    }
}
