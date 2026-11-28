# Multi-User Sessions — Collaboration im Cortex-Chat

> ⚠ **Überholt — Implementierungs-Plan, nicht mehr Wahrheit.**
> Multi-User-Sessions sind seit 2026-06-26 produktiv (Routing + Roster +
> Auto-AI + UI in Web und Foot). Die normative Spec ist
> `specification/multi-user-sessions.md`.
> Dieses Planning-Dokument bleibt als historischer Pfad erhalten, damit
> man die Entscheidungs-Reihenfolge nachvollziehen kann.

> Status: **Draft, 2026-06-25.** Designgespräch geführt, Code-Sichtung
> abgeschlossen, **Schritt 1a implementiert** (Datenmodell-Felder auf
> `SessionDocument` und `ChatMessageDocument`, 11 Unit-Tests, 646/646 vance-
> shared grün).
>
> Aus der Code-Sichtung verifiziert: reale Klassennamen sind
> `ChatMessageDocument` (vance-shared/chat) statt „ChatMemoryEntry",
> `ChatMessageService` statt „ChatMemoryService", `SessionConnectionRegistry`
> (vance-brain/events) ist heute **1:1** (`Map<sessionId, WebSocketSession>`),
> Hub-Erkennung läuft über `ProjectKind.SYSTEM` (nicht via Namens-Konvention),
> der WS-Receive-Pfad für inbound User-Chat-Frames sitzt **nicht** in
> `SessionChatBootstrapper` (dort nur Chat-Process-Bootstrapping) — der
> echte Handler ist noch zu finden (Schritt 4). `ChatRole` (USER/ASSISTANT/
> SYSTEM) ist Source-of-Truth für die Sender-Kategorie; kein separates
> `ChatSenderKind`-Enum.

## 1. Warum

Heute ist eine Session 1:1 gebunden: ein User-Client, ein Agent-Process. Für
Collaboration-Features wollen wir, dass **mehrere User gleichzeitig im selben
Cortex-Chat** sitzen — derselbe Conversation-Verlauf, gemeinsamer Agent,
gegenseitige Sichtbarkeit. Das macht aus der 1:1-Think-Konversation einen
Mini-Slack-Channel mit einem AI-Teilnehmer.

**Wichtig:** Vance bleibt Think-Tool. Multi-User ist *kein* PM-Feature und
*keine* Doc-Collab (dafür ist der `documents`-Channel da). Hier geht's um
gemeinsames Denken vor demselben Agent — kurze Brainstorming-Sessions, geteilter
Kontext beim Pair-Thinking, oder ein zweiter User der einen laufenden Workflow
einsieht.

## 2. Architektur-Entscheidungen (verbindlich)

### 2.1 Session-Flag `allowMultipleClients: boolean`

Das Flag ist die **Erlaubnis**, nicht der Mode-Switch. Der tatsächliche Collab-
Mode ergibt sich zur Laufzeit aus dem Flag **und** der Anzahl aktiver
Connections.

- Persistiert auf `SessionDocument`.
- **Field-Default ist `false`** (sichere Day-1-Semantik — alle Bestand-
  Sessions bleiben privat, kein Code-Change in den vielen `sessionService.create(...)`-Callern).
- **Opt-in auf `true`** geschieht am Caller, der die Session erzeugt — nicht
  in `SessionService.create()`. Konkret: Web-UI / Cortex setzt beim Project-
  Session-Create `.allowMultipleClients(true)`, sobald die Settings-UI das
  Flag exposed. Hub-Sessions (`ProjectKind.SYSTEM`) sind hardcoded `false`
  (Caller setzt es nie auf `true`).
- Owner darf umflippen (Session-Settings-Tab im Cortex). Niemand sonst.
- `false` heißt **private**: zweiter Connect-Versuch wird **abgelehnt**
  (WS-Reject mit klarer Meldung). Use-Case: Team-Member arbeitet allein an
  einem sensitiven Thema im geteilten Projekt, will nicht dass Kollegen
  mitlesen.
- `true` heißt **shared**: zweite Connection darf rein. Ob *Mention-Pflicht*
  greift, hängt zur Lese-Zeit von `activeConnections.size() > 1` ab (siehe §3.3).
- 1-Client-Sessions verhalten sich **exakt wie heute**, unabhängig vom Flag-
  Wert. Keine Code-Pfad-Änderung in Bestand für den Solo-Case.

### 2.2 Mention-Aliase (fixed set v1, nicht konfigurierbar)

Erkannt im User-Message-Text als Wort mit Word-Boundary, case-insensitive:

- `@ai` — kurzer Schnell-Tipp
- `@vance` — Produkt-Name
- `@<engine-name>` — `@arthur`, `@eddie`, `@frankie`, … (für künftige
  Mehragenten-Sessions schon vorgesehen)
- `@here` / `@all` — *kein* Agent-Wake, nur Mensch-Broadcast (analog Slack)

Parser lebt in `vance-brain`, nicht in der Engine. Plain Java, kein LLM.

### 2.3 Doppel-Connect: kick-old (wie heute)

- Schlüssel: `userId`. Ein User kann nicht zweimal gleichzeitig in derselben
  Session aktiv sein.
- Zweite Connection desselben Users → erste wird disconnected.
- Vermeidet Inkonsistenz über Browser-Tabs (User sieht eindeutige Wahrheit).
- Per-Device-Multi-Session (`userId + deviceId`) ist v2 wenn jemand danach
  fragt.

### 2.4 Owner / Kick / Ban: minimal v1

- **Owner** = Session-Creator (existing field). Darf `allowMultipleClients`
  toggeln und Session löschen.
- **Kick/Ban:** *weggelassen* in v1. Wer nicht rein soll, gehört nicht ins
  Projekt — Fix ist auf Projekt-Membership-Ebene.
