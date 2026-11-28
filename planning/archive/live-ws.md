# Live-WS — Vereinheitlichter Client-WebSocket

> **Foundation-Refactor.** Umstellung des externen Client-WS auf ein
> multi-channel-fähiges Envelope und Einführung eines pod-zu-pod-Chat-Tunnels,
> damit Cross-Pod-Chat-Streaming zuverlässig funktioniert. **Funktional
> ändert sich nichts** — Chat-Sessions verhalten sich vor und nach dem
> Refactor identisch, nur mit besserem Fundament. Spätere Live-Features
> (Document-Live-Updates, Notify cross-session, AI-Co-Editing entkoppelt vom
> Chat) werden auf diesem Fundament aufsetzen, sind aber **nicht** Teil
> dieses Plans.

Status: **Draft, kein Code-Patch**. Konsens-Findung mit User.

---

## 1. Warum

### 1.1 Akuter Trigger: Cross-Pod-Output silent-drop

`SessionConnectionRegistry` (`SessionConnectionRegistry.java:28`) ist pro-Pod
In-Memory. Landet die User-WS auf Pod A, läuft Arthur aber auf Pod B
(Project-Home-Pod), fällt `ClientEventPublisher.publish(sessionId, ...)`
(`ClientEventPublisher.java:32`) ins Leere — die Assistant-Tokens gehen
verloren. Multi-Pod-Chat funktioniert heute nur, wenn die WS zufällig auf dem
Home-Pod landet. **Das ist der Bug, den dieser Refactor schließt.**

### 1.2 Strukturelle Motivation: „live" hängt an der falschen Achse

Die heutige Architektur bindet alles Live-Verhalten an die Chat-Session, nicht
an den offenen Editor. Dadurch entstehen Limits, die heute spürbar, aber
**nicht** Teil dieses Plans sind — sie werden auf der Foundation hier später
adressierbar:

- **Cortex bricht beim Chat-Fehler:** Die WS-Verbindung ist chat-getrieben.
  Stirbt die Session, stirbt auch jede Live-Funktion im Tab.
- **`documents.html` hat keine WS:** Document-Tabs laden nur als REST-Snapshot
  (`specification/public/web-ui.md` §3-§4); Server-seitige Änderungen sind unsichtbar.
- **AI-Co-Editing nur chat-bound:** Die heutigen Client-Tools (`cortex_edit`,
  `cortex_append`, `cortex_write` in
  `repos/vance/client/packages/vance-face/src/cortex/clientToolService.ts:192`)
  funktionieren nur für das *chat-gebundene* Dokument.

Die richtige Achse für „live" wäre der **offene Editor / Subscriber**, nicht
die aktive Chat-Session. Dieser Refactor baut die Achse — aber er nutzt sie
noch nicht. Die Channel-Skizzen unter §6 (außer `session`) sind Ausblick,
keine v1-Funktionalität.

## 2. Zielbild

Ein einziger externer WebSocket-Endpunkt pro Brain-Pod, der vier orthogonale
Channel-Klassen trägt:

- **`session`** — Chat-Frames für eine `sessionId`. Wird bei Bedarf zum
  Project-Home-Pod getunnelt.
- **`documents`** — Live-Updates für subscribed Dokument-Pfade. Lokal pro Pod
  ausgewertet, cluster-fan-out über das vorhandene `DocumentChangeRouter` /
  `/internal/document/changed`.
