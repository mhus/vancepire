# Vancetope — WebSocket-Protokoll

> Chat-Frame Wire-Format (`WebSocketEnvelope`) zwischen lokalen Clients (CLI, Desktop, Mobile) und dem Vancetope Brain. **Dieses Dokument beschreibt nur den inneren Frame** — das äußere Multi-Channel-Envelope, die Endpunkt-Topologie und das Cross-Pod-Routing leben in [live-ws](live-ws.md). Frames, wie hier beschrieben, sind das `payload`-Feld der `LiveEnvelope` mit `channel="session"`.
> Siehe auch: [live-ws](live-ws.md) (Multi-Channel-Wrapper, Endpoints, Cross-Pod-Tunnel), [architektur-scopes-clients](architektur-scopes-clients.md) (Sessions, Client-Modell), [client-protokoll-erweiterbarkeit](client-protokoll-erweiterbarkeit.md) (externe Clients, Robot, MCP), [java-cli-modulstruktur](../java-cli-modulstruktur.md) §2.1 (wo die Message-Klassen leben), identity-credentials (Accounts, OAuth2 → JWT).
> Status: v1 produktiv (Live-WS-Refactor 06/2026 wickelt das hier beschriebene Format in die `LiveEnvelope.session`-Channel ein — der innere Frame bleibt unverändert).

---

## 1. Grundlagen

### Verbindung

- Transport: WebSocket (text frames, JSON-Payload)
- Default-URL: `ws://host:port/brain/{tenant}/ws` bzw. `wss://...` in Production. Der Tenant steht im Pfad, damit der AccessFilter Pfad-Tenant gegen JWT-Tenant kreuzprüfen kann.
- Encoding: UTF-8
- Jeder Frame auf diesem Endpunkt ist eine [`LiveEnvelope`](live-ws.md) `{channel, sessionId, payload}`; alles, was unten in diesem Dokument beschrieben ist, ist die Form des **`payload`**-Felds bei `channel="session"`.
- Eine WebSocket-Connection kann an max. eine Session gebunden sein; die Bindung geschieht explizit per `session-create` / `session-resume` nach dem Handshake (siehe [architektur-scopes-clients](architektur-scopes-clients.md) §2). Eine Session hat max. 1 aktive Connection **pro User** — bei `SessionDocument.allowMultipleClients=true` koexistieren Verbindungen verschiedener User im selben Roster (siehe [multi-user-sessions](../multi-user-sessions.md)). Der Mongo-Bind bleibt single-binding; sekundäre Teilnehmer leben nur in der in-memory `SessionConnectionRegistry`.

### Namenskonvention

Im Gegensatz zum nimbus-Protokoll werden **ausgeschriebene Keys** verwendet. Performance ist hier nicht kritisch (persönliches Think Tool, zweistellige Connection-Zahl), dafür gewinnt Lesbarkeit in Logs, in generiertem TypeScript und bei Protokoll-Debugging.

- **lowerCamelCase** für alle Field-Namen
- Englische Begriffe
- Keine Abkürzungen in den JSON-Keys (`type` statt `t`, `data` statt `d`)
- Zeitangaben sind Unix-Millis (`long`), Felder enden auf `Timestamp` oder `At`
- IDs sind Strings mit typischem Prefix: `sess_...`, `usr_...`, `eng_...`, `proj_...`

### Envelope

Jede Nachricht folgt einem einheitlichen Envelope:

```json
{
  "id": "string (optional)",
  "replyTo": "string (optional)",
  "type": "string (required)",
  "data": { ... }
}
```

| Feld | Wer setzt | Zweck |
|------|-----------|-------|
| `type` | Sender | Nachrichtentyp (siehe Typen-Katalog) |
| `data` | Sender | Payload, typ-spezifisch |
| `id` | Sender einer **Anfrage** | Request-ID zur Korrelation mit Response. Eindeutig pro Connection |
| `replyTo` | Sender einer **Antwort** | Trägt den `id`-Wert der ursprünglichen Anfrage |

