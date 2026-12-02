# Vancetope — WebSocket Protocol

> Chat frame wire format (`WebSocketEnvelope`) between local clients (CLI, desktop, mobile) and the Vancetope brain. **This document describes only the inner frame** — the outer multi-channel envelope, the endpoint topology and cross-pod routing live in [live-ws](live-ws.md). Frames as described here are the `payload` field of the `LiveEnvelope` with `channel="session"`.
> See also: [live-ws](live-ws.md) (multi-channel wrapper, endpoints, cross-pod tunnel), [architecture-scopes-clients](architecture-scopes-clients.md) (sessions, client model), [client-protocol-extensibility](client-protocol-extensibility.md) (external clients, robot, MCP), [java-cli-module-structure](java-cli-module-structure.md) §2.1 (where the message classes live), identity-credentials (accounts, OAuth2 → JWT).
> Status: v1 in production (the live-WS refactor of 06/2026 wraps the format described here in the `LiveEnvelope.session` channel — the inner frame stays unchanged).

---

## 1. Basics

### Connection

- Transport: WebSocket (text frames, JSON payload)
- Default URL: `ws://host:port/brain/{tenant}/ws` or `wss://...` in production. The tenant is in the path so that the AccessFilter can cross-check path tenant against JWT tenant.
- Encoding: UTF-8
- Every frame on this endpoint is a [`LiveEnvelope`](live-ws.md) `{channel, sessionId, payload}`; everything described below in this document is the shape of the **`payload`** field for `channel="session"`.
- A WebSocket connection can be bound to at most one session; the binding happens explicitly via `session-create` / `session-resume` after the handshake (see [architecture-scopes-clients](architecture-scopes-clients.md) §2). A session has at most 1 active connection **per user** — with `SessionDocument.allowMultipleClients=true`, connections of different users coexist in the same roster (see [multi-user-sessions](multi-user-sessions.md)). The Mongo bind stays single-binding; secondary participants live only in the in-memory `SessionConnectionRegistry`.

### Naming convention

In contrast to the nimbus protocol, **spelled-out keys** are used. Performance is not critical here (personal think tool, two-digit number of connections); in return readability wins in logs, in generated TypeScript and in protocol debugging.

- **lowerCamelCase** for all field names
- English terms
- No abbreviations in the JSON keys (`type` instead of `t`, `data` instead of `d`)
- Time values are Unix millis (`long`), fields end in `Timestamp` or `At`
- IDs are strings with a typical prefix: `sess_...`, `usr_...`, `eng_...`, `proj_...`

### Envelope

Every message follows a uniform envelope:

```json
{
  "id": "string (optional)",
  "replyTo": "string (optional)",
  "type": "string (required)",
  "data": { ... }
}
```

| Field | Set by | Purpose |
|------|-----------|-------|
| `type` | Sender | Message type (see type catalog) |
| `data` | Sender | Payload, type-specific |
| `id` | Sender of a **request** | Request ID for correlation with the response. Unique per connection |
| `replyTo` | Sender of a **response** | Carries the `id` value of the original request |

**Rules:**

- A message with no expected reply may omit `id` (fire-and-forget, e.g. a status broadcast from the server)
- A response must set `replyTo`
- `id` and `replyTo` are not set on the same message at the same time (either request or response — not both)
- The combination of connection + `id` must be unique within a session

---

## 2. Authentication

Authentication happens **at the WebSocket handshake** via a **JWT** (JSON Web Token). There is **no** `login` message on the WebSocket — without a valid JWT the server rejects the HTTP upgrade request with HTTP 401, so a WebSocket connection is never established in the first place.

The client obtains the JWT through a separate OAuth2/password flow against the brain (REST, outside this protocol — see identity-credentials §2). The WebSocket only knows: "show the JWT or the door stays closed".

### Handshake request

On the HTTP upgrade the client sends the following headers:

```
GET /brain/acme/ws?profile=foot&name=mikes-laptop HTTP/1.1
Host: brain.local:9990
Upgrade: websocket
Connection: Upgrade
Authorization: Bearer eyJhbGciOiJIUzI1NiIsInR5cCI6IkpXVCJ9...
X-Vancetope-Profile: foot
X-Vancetope-Client-Version: 0.1.0
X-Vancetope-Client-Name: mikes-laptop
X-Vancetope-Client-Context: {"os":"macos","arch":"aarch64","shell":"/bin/sh","cwd":"/home/me/proj","sandboxEnabled":true,"timezone":"Europe/Berlin"}
Sec-WebSocket-Key: ...
Sec-WebSocket-Version: 13
```

