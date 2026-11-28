package de.mhus.vance.brain.tools.kinds;

import de.mhus.vance.shared.document.DocumentDocument;
import de.mhus.vance.shared.document.DocumentService;
import de.mhus.vance.toolpack.Tool;
import de.mhus.vance.toolpack.ToolException;
import de.mhus.vance.toolpack.ToolInvocationContext;
import de.mhus.vance.toolpack.ToolLabels;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

/**
 * Restore a trashed document from {@code _vance/trash/} back to its
 * original path (or to a path the caller specifies). Errors when the
 * target path is occupied — caller picks a different one.
 */
@Component
@RequiredArgsConstructor
public class DocRestoreTool implements Tool {

    private static final Map<String, Object> SCHEMA = Map.of(
            "type", "object",
            "properties", buildProps(),
            "required", List.of());

    private static Map<String, Object> buildProps() {
        Map<String, Object> p = new LinkedHashMap<>(KindToolSupport.documentSelectorProperties());
        p.put(
                "newPath",
                Map.of(
                        "type",
                        "string",
                        "description",
                        "Optional target path. Default: the original path remembered "
                                + "when the document was trashed (header `_trash-original-path`)."));
        return p;
    }

    private final KindToolSupport support;

    @Override
    public String name() {
        return "doc_restore";
    }

    @Override
    public String description() {
        return "Restore a trashed document from `_vance/trash/`. By default it goes back to its "
                + "original path; pass `newPath` to land it somewhere else. Errors when the "
                + "target is already occupied.";
    }

    @Override
    public boolean primary() {
        return false;
    }

    @Override
    public Set<String> labels() {
        return Set.of(ToolLabels.WORKER, "doc-management", "write", "document");
    }

    @Override
    public Map<String, Object> paramsSchema() {
        return SCHEMA;
    }

    @Override
    public Map<String, Object> invoke(Map<String, Object> params, ToolInvocationContext ctx) {
        DocumentDocument doc = support.loadDocument(params, ctx);
        String newPath = KindToolSupport.paramString(params, "newPath");
        // The trash lifecycle is authorized against the path the document is *visible* at — where it lived
        // or where it goes — not against its path in _vance/trash/, which is reserved (project ADMIN) and
        // would lock every non-admin out of undoing their own delete. DocumentService.restore asks again.
        String target = newPath != null ? newPath : originalPathOf(doc);
        if (target == null) {
            throw new ToolException("Cannot restore: no original path is recorded and no newPath was given");
        }
        support.enforceDocWrite(ctx, doc.getProjectId(), target, de.mhus.vance.shared.permission.Action.WRITE);
        DocumentDocument restored;
        try {
            restored = support.documentService().restore(doc.getId(), newPath, support.writeActor(ctx, target));
        } catch (DocumentService.DocumentAlreadyExistsException e) {
            throw new ToolException(e.getMessage(), e);
        } catch (IllegalArgumentException e) {
            throw new ToolException(e.getMessage(), e);
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("documentId", restored.getId());
        out.put("trashPath", doc.getPath());
        out.put("restoredPath", restored.getPath());
        return out;
    }

    private static @org.jspecify.annotations.Nullable String originalPathOf(DocumentDocument doc) {
        Map<String, String> headers = doc.getHeaders();
        String original = headers == null ? null : headers.get(DocumentService.TRASH_ORIGINAL_PATH_HEADER);
        return original == null || original.isBlank() ? null : original;
    }
}
