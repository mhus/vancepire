package de.mhus.vance.brain.tools.document;

import de.mhus.vance.brain.documents.DocumentBufferService;
import de.mhus.vance.brain.tools.eddie.EddieContext;
import de.mhus.vance.shared.document.DocumentDocument;
import de.mhus.vance.shared.document.DocumentService;
import de.mhus.vance.shared.project.ProjectDocument;
import de.mhus.vance.toolpack.Tool;
import de.mhus.vance.toolpack.ToolException;
import de.mhus.vance.toolpack.ToolInvocationContext;
import de.mhus.vance.toolpack.ToolLabels;
import de.mhus.vance.toolpack.core.ContentHashes;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

/**
 * Reads a document by path or id (or both). Truncates the returned
 * content past {@link #MAX_BODY_CHARS} so a giant doc doesn't blow
 * out the LLM context — full size is reported in {@code contentLength}.
 */
@Component
@RequiredArgsConstructor
public class DocReadTool implements Tool {

    /**
     * Appended to not-found errors: "document" is ambiguous for the model, so a
     * miss in the Document Cabinet points at the filesystem family.
     */
    static final String FILE_HINT = ". If you meant a file in the work target's filesystem (not the Document Cabinet),"
            + " try file_read / file_list.";

    /** Default window: about 3k tokens. A document that is longer is paged, not dumped. */
    static final int DEFAULT_BODY_CHARS = 12_000;

    /** Hard ceiling, also for an explicit {@code maxChars}. */
    static final int MAX_BODY_CHARS = 50_000;

    private static final Map<String, Object> SCHEMA = Map.of(
            "type", "object",
            "properties",
                    Map.of(
                            "projectId",
                                    Map.of(
                                            "type",
                                            "string",
                                            "description",
                                            "Optional project name. Defaults " + "to the active project."),
                            "path",
                                    Map.of(
                                            "type",
                                            "string",
                                            "description",
                                            "Document path inside the project, " + "e.g. 'notes/thesis/ch1.md'."),
                            "id",
                                    Map.of(
                                            "type",
                                            "string",
                                            "description",
                                            "Alternative: Mongo id of the " + "document. Use one of path/id."),
                            "maxChars",
                                    Map.of(
                                            "type",
                                            "integer",
                                            "description",
                                            "Cap on the returned body. Default: " + DEFAULT_BODY_CHARS + ", max: "
                                                    + MAX_BODY_CHARS + ".")),
            "required", List.of());

    private final EddieContext eddieContext;
    private final DocumentService documentService;
    private final DocumentBufferService bufferService;

    @Override
    public String name() {
        return "doc_read";
    }

    @Override
    public String description() {
        return "Read a document's text. Identify it by path (active project) or id. Returns "
                + "title, tags, mimeType, totalLines, contentHash and content. The body is cut at "
                + "a line boundary after maxChars (default " + DEFAULT_BODY_CHARS + ", max " + MAX_BODY_CHARS
                + "); when 'truncated' is true, continue at 'nextStartLine' with doc_read_lines. "
                + "For a long document look at doc_outline first. Pass contentHash as "
                + "expectedContentHash to doc_edit/doc_write to refuse the change if the document "
                + "changed meanwhile.";
    }

    @Override
    public @org.jspecify.annotations.Nullable String troubleshootingHint() {
        // A truncated read used to be a dead end: the cap is not a parameter,
        // so there is nothing to raise, and the tool that *can* page lives
        // under a different name. Say so where the truncation is observed.
        return "Not found = check path/id and the project; truncated=true = "
                + "continue with doc_read_lines(nextStartLine, maxLines), not by "
                + "calling doc_read again.";
    }

    @Override
    public boolean primary() {
        return false;
    }

    @Override
    public Map<String, Object> paramsSchema() {
        return SCHEMA;
    }

    @Override
    public Set<String> labels() {
        return Set.of(ToolLabels.WORKER, "read-only", "document");
    }

    @Override
    public Set<String> prakLabels() {
        return Set.of("knowledge", "documents");
    }

