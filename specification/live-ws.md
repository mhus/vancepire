# Vancetope — Live WS (multi-channel WebSocket)

> **State in Vancepire:** There is exactly one server process. Cross-pod routing, tunnel and `/internal` endpoints do not exist.

> A multi-channel envelope protocol for external Vancetope clients (web, foot, mobile)
> and the associated cross-pod chat streaming architecture.
> See also: [websocket-protocol](websocket-protocol.md) (inner chat frame
> format), [architecture-scopes-clients](architecture-scopes-clients.md)
> (sessions, scopes), identity-credentials (JWT
> auth), [client-protocol-extensibility](client-protocol-extensibility.md)
> (external clients).
> Status: v1 in production.

> History + rationale of the refactor: [planning/archive/live-ws.md](live-ws.md).
> This document describes only the current end behavior.

---

## 1. Overview

External Vancetope clients (web UI, foot CLI, Eddie worker, mobile) talk to the brain via
**one** WebSocket endpoint. The wire format is a
**multi-channel-capable envelope** (`LiveEnvelope`) that on the `session`
channel variant wraps the existing chat frames (`WebSocketEnvelope`).
Further channels (`documents`, `notify`, `progress`, `control`) are reserved in the
protocol, but **not** occupied in v1.

Cross-pod streaming (the user WS lands via load balancer on a pod, the
project home pod is a different one) runs over a separate **pod-to-pod
tunnel** with raw chat frames — the face pod unpacks the `LiveEnvelope` and
passes the inner chat frame through the tunnel 1:1; answers go the
reverse way.

**Connection model:** one WS per browser tab / CLI process, one attached
session at a time. Session switch within the same connection via
`session-resume`/`session-unbind` frames — the WS stays.

## 2. Endpoints

| Path | Tenant in path | Access | Auth | Purpose |
|---|---|---|---|---|
| `/brain/{tenant}/ws` | ✓ | external, ingress | JWT (header or `?token=`) | User-facing multi-channel WS |
| `/internal/{tenant}/ws/chat` | ✓ | pod-to-pod, off-ingress | shared secret + forwarded identity headers | Cross-pod chat tunnel between face pod and home pod |
| `/internal/engine-bind` | ✗ | pod-to-pod, off-ingress | shared secret | Engine message bus (orthogonal system, see [engine-message-routing](engine-message-routing.md)) |

`/internal/*` paths are kept off-ingress by `InternalAccessFilter` (path prefix +
constant-time token check) and K8s NetworkPolicy — not
reachable directly from outside.

### 2.1 Handshake on `/brain/{tenant}/ws`

Identical to [websocket-protocol](websocket-protocol.md) §2: JWT in the
`Authorization: Bearer …` header (or `?token=…` as a query fallback for
browsers), `X-Vancetope-Profile`, `X-Vancetope-Client-Version`, optionally
`X-Vancetope-Client-Name`. The JWT is validated by the `BrainAccessFilter`,
`VanceHandshakeInterceptor` builds the `ConnectionContext`.

### 2.2 Handshake on `/internal/{tenant}/ws/chat`

In addition to the shared secret header (`X-Vancetope-Internal-Token`) the
face pod carries the tunneled identity in dedicated headers:

| Header | Required | Description |
|---|---|---|
| `X-Vancetope-Internal-Token` | ✓ | Cluster-internal shared secret (constant-time comparison) |
| `X-Vancetope-Forwarded-User-Id` | ✓ | UserId of the original caller (the face pod has validated it via JWT) |
| `X-Vancetope-Forwarded-Tenant-Id` | ✓ | Must match the `{tenant}` in the URL path — defense in depth |
| `X-Vancetope-Forwarded-Display-Name` | no | Fallback to `forwarded-user-id` if empty |
| `X-Vancetope-Forwarded-Client-Ip` | no | Original client IP, for audit; fallback to the face pod IP |
| `X-Vancetope-Profile`, `X-Vancetope-Client-Version`, `X-Vancetope-Client-Name` | as external | Passed on 1:1 |

The home pod handler is identical to the external user WS handler — it sees
a regular user connection, only that the identity comes not from the JWT, but
from the forwarded headers.

## 3. Envelope format

Every frame on `/brain/{tenant}/ws` is a `LiveEnvelope`:

```json
{
  "channel": "session",
  "sessionId": "sess_…",
  "payload": { "type": "...", "data": { ... } }
}
```

| Field | Required | Description |
|---|---|---|
| `channel` | ✓ | Channel router. In v1 only `"session"` active |
| `sessionId` | for `channel="session"`: after the first bind | Bound session ID (also face pod routing). On `session-create`/`session-resume`/`session-bootstrap` it may be empty on the first outgoing frame |
| `payload` | ✓ | Channel-specific. For `session`: a [WebSocketEnvelope](websocket-protocol.md) (`{id, type, data, replyTo}`) |

