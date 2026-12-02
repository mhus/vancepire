package de.mhus.vance.shared.thinkprocess;

import com.mongodb.client.result.UpdateResult;
import de.mhus.vance.api.skills.SkillScope;
import de.mhus.vance.api.thinkprocess.CloseReason;
import de.mhus.vance.api.thinkprocess.ProcessMode;
import de.mhus.vance.api.thinkprocess.PromptMode;
import de.mhus.vance.api.thinkprocess.ThinkProcessStatus;
import de.mhus.vance.api.thinkprocess.TodoItem;
import de.mhus.vance.api.thinkprocess.TodoStatus;
import de.mhus.vance.shared.enginemessage.EngineMessageDocument;
import de.mhus.vance.shared.enginemessage.EngineMessageService;
import de.mhus.vance.shared.skill.ActiveSkillRefEmbedded;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.jspecify.annotations.Nullable;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.data.mongodb.core.FindAndModifyOptions;
import org.springframework.data.mongodb.core.MongoTemplate;
import org.springframework.data.mongodb.core.query.Criteria;
import org.springframework.data.mongodb.core.query.Query;
import org.springframework.data.mongodb.core.query.Update;
import org.springframework.stereotype.Service;

/**
 * Lifecycle and lookup for {@link ThinkProcessDocument}. The one entry
 * point to think-process data.
 *
 * <p>Status transitions run through {@link #updateStatus} so callers don't
 * accidentally overwrite other fields on a read-modify-write cycle.
 */
@Service
@RequiredArgsConstructor
@Slf4j
public class ThinkProcessService {

    private final ThinkProcessRepository repository;
    private final MongoTemplate mongoTemplate;
    private final ApplicationEventPublisher eventPublisher;
    private final EngineMessageService engineMessageService;

    // ────────────────── Create ──────────────────

    /**
     * Creates a new think-process inside {@code sessionId}. Throws
     * {@link ThinkProcessAlreadyExistsException} if one with the same
     * {@code name} already exists in that session.
     */
    public ThinkProcessDocument create(
            String tenantId,
            @Nullable String projectId,
            String sessionId,
            String name,
            String thinkEngine,
            @Nullable String thinkEngineVersion,
            @Nullable String title,
            @Nullable String goal) {
        return create(
                tenantId,
                projectId,
                sessionId,
                name,
                thinkEngine,
                thinkEngineVersion,
                title,
                goal,
                /*parentProcessId*/ null, /*engineParams*/
                null);
    }

    /**
     * Variant that records the orchestrator parent — see
     * {@link ThinkProcessDocument#getParentProcessId()}.
     */
    public ThinkProcessDocument create(
            String tenantId,
            @Nullable String projectId,
            String sessionId,
            String name,
            String thinkEngine,
            @Nullable String thinkEngineVersion,
            @Nullable String title,
            @Nullable String goal,
            @Nullable String parentProcessId) {
        return create(
                tenantId,
                projectId,
                sessionId,
                name,
                thinkEngine,
                thinkEngineVersion,
                title,
                goal,
                parentProcessId,
                /*engineParams*/ null);
    }

    /**
     * Mid create — also stores engine-specific runtime parameters
     * (model override, validation flag, etc.). The map's schema is
     * defined per-engine; pass {@code null} to record an empty map.
     */
    public ThinkProcessDocument create(
            String tenantId,
            @Nullable String projectId,
            String sessionId,
            String name,
            String thinkEngine,
            @Nullable String thinkEngineVersion,
            @Nullable String title,
            @Nullable String goal,
            @Nullable String parentProcessId,
            @Nullable Map<String, Object> engineParams) {
        return create(
                tenantId,
                projectId,
                sessionId,
                name,
                thinkEngine,
                thinkEngineVersion,
                title,
                goal,
                parentProcessId,
                engineParams,
                /*recipeName*/ null,
                /*promptOverride*/ null,
                /*promptMode*/ null,
                /*allowedToolsOverride*/ null);
    }

    /**
     * Mid create — accepts recipe-derived fields. Used by the
     * recipe-aware spawn paths after {@code RecipeResolver.apply}.
     */
    public ThinkProcessDocument create(
            String tenantId,
            @Nullable String projectId,
            String sessionId,
            String name,
            String thinkEngine,
            @Nullable String thinkEngineVersion,
            @Nullable String title,
            @Nullable String goal,
            @Nullable String parentProcessId,
            @Nullable Map<String, Object> engineParams,
            @Nullable String recipeName,
            @Nullable String promptOverride,
            @Nullable PromptMode promptMode,
            @Nullable Set<String> allowedToolsOverride) {
        return create(
                tenantId,
                projectId,
                sessionId,
                name,
                thinkEngine,
                thinkEngineVersion,
                title,
                goal,
                parentProcessId,
                engineParams,
                recipeName,
                promptOverride, /*promptOverrideAppend*/
                null,
                promptMode,
                /*dataRelayCorrectionOverride*/ null,
                allowedToolsOverride,
                /*connectionProfile*/ null,
                /*defaultActiveSkills*/ null,
                /*allowedSkillsOverride*/ null);
    }

    /**
     * Full create — also accepts the profile-block append template
     * (separate from {@code promptOverride} for inline-via-variable
     * placement; see {@code planning/archive/prompt-inlining.md}), the
     * per-recipe validator overrides, and the connection-profile
     * that was active at spawn time (audit-only).
     */
    public ThinkProcessDocument create(
            String tenantId,
            @Nullable String projectId,
            String sessionId,
            String name,
            String thinkEngine,
            @Nullable String thinkEngineVersion,
            @Nullable String title,
            @Nullable String goal,
            @Nullable String parentProcessId,
            @Nullable Map<String, Object> engineParams,
            @Nullable String recipeName,
            @Nullable String promptOverride,
            @Nullable String promptOverrideAppend,
            @Nullable PromptMode promptMode,
            @Nullable String dataRelayCorrectionOverride,
            @Nullable Set<String> allowedToolsOverride,
            @Nullable String connectionProfile,
            @Nullable List<String> defaultActiveSkills,
            @Nullable Set<String> allowedSkillsOverride) {
        if (repository.existsByTenantIdAndSessionIdAndName(tenantId, sessionId, name)) {
            throw new ThinkProcessAlreadyExistsException("Think-process '" + name + "' already exists in session '"
                    + sessionId + "' (tenant='" + tenantId + "')");
        }
        Map<String, Object> params = engineParams == null ? new LinkedHashMap<>() : new LinkedHashMap<>(engineParams);
        Set<String> allowed = allowedToolsOverride == null ? null : new LinkedHashSet<>(allowedToolsOverride);
        Set<String> skillWhitelist = allowedSkillsOverride == null ? null : new LinkedHashSet<>(allowedSkillsOverride);
        List<ActiveSkillRefEmbedded> seededSkills = seedActiveSkills(defaultActiveSkills);
        ThinkProcessDocument doc = ThinkProcessDocument.builder()
                .tenantId(tenantId)
                .projectId(projectId == null ? "" : projectId)
                .sessionId(sessionId)
                .name(name)
                .title(title)
                .thinkEngine(thinkEngine)
                .thinkEngineVersion(thinkEngineVersion)
                .goal(goal)
                .parentProcessId(parentProcessId)
                .engineParams(params)
                .recipeName(recipeName)
                .connectionProfile(connectionProfile)
                .promptOverride(promptOverride)
                .promptOverrideAppend(promptOverrideAppend)
                .promptMode(promptMode == null ? PromptMode.APPEND : promptMode)
                .dataRelayCorrectionOverride(dataRelayCorrectionOverride)
                .allowedToolsOverride(allowed)
                .allowedSkillsOverride(skillWhitelist)
                .activeSkills(seededSkills)
                .status(ThinkProcessStatus.INIT)
                .build();
        ThinkProcessDocument saved = repository.save(doc);
        log.info(
                "Created think-process tenant='{}' session='{}' name='{}' engine='{}' id='{}' parent='{}' recipe='{}' profile='{}' skills={} params={}",
                tenantId,
                sessionId,
                name,
                thinkEngine,
                saved.getId(),
                parentProcessId,
                recipeName,
                connectionProfile,
                seededSkills.isEmpty()
                        ? "[]"
                        : seededSkills.stream()
                                .map(ActiveSkillRefEmbedded::getName)
                                .toList(),
                params.isEmpty() ? "{}" : params.keySet());
        return saved;
    }

    /**
     * Builds the initial {@code activeSkills} list from the recipe's
     * {@code defaultActiveSkills} names. Each entry is sticky and
     * marked {@code fromRecipe=true} so {@code /skill clear} respects
     * the recipe author's intent (see
     * {@link de.mhus.vance.shared.skill.ActiveSkillRefEmbedded}).
     * {@code resolvedFromScope} is left at the safe default
     * {@link SkillScope#RESOURCE}; engines re-resolve the actual scope
     * on every turn anyway.
     */
    private static List<ActiveSkillRefEmbedded> seedActiveSkills(@Nullable List<String> defaultActiveSkills) {
        if (defaultActiveSkills == null || defaultActiveSkills.isEmpty()) {
            return new ArrayList<>();
        }
        Instant now = Instant.now();
        List<ActiveSkillRefEmbedded> out = new ArrayList<>(defaultActiveSkills.size());
        for (String name : defaultActiveSkills) {
            if (name == null || name.isBlank()) continue;
            out.add(ActiveSkillRefEmbedded.builder()
                    .name(name)
                    .resolvedFromScope(SkillScope.RESOURCE)
                    .oneShot(false)
                    .fromRecipe(true)
                    .activatedAt(now)
                    .build());
        }
        return out;
    }

