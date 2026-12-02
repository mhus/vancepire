package de.mhus.vance.brain.insights;

import de.mhus.vance.api.addon.AddonInsightDto;
import de.mhus.vance.api.insights.ActiveSkillInsightsDto;
import de.mhus.vance.api.insights.CacheStatsDto;
import de.mhus.vance.api.insights.CacheStatsProviderDto;
import de.mhus.vance.api.insights.ChatMessageInsightsDto;
import de.mhus.vance.api.insights.EffectiveRecipeDto;
import de.mhus.vance.api.insights.EffectiveToolDto;
import de.mhus.vance.api.insights.MarvinNodeInsightsDto;
import de.mhus.vance.api.insights.MemoryInsightsDto;
import de.mhus.vance.api.insights.ModelDetailInsightsDto;
import de.mhus.vance.api.insights.ModelInsightsDto;
import de.mhus.vance.api.insights.PendingMessageInsightsDto;
import de.mhus.vance.api.insights.PrakRunInsightsDto;
import de.mhus.vance.api.insights.SessionClientToolsDto;
import de.mhus.vance.api.insights.SessionInsightsDto;
import de.mhus.vance.api.insights.ThinkProcessInsightsDto;
import de.mhus.vance.api.insights.ToolUsageEntryInsightsDto;
import de.mhus.vance.api.insights.ToolUsageRoleInsightsDto;
import de.mhus.vance.api.insights.TrillianInsightsDto;
import de.mhus.vance.api.insights.ZarniwoopInsightsDto;
import de.mhus.vance.api.llmtrace.LlmTraceDto;
import de.mhus.vance.api.llmtrace.LlmTraceListResponse;
import de.mhus.vance.api.session.SessionStatus;
import de.mhus.vance.api.toolhealth.ToolHealthClassification;
import de.mhus.vance.api.toolhealth.ToolHealthCooldownDto;
import de.mhus.vance.api.toolhealth.ToolHealthEntryDto;
import de.mhus.vance.api.toolhealth.ToolHealthScope;
import de.mhus.vance.brain.ai.ModelCatalog;
import de.mhus.vance.brain.ai.ModelInfo;
import de.mhus.vance.brain.ai.ModelInsightsService;
import de.mhus.vance.brain.permission.RequestAuthority;
import de.mhus.vance.brain.recipe.RecipeLoader;
import de.mhus.vance.brain.recipe.ResolvedRecipe;
import de.mhus.vance.brain.servertool.ServerToolService;
import de.mhus.vance.brain.tools.BuiltInToolSource;
import de.mhus.vance.brain.tools.client.ClientToolRegistry;
import de.mhus.vance.brain.trillian.TrillianInsightsService;
import de.mhus.vance.brain.zarniwoop.ZarniwoopGateService;
import de.mhus.vance.brain.zarniwoop.ZarniwoopInsightsService;
import de.mhus.vance.shared.addon.AddonInsightsService;
import de.mhus.vance.shared.chat.ChatMessageDocument;
import de.mhus.vance.shared.chat.ChatMessageService;
import de.mhus.vance.shared.enginemessage.EngineMessageDocument;
import de.mhus.vance.shared.enginemessage.EngineMessageService;
import de.mhus.vance.shared.home.HomeBootstrapService;
import de.mhus.vance.shared.llmtrace.LlmTraceDocument;
import de.mhus.vance.shared.llmtrace.LlmTraceService;
import de.mhus.vance.shared.marvin.MarvinNodeDocument;
import de.mhus.vance.shared.marvin.MarvinNodeService;
import de.mhus.vance.shared.memory.MemoryDocument;
import de.mhus.vance.shared.memory.MemoryService;
import de.mhus.vance.shared.permission.Action;
import de.mhus.vance.shared.permission.Resource;
import de.mhus.vance.shared.prak.audit.PrakRunRecord;
import de.mhus.vance.shared.prak.audit.PrakRunService;
import de.mhus.vance.shared.project.ProjectService;
import de.mhus.vance.shared.servertool.ServerToolConfig;
import de.mhus.vance.shared.servertool.ServerToolLoader;
import de.mhus.vance.shared.session.SessionDocument;
import de.mhus.vance.shared.session.SessionService;
import de.mhus.vance.shared.session.exchange.SessionExchangeService;
import de.mhus.vance.shared.session.exchange.SessionExportEmitter;
import de.mhus.vance.shared.skill.ActiveSkillRefEmbedded;
import de.mhus.vance.shared.thinkprocess.ThinkProcessDocument;
import de.mhus.vance.shared.thinkprocess.ThinkProcessService;
import de.mhus.vance.shared.toolhealth.ToolHealthCooldown;
import de.mhus.vance.shared.toolhealth.ToolHealthDocument;
import de.mhus.vance.shared.toolhealth.ToolHealthService;
import de.mhus.vance.toolpack.Tool;
import de.mhus.vance.toolpack.research.SearchScope;
import jakarta.servlet.http.HttpServletRequest;
import java.io.OutputStream;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.EnumSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.jspecify.annotations.Nullable;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.web.servlet.mvc.method.annotation.StreamingResponseBody;
import tools.jackson.databind.ObjectMapper;

/**
 * Read-only inspection of sessions, think-processes, chat history,
 * memory entries and Marvin task-trees. Diagnostic UI surface — no
 * mutating endpoints belong here.
 *
 * <p>Tenant in the path is validated by
 * {@link de.mhus.vance.brain.access.BrainAccessFilter} against the
 * JWT's {@code tid} claim before requests reach this controller.
 * Each per-record endpoint additionally checks that the record's own
 * {@code tenantId} matches the path tenant — Mongo ids are global, so
 * this prevents cross-tenant probing via hand-crafted ids.
 */
@RestController
@RequestMapping("/brain/{tenant}/admin")
@RequiredArgsConstructor
@Slf4j
public class InsightsAdminController {

    private final SessionService sessionService;
    private final ThinkProcessService thinkProcessService;
    private final ChatMessageService chatMessageService;
    private final MemoryService memoryService;
    private final MarvinNodeService marvinNodeService;
    private final LlmTraceService llmTraceService;
    private final ModelCatalog modelCatalog;
    private final ModelInsightsService modelInsightsService;
    private final EngineMessageService engineMessageService;
    private final RecipeLoader recipeLoader;
    private final ServerToolService serverToolService;
    private final ServerToolLoader serverToolLoader;
    private final BuiltInToolSource builtInToolSource;
    private final ClientToolRegistry clientToolRegistry;
    private final ProjectService projectService;
    private final PrakRunService prakRunService;
    private final AddonInsightsService addonInsightsService;
    private final ToolHealthService toolHealthService;
    private final de.mhus.vance.shared.toolusage.ToolUsageService toolUsageService;
    private final ZarniwoopInsightsService zarniwoopInsightsService;
    private final ZarniwoopGateService zarniwoopGateService;
    private final SessionExchangeService sessionExchangeService;
    private final TrillianInsightsService trillianInsightsService;
    private final RequestAuthority authority;
    private final ObjectMapper objectMapper;