| Header | Required | Description |
|--------|---------|-------------|
| `Authorization: Bearer <jwt>` | yes | Signed JWT, at least the `sub` and `exp` claims |
| `X-Vancetope-Profile` | no (default `web`) | Open string, shape `^[a-z][a-z0-9_-]{0,31}$` |
| `X-Vancetope-Client-Version` | yes | SemVer of the client, for compatibility checks |
| `X-Vancetope-Client-Name` | no | Optional client identifier (logs/UI) |
| `X-Vancetope-Client-Context` | no | JSON `ClientContext` (platform of the client) — see below |

Headers and query parameters are equivalent — browser clients cannot put custom headers on the WS upgrade and use `?profile=`, `?clientVersion=`, `?name=`, `?clientContext=` as a fallback.

**`X-Vancetope-Client-Context` — platform info for exec-capable clients.** CLI clients (`vance-foot`) put a JSON-serialized `de.mhus.vance.api.ws.ClientContext` (`os` / `arch` / `shell` / `cwd` / `sandboxEnabled` / `timezone`) on this header during the upgrade. The server parses it into the `ConnectionContext` (handshake-final, like the identity); a missing or broken value is ignored and **never** aborts the handshake. Purpose: engines use it to inject a dynamic `## Environment` system block for turns with a bound client connection, so that the LLM produces its `client_exec_run`/`client_file_*` calls in the right command dialect (POSIX `sh` vs. Windows `cmd.exe`) instead of assuming bash. **Ephemeral, not a setting** — the info is per connection, changes per start (cwd, sandbox toggle) and is absent in headless turns; the persistent `display.timezone` setting stays the source of truth for the date, the `timezone` field here is only carried along (unused in v1). Browsers cannot set the header — the desktop app (facelift) delivers the same context as a URL-encoded JSON query parameter `?clientContext=`, parsed identically on the server side (see [desktop-agent-tools](desktop-agent-tools.md) §7). A plain browser tab sends neither — it does not drive `client_exec_run`.

**Profile is an open string, not an enum.** The server checks only the shape. Identity is not validated — what happens with an unknown profile name is decided solely by the recipe resolver. The canonical values are maintained in `de.mhus.vance.api.ws.Profiles` as string constants; for the full form and extensibility see [client-protocol-extensibility](client-protocol-extensibility.md) §2.1a.

**Canonical values:**

| Value | Meaning | Local tools |
|------|-----------|--------------|
| `foot` | Java CLI (`vance-foot`, Picocli + JLine) | Full (shell, filesystem) |
| `desktop` | Facelift desktop app (Electron, "Vancetope") — loads the web UI in account WebViews and provides the Electron bridge | Only via the bridge + local approval: `client_file_*`/`client_exec_*` ([desktop-agent-tools](desktop-agent-tools.md)) |
| `web` | Browser UI (`@vance/vance-face`, chat editor) — wire default | None — web clients do not register `client-tool-*` |
| `mobile` | PWA / native app (later) | Limited |
| `daemon` | Reserved name for `vance-foot -d` headless mode (planned). Currently without special effect | — |

The web UI is a **restricted** WebSocket client: the **chat editor** connects via WS (live stream + steering), all other editors stay REST-only (see `web-ui.md` §3–§4). Web clients register **UI-state tools** via `client-tool-register` (`doc_get_selection`, `cortex_get_active_tab`, `cortex_open_file`, …) — the **file/exec families** (`client_file_*`, `client_exec_*`) come from a foot or from the desktop app ("Vancetope", via the Electron bridge) — never from a browser tab ([desktop-agent-tools](desktop-agent-tools.md)).

**`client-tool-register` replaces per `source` group.** A connection can carry several tool providers — the desktop app registers its agent tools (`source: "desktop"`) and the web UI its UI-state tools (`source: "chat"`) over the same socket. A repeated registration from the same editor therefore replaces only the `source` groups it declares; tools of other groups survive. Clients with a flat list without `source` (foot) keep the old behavior: their repeated registration replaces their group completely. A different editor replaces the whole session entry.

