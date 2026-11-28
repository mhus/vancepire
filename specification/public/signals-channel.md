# Signals Channel — Generic Ephemeral Per-Document Signals

> Live-WS-Channel `signals`: pro Dokument-Pfad subscriben und **ephemere,
> dokument-bezogene Signale** empfangen. **Reines Fan-Out** — kein persistenter
> State, keine History, best-effort, **kein DB-Write**. Ein generisches Frame
> `SignalFrame{path, signal, data}`: `signal` diskriminiert die Art, `data`
> trägt die Payload.
>
> Status: v1 produktiv.
>
> Siehe auch [`live-ws.md`](live-ws.md) (Envelope-Rahmen, Channel-Inventar) und
> `pointers-channel.md` (dasselbe roster-freie Fan-Out-
> Muster). Historie: `planning/agent-compose-run.md` §5.

## 1. Zweck

Ein Kanal für **flüchtige Signale, die zu einem Dokument gehören** und an dessen
aktuelle Betrachter gehen sollen — ohne den Dokument-Zustand anzufassen. Das
Musterbeispiel: „auf dieser Seite läuft gerade ein Compose-Run". Solche
transienten Signale gehören **nicht** in einen Dokument-Write (der kostet
Redis-Publish auch ohne Viewer, ist ein Archiv-Versions-Kandidat und kollidiert
mit einem offenen ungespeicherten Editor-Buffer) und **nicht** in die Presence
(die beantwortet „wer schaut", nicht „was passiert").

Der Kanal ist bewusst **generisch**: neue Signal-Arten (z.B. ein künftiges
`compose-kill`/`run-kill`) reiten über denselben `signal`-Diskriminator mit,
ohne neue Wire-Typen. „pointers" ist der High-Frequency-Cursor-Kanal; `signals`
ist der Low-Frequency-Ereignis-Kanal.

## 2. Wire-Format

