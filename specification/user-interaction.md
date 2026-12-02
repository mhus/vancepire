# Vancetope — User Interaction

> How the system talks to the human when non-chat mechanics are needed — decision templates, free-text feedback, ordering inputs, structured outputs (texts, images, documents). Plus: how the user is notified of new items, across channels.
>
> Two subsystems, separate but coupled: **inbox** (what there is to answer/look at) and **notifications** (how the user learns of it).
>
> See also: [arthur-engine](arthur-engine.md) | [vogon-engine](vogon-engine.md) | [architecture-scopes-clients](architecture-scopes-clients.md) | [settings-system](settings-system.md)

---

## 1. Why this exists

The existing chat path (Arthur → ChatMessage → plaintext answer via `process_steer`) suffices for conversation, **not** for structured interaction:

- Decision asks with concrete options — the LLM would have to parse "one of [a, b, c]" back from free text, error-prone
- Ordering inputs (drag & drop)
- Images, diagrams, documents for viewing
- Cross-user routing ("put it in the road-runner's inbox")
- Auto-answer for trivial questions (LOW criticality)
- Mobile/web clients that are not permanently connected

The inbox is the user's **structured mailbox** — asks AND outputs mixed, each typed. Notifications are the **cross-channel push mechanism** that informs the user that there is something new, depending on how reachable they currently are.

---

## 2. The two subsystems at a glance

| Subsystem | What | Where |
|---|---|---|
| **Inbox** | Data — the items themselves, their answers, lifecycle, delegation | `vance-shared/inbox/` (Mongo-persistent) |
| **Notification dispatcher** | Routing — how the user learns of new items (WS, email, mobile) | `vance-brain/notifications/` (channel beans) |

Engines (Vogon checkpoints, Arthur decision asks, arbitrary tool side effects) create inbox items via the service API. When persisting, the inbox service calls the dispatcher; channels look at the user preferences / session connections and deliver or skip.

---

## 3. InboxItem — data model

> **On the name.** In code the entity is called **Maximegalon** (`MaximegalonDocument`,
> collection `maximegalon_threads`) — a codename, because it is a discussion thread with
> participants and history and `Thread` is taken by `java.lang.Thread`. **"Inbox"
> remains the name of the view**: `/inbox`, `/brain/{tenant}/inbox`, the
> `inbox-*` WS frames and the prose here. Where "item" stands below, a thread is meant.
>
> **This document describes the view and the notification subsystem.** The thread model
> itself — one decision per concern, the three state axes, unread and badge,
> participants/team/access, history and reactions — stands in
> [`maximegalon-system.md`](maximegalon-system.md). The sections here on item types (§4),
> lifecycle (§5), `AnswerPayload` (§6), criticality (§7) and engine integration (§10) apply
> unchanged.

```
MaximegalonDocument {
  id                    Mongo ObjectId
  tenantId              String

  // Routing
  originatorUserId      String               // who created it (audit)
  assignedToUserId      String               // who is currently responsible (can change through delegation)
  originProcessId       String?              // which process created it (for answer routing)
  originSessionId       String?              // which session (for filtering in the UI)

  // Classification
  type                  MaximegalonType        // see §4
  criticality           Criticality          // LOW / NORMAL / CRITICAL
  tags                  List<String>         // free (e.g. ["analysis", "literature-review"])

  // Content — schema per type
  title                 String               // headline for the list
  body                  String?              // markdown text (can be long)
  payload               Map<String, Object>? // type-specific structured data

  // Lifecycle
  status                Status               // PENDING / ANSWERED / DISMISSED / ARCHIVED
  requiresAction        boolean              // true: process is waiting for it; false: purely informative
  answer                AnswerPayload?       // see §6
  resolvedBy            ResolvedBy?          // USER / AUTO_DEFAULT / AUTO_RESOLVER (v2) / DISMISSED
  resolvedAt            Instant?
  resolverReason        String?              // optional, e.g. "INSUFFICIENT_INFO: …"

  // Thread — details in maximegalon-system.md
  teamId                String?              // access carrier; null = derivation via the assignee (§5 there)
  participants          List<String>         // who gets updates and contributes
  readBy                List<String>         // who has read title + body
  unreadFor             List<String>         // badge index, ⊆ participants (§3 there)
  reactions             List<Reaction>       // on the thread itself
  messages              List<Message>        // the history, embedded and flat (§6 there)

  // Audit
  history               List<HistoryEntry>   // delegate, archive, invite, retry events

  createdAt             Instant
  updatedAt             Instant
  archivedAt            Instant?
}
```