**Regeln:**

- Eine Nachricht ohne erwartete Antwort kann `id` weglassen (fire-and-forget, z.B. Status-Broadcast vom Server)
- Eine Antwort muss `replyTo` setzen
- `id` und `replyTo` werden nicht gleichzeitig an derselben Nachricht gesetzt (entweder Anfrage oder Antwort — nicht beides)
- Die Kombination aus Connection + `id` muss innerhalb einer Session eindeutig sein

---

## 2. Authentifizierung

Authentifizierung passiert **beim WebSocket-Handshake** über einen **JWT** (JSON Web Token). Es gibt **keine** `login`-Nachricht auf dem WebSocket — ohne gültigen JWT lehnt der Server die HTTP-Upgrade-Anfrage mit HTTP 401 ab, es kommt also gar nicht erst zu einer WebSocket-Connection.

Den JWT holt sich der Client über einen separaten OAuth2-/Password-Flow gegen den Brain (REST, außerhalb dieses Protokolls — siehe identity-credentials §2). Der WebSocket weiß nur noch: „JWT vorzeigen oder Tür bleibt zu".

### Handshake-Request

Der Client schickt beim HTTP-Upgrade folgende Header:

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

| Header | Pflicht | Beschreibung |
|--------|---------|-------------|
| `Authorization: Bearer <jwt>` | ja | Signierter JWT, mindestens `sub` und `exp` Claims |
| `X-Vancetope-Profile` | nein (default `web`) | Offener String, Shape `^[a-z][a-z0-9_-]{0,31}$` |
| `X-Vancetope-Client-Version` | ja | SemVer des Clients, für Kompatibilitäts-Checks |
| `X-Vancetope-Client-Name` | nein | Optionaler Client-Identifier (Logs/UI) |
| `X-Vancetope-Client-Context` | nein | JSON-`ClientContext` (Plattform des Clients) — siehe unten |

Header und Query-Parameter sind äquivalent — Browser-Clients können keine Custom-Header auf den WS-Upgrade legen und nutzen `?profile=`, `?clientVersion=`, `?name=`, `?clientContext=` als Fallback.

**`X-Vancetope-Client-Context` — Plattform-Info für exec-fähige Clients.** CLI-Clients (`vance-foot`) legen beim Upgrade ein JSON-serialisiertes `de.mhus.vance.api.ws.ClientContext` (`os` / `arch` / `shell` / `cwd` / `sandboxEnabled` / `timezone`) auf diesen Header. Der Server parst es in den `ConnectionContext` (handshake-final, wie die Identität); ein fehlender oder defekter Wert wird ignoriert und bricht den Handshake **nie** ab. Zweck: Engines injizieren daraus für Turns mit gebundener Client-Verbindung einen dynamischen `## Environment`-System-Block, damit das LLM seine `client_exec_run`/`client_file_*`-Aufrufe im richtigen Command-Dialekt erzeugt (POSIX `sh` vs. Windows `cmd.exe`) statt bash zu unterstellen. **Ephemer, kein Setting** — die Info ist pro Verbindung, ändert sich pro Start (cwd, Sandbox-Toggle) und fehlt bei headless-Turns; das persistente `display.timezone`-Setting bleibt die Quelle der Wahrheit fürs Datum, das `timezone`-Feld hier ist nur mitgeführt (v1 ungenutzt). Browser können den Header nicht setzen — die Desktop-App (Facelift) liefert denselben Context als urlencodierten JSON-Query-Parameter `?clientContext=`, serverseitig identisch geparsed (siehe [desktop-agent-tools](desktop-agent-tools.md) §7). Ein reiner Browser-Tab sendet beides nicht — er treibt kein `client_exec_run`.

**Profile ist ein offener String, kein Enum.** Der Server prüft nur die Form. Identität wird nicht validiert — was bei einem unbekannten Profilnamen passiert, entscheidet ausschließlich der Recipe-Resolver. Die kanonischen Werte sind in `de.mhus.vance.api.ws.Profiles` als String-Konstanten gepflegt; Vollform und Erweiterbarkeit siehe [client-protokoll-erweiterbarkeit](client-protokoll-erweiterbarkeit.md) §2.1a.