- Per-Session-ACL ist v2.

### 2.5 Zugriffs-Modell

- `allowMultipleClients=true` + Projekt-Session → jeder mit Projekt-Membership
  darf joinen, sofern nicht schon ein anderer Client desselben Users
  verbunden ist (kick-old, §2.3).
- `allowMultipleClients=false` → zweite Connection wird abgelehnt, egal
  welcher User. Owner kann sich selbst neu verbinden (kick-old greift).
- Hub-Sessions (`_user_<login>`) → Flag ist hardcoded `false`, kann nicht
  geändert werden.

## 3. Inbound-Message-Pfad: Persistierung + Broadcast

### 3.1 Problemstellung

Naiver Plan: „Agent wacht nur bei @-Mention auf" → unaddressierte User-Messages
würden nicht in den Conversation-Verlauf wandern, weil der heutige Persist-Pfad
durch den Agent-Turn läuft. Beim nächsten Mention fehlt dem Agent der gesamte
Zwischenkontext.

### 3.2 Entscheidung: neuer Insert-Pfad in `ChatMessageService`, kein Refactor auf Session-ChatLog

Erwogen wurde, Conversation aus dem Process herauszulösen und an die Session
zu binden (Session-ChatLog als first-class Entity). Verworfen für v1, weil:

- Großer Refactor, der existierende Compaction/Memory-Pfade anfasst.
- Datenhoheits-Regel würde aufweichen.
- YAGNI: Single-Agent pro Session ist v1-Reality.

**Stattdessen:** Chat-Persistenz bleibt process-owned. `ChatMessageService`
(vance-shared/chat) bekommt einen Background-Insert-Pfad — oder
äquivalent: die existierende `append(...)`-Signatur wird um Sender-Identity
+ `addressedToAgent`-Flag erweitert, und das Wake-Signal hängt am
`addressedToAgent`-Wert. Konkrete Form wird in Schritt 4 (Routing)
entschieden, wenn der reale WS-Receive-Pfad gefunden ist.

