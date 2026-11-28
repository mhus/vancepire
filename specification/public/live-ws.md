# Vancetope — Live-WS (Multi-Channel WebSocket)

> **Stand Vancepire:** Es gibt genau einen Server-Prozess. Cross-Pod-Routing, Tunnel und `/internal`-Endpunkte gibt es nicht.

> Multi-Channel-Envelope-Protokoll für externe Vancetope-Clients (Web, Foot, Mobile)
> und die zugehörige Cross-Pod-Chat-Streaming-Architektur.
> Siehe auch: [websocket-protokoll](websocket-protokoll.md) (Inner Chat-Frame
> Format), [architektur-scopes-clients](architektur-scopes-clients.md)
> (Sessions, Scopes), identity-credentials (JWT-
> Auth), [client-protokoll-erweiterbarkeit](client-protokoll-erweiterbarkeit.md)
> (externe Clients).
> Status: v1 produktiv.

> Historie + Begründung des Refactors: [planning/archive/live-ws.md](live-ws.md).
> Dieses Dokument beschreibt nur das aktuelle End-Verhalten.

---

## 1. Übersicht

Externe Vancetope-Clients (Web-UI, Foot-CLI, Eddie-Worker, Mobile) sprechen über
**einen** WebSocket-Endpunkt mit dem Brain. Das Wire-Format ist ein
**multi-channel-fähiges Envelope** (`LiveEnvelope`), das auf der `session`-
Channel-Variante die bestehenden Chat-Frames (`WebSocketEnvelope`) wrappt.
Weitere Channels (`documents`, `notify`, `progress`, `control`) sind im
Protokoll reserviert, in v1 aber **nicht** belegt.

Cross-Pod-Streaming (User-WS landet via Loadbalancer auf einem Pod, der
Project-Home-Pod ist ein anderer) läuft über einen separaten **Pod-zu-Pod-
Tunnel** mit raw Chat-Frames — der Face-Pod entpackt das `LiveEnvelope` und
reicht den inneren Chat-Frame 1:1 durch den Tunnel; Antworten gehen den
umgekehrten Weg.

**Connection-Modell:** eine WS pro Browser-Tab / CLI-Prozess, eine attached
Session zur Zeit. Session-Wechsel innerhalb der gleichen Connection per
`session-resume`/`session-unbind`-Frames — die WS bleibt bestehen.

## 2. Endpoints

| Pfad | Tenant im Pfad | Zugang | Auth | Zweck |
|---|---|---|---|---|
| `/brain/{tenant}/ws` | ✓ | extern, ingress | JWT (Header oder `?token=`) | User-facing Multi-Channel-WS |
| `/internal/{tenant}/ws/chat` | ✓ | pod-zu-pod, off-ingress | Shared-Secret + forwarded Identity-Headers | Cross-Pod-Chat-Tunnel zwischen Face-Pod und Home-Pod |
| `/internal/engine-bind` | ✗ | pod-zu-pod, off-ingress | Shared-Secret | Engine-Message-Bus (orthogonales System, siehe [engine-message-routing](../engine-message-routing.md)) |

`/internal/*`-Pfade sind durch `InternalAccessFilter` (Pfad-Präfix +
constant-time Token-Check) und K8s NetworkPolicy off-ingress gehalten —
nicht direkt von außen erreichbar.

### 2.1 Handshake auf `/brain/{tenant}/ws`

Identisch zu [websocket-protokoll](websocket-protokoll.md) §2: JWT im
`Authorization: Bearer …`-Header (oder `?token=…` als Query-Fallback für
Browser), `X-Vancetope-Profile`, `X-Vancetope-Client-Version`, optional
`X-Vancetope-Client-Name`. JWT wird vom `BrainAccessFilter` validiert,
`VanceHandshakeInterceptor` baut den `ConnectionContext`.

### 2.2 Handshake auf `/internal/{tenant}/ws/chat`

