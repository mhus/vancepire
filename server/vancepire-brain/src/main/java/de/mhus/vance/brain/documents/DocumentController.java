package de.mhus.vance.brain.documents;

import de.mhus.vance.api.documents.AgeDocumentKind;
import de.mhus.vance.api.documents.DocumentArchiveCreateResponse;
import de.mhus.vance.api.documents.DocumentArchiveDto;
import de.mhus.vance.api.documents.DocumentArchiveListResponse;
import de.mhus.vance.api.documents.DocumentArchiveSummary;
import de.mhus.vance.api.documents.DocumentCopyChunkRequest;
import de.mhus.vance.api.documents.DocumentCopyChunkResponse;
import de.mhus.vance.api.documents.DocumentCreateRequest;
import de.mhus.vance.api.documents.DocumentDto;
import de.mhus.vance.api.documents.DocumentExportRequest;
import de.mhus.vance.api.documents.DocumentFolderListResponse;
import de.mhus.vance.api.documents.DocumentFolderPackageDto;
import de.mhus.vance.api.documents.DocumentFoldersResponse;
import de.mhus.vance.api.documents.DocumentKindsResponse;
import de.mhus.vance.api.documents.DocumentListResponse;
import de.mhus.vance.api.documents.DocumentLockRequest;
import de.mhus.vance.api.documents.DocumentMoveChunkRequest;
import de.mhus.vance.api.documents.DocumentMoveChunkResponse;
import de.mhus.vance.api.documents.DocumentRenameChunkRequest;
import de.mhus.vance.api.documents.DocumentRenameChunkResponse;
import de.mhus.vance.api.documents.DocumentReviewDto;
import de.mhus.vance.api.documents.DocumentReviewRequest;
import de.mhus.vance.api.documents.DocumentReviewResponse;
import de.mhus.vance.api.documents.DocumentReviewResult;
import de.mhus.vance.api.documents.DocumentSearchItem;
import de.mhus.vance.api.documents.DocumentSearchResponse;
import de.mhus.vance.api.documents.DocumentSummary;
import de.mhus.vance.api.documents.DocumentSummaryRequest;
import de.mhus.vance.api.documents.DocumentTrashChunkRequest;
import de.mhus.vance.api.documents.DocumentTrashChunkResponse;
import de.mhus.vance.api.documents.DocumentUnpackResponse;
import de.mhus.vance.api.documents.DocumentUpdateRequest;
import de.mhus.vance.api.documents.ReviewOutcome;
import de.mhus.vance.api.documents.ReviewState;
import de.mhus.vance.brain.permission.RequestAuthority;
import de.mhus.vance.brain.tools.report.MarkdownReportContext;
import de.mhus.vance.brain.tools.report.MarkdownReportService;
import de.mhus.vance.brain.tools.report.ReportFrontMatter;
import de.mhus.vance.shared.access.AccessFilterBase;
import de.mhus.vance.shared.document.DocumentArchiveDocument;
import de.mhus.vance.shared.document.DocumentDocument;
import de.mhus.vance.shared.document.DocumentReview;
import de.mhus.vance.shared.document.DocumentReviewPolicy;
import de.mhus.vance.shared.document.DocumentService;
import de.mhus.vance.shared.permission.Action;
import de.mhus.vance.shared.permission.Resource;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.Valid;
import java.io.FilterInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Deque;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;
import java.util.zip.ZipOutputStream;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.jspecify.annotations.Nullable;
import org.springframework.core.io.InputStreamResource;
import org.springframework.data.domain.Page;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.multipart.MultipartFile;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.web.servlet.mvc.method.annotation.StreamingResponseBody;

/**
 * REST endpoints for documents — list (paged), detail, update.
 *
 * <p>Tenant in the path is validated by {@link
 * de.mhus.vance.brain.access.BrainAccessFilter} against the JWT's
 * {@code tid} claim. The {@code projectId} query-parameter is the project's
 * business name (not the Mongo id).
 *
 * <p>v1 only supports editing inline-stored documents — storage-backed content
 * is read-only here. See {@code specification/web-ui.md} §3.
 */
@RestController
@RequiredArgsConstructor
@Slf4j
public class DocumentController {

    private final DocumentService documentService;
    private final RequestAuthority authority;
    private final MarkdownReportService markdownReportService;
    private final de.mhus.vance.brain.tools.report.ReportThemeResolver reportThemeResolver;
    private final de.mhus.vance.brain.rag.ProjectRagService projectRagService;

    @GetMapping("/brain/{tenant}/documents")
    public DocumentListResponse list(
            @PathVariable("tenant") String tenant,
            @RequestParam("projectId") String projectId,
            @RequestParam(value = "page", defaultValue = "0") int page,
            @RequestParam(value = "size", defaultValue = "50") int size,
            @RequestParam(value = "pathPrefix", required = false) @Nullable String pathPrefix,
            @RequestParam(value = "kind", required = false) @Nullable String kind,
            HttpServletRequest httpRequest) {

        authority.enforce(httpRequest, new Resource.Project(tenant, projectId), Action.READ);
        Page<DocumentDocument> result =
                documentService.listByProjectPaged(tenant, projectId, page, size, pathPrefix, kind);
        return DocumentListResponse.builder()
                .items(result.getContent().stream()
                        .map(DocumentController::toSummary)
                        .toList())
                .page(result.getNumber())
                .pageSize(result.getSize())
                .totalCount(result.getTotalElements())
                .build();
    }

    /**
     * Folder-view endpoint for the documents browser. Returns the
     * subfolders directly under the requested {@code path} plus a
     * paged list of files in that same folder (no nesting). Path
     * defaults to project root when omitted. Folders are sorted
     * alphabetically; files by path ascending.
     */
    @GetMapping("/brain/{tenant}/documents/folder")
    public DocumentFolderListResponse folderView(
            @PathVariable("tenant") String tenant,
            @RequestParam("projectId") String projectId,
            @RequestParam(value = "path", required = false) @Nullable String path,
            @RequestParam(value = "search", required = false) @Nullable String search,
            @RequestParam(value = "page", defaultValue = "0") int page,
            @RequestParam(value = "size", defaultValue = "50") int size,
            HttpServletRequest httpRequest) {
        authority.enforce(httpRequest, new Resource.Project(tenant, projectId), Action.READ);
        DocumentService.FolderListing listing =
                documentService.listByFolder(tenant, projectId, path, search, page, size);
        return DocumentFolderListResponse.builder()
                .folders(listing.folders())
                .packages(listing.packages().stream()
                        .map(pkg -> DocumentFolderPackageDto.builder()
                                .name(pkg.name())
                                .kind(pkg.kind())
                                .app(pkg.app())
                                .build())
                        .toList())
                .files(listing.files().stream()
                        .map(DocumentController::toSummary)
                        .toList())
                .page(listing.page())
                .pageSize(listing.pageSize())
                .totalCount(listing.totalFiles())
                .build();
    }

    /**
     * Folder list for the path-filter combobox. Lightweight —
     * reads only the {@code path} field via a Mongo projection,
     * so even a project with thousands of documents resolves
     * fast.
     */
    @GetMapping("/brain/{tenant}/documents/folders")
    public DocumentFoldersResponse folders(
            @PathVariable("tenant") String tenant,
            @RequestParam("projectId") String projectId,
            HttpServletRequest httpRequest) {
        authority.enforce(httpRequest, new Resource.Project(tenant, projectId), Action.READ);
        DocumentService.FolderNames folders = documentService.listFolders(tenant, projectId);
        return DocumentFoldersResponse.builder()
                .folders(folders.folders())
                .truncated(folders.truncated())
                .build();
    }

    /**
     * Distinct document {@code kind} values present in the project — same
     * lightweight contract as {@link #folders}, derived from a Mongo
     * projection on the indexed {@code kind} field. Powers the kind-filter
     * dropdown in the document list.
     */
    @GetMapping("/brain/{tenant}/documents/kinds")
    public DocumentKindsResponse kinds(
            @PathVariable("tenant") String tenant,
            @RequestParam("projectId") String projectId,
            HttpServletRequest httpRequest) {
        authority.enforce(httpRequest, new Resource.Project(tenant, projectId), Action.READ);
        List<String> kinds = documentService.listKinds(tenant, projectId);
        return DocumentKindsResponse.builder().kinds(kinds).build();
    }

    /**
     * Project-wide recursive document search by path / title substring —
     * the shared backend for every picker that has to find a document
     * anywhere in the project (link picker, embed picker, …).
     *
     * <p>Deliberately separate from {@link #folderView}: that one lists a
     * single folder level, so it cannot answer "find the yaml file
     * somewhere in this project". The optional {@code pathPrefix} scopes
     * the search to one folder subtree.
     *
     * <p>Generic on purpose. Four addons (workbook, wiki, binder, canvas)
     * each grew their own {@code documents/search} over this same
     * {@code DocumentService} call because there was no route here; a
     * picker shared across addons cannot depend on any one of them.
     */
    @GetMapping("/brain/{tenant}/documents/search")
    public DocumentSearchResponse search(
            @PathVariable("tenant") String tenant,
            @RequestParam("projectId") String projectId,
            @RequestParam(value = "pathPrefix", required = false) @Nullable String pathPrefix,
            @RequestParam(value = "query", required = false) @Nullable String query,
            @RequestParam(value = "size", defaultValue = "40") int size,
            HttpServletRequest httpRequest) {

        authority.enforce(httpRequest, new Resource.Project(tenant, projectId), Action.READ);
        DocumentService.DocumentListing listing =
                documentService.searchProjectDocuments(tenant, projectId, pathPrefix, query, size);
        List<DocumentSearchItem> items = new ArrayList<>(listing.items().size());
        for (DocumentService.DocumentMatch m : listing.items()) {
            items.add(new DocumentSearchItem(m.id(), m.path(), m.title(), m.kind(), m.mimeType()));
        }
        return new DocumentSearchResponse(items, listing.total());
    }

