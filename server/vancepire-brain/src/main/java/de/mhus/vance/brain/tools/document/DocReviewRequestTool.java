package de.mhus.vance.brain.tools.document;

import de.mhus.vance.api.documents.ReviewState;
import de.mhus.vance.api.inbox.Criticality;
import de.mhus.vance.api.inbox.MaximegalonDocumentRef;
import de.mhus.vance.api.inbox.MaximegalonType;
import de.mhus.vance.brain.documents.DocumentReviewEffect;
import de.mhus.vance.brain.permission.SecurityContextFactory;
import de.mhus.vance.brain.tools.kinds.KindToolSupport;
import de.mhus.vance.shared.document.DocumentDocument;
import de.mhus.vance.shared.document.DocumentService;
import de.mhus.vance.shared.inbox.MaximegalonDocument;
import de.mhus.vance.shared.inbox.MaximegalonService;
import de.mhus.vance.shared.permission.Action;
import de.mhus.vance.shared.permission.PermissionService;
import de.mhus.vance.shared.permission.Resource;
import de.mhus.vance.toolpack.Tool;
import de.mhus.vance.toolpack.ToolException;
import de.mhus.vance.toolpack.ToolInvocationContext;
import de.mhus.vance.toolpack.ToolLabels;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

/**
 * Ask the person the agent works for to review a document: the document is marked
 * {@code REVIEW_REQUESTED} and an approval item lands in that person's inbox.
 * Answering the item <em>is</em> the decision ({@link DocumentReviewEffect}); the
 * agent cannot approve anything itself and has no tool that does.
 *
 * <p>The request is about the content as it is now. If the content changes before
 * the person answers, the answer is not applied and the document goes back to
 * {@code AI_EDITED} — an agent that keeps writing has to ask again.
 *
 * <p>See {@code specification/public/document-review.md}.
 */
@Component
@Slf4j
public class DocReviewRequestTool implements Tool {

    private static final Map<String, Object> SCHEMA = Map.of(
            "type", "object",
            "properties", buildProps(),
            "required", java.util.List.of());

    private static Map<String, Object> buildProps() {
        Map<String, Object> p = new LinkedHashMap<>(KindToolSupport.documentSelectorPropertiesWithIdAlias());
        p.put(
                "note",
                Map.of(
                        "type", "string",
                        "description", "Optional note for the reviewer: what to look at, or what changed."));
        return p;
    }

    private final DocumentService documentService;
    private final MaximegalonService inboxItemService;
    private final PermissionService permissionService;
    private final SecurityContextFactory contextFactory;
    private final KindToolSupport support;

    public DocReviewRequestTool(
            DocumentService documentService,
            MaximegalonService inboxItemService,
            PermissionService permissionService,
            SecurityContextFactory contextFactory,
            KindToolSupport support) {
        this.documentService = documentService;
        this.inboxItemService = inboxItemService;
        this.permissionService = permissionService;
        this.contextFactory = contextFactory;
        this.support = support;
    }

    @Override
    public String name() {
        return "doc_review_request";
    }

    @Override
    public String description() {
        return "Ask the person you work for to review a document before it goes out. The document is marked "
                + "as waiting for approval and an approval item is put in their inbox; their answer there "
                + "approves or rejects exactly the content as it is now. You cannot approve a document "
                + "yourself. If you change the document afterwards the request lapses — ask again when you "
                + "are done writing.";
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
        return "Ask a person to review and approve a document before it is sent out";
    }

    @Override
    public String troubleshootingHint() {
        return "Only the person decides, in their inbox, in the document properties or in the document list. "
                + "Call it once you are finished writing — a later write undoes the request.";
    }

    @Override
    public Set<String> labels() {
        return Set.of(ToolLabels.WORKER, "write", "document", "review");
    }

    @Override
    public Map<String, Object> paramsSchema() {
        return SCHEMA;
    }

    @Override
    public Map<String, Object> invoke(Map<String, Object> params, ToolInvocationContext ctx) {
        String tenantId = ctx.tenantId();
        String userId = ctx.userId();
        if (tenantId == null || userId == null || userId.isBlank()) {
            throw new ToolException("doc_review_request needs a person to ask, and this context has none");
        }
        DocumentDocument doc = support.loadDocument(KindToolSupport.withIdAlias(params), ctx);

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("id", doc.getId());
        out.put("path", doc.getPath());
        if (doc.effectiveReviewState() == ReviewState.REVIEW_REQUESTED) {
            out.put("requested", false);
            out.put("reason", "A review of this document is already waiting for an answer.");
            return out;
        }

        // Delivery to the person's own inbox — checked like any inbox post.
        permissionService.enforce(
                contextFactory.forToolSubject(tenantId, userId),
                new Resource.InboxItem(tenantId, null, userId),
                Action.WRITE);
        String contentHash = documentService.contentHashOf(doc);
        try {
            documentService.requestReview(
                    doc.getId(), DocumentService.TOOL_IDENTITY, contextFactory.writeActor(ctx, doc.getPath()));
        } catch (IllegalStateException | DocumentService.ReviewContentChangedException e) {
            throw new ToolException(e.getMessage(), e);
        }

        String shown = doc.getTitle() == null || doc.getTitle().isBlank() ? doc.getPath() : doc.getTitle();
        Object note = params == null ? null : params.get("note");
        MaximegalonDocument item = inboxItemService.create(MaximegalonDocument.builder()
                .tenantId(tenantId)
                .originatorUserId(userId)
                .assignedToUserId(userId)
                .originProcessId(ctx.processId())
                .originSessionId(ctx.sessionId())
                .type(MaximegalonType.APPROVAL)
                .criticality(Criticality.NORMAL)
                .title("Review requested: " + shown)
                .body(note instanceof String s && !s.isBlank() ? s.trim() : null)
                .documentRef(MaximegalonDocumentRef.builder()
                        .documentId(doc.getId())
                        .projectId(doc.getProjectId())
                        .path(doc.getPath())
                        .title(doc.getTitle())
                        .mimeType(doc.getMimeType())
                        .build())
                .effectType(DocumentReviewEffect.EFFECT_TYPE)
                .effectRef(DocumentReviewEffect.refOf(doc.getId(), contentHash))
                .requiresAction(true)
                .build());
        log.info("DocReviewRequestTool tenant='{}' id='{}' inboxItem='{}'", tenantId, doc.getId(), item.getId());

        out.put("requested", true);
        out.put("reviewState", ReviewState.REVIEW_REQUESTED.name());
        out.put("inboxItemId", item.getId());
        out.put("askedPerson", userId);
        return out;
    }
}
