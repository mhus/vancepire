package de.mhus.vance.shared.document;

import de.mhus.vance.api.common.AccentColor;
import de.mhus.vance.api.documents.AgeDocumentKind;
import de.mhus.vance.shared.home.HomeBootstrapService;
import de.mhus.vance.shared.storage.StorageService;
import jakarta.annotation.PreDestroy;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.FilterInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.PipedInputStream;
import java.io.PipedOutputStream;
import java.io.SequenceInputStream;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicLong;
import java.util.zip.GZIPInputStream;
import java.util.zip.GZIPOutputStream;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.jspecify.annotations.Nullable;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.core.io.Resource;
import org.springframework.core.io.support.ResourcePatternResolver;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Sort;
import org.springframework.data.mongodb.core.FindAndModifyOptions;
import org.springframework.data.mongodb.core.MongoTemplate;
import org.springframework.data.mongodb.core.query.Criteria;
import org.springframework.data.mongodb.core.query.Query;
import org.springframework.data.mongodb.core.query.Update;
import org.springframework.stereotype.Service;

/**
 * Document lifecycle, lookup and content handling — the one entry point to
 * document data.
 *
 * <p>On {@link #create} the service decides whether the payload fits in the
 * document itself or should be offloaded to
 * {@link StorageService}. Text content smaller than
 * {@code vance.document.inline-threshold} (default 4096 bytes) goes inline;
 * everything else streams to storage. {@link #loadContent} hides the split.
 *
 * <p>Folders are not stored — {@link #extractFolders} derives them from the
 * {@code path} field of all documents in a project.
 */
@Service
@RequiredArgsConstructor
@Slf4j
public class DocumentService {

    /**
     * Classpath prefix for system-default documents shipped inside the
     * brain JAR — e.g. {@code vance-defaults/agent.md}. The cascade
     * lookup falls through to this layer when neither the user's
     * project nor the tenant-wide {@code _tenant} project carries the
     * requested path.
     */
    public static final String RESOURCE_PREFIX = "vance-defaults/";

    private final DocumentRepository repository;
    private final StorageService storageService;
    private final MongoTemplate mongoTemplate;
    private final ResourcePatternResolver resourcePatternResolver;
    private final DocumentHeaderParser headerParser;
    private final DocumentArchiveService archiveService;
    private final de.mhus.vance.shared.settings.SettingService settingService;
    /** Lazy — DocumentService is a core bean; resolve the permission layer on
     *  demand to keep it out of this service's construction graph. Writes on
     *  the actor-carrying overloads enforce through {@link #enforceWrite}. */
    private final org.springframework.beans.factory.ObjectProvider<de.mhus.vance.shared.permission.PermissionService>
            permissionServiceProvider;

    /**
     * Wall-clock used by {@link #markChanged} to stamp {@code updatedAt}.
     * Field-injected (Spring resolves a {@code Clock} bean if present, else
     * falls back to {@link Clock#systemUTC()}) so tests can pin the value via
     * {@code ReflectionTestUtils.setField} — a {@code @LastModifiedDate}
     * auditing hook would defeat the explicit-stamp design.
     */
    @Autowired(required = false)
    private @Nullable Clock clock;

    @Value("${vance.document.inline-threshold:40960}")
    private int inlineThreshold;

    /**
     * Publisher for {@link DocumentChangedEvent}. Field-injected (instead of
     * via the {@link RequiredArgsConstructor}) so the existing 7-arg
     * test-constructor callers stay compilable; tests that don't wire a
     * Spring context simply leave this {@code null} and the publish helper
     * becomes a no-op.
     */
    @Autowired(required = false)
    private @Nullable ApplicationEventPublisher eventPublisher;

    /**
     * Readers of the documents the server executes under an identity
     * (schedulers, hooks, events) — see {@link #enforceExecutionIdentity}.
     * Field-injected for the same reason as
     * {@code eventPublisher}; absent readers mean
     * no document is treated as executable.
     */
    @Autowired(required = false)
    private @Nullable ObjectProvider<de.mhus.vance.shared.permission.RunAsReader> runAsReaders;

    /**
     * Master switch for gzip-compressing document blobs on write. When
     * {@code false} all writes bypass the compression branch even if their
     * size would exceed the threshold. Reads always honour the per-document
     * {@code compressed} flag, so flipping this off does not break access to
     * existing compressed payloads.
     */
    @Value("${vance.document.compression.enabled:true}")
    private boolean compressionEnabled;

    /**
     * Byte threshold below which a document's content is stored uncompressed.
     * Markdown / YAML / JSON tends to compress 3-5× but gzip's framing
     * overhead (≈20 bytes) makes it counter-productive for tiny payloads;
     * the default matches the value Nimbus has running in production.
     */
    @Value("${vance.document.compression.threshold:1000}")
    private int compressionThreshold;

    /**
     * Daemon pool for the streaming-gzip path. Each large-write spawns one
     * task that pumps the source stream through a {@link GZIPOutputStream}
     * into a {@link PipedOutputStream}; the storage layer reads the matching
     * {@link PipedInputStream}. {@code newCachedThreadPool} keeps idle threads
     * around briefly for the next write — matches Nimbus' production setup.
     */
    private final ExecutorService compressionExecutor = Executors.newCachedThreadPool(r -> {
        Thread t = new Thread(r);
        t.setDaemon(true);
        t.setName("doc-compression-" + t.getId());
        return t;
    });

    @PreDestroy
    void shutdownCompressionExecutor() {
        compressionExecutor.shutdown();
    }

    /**
     * Outcome of a single streaming write into {@link StorageService}. Carries
     * the data we need to mirror onto the {@link DocumentDocument}: storage id,
     * gzip flag, and original (uncompressed) byte count.
     */
    public record ContentWriteResult(@Nullable String storageId, boolean compressed, long originalSize) {}

    /**
     * Operator-level kill-switch for document versioning. When {@code false},
     * archives are never created regardless of the per-project / tenant
     * setting cascade. The per-project {@code documents.archive.enabled}
     * cascade setting (default {@code true}) layers on top.
     */
    @Value("${vance.documents.archive.enabled:true}")
    private boolean archiveEnabledDefault;

    /**
     * Most folders {@link #listFolders} returns. {@code 0} disables the cap.
     *
     * <p>A destination list is a suggestion list: past a few hundred entries
     * nobody scrolls it, and the only thing an uncapped one adds is the risk
     * that a pathological project turns one dialog into a five-figure
     * response. The cut is reported (see {@link FolderNames}), because a
     * suggestion list that just stops looks like the whole truth.
     */
    @Value("${vance.documents.folder-list-limit:2000}")
    private int folderListLimit = 2000;

    /**
     * Minimum interval between two archive entries for the same document.
     * Saves within this window collapse — the running edit-burst becomes
     * a single archived version timestamped at the first save. Configured
     * in {@code application.yml}, overridable per project via the
     * {@value #SETTING_ARCHIVE_MIN_INTERVAL_SECONDS} cascade setting.
     */
    @Value("${vance.documents.archive.min-version-interval-seconds:600}")
    private long archiveMinIntervalSecondsDefault;

    /** Per-project cascade setting: opt-out for the archive feature. */
    public static final String SETTING_ARCHIVE_ENABLED = "documents.archive.enabled";

    /** Per-project cascade setting: minimum seconds between archive entries. */
    public static final String SETTING_ARCHIVE_MIN_INTERVAL_SECONDS = "documents.archive.minVersionIntervalSeconds";

    public Optional<DocumentDocument> findById(String id) {
        return repository.findById(id);
    }

    public Optional<DocumentDocument> findByPath(String tenantId, String projectId, String path) {
        String normalized = normalizePath(path);
        return repository.findByTenantIdAndProjectIdAndPath(tenantId, projectId, normalized);
    }

    /**
     * Decode a document's body as UTF-8 text, transparently handling both
     * inline payloads and storage-backed blobs. Public hand-off of the
     * same helper {@link #lookupCascade} uses internally — exposed so
     * callers that walk specific layers (e.g. {@link de.mhus.vance.brain.ai.ModelCatalog}
     * doing deep-merge across all three) can read content without
     * re-implementing the inline-vs-storage branch.
     *
     * <p>Returns the empty string on read failure (logged) rather than
     * propagating; the alternative would force every caller into a
     * try/catch for a corner case that already produces a WARN line.
     */
    public String readContent(DocumentDocument doc) {
        return readAsString(doc);
    }

    /** All {@link DocumentStatus#ACTIVE} documents in the project, except {@link DocumentDocument#getInternal() internal} ones. */
    public List<DocumentDocument> listByProject(String tenantId, String projectId) {
        return repository.findByTenantIdAndProjectIdAndStatus(tenantId, projectId, DocumentStatus.ACTIVE).stream()
                .filter(d -> !d.isInternalDocument())
                .toList();
    }

    /**
     * All {@link DocumentStatus#ACTIVE} documents whose path sits under
     * {@code folderPrefix} (recursive, not paged). Folders are virtual, so
     * this expands a folder to its members for folder-scoped operations
     * (e.g. export). {@code folderPrefix} is expected to end with {@code '/'}
     * (a real folder prefix); a blank prefix returns an empty list rather
     * than the whole project, so an empty selection can never match all.
     */
    public List<DocumentDocument> listUnderFolder(String tenantId, String projectId, String folderPrefix) {
        String prefix = folderPrefix == null ? "" : folderPrefix.trim();
        while (prefix.startsWith("/")) prefix = prefix.substring(1);
        if (prefix.isEmpty()) return List.of();
        Query q = new Query()
                .addCriteria(Criteria.where("tenantId").is(tenantId))
                .addCriteria(Criteria.where("projectId").is(projectId))
                .addCriteria(Criteria.where("status").is(DocumentStatus.ACTIVE))
                .addCriteria(NOT_INTERNAL)
                .addCriteria(Criteria.where("path").regex("^" + java.util.regex.Pattern.quote(prefix)));
        return mongoTemplate.find(q, DocumentDocument.class);
    }

    /** Matches documents that are not {@link DocumentDocument#getInternal() internal} — including those without the field. */
    private static final Criteria NOT_INTERNAL = Criteria.where("internal").ne(true);

    /**
     * The {@link DocumentDocument#getInternal() internal} documents under a
     * folder — the owner's own view, since every other listing skips them.
     * Same folder-prefix rule as {@link #listUnderFolder}.
     */
    public List<DocumentDocument> listInternalUnderFolder(String tenantId, String projectId, String folderPrefix) {
        String prefix = folderPrefix == null ? "" : folderPrefix.trim();
        while (prefix.startsWith("/")) prefix = prefix.substring(1);
        if (prefix.isEmpty()) return List.of();
        Query q = new Query()
                .addCriteria(Criteria.where("tenantId").is(tenantId))
                .addCriteria(Criteria.where("projectId").is(projectId))
                .addCriteria(Criteria.where("status").is(DocumentStatus.ACTIVE))
                .addCriteria(Criteria.where("internal").is(true))
                .addCriteria(Criteria.where("path").regex("^" + java.util.regex.Pattern.quote(prefix)));
        return mongoTemplate.find(q, DocumentDocument.class);
    }

    /**
     * Whether the project holds at least one {@link DocumentStatus#ACTIVE}
     * document under any of {@code pathPrefixes}. One {@code exists} query, no
     * documents loaded — the point is to answer a yes/no question without
     * paying for the rows.
     *
     * <p>Used by {@code ProjectOwnerRequirementService} to decide whether a
     * project carries background work (schedulers, hooks, event triggers, a
     * provisioning document) and therefore needs to be kept on a live server.
     * An exact path works too: a prefix that names a whole file matches only
     * that file.
     *
     * <p>{@code pathSuffix} narrows the match to files of one kind — pass
     * {@code ".yaml"} and a folder marker or a {@code README.md} sitting next
     * to the real configuration cannot answer the question. Silently
     * over-answering here would pin a project to a server forever, so the check
     * matches what the loaders actually read rather than "anything in the
     * folder". {@code null} matches any name.
     *
     * <p>Blank entries are dropped; an empty or all-blank list returns
     * {@code false} rather than matching everything.
     */
    public boolean existsAnyUnderPrefixes(
            String tenantId, String projectId, List<String> pathPrefixes, @Nullable String pathSuffix) {
        if (pathPrefixes == null || pathPrefixes.isEmpty()) return false;
        String suffix = (pathSuffix == null || pathSuffix.isBlank()) ? "" : pathSuffix.trim();
        List<Criteria> prefixCriteria = new ArrayList<>();
        for (String raw : pathPrefixes) {
            if (raw == null) continue;
            String prefix = raw.trim();
            while (prefix.startsWith("/")) prefix = prefix.substring(1);
            if (prefix.isEmpty()) continue;
            String pattern = "^" + java.util.regex.Pattern.quote(prefix)
                    + (suffix.isEmpty() ? "" : ".*" + java.util.regex.Pattern.quote(suffix) + "$");
            prefixCriteria.add(Criteria.where("path").regex(pattern));
        }
        if (prefixCriteria.isEmpty()) return false;
        Query q = new Query()
                .addCriteria(Criteria.where("tenantId").is(tenantId))
                .addCriteria(Criteria.where("projectId").is(projectId))
                .addCriteria(Criteria.where("status").is(DocumentStatus.ACTIVE))
                .addCriteria(new Criteria().orOperator(prefixCriteria));
        return mongoTemplate.exists(q, DocumentDocument.class);
    }

    /**
     * Keyset page of {@link DocumentStatus#ACTIVE} documents under any of the
     * given folder prefixes, path-ordered and strictly after {@code afterPath}.
     * Used by the chunked folder-move loop: the client passes the last path
     * back as {@code afterPath}, so skipped (non-movable) documents advance the
     * cursor and are never re-scanned — the scan is O(N) overall and cannot
     * loop. A blank prefix list returns nothing.
     */
    public List<DocumentDocument> listUnderFoldersAfter(
            String tenantId, String projectId, List<String> folderPrefixes, @Nullable String afterPath, int limit) {
        List<Criteria> prefixCriteria = new ArrayList<>();
        for (String raw : folderPrefixes) {
            String p = raw == null ? "" : raw.trim();
            while (p.startsWith("/")) p = p.substring(1);
            if (!p.isEmpty()) {
                prefixCriteria.add(Criteria.where("path").regex("^" + java.util.regex.Pattern.quote(p)));
            }
        }
        if (prefixCriteria.isEmpty()) return List.of();
        Query q = new Query()
                .addCriteria(Criteria.where("tenantId").is(tenantId))
                .addCriteria(Criteria.where("projectId").is(projectId))
                .addCriteria(Criteria.where("status").is(DocumentStatus.ACTIVE))
                .addCriteria(NOT_INTERNAL)
                .addCriteria(new Criteria().orOperator(prefixCriteria.toArray(new Criteria[0])));
        if (afterPath != null && !afterPath.isEmpty()) {
            q.addCriteria(Criteria.where("path").gt(afterPath));
        }
        q.with(org.springframework.data.domain.Sort.by(org.springframework.data.domain.Sort.Direction.ASC, "path"));
        q.limit(Math.max(1, limit));
        return mongoTemplate.find(q, DocumentDocument.class);
    }

    /**
     * Page through {@link DocumentStatus#ACTIVE} documents in the project,
     * sorted by {@code path} ascending so the order is deterministic across
     * pages. {@code page} is zero-based.
     */
    public Page<DocumentDocument> listByProjectPaged(String tenantId, String projectId, int page, int size) {
        return listByProjectPaged(tenantId, projectId, page, size, null);
    }

    /**
     * Page through documents with an optional path-prefix filter — the
     * UI uses this to scope the list to a folder selected (or freely
     * typed) in the path-filter combobox. {@code pathPrefix} is matched
     * with a regex-anchored {@code startsWith} so {@code "notes/"}
     * returns everything inside the folder and {@code "notes/draft"}
     * narrows to that prefix specifically. {@code null} or blank →
     * unfiltered (same as the no-prefix overload).
     */
    public Page<DocumentDocument> listByProjectPaged(
            String tenantId, String projectId, int page, int size, @Nullable String pathPrefix) {
        return listByProjectPaged(tenantId, projectId, page, size, pathPrefix, null);
    }

    /**
     * Page through documents with optional path-prefix and {@code kind}
     * filters. The {@code kind} comes from parsed front matter of markdown
     * documents (see {@link DocumentHeaderParser}); passing it scopes the
     * list to documents whose body declared {@code kind: <value>}.
     */
    public Page<DocumentDocument> listByProjectPaged(
            String tenantId, String projectId, int page, int size, @Nullable String pathPrefix, @Nullable String kind) {
        int safePage = Math.max(0, page);
        int safeSize = Math.max(1, Math.min(size, 200));
        PageRequest pageable =
                PageRequest.of(safePage, safeSize, Sort.by("path").ascending());

        String trimmedPrefix = (pathPrefix == null || pathPrefix.isBlank()) ? null : pathPrefix.trim();
        if (trimmedPrefix != null) {
            // Strip a leading slash so "/notes" and "notes" match the same
            // documents — paths are stored without the leading slash.
            while (trimmedPrefix.startsWith("/")) trimmedPrefix = trimmedPrefix.substring(1);
        }
        String trimmedKind = (kind == null || kind.isBlank()) ? null : kind.trim();

        // Hide the trash folder by default — soft-deleted documents
        // live under {@value #TRASH_FOLDER_PREFIX} and would otherwise
        // pollute every default listing. Callers that want to inspect
        // the trash pass {@code pathPrefix="_vance/trash/"} explicitly,
        // which skips this filter (the prefix narrows the query to
        // exactly the trash subtree).
        Query query = new Query()
                .addCriteria(Criteria.where("tenantId").is(tenantId))
                .addCriteria(Criteria.where("projectId").is(projectId))
                .addCriteria(Criteria.where("status").is(DocumentStatus.ACTIVE))
                .addCriteria(NOT_INTERNAL)
                .with(pageable);
        if (trimmedKind != null) {
            query.addCriteria(Criteria.where("kind").is(trimmedKind));
        }
        if (trimmedPrefix != null) {
            query.addCriteria(Criteria.where("path").regex("^" + java.util.regex.Pattern.quote(trimmedPrefix)));
        } else {
            query.addCriteria(
                    Criteria.where("path").not().regex("^" + java.util.regex.Pattern.quote(TRASH_FOLDER_PREFIX)));
        }
        long total = mongoTemplate.count(Query.of(query).limit(-1).skip(-1), DocumentDocument.class);
        List<DocumentDocument> content = mongoTemplate.find(query, DocumentDocument.class);
        return new org.springframework.data.domain.PageImpl<>(content, pageable, total);
    }

    /**
     * Folder-view listing for the documents UI: subfolders directly
     * under {@code path} plus a paged list of files in that same
     * directory (one level deep only, not recursive).
     *
     * <p>Path normalisation:
     * <ul>
     *   <li>{@code null} / blank → list the project root.</li>
     *   <li>leading {@code /} stripped (paths are stored without).</li>
     *   <li>missing trailing {@code /} appended so the regex pivots
     *       on a real segment boundary.</li>
     * </ul>
     *
     * <p>The trash folder ({@value #TRASH_FOLDER_PREFIX}) is excluded
     * from both folders and files unless the caller explicitly browses
     * inside it — same convention as {@link #listByProjectPaged}.
     */
    public FolderListing listByFolder(
            String tenantId, String projectId, @Nullable String path, @Nullable String search, int page, int size) {
        int safePage = Math.max(0, page);
        int safeSize = Math.max(1, Math.min(size, 200));
        String prefix = normalizeFolderPrefix(path);
        String needle = (search == null || search.isBlank()) ? null : search.trim();

        // ─── Files: paths starting with prefix and containing no further slash.
        // No explicit trash-exclusion needed: the {@code [^/]+$} tail
        // already rejects anything that nests further (including
        // {@code _vance/trash/foo}), and the only way to see trash files
        // is to explicitly browse with {@code prefix = "_vance/trash/"}.
        //
        // When a search needle is set we layer an OR(path, title)
        // substring match via {@code andOperator} so the path-shape
        // anchor and the search criteria don't both try to add a
        // top-level {@code path} field on the Query.
        String filesRegex = "^" + java.util.regex.Pattern.quote(prefix) + "[^/]+$";
        Criteria fileCriteria;
        if (needle == null) {
            fileCriteria = Criteria.where("path").regex(filesRegex);
        } else {
            String needleRegex = java.util.regex.Pattern.quote(needle);
            fileCriteria = new Criteria()
                    .andOperator(
                            Criteria.where("path").regex(filesRegex),
                            new Criteria()
                                    .orOperator(
                                            Criteria.where("path").regex(needleRegex, "i"),
                                            Criteria.where("title").regex(needleRegex, "i")));
        }
        Query filesQuery = baseProjectQuery(tenantId, projectId)
                .addCriteria(fileCriteria)
                .addCriteria(NOT_INTERNAL)
                .with(PageRequest.of(safePage, safeSize, Sort.by("path").ascending()));
        long totalFiles = mongoTemplate.count(Query.of(filesQuery).limit(-1).skip(-1), DocumentDocument.class);
        List<DocumentDocument> files = mongoTemplate.find(filesQuery, DocumentDocument.class);

        // ─── Folders: distinct first segments of paths that nest
        // beyond the prefix. Aggregation pipeline:
        //   1. Match: documents in this project under the prefix.
        //   2. Project: strip the prefix from path → keep the remainder.
        //   3. Match: remainder must contain at least one slash.
        //   4. Project: first slash-segment of the remainder.
        //   5. Group + sort: distinct folder names, alphabetical.
        java.util.List<org.bson.Document> pipeline = new java.util.ArrayList<>();
        org.bson.Document match = new org.bson.Document()
                .append("tenantId", tenantId)
                .append("projectId", projectId)
                .append("status", DocumentStatus.ACTIVE.name())
                .append("internal", new org.bson.Document("$ne", true))
                .append("path", new org.bson.Document("$regex", "^" + java.util.regex.Pattern.quote(prefix)));
        if (prefix.isEmpty()) {
            // Same trash-exclusion as the file query.
            match.append(
                    "$nor",
                    List.of(new org.bson.Document(
                            "path",
                            new org.bson.Document(
                                    "$regex", "^" + java.util.regex.Pattern.quote(TRASH_FOLDER_PREFIX)))));
        }
        pipeline.add(new org.bson.Document("$match", match));
        // {@code $substr} of (path, prefixLen, -1) returns the suffix
        // after the prefix. With prefixLen=0 (root) that's the full
        // path; with prefix=`documents/` and path=`documents/notes/x`
        // we get `notes/x`.
        pipeline.add(new org.bson.Document(
                "$project",
                new org.bson.Document(
                        "rest", new org.bson.Document("$substr", java.util.List.of("$path", prefix.length(), -1)))));
        pipeline.add(
                new org.bson.Document("$match", new org.bson.Document("rest", new org.bson.Document("$regex", "/"))));
        pipeline.add(new org.bson.Document(
                "$project",
                new org.bson.Document(
                        "folder",
                        new org.bson.Document(
                                "$arrayElemAt",
                                java.util.List.of(
                                        new org.bson.Document("$split", java.util.List.of("$rest", "/")), 0)))));
        pipeline.add(new org.bson.Document("$group", new org.bson.Document("_id", "$folder")));
        if (needle != null) {
            // Filter folder names by the same search needle (case-
            // insensitive substring on the folder segment itself).
            pipeline.add(new org.bson.Document(
                    "$match",
                    new org.bson.Document(
                            "_id",
                            new org.bson.Document()
                                    .append("$regex", java.util.regex.Pattern.quote(needle))
                                    .append("$options", "i"))));
        }
        pipeline.add(new org.bson.Document("$sort", new org.bson.Document("_id", 1)));

        List<String> folders = new ArrayList<>();
        for (org.bson.Document doc :
                mongoTemplate.getCollection("documents").aggregate(pipeline).allowDiskUse(true)) {
            Object id = doc.get("_id");
            if (id instanceof String s && !s.isBlank()) folders.add(s);
        }
        folders.sort(Comparator.naturalOrder());

        return new FolderListing(
                folders, files, safePage, safeSize, totalFiles, packageFolders(tenantId, projectId, prefix, folders));
    }

    /** File name of an application manifest — a folder holding one is shown as a package. */
    public static final String APP_MANIFEST_NAME = "_app.yaml";

    /**
     * Which of {@code folders} (the subfolders of {@code prefix}) are packages:
     * folders that hold an application manifest and are meant to be opened as
     * a unit rather than browsed.
     *
     * <p>One query for the whole level — a manifest row per candidate, matched
     * on the indexed {@code path} — never one lookup per folder. The type comes
     * off the row ({@code kind} and the {@code app} header the manifest's
     * front matter was copied into), so no document body is read.
     */
    List<FolderPackage> packageFolders(String tenantId, String projectId, String prefix, List<String> folders) {
        if (folders.isEmpty()) return List.of();
        Set<String> candidates = new HashSet<>(folders);
        String manifestRegex = "^" + java.util.regex.Pattern.quote(prefix) + "[^/]+/"
                + java.util.regex.Pattern.quote(APP_MANIFEST_NAME) + "$";
        Query query = baseProjectQuery(tenantId, projectId)
                .addCriteria(Criteria.where("path").regex(manifestRegex));
        query.fields().include("path").include("kind").include("headers");
        List<FolderPackage> packages = new ArrayList<>();
        for (DocumentDocument manifest : mongoTemplate.find(query, DocumentDocument.class)) {
            String rest = manifest.getPath().substring(prefix.length());
            String folder = rest.substring(0, rest.indexOf('/'));
            if (!candidates.contains(folder)) continue;
            String app =
                    manifest.getHeaders() == null ? null : manifest.getHeaders().get("app");
            packages.add(
                    new FolderPackage(folder, manifest.getKind(), app == null || app.isBlank() ? null : app.trim()));
        }
        packages.sort(Comparator.comparing(FolderPackage::name));
        return packages;
    }

    private static String normalizeFolderPrefix(@Nullable String raw) {
        if (raw == null) return "";
        String s = raw.trim();
        while (s.startsWith("/")) s = s.substring(1);
        if (s.isEmpty()) return "";
        if (!s.endsWith("/")) s = s + "/";
        return s;
    }

    private Query baseProjectQuery(String tenantId, String projectId) {
        return new Query()
                .addCriteria(Criteria.where("tenantId").is(tenantId))
                .addCriteria(Criteria.where("projectId").is(projectId))
                .addCriteria(Criteria.where("status").is(DocumentStatus.ACTIVE));
    }