    // ─── Sessions ──────────────────────────────────────────────────────────

    @GetMapping("/sessions")
    public List<SessionInsightsDto> listSessions(
            @PathVariable("tenant") String tenant,
            @RequestParam(value = "projectId", required = false) @Nullable String projectId,
            @RequestParam(value = "userId", required = false) @Nullable String userId,
            @RequestParam(value = "status", required = false) @Nullable String status,
            @RequestParam(value = "offset", required = false, defaultValue = "0") int offset,
            @RequestParam(value = "limit", required = false, defaultValue = "200") int limit,
            HttpServletRequest httpRequest) {

        authority.enforce(httpRequest, new Resource.Tenant(tenant), Action.ADMIN);

        // status semantics: blank → the active view (all non-CLOSED, so
        // closed sessions stay hidden by default); "all" → every status
        // incl. CLOSED; otherwise a comma-separated set of explicit status
        // names (e.g. "INIT,RUNNING,IDLE" for the live view). Unknown names
        // are skipped — an all-unknown value falls back to the active view.
        Set<SessionStatus> statuses = parseStatusFilter(status);
        int cappedLimit = Math.min(Math.max(1, limit), 500);
        List<SessionDocument> sessions =
                sessionService.listForInsights(tenant, userId, projectId, statuses, Math.max(0, offset), cappedLimit);

        // Already sorted (lastActivityAt desc) and sliced at the DB.
        return sessions.stream().map(s -> toListDto(tenant, s)).toList();
    }

    /**
     * Parses the {@code status} query parameter of {@link
     * #listSessions} into a status set: comma-separated status names
     * ({@code INIT,RUNNING,IDLE}), or {@code all} for every status.
     * Blank or all-unknown input returns {@code null}, which the query
     * reads as the active view (everything non-CLOSED).
     */
    static @Nullable Set<SessionStatus> parseStatusFilter(@Nullable String status) {
        if (status == null || status.isBlank()) {
            return null;
        }
        if ("all".equalsIgnoreCase(status.trim())) {
            return EnumSet.allOf(SessionStatus.class);
        }
        EnumSet<SessionStatus> parsed = EnumSet.noneOf(SessionStatus.class);
        for (String token : status.split(",")) {
            SessionStatus named = parseStatusName(token.trim());
            if (named != null) {
                parsed.add(named);
            }
        }
        return parsed.isEmpty() ? null : parsed;
    }

    private static @Nullable SessionStatus parseStatusName(String name) {
        try {
            return SessionStatus.valueOf(name.toUpperCase(Locale.ROOT));
        } catch (IllegalArgumentException unknown) {
            return null;
        }
    }

    @GetMapping("/sessions/{sessionId}")
    public SessionInsightsDto getSession(
            @PathVariable("tenant") String tenant,
            @PathVariable("sessionId") String sessionId,
            HttpServletRequest httpRequest) {
        SessionDocument doc = sessionService
                .findBySessionId(sessionId)
                .filter(s -> tenant.equals(s.getTenantId()))
                .orElseThrow(() ->
                        new ResponseStatusException(HttpStatus.NOT_FOUND, "Session '" + sessionId + "' not found"));
        authority.enforce(
                httpRequest, new Resource.Session(tenant, doc.getProjectId(), doc.getSessionId()), Action.ADMIN);
        return toListDto(tenant, doc);
    }

    @GetMapping("/sessions/{sessionId}/processes")
    public List<ThinkProcessInsightsDto> listProcesses(
            @PathVariable("tenant") String tenant,
            @PathVariable("sessionId") String sessionId,
            HttpServletRequest httpRequest) {
        // Verify the session exists in this tenant before walking processes —
        // otherwise a wrong sessionId silently returns [].
        SessionDocument session = sessionService
                .findBySessionId(sessionId)
                .filter(s -> tenant.equals(s.getTenantId()))
                .orElseThrow(() ->
                        new ResponseStatusException(HttpStatus.NOT_FOUND, "Session '" + sessionId + "' not found"));
        authority.enforce(
                httpRequest,
                new Resource.Session(tenant, session.getProjectId(), session.getSessionId()),
                Action.ADMIN);

        return thinkProcessService.findBySession(tenant, sessionId).stream()
                .sorted(Comparator.comparing(
                        ThinkProcessDocument::getCreatedAt, Comparator.nullsLast(Comparator.naturalOrder())))
                .map(this::toDto)
                .toList();
    }

    /**
     * Stream every Mongo record that belongs to this session as a single
     * JSON-lines (NDJSON) file. One header line ({@code session_meta})
     * followed by every {@code process}, {@code message}, {@code memory},
     * {@code llm_trace}, {@code marvin_node} and {@code prak_run} row
     * sorted by timestamp ascending. Used by ops / users to ship a
     * self-contained snapshot for external problem analysis.
     *
     * <p>Allowed for running sessions too — Mongo reads are non-locking
     * and a sub-second snapshot drift is acceptable for diagnostics.
     */
    @GetMapping(value = "/sessions/{sessionId}/export.jsonl", produces = "application/x-ndjson")
    public ResponseEntity<StreamingResponseBody> exportSession(
            @PathVariable("tenant") String tenant,
            @PathVariable("sessionId") String sessionId,
            HttpServletRequest httpRequest) {

        SessionDocument session = sessionService
                .findBySessionId(sessionId)
                .filter(s -> tenant.equals(s.getTenantId()))
                .orElseThrow(() ->
                        new ResponseStatusException(HttpStatus.NOT_FOUND, "Session '" + sessionId + "' not found"));
        authority.enforce(
                httpRequest,
                new Resource.Session(tenant, session.getProjectId(), session.getSessionId()),
                Action.ADMIN);

        // Hydration of the export graph lives in the shared exchange
        // service (single home).
        SessionExportEmitter.ExportData data = sessionExchangeService.collectExport(session);

        String filename = SessionExportEmitter.buildExportFilename(sessionId, Instant.now());
        StreamingResponseBody body = (OutputStream out) -> SessionExportEmitter.write(out, objectMapper, data);

        return ResponseEntity.ok()
                .contentType(MediaType.parseMediaType("application/x-ndjson"))
                .header("Content-Disposition", "attachment; filename=\"" + filename + "\"")
                .body(body);
    }