- **`notify`** — User-bound Inbox-/Notification-Push, sessionübergreifend.
- **`progress`** — `PROCESS_PROGRESS` für sichtbare Engine-Aktivität.
- (**`control`** — keepalive, auth-refresh, capability-handshake, editor-
  registration. Nicht „live data", aber Teil der Connection-Mechanik.)

Endpunkt-Hierarchie:

| Pfad | Tenant-im-Pfad | Zugang | Zweck |
|---|---|---|---|
| `/brain/{tenant}/ws` | ✓ | extern, JWT | Multi-Channel-Connection (End-State) |
| `/internal/{tenant}/ws/chat` | ✓ | pod-zu-pod, off-ingress | Chat-Streaming-Tunnel Face-Pod ↔ Home-Pod (neu) |
| `/internal/engine-bind` | ✗ (heute) | pod-zu-pod, off-ingress | Engine-Messages — bleibt autark, **nicht** in diesem Refactor |
| `/internal/document/changed` | ✗ (heute) | pod-zu-pod, HTTP-POST | Document-Event-Fanout — bestehend, wird genutzt |

Die Endpoints `/internal/engine-bind` und `/internal/document/changed` haben
heute keinen Tenant im Pfad. Konsistenz-Refactor (Tenant-Rename) ist
außerhalb dieser Planung — siehe §11.

## 3. Endpoint-Lebenszyklus

```
heute:        /brain/{tenant}/ws  (Chat, all-in-one)

migration:    /brain/{tenant}/ws/chat   (Legacy, rename des heutigen Endpunkts)
              /brain/{tenant}/ws/live   (Neu, multi-channel, additive)
              /internal/{tenant}/ws/chat (Neu, pod-zu-pod-Tunnel)

end-state:    /brain/{tenant}/ws        (Multi-Channel — /ws/live wurde
                                          umbenannt zu /ws, nachdem /ws/chat
                                          entfernt wurde)
              /internal/{tenant}/ws/chat (bleibt als Tunnel)
```

`/ws/live` ist nur ein Migrations-Name. Im End-State trägt der externe Pfad
keinen Suffix — es gibt nichts mehr, wovon er sich abgrenzen müsste.

## 4. Envelope

```jsonc
{
  "channel": "session" | "documents" | "notify" | "progress" | "control",
  "sessionId": "abc-123",        // nur bei channel = session
  "payload": { /* channel-spezifisch */ }
}
```

Die User-`editorId` (siehe §5.1) ist auf WS-Ebene implizit — sie wird beim
Open-Handshake vergeben und gilt für die ganze Connection. In Frame-Payloads
des `documents`-Channels taucht sie als `originEditorId` auf, damit
Echo-Suppression und Quellen-Attribution funktionieren.

> **Scope-Hinweis (v1).** Das Envelope ist multi-channel ausgelegt, **gebaut
> wird in v1 aber ausschließlich `session`**. Die anderen Channels
> (`documents`, `notify`, `progress`, `control`) sind dokumentiert als
> Ausblick / Design-Richtung — sie sind **nicht** definiert und werden in
> diesem Refactor **nicht** umgesetzt. Der Sinn dieser Iteration ist
> primär: Cross-Pod-Chat-Streaming sauber zu lösen und das Envelope so zu
> bauen, dass spätere Channel-Erweiterungen ohne Protokoll-Bruch
> aufgesetzt werden können. Alles unter §6 außer `session` ist
> Konzept-Skizze, kein Implementierungs-Auftrag.

## 5. Identitäts-Hierarchie

Drei Ebenen, klar getrennt:

```
userId         — Auth-Identität (JWT)
  └── editorId — Write-/Subscribe-Capability-Handle, an Client-WS oder Brain-Thread
        └── sessionId — attached Conversation/Session (max. 1 pro Editor in v1)
```

### 5.1 `editorId`

Write- und Subscribe-Capability-Handle. **Pflicht vor jeder Document-Mutation**
und Identitätsanker für Subscribers im `documents`/`notify`/`progress`-Channel.

Kann hängen an:
- einer **Client-Connection** (Browser-Tab, Foot-Prozess, Mobile-App). Beim Open
  der `/brain/{tenant}/ws`-WS wird implizit eine `editorId` mit `kind=user`
  vergeben — sie ersetzt das, was ich vorher als „connectionId" gedacht hatte.
  Eine WS = eine editorId, Lebenszyklus deckungsgleich.
- einem **Brain-internen Thread** ohne Connection — Engine-Run, Skript-Execution,
  autonomer Loop. Explizite Registrierung mit `kind=engine` / `script` /
  `autonomous` / `system`. Damit ist Brain ein „erste-Klasse"-Editor wie jeder
  Web-Tab, keine Sonderbehandlung.

Metadaten pro editorId:

| Feld | Beispiel |
|---|---|
| `kind` | `user` / `engine` / `script` / `autonomous` / `system` |
| `label` | „Cortex Browser-Tab", „Eddie Session abc-123", „Script run xyz" |
| `scope` | Tenant + ggf. Projekt-/Session-Bindung |

Lifecycle:
- **Registrierung:** beim WS-Open implizit (`kind=user`), für Brain-Threads
  via `editor_register({ kind, label, scope })` → `editorId`.
  Auth-scoped: User-Editor erbt User-ACL; Brain-Editor erbt den Kontext des
  Parent-Prozesses/Session/Script-Runs.
- **Heartbeat / TTL:** z.B. 5 min. Tote editorIds werden gepurged.
- **Release:** explizit beim Tab-Close, Thread-Ende, Script-Done.
  Connection-Drop releast die User-`editorId` automatisch.

### 5.2 `sessionId`

Server-seitiger persistenter Identifier einer **Conversation/Session** — das
Domain-Konzept mit zugehörigen Think-Processes, `pendingMessages`-Queue und
persistierten State in Mongo. **Lebt unabhängig von WS-Connections** und
überdauert Connection-Disconnects/Reconnects.

Ein Client darf zu einem Zeitpunkt an einer Session *attachen*. v1 hält die
Attachment exklusiv (genau ein Client pro Session zeitgleich), wodurch die
sessionId zur Bind-Zeit auch eindeutig den aktuell verbundenen Client
identifiziert. Über die Zeit kann derselbe sessionId von verschiedenen Clients
attached werden (sequenziell, nicht parallel).

Der Client adressiert seine Frames im `session`-Channel mit der sessionId.
Eine Connection / `editorId` hat höchstens eine attached Session in v1
(Multi-Session-pro-Editor ist UX-Add, das Envelope ist multiplex-ready ab Tag 1).

## 6. Channels im Detail

### 6.1 `session`

Trägt Chat-Frames für eine `sessionId`. Frame-Payload ist **identisch** zum
heutigen `/brain/{tenant}/ws`-Frame-Format (`MessageType`-Envelope, User-Input,
Assistant-Token-Stream, Tool-Call, Client-Tool-Invoke/Result, …). Nur
ausgepackt aus dem Live-Envelope.

Routing am Face-Pod:
- Lookup Home-Pod via `ProjectManagerService.findProjectEndpoint(tenantId, projectName)`.
- Wenn Home-Pod = aktueller Pod: direkt in den lokalen Chat-Handler.
- Wenn Home-Pod = anderer Pod: über `/internal/{tenant}/ws/chat` getunnelt (siehe §8).

### 6.2 `documents`

Subscribe/unsubscribe für Dokument-Pfade. Live-Updates für editiertes oder
nur betrachtetes Document. Funktioniert für jeden Pod, **kein** Home-Pod-Constraint.

Payload-Typen (informell, kein Implementierungs-Scope in v1):
- `subscribe { path }` — Server prüft ACL via `DocumentService`, fügt
  `(path, editorId)` zur Subscriber-Registry hinzu.
- `unsubscribe { path }` — entfernt.
- `changed { path, originEditorId, ... }` — Server → Client, ausgelöst durch
  `DocumentChangedEvent`.
- `write { path, editorId, range/patch }` — Client → Server, Write-Capability
  durch `editorId` belegt. (Genaue Patch-Semantik ist Folge-Design.)

Echo-Suppression: Client filtert eingehende Events mit eigener `editorId` aus.

### 6.3 `notify`

User-bound Inbox-/Notification-Push. Sessionübergreifend — wenn ein Process
in einer fremden Session eine NOTIFY auslöst, kommt sie auch in einem
`documents.html`-Tab ohne aktive Chat-Session an.

Bedient die Use-Cases aus `specification/public/user-notification-channel.md`
(Aufmerksamkeits-Channel) — heute session-bound am Chat-WS, neu auf
Connection-/User-Ebene.

### 6.4 `progress`

`PROCESS_PROGRESS`-Side-Channel (`specification/public/user-progress-channel.md`):
flüchtige Status/Metric/Plan-Updates für sichtbare Engine-Aktivität. Bleibt
session-bound (Progress *gehört* zu einem Think-Process in einer Session),
fließt aber wie Chat über den Tunnel zum Face-Pod, falls Home-Pod ≠ Face-Pod.

### 6.5 `control`

- Keepalive / Ping-Pong.
- Auth-Refresh: Client schickt neues JWT, Server validiert und übernimmt,
  ohne dass die WS getrennt werden muss. Subscriptions bleiben.
- Capability-Handshake: Client meldet bei Open seine Fähigkeiten (welche
  Editor-Features, welche Client-Tool-Handler).
- `editor_register` / `editor_release` / `editor_heartbeat`.
- `session_open(sessionId)` / `session_close(sessionId)`.

## 7. Face-Pod als Proxy

Der Pod, auf dem die externe `/brain/{tenant}/ws`-Connection landet, ist der
**Face-Pod** für diese Connection. Er ist verantwortlich für:

1. **WS-Termination:** Auth, Envelope-Demux, Channel-Dispatch.
2. **`documents`/`notify`/`progress`/`control`:** lokal verarbeiten,
   cluster-fan-out für `documents` über bestehende Mechanik.
3. **`session`:**
   - Erstes Frame für `sessionId` → Home-Pod-Lookup.
   - Falls Home-Pod = Self: lokaler Chat-Handler übernimmt (genau wie heute).
   - Falls Home-Pod = anderer Pod: Tunnel via `/internal/{tenant}/ws/chat`
     öffnen (oder aus Pool holen), beide Richtungen 1:1 durchreichen.

### 7.1 Tunnel-Pool

Face-Pod hält upstream-WS pro Home-Pod gepoolt. Mehrere `sessionId`s zum
gleichen Home-Pod teilen *eine* Tunnel-Verbindung (mit `sessionId` im Frame
zur Disambiguierung), solange die Frame-Surface das zulässt. Alternativ: eine
Tunnel-Verbindung pro `sessionId` — einfacher, etwas teurer in Verbindungen.
Detail-Entscheidung in der Spec.

### 7.2 Loop-Vermeidung

Face-Pod erkennt eingehende Connection auf `/internal/{tenant}/ws/chat` als
„von einem anderen Pod" via Identity-Handshake. Kein Re-Forwarding eines
bereits getunnelten Frames. Optional `X-Vance-Forwarded-By`-Header zur
Diagnose, aber kein funktionaler Bestandteil.

### 7.3 Disconnect / Failure

- **Externe WS bricht:** Face-Pod räumt Subscribers, editorIds, session-Anmeldungen
  auf. Tunnel zum Home-Pod wird geschlossen, wenn keine andere Session mehr
  dranhängt.
- **Tunnel zum Home-Pod bricht:** Face-Pod schickt `session-tunnel-broken`-Frame
  in den `session`-Channel hoch. Client zeigt Banner, kann re-bind versuchen
  oder Chat abbrechen. **Wichtig:** die externe `/ws/live` lebt weiter —
  `documents`/`notify`/`progress` arbeiten ohne Chat.
- **Home-Pod kommt zurück:** Face-Pod-Tunnel reconnects automatisch beim
  nächsten Session-Frame oder periodischem Heartbeat. Pending-Queue am
  Home-Pod hat den letzten User-Input persistiert; Lane-Turn läuft regulär.

## 8. `/internal/{tenant}/ws/chat`

Pod-zu-pod Chat-Streaming-Tunnel. **Identisches Frame-Format** wie der externe
`/brain/{tenant}/ws/chat` (= renamed Legacy-Endpoint). Genau dasselbe, was der
Home-Pod heute schon als Chat-Frame-Stream verarbeitet.

### 8.1 Auth

- **Off-ingress:** K8s NetworkPolicy + InternalAccessFilter (Pfad-Präfix +
  constant-time Token-Vergleich) schließen den Pfad nach außen ab.
- **Pod-Identity:** Shared-Secret-Handshake (analog `/internal/engine-bind`),
  signed durch den cluster-internen Pod-Token.
- **Forwarded User-/Process-Identity:** Im Handshake-Payload trägt der
  Face-Pod die *getunnelte* Identität mit:
  - `forwardedUserId` / `forwardedJwtClaims` für User-Chat-Tunnel.
  - `forwardedProcessId` / `forwardedSessionId` für Brain-Thread-getriebene
    Chats (relevant erst, wenn `/internal/engine-bind` in einem Folge-Refactor
    auf Chat-Forwarding migriert wird — siehe §11).
- Der Home-Pod-Handler ist *identisch* zum externen Chat-Handler. Er sieht
  eine User-Connection mit verifizierter Identität — ob die Identität direkt
  aus JWT oder aus einem getunnelten Header kommt, ist Sache des
  Handshake-Interceptors.

### 8.2 Lebensdauer

- Persistent, geöffnet vom Face-Pod, geschlossen wenn keine Session mehr
  hängt oder Pool-Idle-Timeout abläuft.
- Reconnect bei Disconnect ist Sache des Face-Pods (siehe §7.3).
- Stateless im Sinne von Frame-Idempotenz: nicht nötig, weil Frame-Strom-
  semantik (sequenzieller User-Input + Token-Stream) keine Replay-Resilienz
  braucht (anders als engine-bind).

## 9. Cluster-Fan-Out für nicht-tunnelbare Channels

Nicht alles fließt durch den Chat-Tunnel — und der existierende
`DocumentChangeRouter` / `/internal/document/changed`-Pfad ist *nicht* das
Vehikel: der routet `DocumentChangedEvent`s nur an den Project-Home-Pod
(broadcastet nur für die System-Projekte `_vance` / `_tenant`) und ist für
Brain-interne Cache-Coherence gedacht, nicht für Live-Push an WS-Clients,
die auf beliebigen Pods hängen.

Stattdessen gehen alle Live-Channels über **Redis Pub/Sub** als
Cross-Pod-Bus:

- **`documents` (presence / changed):** Pro-Pfad-State liegt in einer
  Redis-HASH `vance:{tenant}:documents:viewers:{base64(path)}`; Subscribe
  publishes `"{podId}|{base64(path)}"` auf `documents.presence`, jeder Pod
  liest die HASH und pusht an seine lokalen Subscriber. Für `documents.changed`
  (Folge-Schritt) wird derselbe Mechanismus benutzt: ein eigener Topic
  `documents.changed`, jeder Pod listent und triggert lokalen Fan-Out, wenn
  einer seiner Subscriber den Pfad hört.
- **`notify` / `progress` cross-pod:** analog über Redis-Topics. Diese
  Channels werden *nicht* durch den Chat-Tunnel geleitet, weil sie nicht
  session-getrieben sind.

Redis ist damit Pflicht für jede Live-Funktion. Ohne Redis
(`vance.redis.enabled=false`) bleiben die Channels existent, liefern aber
keine Cross-Pod-Events — der Brain selbst läuft single-Pod weiter.

## 10. Migrationsplan

Releaseable Schritte, jeder eigenständig deploybar:

### Schritt 0 — Vorbereitung
- `WebSocketConfig` so umbauen, dass `VanceBrainProperties.path` durch
  mehrere konfigurierbare Pfade ersetzt wird (für Phase-Übergang).
- Doku in `CLAUDE.md` und `specification/public/web-ui.md` als Kommentar markieren,
  dass eine Architekturänderung in Arbeit ist.

### Schritt 1 — Rename Legacy
- `/brain/{tenant}/ws` → `/brain/{tenant}/ws/chat`. Alter Pfad als Alias
  beibehalten, damit existierende Clients nicht brechen.
- Telemetrie/Logs nehmen die neue Pfad-Information automatisch mit; kein
  separater Aufwand für „alt vs neu"-Trennung nötig.

### Schritt 2 — Neue Endpoints additiv
- `/brain/{tenant}/ws/live` einführen (Multi-Channel-Handler, Envelope,
  Channels session/documents/notify/progress/control).
- `/internal/{tenant}/ws/chat` einführen (pod-zu-pod Chat-Tunnel).
- Face-Pod-Proxy-Logik (Home-Pod-Lookup, Tunnel-Open/-Pool, Frame-Pipe)
  implementieren.
- Subscriber-Registry pro Pod für `documents`/`notify`/`progress`.
- editorId-Konzept implementieren inkl. Heartbeat + ACL-Bindung.
- **Niemand nutzt das neue Endpoint noch produktiv** — additive Phase.

### Schritt 3 — Web-UI migrieren (v1: chat-only)
- `@vance/shared/ws` Connection-Layer auf `/ws/live` umstellen.
- Cortex: Chat-Frames in den `session`-Channel verpacken.
- Multi-Tab: jeder Tab eigene `/ws/live`-Connection (SharedWorker nicht in v1).
- *Ausblick (nicht v1):* `documents`-Subscribe für Cortex-Doc-Tabs,
  `documents.html` als WS-Konsument, Settings-/Profile-/Kit-Editoren mit
  Live-Update. Erst sinnvoll, wenn der `documents`-Channel gebaut ist.

### Schritt 4 — Foot migrieren (v1: chat-only)
- `ConnectionService` in `vance-foot` auf `/ws/live` umstellen.
- Chat-Frames in `session`-Channel verpacken.
- *Ausblick (nicht v1):* `notify`-Channel für Inbox-Glocke auch ohne aktiven
  Chat, sobald der Channel definiert ist.

### Schritt 4b — `vance-fingers` archivieren, nicht migrieren

Der React-Native-Mobile-Client `@vance/vance-fingers` wird **nicht** auf
`/ws/live` umgestellt. Er ist ohnehin mittelfristig durch
`@vance/facelift-bridge` abgelöst (siehe `CLAUDE.md` „Client-Workspace" und
`specification/public/vance-facelift.md`).

Vorgehen:
- Repository-/Package-Status auf „archiviert" setzen (README-Hinweis, ggf.
  pnpm-Workspace-Eintrag entfernen oder als deprecated markieren).
