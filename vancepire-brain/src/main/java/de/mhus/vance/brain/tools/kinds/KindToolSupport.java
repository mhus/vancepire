package de.mhus.vance.brain.tools.kinds;

import de.mhus.vance.brain.documents.DocumentBufferService;
import de.mhus.vance.brain.documents.DocumentInvalidationEmitter;
import de.mhus.vance.brain.tools.eddie.EddieContext;
import de.mhus.vance.shared.document.DocumentDocument;
import de.mhus.vance.shared.document.DocumentService;
import de.mhus.vance.shared.document.kind.validate.Finding;
import de.mhus.vance.shared.document.kind.validate.KindValidationResult;
import de.mhus.vance.shared.document.kind.validate.KindValidationService;
import de.mhus.vance.shared.project.ProjectDocument;
import de.mhus.vance.toolpack.ToolException;
import de.mhus.vance.toolpack.ToolInvocationContext;
import de.mhus.vance.toolpack.core.ContentHashes;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import lombok.extern.slf4j.Slf4j;
import org.jspecify.annotations.Nullable;
import org.springframework.stereotype.Component;

/**
 * Shared helpers for the kind-aware document tools — document
 * lookup (by {@code id} or {@code path}), kind validation, param
 * coercion. All tool calls funnel reads/writes through
 * {@link DocumentBufferService} so the per-process write-behind
 * cache stays in effect.
 */
@Component
@Slf4j
public class KindToolSupport {

    private final DocumentBufferService bufferService;
    private final DocumentService documentService;
    private final EddieContext eddieContext;
    private final DocumentInvalidationEmitter invalidationEmitter;
    private final de.mhus.vance.shared.permission.PermissionService permissionService;
    private final de.mhus.vance.brain.permission.SecurityContextFactory contextFactory;
    private final KindValidationService validationService;

    public KindToolSupport(
            DocumentBufferService bufferService,
            DocumentService documentService,
            EddieContext eddieContext,
            DocumentInvalidationEmitter invalidationEmitter,
            de.mhus.vance.shared.permission.PermissionService permissionService,
            de.mhus.vance.brain.permission.SecurityContextFactory contextFactory,
            KindValidationService validationService) {
        this.bufferService = bufferService;
        this.documentService = documentService;
        this.eddieContext = eddieContext;
        this.invalidationEmitter = invalidationEmitter;
        this.permissionService = permissionService;
        this.contextFactory = contextFactory;
        this.validationService = validationService;
    }

    /**
     * Per-document authorization gate for the LLM-tool write path
     * (permission-system F1, finding #9). ToolDispatcher only enforces a
     * coarse EXECUTE on the *caller's* scope; a tool can target another
     * project or a reserved {@code _vance/...} path, so the actual target
     * document is authorized here. The subject is derived from the tool
     * context ({@code forToolSubject} maps a null userId → SYSTEM, so
     * headless/scheduler-triggered writes pass; a real user is checked).
     * The resolver decides — reserved-prefix writes need ADMIN (R4),
     * ordinary project docs need WRITER (R3).
     */
    public void enforceDocWrite(
            ToolInvocationContext ctx, String projectName, String path, de.mhus.vance.shared.permission.Action action) {
        permissionService.enforce(
                contextFactory.forToolSubject(ctx),
                new de.mhus.vance.shared.permission.Resource.Document(ctx.tenantId(), projectName, path),
                action);
    }

    /** Overload for an already-loaded document. */
    public void enforceDocWrite(
            ToolInvocationContext ctx, DocumentDocument doc, de.mhus.vance.shared.permission.Action action) {
        enforceDocWrite(ctx, doc.getProjectId(), doc.getPath(), action);
    }

    /**
     * The mandatory {@link de.mhus.vance.shared.permission.WriteActor} for a
     * tool-driven DocumentService write. Carries the real tool subject
     * ({@code forToolSubject} maps a null userId → SYSTEM) and always
     * {@code WriteReason.USER} — the target path is the caller's, so the
     * reserved {@code _vance/} rule is asked again at the DocumentService
     * chokepoint. Authorization has already run through
     * {@link #enforceDocWrite} at the tool's resolution source; this threads the
     * actor so the DocumentService chokepoint sees a real reason, not a
     * transitional default. (F1)
     */
    public de.mhus.vance.shared.permission.WriteActor writeActor(ToolInvocationContext ctx, String path) {
        return contextFactory.writeActor(ctx, path);
    }

