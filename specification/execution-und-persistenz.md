# Vancetope — Execution & Persistenz

> **Stand Vancepire:** Es gibt genau einen Server-Prozess. Die Abschnitte über Pod-Ownership, Session-Leases, Weiterleitung zwischen Pods und Pod-Shutdown beschreiben Vancetope; Speicherarten und Write-Through gelten weiter. Projekte: `specification/public/project-lifecycle.md`.

> Wie Vancetope seinen Laufzeit-Zustand organisiert: welche Daten wann persistiert werden, welche Pods welche Think-Processes fahren dürfen, wie Clients auf autonome Sessions zugreifen.
> Siehe auch: [architektur-scopes-clients §2](public/architektur-scopes-clients.md) | [think-engines](public/think-engines.md) | [mcp-tool-routing](public/mcp-tool-routing.md) | [memory-knowledge-management](public/memory-knowledge-management.md)

---

## 1. Drei Memory-Typen

Vancetope unterscheidet drei Arten von Laufzeit-Daten. Sie sind orthogonal und liegen in separaten MongoDB-Collections.

| Typ | Collection | Scope | Inhalt |
|-----|-----------|-------|--------|
| **Chat-Memory** | `ChatMessage` | Session | User↔Assistant-Dialog, System-Prompts, Tool-Call/Result-Paare, die im Chat sichtbar waren |
| **Think-Process-Memory** | `ThinkProcessMemoryEntry` | Think-Process | LLM-Conversation-Turns, Tool-Calls, Tool-Results, Steering-Hints, Zwischenergebnisse — das Arbeitsgedächtnis einer Think Engine |
| **Task-Node-Status** | `Node` | Task | Was als Nächstes zu tun ist, Ergebnisse, Status (`pending`/`running`/`done`/…), Kind-Relationen — das Strukturmodell des Task-Baums |

### Abgrenzung zum Knowledge-Memory

Die drei oben genannten Typen sind **Laufzeit-Daten**, die im Verlauf einer Arbeit anfallen. Das ist **nicht** dasselbe wie das **Knowledge-Memory** aus [memory-knowledge-management](public/memory-knowledge-management.md) — dort geht es um langlebige, user-kuratierte Dokumente mit Tags, Ordnern und RAG-Indexierung.

Fließrichtung: Think-Process-Memory und Task-Node-Status können am Ende eines Tasks in Knowledge-Memory-Dokumente promoted werden, aber sie sind nicht dasselbe.

### Feld-Skizzen

`ChatMessage`:
- `id`, `sessionId`, `thinkProcessId` (nullable — Zuordnung zu einer Think-Process, wenn die Message während Think-Process-Arbeit fiel), `role` (`user`/`assistant`/`system`/`tool`), `content`, `timestamp`

`ThinkProcessMemoryEntry`:
- `id`, `thinkProcessId`, `nodeId` (nullable), `type` (`llm-turn`/`tool-call`/`tool-result`/`steer`), `content`, `timestamp`

`Node` (Task-Baum-Knoten, intern zum Think-Process): wie in bisherigen Specs.

Die konkrete Schema-Finalisierung passiert mit der ersten Implementierung.

---

## 2. Persistenz-Prinzip: Write-Through

**Jede** neue Chat-Message, **jeder** Think-Process-Memory-Eintrag, **jede** Task-Node-Status-Änderung wird sofort in MongoDB geschrieben. Es gibt keinen In-Memory-State, der erst „beim Disconnect" oder „beim Shutdown" weggeschrieben wird.

### Konsequenzen

- Client-Disconnect ist trivial — nichts muss gespeichert werden, weil alles schon persistent ist.
- Pod-Crash verliert höchstens den gerade laufenden LLM-Call — nicht den akkumulierten Zustand.
- Multiple Pods können read-only parallel auf denselben Session-State lesen (z.B. eine Brain Web UI zum Monitoring).
- Keine „Save"-Aktion im UI, keine „Dirty"-Flags.

---

## 3. Session-Typen

Eine Session existiert in zwei Ausprägungen. Der Typ wird **bei Erstellung** festgelegt (Feld `sessionType: interactive | autonomous`) und ist danach **fix** — es gibt keinen Laufzeit-Switch.