- Build-Skripte nicht mehr aktiv halten, aber Code im Repo lassen.
- Eine spätere Wiederbelebung — falls überhaupt — passiert als Extension von
  `vance-facelift`, nicht als eigenständiger Client. Damit erbt die mobile
  Variante automatisch das `/ws/live`-Verhalten der Web-UI.

### Schritt 5 — Legacy entfernen
- Telemetrie zeigt 0 Traffic auf `/brain/{tenant}/ws`-Alias → Alias entfernen.
- Nach Beobachtungsperiode auch `/brain/{tenant}/ws/chat`-Handler entfernen.

### Schritt 6 — End-State-Rename
- `/brain/{tenant}/ws/live` → `/brain/{tenant}/ws`. Suffix fällt weg, weil
  nichts mehr gegenüber abzugrenzen ist.
- Clients ein letztes Mal nachziehen (oder im Handshake transparent über
  HTTP-Redirect/Server-Hint).

### Schritt 7 — Spec retrospektiv schreiben

Die finale Spec entsteht **erst jetzt**, basierend auf dem, was tatsächlich
gebaut und im Betrieb beobachtet wurde — nicht vorher als Vorhersage. Dieses
Planungsdokument bleibt als Pfad-Dokumentation erhalten, die Spec
(`specification/public/live-ws.md` o.ä.) wird unabhängig davon neu geschrieben und
referenziert nur das End-Verhalten, keine Migrationsschritte mehr.

