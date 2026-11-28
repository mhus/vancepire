# Multi-User Sessions

Status: **v1 produktiv (2026-06-26).** Implementierungs-Historie in
`planning/archive/multi-user-sessions.md`.

Eine Session war bis hierhin 1:1 an einen Client gebunden. Mit der
Multi-User-Erweiterung kann eine Session gleichzeitig mehrere
Verbindungen halten — derselbe Chat-Verlauf, ein gemeinsamer Agent,
gegenseitige Sichtbarkeit. Macht aus der 1:1-Konversation einen
Mini-Slack-Channel mit AI-Teilnehmer.

Vancetope bleibt **Think-Tool.** Multi-User ist *kein* PM-Feature und
*keine* Doc-Collab (dafür ist der `documents`-Channel da, siehe
`specification/public/documents-channel.md`). Es geht um gemeinsames Denken
vor demselben Agent — Pair-Thinking, Brainstorming, Schulungs-Sessions
oder ein zweiter User, der einen laufenden Workflow mitliest.

## 1. Session-Property `allowMultipleClients`

`SessionDocument.allowMultipleClients: boolean` — die **Erlaubnis**,
nicht der Mode-Switch. Der tatsächliche Mode (ob Mention-Pflicht greift)
ergibt sich zur Laufzeit aus dem Flag UND der Anzahl aktiver
Connections.

- **Default beim Create: `false`** (Day-1-safe für jeden bestehenden
  Caller von `SessionService.create(...)`). Die Owner-UI flippt um.
- `false` = **private**: zweite Verbindung wird abgelehnt (mit Ausnahme
  einer `kick-old`-Reconnection desselben Users — siehe §3).
- `true` = **shared**: jede Verbindung im selben Tenant darf joinen.
- Hub-Sessions (`ProjectKind.SYSTEM`, also `_user_<login>`) sind immer
  privat — die Owner-UI verbirgt den Toggle dort.
- Owner darf umflippen via `session-metadata-patch` (`SessionMetadataPatchRequest.allowMultipleClients`).
  Backend-Check: `SessionMetadataPatchHandler` lehnt Non-Owner mit 403 ab.
- System-Sessions (`SessionDocument.isSystem()`) lehnen den Flip silent
  ab — der Service ignoriert das Feld in `patchMetadata`.

## 2. Mention-Routing

`vance-brain/chat/ChatMentionParser` entscheidet pro USER-Turn, ob der
Agent geweckt wird. Regex: `(?<!\w)@([A-Za-z][A-Za-z0-9_-]*)(?!\w)`,
case-insensitive. Whitelist:

- `@ai`, `@vance` — generische Mentions.
- `@<engine-name>` — `@arthur`, `@eddie`, `@ford`, `@hactar`,
  `@jeltz`, `@frankie`, `@marvin`, `@slartibartfast`, `@trillian`,
  `@vogon`, `@zaphod`. Für Sessions mit mehreren Engines vorgesehen;
  v1 hat eine pro Session.
- `@here`, `@all` — **nicht** als Agent-Mention behandelt. Slack-Style
  Human-Broadcast-Marker. Aktuell ohne separaten Effekt (Multi-User
  broadcastet User-Messages eh automatisch).

`ProcessSteerHandler.handle` bestimmt zur Receive-Zeit:

```
collabActive = session.isAllowMultipleClients()
               && connectionRegistry.connectionCount(sessionId) > 1
addressedToAgent = !collabActive || ChatMentionParser.isAddressedToAgent(content)
```

- **Addressed**: heutiger Pfad — Pending-Message-Anhang +
  `LaneScheduler.submit` für Engine-Drain.
- **Background** (`collabActive && !addressed`): direkter
  `chatMessageService.append(ChatMessageDocument)` mit `role=USER`,
  `senderUserId`/`senderDisplayName` aus `ConnectionContext`,
  `addressedToAgent=false`. **Kein** Pending-Append, **kein** Lane-Wake,
  **kein** Engine-Turn. Reply geht sofort raus mit dem aktuellen
  Process-Status (für Symmetrie zum addressed-Reply).

Bewusste Vereinfachung: in Solo-Mode (`connectionCount <= 1`) gilt
jede USER-Message als addressed — verhält sich exakt wie vor v1, keine
Regression.

### 2a. Auto-AI-Mode (Client-Side)

Pilot/Navigator-Workflow: ein Teilnehmer arbeitet aktiv mit dem Agent,
ein anderer kommentiert. Beide Clients (Web-Composer + Foot) haben einen
**in-memory Auto-AI-Toggle** pro Verbindung:

- `/aa` (Slash-Command) oder **F4** (Hotkey) togglet das Flag.
- Wenn an: Client prependet `@ai ` zu jeder gesendeten Message, bevor
  sie raus geht. Composer/Echo zeigt den fertigen Text.
- **`@no `** am Anfang einer Message escapt für diesen einen Turn: der
  Prefix wird gestrippt, Message geht ohne Mention raus (Pilot kann mid-
  conversation kurz mit Navigator reden).
- State ist Per-Tab/Per-Process; Reload setzt zurück. Kein Mongo-Schema.

Backend kennt nur `@ai` — der Client tut das Tippen für den Pilot.

## 3. Connection-Registry

`vance-brain/events/SessionConnectionRegistry` ist 1:N umgestellt:
`Map<sessionId, List<ConnectionEntry>>` mit
`ConnectionEntry(userId, editorId, displayName, wsSession)`.

API:

- `register(sessionId, userId, editorId, displayName, ws, allowMultipleClients)`
  → `RegisterResult` mit Outcome `ACCEPTED` / `KICKED_OLD` / `REJECTED`.
  - **Same user, second connect** → kick-old: Resultat enthält die
    rausgeworfene WS, Caller schließt sie mit
    `SessionConnectionRegistry.closeKicked(result)`. Der neue Editor
    übernimmt den Slot.
  - **Different user, `allowMultipleClients=false`** → `REJECTED`. Der
    Connect-Handler antwortet mit 409 / 403, Client schließt.
  - **Different user, `allowMultipleClients=true`** → `ACCEPTED`. Beide
    Connections koexistieren.
- `unregister(sessionId, editorId)` — editor-scoped, nur diese
  Verbindung. `unregisterAll(sessionId)` als Wipe.
- `find(sessionId)` (Legacy: erste Connection), `findAll(sessionId)`
  (Broadcast-Pfad), `findForUser(sessionId, userId)` (user-scoped Push
  z.B. für Inbox-Notifications), `firstEntry(sessionId)` (Bind-Holder-
  Eskalation), `snapshotEntries(sessionId)` (Roster-Build),
  `participantDisplayNames(sessionId)` (Prompt-Variable),
  `connectionCount(sessionId)` (collab-Mode-Indikator).

Roster-Mutationen feuern `SessionRosterChangedEvent` (Spring
`ApplicationEvent`), `SessionRosterBroadcaster` hört async und pusht
`session-roster`-Frames an alle Connections.

### 3a. Bind-Holder-Eskalation

`SessionDocument.boundConnectionId` bleibt **single-binding** —
Mongo-Bind hängt an einer Connection. In Multi-User-Sessions:

- **Connect**: Owner → `tryBindWithUserTakeover` (unconditional, kick-
  own-old). Non-Owner auf shared Session → `tryBind` (free-or-stale
  only) — klaut nie den Owner-Bind. Wenn der Bind nicht erlangt wird,
  bleibt der Client trotzdem in der Registry und broadcastet mit.
- **Disconnect** (`VanceWebSocketHandler.afterConnectionClosed`):
  - Editor verlässt → `connectionRegistry.unregister(sessionId, editorId)`.
  - Survivor in der Registry? → `sessionService.tryEscalateBind(sessionId, leaving, survivor)`
    (atomic `updateFirst` auf `boundConnectionId`). Wenn erfolgreich:
    kein `onDisconnect`-Lifecycle. Die Session bleibt live für die
    übrigen Teilnehmer.
  - Kein Survivor → bestehender unbind + `onDisconnect`-Pfad.
- **Owner-Driven-Side-Effects** (Profile-Update auf den Think-Prozessen,
  `resumeSessionCascade`) laufen nur, wenn der bindende Editor der
  Owner ist. Sekundäre Connections ändern den Session-State nicht.

### 3b. Heartbeat

`SessionService.heartbeat(sessionId, editorId)` ist multi-user-aware:
matched, wenn entweder `boundConnectionId == editorId` ODER
`allowMultipleClients == true`. So überlebt eine sekundäre Connection,
die keinen Mongo-Bind hält, den Pre-Frame-Heartbeat-Check in
`VanceWebSocketHandler.dispatch`. Implementation nutzt
`getMatchedCount()` (nicht `getModifiedCount()`), damit ein
millisekunden-identischer `lastActivityAt`-Wert keine false-positive
Disconnect-Drops liefert.

## 4. Persistenz: Sender-Identity + addressedToAgent

`ChatMessageDocument` (vance-shared/chat) hat drei zusätzliche Felder:

- `senderUserId: String?` — Author-userId für USER-Turns; null für
  ASSISTANT/SYSTEM und Legacy-Rows.
- `senderDisplayName: String?` — captured DisplayName zum Zeitpunkt
  des Writes (LLM-Render-Präfix + UI-Anzeige ohne Per-Frame-UserService-
  Lookup).