    /**
     * Copies think-process {@code sourceProcessId} into
     * {@code newSessionId} as part of the session-duplicate path. The
     * copy receives a fresh Mongo id and is retargeted to the new
     * session/project while preserving the process <em>configuration</em>
     * (engine, recipe, params, prompt overrides, mode, todos, active
     * skills, tool/skill overrides).
     *
     * <p>Volatile runtime state is reset to a clean, resumable baseline:
     * {@code status=IDLE}, no {@code closeReason}, no {@code boundProfile},
     * no delegation pointer, {@code haltRequested=false}, read-state and
     * deferred-tool activations dropped, worker links cleared,
     * {@code guardRounds} back to zero, optimistic-lock {@code version}
     * reset. {@code parentProcessId} is cleared — a duplicated chat
     * process is always top-level in its new session.
     *
     * @return the persisted copy, or empty when the source id resolves to
     *         no process
     */
    public Optional<ThinkProcessDocument> duplicateProcessIntoSession(
            String sourceProcessId, String newSessionId, String newProjectId) {
        Optional<ThinkProcessDocument> srcOpt = repository.findById(sourceProcessId);
        if (srcOpt.isEmpty()) return Optional.empty();
        ThinkProcessDocument src = srcOpt.get();
        ThinkProcessDocument copy = ThinkProcessDocument.builder()
                .tenantId(src.getTenantId())
                .projectId(newProjectId)
                .sessionId(newSessionId)
                .name(src.getName())
                .title(src.getTitle())
                .thinkEngine(src.getThinkEngine())
                .thinkEngineVersion(src.getThinkEngineVersion())
                .goal(src.getGoal())
                .engineParams(new LinkedHashMap<>(src.getEngineParams()))
                .recipeName(src.getRecipeName())
                .connectionProfile(src.getConnectionProfile())
                .hiddenFromUi(src.isHiddenFromUi())
                .promptOverride(src.getPromptOverride())
                .promptOverrideAppend(src.getPromptOverrideAppend())
                .promptMode(src.getPromptMode())
                .dataRelayCorrectionOverride(src.getDataRelayCorrectionOverride())
                .activeDelegationWorkerId(null)
                .allowedToolsOverride(
                        src.getAllowedToolsOverride() == null
                                ? null
                                : new LinkedHashSet<>(src.getAllowedToolsOverride()))
                .allowedSkillsOverride(
                        src.getAllowedSkillsOverride() == null
                                ? null
                                : new LinkedHashSet<>(src.getAllowedSkillsOverride()))
                .parentProcessId(null)
                .activeSkills(new ArrayList<>(src.getActiveSkills()))
                .status(ThinkProcessStatus.IDLE)
                .mode(src.getMode())
                .todos(new ArrayList<>(src.getTodos()))
                .boundProfile(null)
                .workerLinks(new ArrayList<>())
                .workingProjectId(src.getWorkingProjectId())
                .activatedDeferredTools(new LinkedHashMap<>())
                .closeReason(null)
                .readState(new ArrayList<>())
                .shownOnce(new LinkedHashSet<>())
                .haltRequested(false)
                .lastPrakAt(null)
                .build();
        ThinkProcessDocument saved = repository.save(copy);
        log.info(
                "Duplicated think-process source='{}' → copy='{}' session='{}'",
                sourceProcessId,
                saved.getId(),
                newSessionId);
        return Optional.of(saved);
    }

    // ────────────────── Read ──────────────────

    public Optional<ThinkProcessDocument> findById(String id) {
        return repository.findById(id);
    }

    /**
     * Batch read by id. Missing ids are silently dropped — callers that
     * need a per-id miss/hit map should compare result-{@link
     * ThinkProcessDocument#getId} against the input.
     */
    public List<ThinkProcessDocument> findByIds(java.util.Collection<String> ids) {
        if (ids == null || ids.isEmpty()) return List.of();
        return repository.findAllById(ids);
    }

    public Optional<ThinkProcessDocument> findByName(String tenantId, String sessionId, String name) {
        return repository.findByTenantIdAndSessionIdAndName(tenantId, sessionId, name);
    }

    /**
     * Processes of a whole project, newest first — the axis the run view
     * needs. Every other lookup here is session-scoped, which is right for
     * a chat but wrong for a list of "what is running in this project".
     */
    public List<ThinkProcessDocument> findByProject(String tenantId, String projectId, int limit) {
        return repository.findByTenantIdAndProjectIdOrderByCreatedAtDesc(
                tenantId, projectId, org.springframework.data.domain.PageRequest.of(0, Math.max(1, limit)));
    }

    /**
     * Every process in the project running {@code thinkEngine} — no limit, any
     * status.
     *
     * <p>Deliberately not {@link #findByProjectAndEngines}: that one is the run
     * view's "newest first, at most N". The caller here is project maintenance,
     * which needs <em>all</em> generations including the closed ones — a
     * Trillian's service-account name sits on control processes that an
     * archive/reactivate cycle left behind, and a page of the newest would miss
     * exactly the accounts nobody looks for again.
     */
    public List<ThinkProcessDocument> findAllByProjectAndEngine(String tenantId, String projectId, String thinkEngine) {
        Query query = new Query(Criteria.where("tenantId")
                .is(tenantId)
                .and("projectId")
                .is(projectId)
                .and("thinkEngine")
                .is(thinkEngine));
        return mongoTemplate.find(query, ThinkProcessDocument.class);
    }

    /**
     * Newest-first processes of a whole tenant running {@code thinkEngine},
     * capped at {@code limit}. The Trillian state view walks every control
     * process regardless of project — the pair spans the control session's
     * project and the worker's hub, so a project-scoped query would see only
     * half of it.
     */
    public List<ThinkProcessDocument> findByTenantAndEngine(String tenantId, String thinkEngine, int limit) {
        return repository.findByTenantIdAndThinkEngineOrderByCreatedAtDesc(
                tenantId, thinkEngine, org.springframework.data.domain.PageRequest.of(0, Math.max(1, limit)));
    }

    /**
     * Every process running {@code thinkEngine} that is not {@code CLOSED}
     * in one of the given projects, {@code tenantId → project names}.
     *
     * <p>For heartbeats of self-waking engines (the Trillian user-loop): one
     * indexed query for the live loops in the projects the calling server holds
     * — no cluster-wide scan with a cap, which would let a server miss its own
     * loops once the cluster carries more of them than the cap. Backed by the
     * {@code engine_status_idx}. An empty map returns nothing.
     */
    public List<ThinkProcessDocument> findLiveByEngineInProjects(
            String thinkEngine, Map<String, ? extends Collection<String>> projectsByTenant) {
        List<Criteria> scopes = new ArrayList<>();
        for (Map.Entry<String, ? extends Collection<String>> e : projectsByTenant.entrySet()) {
            if (!e.getValue().isEmpty()) {
                scopes.add(Criteria.where("tenantId")
                        .is(e.getKey())
                        .and("projectId")
                        .in(e.getValue()));
            }
        }
        if (scopes.isEmpty()) {
            return List.of();
        }
        Query query = new Query(new Criteria()
                .andOperator(
                        Criteria.where("thinkEngine").is(thinkEngine),
                        Criteria.where("status").ne(ThinkProcessStatus.CLOSED),
                        new Criteria().orOperator(scopes)));
        return mongoTemplate.find(query, ThinkProcessDocument.class);
    }

    /**
     * Whether {@code projectId} holds a process running {@code thinkEngine}
     * that is not {@code CLOSED} — the "waiting work" test for self-waking
     * engines. Backed by the {@code engine_status_idx}.
     */
    /**
     * The {@code (tenantId, projectId)} of every project holding a process
     * of {@code thinkEngine} that is not {@code CLOSED}, cluster-wide and
     * deduplicated — projected to the two fields, no documents loaded.
     *
     * <p>For the boot re-check that pins projects whose waiting work is a
     * self-waking process (the Trillian user-loop). Backed by the
     * {@code engine_status_idx}.
     */
    public List<Map.Entry<String, String>> findProjectsWithLiveEngine(String thinkEngine) {
        Query query = new Query(
                Criteria.where("thinkEngine").is(thinkEngine).and("status").ne(ThinkProcessStatus.CLOSED));
        query.fields().include("tenantId").include("projectId");
        return mongoTemplate.find(query, ThinkProcessDocument.class).stream()
                .filter(p -> p.getTenantId() != null && p.getProjectId() != null)
                .<Map.Entry<String, String>>map(p -> Map.entry(p.getTenantId(), p.getProjectId()))
                .distinct()
                .toList();
    }

    public boolean existsLiveByEngineInProject(String tenantId, String projectId, String thinkEngine) {
        Query query = new Query(Criteria.where("thinkEngine")
                .is(thinkEngine)
                .and("status")
                .ne(ThinkProcessStatus.CLOSED)
                .and("tenantId")
                .is(tenantId)
                .and("projectId")
                .is(projectId));
        return mongoTemplate.exists(query, ThinkProcessDocument.class);
    }

    /**
     * The Mongo ids of every process in the given sessions — ids only, no
     * limit.
     *
     * <p>For user maintenance, which reaches processes through the account's
     * sessions rather than through a project: a user owns sessions in several
     * projects, and their processes have to go with them.
     */
    public List<String> findIdsBySessions(String tenantId, Collection<String> sessionIds) {
        if (sessionIds.isEmpty()) {
            return List.of();
        }
        Query query = new Query(
                Criteria.where("tenantId").is(tenantId).and("sessionId").in(sessionIds));
        query.fields().include("_id");
        return mongoTemplate.find(query, ThinkProcessDocument.class).stream()
                .map(ThinkProcessDocument::getId)
                .filter(java.util.Objects::nonNull)
                .toList();
    }