Zusätzlich zum Shared-Secret-Header (`X-Vancetope-Internal-Token`) trägt der
Face-Pod die getunnelte Identität in dedizierten Headern:

| Header | Pflicht | Beschreibung |
|---|---|---|
| `X-Vancetope-Internal-Token` | ✓ | Cluster-internes Shared-Secret (constant-time Vergleich) |
| `X-Vancetope-Forwarded-User-Id` | ✓ | UserId des ursprünglichen Anrufers (Face-Pod hat ihn JWT-validiert) |
| `X-Vancetope-Forwarded-Tenant-Id` | ✓ | Muss dem `{tenant}` im URL-Pfad entsprechen — defense-in-depth |
| `X-Vancetope-Forwarded-Display-Name` | nein | Fallback auf `forwarded-user-id` wenn leer |
| `X-Vancetope-Forwarded-Client-Ip` | nein | Original-Client-IP, für Audit; Fallback auf Face-Pod-IP |
| `X-Vancetope-Profile`, `X-Vancetope-Client-Version`, `X-Vancetope-Client-Name` | wie extern | Werden 1:1 weitergereicht |

Der Home-Pod-Handler ist identisch zum externen User-WS-Handler — er sieht
eine reguläre User-Connection, nur dass die Identität nicht aus JWT, sondern
aus den Forwarded-Headern kommt.

## 3. Envelope-Format

Jeder Frame auf `/brain/{tenant}/ws` ist eine `LiveEnvelope`:

```json
{
  "channel": "session",
  "sessionId": "sess_…",
  "payload": { "type": "...", "data": { ... } }
}
```

| Feld | Pflicht | Beschreibung |
|---|---|---|
| `channel` | ✓ | Channel-Router. v1 nur `"session"` aktiv |
| `sessionId` | bei `channel="session"`: nach erstem Bind | Bound Session-ID (auch Face-Pod-Routing). Bei `session-create`/`session-resume`/`session-bootstrap` darf sie auf der ersten Outgoing-Frame leer sein |
| `payload` | ✓ | Channel-spezifisch. Für `session`: ein [WebSocketEnvelope](websocket-protokoll.md) (`{id, type, data, replyTo}`) |

Frame-Routing am Face-Pod hängt vom `payload.type` ab (siehe §5).

### 3.1 Channel-Inventar

| Channel | Status | Vorgesehen für |
|---|---|---|
| `session` | v1 produktiv | Chat-Stream, Session-Lifecycle, Process-Lifecycle |
| `documents` | v1 produktiv | Presence + Live-Push bei Dokument-Writes. Detailspec: [`documents-channel.md`](documents-channel.md) |
| `pointers` | v1 produktiv | Ephemere Live-Cursor pro Dokument-Pfad (reines Fan-Out, kein State). Detailspec: `pointers-channel.md` |
| `signals` | v1 produktiv | Generischer ephemerer Per-Doc-Signalkanal (Fan-Out, kein State/Persistenz); ein Frame `SignalFrame{path,signal,data}` mit `signal`-Diskriminator. Erster Konsument: `compose-run`-Status. Detailspec: [`signals-channel.md`](signals-channel.md) |
| `notify` | reserviert | User-bound Notification-Push, session-übergreifend |
| `progress` | reserviert | `PROCESS_PROGRESS`-Side-Channel pro Process |
| `control` | reserviert | Keepalive, Auth-Refresh, Capability-Handshake, Editor-Registration |

Reservierte Channels werden vom Server mit `400 Channel not supported`
abgelehnt — sie sind hier dokumentiert damit Clients sie nicht versehentlich
versenden und die zukünftige Erweiterung keine Format-Migration braucht.

## 4. Identitäts-Hierarchie

```
userId         — JWT-Identität (sub-Claim)
  └── editorId — Write-/Subscribe-Capability-Handle
        └── sessionId — Attached Conversation
```