    /** Overload for an already-loaded document. */
    public de.mhus.vance.shared.permission.WriteActor writeActor(ToolInvocationContext ctx, DocumentDocument doc) {
        return writeActor(ctx, doc.getPath());
    }

    /**
     * Trash-purge authorization (permission-system variant B). A project
     * admin may purge any trash entry; everyone else may purge only entries
     * they created ({@link DocumentDocument#getCreatedBy()}). The admin verdict
     * comes from the permission check — an abstract {@code ADMIN}
     * check on the project scope — never a hard-coded role test. A headless caller (null userId
     * → SYSTEM subject) resolves to admin via R1.
     *
     * <p>Deliberately soft: it keys on {@code createdBy}, not per-doc grants,
     * which is enough to stop one user emptying another's trash while keeping
     * the flow available without ADMIN even under a fully write-protected
     * {@code _vance/} (where the trash path itself is reserved).
     */
    public boolean canPurgeTrash(ToolInvocationContext ctx, DocumentDocument doc) {
        de.mhus.vance.shared.permission.SecurityContext subject = contextFactory.forToolSubject(ctx);
        boolean admin = permissionService.check(
                subject,
                new de.mhus.vance.shared.permission.Resource.Project(ctx.tenantId(), doc.getProjectId()),
                de.mhus.vance.shared.permission.Action.ADMIN);
        return admin || subject.subjectId().equals(doc.getCreatedBy());
    }

    /**
     * A trusted server {@link de.mhus.vance.shared.permission.WriteActor} on
     * behalf of the tool's subject — for a mutation the tool has already
     * authorized itself (e.g. a trash purge the {@link #canPurgeTrash} gate
     * just approved). The real user stays recorded for audit. Never hand this
     * to a write path that has not run its own authorization first.
     */
    public de.mhus.vance.shared.permission.WriteActor systemWriteActor(ToolInvocationContext ctx) {
        return de.mhus.vance.shared.permission.WriteActor.system(contextFactory.forToolSubject(ctx));
    }

    /**
     * Resolve a document AND authorize {@code action} on it in one step —
     * for mutating tools that persist through {@code DocumentService}
     * directly (notes, move, tag, color, …) instead of {@link #writeBody}
     * (which gates WRITE itself). Keeps the write check at the resolution
     * source so no such tool can mutate a document it may only read.
     */
    public DocumentDocument loadDocumentForWrite(
            Map<String, Object> params, ToolInvocationContext ctx, de.mhus.vance.shared.permission.Action action) {
        DocumentDocument doc = loadDocument(params, ctx);
        enforceDocWrite(ctx, doc, action);
        return doc;
    }

    public DocumentBufferService buffer() {
        return bufferService;
    }

    public DocumentService documentService() {
        return documentService;
    }

    public EddieContext eddieContext() {
        return eddieContext;
    }

    /**
     * Look up a document by {@code id} or by ({@code projectId},
     * {@code path}) — same conventions as {@code doc_read}. Reads
     * through the buffer so in-flight mutations from earlier tool
     * calls in this process are visible.
     */
    public DocumentDocument loadDocument(Map<String, Object> params, ToolInvocationContext ctx) {
        String id = paramString(params, "id");
        String path = paramString(params, "path");
        if (id == null && path == null) {
            throw new ToolException("Provide either 'path' or 'id'");
        }
        if (id != null) {
            DocumentDocument doc = bufferService.read(ctx.processId(), id);
            if (doc == null) throw new ToolException("Document with id '" + id + "' not found");
            // The id branch bypasses resolveProject: tenant, READ on the
            // document and engine confinement are checked at one place.
            // (permission-system read path)
            eddieContext.requireReadableById(ctx, doc, id);
            return doc;
        }
        // Path branch: resolveProject already enforces Project READ.
        ProjectDocument project = eddieContext.resolveProject(params, ctx, false);
        DocumentDocument disk = documentService
                .findByPath(ctx.tenantId(), project.getName(), path)
                .orElseThrow(() ->
                        new ToolException("Document '" + path + "' not found in project '" + project.getName() + "'"));
        // Re-route through the buffer so subsequent reads in this
        // process see our writes.
        DocumentDocument buffered = bufferService.read(ctx.processId(), disk.getId());
        return buffered != null ? buffered : disk;
    }

