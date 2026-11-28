# Vancetope — Engine Message Routing

> Wie Engines untereinander und mit Clients kommunizieren: über **Working WebSockets** mit Mongo-basierter Persistenz für At-Least-Once-Garantien. Vereinheitlicht Client→Engine und Engine→Engine zu einem Pattern.
>
> Siehe auch: [execution-und-persistenz](execution-und-persistenz.md) | [eddie-engine](public/eddie-engine.md) | [arthur-engine](public/arthur-engine.md) | [user-progress-channel](public/user-progress-channel.md)

---

## 1. Zweck

Sessions und Think-Processes laufen auf dem Brain-Prozess. Eddie läuft im User-Projekt-Home und steuert Worker-Engines.

Beide Fälle brauchen denselben Mechanismus: eine **Working WS** zum Brain-Prozess, mit zuverlässiger Message-Persistenz für unterwegs verlorene Frames. Diese Spec definiert das Pattern.

Die heutige `ThinkProcessDocument.pendingMessages`-Embedded-Inbox plus `ParentNotificationListener`-Spiegel-Mechanik wird abgelöst durch eine zentrale `EngineMessageDocument`-Collection und direkten WS-Push.

---

## 2. Topologie-Überblick

Eine **Working WS** ist eine WS-Verbindung, die im Connect-Handshake an eine konkrete Session gebunden wird. Der Brain-Prozess verarbeitet die Session lokal:

```
Client/Eddie ──────► Brain ──► Process (Arthur, etc.)
```

### 2.1 Asymmetrie Client vs. Engine

| Aspekt | Client → Process | Engine → Process |
|---|---|---|
| Eintritt | Web-UI / Foot-CLI | Direkt zum Brain-Endpoint |
| Auth | User-JWT | User-JWT (Pass-Through) |

Engines verbinden direkt mit dem Brain-Prozess, ohne Tunnel-Hop.

---

## 3. EngineMessageDocument

Zentrale MongoDB-Collection, die jede Message ihren kompletten Lifecycle persistiert — von Sender-Insert bis Lane-Verarbeitung.

```java
@Document(collection = "engineMessages")
@CompoundIndex(name = "outbox_replay", def = "{senderProcessId: 1, deliveredAt: 1}")
@CompoundIndex(name = "inbox_drain",   def = "{targetProcessId: 1, drainedAt: 1}")
@Indexed(name = "ttl_drained", expireAfterSeconds = 86400)  // auf drainedAt
public class EngineMessageDocument {
    @Id String messageId;          // ULID/UUID, vom Sender vergeben

    String senderProcessId;
    String targetProcessId;
    EngineMessageType type;        // USER_CHAT_INPUT | PROCESS_EVENT | PROGRESS | CHAT_RESPONSE | …
    String payload;                // JSON; konkretes Schema pro type

    Instant createdAt;             // Sender-Insert
    @Nullable Instant deliveredAt; // Empfänger persistiert (= in Inbox)
    @Nullable Instant drainedAt;   // Lane verarbeitet
}
```

**Lifecycle-Felder als State:**

| State | Bedingung | Bedeutung |
|---|---|---|
| Outboxed | `deliveredAt == null` | Beim Sender persistiert, noch nicht zugestellt |
| Inboxed | `deliveredAt != null AND drainedAt == null` | Beim Empfänger angekommen, wartet auf Lane |
| Drained | `drainedAt != null` | Verarbeitet, wartet auf TTL-Cleanup |

**TTL** auf `drainedAt`: Default `86400s` (24h), konfigurabel via `vance.engine.routing.message-ttl`. Audit-Window für Debugging; nach Ablauf entfernt der Mongo-TTL-Reaper die Einträge.

---

## 4. Working WS Lifecycle (Client-Side)

### 4.1 Connect + Bind im Handshake

Client öffnet WS und sendet im Handshake:

```json
{
  "type": "session-bind",
  "sessionId": "<uuid>",        // bei resume
  "projectId": "<uuid>",        // bei create (alternativ)
  "userToken": "<JWT>",
  "profile": "foot"             // optional, default "web" (siehe §4.1.1)
}
```

Der Brain-Prozess führt aus:
1. JWT validieren, User identifizieren.
2. Wenn `sessionId`: Session laden, Permission prüfen.
3. Wenn `projectId` (Session-Create): Permission prüfen, Project laden; den projektseitigen Bootstrap-Flow synchron triggern, falls noch nicht erfolgt.
4. `profile` wird auf der Session-Lane vermerkt und vom Tool-Resolver konsultiert (siehe §4.1.1).

Bei Resolve-Fehlern (Project nicht claimed, JWT ungültig, Permission denied): Reject-Frame und Close.