    /**
     * The Mongo ids of every process in the project — ids only, no limit.
     *
     * <p>Deliberately not {@link #findByProject}: that one is the run view's
     * "newest first, at most N" and both of those are wrong here. The callers
     * are the project-maintenance cascades (engine messages, Marvin nodes,
     * process-scoped settings), which need the complete set and nothing but the
     * keys — a truncated list would leave exactly the rows nobody looks for
     * again.
     */
    public List<String> findIdsByProject(String tenantId, String projectId) {
        Query query = new Query(
                Criteria.where("tenantId").is(tenantId).and("projectId").is(projectId));
        query.fields().include("_id");
        return mongoTemplate.find(query, ThinkProcessDocument.class).stream()
                .map(ThinkProcessDocument::getId)
                .filter(java.util.Objects::nonNull)
                .toList();
    }

    /**
     * Same, but only processes running one of {@code thinkEngines}.
     *
     * <p>For callers that want a small subset of a busy project — the run
     * view wants plan-shaped engines, and every chat turn is a process, so
     * filtering in Java means over-fetching by whatever factor happens to
     * be enough today. An empty engine set returns nothing rather than
     * everything: "no engine qualifies" is not "no filter".
     */
    public List<ThinkProcessDocument> findByProjectAndEngines(
            String tenantId, String projectId, Collection<String> thinkEngines, int limit) {
        if (thinkEngines.isEmpty()) {
            return List.of();
        }
        return repository.findByTenantIdAndProjectIdAndThinkEngineInOrderByCreatedAtDesc(
                tenantId,
                projectId,
                thinkEngines,
                org.springframework.data.domain.PageRequest.of(0, Math.max(1, limit)));
    }

    public List<ThinkProcessDocument> findBySession(String tenantId, String sessionId) {
        return repository.findByTenantIdAndSessionId(tenantId, sessionId);
    }

    /**
     * The processes of a session that are not {@code CLOSED}. For callers
     * that only ever look at the living — a session that spawns a process per
     * conversation accumulates closed rows without bound, and loading all of
     * them every round to drop them in memory grows with the session's age.
     * Backed by the {@code tenant_session_status_idx}.
     */
    public List<ThinkProcessDocument> findLiveBySession(String tenantId, String sessionId) {
        Query query = new Query(Criteria.where("tenantId")
                .is(tenantId)
                .and("sessionId")
                .is(sessionId)
                .and("status")
                .ne(ThinkProcessStatus.CLOSED));
        return mongoTemplate.find(query, ThinkProcessDocument.class);
    }

    public List<ThinkProcessDocument> findBySessionAndStatus(
            String tenantId, String sessionId, ThinkProcessStatus status) {
        return repository.findByTenantIdAndSessionIdAndStatus(tenantId, sessionId, status);
    }

    /**
     * Coarse per-state counts of a session's think-processes — the source
     * for the clients' status-bar badge ({@code process-counts} frame).
     *
     * <p>{@code excludeName} drops one process from the tally by name; the
     * brain passes its session-chat process there, which is always present
     * and would otherwise pin the badge at "1". Terminal ({@code CLOSED})
     * processes never count.
     *
     * <p>Reads the session's processes in one query and folds them in
     * memory — one round-trip keeps the four numbers consistent with each
     * other (four separate count-queries could observe different
     * transitions).
     *
     * <p><b>Projected to {@code status} and {@code name}.</b> This runs on
     * every status transition, and {@code RUNNING↔IDLE} flips once per turn
     * per process. Materialising whole documents meant a Marvin session with
     * forty workers read forty rows — each with its embedded
     * {@code pendingMessages} queue, {@code engineParams}, {@code shownOnce}
     * and {@code activeSkills} — on every turn of every worker, to produce
     * three integers. The coalescing filter downstream suppresses the WS
     * frame, not the query.
     *
     * @see ProcessCounts
     */
    public ProcessCounts countBySession(String tenantId, String sessionId, @Nullable String excludeName) {
        Query query = new Query()
                .addCriteria(Criteria.where("tenantId").is(tenantId))
                .addCriteria(Criteria.where("sessionId").is(sessionId));
        query.fields().include("status").include("name");

        int running = 0;
        int waiting = 0;
        int blocked = 0;
        for (ThinkProcessDocument doc : mongoTemplate.find(query, ThinkProcessDocument.class)) {
            if (excludeName != null && excludeName.equals(doc.getName())) {
                continue;
            }
            ThinkProcessStatus status = doc.getStatus();
            if (status == null) {
                continue;
            }
            switch (status) {
                case RUNNING -> running++;
                case BLOCKED -> blocked++;
                case INIT, IDLE, PAUSED, SUSPENDED -> waiting++;
                case CLOSED -> {
                    /* terminal — audit only, never counted */
                }
            }
        }
        return new ProcessCounts(running, waiting, blocked);
    }

    /**
     * Result of {@link #countBySession}. {@link #total()} is derived, so
     * two instances with the same three numbers are {@code equals} — which
     * is what the brain-side coalescing filter compares against.
     */
    public record ProcessCounts(int running, int waiting, int blocked) {

        public int total() {
            return running + waiting + blocked;
        }
    }

    /**
     * Sub-process workers stuck in {@link ThinkProcessStatus#BLOCKED} with
     * an empty pending queue and no progress since {@code cutoff}. These
     * are the "dangling delegation" pattern: a parent armed
     * {@code activeDelegationWorkerId} on the worker, the worker hit a
     * dead-end (LLM stuck, recovery path didn't fire, …), nothing in the
     * worker's inbox will wake it up, and the parent stays BLOCKED on the
     * pointer forever.
     *
     * <p>The {@link de.mhus.vance.brain.thinkengine.DelegationDeadlockWatchdog}
     * sweeps these on the cluster master and closes them with
     * {@link CloseReason#STOPPED}; that fires a terminal ProcessEvent on
     * the parent's inbox which clears its delegation pointer through
     * {@code reconcileWorkerLinksFromInbox}.
     *
     * <p>Result is intentionally not paginated — under normal operation
     * the watchdog matches at most a handful of rows per sweep. If it
     * starts matching hundreds, the underlying engine bug, not the query
     * shape, needs fixing.
     */
    public List<ThinkProcessDocument> findStalledDelegatedWorkers(Instant cutoff) {
        Query query = new Query()
                .addCriteria(Criteria.where("parentProcessId").exists(true).ne(null))
                .addCriteria(Criteria.where("status").is(ThinkProcessStatus.BLOCKED))
                .addCriteria(Criteria.where("updatedAt").lt(cutoff))
                .addCriteria(new Criteria()
                        .orOperator(
                                Criteria.where("pendingMessages").exists(false),
                                Criteria.where("pendingMessages").size(0)));
        return mongoTemplate.find(query, ThinkProcessDocument.class);
    }

    /**
     * All children of {@code parentProcessId} across all sessions of
     * the tenant. Used by cross-project orchestrators (Eddie) that
     * own workers in their own sessions.
     */
    public List<ThinkProcessDocument> findByParentProcessId(String parentProcessId) {
        if (parentProcessId == null || parentProcessId.isBlank()) {
            return List.of();
        }
        // The repository method takes tenantId for safety; resolve it
        // from the parent itself to keep the call-site lean.
        return repository
                .findById(parentProcessId)
                .map(parent -> repository.findByTenantIdAndParentProcessId(parent.getTenantId(), parentProcessId))
                .orElse(List.of());
    }

    /**
     * BFS over the {@code parentProcessId} tree rooted at {@code rootProcessId}.
     * The result includes the root id plus every descendant id reachable
     * via transitive parent links, scoped to the root's tenant.
     *
     * <p>Used by {@code history_search} / {@code history_recall} when the
     * caller asks for {@code scope=children} — the resulting set becomes
     * the {@code $in} filter that bounds the cross-process query.
     *
     * <p>Cycle-guarded via a visited set: a corrupted database with a
     * cycle in the parent chain would otherwise loop forever. We log
     * once on detection and short-circuit; the set is still returned so
     * callers can proceed.
     *
     * <p>Returns an empty set when the root is missing or blank — the
     * caller treats that as "scope yields nothing", a safer default
     * than expanding to all processes.
     */
    public java.util.Set<String> findDescendantIds(String rootProcessId) {
        if (rootProcessId == null || rootProcessId.isBlank()) {
            return java.util.Set.of();
        }
        ThinkProcessDocument root = repository.findById(rootProcessId).orElse(null);
        if (root == null) return java.util.Set.of();
        String tenantId = root.getTenantId();

        java.util.Set<String> result = new java.util.LinkedHashSet<>();
        result.add(rootProcessId);
        java.util.Deque<String> frontier = new java.util.ArrayDeque<>();
        frontier.add(rootProcessId);
        while (!frontier.isEmpty()) {
            String parentId = frontier.poll();
            for (ThinkProcessDocument child : repository.findByTenantIdAndParentProcessId(tenantId, parentId)) {
                String cid = child.getId();
                if (cid == null) continue;
                if (result.add(cid)) {
                    frontier.add(cid);
                }
            }
        }
        return java.util.Set.copyOf(result);
    }

    // ────────────────── Mutations ──────────────────

    /**
     * Atomically replaces the {@code engineParams} map. Used by
     * stateful engines (Vogon's strategyState, future Marvin run-state)
     * that need to persist their internal mutable state on every
     * advance. The whole map is replaced — callers should read,
     * modify, and pass the full map.
     *
     * @return {@code true} if the row exists and was updated
     */
    public boolean replaceEngineParams(String id, Map<String, Object> engineParams) {
        Query query = new Query(Criteria.where("_id").is(id));
        Update update = new Update().set("engineParams", engineParams == null ? new LinkedHashMap<>() : engineParams);
        UpdateResult result = mongoTemplate.updateFirst(query, update, ThinkProcessDocument.class);
        return result.getModifiedCount() > 0;
    }

