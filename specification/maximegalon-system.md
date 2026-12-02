# Maximegalon — A Concern with Clarification

> The entity behind the inbox: a **concern that runs toward exactly one decision**, with a
> history on the way there. "Inbox" remains the name of the **view** onto it
> ([`user-interaction.md`](user-interaction.md)); Maximegalon is the thing itself.
>
> On the name: `Thread` is taken by `java.lang.Thread`, a `ThreadService` in a tree full of
> lane schedulers is unreadable. Maximegalon University is in H2G2 the "Institute of Slowly and Painfully
> Working Out the Surprisingly Obvious" — an institution where people deliberate until the decision
> that is obvious in hindsight stands there. In prose the thing is still called a **thread**; the codename
> carries system, package, collection and classes.

## 1. What a thread is

A thread is **a concern with at most one decision**. Asks (`APPROVAL`, `DECISION`,
`FEEDBACK`, `ORDERING`, `STRUCTURE_EDIT`) have exactly one, outputs (`OUTPUT_*`) none. The messages
are the **clarification on the way there**, never decisions themselves.

From this follows the load-bearing property: **a thread ends.** A messenger channel is endless because
it is a channel; a concern is done when a decision has been made. The difference is thereby not forbidden by
a rule, but not expressible in the model — that is why Maximegalon is not a messenger and does not
become one. If a side question arises during the clarification, it is a **new thread**, not a second
question in the same one. Otherwise a blocked process would not know which answer is its own.

**The thread is the root node of its own tree.** It carries content (`title`/`body`/`payload`),
read state and reactions like every node — and additionally the concern lifecycle
(`answer`/`status`/`assignedToUserId`), because it is the bracket. `parentId = null` on a message
*is* the answer to the question posed.

The item is **not** split into thread + first message: `body` and `payload` are a unit
(a `DECISION` consists of explanation, options and answer — a form, not a discussion contribution),
and `title` must stay on the thread for the listing.

## 2. Three states on two levels

`answered`, `archived` and `read` are **three independent axes**, not values of one field:

| State | Level | means |
|---|---|---|
| `answered` (`status` + `answer` + effect) | **thread** | the decision has been made |
| `archived` (`status` + `archivedAt`) | **thread** | off the desk — independent of whether a decision was made |
| `read` (`readBy`) | **message**, plus the thread body as the first readable unit | this contribution has been acknowledged |

All combinations occur, in particular **archived-but-unanswered** and **fully
read-but-unanswered** ("I have seen the question, but am not deciding yet"). The latter is
the proof that `read` cannot be a `status` value — as a status it would need a
`PENDING_READ`. `MaximegalonStatus` therefore stays unchanged.

**Archiving does not touch the read state.** Instead the badge query excludes `ARCHIVED`.
A side effect that is intended: an `unarchive` brings the thread back with its actually unread
contributions, instead of having lost them.

## 3. Unread: truth on the message, index on the thread

```
thread.readBy               // who has read title + body            ← truth
thread.messages[].readBy    // who has read this contribution       ← truth
thread.unreadFor            // who has anything open in the thread  ← index
```

`unreadFor` = `{u : u ∉ thread.readBy}` ∪ `{u : ∃ message with u ∉ readBy}` — **derivable, but
precomputed**, because the badge query cannot derive it without scanning: the alternative
`messages: {$elemMatch: {readBy: {$ne: me}}}` is a negative match and cannot be narrowed by an index,
and the query fires on every page mount in every HTML entry of its own. Index for it:
`(tenantId, unreadFor, status)`.

The first term is not decoration: a freshly created thread has **zero messages**, a model that
derives unread-ness only from messages could not list a new ask as unread at all.

**Read lies per message, not as a watermark on the thread.** A `lastReadAt` would be equivalent for a linearly
read history and cheaper — it fails on the deep link to a single message: whoever
jumps directly to contribution five has not read three and four, and a watermark would
silently tick them off.

**Display.** The list marks rows that the viewer has not yet read
(`readBy` without them) — "what have I already seen" is thereby answered without opening.
In the thread panel each contribution shows who has read it (`readBy`
as a name list) or explicitly "unread": in a shared thread the
question is not "read?", but "by whom?".

**The creator starts as a reader.** And an auto-answered thread (LOW criticality with `default`)
starts **fully read**: it is decided at creation and deliberately bothers nobody;
a badge on it would contradict the point of the auto-answer.

## 4. The badge counts only the unread