Frame routing at the face pod depends on the `payload.type` (see §5).

### 3.1 Channel inventory

| Channel | Status | Intended for |
|---|---|---|
| `session` | v1 in production | Chat stream, session lifecycle, process lifecycle |
| `documents` | v1 in production | Presence + live push on document writes. Detail spec: [`documents-channel.md`](documents-channel.md) |
| `pointers` | v1 in production | Ephemeral live cursors per document path (pure fan-out, no state). Detail spec: `pointers-channel.md` |
| `signals` | v1 in production | Generic ephemeral per-doc signal channel (fan-out, no state/persistence); one frame `SignalFrame{path,signal,data}` with a `signal` discriminator. First consumer: `compose-run` status. Detail spec: [`signals-channel.md`](signals-channel.md) |
| `notify` | reserved | User-bound notification push, across sessions |
| `progress` | reserved | `PROCESS_PROGRESS` side channel per process |
| `control` | reserved | Keepalive, auth refresh, capability handshake, editor registration |

Reserved channels are rejected by the server with `400 Channel not supported`
— they are documented here so that clients do not send them by accident
and the future extension needs no format migration.

## 4. Identity hierarchy

```
userId         — JWT identity (sub claim)
  └── editorId — write/subscribe capability handle
        └── sessionId — attached conversation
```

| Concept | Where maintained | Lifecycle |
|---|---|---|
| `userId` | JWT claim | Constant for the lifetime of the connection |
| `editorId` | Client connection or brain thread, server-assigned (UUID) | Implicit at WS open for user connections, explicit `editor_register` for brain-internal (`engine`/`script`/`autonomous`/`system`) — see [planning/archive/live-ws.md] for the planned v2 form. **In v1 `editorId` de facto coincides with the WS lifecycle.** |
| `sessionId` | Server-persistent (`SessionDocument`), Mongo | Lives independently of connections, survives disconnect/reconnect. Exactly **one** attached client at a time (exclusive lock via `SessionService.bind`) |

## 5. Session channel behavior

### 5.1 Frame format

`payload` is a regular `WebSocketEnvelope` with all message types from
[websocket-protocol §6](websocket-protocol.md) — `session-create`,
`session-resume`, `session-unbind`, `session-bootstrap`, `process-steer`,
`chat-message-appended`, `assistant-token`, `process-progress`, etc.

### 5.2 Session binding lifecycle

1. **Open WS** → no session bound, `sessionId` empty.
2. **The client sends `session-resume` / `session-bootstrap` / `session-create`** →
   the server binds the session in `SessionService` + `SessionConnectionRegistry`.
3. **The reply carries `sessionId`** → the client remembers it and sets it in
   subsequent live envelope frames as a routing hint.
4. **Frame with `payload.type=session-unbind`** → the server unbinds, the client
   resets its cached `sessionId`. The WS stays open.
5. **Disconnect** → the server unbinds automatically after a heartbeat miss; a
   new connection can reattach via `session-resume`.

### 5.2a Reconnect in the middle of a running turn

A turn survives the connection that started it — the "busy" state
of a client does not: both reconstruct it from the turn pings
(`ENGINE_TURN_START`/`ENGINE_TURN_END`), and after the reconnect they see only
the `_END` whose `_START` was lost in the dead connection. The
`process-steer` ack has been persist-bound since the active message queue and
returns within milliseconds — it no longer bridges a turn
(`planning/archive/active-message-queue.md` §2). The engine keeps working and
its answers arrive while the surface shows "idle" — that
reads as if the agent acted on its own.

The answer is therefore in the `session-resume` reply: **`activeProcesses`**
(`[{processId, name}]`) names the processes that are currently in the middle of a turn
(`RUNNING`/`INIT`; empty if the session is quiet). Both address forms, because
the two readers correlate differently — against the `processId` of the
progress pings (foot) or against the `chatProcessName` (web).

Why the reply and not a separate query: it travels over the **same
connection as the progress pings**, so a turn that ends right afterwards reports
with an `ENGINE_TURN_END` that provably arrives *after* it. A
separate "which processes are running" request does not have this order and can
leave behind a spinner that nothing ever closes.

### 5.2b Plan/todo state on (re)connect

The plan state is bound to the connection — a freshly bound
connection has not seen the current plan. The server provides it with the
persisted plan state per open (= not CLOSED) process of the session
with **one value per process** (`ProcessPlanState`: mode + todos;
`PlanStateInitialPusher.collectPlanStates`) — via **two carriers**:

- **Reply carrier** (web UI): `planStates` in the `session-resume` and
  `session-bootstrap` reply, directly next to `activeProcesses`. The reply is
  the right carrier, because it arrives together with the chat process pointer in **one**
  round trip: a freshly bound client cannot yet correlate pushed
  `todos-updated` frames — the web UI filter on the
  chat process takes effect only after the bind is completed (§5.2a
  rationale, verbatim).
- **Frame carrier** (foot): `process-mode-changed` (if `mode ≠ NORMAL`;
  Arthur/Eddie plan mode) and `todos-updated` (if todos are present),
  pushed to the new connection — foot correlates by process name alone,
  without a filter race.

The web UI discards the frames (the filter does not yet apply) and restores
from the reply: the store catches `planStates` (the same pattern as
`chatTurnActiveOnResume`), the chat editor applies them as soon as **both**
are present — pointer and captured state; whichever arrives later wins.
From then on the live frames take over.

Deliberately **no** engine callback: the plan is a persisted projection
(`ThinkProcessDocument.mode/todos`), reading needs no engine lane,
no waking up, no side effects. CLOSED processes are skipped
(their todos are a historical record; a restore would render a box
that never changes again). Known remainder: `plan-proposed` (summary +
planVersion) is not persisted — after a reconnect the web UI shows the
proposed plan steps, but not the "awaiting approval" banner.

When the box closes (empty projection or mode → `NORMAL`), the web UI renders
once a **local `SYSTEM` chat message** with the last box content
(marker as in the box) — this allows engines to empty the projection at the
end of the process without the info disappearing with the box. Local and
unpersisted: the box is a projection, no message; where the content
matters in the long run, it already stands in the transcript (Benjy's final report
carries the item list). Details: `readme/plan-state-restore.md`.

### 5.3 Client session switch

A switch from session A → B on the same connection occurs through
`session-unbind` (for A) followed by `session-resume` (for B). Same session
is a no-op. The web UI implements this in the `wsConnectionStore` with a
10-second grace timer (a user pause between editor switches within
a page does **not** lead to an immediate unbind).

## 7. Lifecycle behavior

### 7.1 Server-side

- WS close → `SessionLifecycleService.onDisconnect` runs the per-session
  disconnect policy (suspend / close / nothing — see [session-lifecycle](session-lifecycle.md)).
- No server-side reconnect tracking; the next connection with
  `session-resume` reactivates the session if it still exists.

### 7.1a The read thread belongs to no handler

A servlet container reads **one connection on one thread**: the next
frame is read only when the handler of the previous one returns. Whatever a
handler waits for stops *the whole connection* — not just the one
request. This is not a question of latency, but of liveness: the browser's PONGs
are in the queue too, and the eviction sweep (§7.1) considers a merely busy
connection dead after two missed pings.

Measured: a `process-pause` waited 70 s on an engine lane in which a
model call was running. During this time no PONG got through, the sweep closed the
socket, and the message the user had typed in the meantime was still
unread in the socket buffer when it was discarded — from outside this read as
"the connection died and ate my input".

Therefore two rules that belong together:

1. **Frame work does not run on the read thread.** `LiveWebSocketHandler`
   and `VanceWebSocketHandler` hand every text frame to the
   `WsInboundExecutor` and return. The executor is **serial per
   connection** (a `session-resume` must bind before the `process-steer`
   behind it is dispatched) and **parallel across connections**. The queue is
   bounded (`vance.ws.inboundQueueLimit`, default 256); beyond that it closes with
   `1013 Service Overload` instead of silently discarding — a
   vanished frame is invisible to the client, a closed socket
   triggers its reconnect. PONGs continue to run directly on the read thread
   and are never queued.
2. **A handler still does not wait on an engine lane.** Rule 1 saves
   the connection, not the latency: a slow handler still delays
   the frames of *its* connection. Whoever triggers a lane submits and returns
   (`LaneScheduler`); where a cascade really needs the result, the waiting
   is capped. Concretely for pause see
   [think-engines](think-engines.md) — the halt flag takes effect immediately, the
   `PAUSED` status change lands on the lane, and nobody waits for it.

### 7.2 Client-side (web UI reference)

- **One connection per browser tab.** Held by the `wsConnectionStore` in
  `@vance/vance-face/src/ws/`. Editor components (chat, Cortex, later
  documents) bind / unbind sessions, but **do not open / close
  the socket**.
- Reconnect loop: exponential backoff (1s → 2s → 4s → … cap 30s), max 8
  attempts → manual retry button in the `<ReconnectOverlay>`.