**The `client-tool-invoke` is answered by the owning provider.** A connection with several
providers (desktop app: agent tools + UI-state tools) answers each invoke **exactly once** — each
client tool service answers only the tools it registered itself and otherwise stays silent.
A tool without an answering owner runs into the invocation timeout of the `ClientToolSource`.

Which tool/manual/prompt set is attached to a conversation is decided by the **recipe profile block** ([recipes](recipes.md) §6a) — the profile is the discriminator for this block here.

### JWT claims

The server validates the signature and `exp` (expiry time). The following are read:

| Claim | Type | Required | Description |
|-------|-----|---------|-------------|
| `sub` | string | yes | User/account ID (`usr_...` or `acc_...`) |
| `exp` | number | yes | Expiry time (Unix seconds) |
| `iat` | number | no | Issued-at time |
| `iss` | string | no | Issuer; checked if configured on the server |
| `name` | string | no | Display name of the user |
| `tid` | string | no | Tenant ID (`tnt_...`). Ignored in v1; mandatory in v2+ |

The JWT carries **only** identity. Profile, client version and client name live in the handshake headers (or URL query), because they vary per connection and are not part of the identity. Session binding is no longer a handshake concern — it happens explicitly via `session-create` / `session-resume` on the open WebSocket connection.

### Handshake errors

The server aborts the upgrade with an HTTP status that is carried in the WebSocket handshake response:

| Status | Cause |
|--------|---------|
| **401 Unauthorized** | `Authorization` header missing, token signed invalidly, token expired, issuer mismatch |
| **400 Bad Request** | `X-Vancetope-Client-Version` missing; or `X-Vancetope-Profile` violates the shape pattern |
| **403 Forbidden** | JWT valid, but account locked or tenant not allowed |

The client recognizes the error situation by the HTTP status — no WebSocket connection is established in these cases.

### Server → client: `welcome`

First message the server sends after a successful handshake. The client must not send messages **before** it (except that `ping` frames are not answered by the server until `welcome` — but that is an edge case).

```json
{
  "type": "welcome",
  "data": {
    "userId": "usr_42",
    "displayName": "Wile",
    "tenantId": "tnt_default",
    "server": {
      "version": "0.1.0",
      "protocolVersion": 1,
      "pingInterval": 30,
      "capabilities": ["engines", "memory", "workflows"]
    }
  }
}
```

The connection starts **without** a bound session — before the client sends a session-requiring command it must bind a session via `session-create` or `session-resume`.

| Field | Type | Description |
|------|-----|-------------|
| `userId` | string | Internal user ID (from JWT `sub`) |
| `displayName` | string | Display name (from JWT `name` or account profile) |
| `tenantId` | string | Always `tnt_default` in v1, reserved for v2+ |
| `server.version` | string | SemVer of the brain |
| `server.protocolVersion` | int | Integer version of the wire protocol. Currently `1`. Incompatible change → new version |
| `server.pingInterval` | int | Seconds between expected `ping` messages (see §3) |
| `server.capabilities` | string[] | Feature flags the server supports. The client can gate optional features on them |

---

## 3. Ping / pong

Keeps the connection alive and measures latency.

### Client → server: `ping`

```json
{
  "id": "ping_17",
  "type": "ping",
  "data": {
    "clientTimestamp": 1745440800000
  }
}
```

### Server → client: `pong`

```json
{
  "replyTo": "ping_17",
  "type": "pong",
  "data": {
    "clientTimestamp": 1745440800000,
    "serverTimestamp": 1745440800120
  }
}
```

**Rules:**

- The client sends `ping` every `server.pingInterval` seconds (from `welcome`)
- If no `ping` arrives for longer than `pingInterval + 10s`, the server closes the connection
- From `serverTimestamp - clientTimestamp` the client can roughly compute the one-way latency
- `pong` is purely an ACK — the server can derive session activity from other messages too, but must answer every `ping`

---

## 4. Logout

### Client → server: `logout`

```json
{
  "type": "logout",
  "data": {}
}
```

The client ends the session **explicitly**. The session is closed on the server side, not just the connection. A later `session-resume` with the same `sessionId` fails with `404`.