## 11. Nicht im Scope (Folge-Refactors)

Klar getrennt von diesem Plan:

- **`/internal/engine-bind` Konsolidierung:** das engine-bind-Protokoll ist
  konzeptionell ein Sonderfall des Chat-Forwarding-Modells. Es könnte
  langfristig auf `/internal/{tenant}/ws/chat` mit Process-Identity migrieren,
  und der `EngineMessageReplayer` müsste neu verortet werden. Eigener
  Refactor mit eigenem Risiko (Outbox-Durability-Frage, Sender-Crash-
  Resilienz). **Hier nicht angefasst.**
- **Tenant-Rename für `/internal/engine-bind` und `/internal/document/changed`:**
  beide haben heute keinen Tenant im Pfad. Konsistenz-Refactor — wird beim
  jeweiligen Migration-Schritt mitgenommen, nicht jetzt.
- **Multi-Chat pro Connection:** Envelope ist multiplex-ready, aber UX
  beschränkt v1 auf einen `sessionId` pro Connection. Embedded Mini-Chats in
  Editoren, Multi-Pane Cortex etc. sind UX-Erweiterungen, nicht
  Protokoll-Erweiterungen.
- **CRDT / Multi-User-Konflikt-Resolution:** Sub/Pub-Architektur trägt
  mehrere Subscriber pro Pfad (auch Multi-User), aber gleichzeitiges
  Schreiben verschiedener User braucht Konflikt-Logik (Last-write-wins,
  Optimistic-Lock-Banner, CRDT). Eigene Entscheidung, nicht Teil des
  Live-WS-Refactors.