    // ─── Trillian ────────────────────────────────────────────────────────────

    /**
     * Every live Trillian pair of the tenant — the Trillian tab's state
     * image. Read-only: pause/resume live on the Trillian loop controller,
     * so this surface stays readable as read-only.
     */
    @GetMapping("/trillian")
    public List<TrillianInsightsDto> listTrillian(
            @PathVariable("tenant") String tenant, HttpServletRequest httpRequest) {
        authority.enforce(httpRequest, new Resource.Tenant(tenant), Action.ADMIN);
        return trillianInsightsService.listAll(tenant);
    }

    // ─── Processes ─────────────────────────────────────────────────────────

    @GetMapping("/processes/{processId}")
    public ThinkProcessInsightsDto getProcess(
            @PathVariable("tenant") String tenant,
            @PathVariable("processId") String processId,
            HttpServletRequest httpRequest) {
        ThinkProcessDocument process = loadProcess(tenant, processId);
        authority.enforce(httpRequest, processResource(process), Action.ADMIN);
        return toDto(process);
    }

    @GetMapping("/processes/{processId}/chat")
    public List<ChatMessageInsightsDto> listChat(
            @PathVariable("tenant") String tenant,
            @PathVariable("processId") String processId,
            HttpServletRequest httpRequest) {
        ThinkProcessDocument process = loadProcess(tenant, processId);
        authority.enforce(httpRequest, processResource(process), Action.ADMIN);
        List<ChatMessageDocument> messages =
                chatMessageService.history(tenant, process.getSessionId(), process.getId());
        return messages.stream().map(InsightsAdminController::toDto).toList();
    }

    @GetMapping("/processes/{processId}/memory")
    public List<MemoryInsightsDto> listMemory(
            @PathVariable("tenant") String tenant,
            @PathVariable("processId") String processId,
            HttpServletRequest httpRequest) {
        ThinkProcessDocument process = loadProcess(tenant, processId);
        authority.enforce(httpRequest, processResource(process), Action.ADMIN);
        List<MemoryDocument> memories = memoryService.listByProcess(tenant, process.getId());
        return memories.stream()
                .sorted(Comparator.comparing(
                        MemoryDocument::getCreatedAt, Comparator.nullsLast(Comparator.naturalOrder())))
                .map(InsightsAdminController::toDto)
                .toList();
    }

    /**
     * Prak-run audit-trail for one process — drives the Insights
     * "Prak Runs" tab. Empty list when {@code vance.prak.sideChannelEnabled}
     * is off (no runs ever written) or the process never compacted.
     * Newest first, capped at 100 rows.
     */
    @GetMapping("/processes/{processId}/prak-runs")
    public List<PrakRunInsightsDto> listPrakRuns(
            @PathVariable("tenant") String tenant,
            @PathVariable("processId") String processId,
            HttpServletRequest httpRequest) {
        ThinkProcessDocument process = loadProcess(tenant, processId);
        authority.enforce(httpRequest, processResource(process), Action.ADMIN);
        return prakRunService.listByProcess(tenant, process.getId(), 100).stream()
                .map(InsightsAdminController::toDto)
                .toList();
    }

    @GetMapping("/processes/{processId}/marvin-tree")
    public List<MarvinNodeInsightsDto> listMarvinTree(
            @PathVariable("tenant") String tenant,
            @PathVariable("processId") String processId,
            HttpServletRequest httpRequest) {
        ThinkProcessDocument process = loadProcess(tenant, processId);
        authority.enforce(httpRequest, processResource(process), Action.ADMIN);
        // Tree is only meaningful for marvin processes; for other engines we
        // simply return an empty list rather than 404, so the client can
        // unconditionally fetch the tab without conditional logic.
        return marvinNodeService.listAll(process.getId()).stream()
                .map(InsightsAdminController::toDto)
                .toList();
    }

    /**
     * Paginated LLM-trace history for one process — drives the
     * Insights "LLM Trace" tab. Empty list when {@code tracing.llm}
     * was off when the process ran (no rows ever written) or after
     * MongoDB's TTL evicted them. Newest entries first; the UI groups
     * by {@code turnId} client-side.
     *
     * @param page  zero-based, default 0
     * @param size  page size, capped server-side at 200
     */
    @GetMapping("/processes/{processId}/llm-traces")
    public LlmTraceListResponse listLlmTraces(
            @PathVariable("tenant") String tenant,
            @PathVariable("processId") String processId,
            @RequestParam(name = "page", defaultValue = "0") int page,
            @RequestParam(name = "size", defaultValue = "50") int size,
            HttpServletRequest httpRequest) {
        ThinkProcessDocument process = loadProcess(tenant, processId);
        authority.enforce(httpRequest, processResource(process), Action.ADMIN);
        org.springframework.data.domain.Page<LlmTraceDocument> result =
                llmTraceService.listByProcess(tenant, process.getId(), page, size);
        List<LlmTraceDto> items =
                result.getContent().stream().map(InsightsAdminController::toDto).toList();
        return LlmTraceListResponse.builder()
                .items(items)
                .page(result.getNumber())
                .pageSize(result.getSize())
                .totalCount(result.getTotalElements())
                .build();
    }

    /**
     * Aggregated prompt-cache statistics for one process: input / output /
     * cache-creation / cache-read tokens summed over every OUTPUT trace row,
     * the labeled estimate for unitemized caches, a hit-rate fraction, and a
     * per-wire slice answering "which provider produced these numbers?".
     * Drives the Insights "is caching paying off here?" view. See
     * {@code specification/public/prompt-caching.md} §10.4.
     */
    @GetMapping("/processes/{processId}/cache-stats")
    public CacheStatsDto getCacheStats(
            @PathVariable("tenant") String tenant,
            @PathVariable("processId") String processId,
            HttpServletRequest httpRequest) {
        ThinkProcessDocument process = loadProcess(tenant, processId);
        authority.enforce(httpRequest, processResource(process), Action.ADMIN);
        LlmTraceService.CacheStatsAccumulator acc = llmTraceService.cacheStatsByProcess(tenant, process.getId());
        List<CacheStatsProviderDto> providers =
                new ArrayList<>(acc.byProviderModel().size());
        for (Map.Entry<String, LlmTraceService.CacheStatsAccumulator> entry :
                acc.byProviderModel().entrySet()) {
            LlmTraceService.CacheStatsAccumulator slice = entry.getValue();
            providers.add(CacheStatsProviderDto.builder()
                    .providerModel(entry.getKey().isEmpty() ? null : entry.getKey())
                    .roundTrips(slice.roundTrips())
                    .inputTokens(slice.inputTokens())
                    .outputTokens(slice.outputTokens())
                    .cacheCreationInputTokens(slice.cacheCreationInputTokens())
                    .cacheReadInputTokens(slice.cacheReadInputTokens())
                    .implicitCacheReadTokens(slice.implicitCacheReadTokens())
                    .hitRate(slice.hitRate())
                    .minCacheableInputTokens(minCacheableInputTokens(process, entry.getKey()))
                    .build());
        }
        return CacheStatsDto.builder()
                .roundTrips(acc.roundTrips())
                .inputTokens(acc.inputTokens())
                .outputTokens(acc.outputTokens())
                .cacheCreationInputTokens(acc.cacheCreationInputTokens())
                .cacheReadInputTokens(acc.cacheReadInputTokens())
                .implicitCacheReadTokens(acc.implicitCacheReadTokens())
                .hitRate(acc.hitRate())
                .hitRateIncludingEstimate(acc.hitRateIncludingEstimate())
                .providers(providers)
                .build();
    }