| Aspekt | Interactive | Autonomous |
|--------|-------------|------------|
| **Pod-Binding** | am **Home Pod** des Projekts (Entry Pod proxied bei Bedarf) | **Lease Holder** via TTL-Lease |
| **Client-Tool-Nutzung** | ja (Shell, Filesystem, Git, Client-MCP) | nein — nur server-side Tools |
| **Lebt ohne Client?** | nein — Think-Processes werden bei Disconnect suspendiert | ja — läuft auf dem Lease Holder weiter |
| **Steering durch Client** | über Entry Pod, der zum Home Pod proxied | fernsteuerbar über beliebigen Brain-Prozess (REST-Forward) |

### 3.1 Interactive Session

- Eine Interactive Session ist an das **Home Pod** ihres Projekts gebunden — den Brain-Prozess, der das Projekt geclaimt hat. Identifiziert via `ProjectDocument.homeNode` (Cluster-Node-Name aus der `brain_pods`-Registry, gepflegt durch `ProjectService.claim` / `ProjectManagerService`); IP+Port werden on-demand via `ClusterService.resolveEndpoint(homeNode)` aufgelöst. Workspace und stateful Tools des Projekts leben dort und können nicht ohne Datenmigration auf einen anderen Brain-Prozess wandern.
- Der Client kann an einen beliebigen Brain-Prozess connecten (LoadBalancer-Decision). Dieser **Entry Pod** resolved den Home Pod über `Project.homeNode` + Registry-Lookup und proxied die WebSocket-Verbindung dorthin — die Mechanik ist in [engine-message-routing](engine-message-routing.md) spezifiziert (Working WS, Direct- vs. Tunnel-Mode, Same-Pod-Loopback).
- Alle Think-Processes der Session laufen auf dem Home Pod. Tools aller Location-Typen sind nutzbar (siehe [mcp-tool-routing](public/mcp-tool-routing.md)).
- Am `SessionDocument` werden die Client-Connection-ID und der Brain-Endpoint des aktuellen Entry Pods gespeichert. Das Home-Pod-Binding der Session ergibt sich aus dem zugehörigen Projekt und ändert sich beim Reconnect nicht.

**Client-Disconnect** (sauber oder Connection-Lost):
- Session-Status → `suspended`.
- Alle Think-Processes der Session werden via Suspend-Kaskade auf `suspended` gesetzt (der laufende LLM-Call bzw. Tool-Call wird am nächsten Lane-Boundary gestoppt; die Think-Process ist nicht `stopped` und auch nicht user-seitig `paused`).
- Laufende Task-Status werden auf einen konsistenten Stand zurückgerollt (das letzte erfolgreich abgeschlossene Node-Result ist der neue Anker).
- Write-Through garantiert, dass nichts verloren geht.

**Reconnect** (ggf. an anderem Entry Pod):
- Client verbindet sich. Client-Fingerprint (`machineId`, `workingDir`) wird gegen den gespeicherten Wert geprüft — Policy siehe [think-engines §6](public/think-engines.md).
- Bei passendem Fingerprint: Session wird auf `active` gesetzt, der neue Entry-Pod-Endpoint und `boundConnectionId` atomar am `SessionDocument` eingetragen. Der Entry Pod proxied die WS-Verbindung zum Home Pod. Think-Processes (auf dem Home Pod) gehen von `suspended` auf `ready`.
- `ready` ≠ automatisches Weiterlaufen. Think-Processes führen erst bei explizitem `process-resume` / `process-continue` den nächsten Schritt aus — WLAN-Flackern soll keinen Process hin und her wackeln lassen.

### 3.2 Autonomous Session

- Läuft unabhängig von Client-Connections auf einem dedizierten Brain-Prozess (**Lease Holder**). Im Unterschied zum Home-Pod-Binding einer Interactive-Session ist diese Bindung TTL-basiert und kann wechseln.
- Ownership-Modell: `SessionLeaseDocument` mit `sessionId`, `ownerPodId`, `ownerPodIp` (Brain-Endpoint im Format `host:port`), `leaseUntil` (TTL), `heartbeatAt`. Die Feldnamen behalten das `owner`-Präfix als Code-Identifier; in den Spec-Texten sprechen wir vom **Lease Holder**.
  - Der Lease Holder erneuert den Heartbeat im festen Intervall und verlängert `leaseUntil`.
  - Bei Lease-Expiry (Pod-Crash, Netzwerk-Partition) kann ein anderer Brain-Prozess die Session via atomic `findAndModify` übernehmen.
  - Bei graceful Pod-Shutdown: Lease Holder gibt den Lease explizit frei, Think-Processes werden auf `suspended` gesetzt. Entweder holt ein anderer Brain-Prozess die Session direkt in einen neuen Lease (Processes gehen dort wieder auf `ready`) — oder die Session bleibt suspended, bis ein Client sie anstößt.