    /**
     * Return shape for {@link #listByFolder}.
     *
     * @param packages the subfolders of this listing that are packages (they hold
     *        an application manifest). Empty where nothing qualifies.
     */
    public record FolderListing(
            List<String> folders,
            List<DocumentDocument> files,
            int page,
            int pageSize,
            long totalFiles,
            List<FolderPackage> packages) {

        /** Listing without package information. */
        public FolderListing(
                List<String> folders, List<DocumentDocument> files, int page, int pageSize, long totalFiles) {
            this(folders, files, page, pageSize, totalFiles, List.of());
        }
    }

    /**
     * A subfolder that is a package — see {@link #packageFolders}.
     *
     * @param name folder name (one segment)
     * @param kind {@code kind} of the manifest row, typically {@code application}
     * @param app  the application type ({@code kanban}, {@code wiki}, …) when the
     *             manifest declares one
     */
    public record FolderPackage(
            String name, @Nullable String kind, @Nullable String app) {}

    /**
     * Project-scoped image listing — every active document whose
     * {@code mimeType} starts with {@code image/}, optionally
     * constrained by a path prefix and a case-insensitive substring
     * match on the path. Returns a slim {@link ImageMatch} projection
     * plus the total count for paging hints.
     *
     * <p>Used by the workspace asset picker so it can render images
     * from anywhere in the project without forcing the caller to load
     * every document. The text-match is server-side (Mongo regex on
     * the indexed {@code path} field), not client-side filtering.
     */
    public ImageListing listImages(
            String tenantId, String projectId, @Nullable String pathPrefix, @Nullable String pathSearch, int limit) {
        int safeLimit = Math.max(1, Math.min(limit, 200));
        Query q = new Query()
                .addCriteria(Criteria.where("tenantId").is(tenantId))
                .addCriteria(Criteria.where("projectId").is(projectId))
                .addCriteria(Criteria.where("status").is(DocumentStatus.ACTIVE))
                .addCriteria(Criteria.where("mimeType").regex("^image/"));
        if (pathPrefix != null && !pathPrefix.isBlank()) {
            String prefix = pathPrefix.startsWith("/") ? pathPrefix.substring(1) : pathPrefix;
            q.addCriteria(Criteria.where("path").regex("^" + java.util.regex.Pattern.quote(prefix)));
        }
        if (pathSearch != null && !pathSearch.isBlank()) {
            q.addCriteria(Criteria.where("path").regex(java.util.regex.Pattern.quote(pathSearch.trim()), "i"));
        }
        long total = mongoTemplate.count(Query.of(q), DocumentDocument.class);
        q.with(org.springframework.data.domain.Sort.by("path").ascending()).limit(safeLimit);
        List<DocumentDocument> docs = mongoTemplate.find(q, DocumentDocument.class);
        List<ImageMatch> matches = new ArrayList<>(docs.size());
        for (DocumentDocument d : docs) {
            String leaf = d.getPath();
            int slash = leaf.lastIndexOf('/');
            if (slash >= 0) leaf = leaf.substring(slash + 1);
            matches.add(new ImageMatch(d.getId(), d.getPath(), leaf, d.getMimeType()));
        }
        return new ImageListing(matches, total);
    }

    /** Slim projection for {@link #listImages}. */
    public record ImageMatch(
            String id, String path, String name, @Nullable String mimeType) {}

    /** Return shape for {@link #listImages}. */
    public record ImageListing(List<ImageMatch> items, long total) {}

    /**
     * Project-wide, recursive document search by path / title substring.
     * Unlike {@link #listByFolder} this does NOT restrict to one folder
     * level — the regex matches the substring anywhere in the path, so
     * the user can find {@code studium/mathe/skript.yaml} by typing
     * {@code "yaml"}. Used by the link picker.
     *
     * <p>Trash folder is excluded. When {@code pathPrefix} is given the
     * match is constrained to that folder prefix (anchored at the path
     * start) — used by the embed picker's "App" tab to scope to the
     * current application folder. Result ordered alphabetically by
     * path, capped at {@code limit} (max 200).
     */
    public DocumentListing searchProjectDocuments(
            String tenantId, String projectId, @Nullable String pathPrefix, @Nullable String query, int limit) {
        int safeLimit = Math.max(1, Math.min(limit, 200));
        Query q = new Query()
                .addCriteria(Criteria.where("tenantId").is(tenantId))
                .addCriteria(Criteria.where("projectId").is(projectId))
                .addCriteria(Criteria.where("status").is(DocumentStatus.ACTIVE));
        q.addCriteria(searchPathCriterion(pathPrefix, query));
        long total = mongoTemplate.count(Query.of(q), DocumentDocument.class);
        q.with(org.springframework.data.domain.Sort.by("path").ascending()).limit(safeLimit);
        List<DocumentDocument> docs = mongoTemplate.find(q, DocumentDocument.class);
        List<DocumentMatch> matches = new ArrayList<>(docs.size());
        for (DocumentDocument d : docs) {
            matches.add(new DocumentMatch(d.getId(), d.getPath(), d.getTitle(), d.getKind(), d.getMimeType()));
        }
        return new DocumentListing(matches, total);
    }

    /**
     * Build the combined path/query criterion for
     * {@link #searchProjectDocuments}. Trash-exclusion, the optional
     * {@code pathPrefix} and the query-OR each constrain {@code path} or
     * carry a {@code null} key ({@code $and}/{@code $or}). Spring Data
     * keys criteria by {@code CriteriaDefinition.getKey()} and rejects a
     * second entry for the same key — two {@code path} entries, or even
     * two {@code null}-keyed operators, collide. Returning a <em>single</em>
     * criterion (the lone constraint, or all of them under one
     * {@code $and}) makes that collision structurally impossible. Package
     * -private + static so it's unit-testable without Mongo.
     */
    static Criteria searchPathCriterion(@Nullable String pathPrefix, @Nullable String query) {
        List<Criteria> constraints = new ArrayList<>();
        constraints.add(Criteria.where("path").not().regex("^" + java.util.regex.Pattern.quote(TRASH_FOLDER_PREFIX)));
        if (pathPrefix != null && !pathPrefix.isBlank()) {
            String prefix = pathPrefix.startsWith("/") ? pathPrefix.substring(1) : pathPrefix;
            constraints.add(Criteria.where("path").regex("^" + java.util.regex.Pattern.quote(prefix)));
        }
        if (query != null && !query.isBlank()) {
            String needle = java.util.regex.Pattern.quote(query.trim());
            constraints.add(new Criteria()
                    .orOperator(
                            Criteria.where("path").regex(needle, "i"),
                            Criteria.where("title").regex(needle, "i")));
        }
        return constraints.size() == 1
                ? constraints.get(0)
                : new Criteria().andOperator(constraints.toArray(new Criteria[0]));
    }

    /** Slim projection for {@link #searchProjectDocuments}. */
    public record DocumentMatch(
            String id,
            String path,
            @Nullable String title,
            @Nullable String kind,
            @Nullable String mimeType) {}

    /** Return shape for {@link #searchProjectDocuments}. */
    public record DocumentListing(List<DocumentMatch> items, long total) {}

    /**
     * Metadata + summary full-text search — the shared retrieval path for
     * folder-as-application addons (journal, gtd, scrum). Unlike
     * {@link #searchProjectDocuments} (path + title only), this matches the
     * free-text {@code query} across {@code title}, the LLM-written
     * {@code summary} and {@code tags}, and returns a {@code snippet} per hit.
     *
     * <p><b>Why not the body?</b> A document's content lives in
     * {@code StorageService}, gzip-compressed above the compression threshold
     * — it is not a MongoDB field and cannot be regex-matched here. The
     * {@code summary} (produced by the auto-summary scheduler, stored
     * uncompressed) is the searchable proxy for the prose; deeper full-text /
     * semantic recall belongs to the RAG subsystem, not this method.
     *
     * <p>All constraints are AND-combined; {@code query} itself is an OR over
     * the three text fields. {@code pathPrefix} scopes to a suite folder,
     * {@code requireTags} demands every listed tag (native {@code tags} array),
     * {@code headerEquals} pins normalised front-matter values
     * ({@code headers.<key> == value}). Any argument may be {@code null}/empty
     * to skip that facet.
     *
     * @param headerEquals raw front-matter keys → exact values; keys are
     *                     normalised the same way the header parser stores
     *                     them (lower-case, dots→underscores).
     */
    public DocumentMetaListing searchProjectDocumentsMeta(
            String tenantId,
            String projectId,
            @Nullable String pathPrefix,
            @Nullable String query,
            @Nullable List<String> requireTags,
            @Nullable Map<String, String> headerEquals,
            int limit) {
        int safeLimit = Math.max(1, Math.min(limit, 200));
        Query q = new Query()
                .addCriteria(Criteria.where("tenantId").is(tenantId))
                .addCriteria(Criteria.where("projectId").is(projectId))
                .addCriteria(Criteria.where("status").is(DocumentStatus.ACTIVE));

        List<Criteria> pathConstraints = new ArrayList<>();
        pathConstraints.add(
                Criteria.where("path").not().regex("^" + java.util.regex.Pattern.quote(TRASH_FOLDER_PREFIX)));
        if (pathPrefix != null && !pathPrefix.isBlank()) {
            String prefix = pathPrefix.startsWith("/") ? pathPrefix.substring(1) : pathPrefix;
            pathConstraints.add(Criteria.where("path").regex("^" + java.util.regex.Pattern.quote(prefix)));
        }
        q.addCriteria(
                pathConstraints.size() == 1
                        ? pathConstraints.get(0)
                        : new Criteria().andOperator(pathConstraints.toArray(new Criteria[0])));

        String needle = query == null ? "" : query.trim();
        if (!needle.isEmpty()) {
            String rx = java.util.regex.Pattern.quote(needle);
            q.addCriteria(new Criteria()
                    .orOperator(
                            Criteria.where("title").regex(rx, "i"),
                            Criteria.where("summary").regex(rx, "i"),
                            Criteria.where("tags").regex(rx, "i")));
        }
        if (requireTags != null) {
            List<String> tags = requireTags.stream()
                    .filter(t -> t != null && !t.isBlank())
                    .map(String::trim)
                    .toList();
            if (!tags.isEmpty()) q.addCriteria(Criteria.where("tags").all(tags));
        }
        if (headerEquals != null) {
            for (Map.Entry<String, String> e : headerEquals.entrySet()) {
                if (e.getKey() == null || e.getValue() == null) continue;
                String key = DocumentHeaderParser.normalizeKey(e.getKey());
                if (key.isEmpty()) continue;
                q.addCriteria(Criteria.where("headers." + key).is(e.getValue()));
            }
        }

        long total = mongoTemplate.count(Query.of(q), DocumentDocument.class);
        q.with(Sort.by("path").ascending()).limit(safeLimit);
        List<DocumentDocument> docs = mongoTemplate.find(q, DocumentDocument.class);
        List<DocumentMetaMatch> matches = new ArrayList<>(docs.size());
        for (DocumentDocument d : docs) {
            matches.add(new DocumentMetaMatch(
                    d.getId(),
                    d.getPath(),
                    d.getTitle(),
                    d.getKind(),
                    d.getMimeType(),
                    buildSnippet(d, needle),
                    scoreOf(d, needle)));
        }
        return new DocumentMetaListing(matches, total);
    }

    /** Score a metadata hit: title match beats summary match. Pure, testable. */
    static int scoreOf(DocumentDocument doc, String needle) {
        if (needle.isEmpty()) return 0;
        String low = needle.toLowerCase(java.util.Locale.ROOT);
        int score = 0;
        if (doc.getTitle() != null
                && doc.getTitle().toLowerCase(java.util.Locale.ROOT).contains(low)) {
            score += 2;
        }
        if (doc.getSummary() != null
                && doc.getSummary().toLowerCase(java.util.Locale.ROOT).contains(low)) {
            score += 1;
        }
        return score;
    }

    /**
     * A short excerpt around the first {@code needle} hit in the summary,
     * falling back to the summary head, then the title. Never returns
     * {@code null} content — an empty string when there's nothing to show.
     */
    static String buildSnippet(DocumentDocument doc, String needle) {
        String summary = doc.getSummary();
        if (summary != null && !summary.isBlank()) {
            String flat = summary.replaceAll("\\s+", " ").trim();
            if (!needle.isEmpty()) {
                int at = flat.toLowerCase(java.util.Locale.ROOT).indexOf(needle.toLowerCase(java.util.Locale.ROOT));
                if (at >= 0) {
                    int start = Math.max(0, at - 40);
                    int end = Math.min(flat.length(), at + needle.length() + 80);
                    String core = flat.substring(start, end);
                    return (start > 0 ? "…" : "") + core + (end < flat.length() ? "…" : "");
                }
            }
            return flat.length() > 160 ? flat.substring(0, 160) + "…" : flat;
        }
        return doc.getTitle() != null ? doc.getTitle() : "";
    }

    /** Slim projection for {@link #searchProjectDocumentsMeta} — carries a snippet + score. */
    public record DocumentMetaMatch(
            String id,
            String path,
            @Nullable String title,
            @Nullable String kind,
            @Nullable String mimeType,
            String snippet,
            int score) {}

    /** Return shape for {@link #searchProjectDocumentsMeta}. */
    public record DocumentMetaListing(List<DocumentMetaMatch> items, long total) {}

    /** All {@link DocumentStatus#ACTIVE} documents in the project that declared {@code kind: <kind>}. */
    public List<DocumentDocument> listByKind(String tenantId, String projectId, String kind) {
        return repository.findByTenantIdAndProjectIdAndStatusAndKind(tenantId, projectId, DocumentStatus.ACTIVE, kind);
    }

    /**
     * Distinct {@code kind} values present in the project. Lightweight —
     * Mongo projection on the indexed {@code kind} field. Sorted, with
     * {@code null}/blank dropped (documents without a {@code kind} header
     * are not part of this projection).
     */
    public List<String> listKinds(String tenantId, String projectId) {
        Query query = new Query(Criteria.where("tenantId")
                .is(tenantId)
                .and("projectId")
                .is(projectId)
                .and("status")
                .is(DocumentStatus.ACTIVE)
                .and("kind")
                .ne(null));
        List<String> kinds = mongoTemplate.findDistinct(query, "kind", DocumentDocument.class, String.class);
        TreeSet<String> sorted = new TreeSet<>();
        for (String k : kinds) {
            if (k != null && !k.isBlank()) sorted.add(k);
        }
        return new ArrayList<>(sorted);
    }

    /**
     * The folders of a project as <b>destinations</b> — where a document may
     * be moved or copied to. Sorted alphabetically and capped; the trash is
     * not in it.
     *
     * <p>Reads <em>only the path field</em> via the
     * {@link MongoTemplate#findDistinct} projection; folders are derived
     * in-process by splitting each path at {@code "/"}. The empty-string entry
     * (top-level documents) is intentionally omitted — the UI shows "(all)" /
     * a blank input for that case.
     *
     * <p><b>Why the trash is excluded, unlike in every other folder surface.</b>
     * The other surfaces answer "what is there"; this one answers "where may
     * this go", and the trash is where documents go to be forgotten — offering
     * it as a destination turns a misclick into a deletion that looks like a
     * move.
     *
     * <p>The cap ({@code vance.documents.folder-list-limit}, {@code 0} = off):
     * a project can hold more folders than a suggestion list can usefully
     * offer, and the truncation is reported rather than silent — a list that
     * stops without saying so reads as "there is nowhere else to move this".
     */
    public FolderNames listFolders(String tenantId, String projectId) {
        Query query = new Query(Criteria.where("tenantId")
                .is(tenantId)
                .and("projectId")
                .is(projectId)
                .and("status")
                .is(DocumentStatus.ACTIVE)
                .and("path")
                .not()
                .regex("^" + java.util.regex.Pattern.quote(TRASH_FOLDER_PREFIX)));
        List<String> paths = mongoTemplate.findDistinct(query, "path", DocumentDocument.class, String.class);
        TreeSet<String> folders = new TreeSet<>();
        for (String p : paths) {
            for (String f : foldersOfPath(p)) {
                // Also checked here, not only in the query above: "the trash is
                // never offered as a destination" should not rest on one quoted
                // regex against a Mongo field.
                if (isNotADestination(f)) continue;
                folders.add(f);
            }
        }
        if (folderListLimit > 0 && folders.size() > folderListLimit) {
            List<String> capped = new ArrayList<>(folderListLimit);
            for (String f : folders) {
                if (capped.size() == folderListLimit) break;
                capped.add(f);
            }
            log.info(
                    "listFolders {}/{}: {} folders, capped at {}",
                    tenantId,
                    projectId,
                    folders.size(),
                    folderListLimit);
            return new FolderNames(capped, true);
        }
        return new FolderNames(new ArrayList<>(folders), false);
    }

    /**
     * Folders nothing may be moved or copied into — see {@link #listFolders}.
     * The trash is matched as the folder itself <em>and</em> as a prefix.
     * {@code _vance} on its own is <b>not</b> excluded — control-plane documents
     * legitimately live there.
     */
    private static boolean isNotADestination(String folder) {
        return folder.equals(TRASH_FOLDER) || folder.startsWith(TRASH_FOLDER_PREFIX);
    }

    /**
     * Folder destinations plus whether the list was cut short.
     *
     * @param truncated more folders exist than are listed — the client has to
     *        say so, because a suggestion list that just ends looks complete
     */
    public record FolderNames(List<String> folders, boolean truncated) {}

    /** All {@link DocumentStatus#ACTIVE} documents in the project that carry {@code tag}. */
    public List<DocumentDocument> listByTag(String tenantId, String projectId, String tag) {
        return repository.findByTenantIdAndProjectIdAndTagsContainingAndStatus(
                tenantId, projectId, tag, DocumentStatus.ACTIVE);
    }

    /**
     * Cross-tenant lookup of every {@link DocumentStatus#ACTIVE} document
     * whose {@code path} starts with {@code pathPrefix}. Result spans
     * every tenant and project — callers group by
     * {@code (tenantId, projectId)} themselves.
     *
     * <p>Used by subsystem-wide caches that need to refresh from one
     * Mongo query rather than fanning out per tenant (e.g. the model
     * catalog, which holds {@code _vance/model/**} docs across all
     * tenants). Backed by a {@code MongoTemplate} query that uses the
     * {@code path} index — typical result counts are small (Vance
     * installs hold tens to low-hundreds of model overrides total).
     */
    public List<DocumentDocument> findAllByPathPrefix(String pathPrefix) {
        Query query = new Query(Criteria.where("status")
                .is(DocumentStatus.ACTIVE)
                .and("path")
                .regex("^" + java.util.regex.Pattern.quote(pathPrefix)));
        return mongoTemplate.find(query, DocumentDocument.class);
    }

    /**
     * Every project of one tenant that holds a document at exactly
     * {@code path} — "which projects have this file".
     *
     * <p>The inverse of the usual lookup: normally a caller knows the project
     * and asks for a path. Here the presence of a well-known file <em>is</em>
     * the answer being sought (which projects are kit sources, i.e. carry
     * {@code _vance/kits/manifest.yaml}), and the alternative is a
     * {@code findByPath} per project — one query per project on every page
     * that shows a create dialog.
     *
     * <p>Exact match rather than a prefix, so it stays a point lookup on the
     * {@code (tenantId, path)} index. Says nothing about who may see the
     * results: the caller filters, because only the caller knows which action
     * it is authorizing.
     */
    public List<DocumentDocument> findByPathAcrossProjects(String tenantId, String path) {
        Query query = new Query(Criteria.where("tenantId")
                .is(tenantId)
                .and("status")
                .is(DocumentStatus.ACTIVE)
                .and("path")
                .is(normalizePath(path)));
        return mongoTemplate.find(query, DocumentDocument.class);
    }

    /**
     * Streams {@code content} into {@link StorageService}, applying the same
     * compression strategy Nimbus runs in production:
     *
     * <ul>
     *   <li>Probe the first {@code (threshold + 1)} bytes into a buffer.
     *       When the stream finishes inside the buffer (small payload) we
     *       hand it to storage as-is.</li>
     *   <li>When the payload exceeds the threshold and compression is on,
     *       we spawn a background task that feeds the buffer + rest of the
     *       source through {@link GZIPOutputStream} into a
     *       {@link PipedOutputStream}; the storage layer reads the matching
     *       {@link PipedInputStream}. No buffering of the full payload.</li>
     *   <li>When the payload exceeds the threshold but compression is off
     *       (or we are storing a small file that simply happens to be a
     *       binary), we stitch the buffer back onto the source via
     *       {@link SequenceInputStream} and wrap with a counting
     *       {@link FilterInputStream} so we still know the byte total when
     *       storage returns.</li>
     * </ul>
     *
     * <p>The caller still owns the source {@link InputStream} and must close
     * it after this method returns (or after the consuming storage call has
     * drained it, in the streaming-piped case the storage layer takes care
     * of that on its end).
     *
     */
    ContentWriteResult streamingStoreContent(String tenantId, String projectId, String path, InputStream content) {
        int probeLimit = Math.max(compressionThreshold + 1, 1);
        byte[] initialBuffer = new byte[probeLimit];
        int bytesRead;
        try {
            bytesRead = content.readNBytes(initialBuffer, 0, probeLimit);
        } catch (IOException e) {
            throw new IllegalStateException("Failed to read document content for storage", e);
        }

        AtomicLong totalBytes = new AtomicLong(bytesRead);
        InputStream finalStream;
        boolean willCompress;

        if (bytesRead > compressionThreshold && compressionEnabled) {
            // Streaming-gzip path: buffer + remainder flow through a piped
            // GZIPOutputStream in a background thread; the storage layer
            // reads the corresponding PipedInputStream. Memory footprint
            // is bounded by the 64 KB pipe buffer.
            PipedInputStream pipedIn;
            PipedOutputStream pipedOut;
            try {
                pipedIn = new PipedInputStream(64 * 1024);
                pipedOut = new PipedOutputStream(pipedIn);
            } catch (IOException e) {
                throw new IllegalStateException("Failed to create compression pipe", e);
            }
            final int initialBytesRead = bytesRead;
            compressionExecutor.submit(() -> {
                try (GZIPOutputStream gzip = new GZIPOutputStream(pipedOut)) {
                    gzip.write(initialBuffer, 0, initialBytesRead);
                    byte[] chunk = new byte[8 * 1024];
                    int n;
                    while ((n = content.read(chunk)) > 0) {
                        gzip.write(chunk, 0, n);
                        totalBytes.addAndGet(n);
                    }
                    gzip.finish();
                } catch (Exception e) {
                    log.error("Failed to compress document content for path='{}'", path, e);
                    // Closing the pipe makes the storage-side reader observe EOF
                    // (and the partial write fails at the StorageService level).
                    try {
                        pipedOut.close();
                    } catch (Exception ignored) {
                        /* best effort */
                    }
                }
            });
            finalStream = pipedIn;
            willCompress = true;
        } else if (bytesRead > compressionThreshold) {
            // Large payload, compression off: stitch buffer + rest, count bytes
            // as storage drains the stream.
            ByteArrayInputStream initialStream = new ByteArrayInputStream(initialBuffer, 0, bytesRead);
            InputStream sequenced = new SequenceInputStream(initialStream, content);
            finalStream = new FilterInputStream(sequenced) {
                @Override
                public int read() throws IOException {
                    int b = super.read();
                    if (b != -1) totalBytes.incrementAndGet();
                    return b;
                }

                @Override
                public int read(byte[] b, int off, int len) throws IOException {
                    int n = super.read(b, off, len);
                    if (n > 0) totalBytes.addAndGet(n);
                    return n;
                }
            };
            // totalBytes was seeded with initialBuffer's bytes; sequence reads
            // them again here, so reset to avoid double-counting.
            totalBytes.set(0);
            willCompress = false;
        } else {
            // Small payload: everything fit in initialBuffer; totalBytes is
            // already correct.
            finalStream = new ByteArrayInputStream(initialBuffer, 0, bytesRead);
            willCompress = false;
        }

        // Only the small payload knows its size up front — everything fit in
        // initialBuffer. The two large paths stream (gzip, or buffer + rest),
        // so they pass -1 and the storage layer caps the stream at the room
        // left under the quota instead.
        long expectedBytes = bytesRead > compressionThreshold ? -1L : bytesRead;
        StorageService.StorageInfo info;
        try {
            info = storageService.store(tenantId, path, finalStream, expectedBytes);
        } catch (RuntimeException e) {
            if (willCompress) {
                // A refused or aborted write stops reading the pipe; closing
                // the read end makes the compression task fail its next write
                // instead of blocking on a full pipe forever.
                try {
                    finalStream.close();
                } catch (IOException ignored) {
                    /* best effort */
                }
            }
            throw e;
        }
        return new ContentWriteResult(info.id(), willCompress, totalBytes.get());
    }

    /**
     * Creates a document. {@code content} is consumed; close it yourself if you opened it.
     *
     * <p>Equivalent to calling
     * {@link #create(String, String, String, String, List, String, InputStream, String, Boolean, Boolean)}
     * with {@code null} for both override flags — auto-summary follows the
     * mime-eligibility default and RAG-inclusion follows the
     * path/mime-eligibility default.
     *
     * @throws DocumentAlreadyExistsException if a document with the same {@code path}
     *         already exists in {@code (tenantId, projectId)}.
     */
    /** Actor-carrying 8-arg create — enforces {@code CREATE} at the source (F1). */
    public DocumentDocument create(
            String tenantId,
            String projectId,
            String path,
            @Nullable String title,
            @Nullable List<String> tags,
            @Nullable String mimeType,
            InputStream content,
            @Nullable String createdBy,
            de.mhus.vance.shared.permission.WriteActor actor) {
        return create(tenantId, projectId, path, title, tags, mimeType, content, createdBy, null, null, actor);
    }