    /**
     * Find one document by ({@code projectId}, {@code path}). Powers the
     * Web-UI embedded-link resolver (Markdown links with {@code vance:}
     * URI) — see specification/inline-and-embedded-content.md §11.8.
     *
     * <p>Path must match exactly. Returns 404 when no document with the
     * given path exists.
     */
    @GetMapping("/brain/{tenant}/documents/by-path")
    public DocumentDto findByPath(
            @PathVariable("tenant") String tenant,
            @RequestParam("projectId") String projectId,
            @RequestParam("path") String path,
            HttpServletRequest httpRequest) {

        authority.enforce(httpRequest, new Resource.Project(tenant, projectId), Action.READ);
        DocumentDocument doc = documentService
                .findByPath(tenant, projectId, path)
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND));
        authority.enforce(httpRequest, new Resource.Document(tenant, doc.getProjectId(), doc.getPath()), Action.READ);
        return toDto(doc);
    }

    @GetMapping("/brain/{tenant}/documents/{id}")
    public DocumentDto findOne(
            @PathVariable("tenant") String tenant, @PathVariable("id") String id, HttpServletRequest httpRequest) {

        DocumentDocument doc =
                documentService.findById(id).orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND));
        if (!tenant.equals(doc.getTenantId())) {
            // The filter ensures the JWT's tenant matches the path; this guards
            // against a caller fetching a document that lives in a different
            // tenant by guessing its id.
            throw new ResponseStatusException(HttpStatus.NOT_FOUND);
        }
        authority.enforce(httpRequest, new Resource.Document(tenant, doc.getProjectId(), doc.getPath()), Action.READ);
        return toDto(doc);
    }

    @PostMapping("/brain/{tenant}/documents")
    public ResponseEntity<DocumentDto> create(
            @PathVariable("tenant") String tenant,
            @RequestParam("projectId") String projectId,
            @Valid @RequestBody DocumentCreateRequest request,
            HttpServletRequest httpRequest) {

        String username = (String) httpRequest.getAttribute(AccessFilterBase.ATTR_USERNAME);
        // No explicit mime → derive from path extension. The previous
        // "text/markdown" default mis-typed every .js/.json/.yaml file
        // that wasn't markdown, defeating downstream codec dispatch and
        // syntax-highlighting.
        String mimeType = request.getMimeType() == null || request.getMimeType().isBlank()
                ? DocumentService.mimeFromPath(request.getPath())
                : request.getMimeType();

        Boolean ragEnabledOverride = parseRagEnabledTriState(request.getRagEnabled());

        DocumentDocument created;
        try {
            byte[] bytes = request.getInlineText().getBytes(java.nio.charset.StandardCharsets.UTF_8);
            created = documentService.create(
                    tenant,
                    projectId,
                    request.getPath(),
                    request.getTitle(),
                    request.getTags(),
                    mimeType,
                    new java.io.ByteArrayInputStream(bytes),
                    username,
                    request.getAutoSummary(),
                    ragEnabledOverride,
                    restWriterIdentity(httpRequest),
                    actor(httpRequest));
        } catch (DocumentService.DocumentAlreadyExistsException e) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, e.getMessage(), e);
        } catch (IllegalArgumentException e) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, e.getMessage(), e);
        }
        return ResponseEntity.status(HttpStatus.CREATED).body(toDto(created));
    }

    /**
     * Upload a binary or text file as a new document. The {@link DocumentService}
     * decides on its own whether the content fits inline (≤ inline-threshold,
     * text mime-type) or goes to {@code StorageService}. Caller passes the
     * file part alongside optional metadata; if {@code path} is missing it
     * defaults to the upload's original filename.
     */
    @PostMapping(value = "/brain/{tenant}/documents/upload", consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
    public ResponseEntity<DocumentDto> upload(
            @PathVariable("tenant") String tenant,
            @RequestParam("projectId") String projectId,
            @RequestParam("file") MultipartFile file,
            @RequestParam(value = "path", required = false) @Nullable String path,
            @RequestParam(value = "title", required = false) @Nullable String title,
            @RequestParam(value = "tags", required = false) @Nullable String tagsCsv,
            @RequestParam(value = "mimeType", required = false) @Nullable String mimeType,
            HttpServletRequest httpRequest) {

        if (file.isEmpty()) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Uploaded file is empty.");
        }

        String username = (String) httpRequest.getAttribute(AccessFilterBase.ATTR_USERNAME);
        String resolvedPath = path == null || path.isBlank() ? file.getOriginalFilename() : path;
        if (resolvedPath == null || resolvedPath.isBlank()) {
            throw new ResponseStatusException(
                    HttpStatus.BAD_REQUEST,
                    "Cannot infer document path — neither `path` nor an upload filename was provided.");
        }
        String resolvedMime = mimeType == null || mimeType.isBlank() ? file.getContentType() : mimeType;
        // Browsers label unknown extensions application/octet-stream — an
        // uploaded .age file would carry no marker otherwise. Map it to the
        // armored-age mime so the row is typed from its start (an explicit
        // mimeType param still wins above).
        if ((resolvedMime == null
                        || resolvedMime.isBlank()
                        || "application/octet-stream".equalsIgnoreCase(resolvedMime))
                && AgeDocumentKind.hasAgeExtension(resolvedPath)) {
            resolvedMime = AgeDocumentKind.MIME_TYPE;
        }
        List<String> tags = parseTagsCsv(tagsCsv);

        DocumentDocument created;
        try {
            created = documentService.create(
                    tenant,
                    projectId,
                    resolvedPath,
                    title == null || title.isBlank() ? null : title,
                    tags,
                    resolvedMime,
                    file.getInputStream(),
                    username,
                    null,
                    null,
                    restWriterIdentity(httpRequest),
                    actor(httpRequest));
        } catch (DocumentService.DocumentAlreadyExistsException e) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, e.getMessage(), e);
        } catch (IllegalArgumentException e) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, e.getMessage(), e);
        } catch (IOException e) {
            log.warn("Upload failed for tenant='{}' project='{}' path='{}'", tenant, projectId, resolvedPath, e);
            throw new ResponseStatusException(HttpStatus.INTERNAL_SERVER_ERROR, "Failed to read upload stream.", e);
        }
        return ResponseEntity.status(HttpStatus.CREATED).body(toDto(created));
    }

    private static @Nullable List<String> parseTagsCsv(@Nullable String csv) {
        if (csv == null || csv.isBlank()) return null;
        return Arrays.stream(csv.split(","))
                .map(String::trim)
                .filter(s -> !s.isEmpty())
                .toList();
    }

    /**
     * Streams the document content. Used by the web UI for image
     * previews, PDF rendering and downloads. Auth runs through the
     * normal {@code BrainAccessFilter}; the filter additionally
     * accepts {@code ?token=<jwt>} for this route so that
     * {@code <img src>} / {@code <a href>} tags work without a
     * custom {@code fetch+blob} dance — see
     * {@code BrainAccessFilter#allowsQueryToken}.
     *
     * @param download {@code true} → emits {@code Content-Disposition:
     *                 attachment} so browsers prompt a save dialog.
     *                 {@code false} (default) → inline render.
     */
    @GetMapping("/brain/{tenant}/documents/{id}/content")
    public ResponseEntity<InputStreamResource> content(
            @PathVariable("tenant") String tenant,
            @PathVariable("id") String id,
            @RequestParam(value = "download", defaultValue = "false") boolean download,
            @RequestHeader(value = HttpHeaders.IF_NONE_MATCH, required = false) @Nullable String ifNoneMatch,
            HttpServletRequest httpRequest) {
        DocumentDocument doc =
                documentService.findById(id).orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND));
        if (!tenant.equals(doc.getTenantId())) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND);
        }
        authority.enforce(httpRequest, new Resource.Document(tenant, doc.getProjectId(), doc.getPath()), Action.READ);

        // Content version = storageId. Streaming-store hands a fresh id on
        // every write, so the moment the body changes the ETag changes too;
        // re-using the same id implies byte-identical content. Falls back
        // to the document id (immutable) when storageId is missing (inline
        // docs from before the storage migration / empty content).
        String etag = contentEtag(doc);
        if (ifNoneMatch != null && etagsMatch(ifNoneMatch, etag)) {
            return ResponseEntity.status(HttpStatus.NOT_MODIFIED)
                    .eTag(etag)
                    .cacheControl(CacheControl.noCache().cachePrivate())
                    .build();
        }

        InputStream stream = documentService.loadContent(doc);
        MediaType contentType = parseMimeType(doc.getMimeType());
        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(contentType);
        if (doc.getSize() > 0) {
            headers.setContentLength(doc.getSize());
        }
        String filename = doc.getName() == null || doc.getName().isBlank() ? "document" : doc.getName();
        String dispositionType = download ? "attachment" : "inline";
        headers.set(HttpHeaders.CONTENT_DISPOSITION, dispositionType + "; filename*=UTF-8''" + urlEncode(filename));
        // no-cache (NOT no-store) = browser caches the bytes but must revalidate
        // with If-None-Match before reuse. Combined with the ETag above this
        // gives us fresh content on every save and a cheap 304 on no-op
        // reloads. The previous `max-age=300` skipped revalidation entirely
        // and was the cause of "reload shows stale content" after a peer
        // write — see live-WS documents.changed wiring.
        if (etag != null) {
            headers.setETag(etag);
            headers.setCacheControl("private, no-cache");
        } else {
            headers.setCacheControl("private, no-store");
        }
        return ResponseEntity.ok().headers(headers).body(new InputStreamResource(stream));
    }

    /**
     * Lenient match — covers the {@code If-None-Match: *} wildcard and the
     * comma-separated list form. Both quoted and unquoted entries match the
     * server's quoted ETag literal.
     */
    /**
     * The content version of a stored document, as an ETag.
     *
     * <p>{@code storageId} is the version: the streaming store hands out a
     * fresh one on every write, so an unchanged id implies byte-identical
     * content. It is not a monotonic version — it cannot say *how much*
     * changed or order two writes — but that is not the question a validator
     * asks. Falls back to the immutable document id when there is no
     * storageId (inline documents from before the storage migration, or empty
     * content); a conditional request against such a document therefore
     * always matches and offers no protection.
     *
     * <p>One function, because a reader and a writer that compute this
     * separately are one refactor away from disagreeing — and the failure of
     * that disagreement is a silently rejected or a silently accepted write.
     */
    private static String contentEtag(DocumentDocument doc) {
        String version = doc.getStorageId() != null ? doc.getStorageId() : doc.getId();
        return "\"" + version + "\"";
    }

    /**
     * Replace the last path extension with {@code newExtension} (without
     * the leading dot). A path without an extension gets {@code .newExtension}
     * appended. Used by the PDF export to derive the target path from the
     * source ({@code notes/analysis.md} → {@code notes/analysis.pdf}).
     */
    private static String withExtension(String path, String newExtension) {
        int slash = path.lastIndexOf('/');
        int dot = path.lastIndexOf('.');
        if (dot > slash) {
            return path.substring(0, dot) + '.' + newExtension;
        }
        return path + '.' + newExtension;
    }

    private static boolean etagsMatch(String ifNoneMatch, String etag) {
        String header = ifNoneMatch.trim();
        if ("*".equals(header)) return true;
        for (String raw : header.split(",")) {
            if (raw.trim().equals(etag)) return true;
        }
        return false;
    }

    private static MediaType parseMimeType(@Nullable String raw) {
        if (raw == null || raw.isBlank()) return MediaType.APPLICATION_OCTET_STREAM;
        try {
            return MediaType.parseMediaType(raw);
        } catch (RuntimeException e) {
            return MediaType.APPLICATION_OCTET_STREAM;
        }
    }

    private static String urlEncode(String s) {
        return URLEncoder.encode(s, StandardCharsets.UTF_8).replace("+", "%20");
    }

    /**
     * Replace a document's content from the raw request body — the path the
     * web / mobile editor uses for saves. {@code Content-Type} optionally
     * carries a new mime; pass it to swap the mime alongside the content
     * (e.g. correcting an initially-mis-typed plain-text doc to
     * {@code text/markdown}). Empty body is accepted (idempotent clear).
     *
     * <p>Streams end-to-end: Spring binds the body as {@link InputStream},
     * {@link DocumentService#replaceContent} pumps it straight into storage
     * with the streaming-gzip path. No buffering.
     */
    /**
     * Replace a document's content.
     *
     * <p><b>{@code If-Match} makes the write conditional.</b> Without it the
     * last writer wins silently: two readers who both opened a document and
     * both save leave the second body in place and nobody learns that the
     * first was discarded. A caller that read the document first can send the
     * ETag it got back and be told — <b>412</b>, nothing written — when
     * somebody wrote in between. It does not merge; it turns a silent loss
     * into a refusal the caller can act on (re-read, ask, retry).
     *
     * <p>Optional on purpose: every existing caller keeps working, and the
     * header is only meaningful for a caller that has a version to state.
     */
    @PutMapping("/brain/{tenant}/documents/{id}/content")
    public ResponseEntity<DocumentDto> replaceContent(
            @PathVariable("tenant") String tenant,
            @PathVariable("id") String id,
            @RequestHeader(value = HttpHeaders.CONTENT_TYPE, required = false) @Nullable String contentType,
            @RequestHeader(value = HttpHeaders.IF_MATCH, required = false) @Nullable String ifMatch,
            @RequestHeader(value = HEADER_EDITOR_ID, required = false) @Nullable String editorId,
            HttpServletRequest httpRequest)
            throws IOException {

        DocumentDocument existing =
                documentService.findById(id).orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND));
        if (!tenant.equals(existing.getTenantId())) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND);
        }
        if (ifMatch != null && !etagsMatch(ifMatch, contentEtag(existing))) {
            throw new ResponseStatusException(
                    HttpStatus.PRECONDITION_FAILED, "Document changed since it was read: " + existing.getPath());
        }
        // Pull a clean mime out of the Content-Type header — strip the
        // optional ";charset=…" suffix the browser tacks on for text bodies.
        String mime = contentType;
        if (mime != null) {
            int semi = mime.indexOf(';');
            if (semi >= 0) mime = mime.substring(0, semi);
            mime = mime.trim();
            if (mime.isEmpty() || mime.equalsIgnoreCase(MediaType.APPLICATION_OCTET_STREAM_VALUE)) {
                mime = null;
            }
        }

        DocumentDocument updated;
        try (InputStream body = httpRequest.getInputStream()) {
            updated = documentService.replaceContent(
                    id, body, mime, writerIdentity(httpRequest, editorId), actor(httpRequest));
        } catch (DocumentService.AgeContentException e) {
            // The one named write-guard an editor can hit from here: storing
            // plaintext on an age-encrypted document would destroy the
            // ciphertext. 400, not 500 — the caller sent a body the document
            // refuses by contract (planning/archive/age-encryption.md §4).
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, e.getMessage(), e);
        }
        // The new version travels back with the response: a caller doing
        // read-modify-write in a loop would otherwise have to re-read the
        // document after every save purely to learn what to send next time.
        ResponseEntity.BodyBuilder ok = ResponseEntity.ok();
        return ok.eTag(contentEtag(updated)).body(toDto(updated));
    }

    /**
     * Export a text document as PDF — same render pipeline as the
     * {@code report_from_markdown} agent tool ({@link MarkdownReportService}),
     * exposed here for the Cortex "File → Export PDF" menu entry.
     *
     * <p>The source document's content is fed to the commonmark-java →
     * openhtmltopdf renderer. Non-Markdown text (YAML, JSON, …) is accepted:
     * commonmark renders it as plain paragraphs, so the PDF is readable but
     * not syntax-highlighted. Binary sources (images, existing PDFs, office
     * binaries) are refused with 400 — the renderer is text-only.
     *
     * <p>The result is written to a sibling document whose path is the source
     * path with its extension replaced by {@code .pdf} (e.g.
     * {@code notes/analysis.md} → {@code notes/analysis.pdf}). When that target
     * already exists its content is overwritten in place — document
     * versioning preserves prior versions, by design outside this endpoint's
     * scope. The created/replaced document is returned so the client can
     * open it directly.
     *
     * <p><b>Two checks, not one:</b> READ on the source because its body is
     * read, and CREATE/WRITE on the target because a document is written.
     * Only the first is obvious from the endpoint's name, which is why the
     * second is the one that goes missing — a reader would otherwise be able
     * to drop a PDF into, or over, somebody else's file.
     */
    @PostMapping("/brain/{tenant}/documents/{id}/export-pdf")
    public ResponseEntity<DocumentDto> exportPdf(
            @PathVariable("tenant") String tenant,
            @PathVariable("id") String id,
            @RequestHeader(value = HEADER_EDITOR_ID, required = false) @Nullable String editorId,
            HttpServletRequest httpRequest)
            throws IOException {

        DocumentDocument source =
                documentService.findById(id).orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND));
        if (!tenant.equals(source.getTenantId())) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND);
        }
        // READ on the source — we are reading its body to render it.
        authority.enforce(
                httpRequest, new Resource.Document(tenant, source.getProjectId(), source.getPath()), Action.READ);

        if (!DocumentService.isTextual(source.getMimeType())) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Only text documents can be exported as PDF.");
        }

        // The export writes a document, so the write is authorised before
        // anything is rendered — READ on the source says what may be looked
        // at, never what may be produced from it. WRITE when the sibling PDF
        // is already there (its content is replaced), CREATE when it is not;
        // the same split the copy path uses. Checked up front rather than at
        // the write itself so a reader is refused before the renderer runs.
        String targetPath = withExtension(source.getPath(), "pdf");
        java.util.Optional<DocumentDocument> existing =
                documentService.findByPath(tenant, source.getProjectId(), targetPath);
        authority.enforce(
                httpRequest,
                new Resource.Document(tenant, source.getProjectId(), targetPath),
                existing.isPresent() ? Action.WRITE : Action.CREATE);

        String rawMarkdown = documentService.readContent(source);
        if (rawMarkdown == null) {
            try (java.io.InputStream in = documentService.loadContent(source)) {
                rawMarkdown = new String(in.readAllBytes(), java.nio.charset.StandardCharsets.UTF_8);
            }
        }

        // Strip theme:/css: front matter from the body so commonmark does
        // not render the fence as a setext H2, and hand the keys to the
        // PDF theme resolver. Non-markdown text (YAML/JSON) has no Vance
        // front matter, so ReportFrontMatter returns it untouched.
        de.mhus.vance.brain.tools.report.ReportFrontMatter fm = ReportFrontMatter.parse(rawMarkdown);
        String markdown = fm.body();

        MarkdownReportContext rctx = new MarkdownReportContext(
                markdown,
                source.getTitle(),
                null,
                tenant,
                source.getProjectId(),
                fm.theme(),
                fm.css(),
                authority.contextOf(httpRequest));
        MarkdownReportService.RenderedReport rendered;
        try {
            rendered = markdownReportService.render("pdf", rctx);
        } catch (de.mhus.vance.toolpack.ToolException e) {
            throw new ResponseStatusException(
                    HttpStatus.INTERNAL_SERVER_ERROR, "PDF rendering failed: " + e.getMessage(), e);
        }

        String username = (String) httpRequest.getAttribute(AccessFilterBase.ATTR_USERNAME);

        DocumentDocument result;
        if (existing.isPresent()) {
            try (java.io.InputStream in = new java.io.ByteArrayInputStream(rendered.bytes())) {
                result = documentService.replaceContent(
                        existing.get().getId(),
                        in,
                        rendered.mimeType(),
                        writerIdentity(httpRequest, editorId),
                        actor(httpRequest));
            }
        } else {
            try (java.io.InputStream in = new java.io.ByteArrayInputStream(rendered.bytes())) {
                result = documentService.create(
                        tenant,
                        source.getProjectId(),
                        targetPath,
                        source.getTitle(),
                        java.util.List.of("report", "pdf"),
                        rendered.mimeType(),
                        in,
                        username,
                        null,
                        null,
                        restWriterIdentity(httpRequest),
                        DocumentReviewPolicy.forDerivedCopy(source.effectiveReviewState()),
                        actor(httpRequest));
            } catch (DocumentService.DocumentAlreadyExistsException e) {
                // Race: another export created the sibling PDF between our
                // findByPath and create. Surface as 409 so the client can
                // retry — the retry then takes the replaceContent branch.
                throw new ResponseStatusException(HttpStatus.CONFLICT, e.getMessage(), e);
            }
        }
        return ResponseEntity.ok(toDto(result));
    }

    /**
     * Returns the theme CSS for a markdown document, filtered and scoped
     * for safe injection into the web-UI preview. The endpoint reads the
     * document, parses its {@code theme:}/{@code css:} front matter, and
     * assembles the three-layer stylesheet (default → theme → css-ref) the
     * same way the PDF path does — then strips dangerous constructs
     * ({@code @import}, external {@code url()}, IE relics) and prefixes
     * every selector with {@code .markdown-document-preview} so the CSS
     * cannot leak onto the Cortex shell.
     *
     * <p>Non-markdown documents return an empty body (200, no error) — a
     * binary or YAML file has no theme, and the client should not show
     * an error state. The {@code text/markdown} gate mirrors
     * {@link #exportPdf}.
     *
     * <p>Spec: {@code specification/report-themes.md} §9.
     */
    @GetMapping("/brain/{tenant}/documents/{id}/theme-css")
    public ResponseEntity<String> themeCss(
            @PathVariable("tenant") String tenant, @PathVariable("id") String id, HttpServletRequest httpRequest) {

        DocumentDocument source =
                documentService.findById(id).orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND));
        if (!tenant.equals(source.getTenantId())) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND);
        }
        // READ on the source — we are reading its body to parse the
        // theme / css front matter.
        authority.enforce(
                httpRequest, new Resource.Document(tenant, source.getProjectId(), source.getPath()), Action.READ);

        // Non-markdown documents have no theme — return empty CSS so the
        // client's <style> element is a no-op rather than an error state.
        if (!"text/markdown".equalsIgnoreCase(source.getMimeType())) {
            return ResponseEntity.ok()
                    .contentType(MediaType.valueOf("text/css;charset=utf-8"))
                    .cacheControl(CacheControl.maxAge(java.time.Duration.ofSeconds(60))
                            .cachePrivate())
                    .body("");
        }

        String rawMarkdown = documentService.readContent(source);
        if (rawMarkdown == null) {
            try (java.io.InputStream in = documentService.loadContent(source)) {
                rawMarkdown = new String(in.readAllBytes(), java.nio.charset.StandardCharsets.UTF_8);
            } catch (java.io.IOException e) {
                throw new ResponseStatusException(
                        HttpStatus.INTERNAL_SERVER_ERROR, "Could not read document content: " + e.getMessage(), e);
            }
        }

        // Parse the theme:/css: front matter. Non-markdown text that
        // happens to be served as text/markdown still has no front matter,
        // so ReportFrontMatter returns null for both — the default theme
        // applies, which is the intended fallback.
        de.mhus.vance.brain.tools.report.ReportFrontMatter fm =
                de.mhus.vance.brain.tools.report.ReportFrontMatter.parse(rawMarkdown);

        String assembled = reportThemeResolver.resolveStylesheet(
                tenant, source.getProjectId(), fm.theme(), fm.css(), authority.contextOf(httpRequest));
        String filtered = de.mhus.vance.brain.tools.report.CssSanitizer.sanitize(assembled);
        String scoped = de.mhus.vance.brain.tools.report.CssScopePrefixer.scope(filtered);

        return ResponseEntity.ok()
                .contentType(MediaType.valueOf("text/css;charset=utf-8"))
                .cacheControl(
                        CacheControl.maxAge(java.time.Duration.ofSeconds(60)).cachePrivate())
                .body(scoped);
    }

    @PutMapping("/brain/{tenant}/documents/{id}")
    public ResponseEntity<DocumentDto> update(
            @PathVariable("tenant") String tenant,
            @PathVariable("id") String id,
            @Valid @RequestBody DocumentUpdateRequest request,
            @RequestHeader(value = HEADER_EDITOR_ID, required = false) @Nullable String editorId,
            HttpServletRequest httpRequest) {

        DocumentDocument existing =
                documentService.findById(id).orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND));
        if (!tenant.equals(existing.getTenantId())) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND);
        }
        // RAG tri-state is applied as a separate atomic update so we can
        // distinguish "set to null" (auto) from "leave untouched" — the
        // overloaded update(...) method only carries a nullable Boolean
        // which collapses those two cases.
        applyRagEnabledOverride(id, request.getRagEnabled(), actor(httpRequest));

        // Accent color rides on the same single-field-atomic pattern —
        // keeps the update(...) overload chain stable and matches how
        // session-metadata patches handle their color field. A typed
        // enum can't distinguish "absent" from "explicit null", so
        // clearing goes through a separate boolean flag.
        if (Boolean.TRUE.equals(request.getClearColor())) {
            documentService.clearColor(id, actor(httpRequest));
        } else {
            documentService.setColor(id, request.getColor(), actor(httpRequest));
        }

        DocumentDocument updated;
        try {
            updated = documentService.update(
                    id,
                    request.getTitle(),
                    request.getTags(),
                    request.getInlineText(),
                    request.getNewPath(),
                    request.getAutoSummary(),
                    request.getSummaryDirty(),
                    /* ragEnabled handled atomically above */ null,
                    request.getMimeType(),
                    writerIdentity(httpRequest, editorId),
                    actor(httpRequest));
        } catch (DocumentService.DocumentAlreadyExistsException e) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, e.getMessage(), e);
        } catch (IllegalArgumentException e) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, e.getMessage(), e);
        }
        return ResponseEntity.ok(toDto(updated));
    }

    /**
     * Patch the soft document-lock — replaces {@code lockedFor} outright
     * with the request body. {@code null}/empty clears the lock; non-empty
     * sets it after server-side normalisation (see
     * {@link DocumentService#normalizeLockedFor}).
     *
     * <p>Separate from {@code PUT /documents/{id}} on purpose: lock state
     * is meta about who can write, not content the user is composing —
     * one call should never accidentally couple a content save with a
     * lock change. See {@code planning/document-lock-level.md} §3.2.
     */
    @PatchMapping("/brain/{tenant}/documents/{id}/lock")
    public ResponseEntity<DocumentDto> updateLock(
            @PathVariable("tenant") String tenant,
            @PathVariable("id") String id,
            @Valid @RequestBody DocumentLockRequest request,
            HttpServletRequest httpRequest) {

        DocumentDocument existing =
                documentService.findById(id).orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND));
        if (!tenant.equals(existing.getTenantId())) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND);
        }
        DocumentDocument updated = documentService.setLockedFor(id, request.getLockedFor(), actor(httpRequest));
        return ResponseEntity.ok(toDto(updated));
    }

    /**
     * Record a person's review decision (approve / reject) on one or more
     * documents. A single document and a mass selection share this call; each id
     * is decided on its own and reported in the response, so one refusal does not
     * stop the rest. Only a person decides — an agent has no tool for this.
     * See {@code specification/document-review.md}.
     */
    @PostMapping("/brain/{tenant}/documents/review")
    public DocumentReviewResponse review(
            @PathVariable("tenant") String tenant,
            @Valid @RequestBody DocumentReviewRequest request,
            HttpServletRequest httpRequest) {
        DocumentService.WriterIdentity identity = restWriterIdentity(httpRequest);
        de.mhus.vance.shared.permission.WriteActor actor = actor(httpRequest);
        List<DocumentReviewResult> results = new ArrayList<>();
        for (String id : new java.util.LinkedHashSet<>(request.getIds())) {
            results.add(reviewOne(tenant, id, request, identity, actor));
        }
        int done = (int) results.stream()
                .filter(r -> r.getOutcome() == ReviewOutcome.DONE)
                .count();
        return DocumentReviewResponse.builder()
                .results(results)
                .done(done)
                .failed(results.size() - done)
                .build();
    }

    private DocumentReviewResult reviewOne(
            String tenant,
            String id,
            DocumentReviewRequest request,
            DocumentService.WriterIdentity identity,
            de.mhus.vance.shared.permission.WriteActor actor) {
        try {
            DocumentDocument existing = documentService
                    .findById(id)
                    .filter(d -> tenant.equals(d.getTenantId()))
                    .orElse(null);
            if (existing == null) {
                return reviewResult(id, ReviewOutcome.NOT_FOUND, null, "no such document");
            }
            DocumentDocument updated =
                    documentService.decideReview(id, request.getDecision(), request.getComment(), identity, actor);
            return reviewResult(id, ReviewOutcome.DONE, updated.effectiveReviewState(), null);
        } catch (de.mhus.vance.shared.permission.PermissionDeniedException | DocumentService.ReviewDeniedException e) {
            return reviewResult(id, ReviewOutcome.DENIED, null, e.getMessage());
        } catch (DocumentService.ReviewContentChangedException e) {
            return reviewResult(id, ReviewOutcome.CHANGED, null, e.getMessage());
        } catch (IllegalArgumentException e) {
            return reviewResult(id, ReviewOutcome.NOT_FOUND, null, e.getMessage());
        } catch (RuntimeException e) {
            log.warn("review: failed for document id='{}' ({})", id, e.toString());
            return reviewResult(id, ReviewOutcome.FAILED, null, e.getMessage());
        }
    }

    private static DocumentReviewResult reviewResult(
            String id, ReviewOutcome outcome, @Nullable ReviewState state, @Nullable String message) {
        return DocumentReviewResult.builder()
                .id(id)
                .outcome(outcome)
                .reviewState(state)
                .message(message)
                .build();
    }

    /**
     * Translate a soft-lock rejection into a 409 carrying the structured
     * lock state. Web-UI fans this out as a "Document is locked. Unlock
     * first?" dialog; LLM tool-adapters re-wrap it as the
     * {@code document_locked} tool-error response.
     */
    @ExceptionHandler(DocumentService.DocumentLockedException.class)
    public ResponseEntity<Map<String, Object>> handleDocumentLocked(DocumentService.DocumentLockedException ex) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("error", "document_locked");
        body.put("blockedRole", ex.getBlockedRole().name());
        body.put(
                "lockedFor", ex.getLockedFor().stream().sorted().map(Enum::name).toList());
        body.put("message", ex.getMessage());
        return ResponseEntity.status(HttpStatus.CONFLICT).body(body);
    }

    /**
     * Build a {@link DocumentService.WriterIdentity} from the inbound REST
     * request — combines the JWT-authenticated user (via the
     * {@link de.mhus.vance.shared.permission.SecurityContext}) with the
     * client-supplied {@code X-Editor-Id} header. Used to drive the
     * live-broadcast layer's writer-skip filter and the {@code ⏺ name}
     * awareness badge. No separate display-name field exists in
     * {@code UserDocument} today, so the username doubles as both
     * {@code userId} and {@code displayName}.
     */
    /** Editor id of REST writes that carry no {@code X-Editor-Id} — still a person (login token), never an AI. */
    private static final String EDITOR_ID_REST = "_rest";

    /**
     * Identity for a document this REST surface creates on behalf of the caller.
     * Unlike {@link #writerIdentity}, a missing editor id does not mean "AI": an
     * authenticated REST call is a person (or their client), so the new document
     * starts as {@code HUMAN}. AI writes reach the service through tools, not here.
     */
    private DocumentService.WriterIdentity restWriterIdentity(HttpServletRequest request) {
        // Only the login token is a person. A script-run, integration or OAuth credential
        // acts for a program or an agent: it writes as a tool and cannot decide a review.
        boolean person = !(request.getAttribute(AccessFilterBase.ATTR_CLAIMS)
                        instanceof de.mhus.vance.shared.jwt.VanceJwtClaims claims)
                || claims.tokenType() == de.mhus.vance.shared.jwt.TokenType.ACCESS;
        return writerIdentity(request, person ? EDITOR_ID_REST : DocumentService.EDITOR_ID_TOOL);
    }

    private DocumentService.WriterIdentity writerIdentity(HttpServletRequest request, @Nullable String editorId) {
        try {
            de.mhus.vance.shared.permission.SecurityContext ctx = authority.contextOf(request);
            String username = ctx.subjectId();
            return DocumentService.WriterIdentity.of(editorId, username, username);
        } catch (RuntimeException e) {
            // Auth context not resolvable (system path, anonymous, …) —
            // fall back to editorId-only so the broadcast still happens.
            return DocumentService.WriterIdentity.of(editorId, null, null);
        }
    }

    /**
     * The mandatory {@link de.mhus.vance.shared.permission.WriteActor} for a
     * user-initiated write from this REST surface — the JWT-authenticated
     * {@link de.mhus.vance.shared.permission.SecurityContext} with
     * {@code WriteReason.USER}. DocumentService enforces authorization at the
     * source against this actor (F1 no-bypass), which is why these handlers no
     * longer re-check writes at the surface (the source runs the identical check).
     */
    private de.mhus.vance.shared.permission.WriteActor actor(HttpServletRequest request) {
        return de.mhus.vance.shared.permission.WriteActor.user(authority.contextOf(request));
    }

    /**
     * Optional REST header carrying the writer's WebSocket-connection
     * identity (the {@code editorId} from the {@code welcome} frame).
     * Forwarded to {@link DocumentService} so the live-broadcast can
     * skip the writer's own connection during local fan-out — without
     * it, the tab that just saved sees its own "extern geändert" banner.
     */
    private static final String HEADER_EDITOR_ID = "X-Editor-Id";

    // ─── sticky notes ────────────────────────────────────────────────────
    //
    // Notes are embedded in the document and come back with every GET.
    // The CRUD endpoints below are the only mutation path — clients
    // never touch DocumentDto.notes via PUT /documents/{id}. The
    // userId is taken from the authenticated request, never trusted from
    // the body, so a client can't impersonate another user.

    @PostMapping("/brain/{tenant}/documents/{id}/notes")
    public ResponseEntity<de.mhus.vance.api.documents.DocumentNoteDto> createNote(
            @PathVariable("tenant") String tenant,
            @PathVariable("id") String id,
            @Valid @RequestBody de.mhus.vance.api.documents.DocumentNoteCreateRequest request,
            @RequestHeader(value = HEADER_EDITOR_ID, required = false) @Nullable String editorId,
            HttpServletRequest httpRequest) {
        DocumentDocument existing =
                documentService.findById(id).orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND));
        if (!tenant.equals(existing.getTenantId())) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND);
        }
        String userId;
        try {
            userId = authority.contextOf(httpRequest).subjectId();
        } catch (RuntimeException e) {
            throw new ResponseStatusException(HttpStatus.UNAUTHORIZED, "No authenticated user", e);
        }
        try {
            de.mhus.vance.shared.document.DocumentNote note = documentService.addNote(
                    id, request.getText(), userId, request.getLine(), editorId, actor(httpRequest));
            return ResponseEntity.status(HttpStatus.CREATED).body(noteToDto(note));
        } catch (DocumentService.NotesLimitExceededException e) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, e.getMessage(), e);
        } catch (IllegalArgumentException e) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, e.getMessage(), e);
        }
    }

    @PutMapping("/brain/{tenant}/documents/{id}/notes/{noteId}")
    public ResponseEntity<de.mhus.vance.api.documents.DocumentNoteDto> updateNote(
            @PathVariable("tenant") String tenant,
            @PathVariable("id") String id,
            @PathVariable("noteId") String noteId,
            @Valid @RequestBody de.mhus.vance.api.documents.DocumentNoteUpdateRequest request,
            @RequestHeader(value = HEADER_EDITOR_ID, required = false) @Nullable String editorId,
            HttpServletRequest httpRequest) {
        DocumentDocument existing =
                documentService.findById(id).orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND));
        if (!tenant.equals(existing.getTenantId())) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND);
        }
        de.mhus.vance.shared.document.DocumentNote updated = documentService
                .updateNote(
                        id,
                        noteId,
                        request.getText(),
                        request.getDone(),
                        request.getLine(),
                        request.getOrder(),
                        editorId,
                        actor(httpRequest))
                .orElseThrow(() -> new ResponseStatusException(
                        HttpStatus.NOT_FOUND, "Unknown note id='" + noteId + "' on document id='" + id + "'"));
        return ResponseEntity.ok(noteToDto(updated));
    }

    @DeleteMapping("/brain/{tenant}/documents/{id}/notes/{noteId}")
    public ResponseEntity<Void> deleteNote(
            @PathVariable("tenant") String tenant,
            @PathVariable("id") String id,
            @PathVariable("noteId") String noteId,
            @RequestHeader(value = HEADER_EDITOR_ID, required = false) @Nullable String editorId,
            HttpServletRequest httpRequest) {
        DocumentDocument existing =
                documentService.findById(id).orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND));
        if (!tenant.equals(existing.getTenantId())) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND);
        }
        documentService.deleteNote(id, noteId, editorId, actor(httpRequest));
        return ResponseEntity.noContent().build();
    }

    /**
     * Two-stage delete: documents that live outside the project's
     * trash folder get soft-deleted (moved to {@code _vance/trash/}
     * via {@link DocumentService#trash}); documents already in the
     * trash get hard-deleted (row + storage blob gone). The behaviour
     * mirrors a desktop file manager — first DELETE moves to bin,
     * second DELETE on the bin entry is permanent.
     *
     * <p>Idempotent against unknown ids — returns 404 the second time.
     * Tenant cross-check identical to {@code findOne} / {@code update}:
     * the JWT's tenant must match the URL tenant must match the
     * document's tenant.
     */
    /**
     * Set / clear the document's summary. Used by the document
     * editor's caption field — single-field write keeps the payload
     * minimal compared to the larger {@code DocumentUpdateRequest}
     * path. Returns the updated DTO so the editor can refresh in
     * place.
     */
    @PutMapping("/brain/{tenant}/documents/{id}/summary")
    public DocumentDto setSummary(
            @PathVariable("tenant") String tenant,
            @PathVariable("id") String id,
            @Valid @RequestBody DocumentSummaryRequest request,
            HttpServletRequest httpRequest) {

        DocumentDocument existing =
                documentService.findById(id).orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND));
        if (!tenant.equals(existing.getTenantId())) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND);
        }
        documentService.setSummary(id, request.getSummary(), actor(httpRequest));
        DocumentDocument refreshed =
                documentService.findById(id).orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND));
        return toDto(refreshed);
    }

    @DeleteMapping("/brain/{tenant}/documents/{id}")
    public ResponseEntity<Void> delete(
            @PathVariable("tenant") String tenant,
            @PathVariable("id") String id,
            @RequestHeader(value = HEADER_EDITOR_ID, required = false) @Nullable String editorId,
            HttpServletRequest httpRequest) {
        DocumentDocument existing =
                documentService.findById(id).orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND));
        if (!tenant.equals(existing.getTenantId())) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND);
        }
        DocumentService.WriterIdentity identity = writerIdentity(httpRequest, editorId);
        if (DocumentService.isTrash(existing.getPath())) {
            documentService.delete(id, identity, actor(httpRequest));
        } else {
            documentService.trash(id, identity, actor(httpRequest));
        }
        return ResponseEntity.noContent().build();
    }

    /**
     * Stream a ZIP of the requested documents, one entry per document keyed
     * by its path so the (virtual) folder structure is preserved.
     *
     * <p>The archive is written directly onto the response output stream via
     * {@link ZipOutputStream} — content is copied one document at a time
     * through {@link DocumentService#loadContent}, which itself streams — so
     * neither heap nor disk holds the full archive. Every id is resolved and
     * {@code READ}-authorized <em>before</em> the body starts: once bytes are
     * flushed the status is committed and a late failure could only produce a
     * corrupt download, so access errors surface as a clean status here.
     */
    @PostMapping("/brain/{tenant}/documents/export")
    public ResponseEntity<StreamingResponseBody> export(
            @PathVariable("tenant") String tenant,
            @RequestParam("projectId") String projectId,
            @Valid @RequestBody DocumentExportRequest request,
            HttpServletRequest httpRequest) {

        List<String> ids = request.getIds() == null ? List.of() : request.getIds();
        List<String> folders = request.getFolders() == null ? List.of() : request.getFolders();
        if (ids.isEmpty() && folders.isEmpty()) {
            throw new ResponseStatusException(
                    HttpStatus.BAD_REQUEST, "Nothing to export — provide ids and/or folders.");
        }

        // Union of explicit ids and folder expansions, de-duplicated by id and
        // READ-authorized. Insertion order (ids first, then folder members) is
        // preserved for a stable archive layout.
        Map<String, DocumentDocument> byId = new LinkedHashMap<>();
        for (String id : ids) {
            DocumentDocument doc = documentService
                    .findById(id)
                    .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "Document not found: " + id));
            if (!tenant.equals(doc.getTenantId()) || !projectId.equals(doc.getProjectId())) {
                throw new ResponseStatusException(HttpStatus.NOT_FOUND, "Document not found: " + id);
            }
            if (byId.putIfAbsent(doc.getId(), doc) == null) {
                authority.enforce(
                        httpRequest, new Resource.Document(tenant, doc.getProjectId(), doc.getPath()), Action.READ);
            }
        }
        for (String folder : folders) {
            for (DocumentDocument doc : documentService.listUnderFolder(tenant, projectId, folder)) {
                if (byId.putIfAbsent(doc.getId(), doc) == null) {
                    authority.enforce(
                            httpRequest, new Resource.Document(tenant, doc.getProjectId(), doc.getPath()), Action.READ);
                }
            }
        }
        List<DocumentDocument> docs = new ArrayList<>(byId.values());

        StreamingResponseBody body = out -> {
            try (ZipOutputStream zip = new ZipOutputStream(out)) {
                for (DocumentDocument doc : docs) {
                    zip.putNextEntry(new ZipEntry(zipEntryName(doc.getPath())));
                    try (InputStream in = documentService.loadContent(doc)) {
                        in.transferTo(zip);
                    } catch (RuntimeException e) {
                        // One unreadable document must not abort the whole
                        // archive: log and leave a (possibly empty) entry
                        // rather than corrupting the ZIP mid-stream.
                        log.warn("export: failed to stream content for {} ({})", doc.getId(), e.toString());
                    }
                    zip.closeEntry();
                }
            }
        };

        return ResponseEntity.ok()
                .header(HttpHeaders.CONTENT_DISPOSITION, "attachment; filename=\"documents.zip\"")
                .contentType(new MediaType("application", "zip"))
                .body(body);
    }

    /**
     * Document path → ZIP entry name. Document paths already use {@code '/'}
     * as the folder separator, which is exactly the ZIP convention; we only
     * strip a leading slash and guard against a blank name.
     */
    private static String zipEntryName(String path) {
        String p = path.startsWith("/") ? path.substring(1) : path;
        return p.isBlank() ? "unnamed" : p;
    }

    /** Hard guards against pathological archives (zip bombs). */
    private static final int UNPACK_MAX_ENTRIES = 5000;

    private static final long UNPACK_MAX_TOTAL_BYTES = 512L * 1024 * 1024; // 512 MiB

    /**
     * Extract a ZIP document into individual documents under a sibling folder
     * named after the archive ({@code notes/a.zip} → {@code notes/a/…}).
     *
     * <p>Streamed end to end: {@link ZipInputStream} over the archive's
     * content stream (no central-directory seek, so no temp file), each entry
     * piped straight into {@link DocumentService#create} (which streams into
     * storage). Only one entry's worth of bytes is in flight at a time.
     *
     * <p>Safety: entry names are sanitised against path traversal (zip-slip);
     * existing target documents are skipped (not overwritten); entry count and
     * total uncompressed size are capped. Writes are authorised inside
     * {@code create} ({@code Action.CREATE}); reading the archive requires
     * {@code READ} on the archive document, enforced up front.
     */
    @PostMapping("/brain/{tenant}/documents/{id}/unpack")
    public ResponseEntity<DocumentUnpackResponse> unpack(
            @PathVariable("tenant") String tenant,
            @PathVariable("id") String id,
            @RequestParam("projectId") String projectId,
            HttpServletRequest httpRequest) {

        DocumentDocument zip =
                documentService.findById(id).orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND));
        if (!tenant.equals(zip.getTenantId()) || !projectId.equals(zip.getProjectId())) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND);
        }
        authority.enforce(httpRequest, new Resource.Document(tenant, zip.getProjectId(), zip.getPath()), Action.READ);

        String zipPath = zip.getPath();
        if (!looksLikeZip(zipPath, zip.getMimeType())) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Not a ZIP archive: " + zipPath);
        }
        String targetFolder = unpackTargetFolder(zipPath);
        String username = (String) httpRequest.getAttribute(AccessFilterBase.ATTR_USERNAME);

        int extracted = 0;
        List<String> skipped = new ArrayList<>();
        List<String> failed = new ArrayList<>();
        boolean truncated = false;

        // Counting wrapper: bytes accumulate across all entries so the size
        // guard bounds the whole archive, not just a single member.
        long[] total = {0L};
        try (InputStream raw = documentService.loadContent(zip);
                InputStream counting = new FilterInputStream(raw) {
                    @Override
                    public int read() throws IOException {
                        int b = super.read();
                        if (b != -1) total[0]++;
                        return b;
                    }

                    @Override
                    public int read(byte[] b, int off, int len) throws IOException {
                        int n = super.read(b, off, len);
                        if (n > 0) total[0] += n;
                        return n;
                    }
                };
                ZipInputStream zin = new ZipInputStream(counting)) {

            ZipEntry entry;
            while ((entry = zin.getNextEntry()) != null) {
                if (extracted + skipped.size() + failed.size() >= UNPACK_MAX_ENTRIES) {
                    truncated = true;
                    break;
                }
                if (entry.isDirectory()) {
                    zin.closeEntry();
                    continue;
                }
                String safe = safeUnpackPath(targetFolder, entry.getName());
                if (safe == null) {
                    failed.add(entry.getName());
                    zin.closeEntry();
                    continue;
                }
                try {
                    documentService.create(
                            tenant,
                            projectId,
                            safe,
                            null,
                            null,
                            null,
                            closeShield(zin),
                            username,
                            null,
                            null,
                            restWriterIdentity(httpRequest),
                            actor(httpRequest));
                    extracted++;
                } catch (DocumentService.DocumentAlreadyExistsException e) {
                    skipped.add(safe);
                } catch (RuntimeException e) {
                    log.warn("unpack: failed to create {} from {} ({})", safe, zipPath, e.toString());
                    failed.add(safe);
                }
                zin.closeEntry();
                if (total[0] > UNPACK_MAX_TOTAL_BYTES) {
                    truncated = true;
                    break;
                }
            }
        } catch (IOException e) {
            throw new ResponseStatusException(
                    HttpStatus.BAD_REQUEST, "Failed to read ZIP archive: " + e.getMessage(), e);
        }

        return ResponseEntity.ok(DocumentUnpackResponse.builder()
                .targetFolder(targetFolder)
                .extracted(extracted)
                .skipped(skipped)
                .failed(failed)
                .truncated(truncated)
                .build());
    }

    private static boolean looksLikeZip(String path, @Nullable String mime) {
        if (path.toLowerCase().endsWith(".zip")) return true;
        return mime != null
                && (mime.equalsIgnoreCase("application/zip") || mime.equalsIgnoreCase("application/x-zip-compressed"));
    }

    /** {@code notes/archive.zip} → {@code notes/archive} (sibling folder). */
    private static String unpackTargetFolder(String zipPath) {
        String p = zipPath.startsWith("/") ? zipPath.substring(1) : zipPath;
        int slash = p.lastIndexOf('/');
        String dir = slash >= 0 ? p.substring(0, slash) : "";
        String name = slash >= 0 ? p.substring(slash + 1) : p;
        int dot = name.toLowerCase().lastIndexOf(".zip");
        String base = dot > 0 ? name.substring(0, dot) : name;
        return dir.isEmpty() ? base : dir + "/" + base;
    }

    /**
     * Join a sanitised entry name onto the target folder. Returns {@code null}
     * for unsafe entries (absolute paths, {@code ..} traversal, empty) so the
     * caller can reject them — a zip-slip guard.
     */
    private static @Nullable String safeUnpackPath(String base, String entryName) {
        String n = entryName.replace('\\', '/');
        Deque<String> parts = new ArrayDeque<>();
        for (String seg : n.split("/")) {
            if (seg.isEmpty() || seg.equals(".")) continue;
            if (seg.equals("..")) return null; // traversal → reject the entry
            parts.add(seg);
        }
        if (parts.isEmpty()) return null;
        return base + "/" + String.join("/", parts);
    }

    /**
     * Wrap a stream so {@code close()} is a no-op. {@code create} consumes the
     * per-entry stream to its (entry-)EOF; without the shield it would close
     * the shared {@link ZipInputStream} and abort the remaining entries.
     */
    private static InputStream closeShield(InputStream in) {
        return new FilterInputStream(in) {
            @Override
            public void close() {
                /* keep the underlying ZipInputStream open */
            }
        };
    }

    // ──────────────────── Duplicate ────────────────────

    /**
     * Upper bound on the running copy number. A folder holding this many
     * copies of one document is a runaway loop, not a use case — refusing
     * beats scanning forever, and the message names the limit.
     */
    private static final int DUPLICATE_MAX_INDEX = 999;

    /** Trailing {@code " copy <n>"} on a file stem — the marker this endpoint writes. */
    private static final Pattern DUPLICATE_SUFFIX = Pattern.compile(" copy \\d+$");

    /**
     * Copy a document next to itself: same folder, name suffixed with a free
     * running {@code copy <n>} ({@code notes/ch1.md} → {@code notes/ch1 copy 1.md}).
     *
     * <p>The free number is found here rather than in the client on purpose:
     * the browser only ever holds one page of one folder, so a client-side
     * guess would collide with any sibling it has not loaded. An existing
     * {@code copy <n>} on the source is stripped first, so duplicating a
     * duplicate yields {@code copy 2} rather than {@code copy 1 copy 1}.
     *
     * <p>Content is streamed ({@link DocumentService#loadContent}) rather than
     * read as a string, so a binary document duplicates byte for byte.
     * {@code READ} on the source is enforced here; {@code CREATE} on the new
     * path is enforced inside {@link DocumentService#create}.
     */
    @PostMapping("/brain/{tenant}/documents/{id}/duplicate")
    public ResponseEntity<DocumentDto> duplicate(
            @PathVariable("tenant") String tenant,
            @PathVariable("id") String id,
            @RequestParam("projectId") String projectId,
            HttpServletRequest httpRequest) {

        DocumentDocument source =
                documentService.findById(id).orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND));
        if (!tenant.equals(source.getTenantId()) || !projectId.equals(source.getProjectId())) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND);
        }
        authority.enforce(
                httpRequest, new Resource.Document(tenant, source.getProjectId(), source.getPath()), Action.READ);

        String basePath = stripDuplicateSuffix(source.getPath());
        String targetPath = null;
        int index = 0;
        for (int i = 1; i <= DUPLICATE_MAX_INDEX; i++) {
            String candidate = duplicatePath(basePath, i);
            if (documentService.findByPath(tenant, projectId, candidate).isEmpty()) {
                targetPath = candidate;
                index = i;
                break;
            }
        }
        if (targetPath == null) {
            throw new ResponseStatusException(
                    HttpStatus.CONFLICT,
                    "No free copy name for '" + source.getPath() + "' — tried 1.." + DUPLICATE_MAX_INDEX + ".");
        }

        String username = (String) httpRequest.getAttribute(AccessFilterBase.ATTR_USERNAME);
        DocumentDocument created;
        try (InputStream content = documentService.loadContent(source)) {
            created = documentService.create(
                    tenant,
                    projectId,
                    targetPath,
                    duplicateTitle(source.getTitle(), index),
                    source.getTags(),
                    source.getMimeType(),
                    content,
                    username,
                    source.isAutoSummary() ? Boolean.TRUE : Boolean.FALSE,
                    source.getRagEnabled(),
                    restWriterIdentity(httpRequest),
                    DocumentReviewPolicy.forDerivedCopy(source.effectiveReviewState()),
                    actor(httpRequest));
        } catch (DocumentService.DocumentAlreadyExistsException e) {
            // Lost a race against a concurrent write to the same free name.
            throw new ResponseStatusException(HttpStatus.CONFLICT, e.getMessage(), e);
        } catch (IllegalArgumentException e) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, e.getMessage(), e);
        } catch (IOException e) {
            log.warn("Duplicate failed for tenant='{}' project='{}' path='{}'", tenant, projectId, source.getPath(), e);
            throw new ResponseStatusException(HttpStatus.INTERNAL_SERVER_ERROR, "Failed to read document content.", e);
        }
        return ResponseEntity.status(HttpStatus.CREATED).body(toDto(created));
    }

    /**
     * Insert {@code " copy <index>"} before the file extension:
     * {@code notes/ch1.md} → {@code notes/ch1 copy 1.md}.
     *
     * <p>The suffix goes before the extension, not after the whole name, so the
     * duplicate keeps the type its extension declares — kind dispatch, codecs
     * and syntax highlighting all read it. A dot-file ({@code .gitignore}) has
     * no extension to preserve and gets the suffix appended.
     */
    static String duplicatePath(String path, int index) {
        int slash = path.lastIndexOf('/');
        String dir = slash >= 0 ? path.substring(0, slash + 1) : "";
        String name = slash >= 0 ? path.substring(slash + 1) : path;
        int dot = name.lastIndexOf('.');
        String stem = dot > 0 ? name.substring(0, dot) : name;
        String ext = dot > 0 ? name.substring(dot) : "";
        return dir + stem + " copy " + index + ext;
    }

    /** Drop a trailing {@code " copy <n>"} from the file stem, if present. */
    static String stripDuplicateSuffix(String path) {
        int slash = path.lastIndexOf('/');
        String dir = slash >= 0 ? path.substring(0, slash + 1) : "";
        String name = slash >= 0 ? path.substring(slash + 1) : path;
        int dot = name.lastIndexOf('.');
        String stem = dot > 0 ? name.substring(0, dot) : name;
        String ext = dot > 0 ? name.substring(dot) : "";
        return dir + DUPLICATE_SUFFIX.matcher(stem).replaceFirst("") + ext;
    }

    /**
     * The duplicate's display title. Kept in step with the file name because
     * the document lists show the title, not the path — two rows reading
     * "Meeting Notes" would be indistinguishable. A titleless document stays
     * titleless (the list falls back to the file name, which already differs).
     */
    private static @Nullable String duplicateTitle(@Nullable String title, int index) {
        if (title == null || title.isBlank()) return title;
        return DUPLICATE_SUFFIX.matcher(title).replaceFirst("") + " copy " + index;
    }

    // ──────────────────── Chunked move ────────────────────

    private static final int MOVE_CHUNK_MAX = 1000;

    private enum MoveOutcome {
        MOVED,
        SKIPPED,
        NOOP
    }

    /**
     * Move one bounded chunk of the selection to {@code targetFolder}. The
     * client drives the loop (progress + cancel between chunks); the server
     * skips anything it cannot move (no WRITE, collision, or folder cycle).
     *
     * <p>Explicit {@code ids} not inside a selected folder are moved on the
     * first call (blank cursor). {@code folders} are keyset-scanned by path via
     * {@link DocumentService#listUnderFoldersAfter}: the returned {@code cursor}
     * must be passed back on each call. Moved documents leave the prefix and the
     * cursor advances past skipped ones, so the loop is O(N) and terminates when
     * {@code done} is true — no re-scanning, no runaway.
     */
    @PostMapping("/brain/{tenant}/documents/move-chunk")
    public DocumentMoveChunkResponse moveChunk(
            @PathVariable("tenant") String tenant,
            @RequestParam("projectId") String projectId,
            @Valid @RequestBody DocumentMoveChunkRequest request,
            @RequestHeader(value = HEADER_EDITOR_ID, required = false) @Nullable String editorId,
            HttpServletRequest httpRequest) {

        String target = normalizeMoveFolder(request.getTargetFolder());
        String targetProject = (request.getTargetProjectId() == null
                        || request.getTargetProjectId().isBlank())
                ? projectId
                : request.getTargetProjectId();
        boolean crossProject = !targetProject.equals(projectId);
        boolean keepArchives = !Boolean.FALSE.equals(request.getKeepArchives());
        int limit = Math.max(1, Math.min(request.getLimit() == null ? 25 : request.getLimit(), MOVE_CHUNK_MAX));
        // Selected folders, cycle-guarded: a folder whose target would land
        // inside itself is dropped entirely (its members are never scanned).
        // Across projects nothing can cycle — the destination is another tree.
        List<String> folders = new ArrayList<>();
        if (request.getFolders() != null) {
            for (String f : request.getFolders()) {
                String norm = normalizeFolderPrefixTrailing(f);
                if (!norm.isEmpty() && (crossProject || !moveWouldCycle(norm, target))) folders.add(norm);
            }
        }

        DocumentService.WriterIdentity writer = writerIdentity(httpRequest, editorId);
        int moved = 0;
        int skipped = 0;

        // First call: explicit ids that are not covered by a selected folder.
        boolean firstCall = request.getCursor() == null || request.getCursor().isBlank();
        if (firstCall && request.getIds() != null) {
            for (String id : request.getIds()) {
                DocumentDocument doc = documentService.findById(id).orElse(null);
                if (doc == null
                        || !tenant.equals(doc.getTenantId())
                        || !projectId.equals(doc.getProjectId())
                        || isUnderAnyFolder(doc.getPath(), folders)) {
                    continue;
                }
                String explicit = explicitTargetPath(request.getTargetName(), request.getIds(), folders, target);
                MoveOutcome o = tryMoveDoc(
                        tenant,
                        doc,
                        targetProject,
                        explicit != null ? explicit : moveNewPath(doc, folders, target),
                        keepArchives,
                        writer,
                        httpRequest);
                if (o == MoveOutcome.MOVED) moved++;
                else if (o == MoveOutcome.SKIPPED) skipped++;
            }
        }

        // Folder scan: one keyset page after the cursor.
        String cursor = request.getCursor();
        boolean done = true;
        if (!folders.isEmpty()) {
            List<DocumentDocument> batch =
                    documentService.listUnderFoldersAfter(tenant, projectId, folders, cursor, limit);
            for (DocumentDocument doc : batch) {
                cursor = doc.getPath();
                MoveOutcome o = tryMoveDoc(
                        tenant,
                        doc,
                        targetProject,
                        moveNewPath(doc, folders, target),
                        keepArchives,
                        writer,
                        httpRequest);
                if (o == MoveOutcome.MOVED) moved++;
                else if (o == MoveOutcome.SKIPPED) skipped++;
            }
            done = batch.size() < limit;
        }

        return DocumentMoveChunkResponse.builder()
                .moved(moved)
                .skipped(skipped)
                .cursor(done ? null : cursor)
                .done(done)
                .build();
    }

    private MoveOutcome tryMoveDoc(
            String tenant,
            DocumentDocument doc,
            String targetProjectId,
            String newPath,
            boolean keepArchives,
            DocumentService.WriterIdentity writer,
            HttpServletRequest httpRequest) {
        boolean crossProject = !targetProjectId.equals(doc.getProjectId());
        if (!crossProject && newPath.equals(doc.getPath())) return MoveOutcome.NOOP;
        if (!authority.check(
                httpRequest, new Resource.Document(tenant, doc.getProjectId(), doc.getPath()), Action.WRITE)) {
            return MoveOutcome.SKIPPED;
        }
        if (crossProject) {
            // CREATE on the destination, like copy: the caller must be allowed
            // to put a document there, not only to take it from here.
            if (!authority.check(httpRequest, new Resource.Document(tenant, targetProjectId, newPath), Action.CREATE)) {
                return MoveOutcome.SKIPPED;
            }
            String fromProject = doc.getProjectId();
            try {
                documentService.moveToProject(
                        doc.getId(), targetProjectId, newPath, keepArchives, writer, actor(httpRequest));
            } catch (DocumentService.DocumentAlreadyExistsException
                    | DocumentService.DocumentLockedException
                    | IllegalArgumentException e) {
                return MoveOutcome.SKIPPED;
            }
            // The row is already re-homed; a failing RAG cleanup must not turn
            // a completed move into a reported failure. The stale chunks are
            // then a leftover, logged for the operator.
            try {
                projectRagService.purgeDocument(tenant, fromProject, doc.getId());
            } catch (RuntimeException e) {
                log.warn(
                        "Moved document id='{}' out of '{}' but its RAG chunks could not be purged: {}",
                        doc.getId(),
                        fromProject,
                        e.toString());
            }
            return MoveOutcome.MOVED;
        }
        try {
            documentService.update(
                    doc.getId(), null, null, null, newPath, null, null, null, null, writer, actor(httpRequest));
            return MoveOutcome.MOVED;
        } catch (DocumentService.DocumentAlreadyExistsException | IllegalArgumentException e) {
            return MoveOutcome.SKIPPED;
        }
    }

    /**
     * Destination path of the single explicit document when the caller named a
     * new file, otherwise {@code null}. Several documents or a folder selection
     * cannot share one name, so the name is then ignored. A name with a slash
     * is a path, not a name — rejected rather than silently creating folders;
     * so are {@code .} and {@code ..}, as {@code rename-chunk} does.
     */
    private static @Nullable String explicitTargetPath(
            @Nullable String targetName, @Nullable List<String> ids, List<String> folders, String targetFolder) {
        if (targetName == null || targetName.isBlank()) return null;
        if (ids == null || ids.size() != 1 || !folders.isEmpty()) return null;
        String name = targetName.trim();
        if (name.contains("/") || name.contains("\\") || name.equals(".") || name.equals("..")) {
            throw new ResponseStatusException(
                    HttpStatus.BAD_REQUEST, "targetName must be a plain file name (no '/', '\\', '.' or '..')");
        }
        return targetFolder.isEmpty() ? name : targetFolder + "/" + name;
    }

    /** Target folder for a document being moved, folder structure preserved. */
    private static String moveNewPath(DocumentDocument doc, List<String> folders, String target) {
        String path = doc.getPath();
        // Longest matching selected folder wins → keep the folder name + the
        // substructure below it under the target.
        String best = null;
        for (String f : folders) {
            if (path.startsWith(f) && (best == null || f.length() > best.length())) best = f;
        }
        if (best != null) {
            String trimmed = best.substring(0, best.length() - 1); // drop trailing '/'
            int slash = trimmed.lastIndexOf('/');
            String parent = slash >= 0 ? trimmed.substring(0, slash + 1) : "";
            String relative = path.substring(parent.length()); // foldername/.../file
            return target.isEmpty() ? relative : target + "/" + relative;
        }
        // Explicit doc not under a selected folder → basename move.
        int slash = path.lastIndexOf('/');
        String base = slash >= 0 ? path.substring(slash + 1) : path;
        return target.isEmpty() ? base : target + "/" + base;
    }

    private static boolean isUnderAnyFolder(String path, List<String> folders) {
        for (String f : folders) {
            if (path.startsWith(f)) return true;
        }
        return false;
    }

    /** A move cycles when the destination sits inside the folder being moved. */
    private static boolean moveWouldCycle(String folderPrefix, String target) {
        String targetPrefix = target.isEmpty() ? "" : target + "/";
        return !targetPrefix.isEmpty() && targetPrefix.startsWith(folderPrefix);
    }

    /** Normalise a destination folder: no leading/trailing slashes ("" = root). */
    private static String normalizeMoveFolder(@Nullable String raw) {
        String t = raw == null ? "" : raw.trim();
        return t.replaceAll("^/+", "").replaceAll("/+$", "");
    }

    /** Normalise a source folder prefix to a single trailing slash. */
    private static String normalizeFolderPrefixTrailing(@Nullable String raw) {
        String t = raw == null ? "" : raw.trim();
        t = t.replaceAll("^/+", "").replaceAll("/+$", "");
        return t.isEmpty() ? "" : t + "/";
    }

    // ──────────────────── Chunked copy ────────────────────

    /**
     * Copy one bounded chunk of the selection to {@code targetFolder} in
     * {@code targetProjectId} (defaults to the source project). The client
     * drives the loop (progress + cancel between chunks); the server skips
     * anything it cannot copy (no READ on the source, no CREATE on the
     * destination, or a name collision in the target).
     *
     * <p>With {@code overwrite} a collision is no longer a skip: the existing
     * target document is rewritten in place instead. That is an edit of the
     * target — it needs {@code WRITE} there and honours the document lock, so
     * a protected target keeps being skipped. Rewritten documents are counted
     * as {@code overwritten}, not {@code copied}.
     *
     * <p>Explicit {@code ids} not inside a selected folder are copied on the
     * first call (blank cursor). {@code folders} are keyset-scanned by path
     * via {@link DocumentService#listUnderFoldersAfter}: the returned
     * {@code cursor} must be passed back on each call. Unlike move, copied
     * documents stay in place, so the cursor simply advances past processed
     * ones and the loop is O(N) and terminates when {@code done} is true.
     */
    @PostMapping("/brain/{tenant}/documents/copy-chunk")
    public DocumentCopyChunkResponse copyChunk(
            @PathVariable("tenant") String tenant,
            @RequestParam("projectId") String projectId,
            @Valid @RequestBody DocumentCopyChunkRequest request,
            @RequestHeader(value = HEADER_EDITOR_ID, required = false) @Nullable String editorId,
            HttpServletRequest httpRequest) {

        String targetProject = (request.getTargetProjectId() == null
                        || request.getTargetProjectId().isBlank())
                ? projectId
                : request.getTargetProjectId();
        String target = normalizeMoveFolder(request.getTargetFolder());
        int limit = Math.max(1, Math.min(request.getLimit() == null ? 25 : request.getLimit(), MOVE_CHUNK_MAX));
        List<String> folders = new ArrayList<>();
        if (request.getFolders() != null) {
            for (String f : request.getFolders()) {
                String norm = normalizeFolderPrefixTrailing(f);
                if (!norm.isEmpty()) folders.add(norm);
            }
        }

        boolean overwrite = Boolean.TRUE.equals(request.getOverwrite());

        DocumentService.WriterIdentity writer = writerIdentity(httpRequest, editorId);
        int copied = 0;
        int overwritten = 0;
        int skipped = 0;

        // First call: explicit ids that are not covered by a selected folder.
        boolean firstCall = request.getCursor() == null || request.getCursor().isBlank();
        if (firstCall && request.getIds() != null) {
            for (String id : request.getIds()) {
                DocumentDocument doc = documentService.findById(id).orElse(null);
                if (doc == null
                        || !tenant.equals(doc.getTenantId())
                        || !projectId.equals(doc.getProjectId())
                        || isUnderAnyFolder(doc.getPath(), folders)) {
                    continue;
                }
                String explicit = explicitTargetPath(request.getTargetName(), request.getIds(), folders, target);
                CopyOutcome o = tryCopyDoc(
                        tenant,
                        doc,
                        targetProject,
                        explicit != null ? explicit : moveNewPath(doc, folders, target),
                        overwrite,
                        writer,
                        httpRequest);
                if (o == CopyOutcome.COPIED) copied++;
                else if (o == CopyOutcome.OVERWRITTEN) overwritten++;
                else if (o == CopyOutcome.SKIPPED) skipped++;
            }
        }

        // Folder scan: one keyset page after the cursor.
        String cursor = request.getCursor();
        boolean done = true;
        if (!folders.isEmpty()) {
            List<DocumentDocument> batch =
                    documentService.listUnderFoldersAfter(tenant, projectId, folders, cursor, limit);
            for (DocumentDocument doc : batch) {
                cursor = doc.getPath();
                CopyOutcome o = tryCopyDoc(
                        tenant, doc, targetProject, moveNewPath(doc, folders, target), overwrite, writer, httpRequest);
                if (o == CopyOutcome.COPIED) copied++;
                else if (o == CopyOutcome.OVERWRITTEN) overwritten++;
                else if (o == CopyOutcome.SKIPPED) skipped++;
            }
            done = batch.size() < limit;
        }

        return DocumentCopyChunkResponse.builder()
                .copied(copied)
                .overwritten(overwritten)
                .skipped(skipped)
                .cursor(done ? null : cursor)
                .done(done)
                .build();
    }

    /**
     * Copy a single document into {@code targetProjectId} at {@code newPath}.
     * Requires READ on the source and CREATE on the destination; skips on
     * collision or any other failure.
     *
     * <p>With {@code overwrite} an occupied destination is rewritten instead
     * of skipped. That path asks {@code WRITE} rather than {@code CREATE} —
     * the caller is editing an existing document, and a permission model that
     * grants edits without creates would otherwise reject a write it allows.
     * The document lock is enforced by {@code replaceContent} and turns into a
     * skip here, so a chunk never dies on one protected target.
     */
    private CopyOutcome tryCopyDoc(
            String tenant,
            DocumentDocument doc,
            String targetProjectId,
            String newPath,
            boolean overwrite,
            DocumentService.WriterIdentity writer,
            HttpServletRequest httpRequest) {
        // READ on the source — the caller must be allowed to read what they copy.
        if (!authority.check(
                httpRequest, new Resource.Document(tenant, doc.getProjectId(), doc.getPath()), Action.READ)) {
            return CopyOutcome.SKIPPED;
        }

        DocumentDocument existing = overwrite
                ? documentService.findByPath(tenant, targetProjectId, newPath).orElse(null)
                : null;
        if (existing != null) {
            // Copying a document onto itself is the one collision overwrite
            // must not resolve: it would rewrite the source with its own bytes
            // and burn an archive slot for nothing.
            if (existing.getId() != null && existing.getId().equals(doc.getId())) {
                return CopyOutcome.SKIPPED;
            }
            if (!authority.check(httpRequest, new Resource.Document(tenant, targetProjectId, newPath), Action.WRITE)) {
                return CopyOutcome.SKIPPED;
            }
            try {
                String content = documentService.readContent(doc);
                documentService.replaceContent(
                        existing.getId(),
                        new java.io.ByteArrayInputStream(content.getBytes(java.nio.charset.StandardCharsets.UTF_8)),
                        doc.getMimeType(),
                        writer,
                        actor(httpRequest));
                return CopyOutcome.OVERWRITTEN;
            } catch (DocumentService.DocumentLockedException | IllegalArgumentException e) {
                return CopyOutcome.SKIPPED;
            }
        }

        // CREATE on the destination — the caller must be allowed to create in
        // the target project / path.
        if (!authority.check(httpRequest, new Resource.Document(tenant, targetProjectId, newPath), Action.CREATE)) {
            return CopyOutcome.SKIPPED;
        }
        try {
            String content = documentService.readContent(doc);
            documentService.create(
                    tenant,
                    targetProjectId,
                    newPath,
                    doc.getTitle(),
                    doc.getTags(),
                    doc.getMimeType(),
                    new java.io.ByteArrayInputStream(content.getBytes(java.nio.charset.StandardCharsets.UTF_8)),
                    writer.userId(),
                    doc.isAutoSummary() ? Boolean.TRUE : Boolean.FALSE,
                    doc.getRagEnabled(),
                    restWriterIdentity(httpRequest),
                    DocumentReviewPolicy.forDerivedCopy(doc.effectiveReviewState()),
                    actor(httpRequest));
            return CopyOutcome.COPIED;
        } catch (DocumentService.DocumentAlreadyExistsException | IllegalArgumentException e) {
            return CopyOutcome.SKIPPED;
        }
    }

    private enum CopyOutcome {
        COPIED,
        OVERWRITTEN,
        SKIPPED
    }

    // ──────────────────── Chunked trash ────────────────────

    /**
     * Move one bounded chunk of the selection to the trash — the delete
     * counterpart of {@link #moveChunk}. Same client-driven loop and keyset
     * cursor: explicit {@code ids} not inside a selected folder are trashed on
     * the first call (blank cursor); {@code folders} are keyset-scanned by path
     * and the client passes {@code cursor} back until {@code done}. The server
     * skips anything it cannot delete (no {@code DELETE} permission, reserved /
     * privileged documents). Trashed documents move to the trash prefix and
     * thus leave the folder scan, so the loop is O(N) and terminates.
     */
    @PostMapping("/brain/{tenant}/documents/trash-chunk")
    public DocumentTrashChunkResponse trashChunk(
            @PathVariable("tenant") String tenant,
            @RequestParam("projectId") String projectId,
            @Valid @RequestBody DocumentTrashChunkRequest request,
            @RequestHeader(value = HEADER_EDITOR_ID, required = false) @Nullable String editorId,
            HttpServletRequest httpRequest) {

        int limit = Math.max(1, Math.min(request.getLimit() == null ? 25 : request.getLimit(), MOVE_CHUNK_MAX));
        List<String> folders = new ArrayList<>();
        if (request.getFolders() != null) {
            for (String f : request.getFolders()) {
                String norm = normalizeFolderPrefixTrailing(f);
                if (!norm.isEmpty()) folders.add(norm);
            }
        }

        DocumentService.WriterIdentity writer = writerIdentity(httpRequest, editorId);
        int trashed = 0;
        int skipped = 0;

        boolean firstCall = request.getCursor() == null || request.getCursor().isBlank();
        if (firstCall && request.getIds() != null) {
            for (String id : request.getIds()) {
                DocumentDocument doc = documentService.findById(id).orElse(null);
                if (doc == null
                        || !tenant.equals(doc.getTenantId())
                        || !projectId.equals(doc.getProjectId())
                        || isUnderAnyFolder(doc.getPath(), folders)) {
                    continue;
                }
                if (tryTrashDoc(tenant, doc, writer, httpRequest)) trashed++;
                else skipped++;
            }
        }

        String cursor = request.getCursor();
        boolean done = true;
        if (!folders.isEmpty()) {
            List<DocumentDocument> batch =
                    documentService.listUnderFoldersAfter(tenant, projectId, folders, cursor, limit);
            for (DocumentDocument doc : batch) {
                cursor = doc.getPath();
                if (tryTrashDoc(tenant, doc, writer, httpRequest)) trashed++;
                else skipped++;
            }
            done = batch.size() < limit;
        }

        return DocumentTrashChunkResponse.builder()
                .trashed(trashed)
                .skipped(skipped)
                .cursor(done ? null : cursor)
                .done(done)
                .build();
    }

    // ──────────────────── Chunked rename ────────────────────

    /**
     * Rename a document or a (virtual) folder. A {@code path} ending in
     * {@code '/'} renames the folder as a prefix substitution over every
     * document beneath it — the same client-driven, cursor-paged chunk loop as
     * {@link #moveChunk}, with per-document {@code WRITE} checks (skip what you
     * can't write). Any other {@code path} renames a single document and
     * completes in one call. Renaming physically rewrites each document's path,
     * so it honours per-document permissions rather than treating the folder as
     * an ownable entity.
     */
    @PostMapping("/brain/{tenant}/documents/rename-chunk")
    public DocumentRenameChunkResponse renameChunk(
            @PathVariable("tenant") String tenant,
            @RequestParam("projectId") String projectId,
            @Valid @RequestBody DocumentRenameChunkRequest request,
            @RequestHeader(value = HEADER_EDITOR_ID, required = false) @Nullable String editorId,
            HttpServletRequest httpRequest) {

        String newName = request.getNewName().trim();
        if (newName.isEmpty() || newName.contains("/") || newName.equals(".") || newName.equals("..")) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Invalid new name: " + request.getNewName());
        }
        String path = request.getPath().trim();
        DocumentService.WriterIdentity writer = writerIdentity(httpRequest, editorId);

        // Single-document rename (path is not a folder prefix).
        if (!path.endsWith("/")) {
            DocumentDocument doc = documentService
                    .findByPath(tenant, projectId, path)
                    .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND));
            int slash = path.lastIndexOf('/');
            String parent = slash >= 0 ? path.substring(0, slash + 1) : "";
            MoveOutcome o = tryMoveDoc(tenant, doc, doc.getProjectId(), parent + newName, true, writer, httpRequest);
            return DocumentRenameChunkResponse.builder()
                    .renamed(o == MoveOutcome.MOVED ? 1 : 0)
                    .skipped(o == MoveOutcome.SKIPPED ? 1 : 0)
                    .cursor(null)
                    .done(true)
                    .build();
        }

        // Folder rename = prefix substitution oldPrefix → newPrefix.
        String oldPrefix = normalizeFolderPrefixTrailing(path);
        String trimmed = oldPrefix.substring(0, oldPrefix.length() - 1);
        int slash = trimmed.lastIndexOf('/');
        String parent = slash >= 0 ? trimmed.substring(0, slash + 1) : "";
        String newPrefix = parent + newName + "/";

        int limit = Math.max(1, Math.min(request.getLimit() == null ? 25 : request.getLimit(), MOVE_CHUNK_MAX));
        int renamed = 0;
        int skipped = 0;
        String cursor = request.getCursor();
        boolean done = true;
        if (!newPrefix.equals(oldPrefix)) {
            List<DocumentDocument> batch =
                    documentService.listUnderFoldersAfter(tenant, projectId, List.of(oldPrefix), cursor, limit);
            for (DocumentDocument doc : batch) {
                cursor = doc.getPath();
                String newPath = newPrefix + doc.getPath().substring(oldPrefix.length());
                MoveOutcome o = tryMoveDoc(tenant, doc, doc.getProjectId(), newPath, true, writer, httpRequest);
                if (o == MoveOutcome.MOVED) renamed++;
                else if (o == MoveOutcome.SKIPPED) skipped++;
            }
            done = batch.size() < limit;
        }

        return DocumentRenameChunkResponse.builder()
                .renamed(renamed)
                .skipped(skipped)
                .cursor(done ? null : cursor)
                .done(done)
                .build();
    }

    private boolean tryTrashDoc(
            String tenant,
            DocumentDocument doc,
            DocumentService.WriterIdentity writer,
            HttpServletRequest httpRequest) {
        if (!authority.check(
                httpRequest, new Resource.Document(tenant, doc.getProjectId(), doc.getPath()), Action.DELETE)) {
            return false;
        }
        try {
            documentService.trash(doc.getId(), writer, actor(httpRequest));
            return true;
        } catch (RuntimeException e) {
            // Reserved/privileged docs or a race — skip rather than abort.
            return false;
        }
    }

    // ──────────────────── Archive endpoints ────────────────────

    /**
     * Manually snapshot the current live document as a new version — the
     * "create version now" button. Bypasses the min-version-interval cooldown
     * (explicit user action) but keeps the content-diff guard: an unchanged
     * document does not produce a duplicate version. WRITE permission is
     * enforced inside {@link DocumentService#createVersionNow}.
     */
    @PostMapping("/brain/{tenant}/documents/{id}/archives")
    public DocumentArchiveCreateResponse createArchive(
            @PathVariable("tenant") String tenant, @PathVariable("id") String id, HttpServletRequest httpRequest) {
        loadDocumentForTenant(tenant, id);
        DocumentService.CreateVersionResult result;
        try {
            result = documentService.createVersionNow(id, actor(httpRequest));
        } catch (IllegalArgumentException e) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, e.getMessage(), e);
        }
        return DocumentArchiveCreateResponse.builder()
                .created(result.created())
                .reason(result.reason().name())
                .archive(result.archive() == null ? null : toArchiveSummary(result.archive()))
                .build();
    }

    /**
     * List archived versions of {@code id}, newest first. The body also
     * carries {@code totalCount} so the UI can render the version-count
     * badge without scanning {@code items}.
     */
    @GetMapping("/brain/{tenant}/documents/{id}/archives")
    public DocumentArchiveListResponse listArchives(
            @PathVariable("tenant") String tenant, @PathVariable("id") String id, HttpServletRequest httpRequest) {
        DocumentDocument doc = loadDocumentForTenant(tenant, id);
        authority.enforce(httpRequest, new Resource.Document(tenant, doc.getProjectId(), doc.getPath()), Action.READ);
        List<DocumentArchiveDocument> archives = documentService.listArchives(doc);
        List<DocumentArchiveSummary> items =
                archives.stream().map(DocumentController::toArchiveSummary).toList();
        return DocumentArchiveListResponse.builder()
                .totalCount(items.size())
                .items(items)
                .build();
    }

    /**
     * Read one archived version including its inline snapshot text (for
     * inline-stored versions). Storage-backed versions return
     * {@code inlineText == null} — the UI then streams the body via
     * {@link #archiveContent}.
     */
    @GetMapping("/brain/{tenant}/documents/{id}/archives/{archiveId}")
    public DocumentArchiveDto findArchive(
            @PathVariable("tenant") String tenant,
            @PathVariable("id") String id,
            @PathVariable("archiveId") String archiveId,
            HttpServletRequest httpRequest) {
        DocumentDocument doc = loadDocumentForTenant(tenant, id);
        authority.enforce(httpRequest, new Resource.Document(tenant, doc.getProjectId(), doc.getPath()), Action.READ);
        DocumentArchiveDocument archive = loadArchiveForLineage(doc, archiveId);
        return toArchiveDto(archive);
    }

    /**
     * Stream the body of one archived version — mirrors {@link #content}
     * for live documents so the web UI can render previews / downloads
     * of historical versions consistently.
     */
    @GetMapping("/brain/{tenant}/documents/{id}/archives/{archiveId}/content")
    public ResponseEntity<InputStreamResource> archiveContent(
            @PathVariable("tenant") String tenant,
            @PathVariable("id") String id,
            @PathVariable("archiveId") String archiveId,
            @RequestParam(value = "download", defaultValue = "false") boolean download,
            HttpServletRequest httpRequest) {
        DocumentDocument doc = loadDocumentForTenant(tenant, id);
        authority.enforce(httpRequest, new Resource.Document(tenant, doc.getProjectId(), doc.getPath()), Action.READ);
        DocumentArchiveDocument archive = loadArchiveForLineage(doc, archiveId);
        InputStream stream = documentService.loadArchiveContent(archive);
        MediaType contentType = parseMimeType(archive.getMimeType());
        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(contentType);
        if (archive.getSize() > 0) headers.setContentLength(archive.getSize());
        String filename = archive.getName() == null || archive.getName().isBlank() ? "document" : archive.getName();
        String dispositionType = download ? "attachment" : "inline";
        headers.set(HttpHeaders.CONTENT_DISPOSITION, dispositionType + "; filename*=UTF-8''" + urlEncode(filename));
        headers.setCacheControl("private, max-age=300");
        return ResponseEntity.ok().headers(headers).body(new InputStreamResource(stream));
    }

    /**
     * Restore an archived version into the live document. The current
     * live content is itself archived first (so the restore appears as
     * a new version event in the list), then overwritten with a copy
     * of the chosen archive's body.
     */
    @PostMapping("/brain/{tenant}/documents/{id}/archives/{archiveId}/restore")
    public DocumentDto restoreArchive(
            @PathVariable("tenant") String tenant,
            @PathVariable("id") String id,
            @PathVariable("archiveId") String archiveId,
            HttpServletRequest httpRequest) {
        DocumentDocument doc = loadDocumentForTenant(tenant, id);
        // Lineage check (also performed by DocumentService.restoreArchive)
        // — fail fast with 404 if the archive id does not belong to this doc.
        loadArchiveForLineage(doc, archiveId);
        DocumentDocument restored;
        try {
            restored = documentService.restoreArchive(id, archiveId, actor(httpRequest));
        } catch (IllegalArgumentException e) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, e.getMessage(), e);
        }
        return toDto(restored);
    }

    /**
     * Restore an archived version into a NEW document alongside the live one
     * ("restore as copy") — the live document is left untouched. Pass
     * {@code path} to choose the target; omit it to auto-generate
     * {@code foo-version-<N>-<date>.<ext>} next to the source. Returns the
     * new document.
     */
    @PostMapping("/brain/{tenant}/documents/{id}/archives/{archiveId}/restore-copy")
    public DocumentDto restoreArchiveToNewDocument(
            @PathVariable("tenant") String tenant,
            @PathVariable("id") String id,
            @PathVariable("archiveId") String archiveId,
            @RequestParam(value = "path", required = false) @Nullable String path,
            HttpServletRequest httpRequest) {
        DocumentDocument doc = loadDocumentForTenant(tenant, id);
        // Fast 404 if the archive id does not belong to this document's lineage.
        loadArchiveForLineage(doc, archiveId);
        DocumentDocument created;
        try {
            created = documentService.restoreArchiveToNewDocument(id, archiveId, path, actor(httpRequest));
        } catch (DocumentService.DocumentAlreadyExistsException e) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, e.getMessage(), e);
        } catch (IllegalArgumentException e) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, e.getMessage(), e);
        }
        return toDto(created);
    }

    /**
     * Delete one archived version permanently. The live document is
     * untouched. Idempotent against unknown archive ids — returns 404
     * the second time.
     */
    @DeleteMapping("/brain/{tenant}/documents/{id}/archives/{archiveId}")
    public ResponseEntity<Void> deleteArchive(
            @PathVariable("tenant") String tenant,
            @PathVariable("id") String id,
            @PathVariable("archiveId") String archiveId,
            HttpServletRequest httpRequest) {
        DocumentDocument doc = loadDocumentForTenant(tenant, id);
        authority.enforce(httpRequest, new Resource.Document(tenant, doc.getProjectId(), doc.getPath()), Action.DELETE);
        loadArchiveForLineage(doc, archiveId);
        documentService.deleteArchive(archiveId);
        return ResponseEntity.noContent().build();
    }

    private DocumentDocument loadDocumentForTenant(String tenant, String id) {
        DocumentDocument doc =
                documentService.findById(id).orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND));
        if (!tenant.equals(doc.getTenantId())) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND);
        }
        return doc;
    }

    private DocumentArchiveDocument loadArchiveForLineage(DocumentDocument doc, String archiveId) {
        DocumentArchiveDocument archive = documentService
                .findArchive(archiveId)
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND));
        if (!archive.getLineageId().equals(doc.getLineageId())
                || !archive.getTenantId().equals(doc.getTenantId())) {
            // Treat lineage mismatch as 404 — the archive exists, but not
            // for the document the caller addressed. Avoids leaking
            // cross-lineage existence through a 400/403.
            throw new ResponseStatusException(HttpStatus.NOT_FOUND);
        }
        return archive;
    }

    private static DocumentArchiveSummary toArchiveSummary(DocumentArchiveDocument archive) {
        return DocumentArchiveSummary.builder()
                .id(archive.getId())
                .lineageId(archive.getLineageId())
                .path(archive.getPath())
                .name(archive.getName())
                .title(archive.getTitle())
                .mimeType(archive.getMimeType())
                .size(archive.getSize())
                .tags(archive.getTags())
                .kind(archive.getKind())
                .createdBy(archive.getCreatedBy())
                .archivedAtMs(
                        archive.getArchivedAt() == null
                                ? 0L
                                : archive.getArchivedAt().toEpochMilli())
                .build();
    }

    private static DocumentArchiveDto toArchiveDto(DocumentArchiveDocument archive) {
        return DocumentArchiveDto.builder()
                .id(archive.getId())
                .lineageId(archive.getLineageId())
                .path(archive.getPath())
                .name(archive.getName())
                .title(archive.getTitle())
                .mimeType(archive.getMimeType())
                .size(archive.getSize())
                .tags(archive.getTags())
                .kind(archive.getKind())
                .createdBy(archive.getCreatedBy())
                .archivedAtMs(
                        archive.getArchivedAt() == null
                                ? 0L
                                : archive.getArchivedAt().toEpochMilli())
                .build();
    }

    private static @Nullable DocumentReviewDto toReviewDto(@Nullable DocumentReview review) {
        if (review == null) return null;
        return DocumentReviewDto.builder()
                .reviewedBy(review.getBy())
                .reviewedAtMs(toEpochMillis(review.getAt()))
                .comment(review.getComment())
                .build();
    }

    private static DocumentSummary toSummary(DocumentDocument doc) {
        return DocumentSummary.builder()
                .id(doc.getId())
                .projectId(doc.getProjectId())
                .path(doc.getPath())
                .name(doc.getName())
                .title(doc.getTitle())
                .color(doc.getColor())
                .mimeType(doc.getMimeType())
                .size(doc.getSize())
                .tags(doc.getTags())
                .createdAtMs(toEpochMillis(doc.getCreatedAt()))
                .updatedAtMs(toEpochMillis(doc.getUpdatedAt()))
                .createdBy(doc.getCreatedBy())
                .kind(doc.getKind())
                .reviewState(doc.effectiveReviewState())
                .build();
    }

    private static DocumentDto toDto(DocumentDocument doc) {
        return DocumentDto.builder()
                .id(doc.getId())
                .projectId(doc.getProjectId())
                .path(doc.getPath())
                .name(doc.getName())
                .title(doc.getTitle())
                .color(doc.getColor())
                .mimeType(doc.getMimeType())
                .size(doc.getSize())
                .tags(doc.getTags())
                .createdAtMs(toEpochMillis(doc.getCreatedAt()))
                .updatedAtMs(toEpochMillis(doc.getUpdatedAt()))
                .createdBy(doc.getCreatedBy())
                .kind(doc.getKind())
                .headers(
                        doc.getHeaders() == null
                                ? new java.util.LinkedHashMap<>()
                                : new java.util.LinkedHashMap<>(doc.getHeaders()))
                .autoSummary(doc.isAutoSummary())
                .summaryDirty(doc.isSummaryDirty())
                .summary(doc.getSummary())
                .summarizedAtMs(toEpochMillis(doc.getSummarizedAt()))
                .ragEnabled(doc.getRagEnabled())
                .expiresAtMs(toEpochMillis(doc.getExpiresAt()))
                .notes(notesToDto(doc.getNotes()))
                .lockedFor(
                        doc.getLockedFor() == null || doc.getLockedFor().isEmpty()
                                ? java.util.EnumSet.noneOf(de.mhus.vance.api.documents.WriterRole.class)
                                : java.util.EnumSet.copyOf(doc.getLockedFor()))
                .reviewState(doc.effectiveReviewState())
                .review(toReviewDto(doc.getReview()))
                .build();
    }

    /**
     * Project the embedded {@code DocumentNote} map onto its wire DTO
     * counterpart. Instants are folded into epoch-ms; insertion order is
     * preserved by funneling through {@link java.util.LinkedHashMap}.
     */
    private static Map<String, de.mhus.vance.api.documents.DocumentNoteDto> notesToDto(
            @Nullable Map<String, de.mhus.vance.shared.document.DocumentNote> src) {
        Map<String, de.mhus.vance.api.documents.DocumentNoteDto> out = new LinkedHashMap<>();
        if (src == null) return out;
        for (Map.Entry<String, de.mhus.vance.shared.document.DocumentNote> e : src.entrySet()) {
            de.mhus.vance.shared.document.DocumentNote n = e.getValue();
            if (n == null) continue;
            out.put(
                    e.getKey(),
                    de.mhus.vance.api.documents.DocumentNoteDto.builder()
                            .id(n.getId())
                            .text(n.getText())
                            .userId(n.getUserId())
                            .createdAtMs(
                                    n.getCreatedAt() == null
                                            ? 0L
                                            : n.getCreatedAt().toEpochMilli())
                            .updatedAtMs(
                                    n.getUpdatedAt() == null
                                            ? 0L
                                            : n.getUpdatedAt().toEpochMilli())
                            .done(n.isDone())
                            .line(n.getLine())
                            .order(n.getOrder())
                            .build());
        }
        return out;
    }

    /** Same projection as {@link #notesToDto} but for a single note — used by the CRUD endpoints. */
    private static de.mhus.vance.api.documents.DocumentNoteDto noteToDto(de.mhus.vance.shared.document.DocumentNote n) {
        return de.mhus.vance.api.documents.DocumentNoteDto.builder()
                .id(n.getId())
                .text(n.getText())
                .userId(n.getUserId())
                .createdAtMs(n.getCreatedAt() == null ? 0L : n.getCreatedAt().toEpochMilli())
                .updatedAtMs(n.getUpdatedAt() == null ? 0L : n.getUpdatedAt().toEpochMilli())
                .done(n.isDone())
                .line(n.getLine())
                .order(n.getOrder())
                .build();
    }

    /**
     * Apply the tri-state {@code ragEnabled} override from an update
     * request. Absent or blank input is a no-op (leaves the current
     * setting untouched); a present {@code "auto"} clears the override.
     */
    private void applyRagEnabledOverride(
            String docId, @Nullable String raw, de.mhus.vance.shared.permission.WriteActor actor) {
        if (raw == null || raw.trim().isEmpty()) return;
        documentService.setRagEnabledOverride(docId, parseRagEnabledTriState(raw), actor);
    }

    /**
     * Parse the tri-state {@code ragEnabled} wire value into the persisted
     * {@link Boolean} override. {@code "auto"} (or absent/blank) → {@code null}
     * (default eligibility), {@code "on"} → {@code true}, {@code "off"} →
     * {@code false}. Anything else throws {@code 400}.
     *
     * <p>Shared between the create and update controllers so the allowed
     * vocabulary stays in one place. Package-private so the unit test
     * suite can verify the wire-format contract without standing up
     * MockMvc.
     */
    static @Nullable Boolean parseRagEnabledTriState(@Nullable String raw) {
        if (raw == null) return null;
        String value = raw.trim().toLowerCase();
        if (value.isEmpty()) return null;
        return switch (value) {
            case "auto" -> null;
            case "on", "true" -> Boolean.TRUE;
            case "off", "false" -> Boolean.FALSE;
            default ->
                throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "ragEnabled must be one of: auto, on, off");
        };
    }

    private static @Nullable Long toEpochMillis(@Nullable Instant instant) {
        return instant == null ? null : instant.toEpochMilli();
    }
}
