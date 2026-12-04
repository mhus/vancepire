package de.mhus.vance.shared.document;

import de.mhus.vance.shared.storage.StorageService;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.function.Consumer;
import java.util.stream.Stream;
import java.util.zip.GZIPInputStream;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.jspecify.annotations.Nullable;
import org.springframework.data.domain.Sort;
import org.springframework.data.mongodb.core.MongoTemplate;
import org.springframework.data.mongodb.core.aggregation.Aggregation;
import org.springframework.data.mongodb.core.aggregation.AggregationOptions;
import org.springframework.data.mongodb.core.query.Criteria;
import org.springframework.data.mongodb.core.query.Query;
import org.springframework.data.mongodb.core.query.Update;
import org.springframework.stereotype.Service;

/**
 * Owns the {@code document_archives} collection. Read+write entry point for
 * every operation on archived document versions:
 *
 * <ul>
 *   <li>{@link #archiveCurrent(DocumentDocument)} — snapshot the live row;
 *       pointer-move of the live document's {@code storageId} into the
 *       archive entry (no blob copy).</li>
 *   <li>{@link #restore(DocumentArchiveDocument)} — copy the archive's
 *       blob (or inline text) for the live document to swap in. The archive
 *       row stays untouched.</li>
 *   <li>{@link #deleteArchive(String)} — delete one archive row + its
 *       (now exclusively owned) blob.</li>
 *   <li>{@link #deleteAllForLineage(String, String, String)} — clean up
 *       every archive entry of a lineage when the live document is hard-deleted.</li>
 * </ul>
 *
 * <p>Storage-ownership rule (no reference counting): the {@code storageId}
 * referenced by an archive entry is owned exclusively by that entry — never
 * shared with the live document or with another archive. {@code archiveCurrent}
 * preserves this by <em>moving</em> the pointer; {@code restore} preserves it
 * by <em>duplicating</em> the blob; {@code deleteArchive} can therefore delete
 * the blob safely.
 */
@Service
@RequiredArgsConstructor
@Slf4j
public class DocumentArchiveService {

    private final DocumentArchiveRepository repository;
    private final StorageService storageService;
    private final MongoTemplate mongoTemplate;

    /**
     * Snapshot {@code doc} into a new archive entry. The live document's
     * {@code storageId} pointer is moved over (the caller, typically
     * {@link DocumentService#update}, will replace it on the live row with
     * the fresh blob it's about to write). Inline content is copied as a
     * string (small, cheap).
     *
     * <p>Mutates the passed-in {@code doc} only by clearing its
     * {@code storageId} once successfully transferred — the caller must
     * not re-use that pointer afterwards.
     *
     * @return the persisted archive entry.
     */
    public DocumentArchiveDocument archiveCurrent(DocumentDocument doc) {
        if (doc.getId() == null) {
            throw new IllegalArgumentException("Cannot archive a transient document (id == null)");
        }
        if (doc.getLineageId() == null || doc.getLineageId().isBlank()) {
            throw new IllegalArgumentException("Cannot archive document id='" + doc.getId() + "' without lineageId");
        }
        String movedStorageId = doc.getStorageId();
        DocumentArchiveDocument entry = DocumentArchiveDocument.builder()
                .lineageId(doc.getLineageId())
                .originalDocumentId(doc.getId())
                .tenantId(doc.getTenantId())
                .projectId(doc.getProjectId())
                .path(doc.getPath())
                .name(doc.getName())
                .title(doc.getTitle())
                .tags(doc.getTags() == null ? new java.util.ArrayList<>() : new java.util.ArrayList<>(doc.getTags()))
                .mimeType(doc.getMimeType())
                .size(doc.getSize())
                .storageId(movedStorageId)
                .compressed(doc.isCompressed())
                .kind(doc.getKind())
                .reviewState(doc.effectiveReviewState())
                .headers(doc.getHeaders() == null ? new LinkedHashMap<>() : new LinkedHashMap<>(doc.getHeaders()))
                .createdBy(doc.getCreatedBy())
                .archivedAt(Instant.now())
                .notes(doc.getNotes() == null ? new LinkedHashMap<>() : new LinkedHashMap<>(doc.getNotes()))
                .build();
        DocumentArchiveDocument saved = repository.save(entry);
        if (movedStorageId != null) {
            // The pointer is now exclusively owned by the archive entry.
            // Clear it on the in-memory live document so the caller cannot
            // accidentally delete it through StorageService.delete().
            doc.setStorageId(null);
        }
        log.info(
                "Archived document tenantId='{}' projectId='{}' path='{}' lineageId='{}' archiveId='{}' archivedAt='{}'",
                saved.getTenantId(),
                saved.getProjectId(),
                saved.getPath(),
                saved.getLineageId(),
                saved.getId(),
                saved.getArchivedAt());
        return saved;
    }