| Konzept | Wo gepflegt | Lifecycle |
|---|---|---|
| `userId` | JWT-Claim | Konstant für die Lebensdauer der Connection |
| `editorId` | Client-Connection oder Brain-Thread, Server-vergeben (UUID) | Beim WS-Open implizit für User-Verbindungen, explizit `editor_register` für Brain-internal (`engine`/`script`/`autonomous`/`system`) — siehe [planning/archive/live-ws.md] für die geplante v2-Form. **In v1 deckt sich `editorId` faktisch mit dem WS-Lifecycle.** |
| `sessionId` | Server-persistent (`SessionDocument`), Mongo | Lebt unabhängig von Connections, überdauert Disconnect/Reconnect. Genau **ein** attached Client zur Zeit (exklusiver Lock via `SessionService.bind`) |

## 5. Session-Channel-Verhalten

### 5.1 Frame-Format

`payload` ist ein regulärer `WebSocketEnvelope` mit allen Message-Types aus
[websocket-protokoll §6](websocket-protokoll.md) — `session-create`,
`session-resume`, `session-unbind`, `session-bootstrap`, `process-steer`,
`chat-message-appended`, `assistant-token`, `process-progress`, etc.

### 5.2 Session-Binding-Lebenszyklus

1. **Open WS** → keine Session gebunden, `sessionId` leer.
2. **Client sendet `session-resume` / `session-bootstrap` / `session-create`** →
   Server bindet die Session in `SessionService` + `SessionConnectionRegistry`.
3. **Reply trägt `sessionId`** → Client merkt sie und setzt sie in
   nachfolgenden Live-Envelope-Frames als Routing-Hinweis.
4. **Frame mit `payload.type=session-unbind`** → Server unbinded, Client
   setzt seine cached `sessionId` zurück. WS bleibt offen.
5. **Disconnect** → Server unbinded automatisch nach Heartbeat-Miss; eine
   neue Connection kann via `session-resume` reattachen.

### 5.2a Reconnect mitten in einen laufenden Turn

Ein Turn überlebt die Connection, die ihn gestartet hat — der „busy"-Zustand
eines Clients nicht: beide rekonstruieren ihn aus den Turn-Pings
(`ENGINE_TURN_START`/`ENGINE_TURN_END`), und nach dem Reconnect sehen sie nur
noch das `_END`, dessen `_START` in der toten Connection verloren ging. Der
`process-steer`-Ack ist seit der aktiven Message-Queue persist-gebunden und
kehrt in Millisekunden zurück — er überbrückt einen Turn nicht mehr
(`planning/archive/active-message-queue.md` §2). Die Engine arbeitet weiter und
ihre Antworten laufen ein, während die Oberfläche „untätig" zeigt — das liest
sich, als handle der Agent von selbst.

Die Antwort steht deshalb in der `session-resume`-Reply: **`activeProcesses`**
(`[{processId, name}]`) nennt die Prozesse, die gerade mitten im Turn sind
(`RUNNING`/`INIT`; leer, wenn die Session ruhig ist). Beide Adressformen, weil
die zwei Leser verschieden korrelieren — gegen die `processId` der
Progress-Pings (foot) bzw. gegen den `chatProcessName` (Web).

Warum die Reply und nicht eine eigene Abfrage: sie reist über **dieselbe
Connection wie die Progress-Pings**, ein Turn, der direkt danach endet, meldet
sich also mit einem `ENGINE_TURN_END`, das beweisbar *nach* ihr ankommt. Eine
separate „welche Prozesse laufen"-Anfrage hat diese Ordnung nicht und kann
einen Spinner hinterlassen, den nie etwas schließt.

### 5.2b Plan-/Todo-Zustand bei (Re)Connect

Der Plan-Zustand ist an die Connection gebunden — eine frisch gebundene
Connection hat den aktuellen Plan nicht gesehen. Der Server stellt ihm den
persistierten Plan-Zustand je offener (= nicht CLOSED) Prozess der Session
mit **einem Wert pro Prozess** bereit (`ProcessPlanState`: mode + todos;
`PlanStateInitialPusher.collectPlanStates`) — über **zwei Träger**:

- **Reply-Träger** (Web-UI): `planStates` in der `session-resume`- und
  `session-bootstrap`-Reply, direkt neben `activeProcesses`. Der Reply ist
  der richtige Träger, weil er mit dem Chat-Prozess-Pointer in **einer**
  Rundreise ankommt: Ein frisch gebundener Client kann gepushte
  `todos-updated`-Frames noch nicht korrelieren — der Web-UI-Filter auf den
  Chat-Prozess greift erst, nachdem das Bind abgeschlossen ist (§5.2a-
  Begründung, wortwörtlich).
- **Frame-Träger** (foot): `process-mode-changed` (wenn `mode ≠ NORMAL`;
  Arthur/Eddie Plan-Mode) und `todos-updated` (wenn Todos vorhanden),
  gepusht an die neue Connection — foot korreliert per Prozessnamen allein,
  ohne Filter-Rennen.

Die Web-UI verwirft die Frames (Filter greift noch nicht) und restauriert
aus der Reply: der Store fängt `planStates` auf (dasselbe Muster wie
`chatTurnActiveOnResume`), der Chat-Editor wendet sie an, sobald **beides**
vorliegt — Pointer und gecapturter Zustand; wer später ankommt, gewinnt.
Ab da übernehmen die Live-Frames.

Bewusst **kein** Engine-Callback: der Plan ist persistierte Projektion
(`ThinkProcessDocument.mode/todos`), das Lesen braucht keine Engine-Lane,
kein Aufwecken, keine Side-Effects. CLOSED-Prozesse werden übersprungen
(deren Todos sind historischer Datensatz; ein Restore renderte eine Box,
die sich nie wieder ändert). Bekannter Rest: `plan-proposed` (Summary +
planVersion) ist nicht persistiert — nach Reconnect zeigt die Web-UI die
vorgeschlagenen Plan-Schritte, aber nicht den „awaiting approval"-Banner.

Schließt die Box (leere Projektion oder Mode → `NORMAL`), rendert die Web-UI
einmalig eine **lokale `SYSTEM`-Chat-Message** mit dem letzten Box-Inhalt
(Marker wie in der Box) — dadurch können Engines die Projektion am
Prozessende leeren, ohne dass die Info mit der Box verschwindet. Lokal und
unpersistiert: die Box ist Projektion, keine Message; wo der Inhalt
langfristig zählt, steht er schon im Transkript (Benjys Abschlussbericht
trägt die Item-Liste). Details: `readme/plan-state-restore.md`.

### 5.3 Client-Session-Wechsel

Wechsel von Session A → B auf derselben Connection erfolgt durch
`session-unbind` (für A) gefolgt von `session-resume` (für B). Same-Session
ist ein No-op. Web-UI implementiert dies im `wsConnectionStore` mit einem
10-Sekunden-Grace-Timer (User-Pause zwischen Editor-Wechseln innerhalb
einer Page führt **nicht** sofort zum Unbind).

## 7. Lifecycle-Verhalten

### 7.1 Server-side

- WS-Close → `SessionLifecycleService.onDisconnect` läuft die per-Session
  Disconnect-Policy ab (Suspend / Close / nothing — siehe [session-lifecycle](session-lifecycle.md)).
- Kein Server-side Reconnect-Tracking; die nächste Connection mit
  `session-resume` reaktiviert die Session, wenn sie noch existiert.

### 7.1a Der Read-Thread gehört keinem Handler

Ein Servlet-Container liest **eine Connection auf einem Thread**: der nächste
Frame wird erst gelesen, wenn der Handler des vorigen zurückkehrt. Worauf ein
Handler wartet, hält damit *die ganze Verbindung* an — nicht nur den einen
Request. Das ist keine Latenzfrage, sondern eine Liveness-Frage: die PONGs des
Browsers stehen mit in der Schlange, und die Eviction-Sweep (§7.1) hält eine
bloß beschäftigte Verbindung nach zwei verpassten Pings für tot.