```
status != ARCHIVED  AND  unreadFor ∋ me
```

A read, open decision does **not** appear in the badge. The conflict behind this has been fought out
and decided: an open decision *should* actually stay visible — but precisely when
it is held back **on purpose** (information missing, timing wrong), one does not want it to be
displayed permanently. A badge that cannot go to zero without one deciding teaches clicking
it away.

**The badge is an alarm, not a stock.** The stock is in the list and in the tooltip. For operation this follows:
**outputs are dealt with by reading, asks only by answering** — nobody has to
dismiss every `OUTPUT_TEXT` any more for the badge to drop. `DISMISS` stays for "seen and
explicitly discarded".

And the consequence that makes this sustainable: **reminding becomes a contribution instead of a perpetual loop.**
Whoever wants back into attention writes a message — dated, readable in the history.

`GET /brain/{tenant}/inbox/count` delivers four numbers in two groups, each with exactly one reader:

| Field | Base set | Reader |
|---|---|---|
| `unread` | unread threads | the number **in** the badge |
| `unreadRequiresAction` | of which open asks for me | the **coloring** |
| `pending` | open threads | the **tooltip** |
| `requiresAction` | of which open asks | (stock dimension) |

**Number and coloring come from the same base set.** Coloring on `requiresAction` while `unread`
is counted makes the badge red because something is open somewhere — even if every unread thread
is a harmless output. In a team view the alarm numbers stay **zero**: "unread" is
person-related, there is no unread-for-a-team.

## 5. Participants, team, access

Three sources, all explicit, all additive:

| Field | who |
|---|---|
| `assignedToUserId` | who is up — and may **decide** |
| `teamId` | who may watch without being a participant |
| `participants` | who gets updates and contributes |

`participants` is a **real field**, not derived. From originator + assignee + authors an
**invitee** would not be representable (they appear in none of these sources), and **unsubscribing** would be impossible —
whoever has written once stays an author forever.

`teamId` is **passed along at creation** and steps **next to** the historical derivation (`null` = old
rule, visibility via the teams of the assignee). It fixes a side effect nobody
ordered: with the derivation alone, a delegation from team X to team Y takes team X's view away. A
declared team does not lose it.

**It extends, it does not include.** The derived assignee-team rule continues to apply *next to* the
declared team — after a delegation to Y, X **and** Y therefore see it. That is not negligence
and cannot be switched off here: whoever may decide must be able to read, `mayDecide` admits
the assignee's team by design, and `maySee` ⊇ `mayDecide` is the invariant that prevents
anyone from deciding blind (recorded in `InboxAuthzTest`). Whoever wants to protect a thread from the colleagues
of the new assignee does not delegate it there — `teamId` is a means to
*keep people in*, never one to keep people out.

### Seeing and deciding are separate

- **decide** (`answer`, `dismiss`, `delegate`, `archive`) — assignee or team colleague of the
  assignee. **Unchanged**, in rule and population.
- **see and contribute** — the same set **plus** participants **plus** the declared team.

The separation is why inviting is safe: if it stayed one predicate, every
invitee would gain the right to answer — and thereby the right to execute the `effectType` of the item, which grants
permissions. **Only the see side is extended.**

Archiving counts as **deciding**, not seeing: `status` is a property of the shared
thread, a participant would clear it from the assignee's desk.

### How access is checked

`participants` and `teamId` are **object properties, not a permission** — like `lockedFor` in the
[document lock](document-lock.md), which is also checked alongside authorization. `Resource.InboxItem`
thereby stays unchanged, which matters because **every** resolver implements it.

The order at the call site is the statement: **first the provider, then the document.** Only the
provider locks participants out; only the document bypasses the provider.

This is a **capability model and deliberately so**: the check happens at **entry**, not on every
access. Inviting *is* delivering and goes through the same check as the
Milliways `inbox` handler (`Resource.InboxItem` + `WRITE` on the inbox of the
invitee); afterwards membership is the answer.

**A capability must be revocable.** That is exactly what was missing at first: `follow(true)` writes the
caller into `participants`, and because `participants` is checked *before* everything derived, a
self-join freezes a visibility that until then only followed the assignee — after a delegation
out of the team the person still sees every contribution. Nobody but themselves could undo that.
Hence `POST .../participants/remove`, gated on **deciding**, not on
seeing: whoever is in the room belongs to running the concern, and a participant may not remove another
participant. Two people cannot be removed — the assignee of an open ask (a
process is waiting for them; delegating is the way) and the originator (they are the proof of origin of the
thread).