    /**
     * Snapshot {@code doc} into a new archive entry <em>without</em> stealing
     * the live document's blob. Unlike {@link #archiveCurrent} — which
     * pointer-moves the {@code storageId} because the overwrite path writes a
     * fresh live blob immediately afterwards — this duplicates the blob so the
     * live document keeps its own copy. Used by the manual "create version now"
     * action ({@link DocumentService#createVersionNow}) where no new content
     * follows the snapshot.
     *
     * <p>Storage-ownership stays exclusive: the archive gets a freshly
     * {@linkplain StorageService#duplicate duplicated} blob, the live document
     * keeps its original. The passed-in {@code doc} is left untouched.
     *
     * @return the persisted archive entry.
     */
    public DocumentArchiveDocument archiveSnapshot(DocumentDocument doc) {
        if (doc.getId() == null) {
            throw new IllegalArgumentException("Cannot archive a transient document (id == null)");
        }
        if (doc.getLineageId() == null || doc.getLineageId().isBlank()) {
            throw new IllegalArgumentException("Cannot archive document id='" + doc.getId() + "' without lineageId");
        }
        String liveStorageId = doc.getStorageId();
        String archiveStorageId = null;
        if (liveStorageId != null) {
            archiveStorageId = storageService.duplicate(liveStorageId, doc.getTenantId());
            if (archiveStorageId == null) {
                throw new IllegalStateException("Failed to duplicate storage blob '" + liveStorageId
                        + "' for snapshot — document id='" + doc.getId() + "'");
            }
        }
        DocumentArchiveDocument entry = DocumentArchiveDocument.builder()
                .lineageId(doc.getLineageId())
                .originalDocumentId(doc.getId())
                .tenantId(doc.getTenantId())
                .projectId(doc.getProjectId())
                .path(doc.getPath())
                .name(doc.getName())
                .title(doc.getTitle())
                .tags(doc.getTags() == null ? new java.util.ArrayList<>() : new java.util.ArrayList<>(doc.getTags()))
                .mimeType(doc.getMimeType())
                .size(doc.getSize())
                .storageId(archiveStorageId)
                .compressed(doc.isCompressed())
                .kind(doc.getKind())
                .reviewState(doc.effectiveReviewState())
                .headers(doc.getHeaders() == null ? new LinkedHashMap<>() : new LinkedHashMap<>(doc.getHeaders()))
                .createdBy(doc.getCreatedBy())
                .archivedAt(Instant.now())
                .notes(doc.getNotes() == null ? new LinkedHashMap<>() : new LinkedHashMap<>(doc.getNotes()))
                .build();
        DocumentArchiveDocument saved = repository.save(entry);
        log.info(
                "Snapshotted document tenantId='{}' projectId='{}' path='{}' lineageId='{}' archiveId='{}' archivedAt='{}'",
                saved.getTenantId(),
                saved.getProjectId(),
                saved.getPath(),
                saved.getLineageId(),
                saved.getId(),
                saved.getArchivedAt());
        return saved;
    }