**Kanonische Werte:**

| Wert | Bedeutung | Lokale Tools |
|------|-----------|--------------|
| `foot` | Java CLI (`vance-foot`, Picocli + JLine) | Voll (Shell, Filesystem) |
| `desktop` | Facelift-Desktop-App (Electron, „Vancetope“) — lädt die Web-UI in Account-WebViews und stellt die Electron-Bridge bereit | Nur über die Bridge + lokale Freigabe: `client_file_*`/`client_exec_*` ([desktop-agent-tools](desktop-agent-tools.md)) |
| `web` | Browser-UI (`@vance/vance-face`, Chat-Editor) — Wire-Default | Keine — Web-Clients registrieren keine `client-tool-*` |
| `mobile` | PWA / Native App (später) | Eingeschränkt |
| `daemon` | Reservierter Name für `vance-foot -d` Headless-Mode (geplant). Aktuell ohne Sondereffekt | — |

Die Web-UI ist **eingeschränkter** WebSocket-Client: Der **Chat-Editor** verbindet sich per WS (Live-Stream + Steering), alle übrigen Editoren bleiben REST-only (siehe `web-ui.md` §3–§4). Web-Clients registrieren **UI-State-Tools** per `client-tool-register` (`doc_get_selection`, `cortex_get_active_tab`, `cortex_open_file`, …) — die **File-/Exec-Familien** (`client_file_*`, `client_exec_*`) kommen aus einer Foot oder aus der Desktop-App („Vancetope“, über die Electron-Bridge) — niemals aus einem Browser-Tab ([desktop-agent-tools](desktop-agent-tools.md)).

**`client-tool-register` ersetzt pro `source`-Gruppe.** Eine Verbindung kann mehrere Tool-Provider tragen — die Desktop-App registriert ihre Agent-Tools (`source: "desktop"`) und die Web-UI ihre UI-State-Tools (`source: "chat"`) über denselben Socket. Eine erneute Registrierung vom selben Editor ersetzt deshalb nur die `source`-Gruppen, die sie deklariert; Tools anderer Gruppen überleben. Clients mit einer flachen Liste ohne `source` (Foot) behalten das alte Verhalten: ihre erneute Registrierung ersetzt ihre Gruppe komplett. Ein anderer Editor ersetzt den ganzen Session-Eintrag.

**Der `client-tool-invoke` wird vom besitzenden Provider beantwortet.** Eine Verbindung mit mehreren
Providern (Desktop-App: Agent-Tools + UI-State-Tools) beantwortet jeden Invoke **genau einmal** — jeder
Client-Tool-Service antwortet nur die Tools, die er selbst registriert hat, und bleibt sonst still.
Ein Tool ohne antwortenden Owner läuft auf das Invocation-Timeout des `ClientToolSource`.

Welcher Tool-/Manual-/Prompt-Satz an einer Conversation hängt, entscheidet der **Recipe-Profile-Block** ([recipes](recipes.md) §6a) — Profile ist hier der Discriminator für diesen Block.

### JWT-Claims

Der Server validiert Signatur und `exp` (Ablaufzeit). Gelesen werden:

| Claim | Typ | Pflicht | Beschreibung |
|-------|-----|---------|-------------|
| `sub` | string | ja | User-/Account-ID (`usr_...` bzw. `acc_...`) |
| `exp` | number | ja | Ablaufzeit (Unix-Sekunden) |
| `iat` | number | nein | Ausstellungszeit |
| `iss` | string | nein | Issuer; wird geprüft, wenn serverseitig konfiguriert |
| `name` | string | nein | Display-Name des Users |
| `tid` | string | nein | Tenant-ID (`tnt_...`). In v1 ignoriert; in v2+ verpflichtend |

