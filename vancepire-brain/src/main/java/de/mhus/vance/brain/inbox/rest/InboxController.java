package de.mhus.vance.brain.inbox.rest;

import de.mhus.vance.api.inbox.AnswerPayload;
import de.mhus.vance.api.inbox.Criticality;
import de.mhus.vance.api.inbox.EffectDescription;
import de.mhus.vance.api.inbox.InboxAnswerRequest;
import de.mhus.vance.api.inbox.InboxComposeRequest;
import de.mhus.vance.api.inbox.InboxComposeResponse;
import de.mhus.vance.api.inbox.InboxCountResponse;
import de.mhus.vance.api.inbox.InboxDelegateRequest;
import de.mhus.vance.api.inbox.InboxDiscussionOpenRequest;
import de.mhus.vance.api.inbox.InboxFollowRequest;
import de.mhus.vance.api.inbox.InboxInviteRequest;
import de.mhus.vance.api.inbox.InboxListResponse;
import de.mhus.vance.api.inbox.InboxMessagePostRequest;
import de.mhus.vance.api.inbox.InboxParticipantRemoveRequest;
import de.mhus.vance.api.inbox.InboxReactRequest;
import de.mhus.vance.api.inbox.InboxReadRequest;
import de.mhus.vance.api.inbox.InboxRecipientDto;
import de.mhus.vance.api.inbox.InboxRecipientKind;
import de.mhus.vance.api.inbox.InboxRecipientsResponse;
import de.mhus.vance.api.inbox.InboxShareRequest;
import de.mhus.vance.api.inbox.InboxTagsResponse;
import de.mhus.vance.api.inbox.MaximegalonDocumentRef;
import de.mhus.vance.api.inbox.MaximegalonDto;
import de.mhus.vance.api.inbox.MaximegalonStatus;
import de.mhus.vance.api.inbox.MaximegalonType;
import de.mhus.vance.api.inbox.ResolvedBy;
import de.mhus.vance.brain.inbox.InboxMapper;
import de.mhus.vance.brain.permission.RequestAuthority;
import de.mhus.vance.shared.access.AccessFilterBase;
import de.mhus.vance.shared.document.DocumentDocument;
import de.mhus.vance.shared.document.DocumentService;
import de.mhus.vance.shared.inbox.InboxEffectRegistry;
import de.mhus.vance.shared.inbox.MaximegalonDocument;
import de.mhus.vance.shared.inbox.MaximegalonRuleException;
import de.mhus.vance.shared.inbox.MaximegalonService;
import de.mhus.vance.shared.permission.Action;
import de.mhus.vance.shared.permission.Resource;
import de.mhus.vance.shared.project.ProjectDocument;
import de.mhus.vance.shared.project.ProjectService;
import de.mhus.vance.shared.team.TeamDocument;
import de.mhus.vance.shared.team.TeamService;
import de.mhus.vance.shared.user.UserDocument;
import de.mhus.vance.shared.user.UserService;
import de.mhus.vance.shared.user.UserStatus;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.Valid;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.apache.commons.lang3.StringUtils;
import org.jspecify.annotations.Nullable;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

/**
 * REST endpoints for the Web-UI inbox editor. WebSocket variants
 * (used by {@code vance-foot}) live under
 * {@code de.mhus.vance.brain.inbox.handlers.*} and stay untouched —
 * this controller is a parallel REST facade with the same semantics.
 *
 * <p>Tenant in the path is validated by {@code BrainAccessFilter}
 * against the JWT's {@code tid} claim. The {@code username} claim
 * drives the cross-user authorisation rule:
 *
 * <ul>
 *   <li>An item with {@code assignedToUserId == currentUser} is
 *       always reachable (personal inbox).</li>
 *   <li>An item with a different assignee is reachable iff that
 *       assignee shares a {@link TeamDocument} with the current
 *       user (team inbox).</li>
 *   <li>Anything else → 404 (we hide existence rather than 403).</li>
 * </ul>
 */
@RestController
@RequiredArgsConstructor
@Slf4j
public class InboxController {

    /**
     * How many threads the by-document listing looks at. Same order as every
     * other picker-shaped read in the house (the document search shows 40), and
     * the panel it feeds is a narrow column without pagination.
     */
    private static final int BY_DOCUMENT_LIMIT = 40;

    /**
     * Default and hard ceiling for the recipient search. A picker is not a
     * directory: beyond this, narrowing the query is the way forward, and the
     * {@code truncated} flag says so instead of silently hiding the rest.
     */
    private static final int RECIPIENT_LIMIT = 100;

    private final MaximegalonService inboxItemService;
    private final InboxEffectRegistry effectRegistry;
    private final TeamService teamService;
    private final ProjectService projectService;
    private final RequestAuthority authority;
    private final de.mhus.vance.brain.inbox.InboxAuthz inboxAuthz;
    private final DocumentService documentService;
    private final UserService userService;

    // ──────────────────── Read ────────────────────