    /**
     * Materialise the body of an archive entry. Inline entries return a
     * fresh {@link ByteArrayInputStream}; storage-backed entries return
     * the stream from {@link StorageService#load}. Caller closes.
     */
    public InputStream loadContent(DocumentArchiveDocument archive) {
        String sid = archive.getStorageId();
        if (sid == null) {
            return InputStream.nullInputStream();
        }
        InputStream stream = storageService.load(sid);
        if (stream == null) {
            log.warn("StorageService returned null for archive id='{}' storageId='{}'", archive.getId(), sid);
            return InputStream.nullInputStream();
        }
        if (archive.isCompressed()) {
            try {
                return new GZIPInputStream(stream);
            } catch (IOException e) {
                log.warn(
                        "Failed to open gzip stream for archive id='{}' storageId='{}': {}",
                        archive.getId(),
                        sid,
                        e.toString());
                try {
                    stream.close();
                } catch (IOException ignored) {
                    /* best effort */
                }
                return InputStream.nullInputStream();
            }
        }
        return stream;
    }

    /**
     * Read the body of {@code archive} as a UTF-8 string. Returns an
     * empty string if the underlying blob is unreadable.
     */
    public String readContentAsString(DocumentArchiveDocument archive) {
        try (InputStream in = loadContent(archive)) {
            return new String(in.readAllBytes(), StandardCharsets.UTF_8);
        } catch (IOException e) {
            log.warn(
                    "Failed to read archive id='{}' lineageId='{}': {}",
                    archive.getId(),
                    archive.getLineageId(),
                    e.toString());
            return "";
        }
    }

    /**
     * Prepare a restore payload from {@code archive}. Inline entries return
     * the snapshot text as-is; storage-backed entries get a freshly
     * {@linkplain StorageService#duplicate duplicated} blob so the live
     * document never shares a blob with the archive.
     *
     * @return a {@link RestorePayload} the caller assigns onto the live
     *         document. Mutually exclusive: exactly one of
     *         {@link RestorePayload#inlineText} / {@link RestorePayload#storageId}
     *         is set.
     */
    public RestorePayload restore(DocumentArchiveDocument archive) {
        String sid = archive.getStorageId();
        if (sid == null) {
            // Empty archive — restoring yields an empty live document.
            return new RestorePayload(
                    null,
                    false,
                    0L,
                    archive.getMimeType(),
                    archive.getTitle(),
                    new java.util.ArrayList<>(archive.getTags()));
        }
        String dupId = storageService.duplicate(sid, archive.getTenantId());
        if (dupId == null) {
            throw new IllegalStateException("Failed to duplicate storage blob '" + sid + "' for restore — "
                    + "archive id='" + archive.getId() + "'");
        }
        // duplicate() copies raw bytes — gzip wrapper (if any) carries over,
        // so the compressed flag of the archive applies to the new blob too.
        return new RestorePayload(
                dupId,
                archive.isCompressed(),
                archive.getSize(),
                archive.getMimeType(),
                archive.getTitle(),
                new java.util.ArrayList<>(archive.getTags()));
    }

    /**
     * Delete one archive entry and its (exclusively owned) blob.
     * No-op if {@code archiveId} is unknown.
     */
    public void deleteArchive(String archiveId) {
        Optional<DocumentArchiveDocument> opt = repository.findById(archiveId);
        if (opt.isEmpty()) return;
        DocumentArchiveDocument archive = opt.get();
        String sid = archive.getStorageId();
        if (sid != null) {
            try {
                storageService.delete(sid);
            } catch (Exception e) {
                log.warn("Failed to delete storage blob for archive id='{}' storageId='{}'", archiveId, sid, e);
            }
        }
        repository.delete(archive);
        log.info(
                "Deleted archive id='{}' lineageId='{}' path='{}'",
                archive.getId(),
                archive.getLineageId(),
                archive.getPath());
    }