Jedes Frame liegt in einem [`LiveEnvelope`](live-ws.md#3-envelope-format) mit
`channel: "signals"`:

```json
{ "channel": "signals",
  "payload": { "type": "signal",
               "data": { "path": "notes/build.compose.yaml",
                         "signal": "compose-run",
                         "data": { "runId": "cr-1a2b", "status": "running",
                                   "workspace": "build" } } } }
```

| Type (`type`) | Richtung | Payload |
|---|---|---|
| `subscribe` | C → S | `{ path }` |
| `unsubscribe` | C → S | `{ path }` |
| `unsubscribe-all` | C → S | leer |
| `signal` | S → C | `SignalFrame` = `{ path, signal, data? }` |

- **`signal`** — String-Diskriminator der Signal-Art (`"compose-run"`, …).
- **`data`** — optionale, getypte Zusatz-Map (`Map<String, Object>`); der Server
  reicht sie 1:1 durch, ohne sie zu lesen. Die Semantik legt der jeweilige
  Konsument fest (siehe §5).
- **Server-originär.** Anders als `pointers` gibt es (in v1) **keinen** inbound
  `signal`-Typ: der Client subscribed nur, um zu empfangen; Signale erzeugt der
  Brain. Ein künftiges client→server-Signal (echtes run-kill) würde einen
  inbound `signal`-Case im Channel-Handler ergänzen.
- **Kein Self-Filter nötig** — der Producer ist der Server, nicht eine
  Client-Connection.

## 3. Server-Architektur

Gespiegelt zu `ws.pointers`, aber ohne Rate-Cap/Leave:

| Klasse | Verantwortung |
|---|---|
| `SignalChannelHandler` | Frame-Demux (`subscribe`/`unsubscribe`/`unsubscribe-all`), Subscribe-Cap (100/Connection) |
| `SignalBroadcaster` | Per-Pfad-Subscriber-Set (RAM), `broadcast(tenantId, SignalFrame)` → lokaler Fan-Out + Redis-Publish, **tenant-gescoped** |

Der einzige serverseitige State ist die Per-Connection-Subscription-Menge im
RAM (Fan-Out-Adressierung + Cleanup-on-Disconnect). Ein Broadcast auf einen Pfad
**ohne lokale Subscriber ist ein No-op** — ein Producer zahlt nichts, wenn
niemand zusieht.

**Tenant-Scoping:** Pfade können über Tenants kollidieren; der Fan-Out stellt
nur an Subscriber zu, deren `ConnectionContext`-Tenant zum Signal-Tenant passt
(strenger als `pointers`, weil Signale Run-IDs tragen).

## 4. Client-Architektur

Im `wsConnectionStore` (`vance-face`): `subscribeSignals(path)` /
`unsubscribeSignals(path)` + `onSignal(path, handler)` — per-Pfad-Callbacks,
Reconnect-Resubscribe (desired-set) wie bei `pointers`. Ein `signal`-Frame wird
nach `data.path` an die registrierten Handler dispatcht.


## 5a. Konsument: Projekt- und Runner-Status

Der Pfad `_status` ist kein Dokumentpfad, sondern der Status-Feed des Mandanten
(ein Abonnement trägt alle Projekte). Reine Information für den Nutzer.

| `signal` | `data` | wann |
|---|---|---|
| `project-state` | `{ project, liveState, expiresAtMs }` | Claim, Takeover, Zustandswechsel (`STARTING`/`RUNNING`/`STOPPING`), Release (`STOPPED`), Lease-Erneuerung |
| `runner-state` | `{ runnerId, phase, restarts, lastSeenAtMs, observedAtMs, expiresAtMs }` | jeder Durchlauf des Cloud-Controllers (Anus) |

- **Startzustand** liefert die Projektliste (`GET /brain/{tenant}/projects`, WS
  `project.list`), nicht der Kanal: `ProjectSummary.liveState`, `liveExpiresAtMs`,
  `runner`. Quelle ist Redis (`vance:{tenant}:live:project:{name}` und
  `…:live:runner:{runnerId}`, jeweils mit TTL); **fehlt der Eintrag, ist der
  Zustand `UNKNOWN`** (nicht `STOPPED`).
- **Ablauf:** Ein Eintrag gilt bis `expiresAtMs`. Der Client zeigt danach
  `UNKNOWN`, ohne auf ein Event zu warten. Das Brain erneuert die Projekt-
  Einträge mit der Lease, der Controller die Runner-Einträge mit jedem Lauf.
- **Runner-Zuordnung** über `runnerId` (Projekt-Bindung vor Tenant-Bindung,
  `RunnerBindingService`). Das Brain liest keine Daten des Runners; der Runner
  schreibt Schlüssel und Event.
- **Rechte:** `project-state`-Frames erreichen nur Abonnenten mit READ auf dem
  Projekt (`SignalBroadcaster.restrictAudience`, pro Pfad); `runner-state`
  trägt keine Projektnamen.
- Details und Entscheidungen: `planning/project-runner-status.md`.

## 6. Nicht im Scope (bewusst)

- **Persistenz / History / Replay** von Signalen — fire-and-forget.
- **Reliable delivery / Buffering.**
- **Roster / Presence** — „wer schaut" ist Sache des `documents`-Channels.
- **Ergebnis-/State-Transport** — Signale sind Trigger/Status, keine Nutzlast-
  Kanäle; echter Zustand fließt über REST/Dokument.
- **Client→Server-Signale** (v1) — nur Subscribe + Server-Push; inbound kommt,
  wenn ein Konsument (run-kill) es braucht.

## 7. Code-Anker

| Aspekt | Datei |
|---|---|
| Channel-Handler | `vance-brain/.../ws/signals/SignalChannelHandler.java` |
| Broadcaster + State | `vance-brain/.../ws/signals/SignalBroadcaster.java` |
| Channel-Demux (Routing) | `vance-brain/.../ws/LiveWebSocketHandler.java` (`signals`-Case + Unsubscribe-on-Close) |
| Wire-DTOs | `vance-api/.../ws/SignalFrame.java`, `SignalSubscribeRequest.java` |
| MessageType | `vance-api/.../ws/MessageType.java` (`SIGNAL*`-Konstanten) |
| Status-Feed `_status` | `vance-brain/.../project/ProjectLiveService.java`, Speicher `vance-shared/.../livestate/LiveStateStore.java` |
| Client-Wiring | `vance-face/src/ws/wsConnectionStore.ts` (signals-Section) |
| Tests | `vance-brain/.../ws/signals/SignalBroadcasterTest.java` |
