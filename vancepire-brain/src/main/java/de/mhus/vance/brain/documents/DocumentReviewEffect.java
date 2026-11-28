package de.mhus.vance.brain.documents;

import de.mhus.vance.api.documents.ReviewDecision;
import de.mhus.vance.api.inbox.AnswerPayload;
import de.mhus.vance.api.inbox.EffectDescription;
import de.mhus.vance.api.inbox.EffectFact;
import de.mhus.vance.api.inbox.ResolvedBy;
import de.mhus.vance.brain.permission.SecurityContextFactory;
import de.mhus.vance.shared.document.DocumentDocument;
import de.mhus.vance.shared.document.DocumentService;
import de.mhus.vance.shared.inbox.InboxEffect;
import de.mhus.vance.shared.inbox.MaximegalonDocument;
import de.mhus.vance.shared.permission.WriteActor;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.apache.commons.lang3.StringUtils;
import org.jspecify.annotations.Nullable;
import org.springframework.stereotype.Component;

/**
 * Carries out a document review that an agent asked for — the answer to the
 * inbox item <em>is</em> the person's decision, so approving or rejecting there
 * records it on the document exactly as the Cortex or the document list would.
 *
 * <p>The item's {@code effectRef} is {@code <documentId>@<contentHash>}: the
 * content the person was asked about. If the content changed since the request
 * (an AI wrote again, someone edited it), the answer is not applied — approving
 * unseen content through an old question would defeat the point. The item stays
 * answered and the failure is recorded on it.
 *
 * <p>Only a person decides: an auto-answer or an abstention never reaches
 * {@code onApproved}/{@code onRejected}, and a missing responder is refused
 * rather than turned into a system context.
 *
 * <p>See {@code specification/public/document-review.md}.
 */
@Component
@RequiredArgsConstructor
@Slf4j
public class DocumentReviewEffect implements InboxEffect {

    /** Registry key — persisted on inbox items, so it must stay stable. */
    public static final String EFFECT_TYPE = "document-review";

    /** Editor id of a decision made through an inbox answer — a person, not an agent. */
    static final String EDITOR_ID_INBOX = "_inbox";

    private final DocumentService documentService;
    private final SecurityContextFactory contextFactory;

    /** {@code effectRef} for a request about the content with the given hash. */
    public static String refOf(String documentId, String contentHash) {
        return documentId + "@" + contentHash;
    }

    @Override
    public String effectType() {
        return EFFECT_TYPE;
    }

    @Override
    public void onApproved(MaximegalonDocument item, AnswerPayload answer) {
        decide(item, answer, ReviewDecision.APPROVE);
    }

    @Override
    public void onRejected(MaximegalonDocument item, AnswerPayload answer) {
        decide(item, answer, ReviewDecision.REJECT);
    }

    private void decide(MaximegalonDocument item, AnswerPayload answer, ReviewDecision decision) {
        Ref ref = parse(item.getEffectRef());
        String decidedBy = answer.getAnsweredBy();
        if (item.getResolvedBy() != ResolvedBy.USER || StringUtils.isBlank(decidedBy)) {
            throw new IllegalStateException("document-review '" + item.getEffectRef()
                    + "': the answer was not given by a person (resolvedBy=" + item.getResolvedBy() + ")");
        }
        DocumentDocument doc = documentService
                .findById(ref.documentId())
                .filter(d -> d.getTenantId().equals(item.getTenantId()))
                .orElseThrow(() -> new IllegalStateException("the document of this review no longer exists"));
        try {
            // the hash is checked inside the decision, against the very content it records
            documentService.decideReview(
                    doc.getId(),
                    decision,
                    answer.getReason(),
                    DocumentService.WriterIdentity.of(EDITOR_ID_INBOX, decidedBy, decidedBy),
                    WriteActor.user(contextFactory.forToolSubject(item.getTenantId(), decidedBy)),
                    ref.contentHash());
        } catch (DocumentService.ReviewContentChangedException e) {
            throw new IllegalStateException(
                    "the content of '" + doc.getPath()
                            + "' changed since the review was requested; nothing was recorded",
                    e);
        }
        log.info("document-review '{}' {} by '{}'", doc.getPath(), decision, decidedBy);
    }

    /**
     * What approving would approve, read from the document itself — never from the
     * item's body, which only quotes what the agent wrote.
     */
    @Override
    public Optional<EffectDescription> describe(MaximegalonDocument item) {
        if (StringUtils.isBlank(item.getEffectRef())) {
            return Optional.empty();
        }
        Ref ref;
        try {
            ref = parse(item.getEffectRef());
        } catch (IllegalStateException e) {
            return Optional.empty();
        }
        return documentService
                .findById(ref.documentId())
                .filter(d -> d.getTenantId().equals(item.getTenantId()))
                .map(doc -> {
                    boolean unchanged = ref.contentHash().equals(documentService.contentHashOf(doc));
                    List<EffectFact> facts = new ArrayList<>();
                    facts.add(new EffectFact("Document", doc.getProjectId() + "/" + doc.getPath()));
                    facts.add(new EffectFact(
                            "Review state", doc.effectiveReviewState().name()));
                    facts.add(new EffectFact(
                            "Content", unchanged ? "unchanged since the request" : "changed since the request"));
                    return new EffectDescription(
                            doc.effectiveReviewState().name(),
                            unchanged ? null : "The content changed; an answer here will not be applied.",
                            List.copyOf(facts));
                });
    }

    private static Ref parse(@Nullable String effectRef) {
        int at = effectRef == null ? -1 : effectRef.indexOf('@');
        if (at <= 0 || at == effectRef.length() - 1) {
            throw new IllegalStateException("document-review effectRef is malformed: '" + effectRef + "'");
        }
        return new Ref(effectRef.substring(0, at), effectRef.substring(at + 1));
    }

    private record Ref(String documentId, String contentHash) {}
}