Compound indexes:
- `(tenantId, assignedToUserId, status, criticality)` — hot path: "show me what is open, sorted by importance"
- `(tenantId, originSessionId, status)` — filtering within a session
- `(originProcessId, status)` — when a process is answered, quickly find the open items for it
- `(tenantId, unreadFor, status)` — the badge query; fires on every page mount in every HTML entry of its own and therefore must remain a query on one collection

**No `projectId`** — justified in [`maximegalon-system.md`](maximegalon-system.md) §9.

---

## 4. Item types

Eight types, each with its own payload schema.

### 4.1 Asks (`requiresAction: true` — process blocks)

| Type | Payload | UI render |
|---|---|---|
| `APPROVAL` | `{ default?: "yes" \| "no" }` | Yes/no buttons (with highlighted default) |
| `DECISION` | `{ options: [{value, label, description?}], allowFreeText: boolean, default?: <value> }` | Radio list, optional free-text field below |
| `FEEDBACK` | `{ placeholder?: string, maxLength?: int }` | Textarea |
| `ORDERING` | `{ items: [{id, label}], minSelection?: int, maxSelection?: int }` | Drag-and-drop list |
| `STRUCTURE_EDIT` | `{ schema: <JSON schema>, value: <initial JSON> }` | Schema-driven form (v2 — v1 falls back to a JSON editor) |

### 4.2 Outputs (`requiresAction: false` — informative, no block)

| Type | Payload | UI render |
|---|---|---|
| `OUTPUT_TEXT` | `{ format: "markdown" \| "plain" }` (content in `body`) | Markdown rendering, scrollable |
| `OUTPUT_IMAGE` | `{ url: string, mimeType: string, caption?: string }` | Inline image, clickable to enlarge |
| `OUTPUT_DOCUMENT` | `{ url: string, mimeType: string, sizeBytes: int, filename: string }` | Download link, preview if possible |

Outputs are not "answered" — they have no `answer` field. They can become `DISMISSED` (user clicks away) or `ARCHIVED` (user moves into the archive).

---

## 5. Lifecycle

```
                          CREATE
                            ↓
                        ┌─PENDING─┐
                        │         │
       (user answers)   │         │ (user clicks away)
                        ↓         ↓
                   ANSWERED    DISMISSED
                        │         │
                        └────┬────┘
                             ↓
                   (auto-archive after N days
                    OR user explicitly)
                             ↓
                        ARCHIVED
```

- `PENDING` → `ANSWERED`: user has answered (or auto-resolver, or LOW default adoption)
- `PENDING` → `DISMISSED`: user clicks away without answering (the process gets a skip answer)
- `ANSWERED` / `DISMISSED` → `ARCHIVED`: user archives explicitly or the tenant setting `inbox.autoArchiveAfterDays` (default 30) takes effect

ARCHIVED items stay for audit; the UI hides them behind the filter "Show archive".

**Persistence:** all items stay until explicit deletion (which v1 does not offer). Storage is cheap, audit value is high.

---

## 6. AnswerPayload — 3-state schema

Every ask answer can have one of three outcomes. Applies to user answers **and** auto-resolver output (v2):

```
AnswerPayload {
  outcome      Outcome           // DECIDED / INSUFFICIENT_INFO / UNDECIDABLE
  value        Object?           // for DECIDED: type-specific answer payload
  reason       String?           // for INSUFFICIENT_INFO or UNDECIDABLE: explanation
  answeredBy   String            // userId or worker process ID
}

Outcome:
  DECIDED              → value contains the answer
  INSUFFICIENT_INFO    → reason explains what is missing; calling process stays BLOCKED, escalates
  UNDECIDABLE          → reason explains why undecidable; process escalates
```

**Users may abstain too.** For every ask the UI offers two additional buttons: "I'm missing information" (opens a reason input → `INSUFFICIENT_INFO`) and "I can't decide" (reason input → `UNDECIDABLE`). Prevents pseudo-answers from users who are actually at a loss.

`value` schema per type:
| Type | `value` |
|---|---|
| `APPROVAL` | `{ approved: bool }` |
| `DECISION` | `{ chosen: <option-value>, freeText?: string }` |
| `FEEDBACK` | `{ text: string }` |
| `ORDERING` | `{ orderedIds: [string] }` |
| `STRUCTURE_EDIT` | `{ value: <JSON> }` |

---

## 7. Criticality + auto-answer

