package de.mhus.vance.shared.memory;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.data.domain.Sort;
import org.springframework.data.mongodb.core.BulkOperations;
import org.springframework.data.mongodb.core.MongoTemplate;
import org.springframework.data.mongodb.core.query.Criteria;
import org.springframework.data.mongodb.core.query.Query;
import org.springframework.data.mongodb.core.query.Update;
import org.springframework.stereotype.Service;

/**
 * Memory lifecycle and lookup — the single entry point to memory data.
 *
 * <p>Reads are sorted by {@code createdAt} ascending, the natural order
 * a consumer would replay them in. {@code activeBy*} variants exclude
 * superseded entries so callers don't have to filter manually.
 */
@Service
@RequiredArgsConstructor
@Slf4j
public class MemoryService {

    private static final Sort BY_CREATED = Sort.by(Sort.Direction.ASC, "createdAt");

    private final MemoryRepository repository;
    private final MongoTemplate mongoTemplate;

    // ──────────────────── Writes ────────────────────

    /**
     * Persists {@code entry}. {@code createdAt} is filled by the
     * framework on insert; callers don't set it.
     */
    public MemoryDocument save(MemoryDocument entry) {
        MemoryDocument saved = repository.save(entry);
        log.debug(
                "Memory saved tenant='{}' project='{}' session='{}' process='{}' kind={} id='{}'",
                saved.getTenantId(),
                saved.getProjectId(),
                saved.getSessionId(),
                saved.getThinkProcessId(),
                saved.getKind(),
                saved.getId());
        return saved;
    }

    /**
     * Bulk-inserts a list of memory copies (each with {@code id == null})
     * in one round-trip, preserving input order so the caller can zip the
     * returned ids back to the source entries for id remapping. Used by
     * the session-duplicate path — deliberately side-effect free (no
     * supersede chaining; the caller re-establishes those links).
     */
    public List<MemoryDocument> insertCopies(List<MemoryDocument> copies) {
        if (copies.isEmpty()) return List.of();
        // @CreatedDate auditing overwrites createdAt on insert; stash and
        // restore the source timestamps so the copied compaction chain keeps
        // its original chronology.
        List<Instant> intended = new ArrayList<>(copies.size());
        for (MemoryDocument c : copies) intended.add(c.getCreatedAt());
        List<MemoryDocument> saved = repository.saveAll(copies);
        BulkOperations bulk = mongoTemplate.bulkOps(BulkOperations.BulkMode.UNORDERED, MemoryDocument.class);
        boolean any = false;
        for (int i = 0; i < saved.size(); i++) {
            Instant ts = intended.get(i);
            if (ts == null) continue;
            bulk.updateOne(
                    new Query(Criteria.where("_id").is(saved.get(i).getId())), new Update().set("createdAt", ts));
            saved.get(i).setCreatedAt(ts);
            any = true;
        }
        if (any) bulk.execute();
        log.debug("Inserted {} memory copies", saved.size());
        return saved;
    }

    /**
     * Marks {@code oldId} as replaced by {@code newId} (which must
     * already be persisted). Idempotent on already-superseded entries.
     */
    public Optional<MemoryDocument> supersede(String oldId, String newId) {
        return markSuperseded(oldId, newId);
    }

    /**
     * Marks {@code id} as superseded with no replacement — the
     * scratchpad-style "delete" path. The record stays in the
     * database, audit-readable, but the {@code activeBy*} queries
     * stop returning it.
     */
    public Optional<MemoryDocument> markDeleted(String id) {
        return markSuperseded(id, null);
    }

    private Optional<MemoryDocument> markSuperseded(String id, @org.jspecify.annotations.Nullable String newId) {
        Optional<MemoryDocument> opt = repository.findById(id);
        if (opt.isEmpty()) return opt;
        MemoryDocument doc = opt.get();
        if (doc.getSupersededAt() != null) {
            return opt; // already superseded — leave timestamps alone.
        }
        doc.setSupersededByMemoryId(newId);
        doc.setSupersededAt(Instant.now());
        return Optional.of(repository.save(doc));
    }

    // ──────────────────── Reads ────────────────────

    public Optional<MemoryDocument> findById(String id) {
        return repository.findById(id);
    }

    public List<MemoryDocument> listByProcess(String tenantId, String thinkProcessId) {
        return repository.findByTenantIdAndThinkProcessId(tenantId, thinkProcessId, BY_CREATED);
    }

    public List<MemoryDocument> listByProcessAndKind(String tenantId, String thinkProcessId, MemoryKind kind) {
        return repository.findByTenantIdAndThinkProcessIdAndKind(tenantId, thinkProcessId, kind, BY_CREATED);
    }