    /**
     * Sets or (on {@code null}) removes one entry of a map-valued
     * {@code engineParams} key — {@code engineParams.<param>.<key>} — as an
     * atomic {@code $set}/{@code $unset}. Unlike
     * {@link #replaceEngineParams}, which writes back a whole snapshot, this
     * cannot roll back what another writer changed in the meantime: two
     * lanes keeping different keys (or different entries of the same key)
     * of one process's engineParams stay out of each other's way.
     *
     * @param param the map-valued engineParams key, created when absent
     * @param key the entry key; must not contain {@code '.'} or start with
     *            {@code '$'} — Mongo would read it as a path or operator
     * @return {@code true} when the process existed
     */
    public boolean setEngineParamEntry(String id, String param, String key, @Nullable Object value) {
        requirePathSegment(param);
        requirePathSegment(key);
        Query query = new Query(Criteria.where("_id").is(id));
        String path = "engineParams." + param + "." + key;
        Update update = value == null ? new Update().unset(path) : new Update().set(path, value);
        return mongoTemplate
                        .updateFirst(query, update, ThinkProcessDocument.class)
                        .getMatchedCount()
                > 0;
    }

    private static void requirePathSegment(String segment) {
        if (segment.isBlank() || segment.indexOf('.') >= 0 || segment.startsWith("$")) {
            throw new IllegalArgumentException("illegal engine-param path segment: '" + segment + "'");
        }
    }

    /**
     * Marks a process as hidden from the session chat-panel. Engines
     * that honour the flag (currently Frankie) suppress streaming
     * chunks + the final {@code emitReply} so the worker doesn't
     * pollute the human's chat. The process keeps running normally;
     * only the UI-emit channel is muted.
     *
     * <p>See {@link ThinkProcessDocument#isHiddenFromUi}.
     *
     * @return {@code true} when the row existed and the flag value
     *         actually changed
     */
    public boolean setHiddenFromUi(String id, boolean hidden) {
        Query query = new Query(Criteria.where("_id").is(id));
        Update update = new Update().set("hiddenFromUi", hidden);
        UpdateResult result = mongoTemplate.updateFirst(query, update, ThinkProcessDocument.class);
        return result.getModifiedCount() > 0;
    }

    /**
     * Records what started a spawned process — the trigger kind (so a
     * hook-spawned process can be excluded from re-firing process-lifecycle
     * hooks and the self-triggering chain is broken) plus the run identity
     * its trigger surface needs on termination. Written once right after
     * the spawn; never updated afterwards.
     */
    public boolean setTriggerOrigin(String id, TriggerOrigin origin) {
        Query query = new Query(Criteria.where("_id").is(id));
        Update update = new Update().set("triggerOrigin", origin);
        UpdateResult result = mongoTemplate.updateFirst(query, update, ThinkProcessDocument.class);
        return result.getModifiedCount() > 0;
    }

    /**
     * Atomically replaces the {@code activeSkills} list. Used by the
     * skill-steer pipeline (activate/clear) and by the engine itself
     * after draining one-shot skills at end-of-turn.
     *
     * @return {@code true} if the row exists and was updated
     */
    public boolean replaceActiveSkills(String id, List<ActiveSkillRefEmbedded> activeSkills) {
        Query query = new Query(Criteria.where("_id").is(id));
        Update update = new Update().set("activeSkills", activeSkills == null ? new ArrayList<>() : activeSkills);
        UpdateResult result = mongoTemplate.updateFirst(query, update, ThinkProcessDocument.class);
        return result.getModifiedCount() > 0;
    }

    /**
     * Atomically removes every one-shot entry from {@code activeSkills} —
     * the end-of-turn drain. Works on the stored list, not on a caller's
     * snapshot: a skill the agent activated mid-turn ({@code skill_activate})
     * is not in the process object the engine loaded at turn start, and a
     * snapshot-based rewrite would both miss it and drop concurrent writes.
     * Safe because skill activations run on the process lane, never during
     * another turn of it — every one-shot entry present at turn end belongs
     * to the turn that just ran.
     */
    public void dropOneShotSkills(String id) {
        Query query = new Query(Criteria.where("_id").is(id));
        Update update = new Update().pull("activeSkills", new org.bson.Document("oneShot", true));
        mongoTemplate.updateFirst(query, update, ThinkProcessDocument.class);
    }

    /**
     * Atomically sets / clears {@code activeDelegationWorkerId} on the
     * given process. Pass {@code null} to clear. Used by chat-
     * orchestrator engines (Arthur) to remember which child worker is
     * currently the auto-forward target for raw user-chat-input —
     * so the LLM never has to re-derive worker names from history.
     */
    public boolean updateActiveDelegationWorkerId(String id, @Nullable String workerId) {
        Query query = new Query(Criteria.where("_id").is(id));
        Update update = new Update().set("activeDelegationWorkerId", workerId);
        UpdateResult result = mongoTemplate.updateFirst(query, update, ThinkProcessDocument.class);
        return result.getModifiedCount() > 0;
    }

    /**
     * Atomically increments the completion-guard round counter and
     * returns the new value (or {@code -1} when the process is gone).
     */
    public int incrementGuardRounds(String id) {
        Query query = new Query(Criteria.where("_id").is(id));
        Update update = new Update().inc("guardRounds", 1);
        ThinkProcessDocument updated = mongoTemplate.findAndModify(
                query,
                update,
                new org.springframework.data.mongodb.core.FindAndModifyOptions().returnNew(true),
                ThinkProcessDocument.class);
        return updated == null ? -1 : updated.getGuardRounds();
    }

    /**
     * Resets the completion-guard round counter to zero. Called when a
     * turn is triggered by genuine user input so each fresh user request
     * gets a full guard budget — without this, the lifetime counter would
     * permanently disable the guard in a long-lived chat session.
     */
    public void resetGuardRounds(String id) {
        Query query = new Query(Criteria.where("_id").is(id));
        Update update = new Update().set("guardRounds", 0);
        mongoTemplate.updateFirst(query, update, ThinkProcessDocument.class);
    }

    /**
     * Sets the runtime completion-guard override in one atomic update:
     * a guard-script {@code scriptPath} <em>or</em> an inline
     * {@code scriptBody} (mutually exclusive — a non-null value sets its
     * field and unsets the other; both {@code null} clears the override).
     */
    public boolean setGuardOverride(String id, @Nullable String scriptPath, @Nullable String scriptBody) {
        Query query = new Query(Criteria.where("_id").is(id));
        Update update = new Update();
        if (scriptPath == null) {
            update.unset("guardScriptOverride");
        } else {
            update.set("guardScriptOverride", scriptPath);
        }
        if (scriptBody == null) {
            update.unset("guardScriptBodyOverride");
        } else {
            update.set("guardScriptBodyOverride", scriptBody);
        }
        return mongoTemplate
                        .updateFirst(query, update, ThinkProcessDocument.class)
                        .getMatchedCount()
                > 0;
    }

    /**
     * Sets or (on {@code null}) clears a single runtime engine-param
     * override ({@code engineParamOverrides.<key>}), the live overlay over
     * the spawn-static recipe {@code engineParams}. Set/cleared via the
     * {@code //llm} and {@code //thinking} engine commands. Atomic
     * {@code $set}/{@code $unset} on the nested key. Returns {@code true}
     * when the process existed.
     *
     * @param key must not contain a {@code '.'} — Mongo reads dots as a
     *            path separator, so a dotted key would corrupt the map.
     */
    public boolean setEngineParamOverride(String id, String key, @Nullable Object value) {
        if (key.isBlank() || key.indexOf('.') >= 0) {
            throw new IllegalArgumentException("illegal engine-param override key: '" + key + "'");
        }
        Query query = new Query(Criteria.where("_id").is(id));
        String path = "engineParamOverrides." + key;
        Update update = value == null ? new Update().unset(path) : new Update().set(path, value);
        return mongoTemplate
                        .updateFirst(query, update, ThinkProcessDocument.class)
                        .getMatchedCount()
                > 0;
    }

    /**
     * Atomically advances {@code lastPrakAt} <em>forward only</em> to the given
     * timestamp. Used by {@code PrakPeriodicTrigger} after a successful periodic
     * pass; the next pass reads from this cursor to find unrated messages.
     *
     * <p>The write is guarded on {@code lastPrakAt} being null/absent or strictly
     * older than the new value, so a slower async run finishing after a faster
     * one can never rewind the cursor to an older timestamp (which would cause an
     * already-processed span to be re-evaluated and duplicate INSIGHT promotions).
     * Returns {@code false} when the cursor was already at or beyond the new value.
     */
    public boolean updateLastPrakAt(String id, Instant lastPrakAt) {
        Query query = new Query(Criteria.where("_id")
                .is(id)
                .orOperator(
                        Criteria.where("lastPrakAt").is(null),
                        Criteria.where("lastPrakAt").lt(lastPrakAt)));
        Update update = new Update().set("lastPrakAt", lastPrakAt);
        UpdateResult result = mongoTemplate.updateFirst(query, update, ThinkProcessDocument.class);
        return result.getModifiedCount() > 0;
    }

    /**
     * Renames a closed process by overwriting its {@code name}. Used by
     * the session reactivate flow to free up the {@code "chat"} name
     * slot so a fresh chat process can be spawned with that conventional
     * name. Only allowed on CLOSED processes — names on live processes
     * are part of their addressing contract.
     */
    public boolean renameClosedProcess(String id, String newName) {
        Query query = new Query(Criteria.where("_id").is(id).and("status").is(ThinkProcessStatus.CLOSED));
        Update update = new Update().set("name", newName);
        UpdateResult result = mongoTemplate.updateFirst(query, update, ThinkProcessDocument.class);
        if (result.getModifiedCount() == 1) {
            log.info("Renamed closed process id='{}' to name='{}'", id, newName);
            return true;
        }
        return false;
    }