Der JWT trägt **nur** Identität. Profile, Client-Version und Client-Name leben in den Handshake-Headern (resp. URL-Query), weil sie pro Connection variieren und nicht Teil der Identität sind. Session-Bindung ist kein Handshake-Konzern mehr — sie passiert explizit per `session-create` / `session-resume` auf der offenen WebSocket-Verbindung.

### Handshake-Fehler

Der Server bricht den Upgrade mit einem HTTP-Status ab, der im WebSocket-Handshake-Response transportiert wird:

| Status | Ursache |
|--------|---------|
| **401 Unauthorized** | `Authorization`-Header fehlt, Token ungültig signiert, Token abgelaufen, Issuer-Mismatch |
| **400 Bad Request** | `X-Vancetope-Client-Version` fehlt; oder `X-Vancetope-Profile` verletzt das Shape-Pattern |
| **403 Forbidden** | JWT gültig, aber Account gesperrt oder Tenant nicht erlaubt |

Der Client erkennt die Fehlersituation am HTTP-Status — eine WebSocket-Verbindung wird in diesen Fällen nicht etabliert.

### Server → Client: `welcome`

Erste Nachricht, die der Server nach erfolgreichem Handshake schickt. Der Client darf **vorher** keine Nachrichten senden (außer `ping`-Frames werden vom Server bis zum `welcome` nicht beantwortet — das ist aber ein Randfall).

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

Die Connection startet **ohne** gebundene Session — bevor der Client einen session-pflichtigen Befehl schickt, muss er eine Session via `session-create` oder `session-resume` binden.

| Feld | Typ | Beschreibung |
|------|-----|-------------|
| `userId` | string | Interne User-ID (aus JWT `sub`) |
| `displayName` | string | Anzeigename (aus JWT `name` oder Account-Profil) |
| `tenantId` | string | In v1 immer `tnt_default`, reserviert für v2+ |
| `server.version` | string | SemVer des Brain |
| `server.protocolVersion` | int | Integer-Version des Wire-Protokolls. Aktuell `1`. Inkompatible Änderung → neue Version |
| `server.pingInterval` | int | Sekunden zwischen erwarteten `ping`-Messages (siehe §3) |
| `server.capabilities` | string[] | Feature-Flags, die der Server unterstützt. Der Client kann optionale Features daran gaten |

---

## 3. Ping / Pong

Hält die Connection am Leben und misst Latenz.

### Client → Server: `ping`

```json
{
  "id": "ping_17",
  "type": "ping",
  "data": {
    "clientTimestamp": 1745440800000
  }
}
```

### Server → Client: `pong`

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

**Regeln:**

- Client sendet `ping` alle `server.pingInterval` Sekunden (aus `welcome`)
- Bleibt länger als `pingInterval + 10s` kein `ping` aus, schließt der Server die Connection
- Der Client kann aus `serverTimestamp - clientTimestamp` grob die Einweg-Latenz berechnen
- `pong` ist rein ein ACK — der Server kann die Session-Aktivität auch aus anderen Nachrichten ableiten, muss aber jedes `ping` beantworten

---

## 4. Logout

### Client → Server: `logout`

```json
{
  "type": "logout",
  "data": {}
}
```

Der Client beendet die Session **explizit**. Die Session wird serverseitig geschlossen, nicht nur die Connection. Ein späteres `session-resume` mit derselben `sessionId` schlägt mit `404` fehl.

**Abgrenzung:** Einfaches Schließen der WebSocket-Connection (ohne `logout`) beendet die Session **nicht** — der Client kann sich später auf einer neuen Connection mit derselben `sessionId` per `session-resume` (und gültigem JWT) wieder anbinden. Das ist der übliche Fall beim CLI-`exit` (Connection wird geschlossen, Session läuft weiter bis Server-Timeout).

Nach `logout` schließt der Server die Connection, eine Antwort ist nicht erforderlich.

---

## 5. Error-Modell

`errorCode` folgt HTTP-Semantik, auch wenn der Transport WebSocket ist:

| Range | Bedeutung | Beispiele |
|-------|-----------|-----------|
| 400 | Bad Request — Nachricht formal ungültig | Pflichtfeld fehlt, unbekannter `type`, `data` nicht parsbar |
| 401 | Unauthorized — laufender JWT während der Session ungültig geworden | Server widerruft die Session mit `error` und schließt |
| 403 | Forbidden — authentifiziert, aber keine Berechtigung | Operation gehört zu anderem User, Tenant gesperrt |
| 404 | Not Found | referenzierte Ressource (Think-Process, Projekt, Task) existiert nicht |
| 409 | Conflict | Konflikt mit aktuellem Zustand, z.B. Think-Process bereits gestartet |
| 500 | Internal Server Error | unerwarteter Server-Fehler |

`errorMessage` ist ein für Logs gedachter Text — **nicht** für Endnutzer-Anzeige (der Client soll selbst Meldungen aus dem `errorCode` ableiten und lokalisieren).

Allgemeine Fehler-Nachricht (wenn eine Anfrage fehlschlägt und es keinen typ-spezifischen `*Response` gibt):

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

**Hinweis:** Auth-Fehler beim Connection-Aufbau kommen **nicht** als `error`-Nachricht, sondern als HTTP-Status vor dem Upgrade (siehe §2, „Handshake-Fehler").

### 5.1 Session-Bind-Fehler (`session-create` / `session-resume` / `session-bootstrap`)

Eine Session ist **max. 1 aktive Connection** zugeordnet (§1). Die Bind-Operationen folgen einer einheitlichen Fehlertabelle, die der Client zur UI-Darstellung (z.B. „Session occupied"-Indicator im Picker) auswertet:

| `errorCode` | Bedeutung | Wann |
|---|---|---|
| **400** | Bad Request | `sessionId` fehlt, Payload nicht parsbar, ungültige Felder |
| **403** | Foreign Session | JWT gültig, aber die referenzierte Session gehört einem anderen User oder Tenant |
| **404** | Not Found / Closed | Session existiert nicht oder ist nicht im Status `OPEN` (z.B. nach `logout`) |
| **409** | Already Bound | Session existiert und gehört dem User, ist aber gerade an eine andere WS-Connection gebunden („occupied") |
| **409** | Profile Mismatch | Session wurde mit einem anderen Connection-Profile angelegt als die aktuelle Verbindung trägt — siehe unten |

**Profile-Mismatch (409):** Sessions sind an das Profile gebunden, mit dem sie angelegt wurden — eine Foot-Session lässt sich nicht von einem Web-Client resumen, und umgekehrt. Grund: Tools/Manuals/Prompt-Defaults sind beim Spawn der Session-Processes per Profile-Block aufgelöst worden; ein Cross-Profile-Resume würde dem neuen Client Tools anbieten, die er nicht hosten kann (Foot-Tools auf Web-Client → fehlschlagende Tool-Calls). Die Auto-Resume-Logik in `session-bootstrap` (kein expliziter `sessionId`) filtert mismatched Sessions automatisch raus; der explizite Resume-Pfad gibt den 409 zurück. Die Error-Message nennt beide Profile-Werte (`'foot'` vs. `'web'`), damit Clients eine klare UI-Meldung bauen können.

Der Client kann **vor** einem Bind-Versuch via `session-list` (siehe `SessionSummary.bound` und `SessionSummary.profile`) erkennen, ob eine Session belegt oder profile-incompatible ist, und dem User die Wahl ohne Round-Trip-Fehler abnehmen. Der Bind-Versuch selbst bleibt die einzige autoritative Quelle — Race-Conditions zwischen `session-list` und `session-resume` sind möglich und werden über den 409-Pfad sauber sichtbar.

`session-unbind` (Client → Server) gibt die Bindung explizit frei, ohne die Session zu schließen — gedacht für Web-Tabs, die ihren Chat verlassen, ohne die Session zu beenden. Reines Schließen der WS-Connection führt serverseitig zu einem nachgelagerten Cleanup; ein sofortiges Resume in einem anderen Tab nach Tab-Close kann auf 409 laufen, bis der Cleanup greift.

---

## 6. Typen-Katalog (aktuell)

Quelle der Wahrheit: `vance-api/src/main/java/de/mhus/vance/api/ws/MessageType.java`. Die Tabelle hier wird beim Hinzufügen neuer Frames mitgepflegt; bei Drift gewinnt der Code.

**Connection-Lifecycle**

| Typ | Richtung | Zweck |
|-----|----------|-------|
| `welcome` | Server → Client | Erste Nachricht nach erfolgreichem Handshake — trägt User- und Server-Info (keine Session) |
| `ping` | Client → Server | Keep-Alive |
| `pong` | Server → Client | Keep-Alive ACK |
| `logout` | Client → Server | Session schließen |
| `error` | Server → Client | Generischer Fehler-Response |

**Session-Bind und Discovery**

| Typ | Richtung | Zweck |
|-----|----------|-------|
| `session-create` | Client → Server | Neue Session in einem Projekt anlegen und an die Connection binden |
| `session-resume` | Client → Server | Eigene oder shared Session an die Connection binden (siehe §5.1). Shared-Sessions (`allowMultipleClients=true`) lassen den Non-Owner als sekundären Teilnehmer joinen — Mongo-Bind bleibt beim Owner. |
| `session-unbind` | Client → Server | Bindung der Session an die aktuelle Connection lösen, ohne die Session zu schließen |
| `session-bootstrap` | Client → Server | Compound-Befehl: `session-create` ODER `session-resume` + optionale Process-Spawns + optionale Initial-Message in einem einzigen Frame |
| `session-list` | Client → Server | Sessions im Tenant auflisten (eigene + alle `allowMultipleClients=true`; `SessionSummary` mit `bound`- und `userId`-Feld, siehe §5.1) |
| `session-metadata-patch` | Client → Server | Owner-only Metadata-Patch (Titel, Icon, Tags, Pin, **`allowMultipleClients`** für den Multi-User-Toggle). Reply ist die refreshed `SessionMetadataDto`. |
| `session-roster` | Server → Client | Push: aktueller Multi-User-Roster der gebundenen Session. Payload: `SessionRosterData { sessionId, participants: [{ editorId, userId, displayName }] }`. Pushed an alle Connections der Session nach jeder Roster-Mutation (Join/Leave/Bind-Eskalation). Spec: [multi-user-sessions](../multi-user-sessions.md) §6. |
| `session-who` | Client → Server | On-Demand Roster-Lookup mit Reply `SessionRosterData`. Drives `/who`-Slash-Command und Initial-Baseline beim Client-Attach (Race-frei gegen den async-Push). |
| `project-list` | Client → Server | Projekte im Tenant auflisten (optional auf eine Projektgruppe gefiltert) |
| `projectgroup-list` | Client → Server | Projektgruppen im Tenant auflisten |
| `project-switch` | Client → Server | Spot-Pointer (`workingProjectId`) des Chat-Processes der gebundenen Session ohne LLM-Runde verschieben — das WS-Gegenstück zum `project_switch` Brain-Tool, benutzt von foots `/project <name>`. Reply: `ProjectSwitchResponse` mit dem effektiven Spot. `name` null/blank/`-` cleart den Spot.
| `working-project-changed` | Server → Client | Push: der Spot des Chat-Processes der gebundenen Session hat sich bewegt — egal ob via `project_switch`-Tool, `project-switch`-WS-Request oder Eddies DELEGATE-Side-Effect. Payload: `WorkingProjectNotification { sessionId, workingProject }` (`null` = gecleart). Einmalig zusätzlich bei Welcome/Resume/Bootstrap, damit ein frisch verbundener Client den Fokus ohne Round-trip rendert. |

**Think-Process-Steuerung**

| Typ | Richtung | Zweck |
|-----|----------|-------|
| `process-create` | Client → Server | Neuen Think-Process in der gebundenen Session erzeugen (per Recipe oder Engine-Name) |
| `process-steer` | Client → Server | User-Eingabe / Steering an einen laufenden Think-Process — **das ist der Chat-Send-Pfad**. Der Reply ist **persist-gebunden** (`ProcessSteerResponse { thinkProcessId, processName, status, messageId, queueDepth }`): er bestätigt den Queue-Write, **nicht** das Turn-Ende — die Message liegt ab dann in der Inbox des Prozesses und wird am nächsten Loop-Rand aufgenommen (aktive Message-Queue, `planning/archive/active-message-queue.md` §2). Turn-Grenzen melden `process-progress` (`ENGINE_TURN_START`/`ENGINE_TURN_END`), die Antwort kommt als `chat-message-appended`, ein nach dem Ack sterbender Turn als `notify`-ERROR. |
| `process-inbox` | Client → Server | Die noch nicht gedrainte Queue eines Think-Processes der gebundenen Session — der **autoritative Read** hinter der „queued"-Anzeige (Reconnect, Späteinsteiger in einer Multi-User-Session). Reply: `ProcessInboxResponse { thinkProcessId, processName, messages: [QueuedMessageEntry] }`; session-scoped wie `process-messages`, eine fremde Session-ID ergibt 404. |
| `process-queue` | Server → Client | Push: die Queue eines Think-Processes hat sich geändert — `added` (frisch persistierte Einträge; der Sender kennt seine eigenen über den Ack, der Push trägt die Sicht der anderen Clients) und/oder `drainedIds` (die Engine hat die Einträge an einem Loop-Rand aufgenommen → Client lässt das Queue-Badge fallen). Payload: `ProcessQueueNotification`. Optimistischer Side-Channel, wird ohne gebundene Connection verworfen — `process-inbox` ist die Sicht, die zählt. |
| `process-list` | Client → Server | Think-Processes der gebundenen Session auflisten |
| `process-compact` | Client → Server | Memory-Compaction für einen Think-Process manuell auslösen |
| `process-skill` | Client → Server | Skills auf einem Think-Process aktivieren / deaktivieren / auflisten |

**Chat-Stream (Server → Client)**

| Typ | Richtung | Zweck |
|-----|----------|-------|
| `chat-message-stream-chunk` | Server → Client | Optimistischer Streaming-Chunk einer Assistant-Antwort. Wird beim zugehörigen `chat-message-appended` ersetzt. Payload: `ChatMessageChunkData` |
| `chat-message-appended` | Server → Client | Autoritative Persist-Bestätigung — eine `ChatMessageDocument` wurde geschrieben. Payload: `ChatMessageAppendedData` mit Multi-User-Feldern: `senderUserId` (nullable, USER-Turn-Author), `senderDisplayName` (nullable, captured), `addressedToAgent` (Default `true`; `false` markiert Background-Turns die den Agent nicht geweckt haben — siehe [multi-user-sessions](../multi-user-sessions.md) §2) sowie `thinking` (nullable): die rohe Narration des Modells (verbatim, inkl. `<think>…</think>` / Harmony-`analysis`-Markup), die live gestreamt, aber nicht Teil des finalen `content` ist — pro Turn verbatim gekapselt und persistiert, damit der Nutzer sie nachlesen kann. Die Web-UI zeigt sie als aufklappbaren "Gedanken"-Bereich (siehe [llm-resource-management](llm-resource-management.md) §4.1). Frame wird in Multi-User-Sessions an alle Connections gefan'outet; in Solo-Sessions wird die User-Echo-Variante geschluckt wie bisher. |

**User-Progress-Side-Channel**

| Typ | Richtung | Zweck |
|-----|----------|-------|
| `process-progress` | Server → Client | Live-Status-Updates aus laufenden Processes (Varianten `metrics` / `plan` / `status`). Vollständig getrennt vom Chat-Stream, nicht in Conversation-History. Spec: `user-progress-channel.md` |

**Document-Invalidation-Side-Channel**

| Typ | Richtung | Zweck |
|-----|----------|-------|
| `document-invalidate` | Server → Client | Ein Server-seitiges Tool (`doc_write` / `doc_edit` / `doc_append` / `doc_replace_lines` / `doc_note_*`) hat ein Dokument der gebundenen Session mutiert. Payload: `DocumentInvalidateNotification { documentId, path, kind: "body"\|"notes" }`. Cortex-Tabs reagieren mit einem Refresh (3-way-Merge bei dirty Buffer). Cross-Pod-Pfad ohne Redis-Abhängigkeit, der zum `documents-channel`-`changed`-Push parallel feuert. Plan: `planning/archive/cortex-document-invalidation.md` |

**Inbox-Subsystem**

| Typ | Richtung | Zweck |
|-----|----------|-------|
| `inbox-list` / `inbox-item` / `inbox-answer` / `inbox-delegate` / `inbox-archive` / `inbox-dismiss` | Client → Server | CRUD und Lifecycle-Operationen auf User-Interaction-Items |
| `inbox-item-added` / `inbox-item-updated` | Server → Client | Push-Notification für Inbox-Mutationen |
| `inbox-pending-summary` | Server → Client | Welcome-Time-Übersicht der ausstehenden Items |

Spec: `user-interaction.md`.

**Client-Tool-Roundtrip (CLI / Desktop only)**

| Typ | Richtung | Zweck |
|-----|----------|-------|
| `client-tool-register` | Client → Server | Tool-Registry des Clients beim Brain anmelden |
| `client-tool-invoke` | Server → Client | Brain ruft ein Client-registriertes Tool auf |
| `client-tool-result` | Client → Server | Ergebnis eines `client-tool-invoke` |

**Web-Clients senden keine dieser drei Frames** (siehe §2). Die Web-UI ist Sicht-Konsument, kein Tool-Provider.

---

## 7. Ausblick (noch nicht definiert)

Wird in späteren Revisionen dieses Dokuments spezifiziert, sobald die jeweiligen Features in `vance-brain` implementiert werden:

- **Task-Operationen** (Marvin-Tree-Manipulation): `task-rerun`, `task-cancel`, `task-split`, `task-move`, `task-updated` (Broadcast)
- **Memory:** `memory-add`, `memory-search`, `memory-browse`
- **Session-Switch:** `session-switch-project`, `session-switch-engine`
- **Approval-Flow:** `approval-request`, `approval-decision` (separat zum Inbox-Pfad)

Die zugehörigen Message-Klassen werden im Modul `vance-api` (Paket `de.mhus.vance.api.ws`) als POJOs mit Jackson-Annotationen implementiert, getypten IDs (`SessionId`, `ThinkProcessId` etc.) und JSpecify-`@Nullable`-Markierung dort wo Felder fehlen dürfen. Siehe [java-cli-modulstruktur](../java-cli-modulstruktur.md) §2.1.

**Entfernt aus dem Ausblick** (sind heute implementiert): Streaming (`chat-message-stream-chunk` + `chat-message-appended`), User-Steering (`process-steer`), Tool-Roundtrips (`client-tool-*`), Live-Progress (`process-progress`).

---

## 8. Versionierung

`server.protocolVersion` ist ein **Integer**, der bei inkompatiblen Änderungen um 1 hochgezählt wird. Rückwärts-kompatible Erweiterungen (neue `type`-Werte, neue optionale Felder) erhöhen die Version **nicht**.

Der Client prüft in der `welcome`-Nachricht ob `protocolVersion` zu seinen erwarteten Versionen passt und trennt sonst die Verbindung mit einer sprechenden Fehlermeldung ("Server-Protokoll-Version X, Client erwartet Y").

---

*Siehe auch: [architektur-scopes-clients](architektur-scopes-clients.md) | [client-protokoll-erweiterbarkeit](client-protokoll-erweiterbarkeit.md) | [java-cli-modulstruktur](../java-cli-modulstruktur.md) | identity-credentials*