- **Document-Channel Write-API (`write { path, range, patch }`):** Form der
  Patch-Semantik (Range-basiert, Operational-Transform-fähig, Append-only)
  ist eigenes Design. Hier nur als Existenz erwähnt.
- **SharedWorker für Multi-Tab-Connection-Sharing:** Optimierung, nicht v1.
- **AI-Co-Editing UX (Range-Highlight, Suggestion-Mode):** das ist die
  Anwendung *oben drauf* — kommt nach dem Live-WS-Fundament.
- **`vance-fingers` Migration:** der React-Native-Mobile-Client wird *nicht*
  auf `/ws/live` umgestellt. Stattdessen Archivierung (siehe §10 Schritt 4b).
  Falls Mobile später wieder aufgegriffen wird, dann als Extension von
  `vance-facelift` (Capacitor-Wrapper um die Vue-Web-UI), die das Verhalten
  von `/ws/live` automatisch erbt.

## 12. Offene Punkte

Vor Spec-Finalisierung zu klären:

1. **Auth-Mechanismus für `/internal/{tenant}/ws/chat`:** Shared-Secret (wie
   `engine-bind`) oder mTLS zwischen Pods? Wenn mTLS bereits clusterweit
   etabliert ist, sollte das bevorzugt werden.
2. **JWT-Refresh über getunnelte Verbindung:** wenn der User refresht, wie
   propagiert sich das Token an den Home-Pod-Connect? Variante A: dedizierter
   `control`-Frame im Tunnel, der die Identität im Home-Pod aktualisiert.
   Variante B: Tunnel-Replace bei Refresh.