Two limits:

1. **Participation is read permission for the thread — not for the object.** An invitee sees
   title, body and history; a `documentRef` stays a pointer that fails without their own `READ` at the
   permission system. The same boundary as with Milliways: sharing grants no right to the
   shared thing. Whoever invites opens **the thread**.
2. **The assignee of an open ask cannot unsubscribe** (409 `assignee_must_stay`). A process
   is waiting for them; whoever wants out delegates.

**An invitation creates unread, a self-join does not.** A nudge from outside must be noticed; whoever
follows themselves looks anyway.

## 6. The history

```
Message { id, authorUserId, body, createdAt, parentId?, readBy[], reactions[] }
```

**A tree, one level deep.** `parentId = null` is the answer to the question posed, one level
below are answers to it; an answer to an answer is rejected (409 `invalid_parent`).
The depth is **policy, not structure** — raising it is a UI change, not a migration.
Reason for the limit: the inbox detail sits in a panel, and a tree destroys the
chronology, which in a decision-making process is the order of the arguments.

Within a level **chronological**, never by reaction count: score sorting shifts what stands
on top, and thereby the causality of the clarification.

The history lies **embedded in the thread document**, not in a second collection. The load-bearing reason
is **atomicity**: "append message **and** set `unreadFor`" is thus *one* update; across two
collections it would need a transaction, or the index drifts from the truth. The array stays
**flat** — one update path (`messages.$[m]`) instead of one per level, and the client builds the
tree.

Three conditions to that:

1. **Upper bound** (`MAX_MESSAGES`, 500), because an unbounded embedded array runs into the 16 MB limit
   and a burst document is neither readable nor repairable via the API. For a concern the
   limit is healthy anyway — it says the same as "a thread ends".
   **A count without a size is no limit though:** 500 unbounded bodies reach 16 MB
   effortlessly. The body is therefore capped at 16 KB (`InboxMessagePostRequest.MAX_BODY_CHARS`), and
   `messageIds` in the read call at 500 — it goes directly into a `$in`.
2. **Lists hide `messages`.** A listing needs titles, not protocols. The returned
   documents are thereby incomplete and must never be saved — every mutation updates
   field by field.
3. **Message ids of their own.** Embedded gets no `_id` from the server, and the deep link needs one.
   **Pitfall:** Spring Data maps a field named `id` to `_id` by convention — without an explicit
   `@Field("id")` every `arrayFilters` on `messages.$[m].id` matches nothing, and does so **silently**.

## 7. Reactions

```
Reaction { key, userIds[] }
```

An array of user ids carries attribution **and** count — the same pattern as `readBy` and `unreadFor`,
and the reason why no counter stands next to it: a number that can deviate from the list is a
second truth.

`key` is a **shortcode** (`thumbsup`), never the character: skin-tone variants are code points of their own
and would store the same reaction twice.

What is limited is the **number of distinct keys per node** (`MAX_REACTION_KEYS`, 32), not their
form. A grammar (`[a-z0-9_+-]`) would be the obvious rule and would break the documented
fallback to `detail.emoji.unicode` — one character. And it would miss the target anyway: what makes a
thread document grow is the number of array entries, not the length of a single one.
A new key above the limit is rejected with 409; joining an existing one and withdrawing a
reaction always work — a rule one cannot undo would be a
trap.

Three rules:

1. **A reaction is not a decision.** A 👍 on an ask does not answer it — otherwise there would be
   a second way to decide, without `AnswerPayload`, without effect execution, without audit.
2. **A reaction creates no unread.** Five agreements must not be five alarms;
   reactions are the deliberately *quiet* channel. Whoever wants to be loud writes a message.
3. **They sort nothing** (§6).

Reactions exist on the thread and on every message. **Only existing ones** are displayed, as a chip with
a counter, plus an add button — a permanently displayed palette would be thirty controls on
a short discussion, and the number one is interested in would get lost among the unpressed.

## 8. Surface

REST under `/brain/{tenant}/inbox/{id}`, additive to the existing endpoints:

| Endpoint | does |
|---|---|
| `POST .../messages` | append a contribution (`body`, optional `parentId`) |
| `POST .../read` | report the whole thread or named messages as read |
| `POST .../invite` | bring someone in |
| `POST .../follow` | subscribe/unsubscribe updates (one endpoint, because it is a toggle) |
| `POST .../react` | toggle a reaction (thread or a message) |
| `POST .../participants/remove` | take someone out again — the only one gated on **deciding** |
| `GET /inbox/by-document/{documentId}` | the threads whose object is this document — see below |
| `POST /inbox/discussions` | open a discussion — pinned to a document or free |