    /** Validate that the document's {@code kind} is in the expected
     *  set; throws otherwise. */
    public DocumentDocument requireKind(DocumentDocument doc, String... expected) {
        return requireKind(doc, Set.of(expected));
    }

    public DocumentDocument requireKind(DocumentDocument doc, Set<String> expected) {
        String kind = doc.getKind();
        if (kind == null || !expected.contains(kind.toLowerCase())) {
            throw new ToolException(
                    "Document " + identify(doc) + " has kind '" + kind + "', expected one of " + expected);
        }
        return doc;
    }

    /**
     * Read the document body as UTF-8 — buffer-aware. Tools that have a
     * {@link ToolInvocationContext} call the 2-arg overload so in-flight
     * buffered edits from prior tool calls in the same process are
     * visible. The 1-arg form bypasses the buffer (only safe when the
     * caller knows no buffer can apply, e.g. one-shot reads in startup
     * code).
     */
    public String readBody(DocumentDocument doc) {
        return documentService.readContent(doc);
    }

    public String readBody(DocumentDocument doc, ToolInvocationContext ctx) {
        if (ctx != null && ctx.processId() != null) {
            String buffered = bufferService.peekBody(ctx.processId(), doc.getId());
            if (buffered != null) return buffered;
        }
        return documentService.readContent(doc);
    }

    /**
     * Legacy guard from the inline-storage era — kept as an identity
     * no-op so the wide existing call surface compiles unchanged. Every
     * document is storage-backed now, so editability is universal.
     *
     * @deprecated drop the call when touching the surrounding code; the
     *     return value is the same {@code doc} you passed in.
     */
    @Deprecated
    public DocumentDocument requireInline(DocumentDocument doc) {
        return doc;
    }

    public String identify(DocumentDocument doc) {
        return "id=" + doc.getId() + " path='" + doc.getPath() + "'";
    }

    /**
     * Write a fresh body into the buffer for this process and
     * document. Force-flushes the buffer immediately afterwards so
     * downstream readers (notably the Cortex tab that re-fetches on
     * {@link de.mhus.vance.api.ws.MessageType#DOCUMENT_INVALIDATE})
     * see the new content and not the stale on-disk version.
     *
     * <p>Trade-off: each tool-side body-mutation triggers one Mongo
     * write rather than the buffer's idle-flush coalescing. Acceptable
     * for the LLM tool cadence (≤ 1 mutation/second per process); the
     * buffer keeps its read-after-write consistency role for tool
     * callers within the same process turn.
     *
     * <p>Always emits a body invalidation frame to the originating
     * session — the Cortex tab decides whether to react based on its
     * own openDocumentIds.
     *
     * <p>Returns the kind-validation envelope for the freshly-written body
     * (see {@link #validateWritten}) so the calling tool can hand the agent
     * direct feedback about a structurally-broken write, or {@code null} when
     * there is nothing actionable to report. Callers that ignore the return
     * value keep the old void-style behaviour.
     */
    public @Nullable Map<String, Object> writeBody(DocumentDocument doc, String newBody, ToolInvocationContext ctx) {
        enforceDocWrite(ctx, doc, de.mhus.vance.shared.permission.Action.WRITE);
        bufferService.writeBody(ctx.processId(), doc.getId(), newBody);
        bufferService.flush(ctx.processId(), doc.getId());
        invalidationEmitter.emitBody(ctx.sessionId(), doc);
        return validateWritten(doc, newBody, ctx);
    }