```
Criticality:
  LOW       — the item's suggested default is adopted immediately, no user bother
  NORMAL    — user decides (v2: optional auto-resolver worker with escalation)
  CRITICAL  — user decides, UI prominent, no auto-resolver, audit-mandatory
```

**LOW auto-default adoption** (implemented in v1):

If `criticality == LOW` AND `payload.default` is set, the `MaximegalonService` adopts it directly on create:

```
status = ANSWERED
answer = AnswerPayload(DECIDED, value=default, answeredBy="system:auto-default")
resolvedBy = AUTO_DEFAULT
resolvedAt = now
```

The item still appears in the inbox (with the audit marker "⚙ answered by the system (LOW)") so that the user has insight. **The process gets the answer immediately** — no notification to the user, no BLOCKED wait.

The user can revoke later via `inbox-revoke-auto-answer` (v2) — then the item returns to `PENDING` and the process receives a `ProcessEvent(type=BLOCKED)` reopener message. Not v1.

**v2 hook: auto-resolver worker**

Schema foreseen, not implemented:

```
autoResolver: {
  recipe: "decision-helper",        // worker recipe
  promptTemplate: "...",            // with item context
  confidenceThreshold: 0.85
}
```

NORMAL items with `autoResolver` would in v2 spawn a light worker that delivers DECIDED/INSUFFICIENT_INFO/UNDECIDABLE. On DECIDED → answer; on abstain → escalated to the user with the worker reason visible in the UI. The worker answers via the `inbox_answer` API just like a user; the schema is identical (3-state).

---

## 8. Multi-user routing and delegation

Every item has two user fields:

- `originatorUserId` — who/what created it (immutable, audit)
- `assignedToUserId` — who is currently on it (mutable via delegation)

**Delegation:** `inbox.delegate(itemId, toUserId, note)` writes:

- `assignedToUserId = toUserId`
- History entry: `{ action: "DELEGATE", from: <prev>, to: <toUserId>, by: <currentUserId>, note, at: now }`
- Notification to the new `assignedToUserId`

**Answer routing back to the process:** the `originProcessId` never changes. No matter who finally answers — the answer flows to the originally blocked process via `SteerMessage.InboxAnswer(itemId, payload)` (new variant, see §10).

**Permission:** v1 — any user in the same tenant can delegate any item or answer one assigned to them. No sub-permission system. Comes with the multi-user spec when relevant.

---

## 9. Tags and filters

`tags: List<String>` on the item. Freely selectable. Examples: `["analysis", "literature-review"]`, `["bug-fix", "auth-module"]`, `["onboarding"]`.

The UI offers a tag filter; the API accepts a `tags` query parameter on the list call. Tag conventions are not enforced — the system is tolerant of typos / synonyms. If that later becomes a problem, a tag normalization/suggestion layer comes.

---

## 10. Engine integration

### 10.1 Creation — three paths

| Who | How |
|---|---|
| **Tools** (LLM-driven) | Server tool `inbox_post(target_user, type, title, body, payload, tags?, criticality?)` — an engine can call it as a side effect |
| **Engines directly** (Vogon checkpoints) | `MaximegalonService.create(...)` from Java — deterministic, no LLM path |
| **Tools** (output posting) | Specialized tools like `inbox_post_analysis(target_user, content, tags)` — a convenience wrapper around `inbox_post` with `type=OUTPUT_TEXT` |

### 10.2 Answer routing back to the process

New `SteerMessage` variant in `vance-brain/thinkengine/SteerMessage.java`:

```java
record InboxAnswer(
    Instant at,
    @Nullable String idempotencyKey,
    String inboxItemId,
    MaximegalonType itemType,
    AnswerPayload answer
) implements SteerMessage {}
```

`SteerMessageCodec` is extended by the new variant; the persistent form gets corresponding fields in the `PendingMessageDocument`.

When a user answers:
1. WS frame `inbox-answer` → `InboxAnswerHandler`
2. Handler validates the answer against the item type
3. Update item: `status = ANSWERED`, `answer = ...`, `resolvedAt = ...`
4. Build `SteerMessage.InboxAnswer` and `appendPending` to `originProcessId`
5. `LaneScheduler.submit(originProcessId, runTurn)` — the process wakes up, drains the inbox, sees the answer

Engines (Vogon, possibly Arthur) must handle `InboxAnswer` in their `steer` method. The default implementation in the interface does a warning log + ignore.

### 10.3 Vogon checkpoints become inbox items

Vogon §2.3 is rewritten — checkpoints create inbox items of the matching type instead of their own BLOCKED mechanics. The process goes to BLOCKED, waits for `InboxAnswer` via the pending queue.