Speichermäßig dieselbe `chat_messages`-Collection, dieselbe Message-Sequenz,
zusätzliche Felder auf `ChatMessageDocument` (siehe Schritt 1a ✅):
`senderUserId`, `senderDisplayName`, `addressedToAgent` (default `true`
für Rückwärtskompatibilität — alle Legacy-Turns + alle ASSISTANT/SYSTEM-Turns
bleiben „addressed").

### 3.3 Routing im WS-Receive-Pfad

**Offen:** der konkrete Inbound-Handler für User-Chat-Frames sitzt nicht
in `SessionChatBootstrapper` (dort nur Process-Bootstrap). Der reale
Handler ist noch zu lokalisieren — vermutlich engine-spezifisch (Eddie /
Cortex) oder im `vance-brain/ws/handlers`-Bereich. Wird in Schritt 4
gefunden und benannt.

Logik ist unabhängig von der genauen Klasse — Mode ist **abgeleitet**,
nicht persistiert, entschieden zum Zeitpunkt des Message-Receive:

```
boolean collabActive = session.isAllowMultipleClients()
                       && activeConnections(sessionId).size() > 1;
boolean addressed = !collabActive || mentionsAgent(msg);

chatMessageService.append(   // erweiterte Signatur — siehe §3.2
    processId, role, text,
    senderUserId, senderDisplayName,
    addressed);

if (addressed) {
    thinkProcessService.appendPendingAndWake(processId, msg);
}
broadcastToOtherClients(msg);  // immer, addressed oder nicht
```

Routing-Entscheidung sitzt im Inbound-Handler, **nicht** in der Engine. Der
Engine-Code ändert sich nicht — er liest beim Drain die volle Chat-History
und sieht Background-Turns automatisch im Context.

**Konsequenzen aus dem abgeleiteten Mode:**

- Solo-User in einer `allowMultipleClients=true`-Session erlebt heutiges
  Verhalten (jede Message wakes den Agent). Kein „Mode-Sticking".
- Wenn ein zweiter User joined, kippt das Verhalten ab der nächsten Message
  — der Agent reagiert dann nur noch auf `@ai`. Der Avatar-Stack zeigt
  sofort, dass jemand beigetreten ist — Slack-Erfahrung lehrt: User checken
  das intuitiv. Keine zusätzliche System-Message oder Notification nötig.
- Wenn der zweite User disconnected, kippt es zurück. Background-Turns
  die während der Collab-Phase entstanden sind, bleiben persistiert mit
  `addressedToAgent=false`.

### 3.4 Background-Turns gehen voll in den Context (v1)

Wenn der Agent geweckt wird, sieht er **alle** seit dem letzten Agent-Turn
aufgelaufenen Background-Turns im LLM-Context — keine Vorfilterung. Memory-
Compaction (siehe `specification/public/memory-compaction.md`) läuft heute schon
über die volle History und übernimmt die Größenkontrolle wenn Token-Budget
knapp wird.

Bewusste YAGNI-Entscheidung: ein Background-Limit + Lazy-Pull-Tool wäre eine
Optimierung für einen Fall, den wir nicht gemessen haben. Falls in der
Praxis lange Background-Phasen das initiale Wake teuer machen, kann später
ein Cut-Off + `history_read`-Fallback ergänzt werden — beides existiert
schon (siehe `specification/public/prompts-and-manuals.md` für Lazy-Pull-Pattern;
ein `history_read`-artiges Tool ist heute bereits verfügbar).

### 3.5 Broadcast an alle Session-Clients + Sender-Identity

Bisher 1:1: jede neue Message ist implizit „der User" oder „der Agent" — der
empfangende Client braucht kein Sender-Feld, weil nur zwei Parteien
existieren. Multi-User bricht das. Jede Message braucht jetzt eine **explizite
Sender-Identity** im WS-Frame.

#### Frame-Erweiterung

`WebSocketEnvelope` (vance-api/ws) hat `{ id, replyTo, type, data }`. Die
neuen Sender-Felder kommen in die typisierten **Payload-DTOs** (z.B.
`ChatMessageAppendedData`, `ChatMessageDto` in vance-api/chat), nicht in
den Envelope selbst. So bleibt der generische Envelope unangetastet und
nur die Chat-spezifischen DTOs wachsen:

```
ChatMessageAppendedData (oder ähnlich) bekommt zusätzlich:
  - senderUserId: String?        // null für ASSISTANT/SYSTEM
  - senderDisplayName: String?   // null für ASSISTANT/SYSTEM
  - addressedToAgent: boolean    // server-stamped
```

`ChatRole` (USER / ASSISTANT / SYSTEM, vance-api/chat) bleibt der
Sender-Kategorie-Schlüssel — kein zweites Enum. „Agent" mappt auf
`ASSISTANT`, „System-Notiz" auf `SYSTEM`. `engineName` ist optional und
bereits über andere Kanäle (Process-Metadaten) ableitbar — nicht in den
Frame duplizieren.

Backward-Compat: Felder sind additiv und nullable, alte Clients ignorieren
unbekannte Felder (Jackson-Default). TS-Generierung via
`@GenerateTypeScript` spiegelt die neuen Felder automatisch nach
`@vance/generated`.

#### Broadcast-Pfad

Server-seitig nach Persistierung (§3.2/3.3) sendet der Inbound-Handler
(real-Name in Schritt 4) das Frame an **alle** für diese Session
abonnierten Clients. Voraussetzung dafür ist der Multi-Connection-Refactor
von `SessionConnectionRegistry` (Schritt 1b) — heute hält die Registry
genau eine Connection pro Session. Reuse der existierenden Channel-
Subscription-Mechanik aus `specification/public/live-ws.md`:

- Channel `session` (oder ein dedizierter `chat`-Subchannel — siehe §9.2)
- Subscribe-Key: `sessionId`
- Frame geht raus, sobald die Message-Persistierung commit-bestätigt ist
  (kein „send-before-persist" — sonst kann ein Client eine Message sehen,
  die nach Reconnect aus der History fehlt)

#### Cross-Pod-Broadcast

`specification/public/live-ws.md` hat schon Cross-Pod-Topologie: Chat-Streaming
geht über den internen Tunnel `/internal/{tenant}/ws/chat`. Für
Multi-User-Sessions, in denen Alice auf Pod-A und Bob auf Pod-B sitzt:

- Inbound auf Pod-A persistiert die Message (Mongo ist Single-Source-of-
  Truth, pod-agnostisch).
- Pod-A broadcastet lokal an alle eigenen Subscriber dieser Session.
- Pod-A schickt das gleiche Frame an alle anderen Pods, die mindestens
  einen Subscriber dieser Session halten — Routing über den internen
  Chat-Tunnel oder Redis Pub/Sub (was schon für `documents`-Channel
  benutzt wird, siehe §6.1).

→ **Vor Implementierung im Code prüfen:** existiert die Pod-Subscriber-
Registry pro Session schon? `documents`-Channel hat das (Roster + Pub/Sub-
Subscriber-Set), für `session` ggf. analog aufzubauen.

#### Sender-Identity in der Persistenz-Layer

Die Sender-Identity muss auch im `ChatMessageDocument` (vance-shared/chat)
persistiert sein, sonst sieht der Agent beim Drain nicht, *wer* was gesagt
hat — er bräuchte das für sinnvolle Antworten („Alice fragte ..., Bob
ergänzte ...").

`ChatMessageDocument` hat seit Schritt 1a ✅:
- `senderUserId: String?` (null für ASSISTANT/SYSTEM/Legacy-Turns)
- `senderDisplayName: String?`
- `addressedToAgent: boolean` (default `true`)

Sender-Kategorie kommt aus dem bestehenden `role`-Feld (ChatRole). Kein
zweites Enum.

Der LLM-Context-Render muss den DisplayName vor den User-Turn-Text
prependen: `"Alice: ..."` / `"Bob: ..."`. Sonst kann der Agent die
Sprecher nicht unterscheiden. **Wichtig:** kein Suffix-Hack („...
- Alice"), sondern Präfix in einer Zeile vor dem Content. Halluzinations-
Risiko: das Modell könnte den DisplayName als Teil des Contents
interpretieren. Mitigation in der Prompt-Konvention: dem Modell explizit
sagen, dass User-Turns mit `<DisplayName>:` beginnen und das nicht Teil
der User-Aussage ist.

#### Echo an den Sender — ja oder nein

Wenn Alice eine Message schickt, soll sie sie zurück erhalten? Drei
Optionen:

1. **Server echoed an alle** inkl. Sender → Sender wartet auf Server-Echo
   bevor die Message im eigenen UI erscheint („optimistic off"). Vorteil:
   konsistente Reihenfolge, alle sehen das Gleiche.
2. **Client zeigt optimistisch sofort**, Server echoed an alle anderen.
   Vorteil: schnellere wahrgenommene Latenz. Nachteil: bei Failure muss
   der Client lokal zurückrollen.
3. **Server echoed nicht zurück**, Client zeigt optimistisch. Schnellster
   Pfad, aber kein Konsens-Check.

→ **Empfehlung Option 1** für v1: Konsistenz > wahrgenommene Latenz.
Single-User-Latency ist heute auch nicht „optimistisch", warum sollten
wir's für CollabMode anders machen. Wenn das nervt, später Option 2.

## 4. Wake-Verhalten

`collabActive` = `session.allowMultipleClients && activeConnections > 1`.

| Inbound-Event | `collabActive=false` | `collabActive=true`, addressed | `collabActive=true`, background |
|---|---|---|---|
| User-Message | append + wake | append + wake | append only (background) |
| Tool-Result | append + wake | append + wake | append + wake |
| Inbox-Reply / Scheduler-Tick | append + wake | append + wake | append + wake |
| `ProcessEvent` (Sibling/Child) | append + wake | append + wake | append + wake |

Anders gesagt: **nur** User-Messages ohne Agent-Mention werden bei aktivem
Collab zu Background-Turns. Alles andere wakes den Process wie bisher.

## 5. Prompt-Anpassung (Pebble)

Engine-Default-Prompts bekommen einen neuen optionalen Block:

```pebble
{% if collabActive %}
You're in a multi-user session. Participants right now: {{ participants }}.
{{ mentionedBy }} just addressed you directly. Earlier turns from other
participants are background context — react to {{ mentionedBy }}'s message,
reference earlier turns only if relevant.
{% endif %}
```

Render-Kontext-Variablen (zusätzlich zu existierenden):

- `collabActive: boolean` — abgeleitet aus `allowMultipleClients && connectionCount > 1`,
  zur Render-Zeit ausgewertet
- `participants: List<String>` — DisplayNames aus Presence-Roster
- `mentionedBy: String` — DisplayName des Users der den Mention geschickt hat

Migration: bestehende Recipes (`default`, `arthur`, `eddie`) bekommen den Block
in den Engine-Default-Markdowns unter `prompts/<engine>-prompt.md`. Custom-
Recipes können ihn übernehmen oder weglassen.

## 6. Presence & UI

### 6.1 Reuse Documents-Channel-Mechanik

`specification/public/documents-channel.md` hat bereits Redis-HASH-Roster mit
Heartbeat-TTL und Cross-Pod-Pub/Sub-Fan-Out. Realer Code lebt in
`DocumentSubscriberRegistry` (vance-brain/ws/documents) mit:

- Redis Pub/Sub-Channel `documents.presence`
- Redis-HASH-Key-Prefix `documents:viewers:` (pro Pfad: `vance:{tenant}:documents:viewers:<base64(path)>`)
- TTL 90 s, Heartbeat 30 s
- StoredViewer { editorId, userId, displayName, podId } als Feld-Value

Analoge Implementierung für `session`-Channel:

- Redis Pub/Sub-Channel `session.presence`
- Redis-HASH-Key: `vance:{tenant}:session:roster:<sessionId>`
- Felder pro Editor: `editorId`, `userId`, `displayName`, `podId`, `joinedAt`
- Subscribe/Unsubscribe über `LiveEnvelope.channel=session`

Server pushed bei Roster-Change ein `session.roster`-Frame an alle abonnierten
Clients der Session. Code lässt sich aus `DocumentSubscriberRegistry`
generisch ableiten, ist aber kein 1:1-Copy — Session-Lifecycle ist anders
verdrahtet als Document-Path-Lifecycle.

### 6.2 Web-UI im Cortex-Chat-Editor

- **Avatar-Stack in der Topbar:** 3-4 Avatare sichtbar, Rest als `+N`-Badge
  mit Tooltip. Konsistente Farb-/Initialen-Komposition basierend auf
  `hash(userId)`.
- **@-Mention-Color-Coding** im Backscroll: User-Messages mit konsistenter
  Farbe je `userId`, damit lange Verläufe lesbar bleiben.
- **Typing-Indicator** („Wile tippt..."): lautlos über Session-Channel,
  kein Persist. Slack-Standard, billig, hebt die UI massiv.
- **Keine** Join/Leave-System-Messages im Chat — wäre Noise. Presence-Liste
  oben zeigt's eh.

### 6.3 Session-Settings-Tab

Cortex bekommt im Session-Header eine kleine Settings-Sektion (Owner-only):

- Toggle `allowMultipleClients` (mit Confirm-Dialog falls aktive Mitschauer
  da sind und das Flag auf `false` geschaltet werden soll — die werden dann
  rausgekickt).
- Read-only-Anzeige der Teilnehmer-Liste mit Join-Time.
- Hinweis-Text der den aktuell *abgeleiteten* Mode klar darstellt:
  „Shared, gerade 2 Teilnehmer" / „Shared, du bist allein hier" /
  „Privat, nur du".

## 7. Verhalten in Sonderfällen

### 7.1 Worker-Spawn in Multi-User-Session

Wenn der Agent in einer aktiven Collab-Session einen Worker-Process spawned
(Frankie, Marvin-Sub-Plan, …): Worker gehört zur Session, **alle Status-
Updates broadcasten an alle Clients**. Jeder sieht denselben
`PROCESS_PROGRESS`-Stream, denselben Task-Tree, denselben Worker-Lifecycle.
Bewusste Vereinfachung: kein Per-User-Filter, kein „nur der Mention-Sender
sieht den Worker". Das wäre Spec-Overhead für einen unklaren Use-Case.

### 7.2 Voice-Mode + Multi-User

Voice-Mode (`specification/public/voice-mode.md`) wird heute **per-Turn** auf
`PendingMessageDocument.voiceMode` mitgegeben und vom `PromptContextBuilder`
als `voiceMode`-Pebble-Variable in den Render-Context gelegt — Doc-String:
„flag for the current turn — true when the client expected a TTS-friendly
reply for the most recent USER_CHAT_INPUT in the drain-batch".

In Multi-User-Session greift `voiceMode` damit automatisch so wie er beim
**Mention-Sender** gesetzt war: pingt Alice mit Voice an, ist die Antwort
voice-optimiert. Bob (Text-Mode) sieht dieselbe Antwort, und die Voice-Mode-
Markdown-Konvention (Speak/Show-Trennung über Fenced-Blocks) macht das
darstellbar. **Mixed wird also implizit**: kein Code-Change in Schritt
1-3 nötig, die per-Turn-Semantik trägt das schon. Breitere Multi-User-
Voice-Erfahrung (z.B. per-User-TTS-Routing) kommt mit der nächsten
Voice-Iteration; aktuell nur auf Mini-Deployment und lokal relevant.

## 8. Was bewusst NICHT (v1)

- **AI-zu-AI im selben Chat** (zwei Agents in einer Session). Endless-Loop-Risiko,
  großer Spec-Aufwand. Separates Dokument wenn Bedarf entsteht.
- **Per-User-Conversation-Branching** (jeder User sieht „seine" Sicht).
  Hängt nicht zusammen mit dem Agent-State, sprengt das Memory-Modell.
- **Kick / Ban / Per-Session-ACL.** Membership auf Projekt-Ebene reicht.
- **Cross-Tab-Sync auf demselben User.** Zweiter Tab desselben Users kickt
  ersten — bewusste Vereinfachung.
- **Conversation überlebt Process-Terminierung.** Wenn Primary-Process `done`/
  `stopped` geht, ist die Memory verwaist (gleicher Stand wie heute, nicht
  durch CollabMode verschlimmert).
- **Session-ChatLog als first-class Entity.** Memory bleibt process-owned.
  Refactor verschoben, bis ein konkreter Use-Case ihn erzwingt (Cross-Engine-
  Handoff o.ä.).
- **Mention-Parser-Robustheit.** Eingang ist ein **simpler Regex** —
  `(?i)(?<!\w)@(ai|vance|<engine-name>)(?!\w)`. Kein Code-Block-Awareness,
  keine E-Mail-Lookahead-Tricks, keine Maskierung (`\@ai`). Wer `@ai` in
  einem Code-Snippet schreibt, weckt den Agent — sein Problem v1, dokumentieren
  als „benutze unicode `＠` zur Vermeidung". Robustheit ist v2.

## 9. Offene Fragen

### 9.1 Background-Turn-Compaction

Memory-Compaction läuft heute über die volle History und macht Sliding-Window-
Summaries. Background-Turns landen dort mit drin — fein. Frage: Werden
Background-Turns separat priorisiert in der Compaction? (z.B. „Mensch-zu-Mensch-
Smalltalk darf aggressiver komprimiert werden als Mensch-zu-Agent-Turns".)

v1: keine Sonder-Behandlung. Compaction sieht alle Turns gleich. Wenn das
in Praxis nervt, später separates Compaction-Profile.

### 9.2 Channel-Layout: `session` vs eigener `chat`-Subchannel

Der `session`-Channel im Live-WS-Envelope ist v1 schon produktiv. Frage:
broadcasten wir Chat-Frames darüber, oder ist Chat ein eigener Channel
(`session.chat`)? Vor- und Nachteile beim Code-Sichten klären — eine
Sub-Channel-Aufteilung ist sauberer wenn Chat-Broadcast unabhängig von
Presence-Updates skaliert werden soll.

### 9.3 Wake-Race bei mehreren simultanen Mentions

User A schreibt `@ai foo`, User B parallel `@ai bar`. Beide landen in
`pendingMessages`. Lane-Lock serialisiert den Drain — Agent sieht beide
Messages bei seinem Turn (drain alles, was in der Queue ist). Sollte
unproblematisch sein, aber im Test verifizieren.

### 9.4 Migration der Bestand-`ChatMessageDocument`s

**Erledigt durch sichere Defaults (Schritt 1a):** neue Felder sind nullable
(`senderUserId`, `senderDisplayName`) bzw. haben `addressedToAgent=true`
als Builder-Default. Legacy-Rows lesen sauber zurück, kein Migration-Script
nötig.

LLM-Context-Render muss damit umgehen können: wenn `senderUserId == null`
für einen USER-Turn (Legacy oder Pre-CollabMode), Fallback auf den
`SessionDocument.userId` (= Owner). Das ist eine read-time-Logik im
Render, kein DB-Backfill.

## 10. Implementierungs-Reihenfolge

**1a. Datenmodell ✅ (implementiert 2026-06-25)**
   - `SessionDocument.allowMultipleClients` (default `false`, Opt-in
     beim Caller statt im Service — Hub bleibt damit privat).
   - `ChatMessageDocument` + `senderUserId` (nullable),
     `senderDisplayName` (nullable), `addressedToAgent` (default `true`).
     Keine Migration nötig — Defaults sind backward-safe.
   - Kein neues `ChatSenderKind`-Enum (ChatRole ist SoT).
   - 11 Unit-Tests, vance-shared 646/646 grün, vance-brain kompiliert.

**1b. `SessionConnectionRegistry`-Refactor + Accept/Reject ✅ (implementiert 2026-06-26)**
   - Neue interne Struktur `Map<sessionId, List<ConnectionEntry>>`,
     `ConnectionEntry { userId, editorId, wsSession }`.
   - Neue API: `register(sessionId, userId, editorId, ws, allowMultiple)
     → RegisterResult { outcome, kicked }` mit Outcomes `ACCEPTED` /
     `KICKED_OLD` / `REJECTED`. Reject greift, wenn das Flag `false` ist
     und ein **anderer** User schon verbunden ist; gleichen User wirft
     der kick-old-Pfad raus.
   - `unregister(sessionId, editorId)` für per-Connection-Close,
     `unregisterAll(sessionId)` als Wipe.
   - Legacy `find(sessionId)` bleibt erhalten (gibt erste Connection
     zurück), neue `findAll(sessionId)` für Multi-User-Broadcast.
     `connectionCount(sessionId)` als kompakter Mode-Indikator.
   - Statischer Helper `SessionConnectionRegistry.closeKicked(result)`
     closed die rausgeworfene WS mit `CloseStatus.POLICY_VIOLATION`.
   - Caller umgestellt: `SessionCreateHandler`, `SessionResumeHandler`,
     `SessionBootstrapHandler` (mit Reject-Behandlung — 409 zurück),
     `VanceWebSocketHandler.afterConnectionClosed` (per-editorId-unregister),
     `SessionUnbindHandler` (per-editorId, Multi-User-safe).
   - 10 neue Unit-Tests, vance-brain 3088/3088 grün, voller `mvn install`
     auf vance ohne Fehler.

   **Was 1b bewusst NICHT macht:** die Mongo-seitige Session-Bind-Semantik
   (`SessionDocument.boundConnectionId`, `tryBind`, `unbind`) ist
   weiterhin single-binding. In Multi-User-Sessions hängen die zusätzlichen
   Connections an der Registry, aber nicht am Mongo-Bind. Folge: schließt
   die *erste* Connection, ruft `afterConnectionClosed` `sessionService.unbind`
   und löst den ursprünglichen `onDisconnect`-Lifecycle aus, obwohl noch
   andere Clients zuschauen. Sauber zu lösen ist das mit einer
   Bind-Holder-Eskalation (zweite Connection übernimmt Mongo-Bind),
   das gehört aber in einen eigenen Schritt, sobald der Broadcast-Pfad
   (Schritt 3) live ist.
**2. Frame-Format ✅ (implementiert 2026-06-26)**
   - `ChatMessageAppendedData` (Push) und `ChatMessageDto` (Pull/Replay)
     in vance-api/chat um `senderUserId` (nullable), `senderDisplayName`
     (nullable), `addressedToAgent` (boolean, `@Builder.Default = true`)
     erweitert.
   - Fünf Builder-Callsites umgestellt: `ChatMessageNotificationDispatcher`,
     `ChatHistoryController.toDto`, `ProcessSteerHandler.toDto`,
     `ProcessCreateHandler.toDto`, `SessionCreateHandler.pushAppendedMessages`,
     `EddieChatFrameHandler.forwardVerbatim` (Forward reicht die Felder
     1:1 durch). Alle übernehmen die Werte direkt von
     `ChatMessageDocument`.
   - TS-Generation läuft sauber durch — `senderUserId?: string`,
     `senderDisplayName?: string`, `addressedToAgent: boolean` in
     `repos/vance/client/packages/generated/src/chat/`.
   - vance-brain 3088/3088 grün, voller Reactor-Build inkl. addons grün.
   - Web-UI-Anbindung der neuen Felder kommt in Schritt 8 (Cortex-UI).

**3. Broadcast-Pfad ✅ (implementiert 2026-06-26)**
   - `SessionConnectionRegistry.findForUser(sessionId, userId)` ergänzt
     — user-scoped Push für Notification-Pfade, die in Multi-User-
     Sessions nicht über User-Grenzen leaken dürfen.
   - `ClientEventPublisher.publish(...)` schickt jetzt an *alle*
     Connections der Session (`findAll`). Used by PROCESS_PROGRESS,
     NOTIFY, Stream-Chunks — alles session-wide.
   - `ChatMessageNotificationDispatcher.onChatMessageAppended` macht
     mode-abhängiges Routing: bei genau einer Connection (Solo) wird
     der USER-Echo geskipped (heutiges Verhalten); bei >=2 Connections
     wird auch USER broadcastet. Der Sender filtert sein eigenes Echo
     client-seitig via `senderUserId == localUserId`. ASSISTANT/SYSTEM
     broadcasten immer.
   - `WsNotificationChannel.findActiveWsSessions` nutzt `findForUser`
     statt `find` — Inbox-Notifications gehen nur an die Connection
     des Empfänger-Users, nicht an Mit-Teilnehmer in shared Sessions.
   - `BrainTransferService` bewusst NICHT angefasst — Brain-↔-Foot
     File-Transfer ist ein Foot-only-Use-Case, Multi-User-Sessions
     laufen nicht mit Foot-Profile. Wenn das Profile-Mix später kommt,
     eigener PR.
   - 7 neue Unit-Tests (2x findForUser, 5x dispatcher mode-dependent
     routing), vance-brain 3095/3095 grün, voller Reactor-Build grün.

   **Was 3 bewusst NICHT macht:** Bind-Holder-Eskalation
   (`SessionDocument.boundConnectionId` bleibt single-binding). Wenn
   die *erste* Connection schließt, läuft weiter
   `sessionService.unbind` + `onDisconnect`-Lifecycle, obwohl andere
   Clients noch zuschauen. Eigener Schritt 3b — gehört zur Mongo-
   Bind-Lifecycle-Sphäre und braucht eigene Tests.

**4. Routing ✅ (implementiert 2026-06-26)**
   - Realer Receive-Handler: `ProcessSteerHandler` (`vance-brain/ws/handlers`),
     `MessageType.PROCESS_STEER`. Sitzt vor der `LaneScheduler.submit` /
     `ProcessEventEmitter.runTurnNow`-Kette.
   - Neuer Helper `ChatMentionParser` (vance-brain/chat): simpler Regex
     `(?<!\w)@<name>(?!\w)` mit case-insensitiver Whitelist
     (`ai`, `vance`, plus die hardcoded Engine-Namen Arthur, Eddie,
     Ford, Hactar, Jeltz, Frankie, Marvin, Slartibartfast, Trillian,
     Vogon, Zaphod). `@here`/`@all` werden bewusst NICHT als
     Agent-Mention behandelt — sie sind Mensch-zu-Mensch-Broadcast-
     Marker. Keine Code-Block-Awareness (v1-Limitation, dokumentiert).
   - `ProcessSteerHandler` injected `SessionService` +
     `SessionConnectionRegistry`, leitet `collabActive` =
     `session.isAllowMultipleClients() && connectionCount > 1` zur
     Receive-Zeit ab.
   - **Background-Pfad** (collabActive && !addressed): direkt
     `chatMessageService.append(ChatMessageDocument)` mit role=USER,
     senderUserId/senderDisplayName aus `ConnectionContext`,
     `addressedToAgent=false`. Kein `pendingMessages.append`, kein
     Lane-Wake, kein Engine-Turn. Reply ist sofort die unveränderte
     Process-Status (für Symmetrie mit dem Addressed-Reply).
   - **Addressed-Pfad** (solo oder mention): bestehende Logik
     unverändert, ABER `SteerMessage.UserChatInput` durchgereicht
     mit dem neuen `fromUserDisplayName`-Feld aus `ctx.getDisplayName()`.
     Engine-Mapper-Update kommt in Schritt 5.
   - `SteerMessage.UserChatInput` record um `fromUserDisplayName`
     (nullable) erweitert, drei Backward-Compat-Constructors
     decken die existierenden Caller (Zaphod, Vogon, ProcessSteerTool,
     ProcessRunTool, TrillianSession*Tool, Tests, …).
   - 11 neue ChatMentionParser-Tests, vance-brain 3106/3106 grün,
     voller Reactor-Build grün.

   **Was 4 bewusst NICHT macht:** Engine-Mapper-Updates für
   senderUserId/senderDisplayName auf dem ChatMessageDocument im
   addressed-Pfad (Arthur Zeile 732, plus Eddie/Trillian/etc.) — die
   sind Schritt 5 zusammen mit dem DisplayName-Präfix im Render.
   SteerMessageCodec (encode/decode für persistente Pending-Queue)
   überträgt das neue Feld noch nicht — bei einem Pod-Restart geht
   `fromUserDisplayName` heute verloren (Engine fällt auf
   userId-Fallback zurück). Auch das ist Schritt-5-Aufgabe.

**5. Memory-Read ✅ (implementiert 2026-06-26)**
   - Zentraler Helper `ChatHistoryRenderer.toLangchain(ChatMessageDocument)`
     (vance-brain/chat): USER-Turns mit `senderDisplayName` werden mit
     `"<DisplayName>: "` präfixiert; legacy ohne Name passt content
     unverändert durch (1:1-Erhalt). ASSISTANT/SYSTEM verbatim.
   - Vier Engines auf den Helper umgestellt — Arthur, Eddie, Ford,
     Frankie. Ihre individuellen `toLangchain`-private-statics rufen
     jetzt den zentralen Helper.
   - `PendingMessageDocument.fromUserDisplayName` (vance-shared) +
     `SteerMessageCodec` encode/decode → das DisplayName-Feld überlebt
     den Mongo-Persist-Roundtrip, ein Pod-Restart verliert die
     Attribution nicht mehr.
   - Engine-Mapper (Arthur Zeile 730+, Eddie Zeile 849+) setzt jetzt
     `senderUserId` und `senderDisplayName` auf das persistente
     `ChatMessageDocument`, wenn aus `SteerMessage.UserChatInput`
     drained.
   - 9 neue Unit-Tests (6× ChatHistoryRenderer mit Display-Name-Präfix
     und Edge-Cases; 3× SteerMessageCodec Roundtrip für
     `fromUserDisplayName`). vance-brain 3115/3115 grün, vance-shared
     646/646 grün, voller Reactor-Build grün.

   **Was 5 bewusst NICHT macht:** Andere Engines (Ford, Frankie,
   Trillian, Vogon, Zaphod, Slartibartfast) persistieren USER-Turns
   noch ohne Sender-Identity in ihrem internen Pfad — sie nutzen den
   neuen Renderer aber zumindest auf der Read-Seite. In Multi-User-
   Sessions ist der Primary-Process meistens Arthur oder Eddie, so
   dass das v1-Scope nicht hart einschränkt. Worker-Engines bekommen
   das Update bei Bedarf nachgeschoben.

**3b. Bind-Holder-Eskalation ✅ (implementiert 2026-06-26)**
   - `SessionService.tryEscalateBind(sessionId, fromEditorId, toEditorId)`
     mit atomic-update auf `boundConnectionId` — Mongo-Lock geht
     vom ausgehenden Editor zu einem Überlebenden, sonst Race-safe.
   - `SessionConnectionRegistry.firstEntry(sessionId)` für die
     Auswahl des Überlebenden.
   - `VanceWebSocketHandler.afterConnectionClosed` versucht zuerst
     Eskalation und überspringt `onDisconnect` wenn erfolgreich;
     erst wenn keine Survivors → bestehender unbind + onDisconnect-
     Pfad.
   - 2 Unit-Tests (SessionServiceEscalateBindTest).

**6. Prompt-Render ✅ (implementiert 2026-06-26)**
   - `ConnectionEntry` um `displayName` erweitert; `register(...)`
     hat eine Overload mit DisplayName-Argument, Caller (SessionCreate/
     Resume/Bootstrap) reichen `ctx.getDisplayName()` durch.
   - `SessionConnectionRegistry.participantDisplayNames(sessionId)`
     für das `participants`-Pebble-Variable.
   - Neuer Service `CollabContextResolver` (vance-brain/chat): kapselt
     `SessionService + SessionConnectionRegistry`, gibt zur Render-Zeit
     `CollabContext { active, participants, mentionedBy }` zurück.
   - `PromptContextBuilder` um `collabActive(boolean)`, `participants(List)`,
     `mentionedBy(String)` erweitert.
   - Arthur + Eddie ziehen `mentionedBy` aus der letzten `UserChatInput`
     des Drain-Batches und befüllen den PromptContext.
   - `arthur-prompt.md` und `eddie-prompt.md` bekommen einen
     `{% if collabActive %}`-Block mit Hinweis auf DisplayName-
     Präfix und mentionedBy-Adressierung.

**7. Presence-Channel ✅ (implementiert 2026-06-26)**
   - Neue DTOs `SessionParticipantDto` + `SessionRosterData` in
     vance-api/session, TS-Generierung läuft.
   - Neuer MessageType `SESSION_ROSTER`.
   - `SessionConnectionRegistry` feuert `SessionRosterChangedEvent`
     nach jeder register/unregister/unregisterAll. Application-Event-
     basiert, kein zirkuläres DI.
   - Neuer `SessionRosterBroadcaster` (async @EventListener) baut
     aus dem Live-Registry-Snapshot eine `SessionRosterData` und
     pushed `session-roster` an alle Connections der Session.
   - 5 Unit-Tests (SessionRosterBroadcasterTest).

   **v1-Limitation:** In-Process only. Cross-Pod-Roster (à la
   `DocumentSubscriberRegistry` mit Redis-HASH + Pub/Sub) kommt
   wenn Sessions selbst Cross-Pod werden — heute serviert ein Pod
   genau eine Session.

**8. Cortex-UI ✅ (Drop-in vorbereitet 2026-06-26)**
   - `@vance/generated` re-exportiert `SessionParticipantDto` und
     `SessionRosterData` (index.ts erweitert).
   - Composable `useSessionRoster(sessionId)` in
     `cortex/composables/` — subscribed an `session-roster`-Frames,
     hält reaktiv die `participants[]`-Liste.
   - Komponente `SessionParticipants.vue` in `cortex/components/`:
     Avatar-Stack mit Initialen, deterministischer Farbpalette pro
     `userId`, +N-Overflow-Badge, Tooltips mit Full-Name. Versteckt
     sich automatisch bei Solo-Sessions.
   - ChatComposer local-echo + ChatView push-Pfad reichen die neuen
     Sender-Felder (`senderUserId`/`senderDisplayName`/
     `addressedToAgent`) durch.
   - `pnpm -r build` läuft sauber.

   **v1-Limitation:** Composable + Component sind drop-in-fertig,
   sind aber NOCH NICHT in `EditorApp.vue` / `CortexChatPanel.vue`
   eingehängt. Color-Coding der Chat-Backscroll-Bubbles per
   `senderUserId`, Typing-Indicator und Settings-Tab mit
   `allowMultipleClients`-Toggle sind weiter offen — geplant für
   die nächste Frontend-Iteration auf Basis von User-Feedback.

**9. End-to-End-Tests ✅ (Component-Level abgedeckt 2026-06-26)**
   Statt eines vollen Brain+Foot+Mongo-E2E in `qa/ai-test/` (kostet
   eine Test-Klasse mehrere Sekunden Bootup) liefert v1 eine breite
   Component-Level-Suite:
   - `SessionDocumentMultiClientTest` (3 Tests) — Flag-Defaults +
     Builder-Opt-in
   - `ChatMessageDocumentSenderTest` (4 Tests) — neue Sender-Felder
     + Default `addressedToAgent=true`
   - `SessionConnectionRegistryTest` (12 Tests) — Multi-Connection-
     Tracking, Kick-Old, Reject, findForUser, snapshotEntries
   - `ChatMessageNotificationDispatcherTest` (5 Tests) — Mode-
     abhängiges Broadcast: Solo skipped USER, Multi broadcastet
   - `ChatMentionParserTest` (11 Tests) — Mention-Regex Edge-Cases
   - `SteerMessageCodecDisplayNameTest` (3 Tests) — DisplayName-
     Roundtrip durch Mongo-Pending-Queue
   - `ChatHistoryRendererTest` (6 Tests) — DisplayName-Präfix-
     Rendering + Pass-through-Verhalten
   - `SessionServiceEscalateBindTest` (2 Tests) — Atomic-Update für
     Bind-Holder-Eskalation
   - `SessionRosterBroadcasterTest` (5 Tests) — Roster-Fan-Out

   Gesamt **51 neue Unit-Tests**. vance-brain 3120/3120 grün,
   vance-shared 648/648 grün, voller Reactor inkl. Addons grün,
   `pnpm -r build` grün.

   Full-E2E in `qa/ai-test/` bleibt ein Folge-Item: zwei Foot-
   Subprocesses gegen dieselbe Brain-Session-Bind via realer
   WebSocket + Mongo-Testcontainer. Sinnvoll, sobald die Cortex-UI
   eingehängt ist und der erste Real-Smoke-Test schmerzt.

Jeder Schritt war ein eigener Commit. **Nicht** als Sammel-Refactor.

## 11. Abgrenzung zu existierenden Specs

- `specification/public/architektur-scopes-clients.md` — Scope-Hierarchie unverändert.
  CollabMode ist eine Session-Property, keine neue Scope-Ebene.
- `specification/public/documents-channel.md` — Presence-Mechanik wird wiederverwendet.
- `specification/public/memory-compaction.md` — Background-Turns landen in der
  normalen Compaction. Kein Sonder-Pfad v1.
- `specification/public/think-engines.md` — Engine-Lifecycle unverändert.
- `specification/public/voice-mode.md` — `voiceMode` bleibt per-Client. CollabMode
  ändert daran nichts; gemischte Voice/Text-Teilnehmer akzeptiert (siehe §7.2).
- `specification/public/arthur-engine.md`, `eddie-engine.md`, …— Default-Prompts
  bekommen den CollabMode-Pebble-Block. Engine-Code unangetastet.

## 12. Nach v1 — was als nächstes naheliegt

- Per-Session-ACL (wenn jemand fragt)
- Mehrere Agents pro Session (komplexes Spec-Thema, eigener Wurf)
- Session-ChatLog-Refactor (wenn Cross-Engine-Hand-off mit erhaltener
  Conversation gefordert wird)
- Background-Cut-Off + Lazy-Pull-Tool, **wenn** Token-Kosten in Praxis nerven
- Mention-Parser-Robustheit (Code-Block-Awareness, E-Mail-Schutz, Maskierung)