A violated invariant answers **409 with a stable `reason` code** (`assignee_must_stay`,
`message_limit_reached`, `invalid_parent`, `participant_must_stay`, `reaction_limit_reached`), so that
the client can say which rule it hit, instead of "an error occurred".

**When it is read, the client decides** (on opening, on scrolling, after a delay) —
**that** it was read, the server must know, otherwise a second device shows a badge that is already
dealt with. The same separation as with presence. And: **reading does not close an ask.** Looking at a decision
is not a decision.

The web UI shows the history **below** the action tray of the inbox detail: the question and its buttons
remain the point, the clarification supports them. The "new from here" line is a **snapshot on
opening** — derived from the current read state it would always be empty after the read report.

**The list row shows two things the thread carries anyway.** The number of contributions
(`1 reply` / `3 replies`) comes from the new `messageCount` on the DTO — necessary because the list query
projects `messages` out and an empty array there says *nothing* about whether there is a discussion;
`null` means "not queried" and is distinguished from "no reply". Counting happens in Mongo
(`$size` in an aggregation, `MaximegalonService.countMessages`), **not** in a counter next to
the array — that would be the same second truth that was already rejected for reactions. And the
reaction bar is the same component as in the thread (chips + one add button, four
places of use: thread question, message, reply, list row), so that agreeing from the list is not a second,
similar-looking operation. Clicks stop at the bar — the row opens the item, and agreeing with
a question is not the same gesture as going in.

**Next to the list a chat column can stand** (the same `ChatSidePanel` as in Cortex, without the
help tab). It is **page-wide**, not per thread: a thread deliberately carries no `projectId` (§9),
so there is nothing to inherit, and taking it from the selected thread would swap the session list — and the
open chat with it — on every click through the list. The project is therefore fixed to the user's
hub project (`?project=` overrides). What the reader is currently looking at travels as a
per-turn hint `activeInbox {threadId, messageId?}` — **only ids**, the content is fetched on demand
with `thread_get`, the same split as Cortex' `boundDocSelection`. A field of its own and not
`activeApp`: that resolves `app` via the `VanceApplication` registry and `folder` as a manifest folder,
and the inbox is not an app. The return channel is a client tool `inbox_show_thread`, with which the agent
leads the reader to a thread and a contribution.

**The hint resolves a reference, it is not a reading instruction.** The prompt block for it says: if
the message points at something without naming it ("this", "that one", "the request"), the open
thread is meant and is read with `thread_get`; if it is about something else, it is only accidentally
on the screen; and if it cannot be decided, ask. An unconditional "read it first" was
in briefly and was wrong — most turns in a chat next to the inbox have nothing to do with the
open thread, that would be a wasted round trip per turn. Equally wrong was the
brief ban on asking back: it pushes the model to guess on a truly ambiguous question.
Proven in the turn: "What is in there?" — a deictic without another referent — leads to
`thread_get` and a substantive answer, without an id having been named; "What is this about?"
Eddie answers with a self-description, which in a chat window is the defensible reading.
Both are correct behavior, not a deficit.

**No WebSocket** in v1: the web UI loads REST snapshots (live updates exist only in the chat), and `foot`
has no thread surface. Frames without readers are not built.

### The object of a thread

What a thread is about is a **field** (`documentRef`, type `MaximegalonDocumentRef` with
`{documentId, projectId, path, title?, mimeType?}`), not an entry in `payload`. It lay there until
the inbox stopped being a **store** and became a **query**: "which threads are about
this document" cuts across all `MaximegalonType`s, and `payload` is by contract
*type-specific*. A cross-type query on a per-type map breaks on the day another
producer writes a different key — silently, by finding nothing. Index
`tenant_docref_idx` on `{tenantId, documentRef.documentId}`, because the query hangs on a
surface that mounts on every document open.

The name is deliberately not `DocumentRef`: that already exists in `shared.document` as an *authored*
reference (`projectId`, `path`, `query`, no document id) and in the wrong module — `vance-api` may
not point at shared. The same word, a different thing. And it is a **snapshot**: `title` and
`path` are what the document was called when it was opened. The thread stays readable if the document is
renamed or deleted — the point of the thread is the concern, and `documentId` remains the
way to what stands there today.