    /**
     * Creates a document with explicit overrides for the auto-summary and
     * project-RAG flags. Intended for auto-generated artefacts (chat
     * exports, snapshots, hook outputs) whose content is duplicative of
     * material already summarised / indexed elsewhere.
     *
     * <p>Semantics:
     * <ul>
     *   <li>{@code autoSummaryOverride}: {@code null} = mime-eligibility default;
     *       {@code true}/{@code false} = explicit opt-in/opt-out.</li>
     *   <li>{@code ragEnabledOverride}: {@code null} = path/mime-eligibility default;
     *       {@code true}/{@code false} = explicit override stored on the document
     *       (see {@link #isRagEligible(DocumentDocument)}). When {@code false},
     *       {@code ragDirty} stays {@code false} so the indexer never enqueues
     *       a first embed run.</li>
     * </ul>
     *
     * @throws DocumentAlreadyExistsException if a document with the same {@code path}
     *         already exists in {@code (tenantId, projectId)}.
     */
    /** Actor-carrying create funnel — enforces {@code CREATE} at the source (F1). */
    public DocumentDocument create(
            String tenantId,
            String projectId,
            String path,
            @Nullable String title,
            @Nullable List<String> tags,
            @Nullable String mimeType,
            InputStream content,
            @Nullable String createdBy,
            @Nullable Boolean autoSummaryOverride,
            @Nullable Boolean ragEnabledOverride,
            de.mhus.vance.shared.permission.WriteActor actor) {
        return create(
                tenantId,
                projectId,
                path,
                title,
                tags,
                mimeType,
                content,
                createdBy,
                autoSummaryOverride,
                ragEnabledOverride,
                TOOL_IDENTITY,
                actor);
    }

    /**
     * Create funnel that knows who is writing: the {@code identity} decides the
     * initial {@link de.mhus.vance.api.documents.ReviewState} (AI → {@code AI_EDITED},
     * person → {@code HUMAN}). The overloads without an identity act as the tool
     * identity, i.e. as an AI write.
     */
    public DocumentDocument create(
            String tenantId,
            String projectId,
            String path,
            @Nullable String title,
            @Nullable List<String> tags,
            @Nullable String mimeType,
            InputStream content,
            @Nullable String createdBy,
            @Nullable Boolean autoSummaryOverride,
            @Nullable Boolean ragEnabledOverride,
            WriterIdentity identity,
            de.mhus.vance.shared.permission.WriteActor actor) {
        return create(
                tenantId,
                projectId,
                path,
                title,
                tags,
                mimeType,
                content,
                createdBy,
                autoSummaryOverride,
                ragEnabledOverride,
                identity,
                null,
                actor);
    }

    /**
     * Create funnel for a document derived from another (duplicate, copy,
     * export): {@code initialReviewState} carries the origin of the source
     * instead of deriving it from the writer — see
     * {@link DocumentReviewPolicy#forDerivedCopy}. {@code null} derives it from
     * the {@code identity} as usual.
     */
    public DocumentDocument create(
            String tenantId,
            String projectId,
            String path,
            @Nullable String title,
            @Nullable List<String> tags,
            @Nullable String mimeType,
            InputStream content,
            @Nullable String createdBy,
            @Nullable Boolean autoSummaryOverride,
            @Nullable Boolean ragEnabledOverride,
            WriterIdentity identity,
            de.mhus.vance.api.documents.@Nullable ReviewState initialReviewState,
            de.mhus.vance.shared.permission.WriteActor actor) {

        String normalizedPath = normalizePath(path);
        enforceWrite(tenantId, projectId, normalizedPath, de.mhus.vance.shared.permission.Action.CREATE, actor);
        boolean exists = repository.existsByTenantIdAndProjectIdAndPath(tenantId, projectId, normalizedPath);
        if (exists) {
            throw new DocumentAlreadyExistsException(
                    "Document '" + normalizedPath + "' already exists in " + tenantId + "/" + projectId);
        }

        // Age-encrypted documents only ever store armored ciphertext. Guard
        // here (before the single write funnel) so a plaintext body under
        // an age mime fails with a named error instead of creating a
        // document no client will ever be able to decrypt. The stream is
        // only peeked at, never fully buffered.
        if (AgeDocumentKind.isAgeEncrypted(null, mimeType)) {
            content = requireAgeArmoredStream(normalizedPath, content);
        }
        ContentWriteResult write = streamingStoreContent(tenantId, projectId, normalizedPath, content);

        boolean autoSummary = autoSummaryOverride != null ? autoSummaryOverride : isAutoSummaryEligible(mimeType);

        DocumentDocument doc = DocumentDocument.builder()
                .tenantId(tenantId)
                .projectId(projectId)
                .path(normalizedPath)
                .name(extractName(normalizedPath))
                .title(title)
                .tags(tags == null ? new ArrayList<>() : new ArrayList<>(tags))
                .mimeType(mimeType)
                .size(write.originalSize())
                .storageId(write.storageId())
                .compressed(write.compressed())
                .createdBy(createdBy)
                .status(DocumentStatus.ACTIVE)
                .reviewState(
                        initialReviewState != null
                                ? initialReviewState
                                : DocumentReviewPolicy.initial(writerRoleOf(identity)))
                .autoSummary(autoSummary)
                .ragEnabled(ragEnabledOverride)
                .lineageId(java.util.UUID.randomUUID().toString())
                .build();
        // Header parsing reads back through loadContent → the just-written
        // storage blob. One extra round-trip per create, but it keeps the
        // streaming-write path branch-free.
        applyHeader(doc);
        // Soft-lock seed from $meta.lockedForInitial — runs once at
        // create-time. The header is read from the parsed headers map
        // (works for Markdown front-matter where the list is stored as a
        // string); YAML/JSON documents whose header strategy drops list
        // values must rely on the kit-manifest fallback instead. See
        // planning/document-lock-level.md §3.1.
        if (doc.getHeaders() != null) {
            String seedRaw = doc.getHeaders().get(LOCKED_FOR_INITIAL_HEADER);
            java.util.Set<de.mhus.vance.api.documents.WriterRole> seed =
                    normalizeLockedFor(parseLockedForInitial(seedRaw));
            if (!seed.isEmpty()) {
                doc.setLockedFor(seed);
            }
            // $meta.privileged → gates whether a runAs: in this document is
            // honored by the Ursa loaders. Seeded once at create-time, same as
            // lockedForInitial. Who may write such a document is governed by the
            // reserved-prefix rule (scheduler/hook/event YAMLs are _vance/... →
            // ADMIN). See planning/permission-system-concept.md §4.3a.
            doc.setPrivileged(Boolean.parseBoolean(doc.getHeaders().get(PRIVILEGED_HEADER)));
        }
        // Setting $meta.privileged is a runAs-authority escalation → Document
        // ADMIN, on top of the CREATE check above (F1).
        enforcePrivilegedAdmin(doc, actor);
        enforceExecutionIdentity(doc, actor, null);
        // isRagEligible respects the override set above: if ragEnabled=false
        // it returns false and we never enqueue an embed run.
        doc.setRagDirty(isRagEligible(doc));

        // Creation is a meaningful change: stamp updatedAt so the UI shows
        // "now" and the Liver backup tool uses the right mtime on the first
        // snapshot. Without this, the row would carry only createdAt and
        // updatedAt would be null until the next write.
        markChanged(doc);

        DocumentDocument saved = repository.save(doc);
        log.info(
                "Created document tenantId='{}' projectId='{}' path='{}' id='{}' compressed={} size={}",
                saved.getTenantId(),
                saved.getProjectId(),
                saved.getPath(),
                saved.getId(),
                saved.isCompressed(),
                saved.getSize());
        return publishUpserted(saved);
    }

    /** Convenience for text payloads that are known to be in-memory.
     *  MIME is derived from the path extension (.md → text/markdown,
     *  .yaml/.yml → application/yaml, .json → application/json,
     *  everything else → text/plain) so kind-codecs and header
     *  strategies pick the right parser. */
    /** Actor-carrying text create — enforces {@code CREATE} at the source (F1). */
    public DocumentDocument createText(
            String tenantId,
            String projectId,
            String path,
            @Nullable String title,
            @Nullable List<String> tags,
            String text,
            @Nullable String createdBy,
            de.mhus.vance.shared.permission.WriteActor actor) {
        byte[] bytes = text.getBytes(StandardCharsets.UTF_8);
        return create(
                tenantId,
                projectId,
                path,
                title,
                tags,
                mimeFromPath(path),
                new ByteArrayInputStream(bytes),
                createdBy,
                actor);
    }

    /** Map file extension to a canonical text MIME. Falls back to
     *  {@code text/plain} for unknown extensions or paths without
     *  one — matches what kind-codecs / header strategies expect
     *  (see {@link MarkdownHeaderStrategy}, {@link YamlHeaderStrategy},
     *  {@link JsonHeaderStrategy}). Public so the controllers can
     *  reuse the same mapping when a request omits {@code mimeType}. */
    public static String mimeFromPath(String path) {
        int slash = path.lastIndexOf('/');
        String name = slash >= 0 ? path.substring(slash + 1) : path;
        int dot = name.lastIndexOf('.');
        if (dot < 0 || dot == name.length() - 1) return "text/plain";
        String ext = name.substring(dot + 1).toLowerCase();
        return switch (ext) {
            case "md", "markdown" -> "text/markdown";
            case "yaml", "yml" -> "application/yaml";
            case "json" -> "application/json";
            case "xml" -> "application/xml";
            case "html", "htm" -> "text/html";
            case "css" -> "text/css";
            case "csv" -> "text/csv";
            // Code / script extensions — the Web-UI's CodeEditor maps
            // these mime-types to syntax-highlighting languages.
            case "js", "mjs", "cjs", "mjsh" -> "text/javascript";
            case "ts", "tsx" -> "text/typescript";
            case "py" -> "text/x-python";
            case "sh", "bash" -> "text/x-shellscript";
            case "r" -> "text/x-r";
            case "java" -> "text/x-java";
            case "sql" -> "application/sql";
            case "tex", "sty", "cls", "ltx", "dtx" -> "text/x-tex";
            case "bib", "bst" -> "text/x-bibtex";
            // Armored age ciphertext — the one non-text mapping here, so
            // upload / webdav / createText agree on a single marker mime
            // (see AgeDocumentKind.MIME_TYPE).
            case "age" -> AgeDocumentKind.MIME_TYPE;
            default -> "text/plain";
        };
    }

    /**
     * Create-or-replace text-content by path. If a document at
     * {@code path} already exists in this project, update its
     * text in place — the inline/storage transition is handled
     * transparently by {@link #update}, so growth past the
     * inline threshold cleanly moves the doc to storage-backed
     * (and shrinkage back to inline). Otherwise create a new
     * document. Idempotent — useful for callers that re-emit the
     * same logical artifact across retries.
     */
    /** Actor-carrying upsert (create-or-update text) — enforces at the source (F1). */
    public DocumentDocument upsertText(
            String tenantId,
            String projectId,
            String path,
            @Nullable String title,
            @Nullable List<String> tags,
            String text,
            @Nullable String createdBy,
            de.mhus.vance.shared.permission.WriteActor actor) {
        Optional<DocumentDocument> existing = findByPath(tenantId, projectId, path);
        if (existing.isPresent()) {
            return update(existing.get().getId(), title, tags, text, null, actor);
        }
        return createText(tenantId, projectId, path, title, tags, text, createdBy, actor);
    }

    /**
     * {@link #upsertText} variant that sets {@link DocumentDocument#getExpiresAt()}
     * so MongoDB's TTL monitor reaps the row at the given timestamp.
     * Intended for ephemeral diagnostics (scheduler run logs, UrsaEvent
     * trigger logs); normal documents must not set this — passing
     * {@code null} disables expiry (and matches the {@link #upsertText}
     * behaviour exactly).
     *
     * <p>Ephemeral docs are also force-excluded from the auto-summary
     * scheduler and the project-RAG indexer regardless of mime type or
     * path: writing one log entry per trigger would otherwise burn LLM
     * quota on machine-generated YAML that no human reads through summary
     * or semantic search.
     *
     * <p>Costs one extra {@code save} on top of {@link #upsertText} —
     * the underlying upsert API doesn't currently take an expiry, and
     * writing through that path keeps lineage and header application
     * consistent with every other document.
     */
    /** Actor-carrying ephemeral upsert — enforces at the source (F1). */
    public DocumentDocument upsertEphemeralText(
            String tenantId,
            String projectId,
            String path,
            @Nullable String title,
            @Nullable List<String> tags,
            String text,
            @Nullable String createdBy,
            @Nullable Instant expiresAt,
            de.mhus.vance.shared.permission.WriteActor actor) {
        DocumentDocument doc = upsertText(tenantId, projectId, path, title, tags, text, createdBy, actor);
        boolean dirty = false;
        if (!java.util.Objects.equals(doc.getExpiresAt(), expiresAt)) {
            doc.setExpiresAt(expiresAt);
            dirty = true;
        }
        if (doc.isAutoSummary()) {
            doc.setAutoSummary(false);
            dirty = true;
        }
        if (doc.isSummaryDirty()) {
            doc.setSummaryDirty(false);
            dirty = true;
        }
        if (!Boolean.FALSE.equals(doc.getRagEnabled())) {
            doc.setRagEnabled(Boolean.FALSE);
            dirty = true;
        }
        if (doc.isRagDirty()) {
            doc.setRagDirty(false);
            dirty = true;
        }
        if (dirty) {
            doc = repository.save(doc);
        }
        return doc;
    }

    /**
     * Create-or-update a text document its owner keeps for itself — see
     * {@link DocumentDocument#getInternal()}. Like {@link #upsertEphemeralText}
     * it is excluded from auto-summary and project RAG, and {@code expiresAt}
     * lets Mongo's TTL monitor reap it ({@code null} = no expiry); on top it is
     * flagged internal, so listings, export, backup and versioning leave it
     * alone. Rewriting it moves the expiry, so a document that is read and
     * refreshed regularly stays, and one nobody touches goes.
     */
    public DocumentDocument upsertInternalText(
            String tenantId,
            String projectId,
            String path,
            @Nullable String title,
            String text,
            @Nullable String createdBy,
            @Nullable Instant expiresAt,
            de.mhus.vance.shared.permission.WriteActor actor) {
        DocumentDocument doc =
                upsertEphemeralText(tenantId, projectId, path, title, null, text, createdBy, expiresAt, actor);
        if (!doc.isInternalDocument()) {
            doc.setInternal(Boolean.TRUE);
            doc = repository.save(doc);
        }
        return doc;
    }

    /**
     * Replace a document's content from a stream — the streaming counterpart
     * the web/mobile editors call when saving. Mirrors the content-branch of
     * {@link #update}: archives the previous version (subject to the
     * cascade + min-interval gates), writes the new blob through
     * {@link #streamingStoreContent}, rewrites the {@code storageId} /
     * {@code compressed} / {@code size} fields, deletes the previous blob
     * (unless it was just transferred to an archive), re-parses headers,
     * and flips {@code summaryDirty} / {@code ragDirty}.
     *
     * <p>Optional {@code newMimeType} updates the mime type before the
     * header parse so the right strategy runs against the new body.
     * Pass {@code null} to leave the mime untouched.
     *
     * @return the updated document
     * @throws IllegalArgumentException if the document is unknown
     */
    /** Actor-carrying content replace — enforces {@code WRITE} at the source (F1). */
    public DocumentDocument replaceContent(
            String id,
            InputStream content,
            @Nullable String newMimeType,
            WriterIdentity identity,
            de.mhus.vance.shared.permission.WriteActor actor) {
        DocumentDocument doc = repository
                .findById(id)
                .orElseThrow(() -> new IllegalArgumentException("Unknown document id='" + id + "'"));
        enforceWrite(
                doc.getTenantId(),
                doc.getProjectId(),
                doc.getPath(),
                de.mhus.vance.shared.permission.Action.WRITE,
                actor);
        enforcePrivilegedAdmin(doc, actor);
        requireWriteAllowed(doc, identity);

        // Buffer the new body so we can short-circuit no-op writes. The
        // editor's auto-save in Cortex fires on bare clicks too, sending
        // a PUT with byte-identical content; without this gate every
        // click would spin a fresh storage blob, an archive (if eligible),
        // a Mongo save, and a documents.changed broadcast. Costs one heap
        // allocation per save — same memory profile as the streamed path,
        // because the streaming-store layer reads the stream into a
        // ByteArrayOutputStream further down anyway when gzip is in play.
        byte[] newBytes;
        try {
            newBytes = content.readAllBytes();
        } catch (IOException e) {
            throw new IllegalStateException("Failed to buffer new content for id='" + id + "'", e);
        }
        enforceExecutionIdentity(doc, actor, () -> new String(newBytes, StandardCharsets.UTF_8));

        boolean mimeChanged = newMimeType != null && !newMimeType.isBlank() && !newMimeType.equals(doc.getMimeType());
        boolean contentChanged = isContentDifferent(doc, newBytes);
        if (!mimeChanged && !contentChanged) {
            log.debug(
                    "Skipping no-op content replace tenantId='{}' projectId='{}' path='{}' id='{}' size={}",
                    doc.getTenantId(),
                    doc.getProjectId(),
                    doc.getPath(),
                    id,
                    newBytes.length);
            return doc;
        }

        if (doc.getLineageId() == null || doc.getLineageId().isBlank()) {
            doc.setLineageId(java.util.UUID.randomUUID().toString());
        }
        if (mimeChanged) {
            doc.setMimeType(newMimeType);
        }

        requireAgeArmorIfEncrypted(doc, newBytes);

        boolean archived = false;
        if (contentChanged && shouldArchiveOnSave(doc)) {
            try {
                archiveService.archiveCurrent(doc);
                doc.setLastArchivedAt(Instant.now());
                archived = true;
            } catch (RuntimeException e) {
                log.warn(
                        "Failed to archive document id='{}' before content replace — "
                                + "proceeding without version snapshot",
                        id,
                        e);
            }
        }
        String oldStorageId = doc.getStorageId();

        ContentWriteResult write = streamingStoreContent(
                doc.getTenantId(), doc.getProjectId(), doc.getPath(), new ByteArrayInputStream(newBytes));
        doc.setStorageId(write.storageId());
        doc.setCompressed(write.compressed());
        doc.setSize(write.originalSize());
        if (oldStorageId != null && !oldStorageId.equals(write.storageId()) && !archived) {
            deleteStorageBlobQuietly(oldStorageId, id);
        }

        if (contentChanged) {
            doc.setSummaryDirty(true);
            doc.setRagDirty(isRagEligible(doc));
        }
        applyHeader(doc);
        // Past the no-op guard above, so the content (or its mime) really changed.
        doc.setReviewState(DocumentReviewPolicy.afterContentChange(doc.getReviewState(), writerRoleOf(identity)));
        markChanged(doc);

        DocumentDocument saved = repository.save(doc);
        log.info(
                "Replaced content tenantId='{}' projectId='{}' path='{}' id='{}' size={} compressed={}",
                saved.getTenantId(),
                saved.getProjectId(),
                saved.getPath(),
                saved.getId(),
                saved.getSize(),
                saved.isCompressed());
        return publishUpserted(saved, contentChanged, identity);
    }

    /**
     * Cheap byte-equality check used to short-circuit no-op writes in
     * {@link #replaceContent}. Falls back to "changed" (returns {@code true})
     * on any read failure — the safe direction is to proceed with the
     * write rather than silently drop a real edit.
     */
    private boolean isContentDifferent(DocumentDocument doc, byte[] newBytes) {
        if (doc.getSize() != newBytes.length) return true;
        try (InputStream existing = loadContent(doc);
                ByteArrayOutputStream sink = new ByteArrayOutputStream(newBytes.length)) {
            existing.transferTo(sink);
            return !java.util.Arrays.equals(sink.toByteArray(), newBytes);
        } catch (IOException | RuntimeException e) {
            log.debug(
                    "isContentDifferent: read failed for id='{}', treating as changed: {}", doc.getId(), e.toString());
            return true;
        }
    }

    /**
     * Replace the binary content of an existing document. Always
     * writes through to the storage layer (no inline-text branch
     * — binary by design). Used by the office-editor callback path
     * to persist DOCX/XLSX bytes coming back from ONLYOFFICE /
     * Collabora.
     *
     * @param id          document id
     * @param newMimeType optional new mime — when {@code null} the
     *                    document's existing mime is preserved
     * @param bytes       new content
     * @param updatedBy   optional audit field for the save
     * @return the updated document
     * @throws IllegalArgumentException if the document is unknown
     */
    /** Actor-carrying binary replace — enforces {@code WRITE} at the source (F1). */
    public DocumentDocument replaceBinaryContent(
            String id,
            @Nullable String newMimeType,
            byte[] bytes,
            @Nullable String updatedBy,
            WriterIdentity identity,
            de.mhus.vance.shared.permission.WriteActor actor) {
        DocumentDocument doc = repository
                .findById(id)
                .orElseThrow(() -> new IllegalArgumentException("Unknown document id='" + id + "'"));
        enforceWrite(
                doc.getTenantId(),
                doc.getProjectId(),
                doc.getPath(),
                de.mhus.vance.shared.permission.Action.WRITE,
                actor);
        enforcePrivilegedAdmin(doc, actor);
        if (bytes == null) {
            throw new IllegalArgumentException("bytes must not be null for binary replace");
        }
        enforceExecutionIdentity(doc, actor, () -> new String(bytes, StandardCharsets.UTF_8));
        requireWriteAllowed(doc, identity);
        // Age documents hold armored ciphertext — binary payloads (images,
        // PDFs) are refused rather than silently replacing it.
        requireAgeArmorIfEncrypted(doc, bytes);
        if (doc.getLineageId() == null) {
            doc.setLineageId(java.util.UUID.randomUUID().toString());
        }
        // Decided before the blob is replaced: an identical rewrite must not
        // move the review state.
        boolean reviewRelevant = isContentDifferent(doc, bytes)
                || (newMimeType != null && !newMimeType.isBlank() && !newMimeType.equals(doc.getMimeType()));
        String oldStorageId = doc.getStorageId();
        ContentWriteResult write;
        try (InputStream in = new ByteArrayInputStream(bytes)) {
            write = streamingStoreContent(doc.getTenantId(), doc.getProjectId(), doc.getPath(), in);
        } catch (IOException e) {
            throw new IllegalStateException("Failed to stream replaced binary content for id='" + id + "'", e);
        }
        if (newMimeType != null && !newMimeType.isBlank()) {
            doc.setMimeType(newMimeType);
        }
        doc.setStorageId(write.storageId());
        doc.setCompressed(write.compressed());
        doc.setSize(write.originalSize());
        doc.setRagDirty(isRagEligible(doc));
        if (reviewRelevant) {
            doc.setReviewState(DocumentReviewPolicy.afterContentChange(doc.getReviewState(), writerRoleOf(identity)));
        }
        markChanged(doc);
        // updatedBy is unused for now — DocumentDocument has no
        // last-editor field. Reserved in the signature so the
        // office-callback path can record audit info once that
        // field lands.
        DocumentDocument saved = repository.save(doc);
        if (oldStorageId != null && !oldStorageId.equals(write.storageId())) {
            deleteStorageBlobQuietly(oldStorageId, id);
        }
        log.info(
                "Replaced binary content tenantId='{}' projectId='{}' " + "path='{}' id='{}' bytes={} compressed={}",
                saved.getTenantId(),
                saved.getProjectId(),
                saved.getPath(),
                saved.getId(),
                saved.getSize(),
                saved.isCompressed());
        return publishUpserted(saved);
    }

    /**
     * Create-or-replace a binary document with attached metadata.
     * Used by the image-generation pipeline (Fenchurch) and any other
     * caller that needs to write bytes + a curated {@code headers} map
     * in one step.
     *
     * <p>If the document at {@code path} exists, its content is replaced
     * via {@link #replaceBinaryContent}; otherwise a fresh document is
     * created via {@link #create}. In both branches the supplied
     * {@code headers} replace the document's current header map outright
     * (binary documents have no in-body frontmatter for
     * {@link #applyHeader} to rebuild from, so the explicit caller-set
     * values are the only source of truth).
     *
     * <p>{@code title} / {@code tags} follow "null = unchanged" semantics
     * on the replace path; on the create path they're forwarded to
     * {@link #create} verbatim (where {@code null} means
     * "leave empty / no tags").
     *
     * @param tenantId   owning tenant
     * @param projectId  owning project
     * @param path       virtual path inside the project
     * @param bytes      content (required, non-null)
     * @param mimeType   content mime type (required, non-blank)
     * @param title      human-readable title; {@code null} leaves it
     *                   untouched on replace
     * @param tags       tag list; {@code null} leaves it untouched on
     *                   replace
     * @param headers    metadata map to attach; {@code null} leaves the
     *                   current headers untouched, empty map clears
     *                   them
     * @param createdBy  audit field forwarded to {@link #create} /
     *                   {@link #replaceBinaryContent}
     */
    /** Actor-carrying create-or-replace binary (TOOL identity) — enforces at the source (F1). */
    public DocumentDocument createOrReplaceBinary(
            String tenantId,
            String projectId,
            String path,
            byte[] bytes,
            String mimeType,
            @Nullable String title,
            @Nullable List<String> tags,
            @Nullable Map<String, String> headers,
            @Nullable String createdBy,
            de.mhus.vance.shared.permission.WriteActor actor) {
        return createOrReplaceBinary(
                tenantId, projectId, path, bytes, mimeType, title, tags, headers, createdBy, TOOL_IDENTITY, actor);
    }

    /** Actor-carrying create-or-replace binary funnel — threads the actor into the source. */
    public DocumentDocument createOrReplaceBinary(
            String tenantId,
            String projectId,
            String path,
            byte[] bytes,
            String mimeType,
            @Nullable String title,
            @Nullable List<String> tags,
            @Nullable Map<String, String> headers,
            @Nullable String createdBy,
            WriterIdentity identity,
            de.mhus.vance.shared.permission.WriteActor actor) {
        if (bytes == null) {
            throw new IllegalArgumentException("bytes must not be null for binary write");
        }
        if (mimeType == null || mimeType.isBlank()) {
            throw new IllegalArgumentException("mimeType must not be blank for binary write");
        }
        Optional<DocumentDocument> existing = findByPath(tenantId, projectId, path);
        if (existing.isPresent()) {
            DocumentDocument doc =
                    replaceBinaryContent(existing.get().getId(), mimeType, bytes, createdBy, identity, actor);
            boolean changed = false;
            if (title != null) {
                doc.setTitle(title);
                changed = true;
            }
            if (tags != null) {
                doc.setTags(new ArrayList<>(tags));
                changed = true;
            }
            if (headers != null) {
                doc.setHeaders(new LinkedHashMap<>(headers));
                changed = true;
            }
            return changed ? repository.save(doc) : doc;
        }
        DocumentDocument doc = create(
                tenantId, projectId, path, title, tags, mimeType, new ByteArrayInputStream(bytes), createdBy, actor);
        if (headers != null) {
            doc.setHeaders(new LinkedHashMap<>(headers));
            doc = repository.save(doc);
        }
        return doc;
    }

