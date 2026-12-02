package de.mhus.vance.brain.ursaeventtrigger;

import de.mhus.vance.api.ursaevents.EventDto;
import de.mhus.vance.api.ursaevents.EventSource;
import de.mhus.vance.api.ursaevents.EventSummary;
import de.mhus.vance.api.ursaevents.EventTriggerResponse;
import de.mhus.vance.api.ursaevents.WebhookCreateRequest;
import de.mhus.vance.api.ursaevents.WebhookCreateResponse;
import de.mhus.vance.brain.permission.RequestAuthority;
import de.mhus.vance.shared.permission.Action;
import de.mhus.vance.shared.permission.Resource;
import de.mhus.vance.shared.ursaevents.ResolvedUrsaEvent;
import de.mhus.vance.shared.ursaevents.UrsaEventLoader;
import jakarta.servlet.http.HttpServletRequest;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.jspecify.annotations.Nullable;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

/**
 * Admin REST surface for the Web-UI insights editor. Lives under
 * {@code /brain/{tenant}/project/{project}/events} — JWT-authenticated,
 * tenant-checked by {@link de.mhus.vance.brain.access.BrainAccessFilter}.
 *
 * <p>Separate from {@link UrsaEventController} (the public, JWT-free
 * trigger endpoint at {@code /brain/{tenant}/event/{project}/{event}}).
 * Same controller pattern as scheduler: list / detail / admin-trigger
 * with the {@link Action#READ}/{@link Action#WRITE} authority checks.
 *
 * <p>The admin trigger {@link UrsaEventService#triggerAdmin} <strong>skips
 * the bearer-token check</strong> — the caller has already proven
 * tenant-admin privilege via the JWT, so demanding the event's own
 * bearer would just force operators to copy secrets into the UI.
 */
@RestController
@RequestMapping("/brain/{tenant}/project/{project}")
@RequiredArgsConstructor
@Slf4j
public class UrsaEventAdminController {

    private final UrsaEventLoader eventLoader;
    private final UrsaEventService eventService;
    private final WebhookEventService webhooks;
    private final RequestAuthority authority;
    private final de.mhus.vance.brain.ursa.UrsaQuotaService quotaService;

    // ─── List ─────────────────────────────────────────────────────────────

    @GetMapping("/events")
    public List<EventSummary> listEvents(
            @PathVariable("tenant") String tenant,
            @PathVariable("project") String project,
            HttpServletRequest request) {
        authority.enforce(request, new Resource.Project(tenant, project), Action.READ);
        List<ResolvedUrsaEvent> entries = eventLoader.listAll(tenant, project);
        List<EventSummary> out = new ArrayList<>(entries.size());
        java.util.Set<String> overQuota = quotaService.overQuota(
                tenant,
                project,
                de.mhus.vance.brain.ursa.UrsaQuotaService.Kind.EVENT,
                () -> UrsaEventService.quotaCandidates(entries));
        for (ResolvedUrsaEvent r : entries) {
            EventSummary summary = toSummary(r);
            summary.setOverQuota(r.source() == EventSource.PROJECT && overQuota.contains(r.name()));
            out.add(summary);
        }
        out.sort(Comparator.comparing(EventSummary::getName));
        return out;
    }

    // ─── Get ──────────────────────────────────────────────────────────────

    @GetMapping("/events/{name}")
    public EventDto getEvent(
            @PathVariable("tenant") String tenant,
            @PathVariable("project") String project,
            @PathVariable("name") String name,
            HttpServletRequest request) {
        authority.enforce(request, new Resource.Project(tenant, project), Action.READ);
        String norm = normalizeName(name);
        ResolvedUrsaEvent r = eventLoader
                .load(tenant, project, norm)
                .orElseThrow(() -> new ResponseStatusException(
                        HttpStatus.NOT_FOUND, "Event '" + norm + "' not found in project '" + project + "'"));
        return toDto(r);
    }

    // ─── Create / delete a plain webhook ──────────────────────────────────

    /**
     * Makes an event that starts a workflow when its URL is called with a generated bearer token. The token is
     * returned here and nowhere else. Project ADMIN, like writing a scheduler: the event runs as its author.
     */
    @PostMapping("/events")
    public ResponseEntity<WebhookCreateResponse> createWebhook(
            @PathVariable("tenant") String tenant,
            @PathVariable("project") String project,
            @RequestBody WebhookCreateRequest body,
            HttpServletRequest request) {
        authority.enforce(request, new Resource.Project(tenant, project), Action.ADMIN);
        return ResponseEntity.status(HttpStatus.CREATED)
                .body(webhooks.create(
                        tenant,
                        project,
                        authority.contextOf(request),
                        body.getWorkflow(),
                        body.getName(),
                        body.getDescription()));
    }

