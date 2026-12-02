# Multi-User Sessions

Status: **v1 in production (2026-06-26).** Implementation history in
`planning/archive/multi-user-sessions.md`.

A session used to be bound 1:1 to a client. With the multi-user
extension a session can hold several connections at the same time — the same
chat history, one shared agent,
mutual visibility. This turns the 1:1 conversation into a
mini Slack channel with an AI participant.

Vancetope stays a **think tool.** Multi-user is *not* a PM feature and
*not* doc collab (that is what the `documents` channel is for, see
`specification/documents-channel.md`). It is about thinking together
in front of the same agent — pair thinking, brainstorming, training sessions
or a second user reading along on a running workflow.

## 1. Session property `allowMultipleClients`

`SessionDocument.allowMultipleClients: boolean` — the **permission**,
not the mode switch. The actual mode (whether the mention requirement applies)
results at runtime from the flag AND the number of active
connections.

- **Default on create: `false`** (day-1 safe for every existing
  caller of `SessionService.create(...)`). The owner UI flips it.
- `false` = **private**: a second connection is rejected (except for
  a `kick-old` reconnection of the same user — see §3).
- `true` = **shared**: any connection in the same tenant may join.
- Hub sessions (`ProjectKind.SYSTEM`, i.e. `_user_<login>`) are always
  private — the owner UI hides the toggle there.
- The owner may flip it via `session-metadata-patch` (`SessionMetadataPatchRequest.allowMultipleClients`).
  Backend check: `SessionMetadataPatchHandler` rejects non-owners with 403.
- System sessions (`SessionDocument.isSystem()`) silently reject the flip
  — the service ignores the field in `patchMetadata`.

## 2. Mention routing

`vance-brain/chat/ChatMentionParser` decides per USER turn whether the
agent is woken. Regex: `(?<!\w)@([A-Za-z][A-Za-z0-9_-]*)(?!\w)`,
case-insensitive. Whitelist:

- `@ai`, `@vance` — generic mentions.
- `@<engine-name>` — `@arthur`, `@eddie`, `@ford`, `@hactar`,
  `@jeltz`, `@frankie`, `@marvin`, `@slartibartfast`, `@trillian`,
  `@vogon`, `@zaphod`. Intended for sessions with several engines;
  v1 has one per session.
- `@here`, `@all` — **not** treated as agent mentions. Slack-style
  human broadcast markers. Currently without a separate effect (multi-user
  broadcasts user messages automatically anyway).

`ProcessSteerHandler.handle` determines at receive time:

```
collabActive = session.isAllowMultipleClients()
               && connectionRegistry.connectionCount(sessionId) > 1
addressedToAgent = !collabActive || ChatMentionParser.isAddressedToAgent(content)
```

- **Addressed**: today's path — pending-message append +
  `LaneScheduler.submit` for engine drain.
- **Background** (`collabActive && !addressed`): direct
  `chatMessageService.append(ChatMessageDocument)` with `role=USER`,
  `senderUserId`/`senderDisplayName` from `ConnectionContext`,
  `addressedToAgent=false`. **No** pending append, **no** lane wake,
  **no** engine turn. The reply goes out immediately with the current
  process status (for symmetry with the addressed reply).

Deliberate simplification: in solo mode (`connectionCount <= 1`) every
USER message counts as addressed — behaves exactly as before v1, no
regression.

### 2a. Auto-AI mode (client-side)

Pilot/navigator workflow: one participant works actively with the agent,
another comments. Both clients (web composer + Foot) have an
**in-memory auto-AI toggle** per connection:

- `/aa` (slash command) or **F4** (hotkey) toggles the flag.
- When on: the client prepends `@ai ` to every sent message before
  it goes out. The composer/echo shows the finished text.
- **`@no `** at the start of a message escapes for this one turn: the
  prefix is stripped, the message goes out without a mention (the pilot can briefly talk to the
  navigator mid-conversation).
- State is per tab/per process; reload resets. No Mongo schema.

The backend knows only `@ai` — the client does the typing for the pilot.

## 3. Connection registry

`vance-brain/events/SessionConnectionRegistry` has been changed to 1:N:
`Map<sessionId, List<ConnectionEntry>>` with
`ConnectionEntry(userId, editorId, displayName, wsSession)`.

API:

- `register(sessionId, userId, editorId, displayName, ws, allowMultipleClients)`
  → `RegisterResult` with outcome `ACCEPTED` / `KICKED_OLD` / `REJECTED`.
  - **Same user, second connect** → kick-old: the result contains the
    thrown-out WS, the caller closes it with
    `SessionConnectionRegistry.closeKicked(result)`. The new editor
    takes over the slot.
  - **Different user, `allowMultipleClients=false`** → `REJECTED`. The
    connect handler answers with 409 / 403, the client closes.
  - **Different user, `allowMultipleClients=true`** → `ACCEPTED`. Both
    connections coexist.
- `unregister(sessionId, editorId)` — editor-scoped, only this
  connection. `unregisterAll(sessionId)` as a wipe.
