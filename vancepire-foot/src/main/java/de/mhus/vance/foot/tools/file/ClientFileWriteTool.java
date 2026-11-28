package de.mhus.vance.foot.tools.file;

import de.mhus.vance.foot.tools.ClientTool;
import de.mhus.vance.toolpack.core.ContentHashes;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.springframework.stereotype.Component;

/**
 * Creates or overwrites a UTF-8 file on the foot host. Parent
 * directories are created as needed. Use this for fresh files or
 * complete rewrites — for targeted edits prefer
 * {@link ClientFileEditTool}.
 *
 * <p>Optional If-Match guard: pass the {@code contentHash} from the
 * last read as {@code expectedContentHash} and the write is refused
 * when the file changed (or vanished) meanwhile — the overwrite of a
 * concurrently modified file becomes a readable error instead of a
 * silent lost update. The result carries the {@code contentHash} of
 * the written content so a following edit can chain without
 * re-reading.
 */
@Component
public class ClientFileWriteTool implements ClientTool {

    private static final Map<String, Object> SCHEMA = Map.of(
            "type", "object",
            "properties",
                    Map.of(
                            "path",
                                    Map.of(
                                            "type", "string",
                                            "description", "Absolute or working-dir relative file path."),
                            "content",
                                    Map.of(
                                            "type", "string",
                                            "description", "Full file content. Replaces any existing content."),
                            "expectedContentHash",
                                    Map.of(
                                            "type",
                                            "string",
                                            "description",
                                            "Optional If-Match guard: the contentHash "
                                                    + "from your last read of this file. The write "
                                                    + "is refused when the file changed meanwhile.")),
            "required", List.of("path", "content"));

    @Override
    public String name() {
        return "client_file_write";
    }

    @Override
    public String description() {
        return "Create or overwrite a UTF-8 file on the USER'S OWN "
                + "MACHINE (the foot host's filesystem). Use this only "
                + "when the user explicitly asks to write to their "
                + "local disk — e.g. a code project they're editing "
                + "outside Vancepire, a lab notebook, downloads they "
                + "want to keep. The file lands wherever the user "
                + "browses with their own editor; Vancepire can read it "
                + "back via client_file_read but does not index or "
                + "search it. "
                + "NOT for: research notes the user wants to find "
                + "later inside Vancepire (use doc_write), or "
                + "scriptable data for project-side "
                + "processing (use work_file_write). "
                + "Parent directories are created as needed. Pass the "
                + "contentHash from your last client_file_read as "
                + "expectedContentHash to refuse the write when the file "
                + "changed since that read.";
    }

    @Override
    public boolean primary() {
        return false;
    }

    @Override
    public boolean deferred() {
        return true;
    }

    @Override
    public String searchHint() {
        return "Explicit CLIENT variant of file_write — targets the user's machine (foot host) regardless of the work target. Prefer file_write.";
    }

    @Override
    public Map<String, Object> paramsSchema() {
        return SCHEMA;
    }

    @Override
    public java.util.Set<String> labels() {
        // "client-file" tells the history-tagging hook to encode the
        // returned "path" as a CLIENT_FILE: resource key — see
        // planning/archive/process-history-search.md §5.1.
        return java.util.Set.of("write", "side-effect", "client-file");
    }

    @Override
    public @org.jspecify.annotations.Nullable String troubleshootingHint() {
        return "Requires CLIENT target — Foot must be connected. Permission denied = check path/owner; disk full = clean workspace; "
                + "contentHash mismatch = file changed since your read, read it again before overwriting.";
    }

    @Override
    public java.util.Set<String> prakLabels() {
        return java.util.Set.of("filesystem", "client");
    }

    @Override
    public Map<String, Object> invoke(Map<String, Object> params) {
        Object rawPath = params == null ? null : params.get("path");
        Object rawContent = params == null ? null : params.get("content");
        if (!(rawPath instanceof String path) || path.isBlank()) {
            throw new IllegalArgumentException("'path' is required");
        }
        if (!(rawContent instanceof String content)) {
            throw new IllegalArgumentException("'content' is required");
        }
        String expectedContentHash = expectedContentHashOrNull(params);
        Path p = ClientFilePaths.resolve(path);
        try {
            // If-Match before the write: the guard's whole point is that
            // nothing is overwritten on a stale expectation. A missing
            // file counts as stale too — the caller expected content that
            // is no longer there.
            if (expectedContentHash != null) {
                if (!Files.isRegularFile(p)) {
                    throw new IllegalArgumentException("File changed since it was read (it no longer exists) — "
                            + "re-check with client_file_read before writing");
                }
                String actual = ContentHashes.sha256Hex(p);
                if (!expectedContentHash.equals(actual)) {
                    throw new IllegalArgumentException("File changed since it was read (contentHash mismatch: expected "
                            + ContentHashes.abbreviate(expectedContentHash)
                            + ", found " + ContentHashes.abbreviate(actual)
                            + ") — read the file again before overwriting it");
                }
            }
            if (p.getParent() != null) {
                Files.createDirectories(p.getParent());
            }
            Files.writeString(
                    p,
                    content,
                    StandardCharsets.UTF_8,
                    StandardOpenOption.CREATE,
                    StandardOpenOption.TRUNCATE_EXISTING);
        } catch (IllegalArgumentException e) {
            throw e;
        } catch (Exception e) {
            throw new RuntimeException(ClientFilePaths.describeFailure(p, e, "Write"), e);
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("path", p.toAbsolutePath().toString());
        out.put("chars", content.length());
        out.put("contentHash", ContentHashes.sha256Hex(content));
        return out;
    }

    /**
     * Parses the optional If-Match guard: absent or {@code null} means
     * "no guard" (the pre-If-Match behaviour), a present value must be
     * a non-blank string — a blank one signals a confused caller and
     * is refused rather than silently ignored.
     */
    private static String expectedContentHashOrNull(Map<String, Object> params) {
        Object raw = params == null ? null : params.get("expectedContentHash");
        if (raw == null) return null;
        if (!(raw instanceof String s) || s.isBlank()) {
            throw new IllegalArgumentException("'expectedContentHash' must be a non-empty string — pass the "
                    + "contentHash from your last read, or omit it");
        }
        return s;
    }
}