- Browser resume (iPad wake, tab switch back, network `online`) →
  immediate reconnect attempt, backoff reset.
- After a successful reconnect: auto-`session-resume` of the last wanted
  session, so that the running chat continues without a UI reset.

### 7.3 Client-side (foot)

`vance-foot/ConnectionService` + `vance-api/VanceWebSocketClient` do
functionally the same, without resume/multi-editor complications: one WS,
one session, an explicit `/connect` command on a connection problem.

## 8. Wire examples

### 8.1 Initial connect + session create

Client → server:
```json
{ "channel": "session", "payload": {
  "id": "req_1",
  "type": "session-create",
  "data": { "projectId": "demo" }
}}
```

Server → client:
```json
{ "channel": "session", "payload": {
  "replyTo": "req_1",
  "type": "session-create",
  "data": { "sessionId": "sess_abc123", "projectId": "demo" }
}}
```

The client remembers `sess_abc123` as the active sessionId.

### 8.2 Subsequent user input

```json
{ "channel": "session", "sessionId": "sess_abc123", "payload": {
  "id": "req_2",
  "type": "process-steer",
  "data": { "content": "hello", "role": "USER" }
}}
```

The face pod routes via the tunnel to the home pod of `sess_abc123`'s project if needed.

### 8.3 Server-initiated notification (token stream)

```json
{ "channel": "session", "sessionId": "sess_abc123", "payload": {
  "type": "assistant-token",
  "data": { "delta": "h" }
}}
```

(Note: `WebSocketSender` wraps the envelope automatically in a
`LiveEnvelope` if the WS session is marked with `ATTR_LIVE_PROTOCOL`
— see `repos/vance/server/vance-brain/src/main/java/de/mhus/vance/brain/ws/WebSocketSender.java`.)

### 8.4 Unbind

```json
{ "channel": "session", "sessionId": "sess_abc123", "payload": {
  "type": "session-unbind"
}}
```

The client may then set the cached sessionId to `null`.

## 9. What is NOT in v1

Deliberately left out, so that the foundation refactor stays small and the
protocol learns from practice before channels are hardened:

- **`notify` channel** as a user-bound push. Today NOTIFY is still
  session-scoped; a cross-session notify would need this channel.
- **`progress` channel** as a lane of its own for `PROCESS_PROGRESS` — currently
  as a push frame in the `session` channel.
- **`control` channel** for keepalive/auth refresh/capabilities.
- **CRDT for simultaneous multi-user editing** on `documents` —
  deliberately not implemented. Since v1 the `documents` channel brings
  presence + live push + 3-way merge of the Cortex editor buffers (see
  [`documents-channel.md`](documents-channel.md)), but Vancetope remains a
  think tool and not Google Docs. Since v1 the `pointers` channel adds
  ephemeral live cursors for spatial surfaces (canvas) — that is pure
  awareness (who points where), **no** edit sync and no CRDT.
- **SharedWorker / multi-tab connection sharing** in the browser. Today one
  WS per tab.

## 10. Code anchors

| Concept | File |
|---|---|
| Envelope DTO | `vance-api/.../ws/LiveEnvelope.java` |
| User handler (multi-channel demux) | `vance-brain/.../ws/LiveWebSocketHandler.java` |
| Inner chat handler (per-type dispatch) | `vance-brain/.../ws/VanceWebSocketHandler.java` |
| Inbound execution (serial per connection, off read thread) | `vance-brain/.../ws/WsInboundExecutor.java` + `OrderedWsInboundExecutor.java` |
| Keep-alive + stale eviction | `vance-brain/.../ws/WebSocketKeepAliveService.java` |
| Cross-pod lookup | `vance-brain/.../ws/live/HomePodLookupService.java` |
| Tunnel client | `vance-brain/.../ws/live/LiveChatTunnel.java` |
| Tunnel pool | `vance-brain/.../ws/live/LiveChatTunnelRegistry.java` |
| Internal endpoint handshake | `vance-brain/.../ws/InternalChatHandshakeInterceptor.java` |
| Auto wrap on send | `vance-brain/.../ws/WebSocketSender.java` (`ATTR_LIVE_PROTOCOL`) |
| Property surface | `vance-brain/.../ws/VanceBrainProperties.Paths` (`external`, `internalChat`) |
| Browser connection manager | `@vance/vance-face/src/ws/wsConnectionStore.ts` |
| Reconnect overlay | `@vance/vance-face/src/ws/ReconnectOverlay.vue` |
| Web wire wrapper | `@vance/shared/src/ws/brainWebSocket.ts` |
| Foot wire wrapper | `vance-api/.../ws/client/VanceWebSocketClient.java` |