    /**
     * The catalog's cacheable-prompt floor for a trace row's
     * {@code providerModel} ({@code instance:model}), or {@code null} when the
     * catalog has no entry for that wire. Then the UI cannot tell "too small
     * to cache" from "provider reports no cache tokens" and says nothing
     * rather than guessing.
     */
    private @Nullable Integer minCacheableInputTokens(ThinkProcessDocument process, String providerModel) {
        if (providerModel == null || providerModel.isBlank()) {
            return null;
        }
        int sep = providerModel.indexOf(':');
        if (sep <= 0 || sep == providerModel.length() - 1) {
            return null;
        }
        return modelCatalog
                .lookup(
                        process.getTenantId(),
                        process.getProjectId(),
                        providerModel.substring(0, sep),
                        providerModel.substring(sep + 1))
                .map(ModelInfo::minCacheableInputTokens)
                .orElse(null);
    }

    // ─── Authorization helpers ─────────────────────────────────────────────

    private ThinkProcessDocument loadProcess(String tenant, String processId) {
        return thinkProcessService
                .findById(processId)
                .filter(p -> tenant.equals(p.getTenantId()))
                .orElseThrow(() ->
                        new ResponseStatusException(HttpStatus.NOT_FOUND, "Process '" + processId + "' not found"));
    }

    private static Resource.ThinkProcess processResource(ThinkProcessDocument p) {
        return new Resource.ThinkProcess(
                p.getTenantId(), p.getProjectId(), p.getSessionId(), p.getId() == null ? "" : p.getId());
    }

    // ─── Mapping helpers ───────────────────────────────────────────────────

    private SessionInsightsDto toListDto(String tenant, SessionDocument s) {
        Integer count = null;
        // Counting is cheap (collection-scan one tenant+sessionId index hit) but
        // we skip it for closed sessions since they can't grow further.
        try {
            count = thinkProcessService.findBySession(tenant, s.getSessionId()).size();
        } catch (RuntimeException e) {
            log.debug("processCount lookup failed for session {}: {}", s.getSessionId(), e.toString());
        }
        return SessionInsightsDto.builder()
                .id(s.getId())
                .sessionId(s.getSessionId())
                .userId(s.getUserId())
                .projectId(s.getProjectId())
                .displayName(s.getDisplayName())
                .profile(s.getProfile() == null ? "" : s.getProfile())
                .clientVersion(s.getClientVersion())
                .clientName(s.getClientName())
                .status(s.getStatus() == null ? "" : s.getStatus().name())
                .allowMultipleClients(s.isAllowMultipleClients())
                .boundConnectionId(s.getBoundConnectionId())
                .chatProcessId(s.getChatProcessId())
                .createdAt(s.getCreatedAt())
                .lastActivityAt(s.getLastActivityAt())
                .firstUserMessage(s.getFirstUserMessage())
                .lastMessagePreview(s.getLastMessagePreview())
                .lastMessageRole(s.getLastMessageRole())
                .lastMessageAt(s.getLastMessageAt())
                .processCount(count)
                .build();
    }

    private ThinkProcessInsightsDto toDto(ThinkProcessDocument p) {
        return ThinkProcessInsightsDto.builder()
                .id(p.getId())
                .sessionId(p.getSessionId())
                .name(p.getName())
                .title(p.getTitle())
                .thinkEngine(p.getThinkEngine())
                .thinkEngineVersion(p.getThinkEngineVersion())
                .goal(p.getGoal())
                .recipeName(p.getRecipeName())
                .status(p.getStatus() == null ? "" : p.getStatus().name())
                .parentProcessId(p.getParentProcessId())
                .engineParams(new LinkedHashMap<>(p.getEngineParams()))
                .activeSkills(p.getActiveSkills().stream()
                        .map(InsightsAdminController::toDto)
                        .toList())
                .pendingMessages(engineMessageService.drainInbox(p.getId()).stream()
                        .map(InsightsAdminController::toDto)
                        .toList())
                .createdAt(p.getCreatedAt())
                .updatedAt(p.getUpdatedAt())
                .build();
    }

    private static ActiveSkillInsightsDto toDto(ActiveSkillRefEmbedded a) {
        return ActiveSkillInsightsDto.builder()
                .name(a.getName())
                .resolvedFromScope(
                        a.getResolvedFromScope() == null
                                ? null
                                : a.getResolvedFromScope().name())
                .oneShot(a.isOneShot())
                .fromRecipe(a.isFromRecipe())
                .activatedAt(a.getActivatedAt())
                .build();
    }

    private static PendingMessageInsightsDto toDto(EngineMessageDocument m) {
        Map<String, Object> payload = new LinkedHashMap<>();
        putIfNotNull(payload, "content", m.getContent());
        putIfNotNull(payload, "messageId", m.getMessageId());
        putIfNotNull(payload, "senderProcessId", m.getSenderProcessId());
        putIfNotNull(payload, "deliveredAt", m.getDeliveredAt());
        putIfNotNull(payload, "drainedAt", m.getDrainedAt());
        putIfNotNull(payload, "sourceProcessId", m.getSourceProcessId());
        putIfNotNull(payload, "eventType", m.getEventType());
        putIfNotNull(payload, "toolCallId", m.getToolCallId());
        putIfNotNull(payload, "toolName", m.getToolName());
        putIfNotNull(payload, "toolStatus", m.getToolStatus());
        putIfNotNull(payload, "error", m.getError());
        putIfNotNull(payload, "command", m.getCommand());
        putIfNotNull(payload, "inboxItemId", m.getInboxItemId());
        putIfNotNull(payload, "inboxItemType", m.getInboxItemType());
        putIfNotNull(payload, "inboxAnswer", m.getInboxAnswer());
        putIfNotNull(payload, "sourceEddieProcessId", m.getSourceEddieProcessId());
        putIfNotNull(payload, "peerUserId", m.getPeerUserId());
        putIfNotNull(payload, "peerEventType", m.getPeerEventType());
        if (m.getPayload() != null && !m.getPayload().isEmpty()) {
            payload.put("data", m.getPayload());
        }
        return PendingMessageInsightsDto.builder()
                .type(m.getType() == null ? "" : m.getType().name())
                .at(m.getCreatedAt())
                .fromUser(m.getFromUser())
                .payload(payload)
                .build();
    }