### 10.4 Arthur use cases

Arthur can optionally use the inbox for structured asks: "The user wants to spawn a worker, several recipes fit — create a decision item with options instead of a plaintext question". Not mandatory in v1 — Arthur may keep using plaintext chat.

---

## 11. WS protocol

| Frame | Direction | Purpose |
|---|---|---|
| `inbox-list` | client → server | List of the items for the user in the current session, optionally filtered by `status`/`tags` |
| `inbox-item` | client → server | Detail lookup of an item |
| `inbox-answer` | client → server | Submit an answer (`itemId`, `outcome`, `value`/`reason`) |
| `inbox-delegate` | client → server | Delegation (`itemId`, `toUserId`, `note`) |
| `inbox-archive` | client → server | Archive `itemId` |
| `inbox-dismiss` | client → server | Mark `itemId` as "clicked away" |
| `inbox-item-added` | server → client | Push: a new item has arisen for the user (notification variant) |
| `inbox-item-updated` | server → client | Push: item status/assignment changed |
| `inbox-pending-summary` | server → client (in welcome) | Summary of the open items on session resume |

The frames are a subset of the general WS envelope (`type/id/replyTo/data`) — no special protocol.

---

## 12. Notification subsystem

### 12.1 Architecture

```
NotificationDispatcher (@Service)
  ↓ notify(NotifyEvent)
List<NotificationChannel> (Spring bean discovery, stable order)
  ├─ WsNotificationChannel       (implemented in v1)
  ├─ EmailNotificationChannel    (v1 stub — canHandle returns false)
  └─ MobilePushChannel           (v1 stub)

NotifyEvent {
  tenantId, userId, inboxItemId, criticality, title, body, deepLink
}

NotificationChannel {
  String name();
  boolean canHandle(NotifyEvent event, NotificationPrefs prefs);
  DeliveryResult deliver(NotifyEvent event);
}
```

The dispatcher calls `canHandle` for *all* channels and delivers via *all* that agree — not a fallback chain. CRITICAL items thus possibly get WS + email + mobile in parallel; safety through redundancy.

### 12.2 Channel activation — implicit

Activation derives from *connection presence* / *presence of configuration*, not from global enable/disable settings:

| Channel | `canHandle` is `true` if |
|---|---|
| **WS** | The user has an active WS connection in the tenant (`SessionConnectionRegistry.findBoundForUser`). No threshold, no settings toggle |
| **Web** | Subtype of WS — same mechanics |
| **Email** | Setting `notify.email.address` resolved (user → project → tenant cascade) AND `criticality >= notify.email.minCriticality` AND not in quiet hours |
| **Mobile** | (v2) `DeviceRegistration` for the user exists AND not in quiet hours |

`canHandle` for CRITICAL items ignores quiet hours (see `notify.quietHours.exceptCritical`).

### 12.3 Settings — cascade tenant → project → user

```
notify.email.address                String   (typically per user; existence activates the email channel)
notify.email.minCriticality         String   (LOW|NORMAL|CRITICAL — default NORMAL)
notify.email.batchIntervalSec       Int      (default 300)
notify.quietHours.start             String   "22:00"
notify.quietHours.end               String   "08:00"
notify.quietHours.exceptCritical    Boolean  default true
inbox.autoArchiveAfterDays          Int      default 30 (PENDING stays unlimited — only ANSWERED/DISMISSED)
```

The existing `SettingService.getStringValue(tenantId, refType, refId, key)` suffices — no new cascade logic needed.

### 12.4 Per-connection opt-out (v2 hook)

Reserved field in the WS welcome handshake: `notifyMode: "all" | "critical-only" | "none"`. `ConnectionContext` holds it, `WsNotificationChannel.canHandle` would respect it. **v1**: the field is accepted on welcome but ignored; all active WS get everything.

### 12.5 Pending summary on session resume

If the user was offline and reconnects: in addition to the normal `welcome` frame an `inbox-pending-summary`:

```json
{
  "type": "inbox-pending-summary",
  "data": {
    "totalPending": 12,
    "byCriticality": { "LOW": 8, "NORMAL": 3, "CRITICAL": 1 },
    "oldestPendingAt": "2026-04-26T10:32:00Z"
  }
}
```

That way the client knows immediately that there is something open, without having to poll the inbox first.

### 12.6 Delivery log

Mongo collection `notification_deliveries` — audit entry per attempt:

```
{
  itemId, userId, channel, status,    // SENT / FAILED / SKIPPED
  reason?,                            // "no active WS" / "quiet hours" / SMTP error
  createdAt, sentAt?
}
```