    /**
     * Wipe every archive entry for the lineage. Called by
     * {@link DocumentService#delete} when the live document is hard-deleted
     * so we don't leak archive rows + blobs that no live document points to.
     *
     * @return number of archive entries deleted.
     */
    public long deleteAllForLineage(String tenantId, String projectId, String lineageId) {
        if (lineageId == null || lineageId.isBlank()) return 0;
        List<DocumentArchiveDocument> archives =
                repository.findByTenantIdAndProjectIdAndLineageIdOrderByArchivedAtDesc(tenantId, projectId, lineageId);
        for (DocumentArchiveDocument a : archives) {
            String sid = a.getStorageId();
            if (sid != null) {
                try {
                    storageService.delete(sid);
                } catch (Exception e) {
                    log.warn("Failed to delete storage blob for archive id='{}' storageId='{}'", a.getId(), sid, e);
                }
            }
        }
        long deleted = repository.deleteByTenantIdAndProjectIdAndLineageId(tenantId, projectId, lineageId);
        if (deleted > 0) {
            log.info(
                    "Deleted {} archive entries for tenantId='{}' projectId='{}' lineageId='{}'",
                    deleted,
                    tenantId,
                    projectId,
                    lineageId);
        }
        return deleted;
    }

    /**
     * Re-home every archive entry of a lineage into another project. Used when
     * the live document moves across projects: the history follows it. The
     * entries keep their blobs and their original {@code path} (the path a
     * version had when it was current stays a historical fact).
     *
     * @return number of entries moved.
     */
    public long moveLineage(String tenantId, String fromProjectId, String toProjectId, String lineageId) {
        if (lineageId == null || lineageId.isBlank()) return 0;
        long moved = mongoTemplate
                .updateMulti(
                        Query.query(Criteria.where("tenantId")
                                .is(tenantId)
                                .and("projectId")
                                .is(fromProjectId)
                                .and("lineageId")
                                .is(lineageId)),
                        new Update().set("projectId", toProjectId),
                        DocumentArchiveDocument.class)
                .getModifiedCount();
        if (moved > 0) {
            log.info(
                    "Moved {} archive entries tenantId='{}' from projectId='{}' to '{}' lineageId='{}'",
                    moved,
                    tenantId,
                    fromProjectId,
                    toProjectId,
                    lineageId);
        }
        return moved;
    }

    public Optional<DocumentArchiveDocument> findById(String archiveId) {
        return repository.findById(archiveId);
    }

    public long countForLineage(String tenantId, String projectId, String lineageId) {
        if (lineageId == null || lineageId.isBlank()) return 0;
        return repository.countByTenantIdAndProjectIdAndLineageId(tenantId, projectId, lineageId);
    }

    /** Archives for the lineage, newest first. */
    public List<DocumentArchiveDocument> listForLineage(String tenantId, String projectId, String lineageId) {
        if (lineageId == null || lineageId.isBlank()) return List.of();
        return repository.findByTenantIdAndProjectIdAndLineageIdOrderByArchivedAtDesc(tenantId, projectId, lineageId);
    }

    /**
     * The most recent archive entry for the lineage, or {@code null} when the
     * lineage has no versions yet. Used by the manual "create version now"
     * content-diff guard — a single indexed lookup instead of loading the
     * whole list.
     */
    public @Nullable DocumentArchiveDocument findLatestForLineage(String tenantId, String projectId, String lineageId) {
        if (lineageId == null || lineageId.isBlank()) return null;
        return repository
                .findFirstByTenantIdAndProjectIdAndLineageIdOrderByArchivedAtDesc(tenantId, projectId, lineageId)
                .orElse(null);
    }

    /**
     * Restore-payload carried back to {@link DocumentService}. Exactly one of
     * {@link #inlineText} and {@link #storageId} is non-null.
     */
    public record RestorePayload(
            @Nullable String storageId,
            boolean compressed,
            long size,
            @Nullable String mimeType,
            @Nullable String title,
            List<String> tags) {}

    // ────────────────────────────────────────────────────────────────────
    // Orphan-cleanup support — read-only batch + cursor helpers used by
    // StorageOrphanCleanupService. The cursor variant streams the
    // collection chunk by chunk so the JVM heap stays at O(batchSize)
    // regardless of how many archives exist.
    // ────────────────────────────────────────────────────────────────────