    /**
     * Removes an event of the project and the token made for it. An event registered at a service is refused —
     * it goes through {@code DELETE workflow-triggers/{event}}.
     */
    @DeleteMapping("/events/{name}")
    public ResponseEntity<Void> deleteEvent(
            @PathVariable("tenant") String tenant,
            @PathVariable("project") String project,
            @PathVariable("name") String name,
            HttpServletRequest request) {
        authority.enforce(request, new Resource.Project(tenant, project), Action.ADMIN);
        webhooks.delete(tenant, project, authority.contextOf(request), normalizeName(name));
        return ResponseEntity.noContent().build();
    }

    // ─── Admin Trigger ────────────────────────────────────────────────────

    /**
     * Admin trigger from the Web-UI. JWT-authenticated, so we know who
     * fired it — the caller's username goes into the workflow's
     * {@code startedBy} for audit. The request body is optional; when
     * present its {@code payload} field is forwarded to the workflow
     * under {@code params.payload}, identical to the public POST path.
     *
     * <p>Skips bearer-auth and {@code methods:}-whitelist enforcement —
     * the public trigger path remains the contract for external systems.
     */
    @PostMapping("/events/{name}/trigger")
    public EventTriggerResponse triggerEvent(
            @PathVariable("tenant") String tenant,
            @PathVariable("project") String project,
            @PathVariable("name") String name,
            @RequestBody(required = false) @Nullable AdminTriggerRequest body,
            HttpServletRequest request) {
        authority.enforce(request, new Resource.Project(tenant, project), Action.WRITE);
        String norm = normalizeName(name);
        String triggeredBy = authority.contextOf(request).subjectId();
        Object payload = body == null ? null : body.payload();

        UrsaEventService.UrsaEventTriggerResult result =
                eventService.triggerAdmin(tenant, project, norm, payload, triggeredBy);
        // `result.output()` is already withheld by triggerAdmin when the
        // event sets outputToAgents:false — this surface skips the bearer
        // check too, so it falls under the same rule.
        return new EventTriggerResponse(norm, result.workflowName(), result.workflowRunId(), result.output());
    }

    /**
     * Admin trigger body. Only {@code payload} is meaningful — it
     * mirrors the JSON body shape of the public POST endpoint.
     */
    public record AdminTriggerRequest(@Nullable Object payload) {}

    // ─── Mappers ──────────────────────────────────────────────────────────

    static EventSummary toSummary(ResolvedUrsaEvent r) {
        List<String> methods = r.methods().isEmpty() ? null : new ArrayList<>(r.methods());
        return EventSummary.builder()
                .name(r.name())
                .description(r.description())
                .workflow(r.workflow())
                .enabled(r.enabled())
                .methods(methods)
                .authConfigured(r.authenticated())
                .authType(r.requiresAuth() ? "bearer" : r.signature() != null ? "signature" : "none")
                .source(r.source())
                .tags(r.tags().isEmpty() ? null : r.tags())
                .from(r.from())
                .build();
    }

    private static EventDto toDto(ResolvedUrsaEvent r) {
        List<String> methods = r.methods().isEmpty() ? null : new ArrayList<>(r.methods());
        Map<String, Object> params = r.params().isEmpty() ? null : r.params();
        // Redact an inline auth.token literal from the returned YAML: getEvent is
        // gated on READ only, and a project-READ user could otherwise lift the
        // bearer secret from the raw yaml and replay it against the JWT-free
        // public trigger endpoint (READ→fire escalation). tokenSetting-based
        // events carry no literal here and are unaffected.
        String yaml = r.yaml();
        if (yaml != null && r.tokenLiteral() != null && !r.tokenLiteral().isBlank()) {
            yaml = yaml.replace(r.tokenLiteral(), "***REDACTED***");
        }
        return EventDto.builder()
                .name(r.name())
                .yaml(yaml)
                .source(r.source())
                .description(r.description())
                .workflow(r.workflow())
                .enabled(r.enabled())
                .methods(methods)
                .authConfigured(r.authenticated())
                .authType(r.requiresAuth() ? "bearer" : r.signature() != null ? "signature" : "none")
                .params(params)
                .runAs(r.runAs())
                .tags(r.tags().isEmpty() ? null : r.tags())
                .build();
    }

    private static String normalizeName(String name) {
        if (name == null || name.isBlank()) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Event name must not be blank");
        }
        return name.trim().toLowerCase(Locale.ROOT);
    }
}