**Distinction:** simply closing the WebSocket connection (without `logout`) does **not** end the session — the client can later reattach on a new connection with the same `sessionId` via `session-resume` (and a valid JWT). This is the usual case with CLI `exit` (the connection is closed, the session keeps running until the server timeout).

After `logout` the server closes the connection; a reply is not required.

---

## 5. Error model

`errorCode` follows HTTP semantics, even though the transport is WebSocket:

| Range | Meaning | Examples |
|-------|-----------|-----------|
| 400 | Bad Request — message formally invalid | Required field missing, unknown `type`, `data` not parsable |
| 401 | Unauthorized — running JWT became invalid during the session | The server revokes the session with `error` and closes |
| 403 | Forbidden — authenticated, but no permission | Operation belongs to another user, tenant locked |
| 404 | Not Found | Referenced resource (think process, project, task) does not exist |
| 409 | Conflict | Conflict with the current state, e.g. think process already started |
| 500 | Internal Server Error | Unexpected server error |

`errorMessage` is text intended for logs — **not** for display to end users (the client should derive and localize messages from the `errorCode` itself).

General error message (when a request fails and there is no type-specific `*Response`):

```json
{
  "replyTo": "42",
  "type": "error",
  "data": {
    "errorCode": 400,
    "errorMessage": "Unknown message type: frobnicate"
  }
}
```

**Note:** auth errors during connection setup do **not** come as an `error` message, but as an HTTP status before the upgrade (see §2, "Handshake errors").

### 5.1 Session bind errors (`session-create` / `session-resume` / `session-bootstrap`)

A session is assigned **at most 1 active connection** (§1). The bind operations follow a uniform error table that the client evaluates for UI display (e.g. a "session occupied" indicator in the picker):

| `errorCode` | Meaning | When |
|---|---|---|
| **400** | Bad Request | `sessionId` missing, payload not parsable, invalid fields |
| **403** | Foreign Session | JWT valid, but the referenced session belongs to another user or tenant |
| **404** | Not Found / Closed | Session does not exist or is not in status `OPEN` (e.g. after `logout`) |
| **409** | Already Bound | Session exists and belongs to the user, but is currently bound to another WS connection ("occupied") |
| **409** | Profile Mismatch | Session was created with a different connection profile than the current connection carries — see below |

**Profile mismatch (409):** sessions are bound to the profile with which they were created — a foot session cannot be resumed from a web client, and vice versa. Reason: tools/manuals/prompt defaults were resolved by profile block when the session processes were spawned; a cross-profile resume would offer the new client tools it cannot host (foot tools on a web client → failing tool calls). The auto-resume logic in `session-bootstrap` (no explicit `sessionId`) filters mismatched sessions out automatically; the explicit resume path returns the 409. The error message names both profile values (`'foot'` vs. `'web'`) so that clients can build a clear UI message.

**Before** a bind attempt, the client can recognize via `session-list` (see `SessionSummary.bound` and `SessionSummary.profile`) whether a session is occupied or profile-incompatible, and spare the user the choice without a round-trip error. The bind attempt itself remains the only authoritative source — race conditions between `session-list` and `session-resume` are possible and become cleanly visible through the 409 path.

`session-unbind` (client → server) releases the binding explicitly without closing the session — intended for web tabs that leave their chat without ending the session. Merely closing the WS connection leads to a downstream cleanup on the server; an immediate resume in another tab after a tab close may run into 409 until the cleanup takes effect.

---

## 6. Type catalog (current)

Source of truth: `vance-api/src/main/java/de/mhus/vance/api/ws/MessageType.java`. The table here is maintained along when new frames are added; on drift the code wins.

**Connection lifecycle**

| Type | Direction | Purpose |
|-----|----------|-------|
| `welcome` | Server → client | First message after a successful handshake — carries user and server info (no session) |
| `ping` | Client → server | Keep-alive |
| `pong` | Server → client | Keep-alive ACK |
| `logout` | Client → server | Close the session |
| `error` | Server → client | Generic error response |

**Session bind and discovery**