    /**
     * Atomically sets {@code status} on the process with the given Mongo id.
     * For non-CLOSED transitions {@code closeReason} is cleared. For
     * CLOSED transitions, {@code closeReason} <em>must</em> be set —
     * the convenience method {@link #closeProcess} does this for you.
     *
     * <p>Publishes a {@link ThinkProcessStatusChangedEvent} after a
     * successful update so listeners (e.g. parent-notification) can
     * react. The event is published <em>even when the new status
     * equals the prior</em> — listeners that care about transitions
     * filter on {@code priorStatus != newStatus} themselves; those
     * that just want a heartbeat can ignore the predicate.
     *
     * @return {@code true} if the row exists and was updated
     */
    public boolean updateStatus(String id, ThinkProcessStatus status) {
        if (status == ThinkProcessStatus.CLOSED) {
            throw new IllegalArgumentException(
                    "updateStatus(CLOSED) requires a CloseReason — use closeProcess(id, reason)");
        }
        // Guard against reviving a concurrently-CLOSED process (TOCTOU): the
        // three call-sites decide on a stale doc, so match only a still-open
        // process. Without this, a process that went DONE/STALE between the
        // caller's read and here would be reset to a live status — a zombie in
        // the lane with its closeReason wiped. Mirrors closeProcess's guard.
        Query query = new Query(Criteria.where("_id").is(id).and("status").ne(ThinkProcessStatus.CLOSED));
        Update update = new Update().set("status", status).unset("closeReason");
        ThinkProcessDocument prior = mongoTemplate.findAndModify(
                query, update, FindAndModifyOptions.options().returnNew(false), ThinkProcessDocument.class);
        if (prior == null) {
            return false;
        }
        log.debug("Think-process status updated id='{}' {} -> {}", id, prior.getStatus(), status);
        eventPublisher.publishEvent(new ThinkProcessStatusChangedEvent(
                id, prior.getTenantId(), prior.getSessionId(), prior.getParentProcessId(), prior.getStatus(), status));
        return true;
    }

    /**
     * Terminal transition: status → CLOSED with the given
     * {@link CloseReason}. Publishes a
     * {@link ThinkProcessStatusChangedEvent} so the parent-notification
     * listener can react. Idempotent — re-closing an already-closed
     * process returns {@code false} without firing the event.
     *
     * @return {@code true} if the row existed and was transitioned
     */
    public boolean closeProcess(String id, CloseReason reason) {
        Query query = new Query(Criteria.where("_id").is(id).and("status").ne(ThinkProcessStatus.CLOSED));
        Update update = new Update().set("status", ThinkProcessStatus.CLOSED).set("closeReason", reason);
        ThinkProcessDocument prior = mongoTemplate.findAndModify(
                query, update, FindAndModifyOptions.options().returnNew(false), ThinkProcessDocument.class);
        if (prior == null) {
            return false;
        }
        log.info("Think-process closed id='{}' {} -> CLOSED reason={}", id, prior.getStatus(), reason);
        eventPublisher.publishEvent(new ThinkProcessStatusChangedEvent(
                id,
                prior.getTenantId(),
                prior.getSessionId(),
                prior.getParentProcessId(),
                prior.getStatus(),
                ThinkProcessStatus.CLOSED));
        return true;
    }

    /**
     * Atomically claims the one-shot final-reply emission for a
     * terminal engine (Marvin). Flips {@code finalReplyEmitted}
     * {@code false → true} and returns {@code true} only for the first
     * caller; every later call (e.g. a duplicate/late child
     * {@code ProcessEvent} re-activating an already-terminal tree)
     * observes the latch set and returns {@code false}, so at most one
     * ParentReport reaches the parent.
     *
     * @return {@code true} if this call won the claim (first emission)
     */
    public boolean claimFinalReplyEmission(String id) {
        Query query =
                new Query(Criteria.where("_id").is(id).and("finalReplyEmitted").ne(true));
        Update update = new Update().set("finalReplyEmitted", true);
        ThinkProcessDocument prior = mongoTemplate.findAndModify(
                query, update, FindAndModifyOptions.options().returnNew(false), ThinkProcessDocument.class);
        return prior != null;
    }

    /**
     * Re-arms the one-shot final-reply latch — the counterpart to
     * {@link #claimFinalReplyEmission(String)}. Called by Marvin's
     * {@code marvin_start} when a new tree run begins on a process whose
     * previous run already consumed the latch: the new run's terminal must
     * narrate its result exactly like the first one did. No event fires —
     * this is pure latch bookkeeping between runs.
     */
    public void resetFinalReplyEmission(String id) {
        mongoTemplate.updateFirst(
                new Query(Criteria.where("_id").is(id)),
                new Update().set("finalReplyEmitted", false),
                ThinkProcessDocument.class);
    }

    /**
     * Rewrites the {@link CloseReason} on an already-CLOSED process to a
     * more specific value. Used by the archive / hard-delete cascades that
     * call {@code engine.stop} (which closes with {@code STOPPED}) and
     * then re-stamp the audit reason to {@code ARCHIVED} or
     * {@code USER_DELETE}.
     *
     * <p>Only overwrites when the current reason is {@link CloseReason#STOPPED}
     * so meaningful reasons ({@code DONE}, {@code STALE}) are not lost.
     * No event fires — status itself is unchanged.
     */
    public void overrideCloseReason(String id, CloseReason newReason) {
        Query query = new Query(Criteria.where("_id")
                .is(id)
                .and("status")
                .is(ThinkProcessStatus.CLOSED)
                .and("closeReason")
                .is(CloseReason.STOPPED));
        Update update = new Update().set("closeReason", newReason);
        UpdateResult result = mongoTemplate.updateFirst(query, update, ThinkProcessDocument.class);
        if (result.getModifiedCount() == 1) {
            log.debug("Think-process closeReason rewritten id='{}' STOPPED -> {}", id, newReason);
        }
    }

    // ────────────────── Pending Queue ──────────────────
    // Façade over EngineMessageService — the per-process inbox now lives in
    // the engine_messages collection (see specification/engine-message-routing.md).
    // The legacy embedded ThinkProcessDocument.pendingMessages list is no
    // longer written or read by these methods; it remains on the document
    // for one cleanup phase and will be removed in the final migration step.

    /**
     * Persists one message into the target process's inbox without
     * recording a sender identity. Equivalent to
     * {@link #appendPending(String, PendingMessageDocument, String)} with
     * {@code senderProcessId = ""} — for legacy call-sites that don't yet
     * thread through the originating process id.
     */
    public boolean appendPending(String processId, PendingMessageDocument message) {
        return appendPending(processId, message, "");
    }

    /**
     * Persists one message into the target process's inbox, recording
     * {@code senderProcessId} on the resulting {@link EngineMessageDocument}.
     * Returns {@code true} if the target process exists.
     *
     * <p>Write-through: ack-on-persist semantics — the message is durable
     * (and idempotently dedup'd by {@code messageId}) the moment this returns.
     *
     * <p>The sender id is the {@link ThinkProcessDocument#getId()} of the
     * process that produced the message — Eddie when she steers a worker,
     * Arthur when he steers a sibling, the system component when there is
     * no owning process. Pass empty string when no sender is meaningful.
     * The receiver-side dedup logic ignores the sender; it's audit and
     * routing metadata for future cross-process replay.
     */
    public boolean appendPending(String processId, PendingMessageDocument message, @Nullable String senderProcessId) {
        Optional<ThinkProcessDocument> target = repository.findById(processId);
        if (target.isEmpty()) {
            log.warn("Pending append failed — process not found id='{}'", processId);
            return false;
        }
        EngineMessageDocument incoming = toEngineMessage(
                message, processId, target.get().getTenantId(), senderProcessId == null ? "" : senderProcessId);
        engineMessageService.acceptDelivery(incoming);
        eventPublisher.publishEvent(PendingQueueChangedEvent.added(
                processId, target.get().getSessionId(), target.get().getName(), incoming));
        log.debug(
                "Pending append id='{}' type={} messageId='{}' sender='{}'",
                processId,
                message.getType(),
                incoming.getMessageId(),
                incoming.getSenderProcessId());
        return true;
    }

    /**
     * Reads and consumes the pending inbox of {@code processId} — the
     * id-only form. The queue-change event then carries no source block and
     * the notification dispatcher resolves it (one lookup on that side).
     * Callers holding the document use {@link #drainPending(ThinkProcessDocument)}.
     */
    public List<PendingMessageDocument> drainPending(String processId) {
        return drainPending(processId, null, null);
    }

    /**
     * Reads and consumes the pending inbox of {@code process}.
     *
     * <p>Returns the messages that were delivered but not yet drained,
     * in insertion order. Returns an empty list if the process has no
     * pending work — never {@code null}. New messages that arrive
     * after this call become available for the next lane-turn
     * (Auto-Wakeup).
     *
     * <p>Takes the document, not just its id, so the queue-change event can
     * carry the source block without a second lookup — the caller holds the
     * document anyway and this is the hot drain path (every turn).
     */
    public List<PendingMessageDocument> drainPending(ThinkProcessDocument process) {
        return drainPending(process.getId(), process.getSessionId(), process.getName());
    }

    private List<PendingMessageDocument> drainPending(
            String processId, @Nullable String sessionId, @Nullable String processName) {
        List<EngineMessageDocument> docs = engineMessageService.drainInbox(processId);
        if (docs.isEmpty()) {
            return Collections.emptyList();
        }
        List<String> ids =
                docs.stream().map(EngineMessageDocument::getMessageId).toList();
        engineMessageService.markDrained(ids);
        log.debug("Pending drain id='{}' count={}", processId, docs.size());
        // Queue-uptake signal for the clients' "queued" display — the engine
        // just picked these up at a loop boundary. Published after
        // markDrained so a listener that re-reads the queue sees them gone.
        eventPublisher.publishEvent(PendingQueueChangedEvent.drained(processId, sessionId, processName, ids));
        return docs.stream().map(this::toPendingMessage).toList();
    }

