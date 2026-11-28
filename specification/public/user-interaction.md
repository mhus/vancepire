# Vancetope — User Interaction

> Wie das System mit dem Menschen redet wenn nicht-Chat-Mechaniken gebraucht werden — Entscheidungsvorlagen, freie Text-Feedbacks, Reihenfolge-Eingaben, strukturierte Outputs (Texte, Bilder, Dokumente). Plus: wie der User von neuen Items benachrichtigt wird, kanalübergreifend.
>
> Zwei Subsysteme, getrennt aber gekoppelt: **Inbox** (was es zu beantworten/anzusehen gibt) und **Notifications** (wie der User davon erfährt).
>
> Siehe auch: [arthur-engine](arthur-engine.md) | [vogon-engine](vogon-engine.md) | [architektur-scopes-clients](architektur-scopes-clients.md) | [settings-system](settings-system.md)

---

## 1. Warum es das gibt

Der existierende Chat-Pfad (Arthur → ChatMessage → Plaintext-Antwort via `process_steer`) reicht für Konversation, **nicht** für strukturierte Interaktion:

- Decision-Asks mit konkreten Optionen — der LLM müsste „eine von [a, b, c]" aus Freitext rückparsen, fehleranfällig
- Reihenfolge-Eingaben (Drag-&-Drop)
- Bilder, Diagramme, Dokumente zur Ansicht
- Cross-User-Routing („leg's road-runner in die Inbox")
- Auto-Answer für triviale Fragen (LOW criticality)
- Mobile/Web-Clients die nicht permanent verbunden sind

Die Inbox ist der **strukturierte Posteingang** des Users — Asks UND Outputs gemischt, jeweils typisiert. Notifications sind der **kanalübergreifende Push-Mechanismus** der den User informiert dass es was Neues gibt, abhängig davon wie er gerade erreichbar ist.

---

## 2. Zwei Subsysteme im Überblick

| Subsystem | Was | Wo |
|---|---|---|
| **Inbox** | Daten — die Items selbst, ihre Antworten, Lifecycle, Delegation | `vance-shared/inbox/` (Mongo-persistent) |
| **Notification Dispatcher** | Routing — wie der User von neuen Items erfährt (WS, Email, Mobile) | `vance-brain/notifications/` (Channel-Beans) |

Engines (Vogon-Checkpoints, Arthur-Decision-Asks, beliebige Tool-Side-Effects) erzeugen Inbox-Items via Service-API. Der Inbox-Service ruft beim Persistieren den Dispatcher; Channels sehen die User-Präferenzen / Session-Connections und liefern oder skippen.

---

## 3. InboxItem — Datenmodell

> **Zum Namen.** Die Entität heißt im Code **Maximegalon** (`MaximegalonDocument`,
> Collection `maximegalon_threads`) — ein Codename, weil sie ein Diskussions-Thread mit
> Teilnehmern und Verlauf ist und `Thread` von `java.lang.Thread` belegt ist. **„Inbox"
> bleibt der Name der Sicht**: `/inbox`, `/brain/{tenant}/inbox`, die
> `inbox-*`-WS-Frames und die Prosa hier. Wo unten „Item" steht, ist ein Thread gemeint.
>
> **Dieses Dokument beschreibt die Sicht und das Notification-Subsystem.** Das Thread-Modell
> selbst — eine Entscheidung pro Anliegen, die drei Zustands-Achsen, Ungelesen und Badge,
> Teilnehmer/Team/Zugriff, Verlauf und Reactions — steht in
> [`maximegalon-system.md`](maximegalon-system.md). Die Abschnitte hier zu Item-Types (§4),
> Lifecycle (§5), `AnswerPayload` (§6), Criticality (§7) und Engine-Integration (§10) gelten
> unverändert.

```
MaximegalonDocument {
  id                    Mongo ObjectId
  tenantId              String

  // Routing
  originatorUserId      String               // wer hat's erzeugt (audit)
  assignedToUserId      String               // wer ist gerade zuständig (kann sich durch Delegation ändern)
  originProcessId       String?              // welcher Process hat's erzeugt (für Antwort-Routing)
  originSessionId       String?              // welche Session (für Filtern in der UI)

  // Klassifikation
  type                  MaximegalonType        // siehe §4
  criticality           Criticality          // LOW / NORMAL / CRITICAL
  tags                  List<String>         // frei (z.B. ["analyse", "literature-review"])

  // Inhalt — Schema je type
  title                 String               // Headline für die Liste
  body                  String?              // Markdown-Text (kann lang sein)
  payload               Map<String, Object>? // type-spezifische strukturierte Daten

  // Lifecycle
  status                Status               // PENDING / ANSWERED / DISMISSED / ARCHIVED
  requiresAction        boolean              // true: Process wartet darauf; false: rein informativ
  answer                AnswerPayload?       // siehe §6
  resolvedBy            ResolvedBy?          // USER / AUTO_DEFAULT / AUTO_RESOLVER (v2) / DISMISSED
  resolvedAt            Instant?
  resolverReason        String?              // optional, z.B. "INSUFFICIENT_INFO: …"

  // Thread — Details in maximegalon-system.md
  teamId                String?              // Zugriffsträger; null = Ableitung über den Assignee (§5 dort)
  participants          List<String>         // wer Updates bekommt und beiträgt
  readBy                List<String>         // wer Titel + Body gelesen hat
  unreadFor             List<String>         // Badge-Index, ⊆ participants (§3 dort)
  reactions             List<Reaction>       // am Thread selbst
  messages              List<Message>        // der Verlauf, embedded und flach (§6 dort)

  // Audit
  history               List<HistoryEntry>   // delegate, archive, invite, retry-events

  createdAt             Instant
  updatedAt             Instant
  archivedAt            Instant?
}
```

Compound-Indexes:
- `(tenantId, assignedToUserId, status, criticality)` — Hot-Path: „zeige mir was offen ist, sortiert nach Wichtigkeit"
- `(tenantId, originSessionId, status)` — Filtern in einer Session
- `(originProcessId, status)` — wenn ein Process beantwortet wird, schnell die offenen Items dazu finden
- `(tenantId, unreadFor, status)` — die Badge-Query; feuert bei jedem Page-Mount in jedem eigener HTML-Entry und muss deshalb eine Query auf einer Collection bleiben

**Kein `projectId`** — begründet in [`maximegalon-system.md`](maximegalon-system.md) §9.

---

## 4. Item-Types

Acht Typen, jeweils mit eigenem Payload-Schema.

### 4.1 Asks (`requiresAction: true` — Process blockiert)

| Type | Payload | UI-Render |
|---|---|---|
| `APPROVAL` | `{ default?: "yes" \| "no" }` | Yes/No-Buttons (mit hervorgehobenem Default) |
| `DECISION` | `{ options: [{value, label, description?}], allowFreeText: boolean, default?: <value> }` | Radio-Liste, optional Freitextfeld unten |
| `FEEDBACK` | `{ placeholder?: string, maxLength?: int }` | Textarea |
| `ORDERING` | `{ items: [{id, label}], minSelection?: int, maxSelection?: int }` | Drag-&-Drop-Liste |
| `STRUCTURE_EDIT` | `{ schema: <JSON-Schema>, value: <Initial-JSON> }` | Schema-driven Form (v2 — v1 fallback auf JSON-Editor) |

### 4.2 Outputs (`requiresAction: false` — informativ, kein Block)

| Type | Payload | UI-Render |
|---|---|---|
| `OUTPUT_TEXT` | `{ format: "markdown" \| "plain" }` (Inhalt im `body`) | Markdown-Rendering, scrollbar |
| `OUTPUT_IMAGE` | `{ url: string, mimeType: string, caption?: string }` | Inline-Bild, klickbar zum Vergrößern |
| `OUTPUT_DOCUMENT` | `{ url: string, mimeType: string, sizeBytes: int, filename: string }` | Download-Link, Vorschau wenn möglich |

Outputs werden nicht „beantwortet" — sie haben kein `answer`-Feld. Sie können `DISMISSED` (User klickt weg) oder `ARCHIVED` (User schiebt in Archiv) werden.

---

## 5. Lifecycle

```
                          CREATE
                            ↓
                        ┌─PENDING─┐
                        │         │
       (User antwortet) │         │ (User klickt weg)
                        ↓         ↓
                   ANSWERED    DISMISSED
                        │         │
                        └────┬────┘
                             ↓
                   (auto-archive nach N Tagen
                    ODER User explizit)
                             ↓
                        ARCHIVED
```

- `PENDING` → `ANSWERED`: User hat geantwortet (oder Auto-Resolver, oder LOW-Default-Übernahme)
- `PENDING` → `DISMISSED`: User klickt weg ohne zu antworten (Process bekommt eine Skip-Antwort)
- `ANSWERED` / `DISMISSED` → `ARCHIVED`: User explizit archiviert oder Tenant-Setting `inbox.autoArchiveAfterDays` (Default 30) greift

ARCHIVED-Items bleiben für Audit; UI versteckt sie hinter Filter „Zeige Archiv".

**Persistenz:** alle Items bleiben bis zum expliziten Löschen (das v1 nicht gibt). Storage ist billig, Audit-Wert ist hoch.

---

## 6. AnswerPayload — 3-State-Schema

Jede Ask-Beantwortung kann eines von drei Outcomes haben. Gilt für User-Antworten **und** Auto-Resolver-Output (v2):

```
AnswerPayload {
  outcome      Outcome           // DECIDED / INSUFFICIENT_INFO / UNDECIDABLE
  value        Object?           // bei DECIDED: type-spezifischer Antwort-Payload
  reason       String?           // bei INSUFFICIENT_INFO oder UNDECIDABLE: Erklärung
  answeredBy   String            // userId oder Worker-ProcessId
}

Outcome:
  DECIDED              → value enthält die Antwort
  INSUFFICIENT_INFO    → reason erklärt was fehlt; aufrufender Process bleibt BLOCKED, eskaliert
  UNDECIDABLE          → reason erklärt warum unentscheidbar; Process eskaliert
```

**Auch User dürfen abbrechen.** UI bietet bei jedem Ask zwei zusätzliche Buttons: „Mir fehlen Infos" (öffnet Reason-Eingabe → `INSUFFICIENT_INFO`) und „Kann ich nicht entscheiden" (Reason-Eingabe → `UNDECIDABLE`). Verhindert Pseudo-Antworten von Usern, die eigentlich ratlos sind.

`value`-Schema je type:
| Type | `value` |
|---|---|
| `APPROVAL` | `{ approved: bool }` |
| `DECISION` | `{ chosen: <option-value>, freeText?: string }` |
| `FEEDBACK` | `{ text: string }` |
| `ORDERING` | `{ orderedIds: [string] }` |
| `STRUCTURE_EDIT` | `{ value: <JSON> }` |

---

## 7. Criticality + Auto-Answer

```
Criticality:
  LOW       — Item-suggested-default wird sofort übernommen, kein User-Bother
  NORMAL    — User entscheidet (v2: optional Auto-Resolver-Worker mit Eskalation)
  CRITICAL  — User entscheidet, UI prominent, kein Auto-Resolver, Audit-pflichtig
```

**LOW Auto-Default-Übernahme** (v1 implementiert):

Wenn `criticality == LOW` UND `payload.default` gesetzt ist, übernimmt der `MaximegalonService` direkt beim Create:

```
status = ANSWERED
answer = AnswerPayload(DECIDED, value=default, answeredBy="system:auto-default")
resolvedBy = AUTO_DEFAULT
resolvedAt = now
```

Das Item taucht trotzdem in der Inbox auf (mit Audit-Marker „⚙ vom System beantwortet (LOW)") damit der User Einsicht hat. **Process bekommt die Antwort sofort** — keine Notification an den User, kein BLOCKED-Wait.

User kann später widerrufen via `inbox-revoke-auto-answer` (v2) — dann kehrt das Item auf `PENDING` zurück und der Process erhält eine `ProcessEvent(type=BLOCKED)`-Reopener-Nachricht. Nicht v1.

**v2-Hook: Auto-Resolver-Worker**

Schema vorgesehen, nicht implementiert:

```
autoResolver: {
  recipe: "decision-helper",        // Worker-Recipe
  promptTemplate: "...",            // mit Item-Context
  confidenceThreshold: 0.85
}
```

NORMAL-Items mit `autoResolver` würden v2 einen leichten Worker spawnen, der DECIDED/INSUFFICIENT_INFO/UNDECIDABLE liefert. Bei DECIDED → Antwort; bei Abstain → eskaliert an User mit Worker-Reason im UI sichtbar. Der Worker antwortet via `inbox_answer`-API genauso wie ein User; das Schema ist identisch (3-State).

---

## 8. Multi-User-Routing und Delegation

Jedes Item hat zwei User-Felder:

- `originatorUserId` — wer/was es erzeugt hat (immutable, Audit)
- `assignedToUserId` — wer gerade dran ist (mutable via Delegation)

**Delegation:** `inbox.delegate(itemId, toUserId, note)` schreibt:

- `assignedToUserId = toUserId`
- History-Eintrag: `{ action: "DELEGATE", from: <prev>, to: <toUserId>, by: <currentUserId>, note, at: now }`
- Notification an den neuen `assignedToUserId`

**Antwort-Routing zurück zum Process:** der `originProcessId` ändert sich nie. Egal wer schließlich antwortet — die Antwort fließt zum ursprünglich blockierten Process via `SteerMessage.InboxAnswer(itemId, payload)` (neue Variante, siehe §10).

**Berechtigung:** v1 — jeder User im selben Tenant kann an jedes Item delegieren oder antworten dem er zugewiesen ist. Kein Sub-Permission-System. Kommt mit Multi-User-Spec wenn relevant.

---

## 9. Tags und Filter

`tags: List<String>` am Item. Frei wählbar. Beispiele: `["analyse", "literature-review"]`, `["bug-fix", "auth-module"]`, `["onboarding"]`.

UI bietet Tag-Filter; API akzeptiert `tags`-Query-Parameter beim List-Aufruf. Tag-Konventionen sind nicht erzwungen — das System ist tolerant gegen Tippfehler / Synonyme. Wenn das später zum Problem wird, kommt eine Tag-Normalisierungs-/Suggestion-Schicht.

---

## 10. Engine-Integration

### 10.1 Erzeugung — drei Pfade

| Wer | Wie |
|---|---|
| **Tools** (LLM-getrieben) | Server-Tool `inbox_post(target_user, type, title, body, payload, tags?, criticality?)` — Engine kann es als Side-Effect aufrufen |
| **Engines direkt** (Vogon-Checkpoints) | `MaximegalonService.create(...)` aus Java — deterministisch, kein LLM-Pfad |
| **Tools** (Output-Posting) | Spezialisierte Tools wie `inbox_post_analysis(target_user, content, tags)` — convenience-Wrapper um `inbox_post` mit `type=OUTPUT_TEXT` |

### 10.2 Antwort-Routing zurück zum Process

Neue `SteerMessage`-Variante in `vance-brain/thinkengine/SteerMessage.java`:

```java
record InboxAnswer(
    Instant at,
    @Nullable String idempotencyKey,
    String inboxItemId,
    MaximegalonType itemType,
    AnswerPayload answer
) implements SteerMessage {}
```

`SteerMessageCodec` erweitert um die neue Variante; persistente Form bekommt korrespondierende Felder im `PendingMessageDocument`.

Wenn ein User antwortet:
1. WS-Frame `inbox-answer` → `InboxAnswerHandler`
2. Handler validiert Antwort gegen Item-Type
3. Update Item: `status = ANSWERED`, `answer = ...`, `resolvedAt = ...`
4. Build `SteerMessage.InboxAnswer` und `appendPending` an `originProcessId`
5. `LaneScheduler.submit(originProcessId, runTurn)` — Process wacht auf, drained Inbox, sieht Antwort

Engines (Vogon, ggf. Arthur) müssen `InboxAnswer` in ihrer `steer`-Methode handhaben. Default-Implementierung im Interface macht warning-log + ignore.

### 10.3 Vogon-Checkpoints werden Inbox-Items

Vogon §2.3 wird umgeschrieben — Checkpoints erzeugen Inbox-Items des passenden Types statt eigener BLOCKED-Mechanik. Process geht auf BLOCKED, wartet auf `InboxAnswer` via Pending-Queue.

### 10.4 Arthur-Use-Cases

Arthur kann optional Inbox nutzen für strukturierte Asks: „User will einen Worker spawnen, mehrere Recipes passen — Decision-Item mit Optionen erzeugen statt Plaintext-Frage". V1 nicht zwingend — Arthur darf weiter Plaintext-Chat nutzen.

---

## 11. WS-Protokoll

| Frame | Richtung | Zweck |
|---|---|---|
| `inbox-list` | Client → Server | Liste der Items für den User in der aktuellen Session, optional gefiltert nach `status`/`tags` |
| `inbox-item` | Client → Server | Detail-Lookup eines Items |
| `inbox-answer` | Client → Server | Antwort einreichen (`itemId`, `outcome`, `value`/`reason`) |
| `inbox-delegate` | Client → Server | Delegation (`itemId`, `toUserId`, `note`) |
| `inbox-archive` | Client → Server | `itemId` archivieren |
| `inbox-dismiss` | Client → Server | `itemId` als „weggeklickt" markieren |
| `inbox-item-added` | Server → Client | Push: ein neues Item ist für den User entstanden (Notification-Variante) |
| `inbox-item-updated` | Server → Client | Push: Item-Status/Assignment geändert |
| `inbox-pending-summary` | Server → Client (im welcome) | Zusammenfassung der offenen Items beim Session-Resume |

Die Frames sind Subset des allgemeinen WS-Envelopes (`type/id/replyTo/data`) — kein Sonder-Protokoll.

---

## 12. Notification-Subsystem

### 12.1 Architektur

```
NotificationDispatcher (@Service)
  ↓ notify(NotifyEvent)
List<NotificationChannel> (Spring-Bean-Discovery, Reihenfolge stabil)
  ├─ WsNotificationChannel       (v1 implementiert)
  ├─ EmailNotificationChannel    (v1 Stub — canHandle returns false)
  └─ MobilePushChannel           (v1 Stub)

NotifyEvent {
  tenantId, userId, inboxItemId, criticality, title, body, deepLink
}

NotificationChannel {
  String name();
  boolean canHandle(NotifyEvent event, NotificationPrefs prefs);
  DeliveryResult deliver(NotifyEvent event);
}
```

Dispatcher ruft `canHandle` für *alle* Channels und liefert über *alle* die zustimmen — nicht Fallback-Kette. CRITICAL-Items bekommen so ggf. WS + Email + Mobile parallel; Sicherheit durch Redundanz.

### 12.2 Channel-Aktivierung — implizit

Aktivierung leitet sich aus *Connection-Presence* / *Konfigurations-Vorhandensein* ab, nicht aus globalen Enable/Disable-Settings:

| Channel | `canHandle` ist `true` wenn |
|---|---|
| **WS** | User hat aktive WS-Verbindung im Tenant (`SessionConnectionRegistry.findBoundForUser`). Keine Schwelle, keine Settings-Toggle |
| **Web** | Subtyp von WS — gleiche Mechanik |
| **Email** | Setting `notify.email.address` aufgelöst (User → Project → Tenant Cascade) UND `criticality >= notify.email.minCriticality` UND nicht in Quiet-Hours |
| **Mobile** | (v2) `DeviceRegistration` für den User existiert UND nicht in Quiet-Hours |

`canHandle` für CRITICAL Items ignoriert Quiet-Hours (siehe `notify.quietHours.exceptCritical`).

### 12.3 Settings — Cascade Tenant → Project → User

```
notify.email.address                String   (per User typisch; Existenz aktiviert Email-Channel)
notify.email.minCriticality         String   (LOW|NORMAL|CRITICAL — Default NORMAL)
notify.email.batchIntervalSec       Int      (Default 300)
notify.quietHours.start             String   "22:00"
notify.quietHours.end               String   "08:00"
notify.quietHours.exceptCritical    Boolean  Default true
inbox.autoArchiveAfterDays          Int      Default 30 (PENDING bleibt unbeschränkt — nur ANSWERED/DISMISSED)
```

Existierende `SettingService.getStringValue(tenantId, refType, refId, key)` reicht — keine neue Cascade-Logik nötig.

### 12.4 Per-Connection-Opt-Out (v2-Hook)

Reserviertes Feld im WS-Welcome-Handshake: `notifyMode: "all" | "critical-only" | "none"`. `ConnectionContext` hält's, `WsNotificationChannel.canHandle` würde es respektieren. **v1**: das Feld wird beim Welcome akzeptiert aber ignoriert; alle aktiven WS bekommen alles.

### 12.5 Pending-Summary beim Session-Resume

Wenn User offline war und sich neu connected: zusätzlich zum normalen `welcome`-Frame ein `inbox-pending-summary`:

```json
{
  "type": "inbox-pending-summary",
  "data": {
    "totalPending": 12,
    "byCriticality": { "LOW": 8, "NORMAL": 3, "CRITICAL": 1 },
    "oldestPendingAt": "2026-04-26T10:32:00Z"
  }
}
```

Damit weiß der Client sofort dass es Offenes gibt, ohne Inbox erst pollen zu müssen.

### 12.6 Delivery-Log

Mongo-Collection `notification_deliveries` — Audit-Eintrag pro Versuch:

```
{
  itemId, userId, channel, status,    // SENT / FAILED / SKIPPED
  reason?,                            // "no active WS" / "quiet hours" / SMTP error
  createdAt, sentAt?
}
```

In v1 echt geschrieben — kostet ~30 Zeilen, bezahlt sich beim ersten „warum wurde der User nicht informiert?"-Bug-Report aus.

---

## 13. v1-Scope — was wir bauen, was wir aufschieben

### 13.1 Implementiert in v1

- `MaximegalonDocument` + Repository + Service
- 4 Item-Types: `APPROVAL`, `DECISION`, `FEEDBACK`, `OUTPUT_TEXT`
- Lifecycle: `PENDING` → `ANSWERED` / `DISMISSED` → `ARCHIVED`
- 3-State-AnswerPayload (DECIDED / INSUFFICIENT_INFO / UNDECIDABLE)
- LOW-Auto-Default-Übernahme
- Multi-User: `originatorUserId` + `assignedToUserId` Felder
- Delegation via `inbox-delegate`
- Tags
- WS-Frames: `inbox-list`, `inbox-item`, `inbox-answer`, `inbox-delegate`, `inbox-archive`, `inbox-dismiss`, `inbox-item-added`, `inbox-pending-summary`
- `SteerMessage.InboxAnswer` + Codec-Erweiterung + Pending-Queue-Integration
- `NotificationDispatcher` + `WsNotificationChannel`
- `notification_deliveries` Audit-Log
- Settings für Quiet-Hours + Email-Schema (auch wenn EmailChannel Stub ist)
- Server-Tool `inbox_post` (LLM-getriebenes Item-Erzeugen)

### 13.2 Stubs / Spec-only in v1

- `OUTPUT_IMAGE`, `OUTPUT_DOCUMENT`, `ORDERING`, `STRUCTURE_EDIT` — Item-Types dokumentiert, UI-Renderer + Validatoren später
- `EmailNotificationChannel` — Bean existiert, `canHandle` immer `false`
- `MobilePushChannel` — Bean existiert, `canHandle` immer `false`. `DeviceRegistration` Schema dokumentiert, Endpoint später
- Auto-Resolver-Worker für NORMAL — Schema in Item dokumentiert (`autoResolver`-Block), Implementation v2
- Per-Connection-Opt-Out-Feld im welcome — akzeptiert + ignoriert
- Auto-Archive nach N Tagen — Setting dokumentiert, Scheduler-Job später
- `inbox-revoke-auto-answer` (LOW-Antwort widerrufen) — v2
- Multi-User-Berechtigungs-System — v2

### 13.3 Pfad nach v1

Wenn das Subsystem live ist:
- v1.1: Auto-Archive-Job, ORDERING-Type
- v1.2: Email-Channel implementiert
- v2.0: Mobile-Channel + DeviceRegistration + UI für Mobile-spezifische Quiet-Hours
- v2.1: Auto-Resolver-Worker für NORMAL-Items

Reihenfolge richtet sich nach Bedarf aus dem Live-Betrieb.

---

## 14. Vogon ↔ User-Interaction — Kopplung

`specification/public/vogon-engine.md` §2.3 referenziert dieses Subsystem. Konkret:

- Vogon-`Checkpoint` der Type `approval/decision/feedback` erzeugt ein InboxItem entsprechenden Typs
- Process geht auf BLOCKED
- ParentNotificationListener routet `ProcessEvent(type=BLOCKED, summary=item.title)` zu Vogons Parent (typisch Arthur), damit Arthur dem User den Hinweis im Chat geben kann
- Notification-Dispatcher pingt zusätzlich (WS-Push)
- User antwortet via Inbox-UI → `InboxAnswer` rollt zu Vogon → drainPending → Phase weiter

Dieselbe Mechanik benutzen alle Engines — Vogon ist der primäre Konsument, aber der Pfad ist für jeden Engine-Lifecycle gültig.

---

## 15. Offene Punkte

- **Item-Größe vs. Storage**. `OUTPUT_TEXT` mit 100k-Char-Markdown — direkt im Item oder externalisiert (S3/lokales Workspace)? V1 inline; bei realen Performance-Themen externalisieren.
- **Image / Document Storage**. `OUTPUT_IMAGE.url` — wo liegt die Datei? V1 vermutlich lokales `data/inbox-attachments/` mit signed-URLs; produktiv-deploy bräuchte S3-equivalent.
- **Idempotency bei Item-Create**. Wenn ein Engine zweimal hintereinander dasselbe Item postet (Retry nach Crash) — wie verhindern wir Doppel? `idempotencyKey` Feld am Create-Aufruf, Service prüft `(originProcessId, idempotencyKey)`.
- **Permissions für Tag-Filter**. Heute: jeder sieht alle Items die ihm zugewiesen sind. Wenn Items mit sensitiven Tags („compliance", „hr") an mehrere User delegiert werden, brauchen wir Tag-Visibility-Rules. Außerhalb v1.
- **Notification-Batching für Email**. `batchIntervalSec` wird für `LOW`/`NORMAL` gesammelt. Wer flusht den Batch? Spring `@Scheduled`-Job — das ist mit Memory-Compaction der zweite v1-`@Scheduled` (sollte unkritisch sein).
- **Cross-Tenant-Delegation**. v1 nein; ein Item kann nur an User im selben Tenant delegiert werden. Cross-Tenant brauchts ein Berechtigungs-/Vertraulichkeitsmodell.
- **WebSocket-Reconnect mit Item-Catch-up**. Wenn ein Item erzeugt wird während der User kurz die WS verliert: kommt es im `inbox-pending-summary` beim Resume oder sehen wir ein Race? `pending-summary` ist die Wahrheit; WS-Push ist zusätzliche Beschleunigung. Race ist akzeptabel — Client merged.