- `addressedToAgent: boolean` — `@Builder.Default = true` für legacy
  + ASSISTANT/SYSTEM. `false` markiert Background-Turns.

Keine Migration: Defaults sind backward-safe. Read-Time-Fallback im
LLM-Render: wenn `senderUserId == null` → `SessionDocument.userId`.

Pending-Queue (`PendingMessageDocument`) trägt `fromUserDisplayName`
ebenfalls; `SteerMessageCodec` round-trippt — Pod-Restart-Replay
verliert die Attribution nicht.

## 5. LLM-Render mit DisplayName-Präfix

`vance-brain/chat/ChatHistoryRenderer.toLangchain(ChatMessageDocument, collabActive)`
ist der zentrale Konvertierungs-Hook. Wenn `collabActive == true` und
`senderDisplayName != null/blank`, prepend `"<DisplayName>: "` vor den
Content. Solo-Sessions: kein Präfix (1:1-Erhalt).

ArthurEngine, EddieEngine, Ford und FrankieEngine delegieren ihre
private `toLangchain`-Methoden an den Helper. Arthur's
`buildUserMessageWithAttachments` ruft `applySenderPrefix(senderDisplayName, content, collabActive)`
für den current-turn Pfad (Attachments) — sonst wäre der Präfix nur
in der History sichtbar.

