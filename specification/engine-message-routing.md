# Vancetope — Engine Message Routing

> How engines communicate with one another and with clients: via **working WebSockets** with Mongo-based persistence for at-least-once guarantees. Unifies client→engine and engine→engine into one pattern.
>
> See also: [execution-and-persistence](execution-and-persistence.md) | [eddie-engine](eddie-engine.md) | [arthur-engine](arthur-engine.md) | [user-progress-channel](user-progress-channel.md)

---

## 1. Purpose

Sessions and think processes run on the brain process. Eddie runs in the user-project home and controls worker engines.

Both cases need the same mechanism: a **working WS** to the brain process, with reliable message persistence for frames lost on the way. This spec defines the pattern.

Today's `ThinkProcessDocument.pendingMessages` embedded inbox plus `ParentNotificationListener` mirror mechanics is replaced by a central `EngineMessageDocument` collection and direct WS push.

---

## 2. Topology overview

A **working WS** is a WS connection that is bound to a concrete session in the connect handshake. The brain process handles the session locally:

```
Client/Eddie ──────► Brain ──► Process (Arthur, etc.)
```

### 2.1 Asymmetry client vs. engine

| Aspect | Client → process | Engine → process |
|---|---|---|
| Entry | Web UI / Foot CLI | Directly to the brain endpoint |
| Auth | User JWT | User JWT (pass-through) |

Engines connect directly to the brain process, without a tunnel hop.

---

## 3. EngineMessageDocument

A central MongoDB collection that persists every message's complete lifecycle — from sender insert to lane processing.

```java
@Document(collection = "engineMessages")
@CompoundIndex(name = "outbox_replay", def = "{senderProcessId: 1, deliveredAt: 1}")
@CompoundIndex(name = "inbox_drain",   def = "{targetProcessId: 1, drainedAt: 1}")
@Indexed(name = "ttl_drained", expireAfterSeconds = 86400)  // on drainedAt
public class EngineMessageDocument {
    @Id String messageId;          // ULID/UUID, assigned by the sender

    String senderProcessId;
    String targetProcessId;
    EngineMessageType type;        // USER_CHAT_INPUT | PROCESS_EVENT | PROGRESS | CHAT_RESPONSE | …
    String payload;                // JSON; concrete schema per type

    Instant createdAt;             // sender insert
    @Nullable Instant deliveredAt; // receiver persists (= in inbox)
    @Nullable Instant drainedAt;   // lane processed
}
```

**Lifecycle fields as state:**

| State | Condition | Meaning |
|---|---|---|
| Outboxed | `deliveredAt == null` | Persisted at the sender, not yet delivered |
| Inboxed | `deliveredAt != null AND drainedAt == null` | Arrived at the receiver, waiting for the lane |
| Drained | `drainedAt != null` | Processed, waiting for TTL cleanup |

**TTL** on `drainedAt`: default `86400s` (24h), configurable via `vance.engine.routing.message-ttl`. An audit window for debugging; after expiry the Mongo TTL reaper removes the entries.

---

## 4. Working WS lifecycle (client side)

### 4.1 Connect + bind in the handshake

The client opens the WS and sends in the handshake:

```json
{
  "type": "session-bind",
  "sessionId": "<uuid>",        // on resume
  "projectId": "<uuid>",        // on create (alternatively)
  "userToken": "<JWT>",
  "profile": "foot"             // optional, default "web" (see §4.1.1)
}
```

The brain process executes:
1. Validate the JWT, identify the user.
2. If `sessionId`: load the session, check permission.
3. If `projectId` (session create): check permission, load the project; trigger the project-side bootstrap flow synchronously if it has not yet happened.
4. `profile` is noted on the session lane and consulted by the tool resolver (see §4.1.1).

On resolve errors (project not claimed, JWT invalid, permission denied): reject frame and close.

### 4.1.1 Connection profile

The `profile` field signals the kind of connecting actor and controls both tool-side filters and feature availability (e.g. mediation). Canonical values are defined as constants in `Profiles`; the value is typed as an open string so that tenants can add their own profiles (`ci-bot`, `kiosk`, …).

| Profile | Who | Context |
|---|---|---|
| `foot` | Terminal client `vance-foot` (Java CLI) — slash commands + local tools + workspace | Full-fledged desktop actor. |
| `web` (wire default) | Browser UI `@vance/vance-face` (Vue 3) — slash commands, but no local FS access | Most restrictive canonical variant; wire default if `?profile=` is omitted. |
| `mobile` | React Native app `@vance/vance-fingers` (voice-first) | Voice output + voice input, restricted UI. |
| `eddie` | Eddie as an outgoing client to Arthur (see §5.1) | Hub engine, indirect path — no direct routing to the user's machine. |
| `daemon` | Headless `vance-foot -d` (future) — tool provider without a chat frontend | Reserved. |

#### Capability mapping