    private static void putIfNotNull(Map<String, Object> map, String key, @Nullable Object value) {
        if (value != null) map.put(key, value instanceof Enum<?> e ? e.name() : value);
    }

    private static ChatMessageInsightsDto toDto(ChatMessageDocument c) {
        return ChatMessageInsightsDto.builder()
                .id(c.getId())
                .role(c.getRole())
                .content(c.getContent())
                .archivedInMemoryId(c.getArchivedInMemoryId())
                .tags(c.getTags() == null ? new ArrayList<>() : new ArrayList<>(c.getTags()))
                .createdAt(c.getCreatedAt())
                .build();
    }

    private static MemoryInsightsDto toDto(MemoryDocument m) {
        return MemoryInsightsDto.builder()
                .id(m.getId())
                .kind(m.getKind() == null ? "" : m.getKind().name())
                .title(m.getTitle())
                .content(m.getContent())
                .sourceRefs(new ArrayList<>(m.getSourceRefs()))
                .metadata(new LinkedHashMap<>(m.getMetadata()))
                .supersededByMemoryId(m.getSupersededByMemoryId())
                .supersededAt(m.getSupersededAt())
                .createdAt(m.getCreatedAt())
                .build();
    }

    private static PrakRunInsightsDto toDto(PrakRunRecord r) {
        return PrakRunInsightsDto.builder()
                .id(r.getId())
                .runId(r.getRunId())
                .trigger(r.getTrigger())
                .windowFromTurnId(r.getWindowFromTurnId())
                .windowToTurnId(r.getWindowToTurnId())
                .windowMessages(r.getWindowMessages())
                .rawItemCount(r.getRawItemCount())
                .finalItemCount(r.getFinalItemCount())
                .droppedNoEvidence(r.getDroppedNoEvidence())
                .droppedLowConfidence(r.getDroppedLowConfidence())
                .droppedBySupersedeWithinBatch(r.getDroppedBySupersedeWithinBatch())
                .duplicatesMerged(r.getDuplicatesMerged())
                .confidencePenalised(r.getConfidencePenalised())
                .hardCapTriggered(r.isHardCapTriggered())
                .evidenceCoverage(r.getEvidenceCoverage())
                .lowCoverage(r.isLowCoverage())
                .strengthOverrides(r.getStrengthOverrides())
                .strengthTagsModified(r.getStrengthTagsModified())
                .promoted(r.getPromoted())
                .inboxOffered(r.getInboxOffered())
                .skipped(r.getSkipped())
                .refreshed(r.getRefreshed())
                .affectsResolved(r.getAffectsResolved())
                .affectsDeferred(r.getAffectsDeferred())
                .persistedMemoryIds(new ArrayList<>(r.getPersistedMemoryIds()))
                .model(r.getModel())
                .durationMs(r.getDurationMs())
                .createdAt(r.getCreatedAt())
                .build();
    }

    private static MarvinNodeInsightsDto toDto(MarvinNodeDocument n) {
        return MarvinNodeInsightsDto.builder()
                .id(n.getId())
                .parentId(n.getParentId())
                .position(n.getPosition())
                .goal(n.getGoal())
                .taskKind(n.getTaskKind() == null ? "" : n.getTaskKind().name())
                .status(n.getStatus() == null ? "" : n.getStatus().name())
                .taskSpec(new LinkedHashMap<>(n.getTaskSpec()))
                .artifacts(new LinkedHashMap<>(n.getArtifacts()))
                .failureReason(n.getFailureReason())
                .spawnedProcessId(n.getSpawnedProcessId())
                .inboxItemId(n.getInboxItemId())
                .createdAt(n.getCreatedAt())
                .startedAt(n.getStartedAt())
                .completedAt(n.getCompletedAt())
                .build();
    }

    /**
     * Maps {@link LlmTraceDocument} to its wire-DTO. The {@code direction}
     * enum is rendered as a lower-case string so the UI can switch on
     * it without importing the server-side enum.
     */
    private static LlmTraceDto toDto(LlmTraceDocument t) {
        return LlmTraceDto.builder()
                .id(t.getId())
                .tenantId(t.getTenantId() == null ? "" : t.getTenantId())
                .projectId(t.getProjectId())
                .sessionId(t.getSessionId())
                .processId(t.getProcessId() == null ? "" : t.getProcessId())
                .engine(t.getEngine())
                .turnId(t.getTurnId())
                .sequence(t.getSequence())
                .direction(
                        t.getDirection() == null ? "" : t.getDirection().name().toLowerCase())
                .role(t.getRole())
                .content(t.getContent())
                .toolName(t.getToolName())
                .toolCallId(t.getToolCallId())
                .modelAlias(t.getModelAlias())
                .providerModel(t.getProviderModel())
                .tokensIn(t.getTokensIn())
                .tokensOut(t.getTokensOut())
                .cacheCreationInputTokens(t.getCacheCreationInputTokens())
                .cacheReadInputTokens(t.getCacheReadInputTokens())
                .toolsCount(t.getToolsCount())
                .toolsBytes(t.getToolsBytes())
                .elapsedMs(t.getElapsedMs())
                .createdAt(t.getCreatedAt())
                .build();
    }

    // ─── Project-level effective config (Recipes / Tools) ──────────────────

    /**
     * Effective recipe list for a project. Cascade-resolved
     * ({@code project → _tenant → bundled}); each entry carries its
     * source so the UI can render the origin badge.
     */
    @GetMapping("/projects/{project}/insights/recipes")
    public List<EffectiveRecipeDto> listEffectiveRecipes(
            @PathVariable("tenant") String tenant,
            @PathVariable("project") String project,
            HttpServletRequest httpRequest) {
        authority.enforce(httpRequest, new Resource.Project(tenant, project), Action.READ);
        List<ResolvedRecipe> resolved = recipeLoader.listAll(tenant, project);
        List<EffectiveRecipeDto> out = new ArrayList<>(resolved.size());
        for (ResolvedRecipe r : resolved) {
            out.add(EffectiveRecipeDto.builder()
                    .name(r.name())
                    .description(r.description())
                    .engine(r.engine())
                    .source(r.source().name())
                    .paramsCount(r.params() == null ? 0 : r.params().size())
                    .hasPromptPrefix(
                            r.promptPrefix() != null && !r.promptPrefix().isBlank())
                    .allowedToolsAdd(r.allowedToolsAdd())
                    .allowedToolsRemove(r.allowedToolsRemove())
                    .defaultActiveSkills(r.defaultActiveSkills())
                    .allowedSkills(r.allowedSkills())
                    .locked(r.locked())
                    .tags(r.tags())
                    .profileKeys(
                            r.profiles() == null
                                    ? List.of()
                                    : new ArrayList<>(r.profiles().keySet()))
                    .build());
        }
        out.sort(Comparator.comparing(EffectiveRecipeDto::getName));
        return out;
    }