3. **Backpressure pro Channel:** mit Multiplex auf einer Connection kann
   `documents` den `session`-Stream theoretisch blockieren, wenn die WS-
   Send-Queue verstopft. Pragmatisch: erstmal beobachten, nicht voroptimieren.
   Aber im Hinterkopf, falls große Document-Payloads häufig fließen.
4. **Tunnel-Pool-Granularität:** ein Tunnel pro Home-Pod (geteilte sessionId-
   Disambiguierung) oder ein Tunnel pro Session? Erstes ist effizienter,
   zweites einfacher.
5. **Concrete cross-pod Mechanik für `notify` und `progress`:** prüfen ob
   `/internal/document/changed`-Pattern direkt wiederverwendet werden kann,
   oder ob ein analoger Endpoint zu bauen ist. Code-Recherche steht aus.
6. **End-State-Rename in Schritt 6:** wie der `/ws/live` → `/ws`-Umstieg in
   der Web-UI ohne breaking-change geht — transparenter HTTP-Redirect beim
   Handshake oder koordinierter Client-Release.

## 13. Referenzen

- `specification/public/web-ui.md` — heutige Web-UI-Connection-Layer-Konventionen
- `specification/public/cortex.md` — Cortex Client-Tool-Protokoll, Soft-Lock
- `specification/document-change-events.md` — `DocumentChangeRouter`,
  `/internal/document/changed`
- `specification/public/user-notification-channel.md` — NOTIFY-Side-Channel
- `specification/public/user-progress-channel.md` — PROCESS_PROGRESS-Side-Channel
- `specification/public/websocket-protokoll.md` — bestehendes Chat-WS-Frame-Format
- `specification/public/architektur-scopes-clients.md` — Scope-/Session-/Client-Modell
- Code: `repos/vance/server/vance-brain/src/main/java/de/mhus/vance/brain/ws/`
  (`WebSocketConfig.java`, `VanceWebSocketHandler.java`,
  `VanceBrainProperties.java`)
- Code: `repos/vance/server/vance-brain/src/main/java/de/mhus/vance/brain/cluster/`
  (`ClusterService.java`, `ProjectManagerService.java` —
  `findProjectEndpoint`, `isLocalPod`)
- Code: `repos/vance/client/packages/vance-face/src/cortex/clientToolService.ts`
  — heutige Client-Tool-Implementierung