    /**
     * Run the {@link KindValidationService} over freshly-written body content
     * and return the {@code { target, ok, errors, warnings, findings[] }}
     * envelope — but only when there is something the agent should act on.
     *
     * <p>Advisory, never blocks: the write has already happened. This is the
     * post-write self-check the agent would otherwise have to trigger via the
     * separate {@code kind_validate} tool — folding it into the write closes
     * the loop in the same turn for the kinds that carry a real validator
     * (canvas, records, finance-tree, workpage, codec-backed kinds).
     *
     * <p>Returns {@code null} when the body validates clean, when the kind has
     * no validator, or on any internal failure — so feedback never becomes
     * noise on plain-text writes. {@code kind-unknown} warnings are dropped
     * here (an uninstalled addon is not the agent's fault); they stay visible
     * in the explicit {@code kind_validate} tool. The document's stamped
     * {@code kind} drives the check; a blank kind falls back to header
     * inference inside the service.
     */
    public @Nullable Map<String, Object> validateWritten(DocumentDocument doc, String body, ToolInvocationContext ctx) {
        try {
            KindValidationResult result = validationService.validateContent(
                    ctx.tenantId(), doc.getProjectId(), doc.getKind(), body, doc.getPath());
            List<Finding> actionable = result.findings().stream()
                    .filter(f -> !"kind-unknown".equals(f.code()))
                    .toList();
            if (actionable.isEmpty()) return null;
            return new KindValidationResult(result.target(), actionable).toMap();
        } catch (RuntimeException e) {
            log.debug("kind validation after write failed for {}: {}", identify(doc), e.toString());
            return null;
        }
    }

    /**
     * Emit a {@code notes}-kind invalidation for the given document on
     * the session-WS. Called from {@code doc_note_*} tools after a
     * successful {@link DocumentService#addNote}/{@code updateNote}/
     * {@code deleteNote} — those bypass the body-buffer and persist
     * atomically, so no flush is needed here.
     */
    public void emitNotesInvalidate(DocumentDocument doc, ToolInvocationContext ctx) {
        invalidationEmitter.emitNotes(ctx.sessionId(), doc);
    }

    // ── Parameter helpers ─────────────────────────────────────────

    public static @Nullable String paramString(@Nullable Map<String, Object> params, String key) {
        if (params == null) return null;
        Object v = params.get(key);
        return v instanceof String s && !s.isBlank() ? s.trim() : null;
    }

    public static String requireString(@Nullable Map<String, Object> params, String key) {
        String v = paramString(params, key);
        if (v == null) throw new ToolException("Missing required parameter '" + key + "'");
        return v;
    }

    public static @Nullable String paramRawString(@Nullable Map<String, Object> params, String key) {
        if (params == null) return null;
        Object v = params.get(key);
        return v instanceof String s ? s : null;
    }

    public static String requireRawString(@Nullable Map<String, Object> params, String key) {
        String v = paramRawString(params, key);
        if (v == null) throw new ToolException("Missing required parameter '" + key + "'");
        return v;
    }

    public static @Nullable Integer paramInt(@Nullable Map<String, Object> params, String key) {
        if (params == null) return null;
        Object v = params.get(key);
        if (v instanceof Number n) return n.intValue();
        if (v instanceof String s) {
            try {
                return Integer.parseInt(s.trim());
            } catch (NumberFormatException e) {
                return null;
            }
        }
        return null;
    }

    public static int requireInt(@Nullable Map<String, Object> params, String key) {
        Integer v = paramInt(params, key);
        if (v == null) throw new ToolException("Missing or non-numeric parameter '" + key + "'");
        return v;
    }

    public static @Nullable Boolean paramBoolean(@Nullable Map<String, Object> params, String key) {
        if (params == null) return null;
        Object v = params.get(key);
        if (v instanceof Boolean b) return b;
        if (v instanceof String s) {
            String t = s.trim().toLowerCase();
            if (t.equals("true")) return true;
            if (t.equals("false")) return false;
        }
        return null;
    }

    public static @SuppressWarnings("unchecked") @Nullable Map<String, Object> paramMap(
            @Nullable Map<String, Object> params, String key) {
        if (params == null) return null;
        Object v = params.get(key);
        return v instanceof Map<?, ?> m ? (Map<String, Object>) m : null;
    }