**Visibility stays `maySee`**, and that is the load-bearing decision on this query: being allowed to read a
document must **not be a back door** into others' conversations about it. Document access
and conversation access are different rights; folded together every share would be a disclosure.
The consequence is intended and must be carried by the client: the answer can be **empty although
threads exist**. The empty state therefore says "no discussions", never "none that you may see" —
the second wording would confirm what the filter protects. The service delivers
unfiltered, the controller filters: "who may see" is a decision with a name and belongs
next to the subject, not in a lookup method.

**Cortex tab "Discussion"** next to `chat` and `help`, two-step like the chat (first the threads of the
document, then one in place). Two cuts in it: **no answer buttons** — an open ask
shows "waiting for answer" and a link into the inbox, because deciding belongs where the
item is rendered with its options *and* its effect warning; and the **"+" is not a second
share dialog** — pointing someone at a document is a
Milliways share and lands in the same list. `POST /inbox/discussions`
serves the three cases that this cannot: a thread **to oneself** (Milliways refuses
self-delivery), one whose point is a question, and a **free** one — without a document, only
title and text; `documentId` is optional, and the discussion without an object is
created as `OUTPUT_TEXT` (with a document: `OUTPUT_DOCUMENT` with a ref snapshot). The opening text is the body
— the thread store does not store it again as a message, and a consumer that reacts to
contributions (like the Trillian conversation head) must treat the body form as a contribution.
It **never creates an ask** (`requiresAction=false`): an ask is what a *process* waits for,
and nothing waits for a manually opened discussion — an ask from it would be a permanently
open item without a process behind it that resolves it. Whoever wants an answer gets it in the
clarification. Three checks, each for a different question: tenant READ (may the person be here),
**document READ** only for a pinned document (the ref is a snapshot of title and
path — opening a discussion about an unreadable document would reveal its name),
inbox WRITE on the recipient (the same rule as `invite`/`delegate`/`inbox_post`). Origin distinguishable on the tag:
`share` versus `discussion`. The shape of a discussion has **one** place
(`MaximegalonService.discussion(...)`, tag `MaximegalonService.TAG_DISCUSSION`), which every opener
uses — the REST route and the Agents door of the Trillians ([trillian-exposure](trillian-exposure.md)).
The tag is also the boundary for answering consumers: the Trillian conversation head treats only
discussions as a conversation, never a notification that merely carries a body.

### Agents: two tool families

Maximegalon carries **two topics in one entity** — the queue ("what is waiting for me") and the
clarification of a concern. The synergy is real (a concern that ends needs exactly one
addressee and a read state, which is why both lie in one document), but for the tool names
it is a seam: the word "inbox" deserves its place for the first, where a model's mail-shaped
presupposition is mostly right; for the second it is wrong and pulls the model to free-form answering of
a correspondence. The boundary rule stands verbatim in every tool description:

> `inbox_*` is my queue and my state on it. `thread_*` is the concern itself —
> content, clarification, participants.

| Family | Tool | does |
|---|---|---|
| `inbox_*` | `inbox_list` | what is waiting, plus the badge numbers; the only source of thread ids |
| | `inbox_mark_read` | named threads (1–25 ids, no filter, no "all") |
| | `inbox_archive` | clear away named threads, guard **per entry**, `{archived, skipped}` |
| | `inbox_post` | put something into someone's queue (existed before) |
| `thread_*` | `thread_get` | a concern including clarification, contributions paginated |
| | `thread_message_add` | contribution to the clarification — answers nothing |
| | `thread_delegate` | give to the person who should decide |

Three rules that explain the selection:

- **There is no answer tool** — not deferred, not gated, **absent**. Whoever may answer
  executes the `effectType` that grants permissions (§5); the chain
  `permission_request_grant` → `APPROVAL` → `PermissionRequestEffect.onApproved` is fully
  built, only the last link is missing. An answer tool would put both halves of acquiring a right into
  the same turn loop — and with prompt injection via a read document the attacker is not even
  the agent. Second: an ask exists because a human decision was wanted.
  `dismiss` falls away for the same reason and is even worse: it is a terminal
  status change **without** `AnswerPayload` and without effect execution, so it silences a waiting
  process without deciding.
- **Reading never writes read state.** `readBy` is a set of *persons*; entering the owner
  because a machine looked is the one lie in the data that extinguishes an alarm
  (§4). Marking is therefore an action of its own, named, with an enumerable blast radius.