    /**
     * Whether the pending inbox of {@code processId} holds at least one
     * delivered-but-not-drained message. Non-destructive — the engine uses
     * this at loop boundaries to decide whether to take fresh input up
     * mid-turn ("active message queue", see
     * {@code planning/archive/active-message-queue.md} §4 P1).
     */
    public boolean hasPending(String processId) {
        return engineMessageService.countInbox(processId) > 0;
    }

    /**
     * Number of queued-but-not-drained messages of {@code processId} — the
     * {@code queueDepth} half of the persist-bound steer ack.
     */
    public int countPending(String processId) {
        long count = engineMessageService.countInbox(processId);
        return count > Integer.MAX_VALUE ? Integer.MAX_VALUE : (int) count;
    }

    /**
     * Read-only view of the pending inbox of {@code processId} in arrival
     * order — the authoritative "queued messages" list behind the client
     * display. Unlike {@link #drainPending(ThinkProcessDocument)} this does
     * not consume anything.
     */
    public List<PendingMessageDocument> listPending(String processId) {
        return engineMessageService.drainInbox(processId).stream()
                .map(this::toPendingMessage)
                .toList();
    }

    // ─────────── Legacy <-> EngineMessage conversion ───────────
    // Delegated to {@link PendingMessageMapper}, which is the only copy of
    // the field list. It used to live here and was duplicated in
    // EngineMessageRouter — see that class's javadoc for what the second copy
    // cost. These two wrappers stay so the call sites in this file read as
    // before; they go away with the façade.

    private EngineMessageDocument toEngineMessage(
            PendingMessageDocument m, String targetProcessId, String tenantId, String senderProcessId) {
        return PendingMessageMapper.toEngineMessage(m, targetProcessId, tenantId, senderProcessId);
    }

    private PendingMessageDocument toPendingMessage(EngineMessageDocument e) {
        return PendingMessageMapper.toPendingMessage(e);
    }

    /**
     * Sets the out-of-band {@code haltRequested} flag. Used by the
     * pause/stop dispatch to ask cooperatively-yielding engines
     * (notably Arthur's drain-loop) to bail out of their current
     * runTurn so the queued status-transition task on the lane can
     * actually fire. Atomic — does not race with status updates.
     *
     * <p>Returns {@code true} if the row exists.
     */
    public boolean requestHalt(String id) {
        Query query = new Query(Criteria.where("_id").is(id));
        Update update = new Update().set("haltRequested", true);
        return mongoTemplate
                        .updateFirst(query, update, ThinkProcessDocument.class)
                        .getModifiedCount()
                > 0;
    }

    /**
     * Clears the {@code haltRequested} flag — called when the
     * pause-task on the lane has actually fired (status now
     * {@code PAUSED}, the flag served its purpose) and on resume.
     */
    public void clearHalt(String id) {
        Query query = new Query(Criteria.where("_id").is(id));
        Update update = new Update().set("haltRequested", false);
        mongoTemplate.updateFirst(query, update, ThinkProcessDocument.class);
    }

    /**
     * Cheap, race-free probe for the {@code haltRequested} flag —
     * engines call this between drain-loop iterations.
     */
    public boolean isHaltRequested(String id) {
        return repository
                .findById(id)
                .map(ThinkProcessDocument::isHaltRequested)
                .orElse(false);
    }

    /**
     * Cheap inspection of pending-queue length without consuming it.
     * Returns {@code 0} if the process is unknown.
     */
    public int pendingSize(String processId) {
        return (int) engineMessageService.countInbox(processId);
    }

    // ────────────────── Plan-Mode (Arthur) ──────────────────

    /**
     * Atomically transitions {@link ThinkProcessDocument#getMode()}.
     * Used by Arthur's action handlers ({@code START_PLAN},
     * {@code PROPOSE_PLAN}, {@code START_EXECUTION}). Independent of
     * {@link ThinkProcessStatus} — both fields evolve in their own
     * lifecycles.
     *
     * @return {@code true} if the row exists and the mode was set
     */
    public boolean updateMode(String id, ProcessMode mode) {
        Query query = new Query(Criteria.where("_id").is(id));
        Update update = new Update().set("mode", mode);
        UpdateResult result = mongoTemplate.updateFirst(query, update, ThinkProcessDocument.class);
        return result.getModifiedCount() > 0;
    }

    /**
     * Sets the connection-profile of every ThinkProcess belonging to a
     * given session. Called from {@code session.bind} / {@code session.resume}
     * handlers (see {@code engine-message-routing.md} §4.1.1) so the
     * tool-filter sees the current bound profile on the next lane turn.
     *
     * <p>{@code profile} may be {@code null} to clear the field — used
     * on unbind if the caller wants the field reset (default behaviour
     * is to leave the value in place since no lane runs without a bound
     * connection anyway).
     *
     * @return number of processes updated
     */
    public int updateBoundProfileForSession(String sessionId, @Nullable String profile) {
        Query query = new Query(Criteria.where("sessionId").is(sessionId));
        Update update = new Update().set("boundProfile", profile);
        UpdateResult result = mongoTemplate.updateMulti(query, update, ThinkProcessDocument.class);
        return (int) result.getModifiedCount();
    }

    /**
     * Retargets {@code projectId} on every process of a session — the
     * think-process half of a session move (see
     * {@code planning/archive/session-move.md}). {@code workingProjectId} (Eddie's
     * foreign "spot" project) is deliberately left untouched: it is a
     * cross-scope reference, not the process's home project. The caller
     * ({@code SessionMoveService}) guarantees no process is RUNNING.
     *
     * @return number of processes retargeted
     */
    public int retargetProject(String tenantId, String sessionId, String newProjectId) {
        Query query = new Query(
                Criteria.where("tenantId").is(tenantId).and("sessionId").is(sessionId));
        Update update = new Update().set("projectId", newProjectId);
        UpdateResult result = mongoTemplate.updateMulti(query, update, ThinkProcessDocument.class);
        int n = (int) result.getModifiedCount();
        if (n > 0) {
            log.info("Retargeted {} think-process(es) of session='{}' to projectId='{}'", n, sessionId, newProjectId);
        }
        return n;
    }

    // ─────────────────────────────────────────────────────────────────
    // Per-worker snapshot bookkeeping (workerLinks array on the parent
    // ThinkProcessDocument). Used by Eddie (full snapshot — Working-WS
    // pool + plan-mirror + triage working-memory) and Arthur (identity
    // + status only). See specification/public/eddie-engine.md §8 and
    // planning/archive/process-engine-reply-channel.md §9.
    // ─────────────────────────────────────────────────────────────────

    /**
     * Upserts a {@link WorkerLinkSnapshot} on the given parent process.
     * Match key is {@link WorkerLinkSnapshot#getWorkerProcessId()}: an
     * existing entry with the same worker id is replaced wholesale; if
     * none exists, the snapshot is appended.
     *
     * <p>Caller passes a complete snapshot — no partial-merge semantics.
     * Eddie's Channel-Adapter and Plan-Mirror update the relevant
     * fields on the loaded snapshot, then write the whole record back.
     * Arthur's {@code reconcileWorkerLinksFromInbox} does the same for
     * the identity-only subset. The parent lane is single-threaded, so
     * this read-modify-write is race-free per process.
     *
     * <p>Performed as two sequential {@code updateFirst} calls — first
     * a {@code $pull} matching by {@code workerProcessId}, then a
     * {@code $push} of the fresh snapshot. Combining both into a
     * single update document used to work but MongoDB 5+ rejects it
     * with {@code ConflictingUpdateOperators} (code 40, "Updating the
     * path 'workerLinks' would create a conflict at 'workerLinks'").
     * The pair is not atomic against an outside writer, but the parent
     * lane serialisation makes that a non-issue in practice.
     *
     * @return {@code true} if the document existed and was modified
     */
    public boolean upsertWorkerLink(String processId, WorkerLinkSnapshot snapshot) {
        if (snapshot.getWorkerProcessId() == null
                || snapshot.getWorkerProcessId().isBlank()) {
            throw new IllegalArgumentException("WorkerLinkSnapshot.workerProcessId must be set");
        }
        Query query = new Query(Criteria.where("_id").is(processId));
        mongoTemplate.updateFirst(
                query,
                new Update()
                        .pull("workerLinks", new org.bson.Document("workerProcessId", snapshot.getWorkerProcessId())),
                ThinkProcessDocument.class);
        UpdateResult result = mongoTemplate.updateFirst(
                query, new Update().push("workerLinks", snapshot), ThinkProcessDocument.class);
        return result.getModifiedCount() > 0;
    }

    /**
     * Removes the worker-link snapshot with the given
     * {@code workerProcessId}. No-op if no such entry exists.
     *
     * @return {@code true} if a snapshot was actually removed
     */
    public boolean removeWorkerLink(String processId, String workerProcessId) {
        Query query = new Query(Criteria.where("_id").is(processId));
        Update update = new Update().pull("workerLinks", new org.bson.Document("workerProcessId", workerProcessId));
        UpdateResult result = mongoTemplate.updateFirst(query, update, ThinkProcessDocument.class);
        return result.getModifiedCount() > 0;
    }

    /**
     * Reads all worker-link snapshots on the given parent process.
     * Empty list when the process is unknown or has none.
     */
    public List<WorkerLinkSnapshot> findWorkerLinks(String processId) {
        Query query = new Query(Criteria.where("_id").is(processId));
        ThinkProcessDocument doc = mongoTemplate.findOne(query, ThinkProcessDocument.class);
        if (doc == null || doc.getWorkerLinks() == null) return List.of();
        return List.copyOf(doc.getWorkerLinks());
    }