### 4.1.1 Connection-Profile

Das `profile`-Feld signalisiert die Art des Connect-Akteurs und steuert sowohl tool-seitige Filter als auch Feature-Verfügbarkeit (z.B. Mediation). Kanonische Werte sind als Konstanten in `Profiles` definiert; der Wert ist als open string typisiert, damit Tenants eigene Profile (`ci-bot`, `kiosk`, …) ergänzen können.

| Profile | Wer | Kontext |
|---|---|---|
| `foot` | Terminal-Client `vance-foot` (Java-CLI) — Slash-Commands + lokale Tools + Workspace | Vollwertiger Desktop-Akteur. |
| `web` (Wire-Default) | Browser-UI `@vance/vance-face` (Vue 3) — Slash-Commands, aber kein lokaler FS-Zugriff | Restriktivste kanonische Variante; Wire-Default wenn `?profile=` weggelassen wird. |
| `mobile` | React-Native-App `@vance/vance-fingers` (Voice-first) | Voice-Output + Voice-Input, beschränkte UI. |
| `eddie` | Eddie als ausgehender Client zu Arthur (siehe §5.1) | Hub-Engine, indirekter Pfad — kein Direkt-Routing zur User-Maschine. |
| `daemon` | Headless `vance-foot -d` (zukünftig) — Tool-Provider ohne Chat-Frontend | Reserviert. |

#### Capability-Mapping

Pro Profile gibt es ein Capability-Bundle, das Tool-Filter und Feature-Gating zusammenfasst. Resolution über `ProfileCapabilities profile.capabilities()`:

| Capability | `foot` | `web` | `mobile` | `eddie` |
|---|---|---|---|---|
| `clientToolsEnabled` | ja (lokales FS, Exec, JS) | nein (Browser hat kein lokales FS) | ja (RN-eigene Tool-Sphere) | **nein** (Routing-Mehrdeutigkeit, siehe [eddie-engine §8.4](public/eddie-engine.md)) |
| `canMediate` | **ja** (`/hub`-Slash-Command als Rückweg, siehe §4.1.2 + [eddie-engine §8.5](public/eddie-engine.md)) | **ja** (Slash-Commands + UI-Button) | **nein** (Voice-only — kein Trigger für Rückweg) | n/a (Eddie ist nicht Empfänger einer Mediation) |
| `forwardingTagsExpected` | nein | nein | nein | ja (`forwardedBy`-Tag bei Side-Channel-Frames, siehe [eddie-engine §7.3](public/eddie-engine.md)) |

**Tool-Filter-Mechanismus**: `Tool.allowedForProfile()` liefert pro Tool den erlaubten Profile-Satz; leeres Set = unrestricted. Client-Tools (`vance-foot/tools/`) überschreiben den Default auf `Set.of(Profiles.FOOT, Profiles.MOBILE)`. `ContextToolsApi.classify(..., profile)` schneidet das Tool-Set vor dem LLM-Call entsprechend zu. Engine-getriebene Features (z.B. Mediation) prüfen die jeweilige Capability direkt vor der Action-Ausführung.

**Profile-Erweiterbarkeit** ist explizit vorgesehen: später denkbar `system` (Service-Account-Engine), `peer` (Tenant-übergreifender Hub), etc. Capability-Mapping wird zentral im `ProfileRegistry` gepflegt; unbekannte Profile fallen auf das `default`-Capability-Bundle zurück (sehr restriktiv).

### 4.1.2 Session-Switch (Server-getriebener WS-Wechsel)

