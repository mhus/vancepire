# Documents Channel — Live Presence + Changed Events

> Live-WS channel `documents`: subscribe/unsubscribe per path, viewer roster
> ("who is looking"), and server-to-client push when a document has been
> written. With writer identity, automatic 3-way merge for dirty editors
> and a ⏺ awareness badge. See also [`specification/live-ws.md`](live-ws.md) for the
> envelope frame, [`specification/web-ui.md`](web-ui.md) for the
> editor integration and [`specification/document-change-events.md`](document-change-events.md)
> for the *brain-internal* cache coherence events (separate track, see §3.2).

## 1. Purpose

Three awareness needs for editable documents:

1. **Presence** — who is currently looking at this document? (avatar strip)
2. **Changed** — someone has just written, your editor should react.
3. **Identity** — be able to see *who* has written, without opening chat.

The channel is **not** a full-fledged CRDT/OT editor. For most
use cases "clean merges flow in silently, hard conflicts
show a banner" suffices. Vancetope remains a think tool, not Google Docs.

## 2. Wire format

### 2.1 Frame layering

Every frame sits in a [`LiveEnvelope`](live-ws.md#3-envelope-format)
with `channel: "documents"`:

```json
{ "channel": "documents",
  "payload": { "type": "<frame-type>", "data": { ... } } }
```

`type` values are collected in `MessageType`:

| Type (`type`) | Direction | Payload |
|---|---|---|
| `subscribe` | C → S | `{ path }` |
| `unsubscribe` | C → S | `{ path }` |
| `unsubscribe-all` | C → S | empty |
| `subscribePrefix` | C → S | `{ prefix }` |
| `unsubscribePrefix` | C → S | `{ prefix }` |
| `presence` | S → C | `{ path, viewers: [{ editorId, userId, displayName }, …] }` |
| `changed` | S → C | `{ path, kind, editorId?, editorUserId?, editorDisplayName? }` |

`kind` is `"upserted"` or `"deleted"`. The server-side logic produces
the shared wire model for REST writes and for tool writes — the only
difference is the identity (see §4).

**Prefix subscriptions.** `subscribePrefix { prefix }` registers a
**silent watcher** for every doc write under `prefix`. Used by
folder-bound clients that want to cover manifest + all sub-documents
with *one* subscription, without enumerating the
paths from the manifest. The server sends a normal `changed` frame to the connection for every
matching write;
**no** presence roster entries, no `presence` pushes — a
prefix sub does not make the connection a visible viewer of the
documents underneath.

Validation on subscribe:

- The prefix MUST end in `/` (otherwise 400) — `foo/` matches `foo/x` but
  not `foobar/x`.
- Minimum length 2 characters including the trailing `/` (prevents the "subscribe
  to everything" trap with a single `/`).
- `..` and `\` in the prefix form are 400 — standard path sanitization.

### 2.2 Subscribe limit

Hard limit: **100 subscriptions per WebSocket connection** — shared
between path subs and prefix subs (a prefix sub occupies a slot
like a path sub). Cortex with dozens of tabs lies well below;
the limit protects against broken / hostile clients.

### 2.3 Self filter

`presence` frames **never** contain the recipient's own `editorId`.
The server filters per recipient. This way the client does not have to know its own
`editorId` to hide itself from the roster.

`changed` frames are **not delivered at all** for the writer's own WS
connection (filter in the broadcaster). This way the writer does not see its
own banner / badge.

## 3. Server architecture

### 3.1 Components

| Class | Responsibility |
|---|---|
| `DocumentSubscriberRegistry` | Presence state, Redis HASH as source of truth, pub/sub for cross-pod roster updates |
| `DocumentChannelHandler` | Frame demux of subscribe/unsubscribe/unsubscribe-all |
| `DocumentChangedBroadcaster` | Listens to `DocumentLiveChangedEvent`, publishes to Redis + local fan-out |
| `DocumentLiveChangedEvent` | Spring ApplicationEvent (vance-shared), fired by `DocumentService` |

### 3.2 Distinction from `DocumentChangedEvent`

There are two parallel event types:

- **`DocumentChangedEvent`** —
  *brain-internal cache coherence* for YAML caches (ServerToolRegistry,
  UrsaScheduler, UrsaHook, …). Filter: only `_vance/...` minus `_vance/logs/...`.
  Distribution to the project home pod via `DocumentChangeRouter` /
  `/internal/document/changed`. **Not** the vehicle for live push to
  WS subscribers — the router does not hit the home pods of all subscribers.
- **`DocumentLiveChangedEvent`** — the live push for
  WS subscribers described here. Wider filter: everything except `_vance/logs/`, `_vance/trash/`,
  `_slart/`, `_chatbox/` (noise paths that are never subscribed). Reach
  within the process.

`DocumentService` fires both events in parallel on the same write — they
are decoupled from each other and have different lifetime and
reach.

### 3.2a Parallel path: `DOCUMENT_INVALIDATE` (chat WS side channel)

Complementary to the live push on the documents channel,
`DocumentInvalidationEmitter` fires on every `doc_*` tool write a
[`DOCUMENT_INVALIDATE`](websocket-protocol.md#6-type-catalog-current) frame
on the **chat WS** (session channel) of the initiating session.

Purpose: the `documents.changed` fan-out needs Redis pub/sub for cross-pod
and an active `documents.subscribe` for the recipient. For the
single-session agent-writes case (the Cortex tab of the same user who
triggered the tool call) that is overkill — the frame instead travels
over the chat WS tunnel that exists anyway, which delivers stably cross-pod even without Redis.

Both frames may arrive at the Cortex tab in parallel; the client-side
refresh is idempotent via ETag/`storageId`. Details:
`planning/archive/cortex-document-invalidation.md`.

### 3.3 Roster storage (Redis in the cloud, in-process in the community)

The roster lies on the HASH primitives of the `VanceRedisMessagingService`: in the memory of the process (`shared.messaging.MessagingService`, with TTL). Presence roster per path as a HASH:

```
Key:    vance:{tenantId}:documents:viewers:{base64url(path)}
Type:   HASH
Field:  editorId
Value:  JSON { editorId, userId, displayName, podId }
TTL:    90s on the key (heartbeat every 30s rewrites fields)
```


## 4. Writer identity

### 4.1 Concept

Three optional fields accompany every `changed` frame:

- **`editorId`** — the per-connection identifier of the WS connection that
  triggered the write (see [editorId convention](#42-editorid)). The
  broadcaster filters this connection out of the fan-out.
- **`editorUserId`** — username of the writer (= `subjectId` of the
  `SecurityContext`).
- **`editorDisplayName`** — display name of the writer (today = userId, since
  `UserDocument` has no separate field; reserved for the future).

### 4.2 editorId

A random UUID per WebSocket connection, generated by the server at the handshake
and sent to the client in the `welcome` frame
(`WelcomeData.editorId`). Live for the lifetime of the WS — a reconnect
produces a new value.

The client sends the editorId on every REST write as the HTTP header
**`X-Editor-Id`**. The brain REST filter thereby knows which connection
triggered the write, and the broadcaster filters it out of the live push
(no self banner).

### 4.3 TOOL_IDENTITY

LLM tools, scripts, Slartibartfast, scheduler, kit installer have no
WS connection. They use
`DocumentService.TOOL_IDENTITY` —
`editorId = "_tool"`, `userId/displayName = null`. Real clients have
random UUID editorIds, never the literal `"_tool"`, so no
real subscriber falls victim to the writer filter.

The `null` user fields ensure that the ⏺ badge does not appear with a
confusing "_tool changed this".

### 4.4 Plumbing path

```
HTTP header X-Editor-Id ────┐
                            ▼
JWT (Spring SecurityCtx) ─→ DocumentController.writerIdentity()
                            │
                            ▼
                  DocumentService.WriterIdentity(editorId, userId, displayName)
                            │
                            ▼
                  publishUpserted/publishDeleted
                            │
                            ▼
                  DocumentLiveChangedEvent(..., editorId, editorUserId, editorDisplayName)
                            │
                            ▼
                  DocumentChangedBroadcaster
                            │
                            ▼
                  local fan-out (skip writer's WS)
                            │
                            ▼
                  DocumentChangedNotification frame
```

## 5. REST integration

### 5.1 ETag-based browser caching

`GET /brain/{tenant}/documents/{id}/content` sets:

- `ETag: "<storageId>"` — `storageId` changes on every content write.
- `Cache-Control: private, no-cache` — the browser may cache, but MUST revalidate on
  every read with `If-None-Match`.

As long as the body is unchanged: `304 Not Modified`. On a change:
`200` with a new body and a new ETag. This solves the previous bug "reload shows
old content" caused by `Cache-Control: private, max-age=300`.

### 5.1a Conditional writing with `If-Match` (optional)

The same version that §5.1 outputs on reading is accepted by
`PUT /brain/{tenant}/documents/{id}/content` on writing:

- **`If-Match: "<storageId>"`** → it is written only if the document still
  stands on this version. Otherwise **`412 Precondition Failed`**, and **nothing**
  is written.
- The response carries the **new** `ETag`. A caller in a
  read-modify-write loop would otherwise have to read again after every save,
  just to learn what to send next time.

**The header is optional, and that is deliberate.** Without it the
endpoint writes as before — every existing caller stays unchanged, and the
condition is set only by whoever has a version to name. So there is no
migration step and no point in time at which old clients break.

**What it helps against.** Without a condition the last writer silently wins: two
readers who have the same document open and both save leave behind
the second body, and the first change is gone without a word. For the
text editor the 3-way merge of this channel mitigates that; the raw PUT
had nothing. It hits most clearly a program that does read-modify-write —
a field that somebody else has meanwhile set disappears on
writing back the whole document.

**What it does not do: merge.** It turns a silent loss into a
rejection that the caller can react to — re-read, ask, try again.

**`storageId` is not a real version**, but an opaque
content handle: it does not say *how much* has changed, and does not order two
writes. For the question that a validator asks — *is it still
the same* — identity suffices.

**Two places where the check deliberately does not apply:**

- **Mounted paths** (`_ext/…`) carry by construction no
  `storageId`. The fallback would then compare against the *immutable*
  document ID and would always match — a check that cannot fail
  is worse than none, because it looks like protection. Write access
  there is regulated by the [document lock](document-lock.md).
- **Documents without `storageId`** (inline documents from before the
  storage migration, empty content) fall back to the ID for the same reason
  and are thereby unprotected. A known limit, no special case in the code.

The version rule stands in **one** function (`DocumentController.contentEtag`)
that reader and writer share: two places that compute it separately
are one refactoring away from contradicting each other — and the result would be
a silently rejected or a silently accepted write.

### 5.2 Content-equality short circuit

`DocumentService.replaceContent(...)` buffers the incoming body and
compares byte for byte with the current storage version. On identity
*and* an unchanged MIME: a complete no-op — no storage write, no
archive, no Mongo save, no live event. Fixes the Cortex auto-save
spam symptom (the editor marks dirty on pure clicks, but sends an
identical body).

### 5.3 X-Editor-Id header

An optional header on `PUT /content`, `PUT /{id}` and `DELETE /{id}`.
The value comes from the client WelcomeData. If the header is missing (e.g. internal
server-side calls), `TOOL_IDENTITY` is used — meaning all
subscribers see the event (no writer skip).

## 6. Client architecture

### 6.1 Baseline tracking

Every editor remembers per document the "last synchronized with the server"
text as a **baseline**:

- DocumentApp: `baselineInlineText: Ref<string>` — set in `fillEditor`
  and after a successful `replaceContent`.
- Cortex: `CortexDocument.baselineInlineText` tab field — set in
  `dtoToDocument`, `openTab`, `reloadTab`, after `saveActive`.

The dirty check is `editorBuffer !== baseline`. In the 3-way merge the baseline
is `text1` (common ancestor).

### 6.2 Reaction composable

`useDocumentChangeReaction({ path, tryApply, forceApply })` —
source.
The editor passes:

- **`path: Ref<string | null>`** — the subscribed path. Reactive.
- **`tryApply(notification)`** — editor logic: "can I silently absorb this change?"
  Returns `true` (done) or `false` (show a banner).
- **`forceApply(kind)`** — "user clicked 'accept remote'": unconditional
  apply.

The composable returns:

- **`pendingChange: Ref<string | null>`** — `kind` if a banner is to be shown.
- **`recentEditor: Ref<RecentEditor | null>`** — `{displayName}` for the ⏺ badge,
  auto-clears after 2500 ms.
- **`keepLocal()` / `acceptRemote()`** — banner actions.

### 6.3 Per tab in Cortex

Cortex (multi-tab editor) does **not** use the single-path composable
but a per-tab map of its own. Every open tab has its own
`onDocumentChanged` subscription with its own `pendingChange` and
`recentEditor`. This eliminates race conditions when the user switches tabs
while events are in flight: each event lands at *its* tab,
independent of the active state.

Banner and badge in the topbar show the state of the active tab.

### 6.4 3-way merge

`tryThreeWayMerge(baseline, local, remote)` in
`useDocumentChangeReaction.ts`.
Uses `diff-match-patch` (MIT, ~30 KB):

```
patches = patch_make(baseline, local)      // the user's own edits relative to the ancestor
[merged, results] = patch_apply(patches, remote)  // apply to the remote
```

Conservative tuning: `Match_Threshold = 0` and `Patch_DeleteThreshold = 0`
— every context shift counts as a conflict, no fuzzy match. Better
safe than merging too aggressively.

Trivial-case shortcuts:
- `baseline === remote` → no remote change → pass `local` through.
- `baseline === local` → no local edit → take `remote`.

### 6.5 Reaction matrix

What happens when `documents.changed` comes in for an open editor:

| Editor state | Mime | Action |
|---|---|---|
| Clean | text/binary (not AV) | **Silent reload**. Update baseline. Show badge. |
| Dirty, text, mergeable | text/* | **Silent 3-way merge**. Set baseline to the new remote. Show badge. |
| Dirty, text, conflict | text/* | **Conflict banner**: `[Keep mine]` / `[Accept remote]`. Baseline unchanged. |
| Audio / video | audio/*, video/* | **Banner** — a silent re-bind could interrupt playback, always a user decision. |
| Image / PDF / other binary | application/*, image/* | **Silent reload** (the browser cache reloads via ETag). Show badge. |

`tryApply` returns `true` for silent paths, `false` for banner paths.

### 6.6 ⏺ awareness badge

After every **successful** silent apply (whether merge or reload) the
writer's `editorDisplayName` (or fallback `editorUserId`) is displayed as
`⏺ {name}` in the topbar — opacity fade over 0.6 s, visible for
2500 ms, then gone again.

A fade timer of its own per tab; a new save from the same writer resets the
timer.

## 7. Failure modes

| Scenario | Behavior |
|---|---|

| WS reconnect | The welcome frame brings a **new** `editorId`. Subscriptions are replayed automatically by the client (`wsConnectionStore`). Per-tab composables in Cortex keep their `pendingChange` banners across the reconnect. |
| WS close without cleanup | The heartbeat TTL expires after 90 s, the roster entry disappears by itself. |
| Concurrent writes on the same document | **Last write wins** on the server (no OCC in this phase). With auto merge in the editors this catches most cases; on real overlap conflicts the banner appears. Planned: optimistic concurrency with an `If-Match` header (see §11). |
| Client crash with a dirty buffer | The local buffer is gone. The server has the last successfully saved state. |

## 8. Trace logs

Brain side (activate TRACE on `de.mhus.vance`):

```
DocumentChangedBroadcaster: documents.changed[local|remote] podId={} path={} kind={} writer={} → publish/fanOut
DocumentChangedBroadcaster: documents.changed[*] skip writer ws='{}' editorId='{}'
DocumentSubscriberRegistry: documents.subscribe/unsubscribe ws='{}' user='{}' path='{}'
DocumentService: publishUpserted contentChanged={} liveEligible={} writer={}
DocumentService: Skipping no-op content replace tenantId='{}' projectId='{}' path='{}' size={}
```

Client side (`console.debug`):

```
[documents.changed] path='X' kind=upserted writer='alice' → tryApply
[documents.changed] path='X' → silent | banner
[documents.changed] tab='X' merged silently | conflict → banner | (AV)
```

## 9. UI consistency

- Banner and badge live in the **topbar extra slot** of the `EditorShell` next to
  the `DocumentPresenceStrip`. Fixed layout: badge left (small text with
  ⏺), banner in the middle (warning border, 2 buttons), strip right (avatars).
- i18n keys under `documents.externallyChanged.{upserted,deleted,
  upsertedTooltip,deletedTooltip,keepLocal,acceptRemote}` and
  `documents.recentEditor.tooltip`. DE and EN.

## 10. Code anchors

| Aspect | File |
|---|---|
| Live event | `vance-shared/.../document/DocumentLiveChangedEvent.java` |
| WriterIdentity + service plumbing | `vance-shared/.../document/DocumentService.java` |
| REST header plumbing | `vance-brain/.../documents/DocumentController.java` |
| Subscriber registry | `vance-brain/.../ws/documents/DocumentSubscriberRegistry.java` |
| Changed broadcaster | `vance-brain/.../ws/documents/DocumentChangedBroadcaster.java` |
| Channel handler | `vance-brain/.../ws/documents/DocumentChannelHandler.java` |
| Wire DTOs | `vance-api/.../ws/DocumentChangedNotification.java`, `DocumentPresenceNotification.java`, `DocumentSubscribeRequest.java`, `DocumentViewer.java` |
| Messaging | `server/vancepire-shared/.../messaging/MessagingService.java` (in-process) |
| Client composable | `vance-face/src/composables/useDocumentChangeReaction.ts` |
| Client WS store | `vance-face/src/ws/wsConnectionStore.ts` |
| Client banner/badge | `vance-face/src/document/DocumentApp.vue`, `vance-face/src/cortex/CortexApp.vue` |
| Tests | `vance-brain/src/test/.../DocumentChangedBroadcasterTest.java`, `DocumentSubscriberRegistryTest.java`, `vance-shared/.../document/DocumentLiveEventFilterTest.java` |

## 11. Not in scope (phase B / C / D — planned)

| Point | Status |
|---|---|
| **OCC with `If-Match`** — the server rejects stale PUTs with 412, the client retries with a fresh fetch + 3-way merge | Phase C, open. Solves the last-write-wins loss on real race conditions. |
| **CodeMirror gutter highlight** — line numbers of the changed lines light up briefly after a merge | Phase D, open. A CSS decoration over the diff result. |
| **Partial apply on conflicts** — silently take non-colliding hunks, only colliding ones in the banner | Deliberately out — an editor buffer in an intermediate state would be more confusing than all-or-nothing. |
| **Operational transformation / CRDT** | Deliberately out — Vancetope is a think tool, not Google Docs. |
| **Cursor position sharing** | Deliberately out — the awareness layer is `presence` (who is there) + `changed` (who wrote), no "who stands where". |

## 12. Reload compatibility / rolling deploy

- The wire payload format of `documents.changed` is variable: 3 parts (legacy)
  up to 6 parts (current). Recipients accept all variants and fill
  missing fields with `null`. During a rolling deploy
  pods can publish different versions without problems.
- The `X-Editor-Id` header is *optional* — if it is missing, the server falls back to
  `TOOL_IDENTITY` (no writer-skip filter, all subscribers
  get the event). Old client bundles keep working.
- `If-None-Match` is optional — old browsers without ETag support simply
  always fetch the body.