- **No SYSTEM fallback.** An agent reads the inbox of its owner and no other;
  `SecurityContextFactory.forToolSubject` answers an empty `userId` with
  `SecurityContext.SYSTEM`, which passes every check. For a write path like `inbox_post` that is
  right (a scheduler may deliver), for a read tool a tenant-wide leak. If no
  user is bound, the call aborts: there is then no person, so nothing to read — not
  everything.

Delegating is the exception that proves the rule: `thread_delegate` **routes** a decision
without making one. It needs two gates — `mayDecide` on the thread **and** `WRITE` on the inbox
of the target, because putting a concern in front of someone consumes their attention. The second check
was missing on **both** delegate paths (REST and WS) as long as only a human could trigger them; with
a tool the target is a raw model parameter, and it was added. `invite` had it from
the start — the same rule, which is why a test now asserts it for both together.

Not built, with reason: `unarchive` (recovery after a mistake, rare), `react` (the quiet
channel; a reacting agent is noise), `follow` (one's own subscription), tag writing (there is no
write path at all, and tags are set by the creator to describe origin), `invite` (gate correct,
but it consumes the attention of a third party for something that is one click for the human).
Manual: `_vance/manuals/inbox-threads.md`, separate from `inbox-post.md` because of diverging
loading frequency. Derivation and the rejected alternatives: `planning/archive/maximegalon-agent-tools.md`.

## 9. Boundaries

- **Participants are Vancetope accounts.** Here the model would become a messenger through the back door:
  without an account it needs identity mapping, outbound delivery and history keeping for outsiders.
  Threads are the **internal** communication layer; outwards it stays with outbox-with-reason
  (Milliways).
- **Note ≠ thread.** A note on a document has no addressee and no expectation of a reply; a
  thread has both. Test: a note does not become unread, a thread does.
- **No `projectId`.** A thread does not necessarily have an object (a worker ask often has only
  text), and where there is one, the project stands in the `documentRef` — a second field would be a second
  truth. A thread about a later deleted document remains meaningful.
- **No messenger.** Rejected, not postponed: foreign conversation state stays with the
  foreign system, because Vancetope holds history only where the object lives here.

## 10. Open

- Merging with the document notes (§9 draws the boundary, but does not say whether notes remain
  independent in the long term).
- Whether chat messages may reference a thread (today only the reverse).
- Free emoji selection (needs a Unicode→shortcode mapping; the existing picker component delivers
  the character).
- **Whether a contribution notifies — and whom.** The `NotificationDispatcher` listens to exactly two
  events, `MaximegalonCreatedEvent` and `MaximegalonDelegatedEvent`, both gated on
  `status == PENDING`. `postMessage` fires **no** event (in `MaximegalonService` there are six
  `publishEvent` places — create, answer, archive, update, delegate — none for a contribution),
  `invite` neither. A contribution therefore raises `unreadFor` and thereby the badge, but triggers no
  active signal.

  For an **ask** that is right: the ask pinged at creation, and the clarification is a detail
  within something that was already drawn attention to. For a **discussion thread** (§8,
  `POST /inbox/discussions`) the clarification is on the other hand the *whole* content — the first line pings, every
  further one does not. Whoever does not have Vancetope open learns nothing of the history.

  Two limits between which the answer must lie. Against a route: **the badge is the
  notification** — §4 argues that it counts only the unread and thereby reachably becomes zero;
  a contribution raises it, a second route would be redundancy. For a route: a badge is a number in
  a top bar, and for a thread without an ask it is the *only* channel. If one ever comes, then
  **not** as a ping per contribution — that would be the notification stream that §9 excludes with "no messenger" —,
  but one per thread per quiet phase ("there is news in *X*"), and the question
  "assignee or all `participants`" is then to be decided as well.

  **Partly decided (2026-10-13):** `postMessage` now fires a `MaximegalonMessageEvent` —
  but with exactly **one** consumer: `TrillianThreadListener`, which wakes the conversation heads of a
  MultiHead nature (`trillian-engine.md` §6f). The recipient is a machine that exists exactly for this
  — the messenger concern does not apply to it. At the notification dispatcher this changes nothing:
  the question here remains open and untouched, humans are still not pinged per contribution.

---

*History and derivation: `planning/archive/maximegalon.md`. View and
notification subsystem: [`user-interaction.md`](user-interaction.md).*