Wenn eine Engine (typisch: Eddie's `MEDIATE`-Action, siehe [eddie-engine §8.5](public/eddie-engine.md)) den Client auf eine andere Session umlenken will, pusht der Server eine `switch-to`-Notification:

```json
{
  "type": "switch-to",
  "data": {
    "targetSessionId": "sess_…",
    "targetProjectId": "klimaschutz-verkehr",
    "targetProcessName": "arthur",
    "voiceAnnouncement": "Ich verbinde dich jetzt direkt mit Arthur."
  }
}
```

**Client-Verhalten**: WS-Instanz schließen, neue WS öffnen (selbe URL, selbe Auth), `session-resume` auf `targetSessionId`. Die alte `sessionId` merken (lokaler Back-Stack — single-level in v1, multi-level in v2).

**Switch-Back** läuft in drei Varianten, alle client-lokal getriggert:

- **Foot/Web Slash-Command `/hub`** — Client führt close + reopen + session-resume auf die gemerkte previous-sessionId aus. **Kein Server-Roundtrip**, keine spezielle Server-Logik. Aus Server-Sicht eine ganz normale WS-Re-Bindung.
- **Web UI-Button** („Zurück zum Hub" während aktivem Switch) — identisch zum Slash-Command.
- **Mobile (`profile=mobile`)**: nicht verfügbar — `canMediate=false`, kein Switch-Initiation, also auch nichts zu beenden.

In v2 kann der Server ein `switch-back`-Frame pushen (z.B. Auto-Return bei Worker-Terminierung); Client behandelt es symmetrisch.

**Keine Server-State-Persistenz**: der Back-Stack lebt allein im Client. Brain-Restart ist dadurch ein No-Op für Session-Switch-State.

### 4.2 Unbind / Rebind

Per Control-Frame `session-unbind` löst der Client die Session-Bindung, ohne die WS abzubauen. `session-bind <other-session>` bindet die WS an eine andere Session. Pro WS gibt es **0 oder 1** aktive Session-Bindung.

---

## 5. Engine-as-Client (Eddie → Arthur)

### 5.1 Mechanik

Eine Engine, die mit einem Process in einem **anderen** Projekt reden will, öffnet eine **eigene Working WS** zur Ziel-Session. Eddie ist der Hauptkonsument; das Pattern ist generell für Cross-Project-Engine-Kommunikation.

```
Eddie (User-Projekt-Home)
    │
    │ WS connect to Brain
    │   Headers: Authorization: Bearer <User-JWT>
    │   Payload: { type: "engine-bind", sessionId: <worker-session>, profile: "eddie" }
    ▼
Arthur Chat-Process (Worker-Projekt-Home)
```

### 5.2 Auth

- **User-JWT-Pass-Through** — Eddie reicht das Token ihres Users durch. Permission-System bleibt user-basiert; Arthur sieht "User X spricht mit mir" (über Eddie als Vermittler).
- Permission-Check: User muss Schreibrecht im Worker-Projekt haben. Eddie agiert ausschließlich im Namen ihres User.

### 5.3 Stateful Connection-Pool

Eddie hält pro aktivem Worker-Projekt **eine** persistente Working WS (long-lived, mit Heartbeat). Vergleichbar mit MCP-SSE-Connections:

- Connection wird beim ersten WS-Bedarf zum Projekt aufgebaut (z.B. erstem `project_chat_send` o.ä. Tool-Call).
- Bleibt offen, solange Eddie aktive Konversation mit dem Worker hat.
- Bei Inaktivität (konfigurabel, z.B. 1h) auto-close mit Persistierung der Worker-Session-ID in Eddies Engine-State, damit Reconnect später möglich ist.
- Reconnect bei Bedarf: WS neu auf, gleiches Bind.

Eddie hat damit zwei Connection-Welten:
- **User-WS** (eingehend, eine pro User-Session) — der Mensch redet mit Eddie
- **Working-WS-Pool** (ausgehend, n Stück) — Eddie redet mit ihren Workern

### 5.4 Initial Project Bootstrap

`project_create` ist **Project-Management-Tool**, **kein** Spawn-Tool für Engines:

1. Eddie ruft `project_create` (Tool) → ProjectManagerService legt das Projekt an.
2. Der Bootstrap-Flow erstellt Session + Standard-Chat-Process (Arthur) — wie für jedes Projekt.
3. `project_create` blockiert synchron, bis Bootstrap fertig ist.
4. Eddie öffnet Working WS zur Ziel-Session.

Es gibt **kein** dediziertes Eddie-Tool, das Arthur spawnen würde — das System macht das automatisch beim Project-Bootstrap.

---

## 6. Message-Type-Routing in Eddie

Wenn Eddie eine Message von einem Worker auf der Working WS empfängt, klassifiziert sie nach Type:

| Type | Behandlung in Eddie |
|---|---|
| `PROCESS_EVENT` (DONE / BLOCKED / FAILED) | An Eddies eigene Lane (Inbox-Drain) als Engine-internes Event — Eddie reagiert darauf in ihrem nächsten Turn |
| `PROGRESS` (Live-Status, Tool-Call-Hints, Phase-Updates) | **1:1 weiter an die User-WS** — der User sieht live mit, was Arthur tut |
| `CHAT_RESPONSE` (Arthur antwortet auf Eddies Frage) | Eddie verarbeitet selbst, integriert in ihre Antwort an den User |
| `INBOX_ITEM` (Approval-Request o.ä.) | Eddie entscheidet — selbst antworten oder an User eskalieren |

Die exakte Type-Taxonomie wird im Zusammenspiel mit den existierenden Message-Strukturen aus [user-progress-channel](public/user-progress-channel.md) und [user-interaction](public/user-interaction.md) festgelegt.

---

## 7. Ack-Protokoll und At-Least-Once

### 7.1 Ack-on-Persist

Empfänger ack'd, **sobald** die Message in seiner Inbox-Queue persistiert ist (`deliveredAt = now`). **Nicht** erst nach Lane-Verarbeitung — das würde den Sender lange blockieren. Antworten (z.B. `PROCESS_EVENT(DONE)`) kommen als separate Messages mit eigenem Ack-Zyklus zurück.

### 7.2 Receiver-Side-Dedup

Der Empfänger nutzt `messageId` als Idempotenz-Key. Pseudo-Logik beim Erhalt:

```java
EngineMessageDocument existing = engineMessageRepo.findById(messageId);
if (existing == null) {
    // Erstkontakt: insert
    engineMessageRepo.insert(new EngineMessageDocument(messageId, ..., deliveredAt = now));
} else if (existing.deliveredAt == null) {
    // war in einer alten Outbox des Senders, kommt jetzt erst an
    engineMessageRepo.updateDeliveredAt(messageId, now);
}
// else: bereits delivered (oder schon drained) — nichts zu tun
ack(messageId);  // immer ack — idempotent
```

Damit ist At-Least-Once garantiert; Lane-Verarbeitung muss sich um Idempotenz **nicht** kümmern.

### 7.3 Heartbeat / Liveness

WS-Ping-Pong-Frame (Default alle 30s, `vance.engine.routing.heartbeat-interval`) detektiert tote Connections schneller als TCP-Timeout. Bei Heartbeat-Miss > 2 Intervalle: WS-Close + Sender-Replay (siehe §8.1).

---

## 8. Pod-Crash Recovery

Beim Brain-Boot läuft ein `EngineMessageReplayer`-Pass.

### 8.1 Outbox-Replay (für reclaimed Sender-Processes)

Query: `senderProcessId IN (myProcesses) AND deliveredAt = null`

Für jeden Eintrag: Working WS zum Empfänger-Home-Pod öffnen, Message neu pushen. Receiver-Side-Dedup (§7.2) verhindert Doppelverarbeitung.

### 8.2 Inbox-Drain (für reclaimed Receiver-Processes)

Query: `targetProcessId IN (myProcesses) AND deliveredAt != null AND drainedAt = null`

Diese Messages sind angekommen, aber noch nicht verarbeitet. Lane-Scheduler queue't sie für die jeweiligen Processes ein, Lane drained sequenziell.

### 8.3 Idle-Cleanup

TTL-Index auf `drainedAt` (§3) entfernt verarbeitete Messages automatisch nach 24h. Kein expliziter Cleanup-Job nötig.

---

## 9. Bezug zu anderen Specs

- [execution-und-persistenz §3.1](execution-und-persistenz.md) — diese Spec konkretisiert die WS-Mechanik.
- [eddie-engine](public/eddie-engine.md) — Refactor-Ziel: heutige `project_chat_send`-Mechanik (Mongo-Push in `pendingMessages`) und `ParentNotificationListener`-Spiegelung werden durch Working WS + EngineMessage ersetzt. `parentProcessId`-Verkettung Cross-Project entfällt (Eddie ist Client zu Arthur, nicht Parent).
- [arthur-engine](public/arthur-engine.md) — Arthur ist Server-Side im Working-WS-Pattern; `pendingMessages.drainPending()` liest aus EngineMessage-Collection statt Embedded-Array.
- [user-progress-channel](public/user-progress-channel.md) — definiert die `PROGRESS`-Message-Variante, die Eddie zur User-WS durchreicht (§6).
- [recipes](public/recipes.md) — Worker-Bootstrap (Standard-Chat-Process des Projekts) wird durch das Recipe des Projekts gesteuert.

---

## 10. Offene Punkte

- **Auto-Reconnect-Backoff-Policy** für Engine-as-Client: exponential mit Cap, Connection-Pool-Limits.
- **Bootstrap-Wartezeit bei `project_create`**: Timeout-Behavior, wenn Home Pod den Bootstrap nicht in zumutbarer Zeit fertigstellt.
- **`EngineMessage.payload`-Schema**: Versioning, Forward-Compatibility bei neuen Message-Types — vermutlich typed JSON mit `@JsonTypeInfo`.
- **Multi-Reader auf einer Working WS**: kann mehr als ein Sender (z.B. zwei Eddies) gleichzeitig zu demselben Worker connecten? v1 vermutlich nein; Multi-Sender-Steering ist Feature für später.
- **Heartbeat- und Reconnect-Intervalle**: Initial-Werte mit erster Implementierung empirisch festlegen.
- **Cross-Project-Sub-Process-Pattern**: ob auch Marvin-/Vogon-Sub-Processes Cross-Project gehen können sollen (heute embedded). Der WS-Mechanismus skaliert dahin, ist aber kein v1-Ziel.