| Type | Direction | Purpose |
|-----|----------|-------|
| `session-create` | Client → server | Create a new session in a project and bind it to the connection |
| `session-resume` | Client → server | Bind an own or shared session to the connection (see §5.1). Shared sessions (`allowMultipleClients=true`) let the non-owner join as a secondary participant — the Mongo bind stays with the owner. |
| `session-unbind` | Client → server | Release the binding of the session to the current connection without closing the session |
| `session-bootstrap` | Client → server | Compound command: `session-create` OR `session-resume` + optional process spawns + optional initial message in a single frame |
| `session-list` | Client → server | List sessions in the tenant (own + all `allowMultipleClients=true`; `SessionSummary` with `bound` and `userId` fields, see §5.1) |
| `session-metadata-patch` | Client → server | Owner-only metadata patch (title, icon, tags, pin, **`allowMultipleClients`** for the multi-user toggle). The reply is the refreshed `SessionMetadataDto`. |
| `session-roster` | Server → client | Push: current multi-user roster of the bound session. Payload: `SessionRosterData { sessionId, participants: [{ editorId, userId, displayName }] }`. Pushed to all connections of the session after every roster mutation (join/leave/bind escalation). Spec: [multi-user-sessions](multi-user-sessions.md) §6. |
| `session-who` | Client → server | On-demand roster lookup with reply `SessionRosterData`. Drives the `/who` slash command and the initial baseline on client attach (race-free against the async push). |
| `project-list` | Client → server | List projects in the tenant (optionally filtered to one project group) |
| `projectgroup-list` | Client → server | List project groups in the tenant |
| `project-switch` | Client → server | Move the spot pointer (`workingProjectId`) of the chat process of the bound session without an LLM round — the WS counterpart to the `project_switch` brain tool, used by foot's `/project <name>`. Reply: `ProjectSwitchResponse` with the effective spot. `name` null/blank/`-` clears the spot. |
| `working-project-changed` | Server → client | Push: the spot of the chat process of the bound session has moved — whether via the `project_switch` tool, the `project-switch` WS request or Eddie's DELEGATE side effect. Payload: `WorkingProjectNotification { sessionId, workingProject }` (`null` = cleared). Additionally sent once on welcome/resume/bootstrap so that a freshly connected client renders the focus without a round trip. |

**Think-process control**

| Type | Direction | Purpose |
|-----|----------|-------|
| `process-create` | Client → server | Create a new think process in the bound session (by recipe or engine name) |
| `process-steer` | Client → server | User input / steering to a running think process — **this is the chat send path**. The reply is **persist-bound** (`ProcessSteerResponse { thinkProcessId, processName, status, messageId, queueDepth }`): it confirms the queue write, **not** the end of the turn — from then on the message sits in the process's inbox and is picked up at the next loop edge (active message queue, `planning/archive/active-message-queue.md` §2). Turn boundaries are reported by `process-progress` (`ENGINE_TURN_START`/`ENGINE_TURN_END`), the answer arrives as `chat-message-appended`, a turn dying after the ack as a `notify` ERROR. |
| `process-inbox` | Client → server | The not-yet-drained queue of a think process of the bound session — the **authoritative read** behind the "queued" display (reconnect, late joiners in a multi-user session). Reply: `ProcessInboxResponse { thinkProcessId, processName, messages: [QueuedMessageEntry] }`; session-scoped like `process-messages`, a foreign session ID yields 404. |
| `process-queue` | Server → client | Push: the queue of a think process has changed — `added` (freshly persisted entries; the sender knows its own via the ack, the push carries the view of the other clients) and/or `drainedIds` (the engine picked up the entries at a loop edge → the client drops the queue badge). Payload: `ProcessQueueNotification`. Optimistic side channel, discarded without a bound connection — `process-inbox` is the view that counts. |
| `process-list` | Client → server | List the think processes of the bound session |
| `process-compact` | Client → server | Trigger memory compaction for a think process manually |
| `process-skill` | Client → server | Activate / deactivate / list skills on a think process |

**Chat stream (server → client)**