    /**
     * Opens a streaming read over the document's content. Caller closes.
     * Returns an empty stream for documents that have neither inline text nor
     * a storage blob (shouldn't happen, but defensive).
     */
    // ──────────────────── Cascade lookup ────────────────────

    /**
     * Resolve {@code path} along the cascade
     * project → {@code _tenant} → classpath ({@code vance-defaults/<path>}).
     * Returns the first match — innermost wins. Storage-backed and
     * inline documents are both materialized to a UTF-8 string, so the
     * caller never has to differentiate.
     *
     * <p>Calling with {@code projectId == "_tenant"} just collapses the
     * first two layers — the project lookup and the {@code _tenant}
     * lookup are the same row and we don't read it twice.
     *
     * @return the resolved document, or {@link Optional#empty()} when
     *         no layer carries the path
     */
    public Optional<LookupResult> lookupCascade(String tenantId, String projectId, String path) {
        String norm = normalizePath(path);

        // 1. Project (if not the _tenant project itself).
        if (!HomeBootstrapService.TENANT_PROJECT_NAME.equals(projectId)) {
            Optional<LookupResult> hit = tryProjectLookup(tenantId, projectId, norm, LookupResult.Source.PROJECT);
            if (hit.isPresent()) return hit;
        }

        // 2. _tenant project.
        Optional<LookupResult> vance =
                tryProjectLookup(tenantId, HomeBootstrapService.TENANT_PROJECT_NAME, norm, LookupResult.Source.VANCE);
        if (vance.isPresent()) return vance;

        // 3. Classpath fallback.
        return loadResource(norm).map(content -> new LookupResult(norm, content, LookupResult.Source.RESOURCE, null));
    }

    /**
     * Like {@link #lookupCascade}, but the content stays bytes: for files that are not text. A document or resource
     * larger than {@code maxBytes} counts as not found — it is neither read nor held in memory, so a caller that
     * serves the bytes sets the bound it is willing to carry.
     *
     * @return the resolved bytes, or {@link Optional#empty()} when no layer carries the path or the first hit is too large
     */
    public Optional<BinaryLookupResult> lookupCascadeBytes(
            String tenantId, String projectId, String path, long maxBytes) {
        String norm = normalizePath(path);

        if (!HomeBootstrapService.TENANT_PROJECT_NAME.equals(projectId)) {
            Optional<DocumentDocument> own = activeDocument(tenantId, projectId, norm);
            if (own.isPresent()) return binaryOf(own.get(), LookupResult.Source.PROJECT, maxBytes);
        }
        Optional<DocumentDocument> tenant = activeDocument(tenantId, HomeBootstrapService.TENANT_PROJECT_NAME, norm);
        if (tenant.isPresent()) return binaryOf(tenant.get(), LookupResult.Source.VANCE, maxBytes);

        return loadResourceBytes(norm, maxBytes)
                .map(bytes -> new BinaryLookupResult(norm, bytes, LookupResult.Source.RESOURCE));
    }

    private Optional<DocumentDocument> activeDocument(String tenantId, String projectId, String normalizedPath) {
        return repository
                .findByTenantIdAndProjectIdAndPath(tenantId, projectId, normalizedPath)
                .filter(doc -> doc.getStatus() == DocumentStatus.ACTIVE);
    }

    private Optional<BinaryLookupResult> binaryOf(DocumentDocument doc, LookupResult.Source source, long maxBytes) {
        if (doc.getSize() > maxBytes) return Optional.empty();
        try (InputStream in = loadContent(doc)) {
            byte[] bytes = in.readNBytes((int) maxBytes + 1);
            if (bytes.length > maxBytes) return Optional.empty();
            return Optional.of(new BinaryLookupResult(doc.getPath(), bytes, source));
        } catch (IOException e) {
            log.warn("Failed to read document id='{}' path='{}': {}", doc.getId(), doc.getPath(), e.toString());
            return Optional.empty();
        }
    }

    private Optional<byte[]> loadResourceBytes(String normalizedPath, long maxBytes) {
        String resourcePath = RESOURCE_PREFIX + normalizedPath;
        try {
            Resource resource = resourcePatternResolver.getResource("classpath:" + resourcePath);
            if (!resource.exists() || !resource.isReadable()) return Optional.empty();
            try (InputStream in = resource.getInputStream()) {
                byte[] bytes = in.readNBytes((int) maxBytes + 1);
                return bytes.length > maxBytes ? Optional.empty() : Optional.of(bytes);
            }
        } catch (IOException e) {
            log.warn("Failed to read classpath resource '{}': {}", resourcePath, e.toString());
            return Optional.empty();
        }
    }

    /**
     * List all documents one level under {@code pathPrefix}, merged
     * across the cascade. Inner sources overwrite outer ones <b>per
     * normalized path</b>: a {@code documents/how_to_tools.md} found in
     * the user's project replaces the same path coming from
     * {@code _tenant} or from the classpath default — exactly one entry
     * survives in the returned map regardless of how many layers carry it.
     *
     * <p>One level means: only paths that match {@code <prefix>/<name>}
     * with no further slashes. {@code documents/sub/foo.md} is excluded
     * when {@code pathPrefix} is {@code documents/}.
     *
     * <p>The map iteration order is the cascade application order
     * (resources first, then {@code _tenant}, then project) — useful for
     * diagnostics, not for semantics. Semantically the map carries
     * "the value the innermost layer set last".
     *
     * @param pathPrefix folder path. Trailing slash is optional;
     *                   passing {@code ""} or {@code "/"} means top-level
     *                   (matches paths without any slash).
     */
    public Map<String, LookupResult> listByPrefixCascade(String tenantId, String projectId, String pathPrefix) {
        String prefix = normalizePrefix(pathPrefix);
        Map<String, LookupResult> merged = new LinkedHashMap<>();

        // Outer-to-inner: each subsequent put() overrides the previous
        // entry for the same path. This guarantees no duplicates and
        // honours "innermost wins" without tracking seen-keys manually.
        applyResourceLayer(merged, prefix);
        applyProjectLayer(
                merged, tenantId, HomeBootstrapService.TENANT_PROJECT_NAME, prefix, LookupResult.Source.VANCE);
        if (!HomeBootstrapService.TENANT_PROJECT_NAME.equals(projectId)) {
            applyProjectLayer(merged, tenantId, projectId, prefix, LookupResult.Source.PROJECT);
        }
        return merged;
    }

    // ──────────────────── Cascade helpers ────────────────────

    private Optional<LookupResult> tryProjectLookup(
            String tenantId, String projectId, String normalizedPath, LookupResult.Source source) {
        return repository
                .findByTenantIdAndProjectIdAndPath(tenantId, projectId, normalizedPath)
                .filter(doc -> doc.getStatus() == DocumentStatus.ACTIVE)
                .map(doc -> new LookupResult(doc.getPath(), readAsString(doc), source, doc));
    }

    /**
     * Merge one project's documents directly under {@code prefix} into
     * {@code acc}.
     *
     * <p>The prefix goes into the query rather than into a Java filter: with
     * the folder narrowed by {@code tenant_project_path_idx}, the cost of a
     * cascade listing follows the size of the folder instead of the size of the
     * project. The one-level rule still runs here — a prefix query also returns
     * the deeper paths, which this layer does not want.
     */
    private void applyProjectLayer(
            Map<String, LookupResult> acc,
            String tenantId,
            String projectId,
            String prefix,
            LookupResult.Source source) {
        for (DocumentDocument doc : repository.findByTenantIdAndProjectIdAndStatusAndPathStartsWith(
                tenantId, projectId, DocumentStatus.ACTIVE, prefix)) {
            String path = doc.getPath();
            if (path == null || !matchesOneLevel(path, prefix)) continue;
            acc.put(path, new LookupResult(path, readAsString(doc), source, doc));
        }
    }

    private void applyResourceLayer(Map<String, LookupResult> acc, String prefix) {
        // Pattern: classpath:vance-defaults/<prefix>* — '*' does not match
        // slashes in Spring's AntPathMatcher, so this naturally enforces
        // the one-level rule for resources too.
        String pattern = "classpath*:" + RESOURCE_PREFIX + prefix + "*";
        Resource[] resources;
        try {
            resources = resourcePatternResolver.getResources(pattern);
        } catch (IOException e) {
            log.warn("Failed to scan classpath '{}': {}", pattern, e.toString());
            return;
        }
        for (Resource resource : resources) {
            if (!resource.exists() || !resource.isReadable()) continue;
            String filename = resource.getFilename();
            if (filename == null || filename.isEmpty()) continue;
            String path = prefix + filename;
            try (InputStream in = resource.getInputStream()) {
                String content = new String(in.readAllBytes(), StandardCharsets.UTF_8);
                acc.put(path, new LookupResult(path, content, LookupResult.Source.RESOURCE, null));
            } catch (IOException e) {
                log.warn("Failed to read classpath resource '{}': {}", resource, e.toString());
            }
        }
    }

    /**
     * Reads a bundled classpath default ({@code vance-defaults/<path>}) —
     * the outermost cascade layer, by path rather than through
     * {@link #lookupCascade}. Config loaders that resolve every layer
     * individually (lease definitions) use this for the add-on layer.
     */
    public Optional<String> readBundledResource(String path) {
        return loadResource(normalizePath(path));
    }

    private Optional<String> loadResource(String normalizedPath) {
        String resourcePath = RESOURCE_PREFIX + normalizedPath;
        try {
            Resource resource = resourcePatternResolver.getResource("classpath:" + resourcePath);
            if (!resource.exists() || !resource.isReadable()) {
                return Optional.empty();
            }
            try (InputStream in = resource.getInputStream()) {
                return Optional.of(new String(in.readAllBytes(), StandardCharsets.UTF_8));
            }
        } catch (IOException e) {
            log.warn("Failed to read classpath resource '{}': {}", resourcePath, e.toString());
            return Optional.empty();
        }
    }

    private String readAsString(DocumentDocument doc) {
        try (InputStream in = loadContent(doc)) {
            return new String(in.readAllBytes(), StandardCharsets.UTF_8);
        } catch (IOException e) {
            log.warn("Failed to read document id='{}' path='{}': {}", doc.getId(), doc.getPath(), e.toString());
            return "";
        }
    }

    /**
     * Normalize a folder prefix to either {@code ""} (top level) or
     * {@code "<folder>/"}. Defends against null, leading slash, missing
     * trailing slash.
     */
    private static String normalizePrefix(@Nullable String pathPrefix) {
        if (pathPrefix == null) return "";
        String trimmed = pathPrefix.trim();
        while (trimmed.startsWith("/")) trimmed = trimmed.substring(1);
        if (trimmed.isEmpty()) return "";
        if (!trimmed.endsWith("/")) trimmed = trimmed + "/";
        return trimmed;
    }

    /**
     * {@code true} when {@code path} sits exactly one level under
     * {@code prefix} — i.e. starts with the prefix and the remainder
     * contains no further slash. Both arguments are expected normalized.
     */
    private static boolean matchesOneLevel(String path, String prefix) {
        if (!path.startsWith(prefix)) return false;
        String rest = path.substring(prefix.length());
        if (rest.isEmpty()) return false;
        return rest.indexOf('/') < 0;
    }