    /** Looks up a single worker-link snapshot by its {@code workerProcessId}. */
    public Optional<WorkerLinkSnapshot> findWorkerLink(String processId, String workerProcessId) {
        return findWorkerLinks(processId).stream()
                .filter(l -> workerProcessId.equals(l.getWorkerProcessId()))
                .findFirst();
    }

    // ─────────────────────────────────────────────────────────────────
    // Eddie's working-project pointer ("spot"). The home project lives
    // on {@link ThinkProcessDocument#getProjectId()} and never moves;
    // this field is the currently-coordinated foreign project.
    // See specification/public/eddie-engine.md (working-project concept).
    // ─────────────────────────────────────────────────────────────────

    /**
     * Atomically sets {@code workingProjectId} on Eddie's process. Pass
     * a {@code ProjectDocument.name}, not a Mongo id. Blank/null is
     * coerced to {@code null} so the field stays canonical.
     *
     * <p>Publishes a {@link WorkingProjectChangedEvent} when the spot
     * actually moved — the single write path covers the LLM
     * {@code project_switch} tool, the WS {@code project-switch} request
     * and Eddie's DELEGATE side-effect alike.
     *
     * @return {@code true} if the row exists and the spot now equals the
     *         requested value. A re-set of the identical value is a
     *         successful no-op (no event) — callers must not treat an
     *         idempotent switch as a failure.
     */
    public boolean setWorkingProjectId(String processId, @Nullable String workingProjectId) {
        String normalised = (workingProjectId == null || workingProjectId.isBlank()) ? null : workingProjectId.trim();
        Query query = new Query(Criteria.where("_id").is(processId));
        Update update = normalised == null
                ? new Update().unset("workingProjectId")
                : new Update().set("workingProjectId", normalised);
        ThinkProcessDocument prior = mongoTemplate.findAndModify(
                query, update, FindAndModifyOptions.options().returnNew(false), ThinkProcessDocument.class);
        if (prior == null) {
            return false;
        }
        boolean changed = !java.util.Objects.equals(normalised, prior.getWorkingProjectId());
        if (changed) {
            log.debug("Eddie working-project set id='{}' workingProjectId={}", processId, normalised);
            eventPublisher.publishEvent(
                    new WorkingProjectChangedEvent(processId, prior.getTenantId(), prior.getSessionId(), normalised));
        }
        return true;
    }

    /** Convenience — equivalent to {@code setWorkingProjectId(processId, null)}. */
    public boolean clearWorkingProjectId(String processId) {
        return setWorkingProjectId(processId, null);
    }

    /**
     * Replaces the entire TodoList. Called from {@code PROPOSE_PLAN}
     * (initial plan and edited plans alike — no merge, full replace).
     * Empty list clears the TodoList — used when a process leaves
     * {@code EXECUTING} cleanly back to {@code NORMAL}.
     *
     * @return {@code true} if the row exists and was updated
     */
    public boolean setTodos(String id, List<TodoItem> todos) {
        Query query = new Query(Criteria.where("_id").is(id));
        Update update = new Update().set("todos", new ArrayList<>(todos));
        UpdateResult result = mongoTemplate.updateFirst(query, update, ThinkProcessDocument.class);
        return result.getModifiedCount() > 0;
    }

    /**
     * Flips a process's {@link ThinkProcessDocument#isSilent machinery
     * flag} — set by the owning engine right after spawn for internal
     * workers whose chat transcript must stay out of the session-wide
     * scrollback and live push (Zaphod session heads). Atomic single-field
     * update, no lifecycle interplay.
     */
    public boolean setSilent(String processId, boolean silent) {
        Query query = new Query(Criteria.where("_id").is(processId));
        Update update = new Update().set("silent", silent);
        UpdateResult result = mongoTemplate.updateFirst(query, update, ThinkProcessDocument.class);
        return result.getModifiedCount() > 0;
    }

    /**
     * Appends new TodoItems to the list. Server-assigns IDs sequentially
     * (max-of-existing-numeric-IDs + 1, start at 1, never reused —
     * removed IDs leave gaps to avoid LLM confusion about stale
     * references). Each input item must carry {@code content}; {@code
     * status} is forced to {@code PENDING}; {@code id} is ignored.
     *
     * <p>Used by Frankie's {@code todo_create} tool (CRUD shape — see
     * {@code specification/public/frankie-engine.md §9}).
     *
     * <p>Optimistic-lock retry pattern mirrors {@link #updateTodoStatuses}.
     *
     * @return the items with their assigned IDs in insertion order, or
     *         {@code null} if the process row does not exist or the
     *         retry budget is exhausted
     */
    public @Nullable List<TodoItem> addTodos(String id, List<TodoItem> newItems) {
        if (newItems.isEmpty()) {
            return List.of();
        }
        for (int attempt = 0; attempt < 3; attempt++) {
            Optional<ThinkProcessDocument> opt = repository.findById(id);
            if (opt.isEmpty()) {
                return null;
            }
            ThinkProcessDocument doc = opt.get();
            List<TodoItem> current = doc.getTodos() == null ? new ArrayList<>() : new ArrayList<>(doc.getTodos());
            int next = nextTodoIdSeed(current);
            List<TodoItem> assigned = new ArrayList<>(newItems.size());
            for (TodoItem in : newItems) {
                TodoItem withId = TodoItem.builder()
                        .id(String.valueOf(next++))
                        .status(TodoStatus.PENDING)
                        .content(in.getContent())
                        .activeForm(in.getActiveForm())
                        .build();
                assigned.add(withId);
                current.add(withId);
            }
            Query query = new Query(Criteria.where("_id").is(id).and("version").is(doc.getVersion()));
            Update update = new Update().set("todos", current).inc("version", 1);
            UpdateResult result = mongoTemplate.updateFirst(query, update, ThinkProcessDocument.class);
            if (result.getModifiedCount() > 0) {
                return assigned;
            }
            // optimistic-lock conflict — retry
        }
        log.warn("addTodos: optimistic-lock retries exhausted id='{}'", id);
        return null;
    }

    /**
     * Per-item full-field merge by id. {@link TodoPatch} fields that
     * are non-null overwrite the persisted item; null fields leave the
     * existing value alone. Patches whose {@code id} doesn't match any
     * existing item are silently ignored.
     *
     * <p>Used by Frankie's {@code todo_update} tool. Distinct from
     * {@link #updateTodoStatuses}, which only touches status — kept
     * separate so Plan-Mode's narrower contract stays minimal.
     *
     * @return {@code true} if the row exists and at least one item
     *         was modified
     */
    public boolean updateTodos(String id, List<TodoPatch> patches) {
        if (patches.isEmpty()) {
            return false;
        }
        java.util.Map<String, TodoPatch> byId = new java.util.LinkedHashMap<>();
        for (TodoPatch p : patches) {
            if (p.id() != null && !p.id().isBlank()) {
                byId.put(p.id(), p);
            }
        }
        if (byId.isEmpty()) {
            return false;
        }
        for (int attempt = 0; attempt < 3; attempt++) {
            Optional<ThinkProcessDocument> opt = repository.findById(id);
            if (opt.isEmpty()) {
                return false;
            }
            ThinkProcessDocument doc = opt.get();
            List<TodoItem> current = doc.getTodos();
            if (current == null || current.isEmpty()) {
                return false;
            }
            List<TodoItem> updated = new ArrayList<>(current.size());
            boolean changed = false;
            for (TodoItem item : current) {
                TodoPatch p = byId.get(item.getId());
                if (p == null) {
                    updated.add(item);
                    continue;
                }
                TodoStatus newStatus = p.status() != null ? p.status() : item.getStatus();
                String newContent = p.content() != null && !p.content().isBlank() ? p.content() : item.getContent();
                String newActiveForm = p.activeForm() != null ? p.activeForm() : item.getActiveForm();
                if (newStatus == item.getStatus()
                        && java.util.Objects.equals(newContent, item.getContent())
                        && java.util.Objects.equals(newActiveForm, item.getActiveForm())) {
                    updated.add(item);
                    continue;
                }
                updated.add(TodoItem.builder()
                        .id(item.getId())
                        .status(newStatus)
                        .content(newContent)
                        .activeForm(newActiveForm)
                        .build());
                changed = true;
            }
            if (!changed) {
                return false;
            }
            Query query = new Query(Criteria.where("_id").is(id).and("version").is(doc.getVersion()));
            Update update = new Update().set("todos", updated).inc("version", 1);
            UpdateResult result = mongoTemplate.updateFirst(query, update, ThinkProcessDocument.class);
            if (result.getModifiedCount() > 0) {
                return true;
            }
        }
        log.warn("updateTodos: optimistic-lock retries exhausted id='{}'", id);
        return false;
    }

    /**
     * Removes TodoItems by id. Unknown IDs are silently skipped (no
     * error). Returns the number of items actually removed.
     *
     * <p>Used by Frankie's {@code todo_remove} tool.
     */
    public int removeTodos(String id, List<String> idsToRemove) {
        if (idsToRemove.isEmpty()) {
            return 0;
        }
        java.util.Set<String> dropSet = new java.util.HashSet<>(idsToRemove);
        for (int attempt = 0; attempt < 3; attempt++) {
            Optional<ThinkProcessDocument> opt = repository.findById(id);
            if (opt.isEmpty()) {
                return 0;
            }
            ThinkProcessDocument doc = opt.get();
            List<TodoItem> current = doc.getTodos();
            if (current == null || current.isEmpty()) {
                return 0;
            }
            List<TodoItem> kept = new ArrayList<>(current.size());
            int removed = 0;
            for (TodoItem item : current) {
                if (dropSet.contains(item.getId())) {
                    removed++;
                } else {
                    kept.add(item);
                }
            }
            if (removed == 0) {
                return 0;
            }
            Query query = new Query(Criteria.where("_id").is(id).and("version").is(doc.getVersion()));
            Update update = new Update().set("todos", kept).inc("version", 1);
            UpdateResult result = mongoTemplate.updateFirst(query, update, ThinkProcessDocument.class);
            if (result.getModifiedCount() > 0) {
                return removed;
            }
        }
        log.warn("removeTodos: optimistic-lock retries exhausted id='{}'", id);
        return 0;
    }