    /**
     * The project's merged model catalog — every modality, unfiltered,
     * with the verdicts that decide whether a model can be used there —
     * plus the {@code ai.alias.*} settings resolved in the project and
     * its default model.
     */
    @GetMapping("/projects/{project}/insights/models")
    public ModelInsightsDto modelInsights(
            @PathVariable("tenant") String tenant,
            @PathVariable("project") String project,
            HttpServletRequest httpRequest) {
        authority.enforce(httpRequest, new Resource.Project(tenant, project), Action.READ);
        return modelInsightsService.overview(tenant, project);
    }

    /**
     * Every catalog field of one model and its provider sidecar, each with
     * the cascade layer it came from. {@code spec} is
     * {@code providerInstance:modelName} — a query parameter, because model
     * names carry slashes (HF style) and colons (Ollama tags).
     */
    @GetMapping("/projects/{project}/insights/models/detail")
    public ModelDetailInsightsDto modelDetailInsights(
            @PathVariable("tenant") String tenant,
            @PathVariable("project") String project,
            @RequestParam("spec") String spec,
            HttpServletRequest httpRequest) {
        authority.enforce(httpRequest, new Resource.Project(tenant, project), Action.READ);
        return modelInsightsService
                .detail(tenant, project, spec)
                .orElseThrow(() -> new ResponseStatusException(
                        HttpStatus.NOT_FOUND, "Model '" + spec + "' is not in the model catalog of this project"));
    }

    /**
     * Effective tool list for a project. Walks the same cascade the
     * runtime dispatcher walks ({@code BUILTIN → _tenant → project})
     * and attributes each surviving entry to its innermost layer.
     * Disabled inner-layer documents trigger {@code disabledByInnerLayer=true}
     * on the otherwise hidden entry instead of dropping it silently —
     * this is the diagnostic value the insights tab exists for.
     */
    /**
     * Search/research provider instances assembled for the project,
     * with the current availability verdict, a free-text status line
     * from the protocol (Serper credits, Wikipedia "no quota meter"
     * etc.) and the in-memory invocation counter. Read-only —
     * everything writeable lives in {@code _vance/config/research/}
     * settings under the standard cascade editor.
     */
    @GetMapping("/projects/{project}/insights/zarniwoop")
    public List<ZarniwoopInsightsDto> listZarniwoopInstances(
            @PathVariable("tenant") String tenant,
            @PathVariable("project") String project,
            @RequestParam(name = "refresh", defaultValue = "false") boolean refresh,
            HttpServletRequest httpRequest) {
        authority.enforce(httpRequest, new Resource.Project(tenant, project), Action.READ);
        // Without this the tab's Reload button re-issues the same request into
        // the same five-minute factory cache — the operator sees no change and
        // suspects their settings.
        return zarniwoopInsightsService.listInstances(tenant, project, refresh);
    }

    /**
     * Measured tool demand of a project, grouped by role. The role is the
     * recipe a process ran under (engine name as fallback), because that
     * is the key the counters are written under — a coding worker's
     * {@code file_read} flood says nothing about the chat orchestrator's
     * needs, and the tool-surface budget reads them per role for exactly
     * that reason. See {@code specification/public/server-tools.md} §14.4.
     *
     * <p>Read-only and nothing to configure here: the numbers are a
     * consequence of what the agents did. An empty list means no tool has
     * run in this project yet — or the counters were reset.
     */
    @GetMapping("/projects/{project}/insights/tool-usage")
    public List<ToolUsageRoleInsightsDto> listToolUsage(
            @PathVariable("tenant") String tenant,
            @PathVariable("project") String project,
            HttpServletRequest httpRequest) {
        authority.enforce(httpRequest, new Resource.Project(tenant, project), Action.READ);
        Map<String, List<ToolUsageEntryInsightsDto>> byRole = new LinkedHashMap<>();
        for (de.mhus.vance.shared.toolusage.ToolUsageDocument doc : toolUsageService.listByProject(tenant, project)) {
            if (doc.getToolName() == null) continue;
            String role = doc.getRecipeName() == null || doc.getRecipeName().isBlank()
                    ? de.mhus.vance.shared.toolusage.ToolUsageService.ROLE_UNKNOWN
                    : doc.getRecipeName();
            byRole.computeIfAbsent(role, k -> new ArrayList<>())
                    .add(ToolUsageEntryInsightsDto.builder()
                            .toolName(doc.getToolName())
                            .family(doc.getFamily())
                            .calls(doc.getCalls())
                            .discoveryHits(doc.getDiscoveryHits())
                            .demand(doc.getCalls() + doc.getDiscoveryHits())
                            .lastCallAt(doc.getLastCallAt())
                            .lastDiscoveryAt(doc.getLastDiscoveryAt())
                            .build());
        }
        List<ToolUsageRoleInsightsDto> out = new ArrayList<>(byRole.size());
        for (Map.Entry<String, List<ToolUsageEntryInsightsDto>> e : byRole.entrySet()) {
            List<ToolUsageEntryInsightsDto> tools = e.getValue();
            // Most-demanded first, name as the tie-break so the table is
            // reproducible between reloads.
            tools.sort(Comparator.comparingLong(ToolUsageEntryInsightsDto::getDemand)
                    .reversed()
                    .thenComparing(ToolUsageEntryInsightsDto::getToolName));
            long calls = tools.stream()
                    .mapToLong(ToolUsageEntryInsightsDto::getCalls)
                    .sum();
            long hits = tools.stream()
                    .mapToLong(ToolUsageEntryInsightsDto::getDiscoveryHits)
                    .sum();
            out.add(ToolUsageRoleInsightsDto.builder()
                    .role(e.getKey())
                    .toolCount(tools.size())
                    .calls(calls)
                    .discoveryHits(hits)
                    .demand(calls + hits)
                    .lastActivityAt(latestActivity(tools))
                    .tools(tools)
                    .build());
        }
        out.sort(Comparator.comparingLong(ToolUsageRoleInsightsDto::getDemand)
                .reversed()
                .thenComparing(ToolUsageRoleInsightsDto::getRole));
        return out;
    }