`collabActive` wird im Engine berechnet (`CollabContextResolver.resolve(sessionId, mentionedBy)`)
und parallel als Pebble-Variable (`collabActive`, `participants`,
`mentionedBy`) in den Prompt-Render-Kontext gelegt. Die Default-Prompts
für Arthur und Eddie haben einen `{% if collabActive %}`-Block, der dem
Modell den Präfix erklärt („`<Name>:` is routing metadata, not part of
the user's content").

## 6. WS-Channel: Frames + Endpoints

Drei neue Message-Types (siehe `specification/public/websocket-protokoll.md`):

- **`session-roster`** (Server-Push) — payload `SessionRosterData`
  `{ sessionId, participants: [{ editorId, userId, displayName }] }`.
  Pushed an alle Connections nach register/unregister/escalate.
- **`session-who`** (Client → Server, Reply) — leerer Request, Reply
  `SessionRosterData` mit aktueller Liste. Round-trip-Variante für
  `/who`-Slash-Command und sichere Initial-Baseline beim Attach
  (Race-Resolution).

Plus drei neue Felder in den existierenden Chat-DTOs
(`ChatMessageDto`, `ChatMessageAppendedData`):
`senderUserId`, `senderDisplayName`, `addressedToAgent`. Additiv,
TS-Generation spiegelt automatisch.

`MessageMetadataPatchWsRequest` + `SessionMetadataDto` +
`SessionSummaryRichDto` tragen `allowMultipleClients` mit (Owner-Toggle
UI + Picker-Anzeige).

## 7. Read-Visibility (Picker + REST)

`SessionService.listWithFilters` filtert pro Tenant über zwei
Branches: `userId == me` ODER `allowMultipleClients == true`. Heißt:
ein zweiter User im selben Tenant sieht **alle** geteilten Sessions
und seine eigenen. Wenn nicht owner, klickt er drauf → joined.

Picker-UX:

- Bound + shared → grünes „live · join"-Badge, kein Hijack-Prompt.
- Bound + private + owner == me → confirm-Dialog für same-user
  Takeover (anderer Tab).
- Bound + private + owner != me → bleibt blockiert (rotes „occupied").
- 👥-Icon neben dem Titel für jede shared Session.

`ChatHistoryController` (GET `/sessions/{id}/messages`) lockert den
Owner-Check für shared Sessions — Non-Owner darf History lesen.
`SessionLifecycleController.setCortexState` antwortet Non-Owner-shared
mit silent 204 (no-op), private mit 403 — Cortex-Tab-State ist
Owner-owned, aber das UI-PUT soll nicht spammen.

## 8. UI-Affordances (Web + Foot)

**Web-UI** (`vance-face`):

- `SessionHeader.vue`: 👥-Wide-Layout-Button (Owner-only) und
  Overflow-Menü-Eintrag. Toggle via existierende `session-metadata-patch`.
  Alle anderen Owner-Aktionen (Pin, Color, Tags, Archive, Delete,
  Title-Edit) sind ebenfalls hinter `isOwner` gated.
- `insights.html` (Session-Header): derselbe Toggle als Button neben
  Stop/Force/Export — aber **admin-gated** über
  `SessionSharingAdminController` (`POST /admin/sessions/{id}/sharing`),
  nicht über den Owner-Pfad: die Insights-Fläche administriert auch fremde
  Sessions. Siehe `planning/archive/session-control.md` §2.4.
- `MessageBubble.vue`: USER-Turns von anderen Teilnehmern rendern
  **links** (wie AI), mit deterministischer Farbe per `userId` (12er-
  Palette gehasht) und DisplayName als Bubble-Header. Eigene
  USER-Turns unverändert rechts/primary.
- `ChatComposer.vue`: `/aa` und F4 togglen Auto-AI. Placeholder wechselt
  auf „🤖 Auto-AI aktiv…". Feedback-Banner nach Toggle (2.5s).
- Drop-in-Component `SessionParticipants.vue` (Avatar-Stack) +
  Composable `useSessionRoster` (subscribed `session-roster`,
  fetched Baseline via `session-who` beim Attach, emit `onChange` /
  `onInitial` Hooks).
- `ChatView.vue`: Activity-Feed unter den Messages — `joined`, `left`,
  `who`. Non-persistent (in-memory), Page-Reload wischt; eine
  „currently here"-Zeile beim Attach emit der `onInitial`-Hook.

**Foot** (`vance-foot`):

- Slash-Commands `/share [on|off]`, `/who`, `/aa [on|off|status]`.
- `AutoAiService` Bean trägt den in-memory Toggle, `LiveRegion`
  exposed `setF4Listener(Runnable)` — `ChatRepl` verdrahtet das mit
  `autoAi.toggle()`. F4-Decoding für beide üblichen Escape-Sequenzen
  (`ESC O S` SS3, `ESC [ 14 ~` CSI).
- `ChatMessageAppendedHandler` rendert USER-Turns mit
  `senderDisplayName` als `[chat · Alice Smith]` statt
  `[chat · user]`.

## 9. Bewusst NICHT (v1)

- **AI-zu-AI im selben Chat** (zwei Agents in einer Session) — Endless-
  Loop-Risiko, separates Spec-Thema.
- **Per-User-Conversation-Branching** — jeder User sieht „seine" Sicht.
  Sprengt das Memory-Modell.
- **Kick / Ban / Per-Session-ACL** — Membership auf Projekt-Ebene
  reicht. Wenn der Owner private schaltet, fliegen aktive Mitschauer
  beim nächsten Action raus.
- **Cross-Pod-Roster** mit Redis Pub/Sub — nicht nötig, da es genau
  einen Server-Prozess gibt.
- **AI-Judge ob Antwort sinnvoll** (statt expliziter Mention) — Latenz
  + Kosten + Privacy-Implikationen. `@ai` ist explizit und billig.
- **Background-Turn-Limit / Lazy-Pull-Tool** — heute geht volle History
  in den LLM-Context, Memory-Compaction kümmert sich. Nur reaktivieren
  wenn Token-Kosten in Praxis schmerzen.
- **Worker-Engine-Sender-Identity-Mapper** — Ford, Frankie, Trillian,
  Vogon, Zaphod, Slartibartfast lesen DisplayName aus, schreiben aber
  keinen `senderUserId` auf `ChatMessageDocument` in ihren eigenen
  Persist-Pfaden. Multi-User-Sessions haben Primary-Process typisch
  Arthur oder Eddie; Worker-Updates erfolgen on demand.
- **Join/Leave-System-Messages persistent** — Activity-Feed ist
  ephemer per Design (Reconnect-Flapping würde sonst History fluten).

## 10. Schnittstellen zu anderen Specs

- `specification/public/architektur-scopes-clients.md` — Scope-Hierarchie
  unverändert; Multi-User ist eine Session-Property, keine neue
  Scope-Ebene.
- `specification/public/session-lifecycle.md` — Bind-Holder-Eskalation +
  Multi-User-Heartbeat-Logik überschreibt die single-binding-Annahme.
- `specification/public/websocket-protokoll.md` — neue MessageTypes
  `session-roster`, `session-who` und zusätzliche Chat-DTO-Felder.
- `specification/public/documents-channel.md` — Presence-Mechanik
  (Redis-HASH + Pub/Sub) wird **nicht** wiederverwendet (v1
  in-process).
- `specification/public/memory-compaction.md` — Background-Turns landen in
  der normalen Compaction, kein Sonder-Profil.
- `specification/public/voice-mode.md` — `voiceMode` bleibt per-Client.
  CollabMode mischt voice/text Teilnehmer; Markdown-Speak/Show-Konvention
  trägt das.
- `specification/public/think-engines.md` — Engine-Lifecycle unverändert;
  nur Arthur und Eddie konsumieren die CollabContext-Pebble-Variablen
  + setzen Sender-Identity auf `ChatMessageDocument`.