    public InputStream loadContent(DocumentDocument doc) {
        String sid = doc.getStorageId();
        if (sid == null) {
            return InputStream.nullInputStream();
        }
        InputStream stream = storageService.load(sid);
        if (stream == null) {
            log.warn("StorageService returned null for document id='{}' storageId='{}'", doc.getId(), sid);
            return InputStream.nullInputStream();
        }
        if (doc.isCompressed()) {
            try {
                return new GZIPInputStream(stream);
            } catch (IOException e) {
                log.warn(
                        "Failed to open gzip stream for document id='{}' storageId='{}': {}",
                        doc.getId(),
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
     * Apply a partial update. Each parameter is independently optional —
     * pass {@code null} to leave that field untouched.
     *
     * <p>{@code newInlineText} carries the new textual content (the parameter
     * name is historical — the body is persisted to {@code StorageService},
     * gzip-compressed above the compression threshold). {@code newPath} is
     * metadata, not content, and works for any document.
     *
     * @return the updated document
     * @throws IllegalArgumentException if the document is unknown or the update
     *         is rejected (storage-backed content, oversize inline text,
     *         blank/invalid path)
     * @throws DocumentAlreadyExistsException if {@code newPath} clashes with
     *         a sibling document in the same project
     */
    /** Actor-carrying convenience update (TOOL identity) — enforces {@code WRITE} at the source (F1). */
    public DocumentDocument update(
            String id,
            @Nullable String newTitle,
            @Nullable List<String> newTags,
            @Nullable String newInlineText,
            @Nullable String newPath,
            de.mhus.vance.shared.permission.WriteActor actor) {
        return update(id, newTitle, newTags, newInlineText, newPath, null, null, null, null, TOOL_IDENTITY, actor);
    }

    /** Actor-carrying update funnel — enforces {@code WRITE} at the source (F1). */
    public DocumentDocument update(
            String id,
            @Nullable String newTitle,
            @Nullable List<String> newTags,
            @Nullable String newInlineText,
            @Nullable String newPath,
            @Nullable Boolean newAutoSummary,
            @Nullable Boolean newSummaryDirty,
            @Nullable Boolean newRagEnabled,
            @Nullable String newMimeType,
            WriterIdentity identity,
            de.mhus.vance.shared.permission.WriteActor actor) {

        DocumentDocument doc = repository
                .findById(id)
                .orElseThrow(() -> new IllegalArgumentException("Unknown document id='" + id + "'"));
        enforceWrite(
                doc.getTenantId(),
                doc.getProjectId(),
                doc.getPath(),
                de.mhus.vance.shared.permission.Action.WRITE,
                actor);
        enforcePrivilegedAdmin(doc, actor);
        java.util.function.@Nullable Supplier<String> nextText = newInlineText == null ? null : () -> newInlineText;
        enforceExecutionIdentity(doc, actor, nextText);
        // A move is a write at the target too: the reserved _vance/ rule, the
        // privileged gate and the identity rule must see where the document
        // lands, not only where it sat.
        String moveTarget = newPath == null ? null : normalizePath(newPath);
        if (moveTarget != null && !moveTarget.equals(doc.getPath())) {
            enforceWrite(
                    doc.getTenantId(),
                    doc.getProjectId(),
                    moveTarget,
                    de.mhus.vance.shared.permission.Action.CREATE,
                    actor);
            enforcePrivilegedAdmin(doc, moveTarget, actor);
            enforceExecutionIdentity(doc, moveTarget, actor, nextText);
        }
        requireWriteAllowed(doc, identity);

        // Lazy backfill for documents created before lineage-tracking
        // landed — a blank lineageId would prevent archiving forever
        // otherwise. Cheap: one UUID assignment, in-place; the save
        // call further down persists it.
        if (doc.getLineageId() == null || doc.getLineageId().isBlank()) {
            doc.setLineageId(java.util.UUID.randomUUID().toString());
        }

        // Title and mime type change what a recipient sees; tags, path and the
        // bookkeeping flags below do not. Captured before the fields move.
        boolean reviewRelevantMeta = (newTitle != null && !newTitle.equals(doc.getTitle()))
                || (newMimeType != null && !newMimeType.isBlank() && !newMimeType.equals(doc.getMimeType()));
        if (newTitle != null) doc.setTitle(newTitle);
        if (newTags != null) doc.setTags(new ArrayList<>(newTags));
        if (newAutoSummary != null) doc.setAutoSummary(newAutoSummary);
        if (newSummaryDirty != null) doc.setSummaryDirty(newSummaryDirty);
        if (newRagEnabled != null) doc.setRagEnabled(newRagEnabled);
        // Apply the mime-type change first so the inline-vs-storage
        // decision below uses the new textual flag (e.g. switching
        // text/plain → application/octet-stream pushes a previously
        // inline doc to storage on its next inlineText update).
        if (newMimeType != null && !newMimeType.isBlank()) {
            doc.setMimeType(newMimeType);
        }

        // Tracked across the branches below and consulted at the bottom
        // when deciding whether to emit a DocumentLiveChangedEvent. Live
        // subscribers only care about body / path movement — metadata
        // edits (title/tags/mime) do not warrant a "document changed"
        // banner in the editor.
        boolean contentChanged = false;
        boolean pathChanged = false;

        if (newInlineText != null) {
            byte[] bytes = newInlineText.getBytes(StandardCharsets.UTF_8);
            // The mime-type change above is already applied, so the check
            // sees the state the row will be saved with — an age document
            // accepts armored bodies only, everything else is refused
            // instead of destroying the ciphertext.
            requireAgeArmorIfEncrypted(doc, newInlineText);
            String currentContent = readAsString(doc);
            contentChanged = !newInlineText.equals(currentContent);

            // Archive the *current* version before overwriting — but only
            // when (a) the content is actually changing, (b) archiving is
            // enabled in the cascade, and (c) the previous archive (if any)
            // is older than the min-version-interval. archiveCurrent()
            // moves the storage pointer; afterwards doc.storageId is null
            // and the old blob lives on under the archive entry — so the
            // storage-cleanup branches below must NOT try to delete it
            // again.
            boolean archived = false;
            if (contentChanged && shouldArchiveOnSave(doc)) {
                try {
                    archiveService.archiveCurrent(doc);
                    doc.setLastArchivedAt(Instant.now());
                    archived = true;
                } catch (RuntimeException e) {
                    // Archive failure must not lose the user's save —
                    // log and proceed with the regular update path
                    // (the old version is then lost, which is the same
                    // behaviour we had before versioning landed).
                    log.warn(
                            "Failed to archive document id='{}' before update — "
                                    + "proceeding without version snapshot",
                            id,
                            e);
                }
            }
            String oldStorageId = doc.getStorageId();

            // Always write new storage blob — no inline branch, no in-place
            // storage edit. "Write new before delete old" means a crash
            // mid-update leaves both blobs; orphan reclaim handles that.
            ContentWriteResult write;
            try (InputStream in = new ByteArrayInputStream(bytes)) {
                write = streamingStoreContent(doc.getTenantId(), doc.getProjectId(), doc.getPath(), in);
            } catch (IOException e) {
                throw new IllegalStateException(
                        "Failed to stream updated document content to " + "storage for id='" + id + "'", e);
            }
            doc.setStorageId(write.storageId());
            doc.setCompressed(write.compressed());
            doc.setSize(write.originalSize());
            if (oldStorageId != null && !oldStorageId.equals(write.storageId()) && !archived) {
                deleteStorageBlobQuietly(oldStorageId, id);
            }

            if (contentChanged) {
                // Mark dirty for the auto-summary scheduler. Header /
                // tags / title edits without content change do not
                // touch this flag — summary follows the body, not the
                // metadata.
                doc.setSummaryDirty(true);
            }
            applyHeader(doc);
        }

        if (newPath != null) {
            String normalized = normalizePath(newPath);
            if (!normalized.equals(doc.getPath())) {
                if (repository.existsByTenantIdAndProjectIdAndPath(doc.getTenantId(), doc.getProjectId(), normalized)) {
                    throw new DocumentAlreadyExistsException("Document '" + normalized + "' already exists in "
                            + doc.getTenantId() + "/" + doc.getProjectId());
                }
                boolean leavesTrash = isTrash(doc.getPath()) && !isTrash(normalized);
                doc.setPath(normalized);
                doc.setName(extractName(normalized));
                if (leavesTrash) clearTrashOrigin(doc);
                pathChanged = true;
            }
        }

        // Mark dirty for the project-RAG indexer whenever the body, the path,
        // or the ragEnabled flag changes — the indexer applies the §4.2 filter
        // and decides include vs. purge per tick. Re-marking an already-dirty
        // doc is a no-op.
        if (newInlineText != null || newPath != null || newRagEnabled != null) {
            doc.setRagDirty(true);
        }

        // update() covers content edits, metadata edits (title/tags/headers),
        // and move/rename — all three count as meaningful changes. Stamp
        // updatedAt here so the UI and Liver agree on "what changed".
        if (contentChanged || reviewRelevantMeta) {
            doc.setReviewState(DocumentReviewPolicy.afterContentChange(doc.getReviewState(), writerRoleOf(identity)));
        }
        markChanged(doc);

        DocumentDocument saved = repository.save(doc);
        log.info(
                "Updated document tenantId='{}' projectId='{}' id='{}' fields={}",
                saved.getTenantId(),
                saved.getProjectId(),
                saved.getId(),
                describeChanges(newTitle, newTags, newInlineText, newPath, newMimeType));
        return publishUpserted(saved, contentChanged || pathChanged, identity);
    }

    /**
     * Move a document into another project, keeping its id, content and
     * metadata. The row is re-homed (project + path), so links by id stay
     * valid. Needs {@code WRITE} at the source and {@code CREATE} at the
     * destination; refuses mounted paths on either side and an occupied
     * destination path.
     *
     * <p>The version history is a separate choice: with {@code keepArchives}
     * the archive entries of the lineage follow the document, without it they
     * are deleted (blobs included). They cannot stay behind — the orphan sweep
     * asks "does this lineage have a live document anywhere", and this one
     * does, so left-behind entries would never be reclaimed.
     *
     * <p>The caller owns what lives outside the document store and is keyed by
     * the old project (the project RAG index): this method marks the row
     * {@code ragDirty} for the new project but cannot purge the old one.
     *
     * @return the document at its new location.
     * @throws IllegalArgumentException if the id is unknown or the target is
     *         the document's own project
     * @throws DocumentAlreadyExistsException if {@code newPath} is taken in
     *         the target project
     */
    public DocumentDocument moveToProject(
            String id,
            String targetProjectId,
            String newPath,
            boolean keepArchives,
            WriterIdentity identity,
            de.mhus.vance.shared.permission.WriteActor actor) {
        DocumentDocument doc = repository
                .findById(id)
                .orElseThrow(() -> new IllegalArgumentException("Unknown document id='" + id + "'"));
        if (targetProjectId == null || targetProjectId.isBlank()) {
            throw new IllegalArgumentException("targetProjectId must not be blank");
        }
        if (targetProjectId.equals(doc.getProjectId())) {
            throw new IllegalArgumentException("Document is already in project '" + targetProjectId + "'");
        }
        String normalized = normalizePath(newPath);
        enforceWrite(
                doc.getTenantId(),
                doc.getProjectId(),
                doc.getPath(),
                de.mhus.vance.shared.permission.Action.WRITE,
                actor);
        enforceWrite(
                doc.getTenantId(), targetProjectId, normalized, de.mhus.vance.shared.permission.Action.CREATE, actor);
        enforcePrivilegedAdmin(doc, actor);
        enforcePrivilegedAdmin(doc, targetProjectId, normalized, actor);
        // The identity rule, like update() and restore(): at the source path
        // (the document may be executed there today) and at the destination
        // (it may become executed there — _vance/scheduler/…).
        enforceExecutionIdentity(doc, actor, null);
        enforceExecutionIdentity(doc, normalized, actor, null);
        requireWriteAllowed(doc, identity);
        // A trashed document may be moved out — that is how it comes back, into
        // another project too. Moving *into* the trash is trash()'s job: it
        // records the original path, which a plain move would not.
        if (isTrash(normalized)) {
            throw new IllegalArgumentException("Destination must not be in the trash — use trash instead");
        }
        boolean fromTrash = isTrash(doc.getPath());
        if (repository.existsByTenantIdAndProjectIdAndPath(doc.getTenantId(), targetProjectId, normalized)) {
            throw new DocumentAlreadyExistsException(
                    "Document '" + normalized + "' already exists in " + doc.getTenantId() + "/" + targetProjectId);
        }

        if (doc.getLineageId() == null || doc.getLineageId().isBlank()) {
            doc.setLineageId(java.util.UUID.randomUUID().toString());
        }
        String fromProjectId = doc.getProjectId();
        String fromPath = doc.getPath();
        String fromName = doc.getName();
        boolean fromRagDirty = doc.isRagDirty();
        java.util.Map<String, String> fromHeaders =
                doc.getHeaders() == null ? null : new java.util.LinkedHashMap<>(doc.getHeaders());
        String lineageId = doc.getLineageId();

        doc.setProjectId(targetProjectId);
        doc.setPath(normalized);
        doc.setName(extractName(normalized));
        if (fromTrash) clearTrashOrigin(doc);
        doc.setRagDirty(true);
        markChanged(doc);
        DocumentDocument saved;
        try {
            saved = repository.save(doc);
        } catch (org.springframework.dao.DuplicateKeyException e) {
            // Lost the race for the destination path between the check above and
            // the save — the same answer as the check, not a server error.
            DocumentAlreadyExistsException taken = new DocumentAlreadyExistsException(
                    "Document '" + normalized + "' already exists in " + doc.getTenantId() + "/" + targetProjectId);
            taken.initCause(e);
            throw taken;
        }

        if (keepArchives) {
            try {
                archiveService.moveLineage(doc.getTenantId(), fromProjectId, targetProjectId, lineageId);
            } catch (RuntimeException e) {
                // The history must not be stranded under the old project: the
                // orphan sweep asks only whether the lineage has a live document
                // anywhere, so it would never be reclaimed, and the new project
                // could not see it. Undo the move — row first, archives best-effort
                // (an updateMulti may have moved some of them already).
                doc.setProjectId(fromProjectId);
                doc.setPath(fromPath);
                doc.setName(fromName);
                doc.setRagDirty(fromRagDirty);
                doc.setHeaders(fromHeaders);
                repository.save(doc);
                try {
                    archiveService.moveLineage(doc.getTenantId(), targetProjectId, fromProjectId, lineageId);
                } catch (RuntimeException undo) {
                    log.warn(
                            "Could not move archives of lineage '{}' back to '{}' after a failed move: {}",
                            lineageId,
                            fromProjectId,
                            undo.toString());
                }
                throw e;
            }
        } else {
            // The caller chose to drop the history. The document is already
            // where it should be, so a failing cleanup is a leftover to report,
            // not a reason to fail (or undo) a move that happened.
            try {
                archiveService.deleteAllForLineage(doc.getTenantId(), fromProjectId, lineageId);
            } catch (RuntimeException e) {
                log.warn(
                        "Moved document id='{}' but could not delete its archives (lineage '{}', project '{}'): {}",
                        id,
                        lineageId,
                        fromProjectId,
                        e.toString());
            }
        }
        log.info(
                "Moved document id='{}' tenantId='{}' from '{}:{}' to '{}:{}' keepArchives={}",
                id,
                doc.getTenantId(),
                fromProjectId,
                fromPath,
                targetProjectId,
                normalized,
                keepArchives);
        publishDeleted(fromPath, doc.getTenantId(), fromProjectId, saved.getId(), identity);
        return publishUpserted(saved, true, identity);
    }

    /**
     * Decision: should the next save archive the current version first?
     * Cascade order, first hit wins:
     *
     * <ol>
     *   <li>operator kill-switch {@code vance.documents.archive.enabled}
     *       (application.yml) — when {@code false}, never archive;</li>
     *   <li>per-project / tenant setting {@value #SETTING_ARCHIVE_ENABLED}
     *       (default {@code true});</li>
     *   <li>min-version-interval: archive only when
     *       {@code lastArchivedAt} is either {@code null} (first save
     *       after create) is treated as "do not archive" — first version
     *       only materialises on the second save after the interval
     *       elapsed, or when the previous archive is older than the
     *       project's configured min-interval.</li>
     * </ol>
     *
     * <p>Visibility-relaxed (package-private) so unit tests can stub
     * the cascade reads cheaply.
     */
    boolean shouldArchiveOnSave(DocumentDocument doc) {
        // An internal document is regenerated by its owner; a version history of
        // it would only fill the archive with every refresh.
        if (doc.isInternalDocument()) return false;
        if (!archiveEnabledDefault) return false;
        boolean projectEnabled = settingService.getBooleanValueCascade(
                doc.getTenantId(),
                doc.getProjectId(), /*thinkProcessId*/
                null,
                SETTING_ARCHIVE_ENABLED, /*default*/
                true);
        if (!projectEnabled) return false;
        Instant last = doc.getLastArchivedAt();
        if (last == null) {
            // First save after create — no version yet. The implicit
            // "create" is the version-zero, so we only archive on the
            // *next* save once enough time has passed since create.
            // Treat the document's createdAt as the reference timestamp.
            last = doc.getCreatedAt();
        }
        if (last == null) return true; // no reference — be safe, archive.
        long minSeconds = resolveMinIntervalSeconds(doc.getTenantId(), doc.getProjectId());
        return Instant.now().isAfter(last.plusSeconds(minSeconds));
    }

    private long resolveMinIntervalSeconds(String tenantId, String projectId) {
        String raw = settingService.getStringValueCascade(
                tenantId, projectId, /*thinkProcessId*/ null, SETTING_ARCHIVE_MIN_INTERVAL_SECONDS);
        if (raw == null || raw.isBlank()) {
            return archiveMinIntervalSecondsDefault;
        }
        try {
            long parsed = Long.parseLong(raw.trim());
            if (parsed < 0) return archiveMinIntervalSecondsDefault;
            return parsed;
        } catch (NumberFormatException e) {
            log.warn(
                    "Invalid {} setting for tenantId='{}' projectId='{}': '{}' — falling back to default {}",
                    SETTING_ARCHIVE_MIN_INTERVAL_SECONDS,
                    tenantId,
                    projectId,
                    raw,
                    archiveMinIntervalSecondsDefault);
            return archiveMinIntervalSecondsDefault;
        }
    }

    // ──────────────────── Archive read API ────────────────────

    /**
     * Number of archive entries for {@code doc}. UI badge.
     */
    public long countArchives(DocumentDocument doc) {
        return archiveService.countForLineage(doc.getTenantId(), doc.getProjectId(), doc.getLineageId());
    }

    /** All archive entries for {@code doc}'s lineage, newest first. */
    public List<DocumentArchiveDocument> listArchives(DocumentDocument doc) {
        return archiveService.listForLineage(doc.getTenantId(), doc.getProjectId(), doc.getLineageId());
    }

    public Optional<DocumentArchiveDocument> findArchive(String archiveId) {
        return archiveService.findById(archiveId);
    }

    /** Read the archive's body as a UTF-8 string. */
    public String readArchiveContent(DocumentArchiveDocument archive) {
        return archiveService.readContentAsString(archive);
    }

    /** Streaming read over the archive's body — caller closes. */
    public InputStream loadArchiveContent(DocumentArchiveDocument archive) {
        return archiveService.loadContent(archive);
    }

    /**
     * Delete a single archive entry. Lineage check is the caller's
     * responsibility (REST layer matches {@code archiveId} against the
     * lineage of the addressed document).
     */
    public void deleteArchive(String archiveId) {
        archiveService.deleteArchive(archiveId);
    }

    /**
     * Restore {@code archive} into the live document {@code liveDocId}.
     * The current live content is archived first (so the restore is
     * itself a versioned save) and then overwritten with a fresh copy
     * of the archive's body. The archive entry is left untouched —
     * appears in the version list as before.
     *
     * <p>Storage-backed archives are restored via
     * {@link DocumentArchiveService.RestorePayload} which carries a
     * freshly duplicated blob id; no blob sharing between archive and
     * live document at any point.
     *
     * @throws IllegalArgumentException if the archive does not belong
     *         to the live document's lineage.
     */
    /** Actor-carrying archive restore — enforces {@code WRITE} at the source (F1). */
    public DocumentDocument restoreArchive(
            String liveDocId, String archiveId, de.mhus.vance.shared.permission.WriteActor actor) {
        DocumentDocument live = repository
                .findById(liveDocId)
                .orElseThrow(() -> new IllegalArgumentException("Unknown document id='" + liveDocId + "'"));
        enforceWrite(
                live.getTenantId(),
                live.getProjectId(),
                live.getPath(),
                de.mhus.vance.shared.permission.Action.WRITE,
                actor);
        enforcePrivilegedAdmin(live, actor);
        DocumentArchiveDocument archive = archiveService
                .findById(archiveId)
                .orElseThrow(() -> new IllegalArgumentException("Unknown archive id='" + archiveId + "'"));
        if (!archive.getLineageId().equals(live.getLineageId())) {
            throw new IllegalArgumentException("Archive id='" + archiveId + "' does not belong to "
                    + "document id='" + liveDocId
                    + "' (lineage mismatch)");
        }
        // The restored body is the new content: an old version may declare a
        // runAs the restoring subject could not write today.
        enforceExecutionIdentity(live, actor, () -> readArchiveText(archive));

        // 1. Archive the current live content (unconditional — restoring
        //    is itself a meaningful version event, regardless of the
        //    min-version-interval setting; otherwise an undo immediately
        //    after a save would silently lose data).
        try {
            archiveService.archiveCurrent(live);
            live.setLastArchivedAt(Instant.now());
        } catch (RuntimeException e) {
            log.warn(
                    "Failed to archive document id='{}' before restore — "
                            + "proceeding without snapshot of current version",
                    liveDocId,
                    e);
            // Continue: an explicit restore takes priority over preserving
            // the current version. The user asked for the older version
            // back.
        }
        String oldStorageId = live.getStorageId();

        // 2. Apply restored content. archiveService.restore() duplicated the
        //    archive's blob; we point the live row at the freshly minted
        //    storageId. The old storage pointer (if any) was moved to the
        //    archive entry in step 1 — but defensive: if archive failed and
        //    oldStorageId is still live, we'd still need to clean it up
        //    afterwards.
        DocumentArchiveService.RestorePayload payload = archiveService.restore(archive);
        live.setStorageId(payload.storageId());
        live.setCompressed(payload.compressed());
        live.setSize(payload.size());
        if (payload.mimeType() != null) live.setMimeType(payload.mimeType());
        if (payload.title() != null) live.setTitle(payload.title());
        live.setTags(new ArrayList<>(payload.tags()));
        live.setSummaryDirty(true);
        live.setRagDirty(true);
        applyHeader(live);
        // The content is the archived version's, so is its origin — not the
        // restoring person's (see DocumentReviewPolicy.forRestoredVersion).
        live.setReviewState(DocumentReviewPolicy.forRestoredVersion(archive.getReviewState()));
        markChanged(live);

        DocumentDocument saved = repository.save(live);

        // 3. If the archive step failed and the live's old storage pointer
        //    was kept around, it's orphaned now — delete it. (When the
        //    archive succeeded, storageId was already cleared before we
        //    got here, so this is a no-op then.)
        if (oldStorageId != null && !oldStorageId.equals(saved.getStorageId())) {
            deleteStorageBlobQuietly(oldStorageId, liveDocId);
        }
        log.info(
                "Restored document id='{}' from archive id='{}' lineageId='{}' archivedAt='{}'",
                liveDocId,
                archiveId,
                archive.getLineageId(),
                archive.getArchivedAt());
        return saved;
    }

    /** Timestamp component of an auto-generated version-copy filename. UTC,
     *  path-safe (no colons), second resolution. */
    private static final java.time.format.DateTimeFormatter VERSION_COPY_DATE_FMT =
            java.time.format.DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss");

    /**
     * Restore an archived version into a <em>new</em> document alongside the
     * live one — "restore as a copy". Unlike {@link #restoreArchive}, the live
     * document is left completely untouched; a fresh document is created (own
     * {@code lineageId}) carrying the archived version's content and metadata.
     *
     * <p>{@code targetPath} is optional: when blank, a name is derived from the
     * live document's path — {@code foo.yaml} → {@code foo-version-<N>-<date>.yaml}
     * (N = the version's 1-based chronological position, date = the version's
     * {@code archivedAt}). The date keeps the generated name from ever
     * clobbering a real user document; a residual clash (same version restored
     * twice in the same second) gets a numeric suffix.
     *
     * <p>Authorization: READ on the source document here, CREATE on the target
     * path inside {@link #create} — so the copy lands only where the caller may
     * write, and reads only a version they may see.
     *
     * @return the newly created document.
     * @throws IllegalArgumentException if the archive is unknown or belongs to
     *         another lineage.
     * @throws DocumentAlreadyExistsException if an explicit {@code targetPath}
     *         is already occupied.
     */
    public DocumentDocument restoreArchiveToNewDocument(
            String liveDocId,
            String archiveId,
            @Nullable String targetPath,
            de.mhus.vance.shared.permission.WriteActor actor) {
        DocumentDocument live = repository
                .findById(liveDocId)
                .orElseThrow(() -> new IllegalArgumentException("Unknown document id='" + liveDocId + "'"));
        enforceWrite(
                live.getTenantId(),
                live.getProjectId(),
                live.getPath(),
                de.mhus.vance.shared.permission.Action.READ,
                actor);
        DocumentArchiveDocument archive = archiveService
                .findById(archiveId)
                .orElseThrow(() -> new IllegalArgumentException("Unknown archive id='" + archiveId + "'"));
        if (!archive.getLineageId().equals(live.getLineageId())) {
            throw new IllegalArgumentException("Archive id='" + archiveId + "' does not belong to " + "document id='"
                    + liveDocId + "' (lineage mismatch)");
        }

        String target = (targetPath != null && !targetPath.isBlank())
                ? normalizePath(targetPath)
                : generateVersionCopyPath(live, archive);

        try (InputStream content = archiveService.loadContent(archive)) {
            DocumentDocument created = create(
                    live.getTenantId(),
                    live.getProjectId(),
                    target,
                    archive.getTitle(),
                    archive.getTags(),
                    archive.getMimeType(),
                    content,
                    actor.subject().subjectId(),
                    null,
                    null,
                    TOOL_IDENTITY,
                    DocumentReviewPolicy.forRestoredVersion(archive.getReviewState()),
                    actor);
            log.info(
                    "Restored archive id='{}' of document id='{}' into new document id='{}' path='{}'",
                    archiveId,
                    liveDocId,
                    created.getId(),
                    created.getPath());
            return created;
        } catch (IOException e) {
            throw new IllegalStateException(
                    "Failed to read archive content for restore-copy archive id='" + archiveId + "'", e);
        }
    }

    /**
     * Derive a collision-free {@code foo-version-<N>-<date>.<ext>} path next to
     * the live document for {@link #restoreArchiveToNewDocument}.
     */
    private String generateVersionCopyPath(DocumentDocument live, DocumentArchiveDocument archive) {
        String path = live.getPath();
        int slash = path.lastIndexOf('/');
        String dir = slash >= 0 ? path.substring(0, slash + 1) : "";
        String file = slash >= 0 ? path.substring(slash + 1) : path;
        int dot = file.lastIndexOf('.');
        String base = dot > 0 ? file.substring(0, dot) : file;
        String ext = dot > 0 ? file.substring(dot) : "";

        int versionNo = versionOrdinal(live, archive);
        Instant when = archive.getArchivedAt() == null ? Instant.now() : archive.getArchivedAt();
        String date = VERSION_COPY_DATE_FMT.format(when.atZone(java.time.ZoneOffset.UTC));

        String stem = dir + base + "-version-" + versionNo + "-" + date;
        String candidate = stem + ext;
        int suffix = 2;
        while (repository.existsByTenantIdAndProjectIdAndPath(
                live.getTenantId(), live.getProjectId(), normalizePath(candidate))) {
            candidate = stem + "-" + suffix + ext;
            if (++suffix > 1000) break; // pathological safety net
        }
        return candidate;
    }

    /** 1-based chronological position of {@code archive} among its lineage's
     *  versions (oldest = 1). Falls back to the version count on mismatch. */
    private int versionOrdinal(DocumentDocument live, DocumentArchiveDocument archive) {
        List<DocumentArchiveDocument> all =
                archiveService.listForLineage(live.getTenantId(), live.getProjectId(), live.getLineageId());
        // listForLineage is newest-first — ordinal from the oldest end.
        for (int i = 0; i < all.size(); i++) {
            if (archive.getId() != null && archive.getId().equals(all.get(i).getId())) {
                return all.size() - i;
            }
        }
        return all.size();
    }

    /**
     * Manually snapshot the current live document as a new archive version —
     * the "create version now" button in the web UI. Deliberately
     * <em>bypasses the min-version-interval cooldown</em> (an explicit user
     * action, not an autosave burst) but keeps the content-diff guard: if the
     * current content is byte-identical to the most recent archived version, no
     * new version is created. That avoids piling up identical versions when the
     * user clicks the button repeatedly.
     *
     * <p>Honors the archive on/off cascade (operator kill-switch +
     * {@value #SETTING_ARCHIVE_ENABLED} project setting): archiving disabled ⇒
     * never creates a version.
     *
     * <p>Uses {@link DocumentArchiveService#archiveSnapshot} (blob-duplicate),
     * not {@code archiveCurrent} (blob pointer-move) — no content is written
     * after the snapshot, so the live document must keep its own blob.
     *
     * @return a {@link CreateVersionResult} describing whether a version was
     *         created and why not, when it was not.
     */
    public CreateVersionResult createVersionNow(String docId, de.mhus.vance.shared.permission.WriteActor actor) {
        DocumentDocument doc = repository
                .findById(docId)
                .orElseThrow(() -> new IllegalArgumentException("Unknown document id='" + docId + "'"));
        enforceWrite(
                doc.getTenantId(),
                doc.getProjectId(),
                doc.getPath(),
                de.mhus.vance.shared.permission.Action.WRITE,
                actor);
        enforcePrivilegedAdmin(doc, actor);

        // On/off cascade — identical to shouldArchiveOnSave(), minus the
        // interval check (that's the whole point of the manual button).
        if (!archiveEnabledDefault) {
            return CreateVersionResult.notCreated(CreateVersionResult.Reason.DISABLED);
        }
        boolean projectEnabled = settingService.getBooleanValueCascade(
                doc.getTenantId(),
                doc.getProjectId(), /*thinkProcessId*/
                null,
                SETTING_ARCHIVE_ENABLED, /*default*/
                true);
        if (!projectEnabled) {
            return CreateVersionResult.notCreated(CreateVersionResult.Reason.DISABLED);
        }

        // Backfill lineage for docs created before the versioning feature —
        // same lazy path as the update() flow.
        if (doc.getLineageId() == null || doc.getLineageId().isBlank()) {
            doc.setLineageId(java.util.UUID.randomUUID().toString());
        }

        // Content-diff against the most recent archived version. No archive yet
        // ⇒ nothing to compare, always create the first version.
        DocumentArchiveDocument latest =
                archiveService.findLatestForLineage(doc.getTenantId(), doc.getProjectId(), doc.getLineageId());
        if (latest != null && !isContentDifferentFromArchive(doc, latest)) {
            return CreateVersionResult.notCreated(CreateVersionResult.Reason.UNCHANGED);
        }

        DocumentArchiveDocument saved = archiveService.archiveSnapshot(doc);
        doc.setLastArchivedAt(Instant.now());
        repository.save(doc);
        return CreateVersionResult.created(saved);
    }

    /**
     * {@code true} when the live document's current body differs from the
     * archived version's body. Cheap size-check first; falls back to a full
     * byte compare only when sizes match. A read failure on either side is
     * treated as "different" — better a redundant version than a silently
     * skipped one.
     */
    private boolean isContentDifferentFromArchive(DocumentDocument doc, DocumentArchiveDocument archive) {
        if (doc.getSize() != archive.getSize()) return true;
        try (InputStream live = loadContent(doc);
                InputStream archived = archiveService.loadContent(archive)) {
            byte[] liveBytes = live.readAllBytes();
            byte[] archivedBytes = archived.readAllBytes();
            return !java.util.Arrays.equals(liveBytes, archivedBytes);
        } catch (IOException | RuntimeException e) {
            log.debug(
                    "isContentDifferentFromArchive: read failed for id='{}' archiveId='{}', "
                            + "treating as changed: {}",
                    doc.getId(),
                    archive.getId(),
                    e.toString());
            return true;
        }
    }

    /**
     * Outcome of {@link #createVersionNow}. {@link #archive} is non-null only
     * when {@link #created} is {@code true}.
     */
    public record CreateVersionResult(
            boolean created, @Nullable DocumentArchiveDocument archive, Reason reason) {

        public enum Reason {
            /** A new archive version was written. */
            CREATED,
            /** Live content is byte-identical to the latest version — skipped. */
            UNCHANGED,
            /** Archiving is turned off (operator kill-switch or project setting). */
            DISABLED
        }

        static CreateVersionResult created(DocumentArchiveDocument archive) {
            return new CreateVersionResult(true, archive, Reason.CREATED);
        }

        static CreateVersionResult notCreated(Reason reason) {
            return new CreateVersionResult(false, null, reason);
        }
    }

    /** Best-effort blob delete invoked after an
     *  inline→storage or storage→storage update has rewritten
     *  the doc's storageId. Failure to delete leaves an orphan
     *  blob, which orphan-reclaim handles separately. */
    private void deleteStorageBlobQuietly(String storageId, String docId) {
        try {
            storageService.delete(storageId);
        } catch (Exception e) {
            log.warn(
                    "Failed to delete old storage blob during update — " + "leaving orphan; docId='{}' storageId='{}'",
                    docId,
                    storageId,
                    e);
        }
    }

    private static String describeChanges(
            @Nullable String title,
            @Nullable List<String> tags,
            @Nullable String inlineText,
            @Nullable String path,
            @Nullable String mimeType) {
        StringBuilder sb = new StringBuilder("[");
        if (title != null) sb.append("title");
        if (tags != null) {
            if (sb.length() > 1) sb.append(',');
            sb.append("tags");
        }
        if (inlineText != null) {
            if (sb.length() > 1) sb.append(',');
            sb.append("inlineText");
        }
        if (path != null) {
            if (sb.length() > 1) sb.append(',');
            sb.append("path");
        }
        if (mimeType != null) {
            if (sb.length() > 1) sb.append(',');
            sb.append("mimeType");
        }
        return sb.append(']').toString();
    }

    // ──────────────────── Auto-summary ────────────────────

    /**
     * Claim up to {@code batchSize} dirty documents in
     * {@code (tenantId, projectId)} for the auto-summary scheduler.
     * Each document is acquired via an atomic {@code findAndModify}
     * so concurrent servers on the same project (user-project roaming)
     * see disjoint claims.
     *
     * <p>Before the claim loop, stale claims older than
     * {@code claimTtl} are released — this is the self-healing path
     * for server crashes between {@code claim} and {@code writeSummary}.
     *
     * <p>Match query: {@code summaryDirty=true ∧ autoSummary=true ∧
     * claimedBy=null}. Documents with the dirty flag set but
     * {@code autoSummary=false} (user-disabled or non-text mime) are
     * skipped.
     *
     * @return the documents now claimed by {@code instanceId}. May be empty
     *         when no dirty documents are available.
     */
    public List<DocumentDocument> claimForSummary(
            String tenantId, String projectId, String instanceId, int batchSize, Duration claimTtl) {

        // 1. Stale-claim recovery: free anything that's been claimed
        //    for longer than the TTL. Bounded by the index, single
        //    multi-update — cheap.
        Query stale = new Query(Criteria.where("tenantId")
                .is(tenantId)
                .and("projectId")
                .is(projectId)
                .and("claimedBy")
                .ne(null)
                .and("claimedAt")
                .lt(Instant.now().minus(claimTtl)));
        mongoTemplate.updateMulti(stale, new Update().unset("claimedBy").unset("claimedAt"), DocumentDocument.class);

        // 2. Claim loop: per-document findAndModify until the batch is
        //    full or no more candidates are available.
        List<DocumentDocument> claimed = new ArrayList<>(batchSize);
        for (int i = 0; i < batchSize; i++) {
            // Age-encrypted documents are excluded by the query, not only via
            // their autoSummary flag: a flipped flag would summarise ciphertext.
            Query q = new Query(Criteria.where("tenantId")
                    .is(tenantId)
                    .and("projectId")
                    .is(projectId)
                    .and("summaryDirty")
                    .is(true)
                    .and("autoSummary")
                    .is(true)
                    .and("claimedBy")
                    .is(null)
                    .and("kind")
                    .ne(AgeDocumentKind.KIND));
            Update u = new Update().set("claimedBy", instanceId).set("claimedAt", Instant.now());
            DocumentDocument doc = mongoTemplate.findAndModify(
                    q, u, FindAndModifyOptions.options().returnNew(true), DocumentDocument.class);
            if (doc == null) break;
            claimed.add(doc);
        }
        return claimed;
    }

    /**
     * Persist the summary + tags produced by the auto-summary driver
     * and release the claim. Goes through {@link MongoTemplate}
     * directly (not {@link DocumentRepository#save}) on purpose —
     * a full-document save would re-fire any {@code @LastModifiedDate}
     * tracking and re-run {@code applyHeader}, and there's no scenario
     * where overwriting tags + summary should be re-marking the
     * document dirty.
     */
    public void writeSummary(String id, String summary, List<String> tags) {
        mongoTemplate.updateFirst(
                Query.query(Criteria.where("_id").is(id)),
                new Update()
                        .set("summary", summary)
                        .set("tags", tags)
                        .set("summarizedAt", Instant.now())
                        .set("summaryDirty", false)
                        .unset("claimedBy")
                        .unset("claimedAt"),
                DocumentDocument.class);
    }

    /**
     * Set the summary directly without touching tags or claim state.
     * Used by callers that have a summary in hand (LLM ingestion via
     * {@code doc_import_url(..., summary=...)}, user edit through
     * {@code DocumentController#update}, or the future
     * {@code doc_set_summary} tool) and want to skip the
     * claim/release dance the scheduler does.
     *
     * <p>Clears {@code summaryDirty} so the scheduler doesn't pick the
     * document up again immediately, and stamps {@code summarizedAt}
     * for the audit trail. An empty/blank summary clears the field.
     */
    /** Actor-carrying summary set — enforces {@code WRITE} at the source (F1). */
    public void setSummary(String id, @Nullable String summary, de.mhus.vance.shared.permission.WriteActor actor) {
        if (enforceWriteById(id, de.mhus.vance.shared.permission.Action.WRITE, actor) == null) return;
        String normalised = (summary != null && !summary.isBlank()) ? summary.trim() : null;
        Update update = new Update().set("summarizedAt", Instant.now()).set("summaryDirty", false);
        if (normalised == null) {
            update.unset("summary");
        } else {
            update.set("summary", normalised);
        }
        mongoTemplate.updateFirst(Query.query(Criteria.where("_id").is(id)), update, DocumentDocument.class);
    }

    /**
     * Release a claim without touching {@code summaryDirty}. The
     * scheduler calls this when the LLM run failed — the document
     * stays dirty so the next tick picks it up again.
     */
    public void releaseClaim(String id) {
        mongoTemplate.updateFirst(
                Query.query(Criteria.where("_id").is(id)),
                new Update().unset("claimedBy").unset("claimedAt"),
                DocumentDocument.class);
    }

    // ──────────────────── Project RAG indexing ────────────────────

    /**
     * Returns {@code true} when the document should land in the
     * project-default RAG ({@code _documents}) under the rule:
     * <ul>
     *   <li>{@code ragEnabled == true} → always include</li>
     *   <li>{@code ragEnabled == false} → always exclude</li>
     *   <li>{@code ragEnabled == null} → default = path under
     *       {@link #DOCUMENTS_FOLDER_PREFIX} AND textual mime-type</li>
     * </ul>
     * See {@code planning/archive/project-rag.md} §4.2.
     */
    public boolean isRagEligible(DocumentDocument doc) {
        // Checked ahead of the override, not after it: for age-encrypted
        // documents the body is ciphertext, and an embed run over it would fill the
        // vector store with noise no query can ever hit. Not reachable by
        // a flag either.
        if (AgeDocumentKind.isAgeEncrypted(doc.getKind(), doc.getMimeType())) {
            return false;
        }
        Boolean override = doc.getRagEnabled();
        if (override != null) return override;
        if (doc.getPath() == null) return false;
        if (!doc.getPath().startsWith(DOCUMENTS_FOLDER_PREFIX)) return false;
        return isTextual(doc.getMimeType());
    }

    /**
     * Claim up to {@code batchSize} dirty documents in
     * {@code (tenantId, projectId)} for the project-RAG indexer.
     * Atomic {@code findAndModify} per document so concurrent servers on
     * the same project (user-project roaming) see disjoint claims.
     *
     * <p>Match query: {@code ragDirty=true ∧ ragClaimedBy=null}.
     * Filter eligibility is re-checked by the indexer per document
     * (race-safe against ragEnabled toggle between dirty-set and claim).
     *
     * <p>Stale claims older than {@code claimTtl} are released first
     * — self-healing for server crashes between claim and write.
     */
    public List<DocumentDocument> claimForRagIndex(
            String tenantId, String projectId, String instanceId, int batchSize, Duration claimTtl) {

        Query stale = new Query(Criteria.where("tenantId")
                .is(tenantId)
                .and("projectId")
                .is(projectId)
                .and("ragClaimedBy")
                .ne(null)
                .and("ragClaimedAt")
                .lt(Instant.now().minus(claimTtl)));
        mongoTemplate.updateMulti(
                stale, new Update().unset("ragClaimedBy").unset("ragClaimedAt"), DocumentDocument.class);

        List<DocumentDocument> claimed = new ArrayList<>(batchSize);
        for (int i = 0; i < batchSize; i++) {
            Query q = new Query(Criteria.where("tenantId")
                    .is(tenantId)
                    .and("projectId")
                    .is(projectId)
                    .and("ragDirty")
                    .is(true)
                    .and("ragClaimedBy")
                    .is(null));
            Update u = new Update().set("ragClaimedBy", instanceId).set("ragClaimedAt", Instant.now());
            DocumentDocument doc = mongoTemplate.findAndModify(
                    q, u, FindAndModifyOptions.options().returnNew(true), DocumentDocument.class);
            if (doc == null) break;
            claimed.add(doc);
        }
        return claimed;
    }

    /**
     * Clear {@code ragDirty} and release the claim — called by the
     * indexer after chunks were written successfully (or after a
     * filter-purge that legitimately empties the chunk set).
     */
    public void markRagClean(String id) {
        mongoTemplate.updateFirst(
                Query.query(Criteria.where("_id").is(id)),
                new Update().set("ragDirty", false).unset("ragClaimedBy").unset("ragClaimedAt"),
                DocumentDocument.class);
    }

    /**
     * Release a claim without clearing {@code ragDirty}. Indexer calls
     * this on transient failure — claim TTL would also free it, this
     * is the eager path.
     */
    public void releaseRagClaim(String id) {
        mongoTemplate.updateFirst(
                Query.query(Criteria.where("_id").is(id)),
                new Update().unset("ragClaimedBy").unset("ragClaimedAt"),
                DocumentDocument.class);
    }

    /**
     * Atomically mark every document in {@code (tenantId, projectId)}
     * for re-indexing. Used by {@code ProjectRagService.reindex(...)}.
     * Released claims are not cleared — they expire via TTL.
     */
    public long markAllForReindex(String tenantId, String projectId) {
        Query q = new Query(Criteria.where("tenantId")
                .is(tenantId)
                .and("projectId")
                .is(projectId)
                .and("status")
                .is(DocumentStatus.ACTIVE));
        Update u = new Update().set("ragDirty", true);
        return mongoTemplate.updateMulti(q, u, DocumentDocument.class).getModifiedCount();
    }

    /**
     * Mark the document dirty for re-indexing — used by the auto-summary
     * driver after it writes a new summary so the indexer picks up the
     * summary-chunk on the next tick.
     */
    public void markRagDirty(String id) {
        mongoTemplate.updateFirst(
                Query.query(Criteria.where("_id").is(id)), new Update().set("ragDirty", true), DocumentDocument.class);
    }

    /**
     * Set the tri-state {@code ragEnabled} override and re-flag the
     * document for re-indexing — the regular {@link #update(String,
     * String, java.util.List, String, String, Boolean, Boolean)} call
     * cannot express "set to null" (its nullable boolean parameter
     * means "leave untouched"). Pass {@code null} to clear the override
     * (auto mode), {@code true}/{@code false} to force include/exclude.
     */
    /**
     * Set the accent color (palette-restricted). Atomic, single-field
     * update — does not bump the optimistic-locking version through the
     * full {@link #update} path and avoids touching {@code summaryDirty}
     * / {@code ragDirty}. Pass {@code null} to leave the value untouched
     * (use {@link #clearColor} to remove an existing color).
     */
    /** Actor-carrying color set — enforces {@code WRITE} at the source (F1). */
    public void setColor(String id, @Nullable AccentColor value, de.mhus.vance.shared.permission.WriteActor actor) {
        if (value == null) return;
        if (enforceWriteById(id, de.mhus.vance.shared.permission.Action.WRITE, actor) == null) return;
        mongoTemplate.updateFirst(
                Query.query(Criteria.where("_id").is(id)), new Update().set("color", value), DocumentDocument.class);
    }

    /** Actor-carrying color clear — enforces {@code WRITE} at the source (F1). */
    public void clearColor(String id, de.mhus.vance.shared.permission.WriteActor actor) {
        if (enforceWriteById(id, de.mhus.vance.shared.permission.Action.WRITE, actor) == null) return;
        mongoTemplate.updateFirst(
                Query.query(Criteria.where("_id").is(id)), new Update().unset("color"), DocumentDocument.class);
    }

    /** Actor-carrying RAG-override set — enforces {@code WRITE} at the source (F1). */
    public void setRagEnabledOverride(
            String id, @Nullable Boolean value, de.mhus.vance.shared.permission.WriteActor actor) {
        if (enforceWriteById(id, de.mhus.vance.shared.permission.Action.WRITE, actor) == null) return;
        Update u = new Update().set("ragDirty", true);
        if (value == null) {
            u.unset("ragEnabled");
        } else {
            u.set("ragEnabled", value);
        }
        mongoTemplate.updateFirst(Query.query(Criteria.where("_id").is(id)), u, DocumentDocument.class);
    }

    /**
     * Atomic update of the Script-Cortex deep-validate cache. Called
     * after an LLM review so subsequent UI loads can show a "still
     * reviewed" badge when the content hash matches.
     *
     * @param id            document id
     * @param contentHash   sha-256 hex of the {@code inlineText} that
     *                      was reviewed
     * @param warningsJson  serialized JSON array of warnings ({@code "[]"}
     *                      when the review found nothing)
     */
    public void setDeepReviewCache(String id, String contentHash, String warningsJson) {
        Update u = new Update()
                .set("lastDeepReviewedHash", contentHash)
                .set("lastDeepReviewWarningsJson", warningsJson)
                .set("lastDeepReviewedAt", Instant.now());
        mongoTemplate.updateFirst(Query.query(Criteria.where("_id").is(id)), u, DocumentDocument.class);
    }

    /**
     * Stamp a document's {@code kind} field. Used by the Script Cortex
     * controller to mark inline-text documents as {@code "script"} —
     * without this, {@link #applyHeader} (markdown-front-matter only)
     * leaves the field {@code null} for {@code .js}/{@code .json}
     * documents and the list-filter cannot find them.
     */
    /** Actor-carrying kind stamp — enforces {@code WRITE} at the source (F1). */
    public void setKind(String id, String kind, de.mhus.vance.shared.permission.WriteActor actor) {
        setKind(id, kind, TOOL_IDENTITY, actor);
    }

    /**
     * Set the document kind. A different kind changes how the content is read and
     * rendered, so it counts as a content change for the review state — decided by
     * who changes it ({@code identity}); an unchanged kind moves nothing. The
     * overload without an identity acts as the tool identity, i.e. as an AI write.
     */
    public void setKind(
            String id, String kind, WriterIdentity identity, de.mhus.vance.shared.permission.WriteActor actor) {
        DocumentDocument doc = enforceWriteById(id, de.mhus.vance.shared.permission.Action.WRITE, actor);
        if (doc == null) return;
        Update update = new Update().set("kind", kind);
        if (!kind.equals(doc.getKind())) {
            update.set(
                    "reviewState",
                    DocumentReviewPolicy.afterContentChange(doc.getReviewState(), writerRoleOf(identity)));
        }
        mongoTemplate.updateFirst(Query.query(Criteria.where("_id").is(id)), update, DocumentDocument.class);
    }

    /**
     * Removes the document and its storage blob (soft-delete on storage).
     * No-op if the id is unknown. The <b>hard</b> delete path — the row is
     * gone. For the recoverable LLM-tool delete use {@link #trash}.
     * Actor-carrying convenience (TOOL identity) — enforces {@code DELETE} (F1).
     */
    public void delete(String id, de.mhus.vance.shared.permission.WriteActor actor) {
        delete(id, TOOL_IDENTITY, actor);
    }

    /** Actor-carrying delete funnel — enforces {@code DELETE} at the source (F1). */
    public void delete(String id, WriterIdentity identity, de.mhus.vance.shared.permission.WriteActor actor) {
        repository.findById(id).ifPresent(doc -> {
            enforceWrite(
                    doc.getTenantId(),
                    doc.getProjectId(),
                    doc.getPath(),
                    de.mhus.vance.shared.permission.Action.DELETE,
                    actor);
            enforcePrivilegedAdmin(doc, actor);
            requireWriteAllowed(doc, identity);
            String sid = doc.getStorageId();
            if (sid != null) {
                try {
                    storageService.delete(sid);
                } catch (Exception e) {
                    log.warn("Failed to delete storage blob for document id='{}' storageId='{}'", id, sid, e);
                }
            }
            repository.delete(doc);
            // Wipe the version history along with the live row — keeps
            // archive entries (and their exclusively owned storage blobs)
            // from outliving the document they belong to.
            try {
                archiveService.deleteAllForLineage(doc.getTenantId(), doc.getProjectId(), doc.getLineageId());
            } catch (Exception e) {
                log.warn(
                        "Failed to delete archive entries for document id='{}' lineageId='{}'",
                        id,
                        doc.getLineageId(),
                        e);
            }
            log.info("Deleted document id='{}' path='{}'", id, doc.getPath());
            publishDeleted(doc, identity);
        });
    }

    /** Trash-folder convention: every project has a virtual
     *  {@code _vance/trash/} folder that holds soft-deleted documents.
     *  Names there always carry a UUID prefix so collisions with
     *  active documents (or earlier trash entries with the same
     *  basename) are impossible. Lives <em>under</em> {@code _vance/}
     *  so it inherits the system-folder protection (writes are
     *  reserved), stays out of every default listing, and is excluded
     *  from both the cache-coherence and live event buses (see
     *  {@link #isEventPublishable} / {@link #LIVE_EVENT_EXCLUDE_PREFIXES}).
     *  The trash lifecycle (trash / restore / purge) authorizes against
     *  the document's <em>visible</em> path (original or restore target),
     *  not this reserved trash path, so it stays usable without ADMIN. */
    public static final String TRASH_FOLDER_PREFIX = "_vance/trash/";

    /** The same folder without the trailing slash — see {@link #isNotADestination}. */
    private static final String TRASH_FOLDER = TRASH_FOLDER_PREFIX.substring(0, TRASH_FOLDER_PREFIX.length() - 1);

    /** Default folder for user-content documents. Search / list tools
     *  scope to this prefix by default so trash, kit manifests
     *  ({@code _vance/}), chat attachments ({@code _chatbox/}),
     *  Slartibartfast scratch ({@code _slart/}) and similar
     *  system-managed paths stay out of the LLM's noise. Callers can
     *  override by passing an explicit {@code pathPrefix} (including
     *  an empty string to search project-wide).
     *
     *  <p>Creation tools without an explicit path land here too —
     *  otherwise a freshly created doc would be invisible to the same
     *  default search the LLM uses to find it again. */
    public static final String DOCUMENTS_FOLDER_PREFIX = "documents/";

    /** Header key used by {@link #trash(String)} to remember where a
     *  trashed document lived before, so {@link #restore} can put it
     *  back without the caller having to track that separately. */
    public static final String TRASH_ORIGINAL_PATH_HEADER = "_trash-original-path";

    /**
     * Soft-delete a document by moving it into the project's trash
     * folder ({@code _vance/trash/}). The document keeps its
     * id, body and metadata; only {@link DocumentDocument#getPath()}
     * and {@link DocumentDocument#getName()} change. The original
     * path is recorded in the document's header map under
     * {@link #TRASH_ORIGINAL_PATH_HEADER} so {@link #restore} can
     * find it.
     *
     * <p>Trashing an already-trashed document is a no-op (returns the
     * existing trash entry unchanged); the trash path is collision-
     * free by construction (UUID prefix), so a second trash would
     * just rewrite the same row.
     *
     * @return the document at its new trash path.
     * @throws IllegalArgumentException if the id is unknown.
     */
    /** Actor-carrying convenience trash (TOOL identity) — enforces {@code DELETE} at the source (F1). */
    public DocumentDocument trash(String id, de.mhus.vance.shared.permission.WriteActor actor) {
        return trash(id, TOOL_IDENTITY, actor);
    }

    /** Actor-carrying trash funnel — enforces {@code DELETE} at the source (F1). */
    public DocumentDocument trash(
            String id, WriterIdentity identity, de.mhus.vance.shared.permission.WriteActor actor) {
        DocumentDocument doc = repository
                .findById(id)
                .orElseThrow(() -> new IllegalArgumentException("Unknown document id='" + id + "'"));
        enforceWrite(
                doc.getTenantId(),
                doc.getProjectId(),
                doc.getPath(),
                de.mhus.vance.shared.permission.Action.DELETE,
                actor);
        enforcePrivilegedAdmin(doc, actor);
        requireWriteAllowed(doc, identity);
        if (isTrash(doc.getPath())) {
            log.debug("Document id='{}' is already in trash at path='{}'", id, doc.getPath());
            return doc;
        }
        String originalPath = doc.getPath();
        String basename = extractName(originalPath);
        String uuid = java.util.UUID.randomUUID().toString();
        String trashPath = TRASH_FOLDER_PREFIX + uuid + "_" + basename;

        // Remember the original path so restore() can reconstruct.
        // headers is a LinkedHashMap by Lombok default; mutate in
        // place is fine — applyHeader doesn't run for path-only
        // updates.
        java.util.Map<String, String> headers = doc.getHeaders();
        if (headers == null) {
            headers = new java.util.LinkedHashMap<>();
            doc.setHeaders(headers);
        }
        headers.put(TRASH_ORIGINAL_PATH_HEADER, originalPath);

        doc.setPath(trashPath);
        doc.setName(extractName(trashPath));
        // A trash moves the document out of the live namespace; the row
        // stays in Mongo until retention sweeps it. Stamping updatedAt here
        // means a backup snapshot taken right after the trash still
        // carries the correct mtime on the (now non-active) row — the
        // listing endpoint filters trash out, but the row's identity is
        // preserved for restore and archive lookups.
        markChanged(doc);
        DocumentDocument saved = repository.save(doc);
        log.info("Trashed document id='{}' from path='{}' to '{}'", id, originalPath, trashPath);
        // Cache-coherence: a trash makes the document disappear from its
        // original location, so listeners that key on the original path
        // (e.g. UrsaHookDocumentListener) need a Deleted event for it.
        // We synthesise one with the original path; the trash row itself
        // lives under _vance/trash/… and is filtered out by isEventPublishable.
        publishDeleted(originalPath, doc.getTenantId(), doc.getProjectId(), saved.getId(), identity);
        return saved;
    }

    /**
     * Restore a trashed document. When {@code newPath} is
     * {@code null}, restoration uses the
     * {@link #TRASH_ORIGINAL_PATH_HEADER} value the trash step
     * recorded; pass an explicit path to override.
     *
     * <p>If the destination path is occupied (the original location
     * has been re-used since the trash), the call throws
     * {@link DocumentAlreadyExistsException}; the caller can pick a
     * different path and retry.
     *
     * @return the restored document.
     * @throws IllegalArgumentException when the id is unknown or when
     *         the document isn't in the trash folder.
     */
    /** Actor-carrying restore — enforces {@code WRITE} at the restored path (F1). */
    public DocumentDocument restore(
            String id, @Nullable String newPath, de.mhus.vance.shared.permission.WriteActor actor) {
        DocumentDocument doc = repository
                .findById(id)
                .orElseThrow(() -> new IllegalArgumentException("Unknown document id='" + id + "'"));
        if (!isTrash(doc.getPath())) {
            throw new IllegalArgumentException(
                    "Document id='" + id + "' is not in the trash folder (path='" + doc.getPath() + "')");
        }
        java.util.Map<String, String> headers = doc.getHeaders();
        String original = headers != null ? headers.get(TRASH_ORIGINAL_PATH_HEADER) : null;
        String target = newPath != null && !newPath.isBlank()
                ? normalizePath(newPath)
                : (original != null ? normalizePath(original) : null);
        if (target == null) {
            throw new IllegalArgumentException(
                    "Cannot restore: no original path recorded and no newPath given for id='" + id + "'");
        }
        enforceWrite(
                doc.getTenantId(), doc.getProjectId(), target, de.mhus.vance.shared.permission.Action.WRITE, actor);
        enforcePrivilegedAdmin(doc, target, actor);
        enforceExecutionIdentity(doc, target, actor, null);
        if (repository.existsByTenantIdAndProjectIdAndPath(doc.getTenantId(), doc.getProjectId(), target)) {
            throw new DocumentAlreadyExistsException("Cannot restore to '" + target
                    + "' — a document already lives there. " + "Pass a different newPath.");
        }
        doc.setPath(target);
        doc.setName(extractName(target));
        if (headers != null) headers.remove(TRASH_ORIGINAL_PATH_HEADER);
        // A restore makes the document live again at a new path. Stamp
        // updatedAt so the next backup picks it up under the new path with
        // the correct mtime — otherwise the row keeps the pre-trash
        // timestamp (which is what the migration backfilled), which would
        // read as a recent change even though the document was just brought
        // back from the dead.
        markChanged(doc);
        DocumentDocument saved = repository.save(doc);
        log.info("Restored document id='{}' from trash to path='{}'", id, target);
        // Mirror trash: a restore is an Upserted at the restored path so
        // listeners can pick the document back into their caches.
        return publishUpserted(saved);
    }

    private String readArchiveText(DocumentArchiveDocument archive) {
        try (InputStream in = archiveService.loadContent(archive)) {
            return new String(in.readAllBytes(), StandardCharsets.UTF_8);
        } catch (IOException e) {
            throw new IllegalStateException("Failed to read archive id='" + archive.getId() + "'", e);
        }
    }

    /**
     * Drop the recorded pre-trash path once a document is live again. Leaving it
     * would keep claiming the document is trashed from a place it no longer is
     * trashed from; {@link #restore} removes it the same way.
     */
    private static void clearTrashOrigin(DocumentDocument doc) {
        java.util.Map<String, String> headers = doc.getHeaders();
        if (headers != null) headers.remove(TRASH_ORIGINAL_PATH_HEADER);
    }

    /** {@code true} when the path lives under the project's trash
     *  folder. Useful for filtering trash out of regular listings. */
    public static boolean isTrash(@Nullable String path) {
        return path != null && path.startsWith(TRASH_FOLDER_PREFIX);
    }

    // ──────────────────── storage breakdown / cleanup support ────────────────────

    /**
     * One page of trash documents in a scope ({@code projectId == null} =
     * tenant-wide), ordered by {@code _id}. The cursor is the {@code _id} of
     * the last row of the previous page — unique across the tenant, unlike
     * the trash path, which repeats per project.
     */
    public List<DocumentDocument> listTrashPage(
            String tenantId, @Nullable String projectId, @Nullable String afterId, int limit) {
        Query q = scopeQuery(tenantId, projectId)
                .addCriteria(Criteria.where("path").regex("^" + java.util.regex.Pattern.quote(TRASH_FOLDER_PREFIX)))
                .with(Sort.by("_id"))
                .limit(limit);
        if (afterId != null) {
            q.addCriteria(Criteria.where("_id").gt(new org.bson.types.ObjectId(afterId)));
        }
        return mongoTemplate.find(q, DocumentDocument.class);
    }

    /** {@code size} sum and count of the trash documents in a scope. */
    public SizeTotals sumTrash(String tenantId, @Nullable String projectId) {
        return sumSizes(scopeCriteria(tenantId, projectId)
                .and("path")
                .regex("^" + java.util.regex.Pattern.quote(TRASH_FOLDER_PREFIX)));
    }

    /**
     * {@code size} sum and count of the live working set in a scope — every
     * active document outside the trash folder.
     */
    public SizeTotals sumLive(String tenantId, @Nullable String projectId) {
        return sumSizes(scopeCriteria(tenantId, projectId)
                .and("path")
                .not()
                .regex("^" + java.util.regex.Pattern.quote(TRASH_FOLDER_PREFIX)));
    }

    private SizeTotals sumSizes(Criteria match) {
        var agg = org.springframework.data.mongodb.core.aggregation.Aggregation.newAggregation(
                org.springframework.data.mongodb.core.aggregation.Aggregation.match(match),
                org.springframework.data.mongodb.core.aggregation.Aggregation.group()
                        .sum("size")
                        .as("bytes")
                        .count()
                        .as("count"));
        org.bson.Document row = mongoTemplate
                .aggregate(agg, DocumentDocument.class, org.bson.Document.class)
                .getUniqueMappedResult();
        if (row == null) return SizeTotals.EMPTY;
        return new SizeTotals(
                ((Number) row.getOrDefault("bytes", 0L)).longValue(),
                ((Number) row.getOrDefault("count", 0L)).longValue());
    }

    private static Criteria scopeCriteria(String tenantId, @Nullable String projectId) {
        Criteria c = Criteria.where("tenantId").is(tenantId).and("status").is(DocumentStatus.ACTIVE);
        if (projectId != null && !projectId.isBlank()) {
            c = c.and("projectId").is(projectId);
        }
        return c;
    }

    private static Query scopeQuery(String tenantId, @Nullable String projectId) {
        return new Query(scopeCriteria(tenantId, projectId));
    }

    /** {@code true} when the path lives under the default
     *  user-documents folder ({@link #DOCUMENTS_FOLDER_PREFIX}). */
    public static boolean isInDocuments(@Nullable String path) {
        return path != null && path.startsWith(DOCUMENTS_FOLDER_PREFIX);
    }

    /** Magic value the search / list tools accept on
     *  {@code pathPrefix} to opt out of the default
     *  {@link #DOCUMENTS_FOLDER_PREFIX} scope and search project-wide
     *  (trash + system folders included). Cleaner LLM ergonomics than
     *  "pass an empty string" — the trim-on-read in
     *  {@code paramString} already collapses blank input to {@code null},
     *  so we couldn't tell "empty" from "missing" anyway. */
    public static final String SCOPE_ALL = "*";

    /**
     * Resolves a tool-supplied {@code pathPrefix} argument against the
     * documents-folder default. Returns the prefix actually used as a
     * filter:
     *
     * <ul>
     *   <li>{@code null} or blank → {@link #DOCUMENTS_FOLDER_PREFIX}
     *       (default scope; trash + system folders fall out).</li>
     *   <li>{@link #SCOPE_ALL} ({@code "*"}) → empty string (explicit
     *       project-wide search, no filter).</li>
     *   <li>any other value → that value verbatim.</li>
     * </ul>
     *
     * <p>Search / list tools call this on every invocation so the
     * default lives in one place rather than copied across each
     * {@code if (pathPrefix == null) pathPrefix = "documents/"}.
     */
    public static String resolveScope(@Nullable String pathPrefix) {
        if (pathPrefix == null || pathPrefix.isBlank()) return DOCUMENTS_FOLDER_PREFIX;
        if (SCOPE_ALL.equals(pathPrefix.trim())) return "";
        return pathPrefix;
    }

    /**
     * Lists the virtual folders inside a project — derived from the
     * {@code path} field of all active documents.
     *
     * @param parentPath optional prefix filter; {@code null} or empty returns
     *                   all folders at every depth
     */
    public List<FolderInfo> extractFolders(String tenantId, String projectId, @Nullable String parentPath) {
        String normalizedParent = parentPath == null || parentPath.isBlank() ? null : parentPath.replaceAll("/+$", "");

        // Project-distinct paths only — never load full documents (no
        // inlineText, no storage blob lookup) just to derive the folder
        // tree. Mirrors {@link #listFolders} but keeps per-folder counts.
        Query query = new Query(Criteria.where("tenantId")
                .is(tenantId)
                .and("projectId")
                .is(projectId)
                .and("status")
                .is(DocumentStatus.ACTIVE));
        List<String> paths = mongoTemplate.findDistinct(query, "path", DocumentDocument.class, String.class);
        Map<String, FolderStats> folders = new HashMap<>();
        for (String path : paths) {
            for (String folder : foldersOfPath(path)) {
                if (normalizedParent != null
                        && !folder.equals(normalizedParent)
                        && !folder.startsWith(normalizedParent + "/")) {
                    continue;
                }
                folders.computeIfAbsent(folder, k -> new FolderStats()).documentCount++;
            }
        }
        for (Map.Entry<String, FolderStats> entry : folders.entrySet()) {
            String folder = entry.getKey();
            int subs = 0;
            for (String candidate : folders.keySet()) {
                if (candidate.equals(folder)) continue;
                if (!candidate.startsWith(folder + "/")) continue;
                if (candidate.substring(folder.length() + 1).indexOf('/') >= 0) continue;
                subs++;
            }
            entry.getValue().subfolderCount = subs;
        }

        List<FolderInfo> result = new ArrayList<>(folders.size());
        for (Map.Entry<String, FolderStats> entry : folders.entrySet()) {
            String folder = entry.getKey();
            int slash = folder.lastIndexOf('/');
            String name = slash < 0 ? folder : folder.substring(slash + 1);
            String parent = slash < 0 ? null : folder.substring(0, slash);
            result.add(new FolderInfo(
                    folder, name, parent, entry.getValue().documentCount, entry.getValue().subfolderCount));
        }
        result.sort(Comparator.comparing(FolderInfo::path));
        return result;
    }

    /**
     * Parse the front matter of {@code doc.inlineText} and mirror the result
     * onto the entity's {@code kind} / {@code headers} fields. The mime-type
     * picks the {@link HeaderStrategy} (markdown front-matter, YAML
     * multi-document stream, JSON {@code $meta} object); unsupported
     * mime-types and unparsable bodies clear the projection.
     *
     * <p>Truth lives in {@code inlineText}; this method rebuilds the index
     * on every save and is never written back from.
     */
    private void applyHeader(DocumentDocument doc) {
        // An age-encrypted body is opaque ciphertext: it cannot declare a
        // kind or headers, and the armor lines must never be read as front
        // matter. The mime type is the carrier instead — every save
        // re-asserts the kind, so even an uploaded .age without an explicit
        // kind gets typed on its first write instead of losing it to the
        // "unparsable body" branch below.
        if (AgeDocumentKind.isAgeEncrypted(doc.getKind(), doc.getMimeType())) {
            doc.setKind(AgeDocumentKind.KIND);
            doc.setHeaders(new java.util.LinkedHashMap<>());
            return;
        }
        Optional<DocumentHeader> parsed;
        if (doc.getStorageId() != null) {
            try (InputStream in = loadContent(doc)) {
                parsed = headerParser.parseStream(doc.getMimeType(), in);
            } catch (IOException e) {
                log.warn(
                        "Failed to stream document for header parsing id='{}' path='{}': {}",
                        doc.getId(),
                        doc.getPath(),
                        e.toString());
                parsed = Optional.empty();
            }
        } else {
            parsed = Optional.empty();
        }

        if (parsed.isEmpty()) {
            doc.setKind(null);
            doc.setHeaders(new java.util.LinkedHashMap<>());
            return;
        }
        DocumentHeader header = parsed.get();
        doc.setKind(header.getKind());
        doc.setHeaders(new java.util.LinkedHashMap<>(header.getValues()));
        applySystemTags(doc);
    }

    /**
     * Refuse non-armored content for an age-encrypted document — the one
     * server-side invariant of the age feature, and no crypto at all: a
     * shape check on the first line. {@code kind: age} documents always
     * contain armored ciphertext, so every reader (Web-UI, foot, external
     * age CLI through webdav) can trust the body without a key round-trip,
     * and the classic data-loss path — plaintext saved over
     * {@code secret.md.age} — fails with a named error instead of
     * silently destroying the ciphertext.
     */
    private static void requireAgeArmorIfEncrypted(DocumentDocument doc, String content) {
        if (AgeDocumentKind.isAgeEncrypted(doc.getKind(), doc.getMimeType())
                && !AgeDocumentKind.looksArmored(content)) {
            throw new AgeContentException(doc.getPath());
        }
    }

    /** Byte-array variant of {@link #requireAgeArmorIfEncrypted}. */
    private static void requireAgeArmorIfEncrypted(DocumentDocument doc, byte[] bytes) {
        if (AgeDocumentKind.isAgeEncrypted(doc.getKind(), doc.getMimeType()) && !AgeDocumentKind.looksArmored(bytes)) {
            throw new AgeContentException(doc.getPath());
        }
    }

    /**
     * Stream variant of the armor guard for {@link #create}: peek the
     * first line (bounded, byte-wise) and return a stream that replays the
     * consumed prefix — large uploads are never fully buffered for this
     * check.
     */
    private static InputStream requireAgeArmoredStream(String path, InputStream content) {
        ByteArrayOutputStream firstLine = new ByteArrayOutputStream();
        int b;
        try {
            while (firstLine.size() < 128 && (b = content.read()) != -1) {
                firstLine.write(b);
                if (b == '\n') break;
            }
        } catch (IOException e) {
            throw new IllegalStateException("Failed to read armored content header for '" + path + "'", e);
        }
        if (!AgeDocumentKind.looksArmored(firstLine.toByteArray())) {
            throw new AgeContentException(path);
        }
        return new SequenceInputStream(new ByteArrayInputStream(firstLine.toByteArray()), content);
    }

    /**
     * Merge system-derived tags into {@code doc.tags} so that the
     * picker list, search, and tag-based queries can identify
     * special documents without parsing the body. User-set tags are
     * preserved; only missing system tags are appended.
     *
     * <p>For now this covers {@code kind: application} documents
     * (like a folder's {@code _app.yaml}) — they get an
     * {@code application} tag and a second tag carrying the {@code app}
     * type (e.g. {@code kanban}, {@code calendar}). Other kinds may
     * follow the same pattern; this method is the single hook.
     */
    private static void applySystemTags(DocumentDocument doc) {
        String kind = doc.getKind();
        if (kind == null || kind.isBlank()) return;
        List<String> tags = doc.getTags();
        if (tags == null) {
            tags = new ArrayList<>();
            doc.setTags(tags);
        }
        if ("application".equals(kind)) {
            addTagIfMissing(tags, "application");
            String app = doc.getHeaders() == null ? null : doc.getHeaders().get("app");
            if (app != null && !app.isBlank()) {
                addTagIfMissing(tags, app.trim());
            }
        }
    }

    private static void addTagIfMissing(List<String> tags, String value) {
        for (String existing : tags) {
            if (value.equals(existing)) return;
        }
        tags.add(value);
    }

    /**
     * Stamp {@code updatedAt} on a document that is about to be written
     * because of a user-/agent-initiated change. Called from every write
     * path whose semantics are "the user changed something meaningful" —
     * create, replaceContent, update (incl. move/rename and metadata edits),
     * trash, restore, setLockedFor. Deliberately <b>not</b> called from
     * bookkeeping writes ({@code writeSummary}, RAG {@code markRagClean},
     * archive pointer updates): those run on the same row without a user
     * action and would otherwise inflate "zuletzt geändert" without cause.
     *
     * <p>The clock comes from the injected {@link #clock} field, defaulting to
     * {@link Clock#systemUTC()} — test-only pin via {@code ReflectionTestUtils}.
     */
    private void markChanged(DocumentDocument doc) {
        doc.setUpdatedAt(clock == null ? Instant.now() : clock.instant());
    }

    private static String normalizePath(String path) {
        if (path == null) throw new IllegalArgumentException("path must not be null");
        String trimmed = path.trim();
        if (trimmed.isEmpty()) throw new IllegalArgumentException("path must not be blank");
        while (trimmed.startsWith("/")) trimmed = trimmed.substring(1);
        while (trimmed.endsWith("/")) trimmed = trimmed.substring(0, trimmed.length() - 1);
        if (trimmed.isEmpty()) throw new IllegalArgumentException("path must not be blank");
        return trimmed;
    }

    private static String extractName(String path) {
        int slash = path.lastIndexOf('/');
        return slash < 0 ? path : path.substring(slash + 1);
    }

    /**
     * Mime-types the server treats as inline-eligible plain text —
     * if the payload also fits the {@code inline-threshold}, it goes
     * into {@code inlineText} rather than the storage blob layer.
     *
     * <p>Any {@code text/*} type qualifies automatically. The
     * additional whitelist here covers code / config formats whose
     * IANA / browser-default mime-type is {@code application/...}
     * but which are conceptually text — JavaScript, JSON, YAML,
     * Python, Shell, R, SQL, XML, etc. Keeps source / config files
     * editable in the inline-text web UI.
     */
    private static final java.util.Set<String> CODE_MIME_WHITELIST = java.util.Set.of(
            // Doc / config
            "application/json",
            "application/yaml",
            "application/x-yaml",
            "application/xml",
            // Scripts / source
            "application/javascript",
            "application/x-javascript",
            "application/typescript",
            "application/x-typescript",
            "application/x-python",
            "application/x-sh",
            "application/x-bash",
            "application/x-shellscript",
            "application/x-r",
            "application/sql",
            "application/x-java-source",
            "application/xhtml+xml");

    /**
     * Whether a freshly-created document with {@code mimeType} should
     * default to {@code autoSummary = true}. Conservative v1 list:
     * {@code text/markdown} and {@code text/plain} only. PDF, images
     * and code formats stay out — users can flip the flag manually if
     * they want.
     */
    private static boolean isAutoSummaryEligible(@Nullable String mimeType) {
        if (mimeType == null) return false;
        String mt = mimeType.toLowerCase().trim();
        int semi = mt.indexOf(';');
        if (semi >= 0) mt = mt.substring(0, semi).trim();
        return "text/markdown".equals(mt) || "text/plain".equals(mt);
    }

    public static boolean isTextual(@Nullable String mimeType) {
        if (mimeType == null) return false;
        String mt = mimeType.toLowerCase().trim();
        // Strip any "; charset=…" suffix browsers / clients sometimes
        // tack onto upload form-data.
        int semi = mt.indexOf(';');
        if (semi >= 0) mt = mt.substring(0, semi).trim();
        if (mt.startsWith("text/")) return true;
        return CODE_MIME_WHITELIST.contains(mt);
    }

    /** All ancestor folder paths of {@code path} (exclusive of the file itself). */
    private static List<String> foldersOfPath(String path) {
        List<String> folders = new ArrayList<>();
        String[] parts = path.split("/");
        StringBuilder current = new StringBuilder();
        for (int i = 0; i < parts.length - 1; i++) {
            if (i > 0) current.append('/');
            current.append(parts[i]);
            folders.add(current.toString());
        }
        return folders;
    }

    private static final class FolderStats {
        int documentCount;
        int subfolderCount;
    }

    // ────────────────────────────────────────────────────────────────────
    // Orphan-cleanup support — read-only batch queries used by
    // StorageOrphanCleanupService. Both methods project a single field
    // so the response stays at O(batchSize) regardless of document size.
    // ────────────────────────────────────────────────────────────────────

    /**
     * Of the given {@code storageIds}, returns the subset that at least one
     * live document still references. The complement is "no document points
     * to this storage" — the cleanup-sweep then asks the archive side too
     * before declaring the blob an orphan.
     */
    public java.util.Set<String> findReferencedStorageIds(java.util.Collection<String> storageIds) {
        if (storageIds == null || storageIds.isEmpty()) return java.util.Set.of();
        Query q = new Query(Criteria.where("storageId").in(storageIds));
        q.fields().include("storageId");
        java.util.Set<String> found = new java.util.HashSet<>();
        for (DocumentDocument d : mongoTemplate.find(q, DocumentDocument.class)) {
            if (d.getStorageId() != null) found.add(d.getStorageId());
        }
        return found;
    }

    /**
     * Of the given {@code lineageIds}, returns the subset for which at least
     * one live document still exists. The complement is "no live document
     * left in this lineage" — those lineage's archives are orphans that the
     * cleanup-sweep should remove.
     */
    public java.util.Set<String> findLineageIdsWithLiveDocument(java.util.Collection<String> lineageIds) {
        if (lineageIds == null || lineageIds.isEmpty()) return java.util.Set.of();
        Query q = new Query(Criteria.where("lineageId").in(lineageIds));
        q.fields().include("lineageId");
        java.util.Set<String> found = new java.util.HashSet<>();
        for (DocumentDocument d : mongoTemplate.find(q, DocumentDocument.class)) {
            if (d.getLineageId() != null) found.add(d.getLineageId());
        }
        return found;
    }

    /**
     * Raised when a store would replace an age document's armored
     * ciphertext with a non-armored body — the plaintext would sit in the
     * database unencrypted and no client could ever decrypt the document
     * again. Extends {@link IllegalArgumentException} so the existing
     * REST (400) and webdav (400) surfaces map it without new plumbing.
     */
    public static class AgeContentException extends IllegalArgumentException {
        public AgeContentException(String path) {
            super("Document '" + path + "' is age-encrypted but the new content is not "
                    + "armored ciphertext — expected first line '"
                    + AgeDocumentKind.ARMOR_BEGIN + "'. Refusing to store the body "
                    + "unencrypted.");
        }
    }

    public static class DocumentAlreadyExistsException extends RuntimeException {
        public DocumentAlreadyExistsException(String message) {
            super(message);
        }
    }

    /**
     * Raised when a write is rejected by the soft document-lock — the
     * incoming {@link WriterIdentity}'s mapped role is in the document's
     * {@code lockedFor} set. Carries both the rejected role and the full
     * set so callers (tool-error adapter, REST 409 mapper, Kit-Apply
     * skip-log) can render a precise message without re-loading the doc.
     *
     * <p>Soft lock: this is not an authorisation failure. Membership /
     * role permits the write; the user / kit author has merely asked for
     * a stop-sign against accidental overwrites. The remedy is
     * {@code doc_lock_remove} or the UI properties panel — see
     * {@code planning/document-lock-level.md}.
     */
    public static class DocumentLockedException extends RuntimeException {
        private final de.mhus.vance.api.documents.WriterRole blockedRole;
        private final java.util.Set<de.mhus.vance.api.documents.WriterRole> lockedFor;

        public DocumentLockedException(
                de.mhus.vance.api.documents.WriterRole blockedRole,
                java.util.Set<de.mhus.vance.api.documents.WriterRole> lockedFor) {
            super("Document is locked against " + blockedRole + " writes (lockedFor=" + lockedFor + ")");
            this.blockedRole = blockedRole;
            this.lockedFor = java.util.EnumSet.copyOf(lockedFor);
        }

        public de.mhus.vance.api.documents.WriterRole getBlockedRole() {
            return blockedRole;
        }

        public java.util.Set<de.mhus.vance.api.documents.WriterRole> getLockedFor() {
            return java.util.Collections.unmodifiableSet(lockedFor);
        }
    }

    // ──────────────────── Event-bus publishing ────────────────────
    //
    // Fired right after a successful Mongo write (and the storage-side
    // effects that go with it) so downstream caches — ServerToolRegistry,
    // UrsaScheduler, UrsaHook, … — can refresh themselves through a
    // {@code DocumentChangedEvent} listener instead of the Admin-Service
    // having to know which subsystem cares. See
    // {@code planning/archive/document-change-events.md}.
    //
    // Publish failures are swallowed: Mongo is the source of truth. A
    // broken listener (or a missing publisher in a test context) must not
    // unwind the write the user already saw succeed.

    /**
     * Folder prefix every config-document path begins with. Only writes
     * under this prefix matter for cache-coherence — user documents
     * ({@code documents/...}), chat attachments ({@code _chatbox/...})
     * and Slartibartfast scratch ({@code _slart/...}) never feed any
     * in-memory registry. Trash ({@value #TRASH_FOLDER_PREFIX}) now lives
     * under {@code _vance/} too, so it matches this include prefix and must
     * be excluded explicitly in {@link #isEventPublishable}. Keeping the
     * event bus to just config writes makes downstream listeners trivially
     * cheap (their first line is a {@code startsWith}).
     */
    static final String EVENT_PUBLISH_INCLUDE_PREFIX = "_vance/";

    /**
     * Sub-prefix of {@link #EVENT_PUBLISH_INCLUDE_PREFIX} that holds
     * ephemeral run logs (scheduler ticks, UrsaEvent trigger replays).
     * Excluded from the event bus because the volume is high and no
     * cache reads from these paths.
     */
    static final String EVENT_PUBLISH_EXCLUDE_LOGS_PREFIX = "_vance/logs/";

    /**
     * Path prefixes that never fan out as {@link DocumentLiveChangedEvent}.
     * Higher volume than the narrow cache event and zero user-facing
     * subscribers expected on these paths. Anything not on this list IS
     * eligible — including {@code documents/...} and {@code _vance/...}.
     */
    static final java.util.List<String> LIVE_EVENT_EXCLUDE_PREFIXES =
            java.util.List.of(EVENT_PUBLISH_EXCLUDE_LOGS_PREFIX, TRASH_FOLDER_PREFIX, "_slart/", "_chatbox/");

    /**
     * Decides whether a document path should fan out as a
     * {@link DocumentChangedEvent}. Visible for tests.
     */
    static boolean isEventPublishable(@Nullable String path) {
        if (path == null) return false;
        if (!path.startsWith(EVENT_PUBLISH_INCLUDE_PREFIX)) return false;
        if (path.startsWith(EVENT_PUBLISH_EXCLUDE_LOGS_PREFIX)) return false;
        // Trash lives under _vance/ but is transient bookkeeping, not config —
        // keep it off the cache-coherence bus (no registry reads trash paths).
        return !path.startsWith(TRASH_FOLDER_PREFIX);
    }

    /**
     * Decides whether a path should fan out as a
     * {@link DocumentLiveChangedEvent} (live-WS push). Wider than
     * {@link #isEventPublishable}: includes everything not on the
     * {@link #LIVE_EVENT_EXCLUDE_PREFIXES} noise list. Visible for tests.
     */
    static boolean isLiveEventPublishable(@Nullable String path) {
        if (path == null) return false;
        for (String prefix : LIVE_EVENT_EXCLUDE_PREFIXES) {
            if (path.startsWith(prefix)) return false;
        }
        return true;
    }

    /**
     * Sentinel editor identity attached to writes that originate
     * server-side — LLM-invoked tools, scripts, Slartibartfast,
     * schedulers, kit installers, restore-from-trash. Distinct from any
     * real client editorId (those are random UUIDs from the WS handshake),
     * so the live-broadcast layer never accidentally suppresses a
     * legitimate viewer, while logs and the wire-payload stay informative
     * about the origin of the write.
     */
    public static final String EDITOR_ID_TOOL = "_tool";

    /**
     * Identity of the writer attached to a document mutation — propagated
     * through {@link DocumentLiveChangedEvent} into the live-broadcast
     * wire payload, so subscribers can render an "⏺ Bob" awareness
     * badge after a silent merge. All three fields are nullable; the
     * REST controller fills them from the request's JWT + the
     * {@code X-Editor-Id} header. Tool / script / scheduler paths use
     * {@link #TOOL_IDENTITY}.
     */
    public record WriterIdentity(
            @Nullable String editorId,
            @Nullable String userId,
            @Nullable String displayName) {
        public static WriterIdentity of(
                @Nullable String editorId, @Nullable String userId, @Nullable String displayName) {
            return new WriterIdentity(editorId, userId, displayName);
        }
    }

    /**
     * Identity placeholder for writes that don't come from a real
     * editor — LLM tools, scripts, schedulers, kit installers. The
     * {@code editorId} carries the {@link #EDITOR_ID_TOOL} sentinel;
     * {@code userId}/{@code displayName} are left {@code null} so the
     * client-side badge doesn't render a misleading user name.
     */
    public static final WriterIdentity TOOL_IDENTITY = WriterIdentity.of(EDITOR_ID_TOOL, null, null);

    /**
     * Sentinel editorId used by the Kit-Apply path. Mapped to
     * {@link de.mhus.vance.api.documents.WriterRole#KIT} for the
     * soft-lock check, so a document whose {@code lockedFor} contains
     * {@code KIT} skips Kit-Apply content overwrites while still
     * allowing manual user writes (User-Fork scenario).
     */
    public static final String EDITOR_ID_KIT = "_kit";

    /** Identity placeholder for {@code KitApplyService} content writes. */
    public static final WriterIdentity KIT_IDENTITY = WriterIdentity.of(EDITOR_ID_KIT, null, null);

    /**
     * Map a {@link WriterIdentity} onto the soft-lock writer role.
     *
     * <ul>
     *   <li>{@link #EDITOR_ID_KIT} → {@link de.mhus.vance.api.documents.WriterRole#KIT}
     *   <li>{@link #EDITOR_ID_TOOL} → {@link de.mhus.vance.api.documents.WriterRole#AI}
     *   <li>{@code null} editorId (typed identity but no editorId) →
     *       {@link de.mhus.vance.api.documents.WriterRole#AI}
     *   <li>any other editorId (real client UUID) →
     *       {@link de.mhus.vance.api.documents.WriterRole#USER}
     * </ul>
     */
    public static de.mhus.vance.api.documents.WriterRole writerRoleOf(WriterIdentity identity) {
        if (identity == null) return de.mhus.vance.api.documents.WriterRole.AI;
        String eid = identity.editorId();
        if (EDITOR_ID_KIT.equals(eid)) return de.mhus.vance.api.documents.WriterRole.KIT;
        if (eid == null || EDITOR_ID_TOOL.equals(eid)) return de.mhus.vance.api.documents.WriterRole.AI;
        return de.mhus.vance.api.documents.WriterRole.USER;
    }

    /**
     * Convert a caller-supplied collection of writer roles into a stable
     * {@link java.util.EnumSet} owned by the service. Defensive copy;
     * {@code null} or empty input maps to an empty set.
     *
     * <p>No semantic rules — the three roles are independently
     * selectable. The caller decides which combination makes sense for
     * their use case. See {@code planning/document-lock-level.md}.
     */
    public static java.util.Set<de.mhus.vance.api.documents.WriterRole> normalizeLockedFor(
            java.util.@Nullable Collection<de.mhus.vance.api.documents.WriterRole> input) {
        java.util.EnumSet<de.mhus.vance.api.documents.WriterRole> out =
                java.util.EnumSet.noneOf(de.mhus.vance.api.documents.WriterRole.class);
        if (input == null || input.isEmpty()) return out;
        out.addAll(input);
        return out;
    }

    /**
     * Set the {@code lockedFor} of a document outright — caller-supplied
     * set is normalised via {@link #normalizeLockedFor}. This is the
     * single mutation point for lock state; content writes never touch
     * the field.
     *
     * @return the updated document
     * @throws IllegalArgumentException if the id is unknown
     */
    /** Actor-carrying lock set — enforces {@code WRITE} at the source (F1). */
    public DocumentDocument setLockedFor(
            String id,
            java.util.@Nullable Collection<de.mhus.vance.api.documents.WriterRole> lockedFor,
            de.mhus.vance.shared.permission.WriteActor actor) {
        DocumentDocument doc = repository
                .findById(id)
                .orElseThrow(() -> new IllegalArgumentException("Unknown document id='" + id + "'"));
        enforceWrite(
                doc.getTenantId(),
                doc.getProjectId(),
                doc.getPath(),
                de.mhus.vance.shared.permission.Action.WRITE,
                actor);
        enforcePrivilegedAdmin(doc, actor);
        java.util.Set<de.mhus.vance.api.documents.WriterRole> normalized = normalizeLockedFor(lockedFor);
        doc.setLockedFor(normalized);
        // Lock-state changes are user-initiated metadata writes — the row
        // is mutated through PATCH /lock, not as a side effect of content
        // writes, and the user who flipped the lock expects "zuletzt
        // geändert" to move forward.
        markChanged(doc);
        DocumentDocument saved = repository.save(doc);
        log.info(
                "Updated document lock tenantId='{}' projectId='{}' path='{}' id='{}' lockedFor={}",
                saved.getTenantId(),
                saved.getProjectId(),
                saved.getPath(),
                saved.getId(),
                normalized);
        // No live-broadcast: the lock change is meta, not content, and
        // the live-WS layer treats lockedFor as part of DocumentMetaDto —
        // a subsequent read by the subscriber will see the new value.
        return saved;
    }

    /**
     * Mark a document as waiting for a person's approval ({@code REVIEW_REQUESTED}).
     * Anyone with {@code WRITE} may ask, an agent included — asking decides
     * nothing. The state falls back by the usual rules when the content changes
     * afterwards: an AI write makes it {@code AI_EDITED} again.
     *
     * <p>Asking twice is harmless (the state stays). Only content that waits for a
     * person can be asked for: a document written by a person has nothing to
     * approve (marking it would lose that origin), one that is approved already
     * has been decided, and a rejected one needs new content first.
     *
     * @return the document in state {@code REVIEW_REQUESTED}
     * @throws IllegalArgumentException if the id is unknown
     * @throws IllegalStateException if the document is human-written, approved or rejected
     * @throws ReviewContentChangedException if the document changed while it was marked
     */
    public DocumentDocument requestReview(
            String id, WriterIdentity identity, de.mhus.vance.shared.permission.WriteActor actor) {
        DocumentDocument doc = repository
                .findById(id)
                .orElseThrow(() -> new IllegalArgumentException("Unknown document id='" + id + "'"));
        enforceWrite(
                doc.getTenantId(),
                doc.getProjectId(),
                doc.getPath(),
                de.mhus.vance.shared.permission.Action.WRITE,
                actor);
        enforcePrivilegedAdmin(doc, actor);
        de.mhus.vance.api.documents.ReviewState observed = doc.effectiveReviewState();
        switch (observed) {
            case APPROVED -> throw new IllegalStateException("'" + doc.getPath() + "' is already approved");
            case HUMAN ->
                throw new IllegalStateException(
                        "'" + doc.getPath() + "' was written by a person; there is nothing to approve");
            case REJECTED ->
                throw new IllegalStateException(
                        "'" + doc.getPath() + "' was rejected; change its content before asking again");
            default -> {
                // AI_EDITED, UNKNOWN and an open request may be (re)requested
            }
        }
        // Conditional on the state and the content that were read: a decision or a
        // write in between is not overwritten by this mark.
        Criteria still = Criteria.where("_id").is(id).and("storageId").is(doc.getStorageId());
        still = doc.getReviewState() == null
                ? still.and("reviewState").exists(false)
                : still.and("reviewState").is(doc.getReviewState());
        if (mongoTemplate
                        .updateFirst(
                                Query.query(still),
                                new Update()
                                        .set("reviewState", de.mhus.vance.api.documents.ReviewState.REVIEW_REQUESTED),
                                DocumentDocument.class)
                        .getMatchedCount()
                == 0) {
            throw new ReviewContentChangedException(
                    "'" + doc.getPath() + "' changed while the review was requested; try again");
        }
        doc.setReviewState(de.mhus.vance.api.documents.ReviewState.REVIEW_REQUESTED);
        return publishUpserted(doc, false, identity);
    }

    /**
     * Record a person's review decision on a document: {@code APPROVE} moves it to
     * {@code APPROVED}, {@code REJECT} to {@code REJECTED}. The decision is bound to
     * the exact content it was made on (SHA-256) and written only if the content has
     * not changed in the meantime.
     *
     * <p>Only a person decides: an identity that maps to {@code AI} or {@code KIT}
     * (no editor id, tool, script, kit) is refused. Beyond that the caller needs
     * {@code WRITE} on the document. Review is metadata — it neither moves
     * {@code updatedAt} nor counts as a content write.
     *
     * @return the document with the decision applied
     * @throws IllegalArgumentException if the id is unknown
     * @throws ReviewDeniedException if the identity is not a person
     * @throws ReviewContentChangedException if the content changed while deciding
     */
    public DocumentDocument decideReview(
            String id,
            de.mhus.vance.api.documents.ReviewDecision decision,
            @Nullable String comment,
            WriterIdentity identity,
            de.mhus.vance.shared.permission.WriteActor actor) {
        return decideReview(id, decision, comment, identity, actor, null);
    }

    /**
     * As above, for a decision that was asked about one version of the content: with
     * {@code expectedContentHash} the decision is only recorded if the document still
     * has exactly that content. The comparison and the write rest on the same read of
     * the document, so a write in between cannot slip content nobody saw into the approval.
     *
     * @throws ReviewContentChangedException if the content is not the expected one any more
     */
    public DocumentDocument decideReview(
            String id,
            de.mhus.vance.api.documents.ReviewDecision decision,
            @Nullable String comment,
            WriterIdentity identity,
            de.mhus.vance.shared.permission.WriteActor actor,
            @Nullable String expectedContentHash) {
        if (writerRoleOf(identity) != de.mhus.vance.api.documents.WriterRole.USER) {
            throw new ReviewDeniedException("only a person may approve or reject a document");
        }
        DocumentDocument doc = repository
                .findById(id)
                .orElseThrow(() -> new IllegalArgumentException("Unknown document id='" + id + "'"));
        enforceWrite(
                doc.getTenantId(),
                doc.getProjectId(),
                doc.getPath(),
                de.mhus.vance.shared.permission.Action.WRITE,
                actor);
        enforcePrivilegedAdmin(doc, actor);
        String contentHash = contentHashOf(doc);
        if (expectedContentHash != null && !expectedContentHash.equals(contentHash)) {
            throw new ReviewContentChangedException(
                    "the content of '" + doc.getPath() + "' changed since the review was requested");
        }

        de.mhus.vance.api.documents.ReviewState next = decision == de.mhus.vance.api.documents.ReviewDecision.APPROVE
                ? de.mhus.vance.api.documents.ReviewState.APPROVED
                : de.mhus.vance.api.documents.ReviewState.REJECTED;
        DocumentReview review = DocumentReview.builder()
                .by(identity.userId())
                .at(clock == null ? Instant.now() : clock.instant())
                .contentHash(contentHash)
                .comment(comment == null || comment.isBlank() ? null : comment.trim())
                .build();

        // Conditional on the blob the hash was computed from: every content write
        // replaces the storage blob, so a concurrent write makes this match nothing
        // and the decision is not recorded for content nobody looked at.
        com.mongodb.client.result.UpdateResult result = mongoTemplate.updateFirst(
                Query.query(Criteria.where("_id").is(id).and("storageId").is(doc.getStorageId())),
                new Update().set("reviewState", next).set("review", review),
                DocumentDocument.class);
        if (result.getMatchedCount() == 0) {
            throw new ReviewContentChangedException(
                    "the content of '" + doc.getPath() + "' changed while the decision was recorded");
        }
        doc.setReviewState(next);
        doc.setReview(review);
        log.info(
                "Review decision tenantId='{}' projectId='{}' path='{}' id='{}' decision={} by='{}'",
                doc.getTenantId(),
                doc.getProjectId(),
                doc.getPath(),
                id,
                decision,
                review.getBy());
        return publishUpserted(doc, false, identity);
    }

    /** SHA-256 (hex) of a document's current content. */
    public String contentHashOf(DocumentDocument doc) {
        try (InputStream in = loadContent(doc)) {
            java.security.MessageDigest digest = java.security.MessageDigest.getInstance("SHA-256");
            byte[] buffer = new byte[8192];
            int read;
            while ((read = in.read(buffer)) != -1) {
                digest.update(buffer, 0, read);
            }
            return java.util.HexFormat.of().formatHex(digest.digest());
        } catch (IOException | java.security.NoSuchAlgorithmException e) {
            throw new IllegalStateException("Failed to hash content of document id='" + doc.getId() + "'", e);
        }
    }

    /** A review decision was refused because the writer is not a person. */
    public static class ReviewDeniedException extends RuntimeException {
        public ReviewDeniedException(String message) {
            super(message);
        }
    }

    /** The content changed while a review decision was being recorded; nothing was written. */
    public static class ReviewContentChangedException extends RuntimeException {
        public ReviewContentChangedException(String message) {
            super(message);
        }
    }

    /**
     * Header key under which authors bake the soft-lock seed —
     * {@code $meta.lockedForInitial} normalised by
     * {@link DocumentHeaderParser#normalizeKey(String)} (lower-cased,
     * dots→underscores, leading {@code $} dropped).
     *
     * <p>Only read at document-create time; later writes leave this
     * untouched. See {@code planning/document-lock-level.md} §3.1.
     */
    public static final String LOCKED_FOR_INITIAL_HEADER = "lockedforinitial";

    /**
     * Front-matter header ({@code $meta.privileged}) that marks a document as
     * carrying elevated execution authority. Seeded onto
     * {@link DocumentDocument#isPrivileged()} at create-time; the Ursa loaders
     * honor a {@code runAs:} only when this is set. See
     * {@code planning/permission-system-concept.md} §4.3a.
     */
    public static final String PRIVILEGED_HEADER = "privileged";

    /**
     * Parse the {@code $meta.lockedForInitial} header value (a raw string
     * like {@code "AI"}, {@code "[AI, KIT]"}, {@code "AI,KIT"}, or
     * {@code "AI KIT"}) into a {@code Set<WriterRole>}. Unknown role
     * names are silently dropped — the field is best-effort author
     * intent, not a strict schema. Empty or blank input returns an
     * empty set.
     *
     * <p>Caller is expected to feed the result through
     * {@link #normalizeLockedFor} for the AI-auto-add rule.
     */
    public static java.util.Set<de.mhus.vance.api.documents.WriterRole> parseLockedForInitial(@Nullable String raw) {
        java.util.EnumSet<de.mhus.vance.api.documents.WriterRole> out =
                java.util.EnumSet.noneOf(de.mhus.vance.api.documents.WriterRole.class);
        if (raw == null) return out;
        String trimmed = raw.trim();
        if (trimmed.isEmpty()) return out;
        // Strip optional surrounding brackets for inline YAML list form.
        if (trimmed.startsWith("[") && trimmed.endsWith("]")) {
            trimmed = trimmed.substring(1, trimmed.length() - 1);
        }
        for (String token : trimmed.split("[,\\s]+")) {
            String t = token.trim();
            if (t.isEmpty()) continue;
            // Trim surrounding quotes that YAML inline-list emits.
            if ((t.startsWith("\"") && t.endsWith("\"")) || (t.startsWith("'") && t.endsWith("'"))) {
                t = t.substring(1, t.length() - 1);
            }
            try {
                out.add(de.mhus.vance.api.documents.WriterRole.valueOf(t.toUpperCase()));
            } catch (IllegalArgumentException ignored) {
                log.debug("Ignoring unknown WriterRole in $meta.lockedForInitial: '{}'", t);
            }
        }
        return out;
    }

    /**
     * Authorization gate at the write source (F1, "no bypass"). Enforces
     * {@code action} on the target document for the mandatory
     * {@link de.mhus.vance.shared.permission.WriteActor}: a user write gets
     * the resolver's role check (reserved {@code _vance/} paths → ADMIN), a
     * trusted server write ({@code WriteReason.SYSTEM}) is allowed while the
     * real actor stays recorded. Orthogonal to {@link #requireWriteAllowed}
     * (the soft document-lock).
     */
    private void enforceWrite(
            String tenantId,
            String projectId,
            String path,
            de.mhus.vance.shared.permission.Action action,
            de.mhus.vance.shared.permission.WriteActor actor) {
        permissionServiceProvider
                .getObject()
                .enforce(
                        actor.subject(),
                        new de.mhus.vance.shared.permission.Resource.Document(tenantId, projectId, path),
                        action,
                        actor.reason());
    }

    /**
     * Source-enforce for id-only atomic setters that don't otherwise load
     * the document. Loads the target for its authorization coordinates and
     * enforces {@code action}; returns the doc, or {@code null} if the id is
     * unknown (the caller then no-ops, preserving the setters' lenient
     * "unknown id → no-op" contract). Part of the F1 no-bypass chokepoint.
     */
    private @Nullable DocumentDocument enforceWriteById(
            String id,
            de.mhus.vance.shared.permission.Action action,
            de.mhus.vance.shared.permission.WriteActor actor) {
        DocumentDocument doc = repository.findById(id).orElse(null);
        if (doc == null) return null;
        enforceWrite(doc.getTenantId(), doc.getProjectId(), doc.getPath(), action, actor);
        enforcePrivilegedAdmin(doc, actor);
        return doc;
    }

    /**
     * Elevated-authority gate for the {@code $meta.privileged} flag (F1). A
     * privileged document carries {@code runAs} execution authority, so it is
     * admin-only in two senses: SETTING the flag (guarded at create) and
     * MODIFYING an already-privileged document both require Document
     * {@code ADMIN} — a plain WRITER must not plant or alter a runAs-carrying
     * document. Enforced on top of the ordinary write check.
     *
     * <p><b>The check runs under
     * {@link de.mhus.vance.shared.permission.WriteReason#USER}, deliberately not
     * under {@code actor.reason()}.</b> {@code WriteReason.SYSTEM} is the
     * "server code vouches for this user" channel, and {@code PermissionService}
     * short-circuits it before any resolver sees it. Every surface that writes a
     * {@code runAs}-carrying document uses exactly that channel to get past the
     * reserved-prefix rule (the scheduler / hook / event tools and their
     * controllers all build {@code WriteActor.system(subject)}), so honouring
     * the reason here would waive the one gate standing between a WRITER and
     * arbitrary {@code runAs} authority — the gate would be wirkungslos on
     * precisely the paths it exists for.
     *
     * <p>A genuinely user-less write still passes: {@code WriteActor.SYSTEM}
     * carries a SYSTEM <em>subject</em>, which {@code PermissionService} lets
     * through regardless of the reason. Bootstrap, migrations and lifecycle
     * writes are unaffected. What a SYSTEM-subject write does <em>not</em> get
     * is a free pass for content that arrived from outside — a kit tree is
     * refused its {@code privileged} header at the kit layer instead
     * ({@code KitInstaller.scanBuildTree}), because there is no calling
     * principal there to hold responsible.
     */
    private void enforcePrivilegedAdmin(DocumentDocument doc, de.mhus.vance.shared.permission.WriteActor actor) {
        enforcePrivilegedAdmin(doc, doc.getPath(), actor);
    }

    /**
     * {@link #enforcePrivilegedAdmin(DocumentDocument, de.mhus.vance.shared.permission.WriteActor)}
     * at {@code path} — the target of a move or restore, where the document
     * will live after the write.
     */
    private void enforcePrivilegedAdmin(
            DocumentDocument doc, String path, de.mhus.vance.shared.permission.WriteActor actor) {
        enforcePrivilegedAdmin(doc, doc.getProjectId(), path, actor);
    }

    /**
     * The same rule at {@code projectId}/{@code path} — for a move across
     * projects, where the document will live in a project other than the one it
     * sits in now. ADMIN is asked where the privileged document lands: the
     * source project's role says nothing about the destination.
     */
    private void enforcePrivilegedAdmin(
            DocumentDocument doc, String projectId, String path, de.mhus.vance.shared.permission.WriteActor actor) {
        if (!doc.isPrivileged()) return;
        permissionServiceProvider
                .getObject()
                .enforce(
                        actor.subject(),
                        new de.mhus.vance.shared.permission.Resource.Document(doc.getTenantId(), projectId, path),
                        de.mhus.vance.shared.permission.Action.ADMIN,
                        de.mhus.vance.shared.permission.WriteReason.USER);
    }

    /**
     * Nobody writes a document the server executes under an identity stronger
     * than their own ({@code PermissionService#mayActAs}). The identities
     * checked are the ones the document runs as: its creator — a scheduler,
     * hook or event without {@code runAs} runs as {@code createdBy} — and, for a
     * privileged document, the {@code runAs} it declares now and the one it
     * would declare after this write ({@code newText}).
     *
     * <p>Without this, an ADMIN would reach TENANT_ADMIN by editing a hook a
     * tenant admin created, or by planting {@code runAs: <tenant admin>},
     * instead of being granted the role. Checked under the real subject, never
     * under {@code actor.reason()} — the dedicated authoring tools all write as
     * {@code WriteActor.system(subject)}, the same reasoning as
     * {@link #enforcePrivilegedAdmin}. A SYSTEM subject (bootstrap, kits,
     * migrations) passes.
     *
     * <p>{@code newText} is a supplier so the body is only decoded when the
     * path is actually executed and the document privileged — almost every
     * write returns before that.
     */
    private void enforceExecutionIdentity(
            DocumentDocument doc,
            de.mhus.vance.shared.permission.WriteActor actor,
            java.util.function.@Nullable Supplier<String> newText) {
        enforceExecutionIdentity(doc, doc.getPath(), actor, newText);
    }

    /**
     * The identity rule evaluated at {@code path} — where the document will
     * live after the write. A move or restore into an executed namespace
     * ({@code _vance/schedulers/…}) is checked at the target; the source path
     * may not be executed at all.
     */
    private void enforceExecutionIdentity(
            DocumentDocument doc,
            String path,
            de.mhus.vance.shared.permission.WriteActor actor,
            java.util.function.@Nullable Supplier<String> newText) {
        ObjectProvider<de.mhus.vance.shared.permission.RunAsReader> readers = runAsReaders;
        if (readers == null) return;
        de.mhus.vance.shared.permission.RunAsReader reader =
                readers.stream().filter(r -> r.executes(path)).findFirst().orElse(null);
        if (reader == null) return;
        de.mhus.vance.shared.permission.PermissionService permissions = permissionServiceProvider.getObject();
        de.mhus.vance.shared.permission.SecurityContext subject = actor.subject();
        if (doc.getCreatedBy() != null && !doc.getCreatedBy().isBlank()) {
            permissions.enforceMayActAs(subject, doc.getCreatedBy());
        }
        if (!doc.isPrivileged()) return;
        if (doc.getStorageId() != null) {
            String currentRunAs = reader.declaredRunAs(path, readContent(doc));
            if (currentRunAs != null) {
                permissions.enforceMayActAs(subject, currentRunAs);
            }
        }
        if (newText != null) {
            String nextRunAs = reader.declaredRunAs(path, newText.get());
            if (nextRunAs != null) {
                permissions.enforceMayActAs(subject, nextRunAs);
            }
        }
    }

    /**
     * Throw {@link DocumentLockedException} if the document blocks the
     * given writer role. Used by every mutating service method as the
     * single gate; the role is derived from {@link #writerRoleOf}.
     */
    private void requireWriteAllowed(DocumentDocument doc, WriterIdentity identity) {
        java.util.Set<de.mhus.vance.api.documents.WriterRole> locked = doc.getLockedFor();
        if (locked == null || locked.isEmpty()) return;
        de.mhus.vance.api.documents.WriterRole role = writerRoleOf(identity);
        if (locked.contains(role)) {
            throw new DocumentLockedException(role, locked);
        }
    }

    /**
     * Default overload — assumes the write produced a real change worth
     * a live broadcast (true for create, content-replace, restore-from-trash:
     * cases where the body/storage moved) and uses the
     * {@link #TOOL_IDENTITY} sentinel as the writer. Caller paths that
     * have a real client identity (REST writes with X-Editor-Id + JWT)
     * must use the WriterIdentity overload so the writer's own
     * connection is filtered out of the local fan-out and the
     * "⏺ name" badge gets a useful display name.
     */
    private DocumentDocument publishUpserted(DocumentDocument saved) {
        return publishUpserted(saved, true, TOOL_IDENTITY);
    }

    private DocumentDocument publishUpserted(DocumentDocument saved, boolean contentChanged, WriterIdentity identity) {
        ApplicationEventPublisher publisher = this.eventPublisher;
        if (publisher == null) return saved;
        log.trace(
                "publishUpserted tenantId='{}' projectId='{}' path='{}' contentChanged={} liveEligible={} writer={}",
                saved.getTenantId(),
                saved.getProjectId(),
                saved.getPath(),
                contentChanged,
                isLiveEventPublishable(saved.getPath()),
                identity);
        if (isEventPublishable(saved.getPath())) {
            try {
                publisher.publishEvent(new DocumentChangedEvent.Upserted(
                        saved.getTenantId(), saved.getProjectId(), saved.getPath(), saved.getId()));
            } catch (RuntimeException ex) {
                log.warn(
                        "DocumentService: publish Upserted failed for '{}/{}/{}': {}",
                        saved.getTenantId(),
                        saved.getProjectId(),
                        saved.getPath(),
                        ex.toString());
            }
        }
        if (contentChanged && isLiveEventPublishable(saved.getPath())) {
            try {
                publisher.publishEvent(new DocumentLiveChangedEvent(
                        saved.getTenantId(),
                        saved.getProjectId(),
                        saved.getPath(),
                        DocumentLiveChangedEvent.Kind.UPSERTED,
                        identity.editorId(),
                        identity.userId(),
                        identity.displayName()));
            } catch (RuntimeException ex) {
                log.warn(
                        "DocumentService: publish LiveUpserted failed for '{}/{}/{}': {}",
                        saved.getTenantId(),
                        saved.getProjectId(),
                        saved.getPath(),
                        ex.toString());
            }
        }
        return saved;
    }

    private void publishDeleted(DocumentDocument doc, WriterIdentity identity) {
        publishDeleted(doc.getPath(), doc.getTenantId(), doc.getProjectId(), doc.getId(), identity);
    }

    /**
     * Overload that takes an explicit {@code path} — used by
     * {@link #trash(String)} where the document row still exists but the
     * <em>logical</em> location has moved away. Listeners keyed on the
     * original path need a Deleted event for it.
     */
    private void publishDeleted(
            String path, String tenantId, String projectId, @Nullable String documentId, WriterIdentity identity) {
        ApplicationEventPublisher publisher = this.eventPublisher;
        if (publisher == null) return;
        if (isEventPublishable(path)) {
            try {
                publisher.publishEvent(new DocumentChangedEvent.Deleted(tenantId, projectId, path, documentId));
            } catch (RuntimeException ex) {
                log.warn(
                        "DocumentService: publish Deleted failed for '{}/{}/{}': {}",
                        tenantId,
                        projectId,
                        path,
                        ex.toString());
            }
        }
        if (isLiveEventPublishable(path)) {
            try {
                publisher.publishEvent(new DocumentLiveChangedEvent(
                        tenantId,
                        projectId,
                        path,
                        DocumentLiveChangedEvent.Kind.DELETED,
                        identity.editorId(),
                        identity.userId(),
                        identity.displayName()));
            } catch (RuntimeException ex) {
                log.warn(
                        "DocumentService: publish LiveDeleted failed for '{}/{}/{}': {}",
                        tenantId,
                        projectId,
                        path,
                        ex.toString());
            }
        }
    }

    // ─── sticky notes ──────────────────────────────────────────────────
    //
    // Notes are mutated through atomic MongoTemplate ops — never via
    // repository.save(doc) — so a note CRUD never touches the document
    // body, never bumps storageId/updatedAt, and never triggers the
    // archive-on-save logic. The notes map is also unchanged in shape
    // from the editor's perspective: storage migration + summary
    // pipelines simply don't observe it.
    //
    // See specification/documents-channel.md is not the home; notes
    // have their own (forthcoming) spec — for now the design is captured
    // in DocumentNote's class doc.

    /** Hard cap — additional notes are rejected once a document reaches this. */
    public static final int NOTES_MAX = 1000;

    public static class NotesLimitExceededException extends RuntimeException {
        public NotesLimitExceededException(String docId) {
            super("Document id='" + docId + "' already has " + NOTES_MAX + " notes");
        }
    }

    /**
     * Append a new note to {@code docId}. Generates a fresh UUID for the
     * note. Atomic against the {@link #NOTES_MAX} cap via an {@code $expr}
     * size-check inside the {@code findAndModify} criteria; concurrent
     * adds that would push past the limit lose the race and throw
     * {@link NotesLimitExceededException}.
     *
     * @return the persisted note with its id + timestamps populated.
     * @throws IllegalArgumentException when the document is unknown.
     */
    /** Actor-carrying note add — enforces {@code WRITE} at the source (F1). */
    public DocumentNote addNote(
            String docId,
            String text,
            String userId,
            @Nullable Integer line,
            @Nullable String editorId,
            de.mhus.vance.shared.permission.WriteActor actor) {
        // Notes are annotations: a reader may comment on a document they can
        // see, so the bar is Document READ (matches the REST surface), not WRITE.
        if (enforceWriteById(docId, de.mhus.vance.shared.permission.Action.READ, actor) == null) {
            throw new IllegalArgumentException("Unknown document id='" + docId + "'");
        }
        Instant now = Instant.now();
        DocumentNote note = DocumentNote.builder()
                .id(java.util.UUID.randomUUID().toString())
                .text(text)
                .userId(userId)
                .createdAt(now)
                .updatedAt(now)
                .done(false)
                .line(line)
                .build();

        // $expr: { $lt: [ { $size: { $objectToArray: { $ifNull: [ "$notes", {} ] } } }, NOTES_MAX ] }
        org.bson.Document sizeExpr = new org.bson.Document(
                "$lt",
                java.util.List.of(
                        new org.bson.Document(
                                "$size",
                                new org.bson.Document(
                                        "$objectToArray",
                                        new org.bson.Document(
                                                "$ifNull", java.util.List.of("$notes", new org.bson.Document())))),
                        NOTES_MAX));
        Query query = Query.query(
                new Criteria().andOperator(Criteria.where("_id").is(docId), new Criteria("$expr").is(sizeExpr)));
        Update update = new Update().set("notes." + note.getId(), note);

        DocumentDocument modified = mongoTemplate.findAndModify(
                query, update, FindAndModifyOptions.options().returnNew(true), DocumentDocument.class);
        if (modified == null) {
            // Either the document is gone (covered above) or the cap was hit.
            throw new NotesLimitExceededException(docId);
        }
        log.debug("Added note id='{}' to document id='{}' by user='{}'", note.getId(), docId, userId);
        publishNoteEvent(modified, DocumentNotesChangedEvent.Kind.ADDED, note.getId(), note, editorId);
        return note;
    }

    /**
     * Patch {@code text} / {@code done} on an existing note. Either field
     * may be {@code null} to leave it untouched. Bumps {@link DocumentNote#getUpdatedAt()}.
     *
     * @return the patched note, or empty if the document or note id is unknown.
     */
    /**
     * Patch one or more fields on an existing note. {@code null} on a
     * field means "leave untouched"; passing an explicit value (including
     * empty string for {@code text}) writes it.
     *
     * <p>{@code line} uses a sentinel value of {@link Integer#MIN_VALUE} to
     * mean "explicitly clear / unset" because plain {@code null} already
     * means "leave untouched". Pragmatic: callers rarely need the unset
     * path; the line field stays where it was on every typical update.
     *
     * @return the patched note, or empty if the document or note id is unknown.
     */
    /** Actor-carrying note patch — enforces {@code WRITE} at the source (F1). */
    public Optional<DocumentNote> updateNote(
            String docId,
            String noteId,
            @Nullable String newText,
            @Nullable Boolean newDone,
            @Nullable Integer newLine,
            @Nullable Double newOrder,
            @Nullable String editorId,
            de.mhus.vance.shared.permission.WriteActor actor) {
        // Notes are annotations → Document READ (see addNote), not WRITE.
        if (enforceWriteById(docId, de.mhus.vance.shared.permission.Action.READ, actor) == null) {
            return Optional.empty();
        }
        Update update = new Update().set("notes." + noteId + ".updatedAt", Instant.now());
        if (newText != null) update.set("notes." + noteId + ".text", newText);
        if (newDone != null) update.set("notes." + noteId + ".done", newDone);
        if (newOrder != null) update.set("notes." + noteId + ".order", newOrder);
        if (newLine != null) {
            if (newLine == Integer.MIN_VALUE) {
                update.unset("notes." + noteId + ".line");
            } else {
                update.set("notes." + noteId + ".line", newLine);
            }
        }

        Query query = Query.query(
                Criteria.where("_id").is(docId).and("notes." + noteId).exists(true));
        DocumentDocument modified = mongoTemplate.findAndModify(
                query, update, FindAndModifyOptions.options().returnNew(true), DocumentDocument.class);
        if (modified == null) return Optional.empty();
        log.debug("Updated note id='{}' on document id='{}'", noteId, docId);
        DocumentNote refreshed =
                modified.getNotes() == null ? null : modified.getNotes().get(noteId);
        if (refreshed != null) {
            publishNoteEvent(modified, DocumentNotesChangedEvent.Kind.UPDATED, noteId, refreshed, editorId);
        }
        return Optional.ofNullable(refreshed);
    }

    /**
     * Drop a note from {@code docId}. Idempotent — removing a missing
     * note is a silent no-op. Returns {@code true} when the note existed
     * and was removed, {@code false} otherwise.
     */
    /** Actor-carrying note delete — enforces {@code WRITE} at the source (F1). */
    public boolean deleteNote(
            String docId, String noteId, @Nullable String editorId, de.mhus.vance.shared.permission.WriteActor actor) {
        // Resolve the doc once so the event can carry tenantId/projectId/path.
        DocumentDocument doc = repository.findById(docId).orElse(null);
        if (doc == null) return false;
        // Notes are annotations → Document READ (see addNote), not WRITE.
        enforceWrite(
                doc.getTenantId(),
                doc.getProjectId(),
                doc.getPath(),
                de.mhus.vance.shared.permission.Action.READ,
                actor);
        enforcePrivilegedAdmin(doc, actor);
        Query query = Query.query(
                Criteria.where("_id").is(docId).and("notes." + noteId).exists(true));
        Update update = new Update().unset("notes." + noteId);
        long modified =
                mongoTemplate.updateFirst(query, update, DocumentDocument.class).getModifiedCount();
        if (modified > 0) {
            log.debug("Deleted note id='{}' from document id='{}'", noteId, docId);
            publishNoteEvent(doc, DocumentNotesChangedEvent.Kind.DELETED, noteId, null, editorId);
            return true;
        }
        return false;
    }

    /**
     * Emit a {@link DocumentNotesChangedEvent} for the live-broadcast
     * layer. Swallows runtime errors so a broken event listener never
     * unwinds a successful Mongo write.
     */
    private void publishNoteEvent(
            DocumentDocument doc,
            DocumentNotesChangedEvent.Kind kind,
            String noteId,
            @Nullable DocumentNote note,
            @Nullable String editorId) {
        ApplicationEventPublisher publisher = this.eventPublisher;
        if (publisher == null) return;
        try {
            publisher.publishEvent(new DocumentNotesChangedEvent(
                    doc.getTenantId(), doc.getProjectId(), doc.getPath(), kind, noteId, note, editorId));
        } catch (RuntimeException ex) {
            log.warn(
                    "DocumentService: publish NotesChanged failed for '{}/{}/{}' kind={} noteId='{}': {}",
                    doc.getTenantId(),
                    doc.getProjectId(),
                    doc.getPath(),
                    kind,
                    noteId,
                    ex.toString());
        }
    }

    /**
     * Snapshot of all notes attached to {@code docId}. Returns an empty
     * list when the document is unknown or has no notes. Map order is
     * preserved (insertion-order via {@code LinkedHashMap}).
     */
    public List<DocumentNote> listNotes(String docId) {
        return repository
                .findById(docId)
                .map(DocumentDocument::getNotes)
                .map(m -> new ArrayList<>(m.values()))
                .map(list -> (List<DocumentNote>) list)
                .orElse(java.util.Collections.emptyList());
    }
}