    /** Newest call- or discovery-timestamp across a role's tools. */
    private static java.time.@Nullable Instant latestActivity(List<ToolUsageEntryInsightsDto> tools) {
        java.time.@Nullable Instant best = null;
        for (ToolUsageEntryInsightsDto t : tools) {
            best = later(best, t.getLastCallAt());
            best = later(best, t.getLastDiscoveryAt());
        }
        return best;
    }

    private static java.time.@Nullable Instant later(java.time.@Nullable Instant a, java.time.@Nullable Instant b) {
        if (a == null) return b;
        if (b == null) return a;
        return a.isAfter(b) ? a : b;
    }

    /**
     * Set a in-memory manual override on a single Zarniwoop instance.
     * Pass {@code {"enabled":true}} to force-enable (overriding a
     * settings default of {@code enabled=false}), {@code "enabled":false}
     * to temporarily disable a working instance. The override survives
     * dispatcher calls but is dropped on project suspend and on server
     * restart — settings stay untouched.
     */
    @PutMapping("/projects/{project}/insights/zarniwoop/{instanceId}/override")
    public List<ZarniwoopInsightsDto> setZarniwoopOverride(
            @PathVariable("tenant") String tenant,
            @PathVariable("project") String project,
            @PathVariable("instanceId") String instanceId,
            @RequestBody ZarniwoopOverrideRequest request,
            HttpServletRequest httpRequest) {
        authority.enforce(httpRequest, new Resource.Project(tenant, project), Action.WRITE);
        if (request == null || request.enabled() == null) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Body must carry {\"enabled\":true|false}");
        }
        SearchScope scope = new SearchScope(tenant, project, null, null);
        zarniwoopGateService.setOverride(
                scope,
                instanceId,
                request.enabled()
                        ? ZarniwoopGateService.ManualState.ENABLED
                        : ZarniwoopGateService.ManualState.DISABLED);
        return zarniwoopInsightsService.listInstances(tenant, project);
    }

    /** Drop the manual override; the instance returns to its settings default. */
    @DeleteMapping("/projects/{project}/insights/zarniwoop/{instanceId}/override")
    public List<ZarniwoopInsightsDto> clearZarniwoopOverride(
            @PathVariable("tenant") String tenant,
            @PathVariable("project") String project,
            @PathVariable("instanceId") String instanceId,
            HttpServletRequest httpRequest) {
        authority.enforce(httpRequest, new Resource.Project(tenant, project), Action.WRITE);
        SearchScope scope = new SearchScope(tenant, project, null, null);
        zarniwoopGateService.clearOverride(scope, instanceId);
        return zarniwoopInsightsService.listInstances(tenant, project);
    }

    /** Request body shape for the override endpoint. */
    public record ZarniwoopOverrideRequest(Boolean enabled) {}

    @GetMapping("/projects/{project}/insights/tools")
    public List<EffectiveToolDto> listEffectiveTools(
            @PathVariable("tenant") String tenant,
            @PathVariable("project") String project,
            HttpServletRequest httpRequest) {
        authority.enforce(httpRequest, new Resource.Project(tenant, project), Action.READ);

        Map<String, EffectiveToolDto.EffectiveToolDtoBuilder> acc = new LinkedHashMap<>();

        // Layer 1 — built-in beans
        for (Tool t : builtInToolSource.list()) {
            acc.put(
                    t.name(),
                    EffectiveToolDto.builder()
                            .name(t.name())
                            .description(t.description())
                            .primary(t.primary())
                            .deferred(t.deferred())
                            .searchHint(t.searchHint())
                            .source("BUILTIN")
                            .labels(new ArrayList<>(t.labels()))
                            .type(null)
                            .disabledByInnerLayer(false));
        }

        // Layer 2 — tenant-wide _tenant project
        applyToolLayer(acc, tenant, HomeBootstrapService.TENANT_PROJECT_NAME, "VANCE");

        // Layer 3 — caller's project (skip if it IS _tenant)
        if (!HomeBootstrapService.TENANT_PROJECT_NAME.equals(project)) {
            applyToolLayer(acc, tenant, project, "PROJECT");
        }

        List<EffectiveToolDto> out = new ArrayList<>(acc.size());
        for (EffectiveToolDto.EffectiveToolDtoBuilder b : acc.values()) {
            out.add(b.build());
        }
        out.sort(Comparator.comparing(EffectiveToolDto::getName));
        return out;
    }

    private void applyToolLayer(
            Map<String, EffectiveToolDto.EffectiveToolDtoBuilder> acc,
            String tenant,
            String project,
            String sourceLabel) {
        for (ServerToolConfig cfg : serverToolLoader.loadInProject(tenant, project)) {
            String name = cfg.name();
            if (!cfg.enabled()) {
                // Disabled stop-card — surface as a diagnostic on the existing entry,
                // or insert a placeholder when nothing was there before.
                EffectiveToolDto.EffectiveToolDtoBuilder existing = acc.get(name);
                if (existing != null) {
                    existing.disabledByInnerLayer(true);
                } else {
                    acc.put(
                            name,
                            EffectiveToolDto.builder()
                                    .name(name)
                                    .description(cfg.description())
                                    .primary(false)
                                    .deferred(false)
                                    .searchHint("")
                                    .source(sourceLabel)
                                    .labels(new ArrayList<>(cfg.labels()))
                                    .type(cfg.type())
                                    .disabledByInnerLayer(true));
                }
                continue;
            }
            // Enabled config → fully replaces lower layer
            Tool materialized = serverToolService.lookup(tenant, project, name).orElse(null);
            acc.put(
                    name,
                    EffectiveToolDto.builder()
                            .name(name)
                            .description(materialized != null ? materialized.description() : cfg.description())
                            .primary(materialized != null && materialized.primary())
                            .deferred(materialized != null && materialized.deferred())
                            .searchHint(materialized != null ? materialized.searchHint() : "")
                            .source(sourceLabel)
                            .labels(new ArrayList<>(cfg.labels()))
                            .type(cfg.type())
                            .disabledByInnerLayer(false));
        }
    }

    // ─── Live client-tools per session ─────────────────────────────────────

    /**
     * Tools the client pushed at WebSocket connect-time. Diagnostic-only; the registry is rebuilt on
     * every reconnect, so a refresh shows the live picture.
     */
    @GetMapping("/sessions/{sessionId}/insights/client-tools")
    public SessionClientToolsDto listClientTools(
            @PathVariable("tenant") String tenant,
            @PathVariable("sessionId") String sessionId,
            HttpServletRequest httpRequest) {
        SessionDocument session = sessionService
                .findBySessionId(sessionId)
                .filter(s -> tenant.equals(s.getTenantId()))
                .orElseThrow(() ->
                        new ResponseStatusException(HttpStatus.NOT_FOUND, "Session '" + sessionId + "' not found"));
        authority.enforce(
                httpRequest,
                new Resource.Session(tenant, session.getProjectId(), session.getSessionId()),
                Action.ADMIN);

        return localClientTools(sessionId);
    }

    private SessionClientToolsDto localClientTools(String sessionId) {
        return clientToolRegistry
                .entry(sessionId)
                .map(e -> SessionClientToolsDto.builder()
                        .sessionId(sessionId)
                        .bound(true)
                        .editorId(e.editorId())
                        .tools(List.copyOf(e.tools().values()))
                        .build())
                .orElseGet(() -> SessionClientToolsDto.builder()
                        .sessionId(sessionId)
                        .bound(false)
                        .tools(List.of())
                        .build());
    }

    // ─── Addons ────────────────────────────────────────────────────────────

    /**
     * All addon rows in the system — enabled and disabled — combined
     * with the on-disk reality (manifest version, .ready marker,
     * checksum verification). Read-only; admin-gated via tenant ADMIN
     * permission like every other admin endpoint here. Addon state is
     * system-wide but we still scope auth per tenant for consistency.
     */
    @GetMapping("/addons")
    public List<AddonInsightDto> listAddons(@PathVariable("tenant") String tenant, HttpServletRequest httpRequest) {
        authority.enforce(httpRequest, new Resource.Tenant(tenant), Action.ADMIN);
        return addonInsightsService.listForInsights();
    }

    // ─── Tool Health ───────────────────────────────────────────────────────

    /**
     * Tool-Health records for one scope — typically the
     * {@code PROJECT}-scoped status + active cooldowns the
     * Insights "Project Tools" tab renders next to each tool.
     *
     * <p>Read-only; the path-tenant is checked against the JWT and
     * the per-record {@code tenantId} additionally validated. The
     * paired clear-cooldown endpoint is mutating and lives below.
     */
    @GetMapping("/tool-health")
    public List<ToolHealthEntryDto> listToolHealth(
            @PathVariable("tenant") String tenant,
            @RequestParam(value = "scope", defaultValue = "PROJECT") String scopeRaw,
            @RequestParam("scopeId") String scopeId,
            HttpServletRequest httpRequest) {
        authority.enforce(httpRequest, new Resource.Tenant(tenant), Action.ADMIN);
        ToolHealthScope scope;
        try {
            scope = ToolHealthScope.valueOf(scopeRaw.trim().toUpperCase());
        } catch (IllegalArgumentException ex) {
            throw new org.springframework.web.server.ResponseStatusException(
                    org.springframework.http.HttpStatus.BAD_REQUEST, "unknown scope: " + scopeRaw, ex);
        }
        Instant now = Instant.now();
        return toolHealthService.listForScope(tenant, scope, scopeId).stream()
                .map(doc -> toEntryDto(doc, now))
                .toList();
    }

    /**
     * Clear a single cooldown entry. Used by the "Clear cooldown"
     * button in the Insights Tool-Health UI when the operator knows
     * the underlying issue is fixed (auth renewed, target folder
     * created, etc.).
     */
    @org.springframework.web.bind.annotation.PostMapping("/tool-health/clear-cooldown")
    public java.util.Map<String, Object> clearToolHealthCooldown(
            @PathVariable("tenant") String tenant,
            @org.springframework.web.bind.annotation.RequestBody ClearCooldownRequest body,
            HttpServletRequest httpRequest) {
        authority.enforce(httpRequest, new Resource.Tenant(tenant), Action.ADMIN);
        if (body == null
                || body.scope == null
                || body.scopeId == null
                || body.toolName == null
                || body.errorSignature == null) {
            throw new org.springframework.web.server.ResponseStatusException(
                    org.springframework.http.HttpStatus.BAD_REQUEST,
                    "scope, scopeId, toolName, errorSignature are required");
        }
        ToolHealthScope scope;
        try {
            scope = ToolHealthScope.valueOf(body.scope.trim().toUpperCase());
        } catch (IllegalArgumentException ex) {
            throw new org.springframework.web.server.ResponseStatusException(
                    org.springframework.http.HttpStatus.BAD_REQUEST, "unknown scope: " + body.scope, ex);
        }
        toolHealthService.clearCooldown(tenant, scope, body.scopeId, body.toolName, body.errorSignature, body.userId);
        return java.util.Map.of("cleared", true);
    }

    public static class ClearCooldownRequest {
        public String scope;
        public String scopeId;
        public String toolName;
        public String errorSignature;

        @Nullable
        public String userId;
    }

    private static ToolHealthEntryDto toEntryDto(ToolHealthDocument doc, Instant now) {
        List<ToolHealthCooldownDto> active = (doc.getCooldowns() == null
                        ? List.<ToolHealthCooldown>of()
                        : doc.getCooldowns())
                .stream()
                        .filter(cd -> cd.getNextSpawnAllowedAt() != null
                                && cd.getNextSpawnAllowedAt().isAfter(now))
                        .map(InsightsAdminController::toCooldownDto)
                        .toList();
        return ToolHealthEntryDto.builder()
                .id(doc.getId())
                .scope(doc.getScope())
                .scopeId(doc.getScopeId())
                .toolName(doc.getToolName())
                .status(doc.getStatus())
                .classification(doc.getLastClassification())
                .statusSince(doc.getSince() == null ? null : doc.getSince().toString())
                .expectedRecoveryAt(
                        doc.getExpectedRecoveryAt() == null
                                ? null
                                : doc.getExpectedRecoveryAt().toString())
                .note(doc.getLastNote())
                .activeCooldowns(active)
                .build();
    }

    private static ToolHealthCooldownDto toCooldownDto(ToolHealthCooldown cd) {
        ToolHealthClassification cls = cd.getLastClassification();
        return ToolHealthCooldownDto.builder()
                .errorSignature(cd.getErrorSignature())
                .nextSpawnAllowedAt(
                        cd.getNextSpawnAllowedAt() == null
                                ? null
                                : cd.getNextSpawnAllowedAt().toString())
                .hits(cd.getHits())
                .lastClassification(cls)
                .lastTriggeredAt(
                        cd.getLastTriggeredAt() == null
                                ? null
                                : cd.getLastTriggeredAt().toString())
                .note(cd.getNote())
                .userId(cd.getUserId())
                .build();
    }
}