    public static @SuppressWarnings("unchecked") @Nullable List<Object> paramList(
            @Nullable Map<String, Object> params, String key) {
        if (params == null) return null;
        Object v = params.get(key);
        return v instanceof List<?> l ? (List<Object>) l : null;
    }

    /** Common JSON-schema fragment for the {@code id}/{@code path}/
     *  {@code projectId} document selector. Tools merge it into
     *  their own {@code paramsSchema}. */
    public static Map<String, Object> documentSelectorProperties() {
        return Map.of(
                "projectId",
                        Map.of(
                                "type", "string",
                                "description", "Optional project name. Defaults to the active project."),
                "path",
                        Map.of(
                                "type", "string",
                                "description", "Document path inside the project."),
                "id",
                        Map.of(
                                "type", "string",
                                "description", "Alternative: Mongo id of the document. Use one of path/id."));
    }

    // ── If-Match (contentHash) guard ────────────────────────────────

    /**
     * Schema fragment for the optional {@code expectedContentHash} write
     * param, shared by the doc_* write tools so the guard reads identically
     * everywhere it is declared. Same contract as the file_* side — see the
     * If-Match protocol in {@code specification/public/work-target.md}.
     */
    public static Map<String, Object> expectedContentHashProperty() {
        return Map.of(
                "type",
                "string",
                "description",
                "Optional If-Match guard: the contentHash from your last read "
                        + "(doc_read / doc_read_lines) of this document. The change is refused "
                        + "when the document changed meanwhile.");
    }

    /**
     * The optional {@code expectedContentHash} param. A blank value is an
     * error, not an absent guard: an empty string signals a confused caller,
     * not a deliberate omit. Same rule as the file_* side.
     */
    public static @Nullable String expectedContentHashOrNull(@Nullable Map<String, Object> params) {
        String raw = paramRawString(params, "expectedContentHash");
        if (raw == null) return null;
        if (raw.isBlank()) {
            throw new ToolException("'expectedContentHash' must be a non-empty string — pass the "
                    + "contentHash from your last read, or omit it");
        }
        return raw;
    }

    /**
     * Doc-side twin of the file_* If-Match protocol: verify the caller's
     * {@code expectedContentHash} against the current body and refuse the
     * change on mismatch — the overwrite of a concurrently modified document
     * (user in the Cortex tab, second process, skill) becomes a readable
     * error instead of clobbering stale expectations. No-op when the param is
     * absent. Check-then-act, not a CAS — see {@link #checkContentHash}.
     *
     * <p>Call before any content matching (snippet search, line-range
     * anchors): a stale read usually breaks those too, and the model should
     * get the "read again" advice, not a content-mismatch hint.
     */
    public static void enforceContentHashMatch(
            @Nullable Map<String, Object> params, DocumentDocument doc, String currentBody) {
        String expected = expectedContentHashOrNull(params);
        if (expected == null) return;
        checkContentHash(expected, doc, currentBody);
    }

    /**
     * String-arg core of {@link #enforceContentHashMatch}, for callers that
     * parsed (and presence-decided) the guard themselves — e.g. the upsert in
     * {@code doc_write}, where an expected hash on a vanished path is its own
     * named refusal.
     *
     * <p>The guard is check-then-act, not an atomic compare-and-swap: the
     * window between this check and the subsequent write is small but real, so
     * it reliably refuses <em>stale reads</em> (its purpose — the model editing
     * a document the user changed meanwhile), while a truly concurrent writer
     * in that window can still slip through. Same contract as the {@code file_*}
     * side (work-target.md); a hard serialisation would need a version field
     * on the document row, which is a separate decision.
     */
    public static void checkContentHash(String expectedContentHash, DocumentDocument doc, String currentBody) {
        String actual = ContentHashes.sha256Hex(currentBody);
        if (!expectedContentHash.equals(actual)) {
            throw new ToolException("Document changed since it was read (contentHash mismatch: expected "
                    + ContentHashes.abbreviate(expectedContentHash)
                    + ", found " + ContentHashes.abbreviate(actual)
                    + ") — read the document again and retry with the current contentHash "
                    + "(id=" + doc.getId() + ", path='" + doc.getPath() + "')");
        }
    }

