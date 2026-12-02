# Vancetope — Session Modify / Crop

> "Crop" removes messages from the **memory** of a session without
> deleting them. The user can remove individual turns in the middle or "cut off from
> here" (this message and all following) — and restore everything at any time.
> Removed messages stay in the database (audit-readable), but are invisible to the AI: out of every
> LLM replay, compaction, recompaction and history-search path and out of
> the chat history. The action sits in the session menu of the chat list (`✂`) and
> opens a modal — the target session does not have to be open.
>
> See also: [session-lifecycle](session-lifecycle.md) | [session-duplicate](session-duplicate.md) | [memory-compaction](memory-compaction.md) | [websocket-protocol](websocket-protocol.md)

---

## 1. Marker — no new attribute

"Removed" is expressed via the **existing** `meta.kind` type on `ChatMessageDocument`
(the same mechanics as `kind=interim`), with the new value
**`meta.kind = "removed"`**:

- `ChatMessageDocument.KIND_REMOVED = "removed"` + helper `isRemoved()` —
  parallel to `KIND_INTERIM`/`isInterim()`.
- **No new DB field.** Since `ChatMessageDto.meta` goes to the client anyway,
  the crop UI sees the state (`meta.kind === 'removed'`) without a DTO change.
- Only the marker changes — `content`, `role`, `tags`, timestamps stay
  untouched. Reversible: remove the marker = message back in
  memory.

Distinction from the other exclusion mechanisms: `archivedInMemoryId`
(compaction) folds messages into a summary; `STRENGTH:*` tags are a
soft filter. "removed" is the **explicit user decision** "this does not belong
in memory".

## 2. Where "removed" is respected

| Path | Method | Behavior |
|------|---------|-----------|
| LLM replay (all engines, compaction, Prak) | `ChatMessageService.activeHistory` | removed **out** (in addition to interim) |
| Chat scrollback (REST) | `activeHistoryWithInterim` | removed **out**, interim stays (dimmed) |
| Crop editor | `historyForCrop` | removed **in** (for restoring), interim out |
| Recompaction range | `findActiveInRange` | removed **out** (query criteria) |
| history_search tool | `search` | removed **out** (query criteria) |
| WS resume push | `SessionCreateHandler.pushAppendedMessages` | removed not re-emitted |
| Audit / full history | `history` | removed **in** (nothing is lost) |

## 3. Mutation

`ChatMessageService`:
- `markRemoved(tenantId, sessionId, ids)` — `$set meta.kind=removed`, tenant+session-scoped, idempotent.
- `unmarkRemoved(tenantId, sessionId, ids)` — `$unset meta.kind`, only on rows that are currently `removed` (protects a possible `interim` marker).

## 4. API

- **`GET /brain/{tenant}/sessions/{id}/messages?includeRemoved=true`** —
  crop list (logical conversation including removed, without interim).
  **Owner-only** (the normal scrollback stays readable for shared sessions;
  the crop view does not).
- **`PATCH /brain/{tenant}/sessions/{id}/messages/crop`** — body
  `SessionCropRequest { remove: string[], restore: string[] }` (both
  optional/idempotent). Owner-only, `Action.WRITE`. Response: the fresh
  crop list (`ChatMessageDto[]`), so that the modal re-renders in one round trip.
  The client expresses a crop-from-point as a `remove` list of all
  messages from the chosen point on.

## 5. Web UI

`✂ Crop` in the `SessionActionsMenu` (owner-gated, in every session state
— the history survives archiving). If the session is currently connected
(`session.bound` — someone may be working on it), the UI warns beforehand with a
confirmation dialog before the modal opens (consistent with the compact action,
see [session-compact](session-compact.md) §4). Opens `SessionCropModal` (host:
`PickerView`): list of all messages with a checkbox per turn, a `✂` button "cut off from
here", live preview (removed = struck through/red, restored = green), batch apply with a change counter. Persists only on
"Apply" (diff → `remove`/`restore`), before that purely local and discardable.

## 6. Limits (v1)

- No WS live notification to a chat view of the same session that happens to be open:
  whoever has the chat open in parallel sees the removal only after
  reload/reconnect. (The REST and resume paths are consistent; only the
  running live stream is not cleaned retroactively.)
- Cropping acts on the `chat` process of the session (the user conversation).
  Worker sub-processes have no crop surface of their own.
- No cascade onto compaction summaries already created: a summary that
  summarized a message removed later is not recomputed.
  New compactions take the removed status into account.