    /** Process-scoped, only entries that haven't been superseded yet. */
    public List<MemoryDocument> activeByProcessAndKind(String tenantId, String thinkProcessId, MemoryKind kind) {
        return repository.findByTenantIdAndThinkProcessIdAndKindAndSupersededAtIsNull(
                tenantId, thinkProcessId, kind, BY_CREATED);
    }

    /**
     * Active entries for a {@code (process, kind, title)} triple — the
     * scratchpad named-slot lookup. Returns the most-recent active
     * entry first; usually there's at most one but the list shape lets
     * callers detect a write-write race if it ever happens.
     */
    public List<MemoryDocument> activeByProcessKindAndTitle(
            String tenantId, String thinkProcessId, MemoryKind kind, String title) {
        return repository.findByTenantIdAndThinkProcessIdAndKindAndTitleAndSupersededAtIsNull(
                tenantId, thinkProcessId, kind, title, Sort.by(Sort.Direction.DESC, "createdAt"));
    }

    public List<MemoryDocument> listBySessionAndKind(String tenantId, String sessionId, MemoryKind kind) {
        return repository.findByTenantIdAndSessionIdAndKind(tenantId, sessionId, kind, BY_CREATED);
    }

    /**
     * Every memory carrying {@code sessionId} — of any kind, session-
     * scoped and process-scoped alike (compaction memories set both
     * {@code sessionId} and {@code thinkProcessId}). Used by the
     * session-duplicate path to collect the conversation memory to copy.
     */
    public List<MemoryDocument> listBySession(String tenantId, String sessionId) {
        return repository.findByTenantIdAndSessionId(tenantId, sessionId, BY_CREATED);
    }

    /**
     * The current (non-superseded) project-scoped entry of {@code kind} whose
     * {@code metadata.<metadataKey>} equals {@code value} — the lookup for
     * per-subject chains such as the review register. Project-scoped means no
     * session and no process: a process- or session-bound entry with the same
     * metadata is not this chain. Newest first when a write-write race left two.
     */
    public Optional<MemoryDocument> activeProjectEntryByMetadata(
            String tenantId, String projectId, MemoryKind kind, String metadataKey, String value) {
        Query query = new Query(Criteria.where("tenantId")
                        .is(tenantId)
                        .and("projectId")
                        .is(projectId)
                        .and("kind")
                        .is(kind)
                        .and("sessionId")
                        .is(null)
                        .and("thinkProcessId")
                        .is(null)
                        .and("supersededAt")
                        .is(null)
                        .and("metadata." + metadataKey)
                        .is(value))
                .with(Sort.by(Sort.Direction.DESC, "createdAt"))
                .limit(1);
        return Optional.ofNullable(mongoTemplate.findOne(query, MemoryDocument.class));
    }

    public List<MemoryDocument> listByProjectAndKind(String tenantId, String projectId, MemoryKind kind) {
        return repository.findByTenantIdAndProjectIdAndKind(tenantId, projectId, kind, BY_CREATED);
    }

    // ──────────────────── Cleanup ────────────────────

    /** Drops every memory entry owned by a process. Used on process delete. */
    public long deleteByProcess(String tenantId, String thinkProcessId) {
        long n = repository.deleteByTenantIdAndThinkProcessId(tenantId, thinkProcessId);
        if (n > 0) {
            log.info("Deleted {} memory entries for process tenant='{}' process='{}'", n, tenantId, thinkProcessId);
        }
        return n;
    }

    /**
     * Drops the session's ephemeral working memory — every memory carrying
     * {@code sessionId} (session- and process-scoped) <em>except</em>
     * {@link MemoryKind#INSIGHT}. Used by the session move/delete cleanup
     * (see {@code planning/archive/session-move.md}): compaction summaries,
     * scratchpad and plan entries are session-private and go, but INSIGHTs
     * are knowledge-graph promotions ({@code PrakPromotionService}) — they
     * are project-durable and may be referenced by relations, so deleting
     * them would silently lose knowledge and dangle those references.
     * Project- and tenant-scoped memories (no {@code sessionId}) are
     * untouched.
     */
    public long deleteBySession(String tenantId, String sessionId) {
        long n = repository.deleteByTenantIdAndSessionIdAndKindNot(tenantId, sessionId, MemoryKind.INSIGHT);
        if (n > 0) {
            log.info(
                    "Deleted {} working-memory entries for session tenant='{}' session='{}' " + "(INSIGHTs preserved)",
                    n,
                    tenantId,
                    sessionId);
        }
        return n;
    }
}