- Think-Processes dürfen nur Tools mit `location: server` (oder `location: both` mit Server-Fallback) verwenden. Siehe [mcp-tool-routing](public/mcp-tool-routing.md). Eine Think-Process, die ein `client`-Tool benötigt, blockiert mit klarer Fehlermeldung.
- Steering durch Clients läuft über das Command-Routing in §4.

---

## 4. Command-Routing für Autonomous Sessions

Der Client verbindet sich auf einen beliebigen Brain-Prozess (der Cluster-Load-Balancer entscheidet). Wenn der Client ein Command an eine Autonomous Session schickt:

1. Der **Entry Pod** liest das `SessionLeaseDocument` zur `sessionId` und findet `ownerPodIp` — den Brain-Endpoint des Lease Holders.
2. Ist der Entry Pod selbst Lease Holder → Command lokal verarbeiten.
3. Ist ein anderer Brain-Prozess Lease Holder → Entry Pod macht einen internen REST-Forward an `http://<ownerPodIp>/internal/session/<sessionId>/command` mit dem Command-Payload (`ownerPodIp` ist der `host:port`-Endpoint, der Port steckt schon im Feldwert).
4. Lease Holder verarbeitet, gibt Antwort zurück, Entry Pod streamt zum Client.

**Gewählte Lösung: Endpoint-basierter REST-Forward.** Gründe: `ownerPodIp` ist ohnehin im Lease persistiert, kein Pub/Sub-System nötig, niedrige Latenz, einfach zu debuggen.

### Caveats

- Der interne REST-Endpoint wird **nicht** über Ingress exponiert — Brain-zu-Brain-Aufruf innerhalb des Clusters, abgesichert via Kubernetes NetworkPolicy.
- Brain-Endpoints ändern sich bei Pod-Restarts. Stale-Reads auf das Lease werden via Retry + Re-Lookup abgefangen; die Lease-`ownerPodId` dient als Sanity-Check gegen den aufgerufenen Endpoint.
- Streaming (LLM-Token-Streaming vom Lease Holder über den Entry Pod zum Client): zweistufiger Forward (Lease Holder ↔ Entry Pod via WebSocket oder Server-Sent-Events, Entry Pod ↔ Client wie gewohnt). Details mit erster Implementierung.

Eine allgemeinere **Remote-Control-API** (generische Fernsteuerung von außen, z.B. durch andere Systeme oder andere Brain-Instanzen) wird später separat spezifiziert.

---

## 5. Pod-Shutdown-Verhalten

**Graceful Shutdown** (SIGTERM, Kubernetes Pod-Termination mit Grace-Period):

1. Stop accepting new WebSocket connections.
2. Für alle **Interactive Sessions, deren Home Pod dieser Brain-Prozess ist:** aktiven Client (über den jeweiligen Entry Pod) informieren (`session.suspended`-Message), alle Think-Processes auf `suspended` (Suspend-Kaskade), Session auf `suspended`. Die Projekt-Claims (`ProjectDocument.homeNode`) dieses Brain-Prozesses bleiben technisch stehen, werden aber beim nächsten Pod-Boot von `ProjectStartupReclaimer` (siehe [project-lifecycle.md §6.1](public/project-lifecycle.md)) als stale erkannt und nullified — die Arbeitsdaten liegen auf dem Runner und sind von jedem Brain-Prozess aus erreichbar.
3. Für alle Interactive Sessions, bei denen dieser Brain-Prozess nur **Entry Pod** ist (also nur Connection-Proxy zu einem anderen Home Pod): nur die Client-Connection schließen — die Session selbst läuft auf ihrem Home Pod weiter und nimmt die Connection beim Reconnect über einen neuen Entry Pod wieder auf.
4. Für alle **Autonomous Sessions** mit Lease auf diesem Brain-Prozess: Think-Processes auf `suspended`, Lease explizit freigeben, Session-Status bleibt erhalten. Andere Brain-Prozesse oder der nächste Client-Befehl können sie wieder aktivieren (Processes gehen dort auf `ready`).
5. Write-Through-Prinzip bedeutet: keine expliziten Flush-Aktionen nötig.
6. Prozess beendet sich.