    /**
     * {@link #documentSelectorProperties()} plus the legacy {@code documentId}
     * spelling, for the handful of tools that shipped with id-only addressing
     * ({@code doc_lock_*}, {@code doc_set_summary}).
     *
     * <p>Those tools forced a caller who knows the path — which is every
     * caller, since paths are what the LLM works with — to fetch a Mongo id
     * first via {@code doc_find}/{@code doc_info}. One extra round trip for
     * addressing the same document the other 22 doc tools address directly.
     * They now take the standard selector; {@code documentId} keeps working so
     * existing prompts and saved calls don't break.
     */
    public static Map<String, Object> documentSelectorPropertiesWithIdAlias() {
        Map<String, Object> p = new LinkedHashMap<>(documentSelectorProperties());
        p.put(
                "documentId",
                Map.of(
                        "type", "string",
                        "description", "Deprecated alias for 'id'. Prefer path or id."));
        return p;
    }

    /*
     * ── Renamed parameters ──────────────────────────────────────────────
     *
     * The doc_* / file_* families accumulated several names for the same
     * concept: a line window was `offset`/`limit` in one tool and
     * `startLine`/`maxLines` in another, a path scope was `folder`,
     * `parentPath` or `pathPrefix` depending on which tool you reached for.
     * Each variant costs a model a guess, and a wrong guess is silent — the
     * unknown key is dropped and the tool answers about something else.
     *
     * The canonical names now win, and the old spellings keep being read
     * through the helpers below so prompts, manuals and saved calls don't
     * break. Aliases are deliberately NOT declared in the schemas: they exist
     * for calls already in flight, not as a second name to choose from.
     * `WorkTargetToolVocabularyTest` guards the declared side.
     */

    /** {@link #paramString} that also accepts renamed-away spellings. */
    public static @Nullable String paramStringAliased(
            @Nullable Map<String, Object> params, String canonical, String... legacy) {
        String v = paramString(params, canonical);
        if (v != null) return v;
        for (String l : legacy) {
            v = paramString(params, l);
            if (v != null) return v;
        }
        return null;
    }

    /** {@link #paramInt} that also accepts renamed-away spellings. */
    public static @Nullable Integer paramIntAliased(
            @Nullable Map<String, Object> params, String canonical, String... legacy) {
        Integer v = paramInt(params, canonical);
        if (v != null) return v;
        for (String l : legacy) {
            v = paramInt(params, l);
            if (v != null) return v;
        }
        return null;
    }

    /**
     * {@link #requireRawString} that also accepts renamed-away spellings. Raw
     * (un-trimmed) because an edit's search text may legitimately start or end
     * with whitespace.
     */
    public static String requireRawStringAliased(
            @Nullable Map<String, Object> params, String canonical, String... legacy) {
        String v = paramRawString(params, canonical);
        if (v != null) return v;
        for (String l : legacy) {
            v = paramRawString(params, l);
            if (v != null) return v;
        }
        throw new ToolException("'" + canonical + "' is required");
    }

    /** {@link #paramBoolean} that also accepts renamed-away spellings. */
    public static @Nullable Boolean paramBooleanAliased(
            @Nullable Map<String, Object> params, String canonical, String... legacy) {
        Boolean v = paramBoolean(params, canonical);
        if (v != null) return v;
        for (String l : legacy) {
            v = paramBoolean(params, l);
            if (v != null) return v;
        }
        return null;
    }

    /**
     * Maps the legacy {@code documentId} selector onto the family-standard
     * {@code id} so {@link #loadDocument} can resolve it. An explicit
     * {@code id} wins; the input map is never mutated.
     */
    public static Map<String, Object> withIdAlias(@Nullable Map<String, Object> params) {
        if (params == null) return Map.of();
        if (paramString(params, "id") != null) return params;
        String legacy = paramString(params, "documentId");
        if (legacy == null) return params;
        Map<String, Object> copy = new LinkedHashMap<>(params);
        copy.put("id", legacy);
        return copy;
    }
}