- `find(sessionId)` (legacy: first connection), `findAll(sessionId)`
  (broadcast path), `findForUser(sessionId, userId)` (user-scoped push
  e.g. for inbox notifications), `firstEntry(sessionId)` (bind-holder
  escalation), `snapshotEntries(sessionId)` (roster build),
  `participantDisplayNames(sessionId)` (prompt variable),
  `connectionCount(sessionId)` (collab mode indicator).

Roster mutations fire `SessionRosterChangedEvent` (Spring
`ApplicationEvent`), `SessionRosterBroadcaster` listens async and pushes
`session-roster` frames to all connections.

### 3a. Bind-holder escalation

`SessionDocument.boundConnectionId` stays **single-binding** —
the Mongo bind hangs on one connection. In multi-user sessions:

- **Connect**: owner → `tryBindWithUserTakeover` (unconditional, kick-
  own-old). Non-owner on a shared session → `tryBind` (free-or-stale
  only) — never steals the owner bind. If the bind is not obtained,
  the client nevertheless stays in the registry and broadcasts along.
- **Disconnect** (`VanceWebSocketHandler.afterConnectionClosed`):
  - Editor leaves → `connectionRegistry.unregister(sessionId, editorId)`.
  - Survivor in the registry? → `sessionService.tryEscalateBind(sessionId, leaving, survivor)`
    (atomic `updateFirst` on `boundConnectionId`). If successful:
    no `onDisconnect` lifecycle. The session stays live for the
    remaining participants.
  - No survivor → existing unbind + `onDisconnect` path.
- **Owner-driven side effects** (profile update on the think processes,
  `resumeSessionCascade`) run only if the binding editor is the
  owner. Secondary connections do not change the session state.

### 3b. Heartbeat

`SessionService.heartbeat(sessionId, editorId)` is multi-user-aware:
it matches if either `boundConnectionId == editorId` OR
`allowMultipleClients == true`. This way a secondary connection
that holds no Mongo bind survives the pre-frame heartbeat check in
`VanceWebSocketHandler.dispatch`. The implementation uses
`getMatchedCount()` (not `getModifiedCount()`), so that a
millisecond-identical `lastActivityAt` value yields no false-positive
disconnect drops.

## 4. Persistence: sender identity + addressedToAgent

`ChatMessageDocument` (vance-shared/chat) has three additional fields:

- `senderUserId: String?` — author userId for USER turns; null for
  ASSISTANT/SYSTEM and legacy rows.
- `senderDisplayName: String?` — display name captured at the time
  of the write (LLM render prefix + UI display without a per-frame UserService
  lookup).
- `addressedToAgent: boolean` — `@Builder.Default = true` for legacy
  + ASSISTANT/SYSTEM. `false` marks background turns.

No migration: defaults are backward-safe. Read-time fallback in the
LLM render: if `senderUserId == null` → `SessionDocument.userId`.

The pending queue (`PendingMessageDocument`) carries `fromUserDisplayName`
as well; `SteerMessageCodec` round-trips — pod-restart replay
does not lose the attribution.

## 5. LLM render with display-name prefix

`vance-brain/chat/ChatHistoryRenderer.toLangchain(ChatMessageDocument, collabActive)`
is the central conversion hook. If `collabActive == true` and
`senderDisplayName != null/blank`, prepend `"<DisplayName>: "` before the
content. Solo sessions: no prefix (1:1 preserved).

ArthurEngine, EddieEngine, Ford and FrankieEngine delegate their
private `toLangchain` methods to the helper. Arthur's
`buildUserMessageWithAttachments` calls `applySenderPrefix(senderDisplayName, content, collabActive)`
for the current-turn path (attachments) — otherwise the prefix would be visible
only in the history.