Gemessen: ein `process-pause` wartete 70 s auf eine Engine-Lane, in der ein
Modell-Call lief. In dieser Zeit kam kein PONG durch, der Sweep schloss den
Socket, und die Nachricht, die der Nutzer inzwischen getippt hatte, lag noch
ungelesen im Socket-Puffer, als er verworfen wurde — von außen las sich das als
„die Verbindung ist gestorben und hat meine Eingabe gefressen".

Deshalb zwei Regeln, die zusammengehören:

1. **Frame-Arbeit läuft nicht auf dem Read-Thread.** `LiveWebSocketHandler`
   und `VanceWebSocketHandler` übergeben jeden Text-Frame an
   `WsInboundExecutor` und kehren zurück. Der Executor ist **pro Connection
   seriell** (ein `session-resume` muss binden, bevor der `process-steer`
   dahinter dispatcht wird) und **über Connections parallel**. Die Queue ist
   beschränkt (`vance.ws.inboundQueueLimit`, Default 256); darüber wird mit
   `1013 Service Overload` geschlossen statt still zu verwerfen — ein
   verschwundener Frame ist für den Client unsichtbar, ein geschlossener Socket
   löst seinen Reconnect aus. PONGs laufen weiter direkt auf dem Read-Thread
   und werden nie eingereiht.
2. **Ein Handler wartet trotzdem nicht auf eine Engine-Lane.** Regel 1 rettet
   die Verbindung, nicht die Latenz: ein langsamer Handler verzögert weiterhin
   die Frames *seiner* Connection. Wer eine Lane anstößt, submitted und kehrt
   zurück (`LaneScheduler`); wo ein Cascade das Ergebnis wirklich braucht, ist
   das Warten gedeckelt. Konkret für Pause siehe
   [think-engines](think-engines.md) — der Halt-Flag wirkt sofort, der
   `PAUSED`-Statuswechsel landet auf der Lane, und niemand wartet darauf.

### 7.2 Client-side (Web-UI Referenz)

- **Eine Connection pro Browser-Tab.** Gehalten vom `wsConnectionStore` in
  `@vance/vance-face/src/ws/`. Editor-Komponenten (Chat, Cortex, später
  Documents) binden / unbinden Sessions, **öffnen / schließen aber nicht
  den Socket**.
- Reconnect-Loop: Exponential Backoff (1s → 2s → 4s → … cap 30s), max 8
  Versuche → manueller Retry-Button im `<ReconnectOverlay>`.
- Browser-Resume (iPad-Wake, Tab-Switch zurück, Netzwerk-`online`) →
  sofortiger Reconnect-Versuch, Backoff resettet.
- Nach erfolgreichem Reconnect: Auto-`session-resume` der zuletzt gewollten
  Session, sodass das laufende Chat ohne UI-Reset weitergeht.

### 7.3 Client-side (Foot)

`vance-foot/ConnectionService` + `vance-api/VanceWebSocketClient` machen
funktional dasselbe, ohne Resume-/Multi-Editor-Komplikationen: eine WS,
eine Session, expliziter `/connect`-Befehl bei Verbindungsproblem.

## 8. Wire-Beispiele

### 8.1 Initial Connect + Session-Create

Client → Server:
```json
{ "channel": "session", "payload": {
  "id": "req_1",
  "type": "session-create",
  "data": { "projectId": "demo" }
}}
```

Server → Client:
```json
{ "channel": "session", "payload": {
  "replyTo": "req_1",
  "type": "session-create",
  "data": { "sessionId": "sess_abc123", "projectId": "demo" }
}}
```

Client merkt `sess_abc123` als aktive sessionId.

### 8.2 Folgende User-Eingabe

```json
{ "channel": "session", "sessionId": "sess_abc123", "payload": {
  "id": "req_2",
  "type": "process-steer",
  "data": { "content": "hallo", "role": "USER" }
}}
```