    /**
     * Of the given {@code storageIds}, returns the subset that at least one
     * archive entry still references.
     */
    public Set<String> findReferencedStorageIds(Collection<String> storageIds) {
        if (storageIds == null || storageIds.isEmpty()) return Set.of();
        Query q = new Query(Criteria.where("storageId").in(storageIds));
        q.fields().include("storageId");
        Set<String> found = new HashSet<>();
        for (DocumentArchiveDocument a : mongoTemplate.find(q, DocumentArchiveDocument.class)) {
            if (a.getStorageId() != null) found.add(a.getStorageId());
        }
        return found;
    }

    /**
     * Stream-iterate every archive entry, calling {@code batchHandler} per
     * full batch (last batch may be partial). Cursor is closed on exit even
     * if the handler throws. Projection: {@code id} + {@code lineageId} only
     * — handler must not assume any other fields are populated.
     */
    public void forEachArchive(int batchSize, Consumer<List<ArchiveOrphanCandidate>> batchHandler) {
        if (batchSize <= 0) throw new IllegalArgumentException("batchSize must be > 0");
        Query q = new Query();
        q.fields().include("_id").include("lineageId");
        List<ArchiveOrphanCandidate> batch = new ArrayList<>(batchSize);
        try (Stream<DocumentArchiveDocument> stream = mongoTemplate.stream(q, DocumentArchiveDocument.class)) {
            for (DocumentArchiveDocument a : (Iterable<DocumentArchiveDocument>) stream::iterator) {
                if (a.getId() == null) continue;
                batch.add(new ArchiveOrphanCandidate(a.getId(), a.getLineageId() == null ? "" : a.getLineageId()));
                if (batch.size() >= batchSize) {
                    batchHandler.accept(batch);
                    batch = new ArrayList<>(batchSize);
                }
            }
        }
        if (!batch.isEmpty()) {
            batchHandler.accept(batch);
        }
    }

    /** Trimmed projection of an archive for orphan-detection. */
    public record ArchiveOrphanCandidate(String archiveId, String lineageId) {}

    // ────────────────────────────────────────────────────────────────────
    // Storage-cleanup support — read side of Insights → Quotas
    // (StorageCleanupService). Scope is tenant-wide for
    // {@code projectId == null}, one project otherwise.
    // ────────────────────────────────────────────────────────────────────

    /** {@code size} sum and count of the archive entries in a scope. */
    public SizeTotals sumSizes(String tenantId, @Nullable String projectId) {
        Aggregation agg = Aggregation.newAggregation(
                Aggregation.match(scopeCriteria(tenantId, projectId)),
                Aggregation.group().sum("size").as("bytes").count().as("count"));
        org.bson.Document row = mongoTemplate
                .aggregate(agg, DocumentArchiveDocument.class, org.bson.Document.class)
                .getUniqueMappedResult();
        if (row == null) return SizeTotals.EMPTY;
        return new SizeTotals(longOf(row, "bytes"), longOf(row, "count"));
    }

    /** {@code size} sum of every archive entry of one lineage — what a hard delete of the live document frees on top of its own bytes. */
    public long sumSizeForLineage(String tenantId, String projectId, String lineageId) {
        if (lineageId == null || lineageId.isBlank()) return 0L;
        Aggregation agg = Aggregation.newAggregation(
                Aggregation.match(Criteria.where("tenantId")
                        .is(tenantId)
                        .and("projectId")
                        .is(projectId)
                        .and("lineageId")
                        .is(lineageId)),
                Aggregation.group().sum("size").as("bytes"));
        org.bson.Document row = mongoTemplate
                .aggregate(agg, DocumentArchiveDocument.class, org.bson.Document.class)
                .getUniqueMappedResult();
        return row == null ? 0L : longOf(row, "bytes");
    }