    @Override
    public Map<String, Object> invoke(Map<String, Object> params, ToolInvocationContext ctx) {
        String id = paramString(params, "id");
        String path = paramString(params, "path");
        if (id == null && path == null) {
            throw new ToolException("Provide either 'path' or 'id'");
        }

        DocumentDocument doc;
        if (id != null) {
            doc = documentService
                    .findById(id)
                    .orElseThrow(() -> new ToolException("Document with id '" + id + "' not found" + FILE_HINT));
            eddieContext.requireReadableById(ctx, doc, id);
        } else {
            ProjectDocument project = eddieContext.resolveProject(params, ctx, false);
            doc = documentService
                    .findByPath(ctx.tenantId(), project.getName(), path)
                    .orElseThrow(() -> new ToolException(
                            "Document '" + path + "' not found in project '" + project.getName() + "'" + FILE_HINT));
        }

        AgeDocumentGuard.requireReadable(doc);
        String content = loadAsText(doc, ctx);
        int fullLength = content.length();
        Integer requested = paramInt(params, "maxChars");
        int cap = requested == null ? DEFAULT_BODY_CHARS : Math.min(MAX_BODY_CHARS, Math.max(1, requested));
        boolean truncated = fullLength > cap;
        String body = truncated ? cutAtLine(content, cap) : content;

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("id", doc.getId());
        out.put("projectId", doc.getProjectId());
        out.put("path", doc.getPath());
        out.put("name", doc.getName());
        if (doc.getTitle() != null) out.put("title", doc.getTitle());
        if (doc.getMimeType() != null) out.put("mimeType", doc.getMimeType());
        if (doc.getTags() != null && !doc.getTags().isEmpty()) {
            out.put("tags", doc.getTags());
        }
        out.put("contentLength", fullLength);
        out.put("totalLines", countLines(content));
        // If-Match token for doc_edit/doc_write expectedContentHash — over
        // the FULL body, never the truncated window (work-target.md protocol).
        out.put("contentHash", ContentHashes.sha256Hex(content));
        out.put("truncated", truncated);
        if (truncated) {
            // Whole lines served; the next one starts right after them. When the cut fell inside a single
            // line longer than the window (no boundary to use), that line is not counted as served:
            // nextStartLine points at it, and doc_read_lines hands out whole lines whatever their length.
            int served = countLines(body) - 1;
            out.put("returnedLines", served);
            out.put("nextStartLine", served + 1);
            out.put(
                    "note",
                    "Partial view of the document — never rewrite it from this text (doc_write would drop "
                            + "the rest); change it with doc_edit, doc_replace_lines, doc_append or "
                            + "doc_insert_after_heading.");
        }
        out.put("content", body);
        return out;
    }

    /**
     * The longest prefix of at most {@code cap} characters that ends with a line terminator, so
     * {@code nextStartLine} addresses a whole line. A first line longer than the cap is cut mid-line —
     * there is no boundary to use.
     */
    static String cutAtLine(String content, int cap) {
        int end = Math.min(cap, content.length());
        for (int i = end - 1; i >= 0; i--) {
            char c = content.charAt(i);
            if (isLineTerminator(c) && !(c == '\r' && i + 1 < content.length() && content.charAt(i + 1) == '\n')) {
                return content.substring(0, i + 1);
            }
        }
        return content.substring(0, end);
    }

    /** Number of lines as {@code doc_read_lines} counts them (one more than the terminators, so a trailing one opens an empty line). */
    static int countLines(String text) {
        return LINE_TERMINATOR.split(text, -1).length;
    }

    /** The terminators of Java's {@code \R}: the definition {@code doc_read_lines} and {@code doc_outline} use. */
    private static boolean isLineTerminator(char c) {
        return c == '\n' || c == '\r' || c == '\u000B' || c == '\f' || c == '\u0085' || c == '\u2028' || c == '\u2029';
    }

    private static final java.util.regex.Pattern LINE_TERMINATOR = java.util.regex.Pattern.compile("\\R");

    /**
     * The body behind the If-Match {@code contentHash} — so it must describe
     * exactly the state a subsequent {@code doc_edit} / {@code doc_append}
     * compares against ({@code KindToolSupport.readBody}): an in-flight
     * buffered write of this process is visible here too. The body is fetched
     * once — a hash source that reads storage twice per call would double the
     * very cost class the read tools just bounded.
     */
    private String loadAsText(DocumentDocument doc, ToolInvocationContext ctx) {
        if (ctx.processId() != null) {
            String buffered = bufferService.peekBody(ctx.processId(), doc.getId());
            if (buffered != null) return buffered;
        }
        String content = documentService.readContent(doc);
        if (content != null) return content;
        try (InputStream in = documentService.loadContent(doc)) {
            byte[] bytes = in.readAllBytes();
            return new String(bytes, StandardCharsets.UTF_8);
        } catch (IOException e) {
            throw new ToolException("Failed to read document content: " + e.getMessage(), e);
        }
    }

    private static @org.jspecify.annotations.Nullable Integer paramInt(Map<String, Object> params, String key) {
        return params != null && params.get(key) instanceof Number n ? n.intValue() : null;
    }

    private static @org.jspecify.annotations.Nullable String paramString(Map<String, Object> params, String key) {
        if (params == null) return null;
        Object v = params.get(key);
        return v instanceof String s && !s.isBlank() ? s.trim() : null;
    }
}
