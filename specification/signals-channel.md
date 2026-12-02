# Signals Channel — Generic Ephemeral Per-Document Signals

> Live-WS channel `signals`: subscribe per document path and receive **ephemeral,
> document-related signals**. **Pure fan-out** — no persistent
> state, no history, best-effort, **no DB write**. One generic frame
> `SignalFrame{path, signal, data}`: `signal` discriminates the kind, `data`
> carries the payload.
>
> Status: v1 in production.
>
> See also [`live-ws.md`](live-ws.md) (envelope frame, channel inventory) and
> `pointers-channel.md` (the same roster-free fan-out
> pattern). History: `planning/agent-compose-run.md` §5.

## 1. Purpose

A channel for **fleeting signals that belong to a document** and should go to its
current viewers — without touching the document state. The prime example: "a compose run is currently running on this page". Such
transient signals belong **not** in a document write (which costs a
Redis publish even without viewers, is an archive-version candidate and collides
with an open unsaved editor buffer) and **not** in presence
(which answers "who is looking", not "what is happening").

The channel is deliberately **generic**: new signal kinds (e.g. a future
`compose-kill`/`run-kill`) ride along on the same `signal` discriminator,
without new wire types. "pointers" is the high-frequency cursor channel; `signals`
is the low-frequency event channel.

## 2. Wire format

Every frame sits in a [`LiveEnvelope`](live-ws.md#3-envelope-format) with
`channel: "signals"`:

```json
{ "channel": "signals",
  "payload": { "type": "signal",
               "data": { "path": "notes/build.compose.yaml",
                         "signal": "compose-run",
                         "data": { "runId": "cr-1a2b", "status": "running",
                                   "workspace": "build" } } } }
```

| Type (`type`) | Direction | Payload |
|---|---|---|
| `subscribe` | C → S | `{ path }` |
| `unsubscribe` | C → S | `{ path }` |
| `unsubscribe-all` | C → S | empty |
| `signal` | S → C | `SignalFrame` = `{ path, signal, data? }` |

- **`signal`** — string discriminator of the signal kind (`"compose-run"`, …).
- **`data`** — optional, typed extra map (`Map<String, Object>`); the server
  passes it through 1:1 without reading it. The semantics are set by the respective
  consumer (see §5).
- **Server-originated.** Unlike `pointers` there is (in v1) **no** inbound
  `signal` type: the client only subscribes in order to receive; signals are produced by the
  brain. A future client→server signal (a real run-kill) would add an inbound `signal` case in the channel handler.
- **No self-filter needed** — the producer is the server, not a client
  connection.

## 3. Server architecture

Mirrored from `ws.pointers`, but without rate cap/leave:

| Class | Responsibility |
|---|---|
| `SignalChannelHandler` | Frame demux (`subscribe`/`unsubscribe`/`unsubscribe-all`), subscribe cap (100/connection) |
| `SignalBroadcaster` | Per-path subscriber set (RAM), `broadcast(tenantId, SignalFrame)` → local fan-out + Redis publish, **tenant-scoped** |

The only server-side state is the per-connection subscription set in
RAM (fan-out addressing + cleanup on disconnect). A broadcast to a path
**without local subscribers is a no-op** — a producer pays nothing if
nobody is watching.

**Tenant scoping:** paths can collide across tenants; the fan-out delivers
only to subscribers whose `ConnectionContext` tenant matches the signal tenant
(stricter than `pointers`, because signals carry run IDs).

## 4. Client architecture

In the `wsConnectionStore` (`vance-face`): `subscribeSignals(path)` /
`unsubscribeSignals(path)` + `onSignal(path, handler)` — per-path callbacks,
reconnect resubscribe (desired set) as with `pointers`. A `signal` frame is
dispatched by `data.path` to the registered handlers.


## 5a. Consumer: project and runner status

The path `_status` is not a document path, but the status feed of the tenant
(one subscription carries all projects). Pure information for the user.

| `signal` | `data` | when |
|---|---|---|
| `project-state` | `{ project, liveState, expiresAtMs }` | claim, takeover, state change (`STARTING`/`RUNNING`/`STOPPING`), release (`STOPPED`), lease renewal |
| `runner-state` | `{ runnerId, phase, restarts, lastSeenAtMs, observedAtMs, expiresAtMs }` | every pass of the cloud controller (Anus) |

- The **initial state** is delivered by the project list (`GET /brain/{tenant}/projects`, WS
  `project.list`), not by the channel: `ProjectSummary.liveState`, `liveExpiresAtMs`,
  `runner`. The source is Redis (`vance:{tenant}:live:project:{name}` and
  `…:live:runner:{runnerId}`, each with TTL); **if the entry is missing, the
  state is `UNKNOWN`** (not `STOPPED`).
- **Expiry:** an entry is valid until `expiresAtMs`. After that the client shows
  `UNKNOWN`, without waiting for an event. The brain renews the project
  entries with the lease, the controller the runner entries with every pass.
- **Runner assignment** via `runnerId` (project binding before tenant binding,
  `RunnerBindingService`). The brain reads no data of the runner; the runner
  writes key and event.
- **Rights:** `project-state` frames reach only subscribers with READ on the
  project (`SignalBroadcaster.restrictAudience`, per path); `runner-state`
  carries no project names.
- Details and decisions: `planning/project-runner-status.md`.

## 6. Not in scope (deliberately)

- **Persistence / history / replay** of signals — fire-and-forget.
- **Reliable delivery / buffering.**
- **Roster / presence** — "who is looking" is the business of the `documents` channel.
- **Result/state transport** — signals are triggers/status, not payload
  channels; real state flows via REST/document.
- **Client→server signals** (v1) — only subscribe + server push; inbound comes
  when a consumer (run-kill) needs it.

## 7. Code anchors

| Aspect | File |
|---|---|
| Channel handler | `vance-brain/.../ws/signals/SignalChannelHandler.java` |
| Broadcaster + state | `vance-brain/.../ws/signals/SignalBroadcaster.java` |
| Channel demux (routing) | `vance-brain/.../ws/LiveWebSocketHandler.java` (`signals` case + unsubscribe-on-close) |
| Wire DTOs | `vance-api/.../ws/SignalFrame.java`, `SignalSubscribeRequest.java` |
| MessageType | `vance-api/.../ws/MessageType.java` (`SIGNAL*` constants) |
| Status feed `_status` | `vance-brain/.../project/ProjectLiveService.java`, storage `vance-shared/.../livestate/LiveStateStore.java` |
| Client wiring | `vance-face/src/ws/wsConnectionStore.ts` (signals section) |
| Tests | `vance-brain/.../ws/signals/SignalBroadcasterTest.java` |