    /**
     * The {@code limit} lineages with the largest single archive entry, one
     * row per lineage. Each row names the largest entry (ties go to the
     * newest) and carries the lineage's total version count — the figure
     * that tells an admin whether thinning that lineage is worth it.
     */
    public List<LineageWeight> heaviestLineages(String tenantId, @Nullable String projectId, int limit) {
        Aggregation agg = Aggregation.newAggregation(
                        Aggregation.match(scopeCriteria(tenantId, projectId)),
                        Aggregation.sort(Sort.by(Sort.Order.desc("size"), Sort.Order.desc("archivedAt"))),
                        Aggregation.group("projectId", "lineageId")
                                .first("_id")
                                .as("archiveId")
                                .first("path")
                                .as("path")
                                .first("size")
                                .as("size")
                                .first("archivedAt")
                                .as("archivedAt")
                                .count()
                                .as("versionCount"),
                        Aggregation.sort(Sort.by(Sort.Order.desc("size"), Sort.Order.desc("archivedAt"))),
                        Aggregation.limit(limit))
                .withOptions(AggregationOptions.builder().allowDiskUse(true).build());
        List<LineageWeight> out = new ArrayList<>();
        for (org.bson.Document row : mongoTemplate
                .aggregate(agg, DocumentArchiveDocument.class, org.bson.Document.class)
                .getMappedResults()) {
            org.bson.Document key = row.get("_id", org.bson.Document.class);
            Object archivedAt = row.get("archivedAt");
            out.add(new LineageWeight(
                    String.valueOf(row.get("archiveId")),
                    key == null ? "" : String.valueOf(key.getOrDefault("projectId", "")),
                    key == null ? "" : String.valueOf(key.getOrDefault("lineageId", "")),
                    String.valueOf(row.getOrDefault("path", "")),
                    longOf(row, "size"),
                    archivedAt instanceof java.util.Date d ? d.toInstant() : Instant.EPOCH,
                    longOf(row, "versionCount")));
        }
        return out;
    }

    /**
     * Every archive entry beyond the {@code keep} newest of its lineage —
     * the delete pile of a "keep latest N" thinning. Streams the scope once
     * in index order ({@code lineage_archived_idx}) and returns only id and
     * size, so memory stays at O(delete pile), not O(archive bodies).
     */
    public List<ArchiveSize> findBeyondKeepLatest(String tenantId, @Nullable String projectId, int keep) {
        Query q = new Query(scopeCriteria(tenantId, projectId))
                .with(Sort.by(Sort.Order.asc("projectId"), Sort.Order.asc("lineageId"), Sort.Order.desc("archivedAt")));
        q.fields().include("_id").include("projectId").include("lineageId").include("size");

        List<ArchiveSize> toDelete = new ArrayList<>();
        String currentKey = null;
        int kept = 0;
        try (Stream<DocumentArchiveDocument> stream = mongoTemplate.stream(q, DocumentArchiveDocument.class)) {
            for (DocumentArchiveDocument a : (Iterable<DocumentArchiveDocument>) stream::iterator) {
                if (a.getId() == null) continue;
                String key = a.getProjectId() + '\u0000' + a.getLineageId();
                if (!key.equals(currentKey)) {
                    currentKey = key;
                    kept = 0;
                }
                if (kept < keep) {
                    kept++;
                } else {
                    toDelete.add(new ArchiveSize(a.getId(), a.getSize()));
                }
            }
        }
        return toDelete;
    }

    private static Criteria scopeCriteria(String tenantId, @Nullable String projectId) {
        Criteria c = Criteria.where("tenantId").is(tenantId);
        if (projectId != null && !projectId.isBlank()) {
            c = c.and("projectId").is(projectId);
        }
        return c;
    }

    private static long longOf(org.bson.Document row, String field) {
        Object v = row.get(field);
        return v instanceof Number n ? n.longValue() : 0L;
    }

    /** One lineage in {@link #heaviestLineages}: its largest entry plus the lineage's version count. */
    public record LineageWeight(
            String archiveId,
            String projectId,
            String lineageId,
            String path,
            long size,
            Instant archivedAt,
            long versionCount) {}

    /** Id and byte size of one archive entry. */
    public record ArchiveSize(String archiveId, long size) {}
}