Face-Pod routet ggf. via Tunnel zum Home-Pod von `sess_abc123`'s Projekt.

### 8.3 Server-initiierte Notification (Token-Stream)

```json
{ "channel": "session", "sessionId": "sess_abc123", "payload": {
  "type": "assistant-token",
  "data": { "delta": "h" }
}}
```

(Beachte: `WebSocketSender` wrappt das Envelope automatisch in
`LiveEnvelope`, wenn die WS-Session mit `ATTR_LIVE_PROTOCOL` markiert ist
— siehe `repos/vance/server/vance-brain/src/main/java/de/mhus/vance/brain/ws/WebSocketSender.java`.)

### 8.4 Unbind

```json
{ "channel": "session", "sessionId": "sess_abc123", "payload": {
  "type": "session-unbind"
}}
```

Client darf danach die cached sessionId auf `null` setzen.

## 9. Was NICHT in v1 ist

Bewusst weggelassen, damit das Foundation-Refactor klein bleibt und das
Protokoll erst durch Praxis lernt, bevor Channels gehärtet werden:

- **`notify`-Channel** als User-bound Push. Heute ist NOTIFY noch
  session-scoped; cross-session Notify würde diesen Channel brauchen.
- **`progress`-Channel** als eigene Lane für `PROCESS_PROGRESS` — derzeit
  als Push-Frame im `session`-Channel.
- **`control`-Channel** für Keepalive/Auth-Refresh/Capabilities.
- **CRDT für gleichzeitiges Multi-User-Editieren** auf `documents` —
  bewusst nicht implementiert. Der `documents`-Channel bringt seit v1
  Presence + Live-Push + 3-way-Merge der Cortex-Editor-Buffer (siehe
  [`documents-channel.md`](documents-channel.md)), aber Vancetope bleibt ein
  Think-Tool und kein Google-Docs. Der `pointers`-Channel ergänzt seit v1
  ephemere Live-Cursor für räumliche Flächen (Canvas) — das ist reine
  Awareness (wer zeigt wohin), **kein** Edit-Sync und kein CRDT.
- **SharedWorker / Multi-Tab-Connection-Sharing** im Browser. Heute eine
  WS pro Tab.

## 10. Code-Anker

| Konzept | Datei |
|---|---|
| Envelope-DTO | `vance-api/.../ws/LiveEnvelope.java` |
| User-Handler (multi-channel demux) | `vance-brain/.../ws/LiveWebSocketHandler.java` |
| Inner Chat-Handler (per-Type-Dispatch) | `vance-brain/.../ws/VanceWebSocketHandler.java` |
| Inbound-Ausführung (pro Connection seriell, off-read-thread) | `vance-brain/.../ws/WsInboundExecutor.java` + `OrderedWsInboundExecutor.java` |
| Keep-Alive + Stale-Eviction | `vance-brain/.../ws/WebSocketKeepAliveService.java` |
| Cross-Pod-Lookup | `vance-brain/.../ws/live/HomePodLookupService.java` |
| Tunnel-Client | `vance-brain/.../ws/live/LiveChatTunnel.java` |
| Tunnel-Pool | `vance-brain/.../ws/live/LiveChatTunnelRegistry.java` |
| Internal-Endpoint-Handshake | `vance-brain/.../ws/InternalChatHandshakeInterceptor.java` |
| Auto-Wrap on send | `vance-brain/.../ws/WebSocketSender.java` (`ATTR_LIVE_PROTOCOL`) |
| Property-Surface | `vance-brain/.../ws/VanceBrainProperties.Paths` (`external`, `internalChat`) |
| Browser-Connection-Manager | `@vance/vance-face/src/ws/wsConnectionStore.ts` |
| Reconnect-Overlay | `@vance/vance-face/src/ws/ReconnectOverlay.vue` |
| Web-Wire-Wrapper | `@vance/shared/src/ws/brainWebSocket.ts` |
| Foot-Wire-Wrapper | `vance-api/.../ws/client/VanceWebSocketClient.java` |