`collabActive` is computed in the engine (`CollabContextResolver.resolve(sessionId, mentionedBy)`)
and in parallel placed as Pebble variables (`collabActive`, `participants`,
`mentionedBy`) in the prompt render context. The default prompts
for Arthur and Eddie have a `{% if collabActive %}` block that explains the prefix to the
model ("`<Name>:` is routing metadata, not part of
the user's content").

## 6. WS channel: frames + endpoints

Three new message types (see `specification/websocket-protocol.md`):

- **`session-roster`** (server push) — payload `SessionRosterData`
  `{ sessionId, participants: [{ editorId, userId, displayName }] }`.
  Pushed to all connections after register/unregister/escalate.
- **`session-who`** (client → server, reply) — empty request, reply
  `SessionRosterData` with the current list. A round-trip variant for the
  `/who` slash command and a safe initial baseline on attach
  (race resolution).

Plus three new fields in the existing chat DTOs
(`ChatMessageDto`, `ChatMessageAppendedData`):
`senderUserId`, `senderDisplayName`, `addressedToAgent`. Additive,
TS generation mirrors automatically.

`MessageMetadataPatchWsRequest` + `SessionMetadataDto` +
`SessionSummaryRichDto` carry `allowMultipleClients` along (owner toggle
UI + picker display).

## 7. Read visibility (picker + REST)

`SessionService.listWithFilters` filters per tenant over two
branches: `userId == me` OR `allowMultipleClients == true`. That means:
a second user in the same tenant sees **all** shared sessions
and their own. If not the owner, they click on it → joined.

Picker UX:

- Bound + shared → green "live · join" badge, no hijack prompt.
- Bound + private + owner == me → confirm dialog for same-user
  takeover (another tab).
- Bound + private + owner != me → stays blocked (red "occupied").
- 👥 icon next to the title for every shared session.

`ChatHistoryController` (GET `/sessions/{id}/messages`) loosens the
owner check for shared sessions — a non-owner may read history.
`SessionLifecycleController.setCortexState` answers a non-owner on a shared session
with silent 204 (no-op), on a private one with 403 — Cortex tab state is
owner-owned, but the UI PUT should not spam.

## 8. UI affordances (web + Foot)

**Web UI** (`vance-face`):

- `SessionHeader.vue`: 👥 wide-layout button (owner-only) and
  overflow menu entry. Toggle via the existing `session-metadata-patch`.
  All other owner actions (pin, color, tags, archive, delete,
  title edit) are also gated behind `isOwner`.
- `insights.html` (session header): the same toggle as a button next to
  stop/force/export — but **admin-gated** via
  `SessionSharingAdminController` (`POST /admin/sessions/{id}/sharing`),
  not via the owner path: the insights surface also administers foreign
  sessions. See `planning/archive/session-control.md` §2.4.
- `MessageBubble.vue`: USER turns from other participants render
  **on the left** (like AI), with a deterministic color per `userId` (12-
  palette hashed) and display name as bubble header. Own
  USER turns unchanged right/primary.
- `ChatComposer.vue`: `/aa` and F4 toggle auto-AI. The placeholder changes
  to "🤖 Auto-AI active…". Feedback banner after toggle (2.5 s).
- Drop-in component `SessionParticipants.vue` (avatar stack) +
  composable `useSessionRoster` (subscribes `session-roster`,
  fetches baseline via `session-who` on attach, emits `onChange` /
  `onInitial` hooks).
- `ChatView.vue`: activity feed below the messages — `joined`, `left`,
  `who`. Non-persistent (in-memory), page reload wipes it; a
  "currently here" line on attach emits the `onInitial` hook.

**Foot** (`vance-foot`):

- Slash commands `/share [on|off]`, `/who`, `/aa [on|off|status]`.
- `AutoAiService` bean carries the in-memory toggle, `LiveRegion`
  exposes `setF4Listener(Runnable)` — `ChatRepl` wires this to
  `autoAi.toggle()`. F4 decoding for both common escape sequences
  (`ESC O S` SS3, `ESC [ 14 ~` CSI).
- `ChatMessageAppendedHandler` renders USER turns with
  `senderDisplayName` as `[chat · Alice Smith]` instead of
  `[chat · user]`.

## 9. Deliberately NOT (v1)

- **AI-to-AI in the same chat** (two agents in a session) — endless
  loop risk, a separate spec topic.
- **Per-user conversation branching** — every user sees "their" view.
  Blows up the memory model.
- **Kick / ban / per-session ACL** — membership at the project level
  suffices. If the owner switches to private, active co-watchers
  are thrown out on the next action.
- **Cross-pod roster** with Redis pub/sub — not needed, since there is exactly
  one server process.
- **AI judge whether an answer makes sense** (instead of an explicit mention) — latency
  + costs + privacy implications. `@ai` is explicit and cheap.
- **Background-turn limit / lazy-pull tool** — today the full history goes
  into the LLM context, memory compaction takes care of it. Reactivate only
  if token costs hurt in practice.
- **Worker engine sender identity mapper** — Ford, Frankie, Trillian,
  Vogon, Zaphod, Slartibartfast read the display name, but write
  no `senderUserId` on `ChatMessageDocument` in their own
  persist paths. Multi-user sessions typically have Arthur or Eddie as the primary process;
  worker updates occur on demand.
- **Persistent join/leave system messages** — the activity feed is
  ephemeral by design (reconnect flapping would otherwise flood the history).

## 10. Interfaces to other specs

- `specification/architecture-scopes-clients.md` — scope hierarchy
  unchanged; multi-user is a session property, no new
  scope level.
- `specification/session-lifecycle.md` — bind-holder escalation +
  multi-user heartbeat logic overrides the single-binding assumption.
- `specification/websocket-protocol.md` — new message types
  `session-roster`, `session-who` and additional chat DTO fields.
- `specification/documents-channel.md` — presence mechanics
  (Redis hash + pub/sub) are **not** reused (v1
  in-process).
- `specification/memory-compaction.md` — background turns land in
  the normal compaction, no special profile.
- `specification/voice-mode.md` — `voiceMode` stays per client.
  CollabMode mixes voice/text participants; the markdown speak/show convention
  carries it.
- `specification/think-engines.md` — engine lifecycle unchanged;
  only Arthur and Eddie consume the CollabContext Pebble variables
  + set sender identity on `ChatMessageDocument`.