    /**
     * List inbox items. Filters:
     * <ul>
     *   <li>{@code assignedTo} — single userId. {@code "self"} (or
     *       missing) means current user. {@code "team:<teamName>"}
     *       expands to all members of that team <em>except</em> the
     *       current user (the team-inbox view).</li>
     *   <li>{@code status} — {@code PENDING / ANSWERED / DISMISSED /
     *       ARCHIVED}. Missing → all statuses.</li>
     *   <li>{@code tag} — single tag. Missing → no tag filter.</li>
     * </ul>
     */
    @GetMapping("/brain/{tenant}/inbox")
    public InboxListResponse list(
            @PathVariable("tenant") String tenant,
            @RequestParam(value = "assignedTo", required = false) @Nullable String assignedTo,
            @RequestParam(value = "status", required = false) @Nullable MaximegalonStatus status,
            @RequestParam(value = "tag", required = false) @Nullable String tag,
            HttpServletRequest httpRequest) {
        authority.enforce(httpRequest, new Resource.Tenant(tenant), Action.READ);
        String currentUser = currentUser(httpRequest);
        List<String> targetUsers = resolveTargetUsers(tenant, currentUser, assignedTo);
        List<MaximegalonDocument> docs = inboxItemService.listFiltered(tenant, targetUsers, status, tag);
        // The list query leaves the transcripts behind; the sizes come back in
        // a counting query, so a row can show that a thread has a discussion
        // without transferring it.
        List<MaximegalonDto> dtos = InboxMapper.toDtos(
                docs,
                inboxItemService.countMessages(
                        tenant,
                        docs.stream()
                                .map(MaximegalonDocument::getId)
                                .filter(Objects::nonNull)
                                .toList()));
        return InboxListResponse.builder().items(dtos).count(dtos.size()).build();
    }

    /**
     * Pending-item counts for the topbar badge. Same {@code assignedTo}
     * grammar (and therefore the same authorisation) as {@link #list} —
     * missing means the personal inbox.
     *
     * <p>Separate from {@link #list} on purpose: the badge renders on every
     * editor page and only needs two numbers, while the list transfers every
     * pending body and payload.
     */
    @GetMapping("/brain/{tenant}/inbox/count")
    public InboxCountResponse count(
            @PathVariable("tenant") String tenant,
            @RequestParam(value = "assignedTo", required = false) @Nullable String assignedTo,
            HttpServletRequest httpRequest) {
        authority.enforce(httpRequest, new Resource.Tenant(tenant), Action.READ);
        String currentUser = currentUser(httpRequest);
        List<String> targetUsers = resolveTargetUsers(tenant, currentUser, assignedTo);
        MaximegalonService.PendingCounts counts = inboxItemService.countPending(tenant, targetUsers);
        // The badge counts unread, which is per-person by nature: there is no
        // such thing as "unread for a team". When a team view is requested the
        // alarm numbers stay at zero and only the stock is reported.
        MaximegalonService.BadgeCounts badge = assignedTo == null
                ? inboxItemService.countBadge(tenant, currentUser)
                : new MaximegalonService.BadgeCounts(0, 0, counts.total());
        return InboxCountResponse.builder()
                .unread(badge.unread())
                .unreadRequiresAction(badge.unreadRequiresAction())
                .pending(counts.total())
                .requiresAction(counts.requiresAction())
                .build();
    }

    /**
     * Threads whose object is the given document — the Cortex discussion tab.
     *
     * <p>This is the endpoint where the inbox turns from a filing place into a
     * query, and the visibility rule is the interesting part: it stays
     * {@code maySee}. Being able to read a document must <b>not</b> be a back
     * door into other people's conversations about it — document access and
     * conversation access are different permissions, and folding them together
     * would make every share a disclosure.
     *
     * <p>The consequence is deliberate and has to be handled by the client: the
     * answer can be <b>empty while threads exist</b>. The empty state therefore
     * says "no discussions", never "none you may see" — the second phrasing
     * would confirm existence, which is the thing the filter is protecting.
     *
     * <p>Bounded at {@link #BY_DOCUMENT_LIMIT}, and the bound is reported. How
     * many threads a document collects is written by whatever automation posts
     * them, so an unbounded read here is a promise about somebody else's
     * behaviour. {@code truncated} means "there are older ones I did not look
     * at" — deliberately not "there are more you may see", because the
     * visibility filter runs after the window and counting past it would cost
     * the very read the ceiling avoids.
     */
    @GetMapping("/brain/{tenant}/inbox/by-document/{documentId}")
    public InboxListResponse byDocument(
            @PathVariable("tenant") String tenant,
            @PathVariable("documentId") String documentId,
            HttpServletRequest httpRequest) {
        authority.enforce(httpRequest, new Resource.Tenant(tenant), Action.READ);
        String currentUser = currentUser(httpRequest);
        // One more than we show: the extra row is how we learn that the window
        // has an outside, without a second counting query.
        List<MaximegalonDocument> page = inboxItemService.listByDocument(tenant, documentId, BY_DOCUMENT_LIMIT + 1);
        boolean truncated = page.size() > BY_DOCUMENT_LIMIT;
        List<MaximegalonDocument> visible = new ArrayList<>();
        for (MaximegalonDocument doc : truncated ? page.subList(0, BY_DOCUMENT_LIMIT) : page) {
            if (inboxAuthz.maySee(tenant, currentUser, doc)) visible.add(doc);
        }
        List<MaximegalonDto> dtos = InboxMapper.toDtos(
                visible,
                inboxItemService.countMessages(
                        tenant,
                        visible.stream()
                                .map(MaximegalonDocument::getId)
                                .filter(Objects::nonNull)
                                .toList()));
        return InboxListResponse.builder()
                .items(dtos)
                .count(dtos.size())
                .truncated(truncated)
                .build();
    }