Per profile there is a capability bundle that combines tool filters and feature gating. Resolution via `ProfileCapabilities profile.capabilities()`:

| Capability | `foot` | `web` | `mobile` | `eddie` |
|---|---|---|---|---|
| `clientToolsEnabled` | yes (local FS, exec, JS) | no (the browser has no local FS) | yes (RN's own tool sphere) | **no** (routing ambiguity, see [eddie-engine §8.4](eddie-engine.md)) |
| `canMediate` | **yes** (`/hub` slash command as the way back, see §4.1.2 + [eddie-engine §8.5](eddie-engine.md)) | **yes** (slash commands + UI button) | **no** (voice-only — no trigger for the way back) | n/a (Eddie is not the recipient of a mediation) |
| `forwardingTagsExpected` | no | no | no | yes (`forwardedBy` tag on side-channel frames, see [eddie-engine §7.3](eddie-engine.md)) |

**Tool filter mechanism**: `Tool.allowedForProfile()` returns the allowed profile set per tool; an empty set = unrestricted. Client tools (`vance-foot/tools/`) override the default to `Set.of(Profiles.FOOT, Profiles.MOBILE)`. `ContextToolsApi.classify(..., profile)` trims the tool set accordingly before the LLM call. Engine-driven features (e.g. mediation) check the respective capability directly before action execution.

**Profile extensibility** is explicitly provided for: conceivable later are `system` (service account engine), `peer` (cross-tenant hub), etc. The capability mapping is maintained centrally in the `ProfileRegistry`; unknown profiles fall back to the `default` capability bundle (very restrictive).

### 4.1.2 Session switch (server-driven WS switch)

When an engine (typically: Eddie's `MEDIATE` action, see [eddie-engine §8.5](eddie-engine.md)) wants to redirect the client to another session, the server pushes a `switch-to` notification:

```json
{
  "type": "switch-to",
  "data": {
    "targetSessionId": "sess_…",
    "targetProjectId": "climate-traffic",
    "targetProcessName": "arthur",
    "voiceAnnouncement": "I'm connecting you directly with Arthur now."
  }
}
```

**Client behavior**: close the WS instance, open a new WS (same URL, same auth), `session-resume` on `targetSessionId`. Remember the old `sessionId` (local back stack — single-level in v1, multi-level in v2).

**Switch-back** runs in three variants, all triggered client-locally:

- **Foot/web slash command `/hub`** — the client executes close + reopen + session-resume to the remembered previous sessionId. **No server round trip**, no special server logic. From the server's point of view a completely normal WS re-binding.
- **Web UI button** ("Back to hub" during an active switch) — identical to the slash command.
- **Mobile (`profile=mobile`)**: not available — `canMediate=false`, no switch initiation, so nothing to end either.

In v2 the server can push a `switch-back` frame (e.g. auto-return on worker termination); the client treats it symmetrically.

**No server state persistence**: the back stack lives solely in the client. A brain restart is thereby a no-op for session switch state.

### 4.2 Unbind / rebind

Via the control frame `session-unbind` the client releases the session binding without tearing down the WS. `session-bind <other-session>` binds the WS to another session. Per WS there are **0 or 1** active session bindings.

---

## 5. Engine-as-client (Eddie → Arthur)

### 5.1 Mechanics

An engine that wants to talk to a process in a **different** project opens a **working WS of its own** to the target session. Eddie is the main consumer; the pattern is generally for cross-project engine communication.

```
Eddie (user-project home)
    │
    │ WS connect to Brain
    │   Headers: Authorization: Bearer <User-JWT>
    │   Payload: { type: "engine-bind", sessionId: <worker-session>, profile: "eddie" }
    ▼
Arthur chat process (worker-project home)
```

### 5.2 Auth

- **User JWT pass-through** — Eddie passes on the token of her user. The permission system stays user-based; Arthur sees "user X is talking to me" (via Eddie as an intermediary).
- Permission check: the user must have write permission in the worker project. Eddie acts exclusively on behalf of her user.

### 5.3 Stateful connection pool

Eddie holds **one** persistent working WS per active worker project (long-lived, with heartbeat). Comparable with MCP SSE connections:

- The connection is established at the first WS need to the project (e.g. the first `project_chat_send` or similar tool call).
- Stays open as long as Eddie has an active conversation with the worker.
- On inactivity (configurable, e.g. 1h) auto-close with persistence of the worker session ID in Eddie's engine state, so that reconnect is possible later.
- Reconnect on demand: open the WS again, same bind.

Eddie thus has two connection worlds:
- **User WS** (incoming, one per user session) — the human talks to Eddie
- **Working WS pool** (outgoing, n of them) — Eddie talks to her workers

### 5.4 Initial project bootstrap

`project_create` is a **project management tool**, **not** a spawn tool for engines:

1. Eddie calls `project_create` (tool) → ProjectManagerService creates the project.
2. The bootstrap flow creates session + standard chat process (Arthur) — as for every project.
3. `project_create` blocks synchronously until the bootstrap is done.
4. Eddie opens a working WS to the target session.

There is **no** dedicated Eddie tool that would spawn Arthur — the system does this automatically at project bootstrap.

---

## 6. Message type routing in Eddie

When Eddie receives a message from a worker on the working WS, she classifies it by type:

| Type | Handling in Eddie |
|---|---|
| `PROCESS_EVENT` (DONE / BLOCKED / FAILED) | To Eddie's own lane (inbox drain) as an engine-internal event — Eddie reacts to it in her next turn |
| `PROGRESS` (live status, tool call hints, phase updates) | **1:1 on to the user WS** — the user watches live what Arthur is doing |
| `CHAT_RESPONSE` (Arthur answers Eddie's question) | Eddie processes herself, integrates into her answer to the user |
| `INBOX_ITEM` (approval request or similar) | Eddie decides — answer herself or escalate to the user |

The exact type taxonomy is determined in interplay with the existing message structures from [user-progress-channel](user-progress-channel.md) and [user-interaction](user-interaction.md).

---

## 7. Ack protocol and at-least-once

### 7.1 Ack on persist

The receiver acks **as soon as** the message is persisted in its inbox queue (`deliveredAt = now`). **Not** only after lane processing — that would block the sender for a long time. Replies (e.g. `PROCESS_EVENT(DONE)`) come back as separate messages with their own ack cycle.

### 7.2 Receiver-side dedup

The receiver uses `messageId` as the idempotency key. Pseudo-logic on receipt:

```java
EngineMessageDocument existing = engineMessageRepo.findById(messageId);
if (existing == null) {
    // first contact: insert
    engineMessageRepo.insert(new EngineMessageDocument(messageId, ..., deliveredAt = now));
} else if (existing.deliveredAt == null) {
    // was in an old outbox of the sender, only arrives now
    engineMessageRepo.updateDeliveredAt(messageId, now);
}
// else: already delivered (or already drained) — nothing to do
ack(messageId);  // always ack — idempotent
```

This guarantees at-least-once; lane processing does **not** have to care about idempotency.

### 7.3 Heartbeat / liveness

A WS ping-pong frame (default every 30s, `vance.engine.routing.heartbeat-interval`) detects dead connections faster than the TCP timeout. On heartbeat miss > 2 intervals: WS close + sender replay (see §8.1).

---

## 8. Pod crash recovery

At brain boot an `EngineMessageReplayer` pass runs.

### 8.1 Outbox replay (for reclaimed sender processes)

Query: `senderProcessId IN (myProcesses) AND deliveredAt = null`

For each entry: open a working WS to the receiver home pod, push the message again. Receiver-side dedup (§7.2) prevents double processing.

### 8.2 Inbox drain (for reclaimed receiver processes)

Query: `targetProcessId IN (myProcesses) AND deliveredAt != null AND drainedAt = null`

These messages have arrived but are not yet processed. The lane scheduler enqueues them for the respective processes, the lane drains sequentially.

### 8.3 Idle cleanup

The TTL index on `drainedAt` (§3) removes processed messages automatically after 24h. No explicit cleanup job needed.

---

## 9. Relation to other specs

- [execution-and-persistence §3.1](execution-and-persistence.md) — this spec concretizes the WS mechanics.
- [eddie-engine](eddie-engine.md) — refactor target: today's `project_chat_send` mechanics (Mongo push into `pendingMessages`) and `ParentNotificationListener` mirroring are replaced by working WS + EngineMessage. The cross-project `parentProcessId` chaining is dropped (Eddie is a client to Arthur, not a parent).
- [arthur-engine](arthur-engine.md) — Arthur is server-side in the working-WS pattern; `pendingMessages.drainPending()` reads from the EngineMessage collection instead of the embedded array.
- [user-progress-channel](user-progress-channel.md) — defines the `PROGRESS` message variant that Eddie passes through to the user WS (§6).
- [recipes](recipes.md) — worker bootstrap (the project's standard chat process) is controlled by the project's recipe.

---

## 10. Open points

- **Auto-reconnect backoff policy** for engine-as-client: exponential with cap, connection pool limits.
- **Bootstrap wait time on `project_create`**: timeout behavior if the home pod does not complete the bootstrap in a reasonable time.
- **`EngineMessage.payload` schema**: versioning, forward compatibility for new message types — presumably typed JSON with `@JsonTypeInfo`.
- **Multi-reader on a working WS**: can more than one sender (e.g. two Eddies) connect to the same worker at the same time? v1 presumably no; multi-sender steering is a feature for later.
- **Heartbeat and reconnect intervals**: set initial values empirically with the first implementation.
- **Cross-project sub-process pattern**: whether Marvin/Vogon sub-processes should also be able to go cross-project (today embedded). The WS mechanism scales to that, but it is no v1 goal.