| Type | Direction | Purpose |
|-----|----------|-------|
| `chat-message-stream-chunk` | Server → client | Optimistic streaming chunk of an assistant answer. Replaced by the matching `chat-message-appended`. Payload: `ChatMessageChunkData` |
| `chat-message-appended` | Server → client | Authoritative persist confirmation — a `ChatMessageDocument` was written. Payload: `ChatMessageAppendedData` with multi-user fields: `senderUserId` (nullable, USER turn author), `senderDisplayName` (nullable, captured), `addressedToAgent` (default `true`; `false` marks background turns that did not wake the agent — see [multi-user-sessions](multi-user-sessions.md) §2) as well as `thinking` (nullable): the model's raw narration (verbatim, including `<think>…</think>` / Harmony `analysis` markup), which is streamed live but is not part of the final `content` — encapsulated verbatim per turn and persisted so that the user can read it afterwards. The web UI shows it as a collapsible "thoughts" section (see [llm-resource-management](llm-resource-management.md) §4.1). The frame is fanned out to all connections in multi-user sessions; in solo sessions the user-echo variant is swallowed as before. |

**User-progress side channel**

| Type | Direction | Purpose |
|-----|----------|-------|
| `process-progress` | Server → client | Live status updates from running processes (variants `metrics` / `plan` / `status`). Fully separate from the chat stream, not in the conversation history. Spec: `user-progress-channel.md` |

**Document-invalidation side channel**

| Type | Direction | Purpose |
|-----|----------|-------|
| `document-invalidate` | Server → client | A server-side tool (`doc_write` / `doc_edit` / `doc_append` / `doc_replace_lines` / `doc_note_*`) has mutated a document of the bound session. Payload: `DocumentInvalidateNotification { documentId, path, kind: "body"\|"notes" }`. Cortex tabs react with a refresh (3-way merge on a dirty buffer). Cross-pod path without a Redis dependency, firing in parallel to the `documents-channel` `changed` push. Plan: `planning/archive/cortex-document-invalidation.md` |

**Inbox subsystem**

| Type | Direction | Purpose |
|-----|----------|-------|
| `inbox-list` / `inbox-item` / `inbox-answer` / `inbox-delegate` / `inbox-archive` / `inbox-dismiss` | Client → server | CRUD and lifecycle operations on user-interaction items |
| `inbox-item-added` / `inbox-item-updated` | Server → client | Push notification for inbox mutations |
| `inbox-pending-summary` | Server → client | Welcome-time overview of the pending items |

Spec: `user-interaction.md`.

**Client-tool round trip (CLI / desktop only)**

| Type | Direction | Purpose |
|-----|----------|-------|
| `client-tool-register` | Client → server | Register the client's tool registry with the brain |
| `client-tool-invoke` | Server → client | The brain calls a tool registered by the client |
| `client-tool-result` | Client → server | Result of a `client-tool-invoke` |

**Web clients do not send these three frames** (see §2). The web UI is a view consumer, not a tool provider.

---

## 7. Outlook (not yet defined)

Will be specified in later revisions of this document as soon as the respective features are implemented in `vance-brain`:

- **Task operations** (Marvin tree manipulation): `task-rerun`, `task-cancel`, `task-split`, `task-move`, `task-updated` (broadcast)
- **Memory:** `memory-add`, `memory-search`, `memory-browse`
- **Session switch:** `session-switch-project`, `session-switch-engine`
- **Approval flow:** `approval-request`, `approval-decision` (separate from the inbox path)

The corresponding message classes are implemented in the module `vance-api` (package `de.mhus.vance.api.ws`) as POJOs with Jackson annotations, typed IDs (`SessionId`, `ThinkProcessId` etc.) and JSpecify `@Nullable` marking where fields may be absent. See [java-cli-module-structure](java-cli-module-structure.md) §2.1.

**Removed from the outlook** (implemented today): streaming (`chat-message-stream-chunk` + `chat-message-appended`), user steering (`process-steer`), tool round trips (`client-tool-*`), live progress (`process-progress`).

---

## 8. Versioning

`server.protocolVersion` is an **integer** that is incremented by 1 on incompatible changes. Backward-compatible extensions (new `type` values, new optional fields) do **not** raise the version.

In the `welcome` message the client checks whether `protocolVersion` matches the versions it expects and otherwise disconnects with a meaningful error message ("server protocol version X, client expects Y").

---

*See also: [architecture-scopes-clients](architecture-scopes-clients.md) | [client-protocol-extensibility](client-protocol-extensibility.md) | [java-cli-module-structure](java-cli-module-structure.md) | identity-credentials*