Actually written in v1 — costs ~30 lines, pays off with the first "why was the user not informed?" bug report.

---

## 13. v1 scope — what we build, what we defer

### 13.1 Implemented in v1

- `MaximegalonDocument` + repository + service
- 4 item types: `APPROVAL`, `DECISION`, `FEEDBACK`, `OUTPUT_TEXT`
- Lifecycle: `PENDING` → `ANSWERED` / `DISMISSED` → `ARCHIVED`
- 3-state AnswerPayload (DECIDED / INSUFFICIENT_INFO / UNDECIDABLE)
- LOW auto-default adoption
- Multi-user: `originatorUserId` + `assignedToUserId` fields
- Delegation via `inbox-delegate`
- Tags
- WS frames: `inbox-list`, `inbox-item`, `inbox-answer`, `inbox-delegate`, `inbox-archive`, `inbox-dismiss`, `inbox-item-added`, `inbox-pending-summary`
- `SteerMessage.InboxAnswer` + codec extension + pending queue integration
- `NotificationDispatcher` + `WsNotificationChannel`
- `notification_deliveries` audit log
- Settings for quiet hours + email schema (even if EmailChannel is a stub)
- Server tool `inbox_post` (LLM-driven item creation)

### 13.2 Stubs / spec-only in v1

- `OUTPUT_IMAGE`, `OUTPUT_DOCUMENT`, `ORDERING`, `STRUCTURE_EDIT` — item types documented, UI renderers + validators later
- `EmailNotificationChannel` — bean exists, `canHandle` always `false`
- `MobilePushChannel` — bean exists, `canHandle` always `false`. `DeviceRegistration` schema documented, endpoint later
- Auto-resolver worker for NORMAL — schema documented in the item (`autoResolver` block), implementation v2
- Per-connection opt-out field in welcome — accepted + ignored
- Auto-archive after N days — setting documented, scheduler job later
- `inbox-revoke-auto-answer` (revoke a LOW answer) — v2
- Multi-user permission system — v2

### 13.3 Path after v1

Once the subsystem is live:
- v1.1: auto-archive job, ORDERING type
- v1.2: email channel implemented
- v2.0: mobile channel + DeviceRegistration + UI for mobile-specific quiet hours
- v2.1: auto-resolver worker for NORMAL items

The order depends on need from live operation.

---

## 14. Vogon ↔ user interaction — coupling

`specification/vogon-engine.md` §2.3 references this subsystem. Concretely:

- A Vogon `Checkpoint` of type `approval/decision/feedback` creates an InboxItem of the corresponding type
- The process goes to BLOCKED
- ParentNotificationListener routes `ProcessEvent(type=BLOCKED, summary=item.title)` to Vogon's parent (typically Arthur) so that Arthur can give the user the hint in chat
- The notification dispatcher additionally pings (WS push)
- The user answers via the inbox UI → `InboxAnswer` rolls to Vogon → drainPending → phase continues

All engines use the same mechanics — Vogon is the primary consumer, but the path is valid for every engine lifecycle.

---

## 15. Open points

- **Item size vs. storage**. `OUTPUT_TEXT` with 100k-char markdown — directly in the item or externalized (S3/local workspace)? V1 inline; with real performance issues, externalize.
- **Image / document storage**. `OUTPUT_IMAGE.url` — where does the file lie? V1 probably local `data/inbox-attachments/` with signed URLs; a production deploy would need an S3 equivalent.
- **Idempotency on item create**. If an engine posts the same item twice in a row (retry after crash) — how do we prevent duplicates? An `idempotencyKey` field on the create call, the service checks `(originProcessId, idempotencyKey)`.
- **Permissions for tag filters**. Today: everyone sees all items assigned to them. If items with sensitive tags ("compliance", "hr") are delegated to several users, we need tag visibility rules. Outside v1.
- **Notification batching for email**. `batchIntervalSec` is collected for `LOW`/`NORMAL`. Who flushes the batch? A Spring `@Scheduled` job — that is, with memory compaction, the second v1 `@Scheduled` (should be uncritical).
- **Cross-tenant delegation**. v1 no; an item can only be delegated to users in the same tenant. Cross-tenant needs a permission/confidentiality model.
- **WebSocket reconnect with item catch-up**. If an item is created while the user briefly loses the WS: does it come in the `inbox-pending-summary` on resume or do we see a race? `pending-summary` is the truth; WS push is additional acceleration. The race is acceptable — the client merges.