    /**
     * Open a discussion about a document — the "+" in the Cortex discussion tab.
     *
     * <p>Deliberately narrow, because the neighbouring door already exists:
     * pointing somebody at a document is a Milliways share, and it lands in the
     * same tab. This endpoint serves what that cannot — a thread addressed to
     * <em>yourself</em> (the share path refuses self-delivery) and one whose
     * point is a question.
     *
     * <p>Three checks, and each answers a different question. Tenant READ: may
     * this person be here at all. Document READ: the thread snapshots the
     * document's title and path, so creating one about a document the caller
     * cannot read would leak its name. Inbox WRITE on the recipient: putting a
     * matter on someone's desk spends their attention — the same rule
     * {@code invite}, {@code delegate} and {@code inbox_post} apply.
     *
     * <p>{@code requiresAction=false} always. See
     * {@link InboxDiscussionOpenRequest} for why an ask would be wrong here.
     */
    @PostMapping("/brain/{tenant}/inbox/discussions")
    public ResponseEntity<MaximegalonDto> openDiscussion(
            @PathVariable("tenant") String tenant,
            @Valid @RequestBody InboxDiscussionOpenRequest request,
            HttpServletRequest httpRequest) {
        authority.enforce(httpRequest, new Resource.Tenant(tenant), Action.READ);
        String currentUser = currentUser(httpRequest);
        String assignee = StringUtils.isBlank(request.getAssignedToUserId())
                ? currentUser
                : request.getAssignedToUserId().trim();

        // A discussion may be anchored to a document — then reading that
        // document is part of opening the thread — or stand free on its own
        // title and body. The type follows the object, as everywhere else:
        // a thread with a document is about one, a free thread is plain text.
        @Nullable DocumentDocument doc = null;
        if (!StringUtils.isBlank(request.getDocumentId())) {
            doc = documentService
                    .findById(request.getDocumentId())
                    .filter(d -> tenant.equals(d.getTenantId()))
                    .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "Document not found"));
            authority.enforce(
                    httpRequest, new Resource.Document(tenant, doc.getProjectId(), doc.getPath()), Action.READ);
        }
        authority.enforce(httpRequest, new Resource.InboxItem(tenant, "", assignee), Action.WRITE);

        MaximegalonDocument.MaximegalonDocumentBuilder builder = MaximegalonService.discussion(
                tenant, currentUser, assignee, request.getTitle().trim(), request.getBody());
        if (doc != null) {
            builder.type(MaximegalonType.OUTPUT_DOCUMENT)
                    .documentRef(MaximegalonDocumentRef.builder()
                            .documentId(doc.getId())
                            .projectId(doc.getProjectId())
                            .path(doc.getPath())
                            .title(doc.getTitle())
                            .mimeType(doc.getMimeType())
                            .build());
        }
        MaximegalonDocument created = inboxItemService.create(builder.build());
        return ResponseEntity.ok(InboxMapper.toDto(created));
    }

    /** Single item — same authorisation as list. */
    @GetMapping("/brain/{tenant}/inbox/{id}")
    public MaximegalonDto findOne(
            @PathVariable("tenant") String tenant, @PathVariable("id") String id, HttpServletRequest httpRequest) {
        MaximegalonDocument doc = loadVisible(tenant, id, httpRequest);
        return InboxMapper.toDto(doc);
    }

    /**
     * Server-rendered facts about what answering this item will execute —
     * present only for items that carry an {@code InboxEffect}.
     *
     * <p>Separate from the item itself on purpose: these facts come from
     * the effect's own storage and stay current (a request may have
     * failed or lapsed since the item was written), while the item's body
     * carries only the requester's stated reason.
     *
     * @return 204 when the item declares no effect, or the effect has
     *         nothing to show
     */
    @GetMapping("/brain/{tenant}/inbox/{id}/effect")
    public ResponseEntity<EffectDescription> effect(
            @PathVariable("tenant") String tenant, @PathVariable("id") String id, HttpServletRequest httpRequest) {
        MaximegalonDocument doc = loadVisible(tenant, id, httpRequest);
        return effectRegistry
                .describe(doc)
                .map(ResponseEntity::ok)
                .orElseGet(() -> ResponseEntity.noContent().build());
    }

    /**
     * Distinct tags currently in use across the items the user
     * may see (own inbox + every team they're a member of). Used
     * by the sidebar to render the tag list.
     */
    @GetMapping("/brain/{tenant}/inbox/tags")
    public InboxTagsResponse tags(@PathVariable("tenant") String tenant, HttpServletRequest httpRequest) {
        authority.enforce(httpRequest, new Resource.Tenant(tenant), Action.READ);
        String currentUser = currentUser(httpRequest);
        Set<String> userScope = new LinkedHashSet<>();
        userScope.add(currentUser);
        for (TeamDocument t : teamService.byMember(tenant, currentUser)) {
            if (t.getMembers() != null) userScope.addAll(t.getMembers());
        }
        List<String> tags = inboxItemService.distinctTags(tenant, new ArrayList<>(userScope));
        tags.sort(String::compareToIgnoreCase);
        return InboxTagsResponse.builder().tags(tags).build();
    }

    // ──────────────────── Compose ────────────────────

    /**
     * Who the compose dialog may offer, as a search: users the caller may
     * deliver an inbox item to, plus the caller's teams — both matching
     * {@code q} against name or title, case-insensitively.
     *
     * <p>For users, the list is provider-filtered by the same {@code InboxItem
     * WRITE} check the delivery itself passes, so the picker cannot offer a
     * recipient the send would then refuse. Self is in the list: a note to
     * oneself is a legitimate delivery, and unlike the Milliways share path
     * nothing here requires a subject to deliver — the share handler excludes
     * the sharer because sharing is a human-to-human act, composing is not only
     * that.
     *
     * <p>Teams come first, and only the caller's own: the team-inbox view
     * draws the same line, membership is what makes the fan-out meaningful
     * (see {@link #compose}), and a team result is the "many desks" pick —
     * burying it under a hundred users would hide the bulk option.
     *
     * <p>Bounded at {@link #RECIPIENT_LIMIT}; {@code truncated} means the
     * page is full, not that these are all of them.
     */
    @GetMapping("/brain/{tenant}/inbox/recipients")
    public InboxRecipientsResponse recipients(
            @PathVariable("tenant") String tenant,
            @RequestParam(value = "q", required = false) @Nullable String q,
            @RequestParam(value = "limit", required = false) @Nullable Integer limit,
            HttpServletRequest httpRequest) {
        authority.enforce(httpRequest, new Resource.Tenant(tenant), Action.READ);
        String currentUser = currentUser(httpRequest);
        String query = q == null ? "" : q.trim().toLowerCase();
        int max = limit == null ? RECIPIENT_LIMIT : Math.min(Math.max(limit, 1), RECIPIENT_LIMIT);

        List<InboxRecipientDto> teams = new ArrayList<>();
        for (TeamDocument team : teamService.byMember(tenant, currentUser)) {
            if (!matches(query, team.getName(), team.getTitle())) continue;
            teams.add(InboxRecipientDto.builder()
                    .kind(InboxRecipientKind.TEAM)
                    .name(team.getName())
                    .displayName(displayName(team.getTitle(), team.getName()))
                    .build());
        }
        teams.sort(Comparator.comparing(InboxRecipientDto::getDisplayName, String.CASE_INSENSITIVE_ORDER));

        List<InboxRecipientDto> users = new ArrayList<>();
        // Teams alone can fill the page; in that case the user walk — whose
        // per-iteration cost is the permission check — is skipped entirely.
        boolean truncated = teams.size() > max;
        if (!truncated) {
            for (UserDocument user : userService.all(tenant)) {
                // Service accounts are not addressees: composing is a
                // human-to-human act, and an automated identity's inbox is not
                // a desk anybody reads.
                if (user.isServiceAccount()) continue;
                if (user.getStatus() != UserStatus.ACTIVE) continue;
                if (!matches(query, user.getName(), user.getTitle())) continue;
                // The WRITE check is the expensive step; once the page is full
                // the outcome is decided and the walk stops.
                if (teams.size() + users.size() >= max) {
                    truncated = true;
                    break;
                }
                if (!authority.check(httpRequest, new Resource.InboxItem(tenant, "", user.getName()), Action.WRITE)) {
                    continue;
                }
                users.add(InboxRecipientDto.builder()
                        .kind(InboxRecipientKind.USER)
                        .name(user.getName())
                        .displayName(displayName(user.getTitle(), user.getName()))
                        .build());
            }
        }
        users.sort(Comparator.comparing(InboxRecipientDto::getDisplayName, String.CASE_INSENSITIVE_ORDER));

        List<InboxRecipientDto> merged = new ArrayList<>(teams.size() + users.size());
        merged.addAll(teams);
        merged.addAll(users);
        if (merged.size() > max) {
            merged = new ArrayList<>(merged.subList(0, max));
            truncated = true;
        }
        return InboxRecipientsResponse.builder()
                .recipients(merged)
                .truncated(truncated)
                .build();
    }

    /**
     * Compose a message into an inbox — title and body, no object attached.
     * The free case between the two siblings that both need one: a Milliways
     * share delivers a pointer at a document, a discussion opens a thread
     * <em>about</em> a document, and this delivers whatever the sender wrote.
     *
     * <p>One address or the other, never both: {@code assignedToUserId} lands
     * on one desk, {@code teamName} fans out to one thread per member of a
     * team the caller belongs to. Fan-out, not one shared thread, because
     * read state is a person's fact, a clarification belongs to one matter,
     * and the inbox model has no collective assignee — the same shape the
     * Milliways multi-recipient share produces. The sender is not fanned out
     * to (they wrote it), and each member still passes the delivery gate
     * individually; who actually got it is the answer, not an assumption.
     *
     * <p>Checks, each answering a different question. Tenant READ: may this
     * person be here at all. Recipient exists (or team + membership): an item
     * for a name that is nobody is undeliverable mail — it would sit unseen
     * forever and keep a badge nobody owns. Inbox WRITE on the recipient:
     * delivering spends their attention — the same rule {@code invite},
     * {@code delegate} and {@code inbox_post} apply.
     *
     * <p>{@code requiresAction=false} always, for the reason
     * {@link InboxComposeRequest} documents: nothing waits on a hand-written
     * message, so making it an ask would create a permanently-open badge item
     * with no process behind it to resolve. A wanted reply happens in the
     * thread's clarification. Herkunft is distinguishable by tag: {@code share}
     * against {@code discussion} against {@code message}.
     */
    @PostMapping("/brain/{tenant}/inbox/messages")
    public ResponseEntity<InboxComposeResponse> compose(
            @PathVariable("tenant") String tenant,
            @Valid @RequestBody InboxComposeRequest request,
            HttpServletRequest httpRequest) {
        authority.enforce(httpRequest, new Resource.Tenant(tenant), Action.READ);
        String currentUser = currentUser(httpRequest);
        if (request.getTeamName() != null && request.getAssignedToUserId() != null) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Pick one address: a user or a team, not both");
        }
        InboxComposeResponse response = request.getTeamName() != null
                ? composeToTeam(tenant, currentUser, request, httpRequest)
                : composeToUser(tenant, currentUser, request, httpRequest);
        return ResponseEntity.status(HttpStatus.CREATED).body(response);
    }

    private InboxComposeResponse composeToUser(
            String tenant, String currentUser, InboxComposeRequest request, HttpServletRequest httpRequest) {
        String assignee = StringUtils.isBlank(request.getAssignedToUserId())
                ? currentUser
                : request.getAssignedToUserId().trim();
        UserDocument recipient = userService
                .findByTenantAndName(tenant, assignee)
                .filter(u -> !u.isServiceAccount())
                .filter(u -> u.getStatus() == UserStatus.ACTIVE)
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "Unknown recipient"));
        authority.enforce(httpRequest, new Resource.InboxItem(tenant, "", recipient.getName()), Action.WRITE);
        createMessage(tenant, currentUser, recipient.getName(), request);
        return InboxComposeResponse.builder()
                .deliveredTo(new ArrayList<>(List.of(recipient.getName())))
                .build();
    }

    /**
     * The fan-out. Membership is the entry gate — the same 404 the
     * team-inbox view answers for a team the caller is not in, hiding
     * existence rather than explaining it. Skips the sender (they wrote it)
     * and anyone the delivery gate refuses, and refuses the whole send when
     * nobody was reachable: a team whose only member is the sender has no
     * other desk to land on, and 201 with an empty list would read as
     * "done" to a client that just told its user the send succeeded.
     */
    private InboxComposeResponse composeToTeam(
            String tenant, String currentUser, InboxComposeRequest request, HttpServletRequest httpRequest) {
        String teamName = request.getTeamName().trim();
        TeamDocument team = teamService
                .findByTenantAndName(tenant, teamName)
                .orElseThrow(
                        () -> new ResponseStatusException(HttpStatus.NOT_FOUND, "Unknown team '" + teamName + "'"));
        List<String> members = team.getMembers() == null ? List.of() : team.getMembers();
        if (!members.contains(currentUser)) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "Unknown team '" + teamName + "'");
        }
        List<String> delivered = new ArrayList<>();
        for (String member : members) {
            if (member.equals(currentUser)) continue;
            UserDocument recipient = userService
                    .findByTenantAndName(tenant, member)
                    .filter(u -> !u.isServiceAccount())
                    .filter(u -> u.getStatus() == UserStatus.ACTIVE)
                    .orElse(null);
            if (recipient == null) continue;
            if (!authority.check(httpRequest, new Resource.InboxItem(tenant, "", member), Action.WRITE)) {
                continue;
            }
            createMessage(tenant, currentUser, member, request);
            delivered.add(member);
        }
        if (delivered.isEmpty()) {
            throw new MaximegalonRuleException(
                    MaximegalonRuleException.NO_DELIVERABLE_MEMBERS,
                    "No member of team '" + teamName + "' could be reached");
        }
        return InboxComposeResponse.builder().deliveredTo(delivered).build();
    }

    private MaximegalonDocument createMessage(
            String tenant, String originator, String assignee, InboxComposeRequest request) {
        return inboxItemService.create(MaximegalonDocument.builder()
                .tenantId(tenant)
                .originatorUserId(originator)
                .assignedToUserId(assignee)
                .type(MaximegalonType.OUTPUT_TEXT)
                .criticality(Criticality.NORMAL)
                .status(MaximegalonStatus.PENDING)
                .requiresAction(false)
                .title(request.getTitle().trim())
                .body(request.getBody())
                .tags(new ArrayList<>(List.of("message")))
                .build());
    }

    // ──────────────────── Mutations ────────────────────

    @PostMapping("/brain/{tenant}/inbox/{id}/answer")
    public ResponseEntity<MaximegalonDto> answer(
            @PathVariable("tenant") String tenant,
            @PathVariable("id") String id,
            @Valid @RequestBody InboxAnswerRequest request,
            HttpServletRequest httpRequest) {
        String currentUser = currentUser(httpRequest);
        MaximegalonDocument doc = loadDecidable(tenant, id, httpRequest);
        authority.enforce(httpRequest, inboxResource(doc), Action.WRITE);
        // The wire-DTO is flat (outcome / value / reason). Build
        // the AnswerPayload here, stamping the resolver with the
        // JWT's username claim — never trust a client-side
        // {@code answeredBy}.
        AnswerPayload payload = AnswerPayload.builder()
                .outcome(request.getOutcome())
                .value(request.getValue())
                .reason(request.getReason())
                .answeredBy(currentUser)
                .build();
        MaximegalonDocument updated = inboxItemService
                .answer(tenant, id, payload, ResolvedBy.USER)
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND));
        return ResponseEntity.ok(InboxMapper.toDto(updated));
    }

    @PostMapping("/brain/{tenant}/inbox/{id}/archive")
    public ResponseEntity<MaximegalonDto> archive(
            @PathVariable("tenant") String tenant, @PathVariable("id") String id, HttpServletRequest httpRequest) {
        String currentUser = currentUser(httpRequest);
        MaximegalonDocument doc = loadDecidable(tenant, id, httpRequest);
        authority.enforce(httpRequest, inboxResource(doc), Action.WRITE);
        MaximegalonDocument updated = inboxItemService
                .archive(tenant, id, currentUser)
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND));
        return ResponseEntity.ok(InboxMapper.toDto(updated));
    }

    /**
     * Pulls an archived item back into the active inbox — restores
     * status to {@code ANSWERED} when an answer is on file, else
     * {@code PENDING}. No-op if the item isn't currently archived.
     */
    @PostMapping("/brain/{tenant}/inbox/{id}/unarchive")
    public ResponseEntity<MaximegalonDto> unarchive(
            @PathVariable("tenant") String tenant, @PathVariable("id") String id, HttpServletRequest httpRequest) {
        String currentUser = currentUser(httpRequest);
        MaximegalonDocument doc = loadDecidable(tenant, id, httpRequest);
        authority.enforce(httpRequest, inboxResource(doc), Action.WRITE);
        MaximegalonDocument updated = inboxItemService
                .unarchive(tenant, id, currentUser)
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND));
        return ResponseEntity.ok(InboxMapper.toDto(updated));
    }

    @PostMapping("/brain/{tenant}/inbox/{id}/dismiss")
    public ResponseEntity<MaximegalonDto> dismiss(
            @PathVariable("tenant") String tenant, @PathVariable("id") String id, HttpServletRequest httpRequest) {
        String currentUser = currentUser(httpRequest);
        MaximegalonDocument doc = loadDecidable(tenant, id, httpRequest);
        authority.enforce(httpRequest, inboxResource(doc), Action.WRITE);
        MaximegalonDocument updated = inboxItemService
                .dismiss(tenant, id, currentUser)
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND));
        return ResponseEntity.ok(InboxMapper.toDto(updated));
    }

    @PostMapping("/brain/{tenant}/inbox/{id}/delegate")
    public ResponseEntity<MaximegalonDto> delegate(
            @PathVariable("tenant") String tenant,
            @PathVariable("id") String id,
            @Valid @RequestBody InboxDelegateRequest request,
            HttpServletRequest httpRequest) {
        String currentUser = currentUser(httpRequest);
        MaximegalonDocument doc = loadDecidable(tenant, id, httpRequest);
        authority.enforce(httpRequest, inboxResource(doc), Action.WRITE);
        if (request.getToUserId() == null || request.getToUserId().isBlank()) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Delegate target userId is required");
        }
        // Delegating *delivers* into someone else's inbox, so it needs WRITE
        // there — the same rule invite() applies below, and for the same reason:
        // handing a matter to a person spends their attention. The check on the
        // item above only says the caller may settle this thread; it says
        // nothing about whose desk it may land on.
        authority.enforce(httpRequest, new Resource.InboxItem(tenant, "", request.getToUserId()), Action.WRITE);
        MaximegalonDocument updated = inboxItemService
                .delegate(tenant, id, request.getToUserId(), currentUser, request.getNote())
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND));
        return ResponseEntity.ok(InboxMapper.toDto(updated));
    }

    // ────────────────── Thread ──────────────────
    //
    // All five gate on maySee, not mayDecide: contributing to a discussion is
    // not settling it. Being invited into a thread must never confer the right
    // to answer it — that would also confer the right to fire its effectType,
    // which grants permissions.

    /** Adds a contribution to the thread's clarification. */
    @PostMapping("/brain/{tenant}/inbox/{id}/messages")
    public ResponseEntity<MaximegalonDto> postMessage(
            @PathVariable("tenant") String tenant,
            @PathVariable("id") String id,
            @Valid @RequestBody InboxMessagePostRequest request,
            HttpServletRequest httpRequest) {
        String currentUser = currentUser(httpRequest);
        loadVisible(tenant, id, httpRequest);
        MaximegalonDocument updated = inboxItemService
                .postMessage(tenant, id, currentUser, request.getBody(), request.getParentId())
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND));
        return ResponseEntity.ok(InboxMapper.toDto(updated));
    }

    /**
     * Marks the thread — or named messages within it — read for the caller.
     *
     * <p>Never touches {@code status}: looking at a decision is not making it.
     */
    @PostMapping("/brain/{tenant}/inbox/{id}/read")
    public ResponseEntity<MaximegalonDto> markRead(
            @PathVariable("tenant") String tenant,
            @PathVariable("id") String id,
            @Valid @RequestBody(required = false) @Nullable InboxReadRequest request,
            HttpServletRequest httpRequest) {
        String currentUser = currentUser(httpRequest);
        loadVisible(tenant, id, httpRequest);
        List<String> messageIds = request == null ? null : request.getMessageIds();
        Optional<MaximegalonDocument> updated = messageIds == null || messageIds.isEmpty()
                ? inboxItemService.markRead(tenant, id, currentUser)
                : inboxItemService.markMessagesRead(tenant, id, currentUser, messageIds);
        return ResponseEntity.ok(
                InboxMapper.toDto(updated.orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND))));
    }

    /**
     * Pulls someone into the thread.
     *
     * <p>Inviting <em>is</em> delivering, so it is checked like a delivery: the
     * caller needs {@code WRITE} on the <em>invitee's</em> inbox, the same gate
     * Milliways' inbox handler passes. Without that, anyone who can see a
     * thread could push it at anyone in the tenant.
     */
    @PostMapping("/brain/{tenant}/inbox/{id}/invite")
    public ResponseEntity<MaximegalonDto> invite(
            @PathVariable("tenant") String tenant,
            @PathVariable("id") String id,
            @Valid @RequestBody InboxInviteRequest request,
            HttpServletRequest httpRequest) {
        String currentUser = currentUser(httpRequest);
        loadVisible(tenant, id, httpRequest);
        authority.enforce(httpRequest, new Resource.InboxItem(tenant, "", request.getUserId()), Action.WRITE);
        MaximegalonDocument updated = inboxItemService
                .invite(tenant, id, request.getUserId(), currentUser)
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND));
        return ResponseEntity.ok(InboxMapper.toDto(updated));
    }

    /**
     * Takes someone back out of the thread.
     *
     * <p>The one thread endpoint gated on {@code mayDecide} rather than
     * {@code maySee}: deciding who is in the room belongs to running the
     * matter, and a participant removing another participant would make
     * membership self-governing. It is needed because participation is checked
     * before anything derived — joining turns a visibility that followed the
     * assignee into one that stays, and without this only the joiner could undo
     * it.
     */
    @PostMapping("/brain/{tenant}/inbox/{id}/participants/remove")
    public ResponseEntity<MaximegalonDto> removeParticipant(
            @PathVariable("tenant") String tenant,
            @PathVariable("id") String id,
            @Valid @RequestBody InboxParticipantRemoveRequest request,
            HttpServletRequest httpRequest) {
        String currentUser = currentUser(httpRequest);
        MaximegalonDocument doc = loadDecidable(tenant, id, httpRequest);
        authority.enforce(httpRequest, inboxResource(doc), Action.WRITE);
        MaximegalonDocument updated = inboxItemService
                .removeParticipant(tenant, id, request.getUserId(), currentUser)
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND));
        return ResponseEntity.ok(InboxMapper.toDto(updated));
    }

    /** Subscribes to or unsubscribes from the thread's updates. */
    @PostMapping("/brain/{tenant}/inbox/{id}/follow")
    public ResponseEntity<MaximegalonDto> follow(
            @PathVariable("tenant") String tenant,
            @PathVariable("id") String id,
            @Valid @RequestBody InboxFollowRequest request,
            HttpServletRequest httpRequest) {
        String currentUser = currentUser(httpRequest);
        loadVisible(tenant, id, httpRequest);
        MaximegalonDocument updated = inboxItemService
                .setFollowing(tenant, id, currentUser, request.isFollowing())
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND));
        return ResponseEntity.ok(InboxMapper.toDto(updated));
    }

    /** Toggles the caller's emoji reaction on the thread or on one message. */
    @PostMapping("/brain/{tenant}/inbox/{id}/react")
    public ResponseEntity<MaximegalonDto> react(
            @PathVariable("tenant") String tenant,
            @PathVariable("id") String id,
            @Valid @RequestBody InboxReactRequest request,
            HttpServletRequest httpRequest) {
        String currentUser = currentUser(httpRequest);
        loadVisible(tenant, id, httpRequest);
        MaximegalonDocument updated = inboxItemService
                .react(tenant, id, request.getMessageId(), request.getKey(), currentUser, request.isOn())
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND));
        return ResponseEntity.ok(InboxMapper.toDto(updated));
    }

    /**
     * A thread invariant refused the call — the assignee of an open ask trying
     * to unsubscribe, a full thread, a reply to a reply. 409 with the reason as
     * a stable code, so the client can say which rule it hit rather than "an
     * error occurred".
     */
    @ExceptionHandler(MaximegalonRuleException.class)
    public ResponseEntity<Map<String, String>> onRuleViolation(MaximegalonRuleException e) {
        return ResponseEntity.status(HttpStatus.CONFLICT)
                .body(Map.of("reason", e.getReason(), "message", e.getMessage()));
    }

    /**
     * Drop a shared item (text / URL / note) into the authenticated
     * user's inbox, scoped to the chosen project. Endpoint used by
     * the iOS Share-Extension in {@code @vance/facelift-bridge} —
     * the extension authenticates with a long-lived bearer token
     * minted at login time and stored in the App-Group keychain.
     *
     * <p>The item is created as an {@link MaximegalonType#OUTPUT_TEXT}
     * with {@code requiresAction=false} so the inbox treats it as a
     * delivered note the user can read, archive, move to Documents,
     * or attach to a chat later. The project association lives in
     * the payload (under {@code projectName}) and as a tag prefix
     * (so the existing tag-filter UI picks it up).
     */
    @PostMapping("/brain/{tenant}/share/inbox")
    public ResponseEntity<MaximegalonDto> shareInbox(
            @PathVariable("tenant") String tenant,
            @Valid @RequestBody InboxShareRequest request,
            HttpServletRequest httpRequest) {
        authority.enforce(httpRequest, new Resource.Tenant(tenant), Action.READ);
        String currentUser = currentUser(httpRequest);

        ProjectDocument project = projectService
                .findByTenantAndName(tenant, request.getProjectName())
                .orElseThrow(() -> new ResponseStatusException(
                        HttpStatus.NOT_FOUND, "Project not found: " + request.getProjectName()));

        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("projectName", project.getName());
        payload.put("source", "share-extension");
        if (StringUtils.isNotBlank(request.getSharedUrl())) {
            payload.put("sharedUrl", request.getSharedUrl());
        }

        List<String> tags = new ArrayList<>();
        tags.add("share");
        tags.add("project:" + project.getName());

        String title = StringUtils.defaultIfBlank(request.getTitle(), "Shared item");

        MaximegalonDocument toCreate = MaximegalonDocument.builder()
                .tenantId(tenant)
                .originatorUserId(currentUser)
                .assignedToUserId(currentUser)
                .type(MaximegalonType.OUTPUT_TEXT)
                .criticality(Criticality.NORMAL)
                .status(MaximegalonStatus.PENDING)
                .requiresAction(false)
                .title(title)
                .body(request.getBody())
                .tags(tags)
                .payload(payload)
                .build();

        MaximegalonDocument created = inboxItemService.create(toCreate);
        return ResponseEntity.status(HttpStatus.CREATED).body(InboxMapper.toDto(created));
    }

    // ──────────────────── Authorization helpers ────────────────────

    private String currentUser(HttpServletRequest httpRequest) {
        Object u = httpRequest.getAttribute(AccessFilterBase.ATTR_USERNAME);
        if (!(u instanceof String s) || s.isBlank()) {
            throw new ResponseStatusException(HttpStatus.UNAUTHORIZED, "No authenticated user");
        }
        return s;
    }

    /**
     * Map an {@code assignedTo}-query-param to the concrete list of
     * userIds the {@link MaximegalonService} should filter on.
     *
     * <ul>
     *   <li>{@code null} or {@code "self"} → {@code [currentUser]}</li>
     *   <li>{@code "team:<teamName>"} → all members of that team
     *       <em>excluding</em> {@code currentUser}. The current
     *       user must be a member of the team; otherwise 404.</li>
     *   <li>any other string → {@code [that userId]} — but only if
     *       the user shares a team with that user, otherwise 404.</li>
     * </ul>
     */
    private List<String> resolveTargetUsers(String tenant, String currentUser, @Nullable String assignedTo) {
        if (assignedTo == null || assignedTo.isBlank() || "self".equalsIgnoreCase(assignedTo)) {
            List<String> out = new ArrayList<>();
            out.add(currentUser);
            return out;
        }
        if (assignedTo.startsWith("team:")) {
            String teamName = assignedTo.substring("team:".length()).trim();
            TeamDocument team = teamService
                    .findByTenantAndName(tenant, teamName)
                    .orElseThrow(
                            () -> new ResponseStatusException(HttpStatus.NOT_FOUND, "Unknown team '" + teamName + "'"));
            List<String> members = team.getMembers() == null ? new ArrayList<>() : team.getMembers();
            if (!members.contains(currentUser)) {
                // Hide existence — same as 404 elsewhere.
                throw new ResponseStatusException(HttpStatus.NOT_FOUND, "Unknown team '" + teamName + "'");
            }
            // Team-inbox shows OTHER members' items only; the user's
            // own items live in the personal-inbox view.
            List<String> others = new ArrayList<>(members);
            others.remove(currentUser);
            return others;
        }
        // Specific userId — only allowed if shared team.
        if (!inboxAuthz.sharesTeam(tenant, currentUser, assignedTo)) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND);
        }
        List<String> out = new ArrayList<>();
        out.add(assignedTo);
        return out;
    }

    /**
     * Loads the item, validates tenant, and checks the current
     * user is allowed to see/touch it (own inbox or shared team).
     */
    private static Resource.InboxItem inboxResource(MaximegalonDocument doc) {
        return new Resource.InboxItem(
                doc.getTenantId() == null ? "" : doc.getTenantId(),
                doc.getId() == null ? "" : doc.getId(),
                doc.getAssignedToUserId() == null ? "" : doc.getAssignedToUserId());
    }

    /**
     * Title with the name in parentheses — for a picker, where two colleagues
     * called "Mara" have to be told apart. Same formatting the Milliways inbox
     * share handler uses for its form choices, so both pickers read alike.
     * Just the name when no title is set.
     */
    private static String displayName(@Nullable String title, String name) {
        return title == null || title.isBlank() ? name : title + " (" + name + ")";
    }

    /** Case-insensitive substring match on name or title; an empty query matches everything. */
    private static boolean matches(String query, String name, @Nullable String title) {
        if (query.isEmpty()) return true;
        if (name != null && name.toLowerCase().contains(query)) return true;
        return title != null && title.toLowerCase().contains(query);
    }

    /**
     * Loads a thread the caller may <b>read</b> — assignee, their team, a
     * participant or the declared team. Used by the two read endpoints and by
     * everything that only contributes (messages, reads, reactions).
     */
    private MaximegalonDocument loadVisible(String tenant, String id, HttpServletRequest httpRequest) {
        String currentUser = currentUser(httpRequest);
        MaximegalonDocument doc = loadInTenant(tenant, id);
        // The permission check comes first and stays the authority. Participation
        // and the declared team are then checked as properties of the document,
        // which is why Resource.InboxItem needs no new field: an invitation was
        // authorized when it happened, and membership is the answer afterwards.
        // Order matters — checking only the permission would make participants
        // unreachable, checking only the document would bypass it.
        if (authority.check(httpRequest, inboxResource(doc), Action.READ)) {
            return doc;
        }
        if (inboxAuthz.maySee(tenant, currentUser, doc)) {
            return doc;
        }
        throw new ResponseStatusException(HttpStatus.NOT_FOUND);
    }

    /**
     * Loads a thread the caller may <b>decide</b> on — answer, dismiss,
     * delegate, archive. Same rule and same population as before the thread
     * work: being invited into a discussion does not confer the right to
     * settle it.
     */
    private MaximegalonDocument loadDecidable(String tenant, String id, HttpServletRequest httpRequest) {
        String currentUser = currentUser(httpRequest);
        MaximegalonDocument doc = loadInTenant(tenant, id);
        if (!inboxAuthz.mayDecide(tenant, currentUser, doc.getAssignedToUserId())) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND);
        }
        return doc;
    }

    /**
     * Existence and tenant check, shared by both gates. Not-found and
     * not-allowed both answer 404 on purpose: a 403 would confirm that an item
     * with that id exists in this tenant.
     */
    private MaximegalonDocument loadInTenant(String tenant, String id) {
        Optional<MaximegalonDocument> opt = inboxItemService.findById(tenant, id);
        if (opt.isEmpty()) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND);
        }
        MaximegalonDocument doc = opt.get();
        if (!tenant.equals(doc.getTenantId())) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND);
        }
        return doc;
    }
}