**Pod-Crash** (kein graceful Shutdown):

- Write-Through hat bis zum letzten synchronen Write alles persistiert.
- **Interactive (Entry Pod gecrasht):** Client-Connection bricht. Client reconnected an einen anderen Brain-Prozess, der wieder zum Home Pod proxied. Aus Sicht des Home Pods war nur die Connection abgerissen — Think-Processes gehen via Suspend-Kaskade auf `suspended`, sobald die Connection als verloren gilt, und beim Reconnect wieder auf `ready`.
- **Interactive (Home Pod gecrasht):** Session ist nicht erreichbar, bis der Cluster reagiert. Der `ProjectStartupReclaimer` des nächsten startenden (oder bereits laufenden) Brain-Prozesses sieht den toten Cluster-Node nicht mehr in der Registry und nullified `Project.homeNode`. Bei `requiresOwnerPod=true` zieht der `ProjectWakeupTick` (siehe [project-lifecycle.md §6.2](public/project-lifecycle.md)) das Projekt aktiv auf einen lebenden Pod; sonst übernimmt der nächste Trigger / die nächste Client-Anfrage. Stale-Reads auf `Project.homeNode` werden vom Entry-Pod-Routing-Cache via Retry + Re-Lookup abgefangen (`PodRoutingCache`, `brain/cluster/forward`). Ist der Brain-Prozess dauerhaft tot, übernimmt ein anderer Pod per Lease; Arbeitsdaten liegen auf dem Runner und gehen nicht mit.
- **Autonomous:** der Lease läuft aus. Ein anderer Brain-Prozess kann via atomic `findAndModify` übernehmen, sobald ein Client oder ein Scheduler das anstößt.

---

## 6. Bezug zu anderen Specs

- [architektur-scopes-clients.md §2](public/architektur-scopes-clients.md) — Session-Grundmodell, Client-Bindung; die zwei Session-Typen werden dort referenziert.
- [think-engines.md](public/think-engines.md) — Think Engine Registry, Think-Process-Lifecycle und Status-Set. Der `suspended`-Status wird hier durch Disconnect und Pod-Shutdown ausgelöst; `paused` bleibt User-Pause.
- [mcp-tool-routing.md](public/mcp-tool-routing.md) — das bestehende `location`-Feld (`server`/`client`/`both`) regelt, welche Tools in Autonomous Sessions zulässig sind. Die `offline_strategy` greift dort, wo Autonomous Sessions Tools mit `location: client` ansprechen würden.
- [memory-knowledge-management.md](public/memory-knowledge-management.md) — Knowledge-Memory (Dokumente, Tags, RAG) ist getrennt von den drei Laufzeit-Memory-Typen hier.
- [engine-message-routing.md](engine-message-routing.md) — Working-WS-Pattern für Client→Engine und Engine→Engine, EngineMessageDocument-Persistenz, Tunnel- vs. Direct-Mode.

---

## 7. Offene Punkte

- **Internal REST-Endpoint für Command-Forward**: Auth zwischen Brain-Prozessen (interner JWT, Service-Account-Token, mTLS?) und genauer Pfad — offen für erste Implementierung. Der Port steckt im `host:port`-Brain-Endpoint, ist also kein separater Konfig-Punkt mehr.
- **Streaming über Pod-Grenzen**: konkretes Protokoll für Token-Streaming vom Lease Holder über den Entry Pod zum Client — offen.
- **Sharding-Strategie für neue Projekte**: wer entscheidet, auf welchem Brain-Prozess ein neu angelegtes Projekt sein Home findet (Created-By-Pod, Lazy-Claim, Round-Robin, Headroom-aware)? In v1 vermutlich Created-By-Pod als pragmatischer Default mit späterer Re-Sharding-Migration. Offen für erste Cluster-Deployments.
- **Lease-TTL und Heartbeat-Intervall**: Initial-Werte (z.B. TTL 30s, Heartbeat alle 10s) mit erster Implementierung empirisch festlegen.
- **Promotion von Think-Process-Memory in Knowledge-Memory**: Triggerpunkte (Task-Abschluss, Think-Process-Abschluss, manueller User-Befehl) und Selektions-Regeln offen. Teil einer späteren Knowledge-Memory-Iteration.
- **Autonomous-Session-Erzeugung aus einer Interactive-Session**: kein Laufzeit-Switch, aber eventuell Comfort-Feature „neue Autonomous Session mit diesem Goal starten" — später.