    private static int nextTodoIdSeed(List<TodoItem> current) {
        int max = 0;
        for (TodoItem t : current) {
            String tid = t.getId();
            if (tid == null) continue;
            try {
                int n = Integer.parseInt(tid);
                if (n > max) max = n;
            } catch (NumberFormatException ignored) {
                // non-numeric IDs from legacy callers — ignore, seed
                // still climbs above any future numeric IDs we assign.
            }
        }
        return max + 1;
    }

    /**
     * Atomically updates the status of selected TodoItems by id. Items
     * not in {@code updates} are left untouched. Items in {@code updates}
     * but not present in the document are silently ignored (no error,
     * no insert).
     *
     * <p>Implementation reads the current list, applies updates in
     * memory, and writes back via {@code findAndModify} with optimistic
     * locking ({@link ThinkProcessDocument#getVersion()}). Concurrent
     * updates on different items race-free; same-item conflicts retry
     * once.
     *
     * @return {@code true} if the row exists and any item was updated
     */
    public boolean updateTodoStatuses(String id, Map<String, TodoStatus> updates) {
        if (updates.isEmpty()) {
            return false;
        }
        for (int attempt = 0; attempt < 3; attempt++) {
            Optional<ThinkProcessDocument> opt = repository.findById(id);
            if (opt.isEmpty()) {
                return false;
            }
            ThinkProcessDocument doc = opt.get();
            List<TodoItem> current = doc.getTodos();
            if (current == null || current.isEmpty()) {
                return false;
            }
            List<TodoItem> updated = new ArrayList<>(current.size());
            boolean changed = false;
            for (TodoItem item : current) {
                TodoStatus newStatus = updates.get(item.getId());
                if (newStatus != null && newStatus != item.getStatus()) {
                    updated.add(TodoItem.builder()
                            .id(item.getId())
                            .status(newStatus)
                            .content(item.getContent())
                            .activeForm(item.getActiveForm())
                            .build());
                    changed = true;
                } else {
                    updated.add(item);
                }
            }
            if (!changed) {
                return false;
            }
            Query query = new Query(Criteria.where("_id").is(id).and("version").is(doc.getVersion()));
            Update update = new Update().set("todos", updated).inc("version", 1);
            UpdateResult result = mongoTemplate.updateFirst(query, update, ThinkProcessDocument.class);
            if (result.getModifiedCount() > 0) {
                return true;
            }
            // optimistic-lock conflict — retry
        }
        log.warn("updateTodoStatuses: optimistic-lock retries exhausted id='{}'", id);
        return false;
    }

    // ────────────────── Tool-Schema-Deferral ──────────────────

    /**
     * Records that the LLM has activated the deferred tool {@code name}
     * on this process — bumping the entry to the current instant if it
     * already exists (sliding TTL via per-use refresh). Returns {@code
     * true} iff the row exists and was updated.
     *
     * <p>Stamping happens via dotted-key Mongo update so concurrent
     * activations of different tools don't race on the embedded map.
     */
    public boolean activateDeferredTool(String id, String toolName) {
        return activateDeferredTool(id, toolName, Instant.now());
    }

    /** Test-friendly variant — pass an explicit instant. */
    public boolean activateDeferredTool(String id, String toolName, Instant at) {
        if (toolName == null || toolName.isBlank()) {
            return false;
        }
        Query query = new Query(Criteria.where("_id").is(id));
        Update update = new Update().set("activatedDeferredTools." + toolName, at);
        return mongoTemplate
                        .updateFirst(query, update, ThinkProcessDocument.class)
                        .getModifiedCount()
                > 0;
    }

    /**
     * Reads the live {@code activatedDeferredTools} map from Mongo for
     * the given process — bypasses any caller-side {@link ThinkProcessDocument}
     * snapshot. Used by the engine context so within-turn activations
     * (via {@code tool_description}) become visible to the next
     * action-loop iteration without reloading the entire process doc.
     *
     * @return the activation map (possibly empty); empty map if the
     *         process doesn't exist
     */
    public Map<String, Instant> getActivatedDeferredTools(String id) {
        Query query = new Query(Criteria.where("_id").is(id));
        query.fields().include("activatedDeferredTools");
        ThinkProcessDocument doc = mongoTemplate.findOne(query, ThinkProcessDocument.class);
        if (doc == null || doc.getActivatedDeferredTools() == null) {
            return Map.of();
        }
        return Map.copyOf(doc.getActivatedDeferredTools());
    }

    /**
     * Drops every entry from {@link ThinkProcessDocument#getActivatedDeferredTools()}
     * whose timestamp is strictly older than {@code cutoff}. Implementation
     * does a read-update-write with optimistic locking — concurrent
     * activations during cleanup retry once.
     *
     * @return number of entries removed (0 when there's nothing to do)
     */
    public int cleanupDecayedActivations(String id, Instant cutoff) {
        for (int attempt = 0; attempt < 3; attempt++) {
            Optional<ThinkProcessDocument> opt = repository.findById(id);
            if (opt.isEmpty()) return 0;
            ThinkProcessDocument doc = opt.get();
            Map<String, Instant> current = doc.getActivatedDeferredTools();
            if (current == null || current.isEmpty()) return 0;
            Map<String, Instant> kept = new LinkedHashMap<>();
            int removed = 0;
            for (Map.Entry<String, Instant> e : current.entrySet()) {
                if (e.getValue() != null && e.getValue().isAfter(cutoff)) {
                    kept.put(e.getKey(), e.getValue());
                } else {
                    removed++;
                }
            }
            if (removed == 0) return 0;
            Query query = new Query(Criteria.where("_id").is(id).and("version").is(doc.getVersion()));
            Update update = new Update().set("activatedDeferredTools", kept).inc("version", 1);
            UpdateResult result = mongoTemplate.updateFirst(query, update, ThinkProcessDocument.class);
            if (result.getModifiedCount() > 0) return removed;
            // optimistic-lock conflict — retry
        }
        log.warn("cleanupDecayedActivations: optimistic-lock retries exhausted id='{}'", id);
        return 0;
    }

    // ──────────────────── Volatile context-assembly state ────────────────
    // readState (LRU) + shownOnce (set). See ThinkProcessDocument fields
    // and planning/archive/brain-context-assembler.md §3 + §4. All updates here
    // are atomic Mongo operations — the in-memory ThinkProcessDocument
    // the caller holds may be stale after these calls.

    /**
     * Appends a fresh {@link ReadStateEntry} to {@code readState} and
     * trims the array to the most recent {@code maxEntries} (LRU
     * eviction at the head). Atomic via Mongo {@code $push} with
     * {@code $slice}. No-op when {@code processId} or {@code entry} is
     * blank/null.
     *
     * <p>Bytes-based eviction (the plan's {@code maxBytes} cap) is not
     * applied here — it would require a read-modify-write loop and the
     * size impact of typical entries is small. A periodic cleanup task
     * may enforce a byte budget later if needed.
     */
    public void appendReadStateEntry(String processId, ReadStateEntry entry, int maxEntries) {
        if (processId == null || processId.isBlank() || entry == null) return;
        int slice = Math.max(1, maxEntries);
        Query q = new Query(Criteria.where("_id").is(processId));
        Update u = new Update().push("readState").slice(-slice).each(entry);
        mongoTemplate.updateFirst(q, u, ThinkProcessDocument.class);
    }

    /**
     * Atomically adds {@code marker} to {@code shownOnce} (Mongo
     * {@code $addToSet}). Returns whether the set actually grew —
     * {@code true} on first add, {@code false} when the marker was
     * already present. The result is computed by re-reading the
     * document; for the {@code shownOnce}-bound check the caller
     * decides what to do.
     *
     * <p>No-op (returns {@code false}) for blank input.
     */
    public boolean tryAddShownOnce(String processId, String marker) {
        if (processId == null || processId.isBlank() || marker == null || marker.isBlank()) {
            return false;
        }
        Query q = new Query(Criteria.where("_id").is(processId));
        Update u = new Update().addToSet("shownOnce", marker);
        UpdateResult r = mongoTemplate.updateFirst(q, u, ThinkProcessDocument.class);
        if (r.getModifiedCount() == 0) {
            // Either the marker was already in the set (idempotent) or
            // the process row doesn't exist. Distinguish by re-checking
            // for the doc — a missing row counts as "not added", a
            // present row with the marker counts as "already there".
            return false;
        }
        return true;
    }

    /**
     * Drops both {@code readState} and {@code shownOnce} on a process.
     * Used at session-close or by an explicit reset command.
     */
    public void clearVolatileContextState(String processId) {
        if (processId == null || processId.isBlank()) return;
        Query q = new Query(Criteria.where("_id").is(processId));
        Update u = new Update().set("readState", new ArrayList<>()).set("shownOnce", new LinkedHashSet<>());
        mongoTemplate.updateFirst(q, u, ThinkProcessDocument.class);
    }

    public void delete(String id) {
        repository.deleteById(id);
    }

    /** Drops all processes of a session (session-close cleanup). */
    public long deleteBySession(String tenantId, String sessionId) {
        long n = repository.deleteByTenantIdAndSessionId(tenantId, sessionId);
        if (n > 0) {
            log.info("Deleted {} think-processes for session tenant='{}' session='{}'", n, tenantId, sessionId);
        }
        return n;
    }

    public static class ThinkProcessAlreadyExistsException extends RuntimeException {
        public ThinkProcessAlreadyExistsException(String message) {
            super(message);
        }
    }
}
