# Vancetope — Session Compact (manual)

> "Compact" manually triggers the memory compaction of a session: older
> chat turns are folded into an `ARCHIVED_CHAT` summary so that the
> context window gets smaller — the same mechanics the engine otherwise
> runs automatically at its threshold. The action sits in the session menu of the
> chat list (`🗜`). Runs **on the process lane** (serialized with turns),
> is owner-only, and a no-op ("nothing left to compact") is a
> normal result, not an error.
>
> See also: [session-lifecycle](session-lifecycle.md) | [session-crop](session-crop.md) | [memory-compaction](memory-compaction.md) | [websocket-protocol](websocket-protocol.md)

---

## 1. Starting point

`MemoryCompactionService.compact(process)` exists and is run by the engines
in the middle of a turn via `compactIfNeeded(...)`. Manual compaction used to be reachable
**only via WebSocket** (`PROCESS_COMPACT` → `ProcessCompactHandler`,
Foot `/compact`) — **no REST endpoint**. `compact(process)` is
self-sufficient: it resolves its summarizer `AiChatConfig` from the settings
(`ai.default.provider`/`ai.default.model`) and needs **no** `ModelInfo`
(which only the threshold-driven `compactIfNeeded` path requires).

## 2. Lane safety (and a race fixed along the way)

Compaction writes a new `MemoryDocument` and calls
`chatMessageService.markArchived(...)` on the active chat rows. If this runs
in parallel with a turn that has already built its prompt from `activeHistory(...)`,
that turn's in-memory prompt/anchor becomes inconsistent. Manual
compaction therefore runs via `LaneScheduler.submit(chatProcessId, …)`: the
process lane is FIFO, the compaction runs **between** turns, never in parallel.

The existing WS handler `ProcessCompactHandler` previously called `compact(process)`
**synchronously on the WS thread** (off-lane) — this race was
fixed along the way: the WS/foot path now also runs via the lane.

## 3. "Already compacted" / no-op

`compact()` returns a `CompactionResult` with `compacted=false` + `reason`
if there is nothing to do — mainly if the active history is ≤ `keepRecent`
(`FordProperties`, default 10), or everything is PINNED/STRONG/in the recent anchor,
or the summarizer answers empty/faulty. After a compaction
the active history shrinks to ~10 → an immediate second call is a
clean no-op. The UI shows this as neutral info ("Nothing to compact"),
**not** as an error.

## 4. "Someone is working on it right now"

Signals: `SessionConnectionRegistry.connectionCount(sessionId)`,
`SessionDocument.boundConnectionId` (≠ null = bound),
`ThinkProcessDocument.getStatus() == RUNNING`.

Policy: **warn + confirm when a client is connected.** The web UI checks the
`bound` flag of the session (already in the list data) and shows a confirmation
dialog for a connected session. Execution is safe on the lane anyway —
the confirmation is purely a warning to the user, not a technical
necessity.

## 5. API

**`POST /brain/{tenant}/sessions/{id}/compact`** (owner-only, `Action.EXECUTE`):

- Resolves the chat process (`sessionId → chatProcessId → ThinkProcessDocument`;
  if it is missing, no-op response `reason="no chat process"`).
- Enqueues `compact(process)` on the lane and waits up to
  `COMPACT_TIMEOUT_MS` (60 s). On timeout: `deferred=true` — the compaction
  stays enqueued and runs after the current turn.
- Response `SessionCompactResponse { compacted, messagesCompacted,
  summaryChars, memoryId, reason, deferred }`.

WS path unchanged in contract (`PROCESS_COMPACT` / `ProcessCompactResponse`),
only switched to the lane internally.

## 6. Web UI

`🗜 Compact` in the `SessionActionsMenu` (owner-gated, in every session state).
Confirmation dialog for a connected session. The result appears as a
transient info banner in the session list (`PickerView`): "Compacted: N
messages summarized" / "Nothing to compact" / "Compaction
enqueued". Shared action logic in the composable `useSessionActions`
(`compact()`), shared with the other session actions.

## 7. Limits (v1)

- No progress display of its own while the summarizer LLM call runs; the
  UI waits for the HTTP response or gets "enqueued" if a turn is running.
  Connected clients additionally see the existing `StatusTag.COMPACTION`
  progress frame.
- Acts on the `chat` process of the session. Worker sub-processes have no
  manual compact trigger of their own.
- No range/topic recompaction via this action (sliding window only); the
  range variant stays internal to the engine/plan mode.
