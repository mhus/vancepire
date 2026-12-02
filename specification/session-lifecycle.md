# Vancetope — Session Lifecycle

> Definiert das Status-Set für Sessions und Engines (Think-Processes), die typed Lifecycle-Properties einer Session, das Suspend/Archive/Close-Verhalten je nach Auslöser, Auto-Restart und Manual-Resume nach forced Suspends, sowie die User-facing Metadaten (Title/Icon/Color/Tags/Pin) und die Such-Infrastruktur, die Sessions als langlebige Knowledge-Container tragbar machen.
>
> Diese Spec konsolidiert die bislang verteilten Aussagen aus [architecture-scopes-clients §2](architecture-scopes-clients.md), [execution-and-persistence §3 + §5](execution-and-persistence.md) und [think-engines §3 + §5 + §6](think-engines.md). Wo dort etwas widerspricht (insbesondere die pauschale Suspend-Kaskade, die Vermischung von Logout mit Session-Close, die zwei-Modi-Sicht Interactive/Autonomous, sowie die ursprüngliche "Sessions werden bald gelöscht"-Annahme), gilt **diese Datei**.

---

## 1. Drei treibende Use Cases

Drei Sessions-Arten, die sich nicht in der Engine, sondern im *Lifecycle-Verhalten* unterscheiden:

| | **Assistent Session** | **Event-driven Session** | **Long-running Session** |
|---|---|---|---|
| Wer / wodurch gestartet? | User über lokalen Client | Event (Cron, Webhook, ...) | User |
| Typischer Profile | `foot` | (profilfrei oder eigener Trigger-Profile) | `web` / `mobile` |
| Client beim Start? | ja | nein | optional |
| Client während des Laufs? | ja, sequenziell | nein | optional, kann weggehen |
| Disconnect-Verhalten | Engine läuft weiter, Idle-Sweep parkt nach Throttle | n/a | Engine läuft weiter |
| Pause/Steer durch User? | ja, direkt | nein (oder via Monitor-Reattach) | ja, direkt oder via Monitor-Reattach |
| Beendigung | Logout / Idle-Sweep | alle Engines idle → Auto-Close | Goal erreicht / Idle-Sweep |
| Default-Endzustand | `ARCHIVED` (resumebar) | `CLOSED` (terminal) | `ARCHIVED` (resumebar) |
| Typische Aufgaben | Coding, Recherche-Dialog | News-Sammeln, Reporting, Routine-Jobs | Multi-Step-Research, Daten-Sammlung, längere Analyse |

**Wichtige Erkenntnis:** „Assistent vs. Autonomous" ist keine eigene Achse. Der Unterschied liegt in den **Lifecycle-Properties** der Session (§5), die typischerweise vom **Profile** (§6) abgeleitet werden, aber davon entkoppelt persistiert sind.

**User-Sessions sind langlebig.** Eine `foot`/`web`/`mobile`-Session ist Default-mäßig **kein Wegwerf-Container**, sondern ein Knowledge-Artefakt: Working-Sessions („mach das, fixe jenes") repräsentieren am Ende die De-facto-Spec dessen, was gemacht wurde; Discussion-Sessions („wie machen wir X am besten?") können auch Wochen später wieder aufgegriffen werden. Beide werden **archiviert, nicht gelöscht** — siehe §11. Hartes Auto-Close bleibt für `daemon` und event-driven Trigger reserviert, die kein menschliches Gedächtnis tragen.

---

## 2. Drei orthogonale Achsen

```
SessionStatus    INIT ──► RUNNING ⇄ IDLE ──suspend──► SUSPENDED ┬─[onSuspend=KEEP,  transitionAt]─► ARCHIVED ─reactivate─► IDLE
                                                                ├─[onSuspend=CLOSE, transitionAt]─► CLOSED
                                                                └─[abandoned-detection]──────────► CLOSED
                                                                            ARCHIVED ─user-delete─► CLOSED

BindStatus               bound  ⇄  unbound       (Connection-Bindung; orthogonal zum Status)

EngineStatus             INIT ──► RUNNING ⇄ IDLE ⇄ BLOCKED   (engine-internal)
                                          └──► PAUSED / SUSPENDED ──resume──► IDLE
                                          └──► CLOSED (terminal)
```

`BindStatus` ist *kein* Lifecycle-Status, sondern ein orthogonales Boolean (`SessionDocument.boundConnectionId != null`). Eine Session kann in jedem Lifecycle-Status `bound` oder `unbound` sein, mit zwei Invarianten: **`status=CLOSED` ⇒ `unbound`** und **`status=ARCHIVED` ⇒ `unbound`**. Die Reihenfolge in `closeWithCascade` und `archiveWithCascade` (erst `engine.stop`-Cascade, dann `unbind`, dann Status-Übergang) hält sie ein.

`EngineStatus` ist der Status eines einzelnen Think-Process. Eine Session aggregiert über alle ihre Engines (siehe §7), legt aber zusätzlich einen *eigenen* Lifecycle-Status, weil Suspend / Archive / Close auch Aktionen *am* Session-Document sind, nicht nur Folgen von Engine-Aktionen.

---

## 3. Engine-Status-Set (7 Stati)

| Status | Bedeutung | Auto-Wakeup auf neue Pending-Msg? | Wer ist „dran"? |
|---|---|---|---|
| `INIT` | Default beim Erzeugen, vor `engine.start()` | n/a | — |
| `RUNNING` | Engine fährt gerade einen Turn | (läuft) | — |
| `IDLE` | Zwischen Turns, Pending-Queue leer | **ja** | niemand |
| `BLOCKED` | Engine hat über die Inbox eine Frage gestellt und wartet auf die Antwort | **ja** (die Antwort kommt als Pending-Msg) | User |
| `PAUSED` | User hat explizit pausiert | nein | User (muss `resume` schicken) |
| `SUSPENDED` | System hat angehalten (Cascade aus Session-Suspend oder Admin-Suspend) | nein | System (Resume durch Session-Resume / Manual-Resume) |
| `CLOSED` | Terminal | (terminal) | — |

`closeReason` als Beifeld zu `CLOSED`: `DONE` (Goal erreicht) / `INCOMPLETE` (Engine terminierte ohne Goal — z.B. Tool-Iterations-Budget aufgebraucht) / `STOPPED` (User/Parent-Stop über `engine.stop`) / `FORCE` (Force-Stop eines feststeckenden Processes, §12.1 — `CLOSED` off-lane geschrieben, `engine.stop` lief nicht) / `STALE` (Engine-Version-Mismatch, hängt) / `ARCHIVED` (Session ging nach `ARCHIVED`, Engine wurde im Zug abgeschaltet) / `USER_DELETE` (Session-Hard-Delete aus dem Archiv) / `ABANDONED` (Abandoned-Detection, §9.1) / `AUTO_CLOSE` (`onSuspend=CLOSE`-Sweeper-Pfad, §9). Steuert kein Verhalten — nur Audit/UI.

**Wakeup-Profile als Schicht:** der Lane-Scheduler entscheidet allein über den Status, ob eine eingehende Pending-Message einen Turn auslöst. `IDLE` und `BLOCKED` → Wakeup. `PAUSED` und `SUSPENDED` → Pending-Message wird angehängt, aber kein Lane-Run. Das ist die Kern-Invariante, die `IDLE`/`BLOCKED` von `PAUSED`/`SUSPENDED` trennt.

**`PAUSED` vs. `SUSPENDED`:** gleiches Wakeup-Verhalten (kein Auto), aber verschiedene Auslöser und verschiedene Resume-Trigger:
- `PAUSED` → User hat angehalten; Wakeup nur durch User-Aktion (`process-resume`).
- `SUSPENDED` → System hat angehalten; Wakeup typischerweise durch Session-Resume-Cascade oder Manual-Resume (§10).

**`INIT` ist transient:** nur `engine.start()` ist im Status `INIT` erlaubt. Andere Lifecycle-Calls (`pause`, `stop`, `steer`, `resume`) → 409. Nach `start()` wechselt der Status auf `IDLE` (oder direkt `RUNNING`, wenn `start` einen ersten Turn fährt).

---

## 4. Session-Status-Set (6 Stati)

| Status | Bedeutung |
|---|---|
| `INIT` | Session erzeugt, Bootstrap (Chat-Process anlegen, Engine starten) noch nicht abgeschlossen |
| `RUNNING` | Mindestens eine Engine ist `RUNNING`, oder eine Engine ist `IDLE/BLOCKED` mit nicht-leerer Pending-Queue |
| `IDLE` | Alle non-`CLOSED`-Engines sind in `IDLE` oder `SUSPENDED`, oder die Session hat (noch) keine Engines |
| `SUSPENDED` | Session ist extern angehalten — alle Engines sind im Cascade auf `SUSPENDED` gegangen. Transient: läuft `transitionAt` ab, geht sie nach `ARCHIVED` oder `CLOSED` (je nach `onSuspend`); kommt vorher ein Resume, geht sie zurück nach `IDLE`/`RUNNING` |
| `ARCHIVED` | Langzeit-Speicher. Alle Engines `CLOSED` (`closeReason=ARCHIVED`), Pending-Queues geleert. Conversation-History und User-Metadaten bleiben. Auto-Wakeup gibt es nicht; nur expliziter User-`reactivate` (§11.2) reaktiviert die Session. UI-Default-Filter blendet `ARCHIVED` aus |
| `CLOSED` | Terminal. Alle Engines auf `CLOSED`, kein Resume mehr möglich, danach eligible für Hard-Delete. Nur durch (a) explizites User-Delete aus `ARCHIVED`, (b) `onSuspend=CLOSE`-Profil (daemon/event-driven), oder (c) Abandoned-Detection (§9.1) erreicht |

`RUNNING` und `IDLE` sind **derivable Rollups** über die Engine-Stati und werden bei jedem Engine-Statuswechsel mit-aktualisiert (Listener auf `ThinkProcessStatusChangedEvent`). `INIT` / `SUSPENDED` / `ARCHIVED` / `CLOSED` sind dagegen **eigene Lifecycle-Punkte** der Session, durch explizite Operationen gesetzt.

`BLOCKED` und `PAUSED` an einer Engine zählen als „Session ist beschäftigt" — die Session bleibt in `RUNNING`, weil der User dran ist und idle-Sweeper sie nicht greifen sollen.

---

## 5. Lifecycle-Properties an der Session

Vier typed Properties am `SessionDocument`, beim `session-create` aus dem Recipe-Cascade aufgelöst (siehe §6) und danach **immutable**:

| Property | Werte | Bedeutung |
|---|---|---|
| `onDisconnect` | `SUSPEND` / `KEEP_OPEN` / `CLOSE` | Was passiert, wenn der gebundene Client weggeht? |
| `onIdle` | `SUSPEND` / `NONE` | Was passiert, wenn alle Engines idle sind länger als `idleTimeoutMs`? |
| `onSuspend` | `KEEP` / `CLOSE` | Was passiert nach Ablauf der `SUSPENDED`-Phase? `KEEP`: nach `suspendKeepDurationMs` → `ARCHIVED` (Langzeit-Speicher, resumebar). `CLOSE`: nach `suspendKeepDurationMs` → `CLOSED` (terminal). `CLOSE` ist für daemon/event-driven Sessions, die kein menschliches Gedächtnis tragen |
| `idleTimeoutMs` | Duration | Bei `onIdle=SUSPEND`: Zeit der Idle vor Trigger. Ignoriert wenn `onIdle=NONE`. |
| `suspendKeepDurationMs` | Duration | Bei `onSuspend=KEEP`: Zeit in SUSPENDED bis Übergang nach ARCHIVED. Bei `onSuspend=CLOSE`: Zeit in SUSPENDED bis Übergang nach CLOSED. Beides über `transitionAt`-Stempel (§9). |

Das gesamte Lifecycle-Verhalten der Session lässt sich durch Kombination dieser fünf Werte ausdrücken. Lifecycle-Code liest *nur* diese Felder; Profile-String wird von der Lifecycle-Maschine **nicht** gelesen.

### Typische Kombinationen

| Use Case | onDisconnect | onIdle | onSuspend | idleTimeout | suspendKeep | Auto-End-State |
|---|---|---|---|---|---|---|
| `foot`-Assistent | `KEEP_OPEN` | `SUSPEND` | `KEEP` | 1 h | 24 h | `ARCHIVED` |
| `web` / `mobile` | `KEEP_OPEN` | `SUSPEND` | `KEEP` | 30 min | 24 h | `ARCHIVED` |
| `daemon` Tool-Relay | `CLOSE` | `NONE` | n/a | — | — | `CLOSED` (direkt aus Disconnect) |
| Event-driven Job | `KEEP_OPEN` | `SUSPEND` | `CLOSE` | 0 | 0 | `CLOSED` |
| Long-running Research | `KEEP_OPEN` | `SUSPEND` | `KEEP` | 4 h | 7 Tage | `ARCHIVED` |

Die Werte sind Beispiele. `onDisconnect=KEEP_OPEN` + `onIdle=SUSPEND` + `idleTimeoutMs=0` ist der Trick für „Session schließt sich von selbst, sobald sie nichts mehr tut" (event-driven), ohne dass wir einen vierten Enum-Wert brauchen.

**Warum `foot` nicht mehr `SUSPEND` ist:** der ursprüngliche Gedanke war „CLI weg ⇒ `client_*`-Tools weg ⇒ Engine kann nichts mehr tun ⇒ sofort parken". Das ist zu pessimistisch: erstens haben dynamische Tools (MCP, externe Services) dasselbe „kann jederzeit verschwinden"-Problem, also muss die Engine-Schicht „Tool nicht verfügbar" sowieso als sauberen Fehler behandeln können (Engine entscheidet: re-plannen, an User eskalieren, blocken). Zweitens gibt es genug Arbeit ohne `client_*` (Recherche, LLM-only Turns, Server-Tools), die ein Disconnect-Suspend abwürgen würde. Mit `KEEP_OPEN` + `idleTimeout=1h` läuft die Session weiter, solange sie etwas zu tun hat; sobald sie ruht und niemand pingt (siehe §7), parkt der Idle-Sweep sie sauber.

---

## 6. Property-Resolution: Recipe-driven, Profile als Default-Lieferant

Recipes tragen die Lifecycle-Defaults — *innerhalb* ihres bestehenden `profiles:`-Blocks (siehe [recipes §6a](recipes.md)). Es gibt **keine** hardcoded Profile→Default-Tabelle im Brain; das `default`-Recipe in `recipes.yaml` ist die globale Fallback-Quelle.

### Schema im Recipe

```yaml
arthur:
  engine: arthur
  profiles:
    foot:
      session:
        onDisconnect: KEEP_OPEN
        onIdle: SUSPEND
        onSuspend: KEEP
        idleTimeoutMs: 3600000              # 1h
        suspendKeepDurationMs: 86400000     # 24h
    web:
      session:
        onDisconnect: KEEP_OPEN
        onIdle: SUSPEND
        onSuspend: KEEP
        idleTimeoutMs: 1800000              # 30min
        suspendKeepDurationMs: 86400000
    mobile:
      session:
        onDisconnect: KEEP_OPEN
        onIdle: SUSPEND
        onSuspend: KEEP
        idleTimeoutMs: 1800000
        suspendKeepDurationMs: 86400000
    daemon:
      session:
        onDisconnect: CLOSE
    default:
      session:
        onDisconnect: KEEP_OPEN
        onIdle: SUSPEND
        onSuspend: KEEP
        idleTimeoutMs: 1800000
        suspendKeepDurationMs: 86400000

event-news:
  engine: vogon
  profiles:
    default:
      session:
        onDisconnect: KEEP_OPEN
        onIdle: SUSPEND
        onSuspend: CLOSE
        idleTimeoutMs: 0
```

### Resolution beim `session-create`

Aufgelöst vom `RecipeResolver` zusammen mit den anderen Recipe-Feldern (`params`, `allowedTools`, `prompt`):

1. `bootstrapRecipe.profiles.{profile}.session` — exakter Profile-Match
2. `bootstrapRecipe.profiles.default.session` — Recipe-eigener Catch-all
3. `defaultRecipe.profiles.{profile}.session` — globale Default-Tabelle
4. `defaultRecipe.profiles.default.session` — globaler Catch-all
5. Eingebackener Sicherheits-Default im Brain — falls jemand das `default`-Recipe kaputt macht

Plus zwei orthogonale Override-Mechanismen:

- **Settings-Override:** `vance.session.idleTimeoutMs` / `vance.session.suspendKeepDurationMs` etc. mit Tenant→Project-Cascade. Greifen über das Recipe-Ergebnis (Admin gewinnt gegen Recipe-Author).
- **Caller-Override beim `session-create`-Request:** explizit gesetzte Felder überschreiben alles. Notausgang für Spezialfälle ohne Recipe-Edit.

Reihenfolge von schwach nach stark: Recipe → Settings → Caller-Explicit.

**„Bootstrap-Recipe":** die Recipe der Top-Level-Process beim Session-Create. Bei Interactive: Chat-Process-Recipe. Bei event-driven: Recipe, die der Trigger nennt. Worker-Recipes (per `process_spawn` später) haben **keine** Wirkung auf die Session-Lifecycle — `session:`-Block in Worker-Recipes wird ignoriert.

Profile bleibt am `SessionDocument` als **Audit-Feld** (welches Profil war beim Bind aktiv) — Tool-Routing, Recipe-Auswahl, Logging. Lifecycle-Logik liest es nicht.

---

## 7. Session-Idle-Detection

Eine Session ist *aus Lifecycle-Sicht* idle, wenn sie nichts vor sich hat — keine Engine arbeitet, keine wartet auf User-Eingabe.

**Definition „Session ist idle":** keine non-`CLOSED`-Engine ist in `RUNNING`, `BLOCKED` oder `PAUSED`. Anders gesagt: alle non-`CLOSED`-Engines sind in `IDLE` oder `SUSPENDED`, oder die Session hat keine Engines.

| Engine-Status | zählt als Session-Idle? |
|---|---|
| `INIT` | ja (engine ist noch nicht aktiv geworden) |
| `RUNNING` | nein (engine arbeitet) |
| `IDLE` | ja (engine hat keine Arbeit) |
| `BLOCKED` | nein (engine wartet auf User) |
| `PAUSED` | nein (User hat angehalten, will zurück) |
| `SUSPENDED` | ja (system-angehalten, kein User dran) |
| `CLOSED` | ja (terminal, ist nicht mehr Teil der Session-Aktivität) |

**Idle-Sweep** (`@Scheduled`, etwa alle 60 s, implementiert als `SessionIdleSweeper`):
- Mongo-Pre-Filter über `status_activity_idx`: Sessions mit `status ∈ {RUNNING, IDLE}` und `onIdle=SUSPEND` und `lastActivityAt < (now − coarseCutoffSeconds)` (Default 30 s — billiger Schnitt durch das offensichtlich Frische).
- Pro Treffer: prüfe in-App „seit `lastActivityAt` ≥ `idleTimeoutMs` idle?" — der per-Session-Timeout ist immutable aus dem Recipe.
- Pro Treffer der den Timeout passt: prüfe „keine Engine in `RUNNING`/`BLOCKED`/`PAUSED`?" — wenn doch, Session ist *nicht* idle und wird nicht angefasst.
- Wenn alle drei Bedingungen erfüllt → Suspend-Cascade (§9) mit `suspendCause=IDLE`.
- `onIdle=NONE` → nichts zu tun (filtert die Mongo-Query bereits raus).

`lastActivityAt` wird auf jedem inbound WS-Frame (inkl. Vancetope-Protokoll-Ping, Default alle 30 s) durch `SessionService.heartbeat` aktualisiert. **Indirekte Konsequenz:** solange ein Client connected ist und pingt, bleibt die Session frisch und idle-suspend triggert nicht — eine zusätzliche Bedingung „kein WS-Bind aktiv" ist nicht nötig. Sobald die WS-Connection weg ist, fallen die Pings aus, `lastActivityAt` rostet, und nach `idleTimeoutMs` parkt der Sweeper. Engine-Statuswechsel und Pending-Message-Appends können `lastActivityAt` zusätzlich refreshen, das ist aber primär ein Bind-Stale-Schutz für autonome Engines ohne Client-Ping.

---

## 8. Disconnect-Verhalten

Bei WebSocket-Disconnect (sauber oder lost) — siehe `VanceWebSocketHandler.afterConnectionClosed`:

1. `boundConnectionId` wird gecleared (`unbind()`).
2. Lookup `session.onDisconnect`:
   - `SUSPEND` → Suspend-Cascade mit `suspendCause=DISCONNECT` (§9).
   - `KEEP_OPEN` → Session bleibt in ihrem Status (`RUNNING`/`IDLE`). Engines laufen weiter (oder bleiben in ihrem aktuellen Status). Idle-Detection (§7) greift evtl. später.
   - `CLOSE` → Close-Cascade direkt: alle Engines `engine.stop()` → `CLOSED` (mit `closeReason=STOPPED`), Session `CLOSED`. (Bewusst nicht `ARCHIVED` — daemon-Sessions tragen kein menschliches Gedächtnis.)

Logout (WS-Type `LOGOUT`) ruft denselben Pfad explizit auf, plus WS-Close. **Logout ≠ Close** — die Session bleibt je nach `onDisconnect`-Property `KEEP_OPEN` (Default bei `foot`/`web`/`mobile`; Idle-Sweep parkt sie eventuell) oder geht auf `SUSPENDED` (`onDisconnect=SUSPEND` für Profile, die wirklich nichts mehr tun können ohne den Client). Nur `onDisconnect=CLOSE` (daemon) führt direkt nach `CLOSED`.

### 8.1 Bind-Takeover bei stale `boundConnectionId`

Wenn ein Pod hart abstürzt oder eine TCP-Connection ohne sauberen `afterConnectionClosed`-Aufruf wegbricht, bleibt der `boundConnectionId` an der Session hängen. Ein folgender Reconnect würde sonst ewig mit `409 Already-Bound` abgewiesen — niemand kann die Lock-Holdings im Auftrag eines toten Pods aufheben.

`SessionService.tryBind` macht deshalb seit der Cluster-Project-Management-Erweiterung einen zusätzlichen CAS-Branch: ein Bind ist auch dann akzeptiert, wenn der bestehende `boundConnectionId` „stale" ist, d.h. `lastActivityAt` älter als `vance.session.bind-stale-after` (Default `PT2M`).

`lastActivityAt` wird bei **jedem** eingehenden WS-Frame durch `SessionService.heartbeat` aktualisiert — einschließlich des Vancetope-Protokoll-`PING` (Default `vance.brain.ws.pingIntervalSeconds=30s`). Solange der Client pingt und der Pod lebt, bleibt der Bind „frisch". Sobald ein Pod weg ist, fallen die Heartbeats aus, der TTL läuft ab, der nächste Reconnect übernimmt sauber.

### 8.2 Multi-User-Sessions: Bind-Holder-Eskalation + Heartbeat

In `SessionDocument.allowMultipleClients=true`-Sessions hängt der Mongo-Bind weiterhin an genau **einer** Connection — die zusätzlichen Teilnehmer leben nur in der `SessionConnectionRegistry` (siehe `specification/multi-user-sessions.md` §3). Daraus folgen zwei Sonderpfade:

- **Disconnect** mit Survivors: `VanceWebSocketHandler.afterConnectionClosed` versucht zuerst `SessionService.tryEscalateBind(sessionId, leavingEditorId, survivorEditorId)` — atomic `updateFirst` auf `boundConnectionId`. Bei Erfolg übernimmt ein verbleibender Teilnehmer den Mongo-Bind, **`onDisconnect` wird übersprungen** und die Session bleibt für die anderen live. Erst wenn kein Survivor mehr da ist, läuft der reguläre `unbind` + `onDisconnect`-Pfad aus §8.
- **Heartbeat** ist multi-user-aware: `heartbeat(sessionId, editorId)` matched, wenn entweder `boundConnectionId == editorId` ODER `allowMultipleClients == true`. So überlebt eine sekundäre Connection ohne Mongo-Bind den Pre-Frame-Heartbeat-Check in `VanceWebSocketHandler.dispatch`. Verwendet `getMatchedCount()` (nicht `getModifiedCount()`), damit ein millisekunden-identischer `lastActivityAt`-Wert keinen false-positive-Drop liefert.

`tryBind` für non-Owner auf einer shared Session ist „free-or-stale only" — klaut also nie den Owner-Bind. `tryBindWithUserTakeover` bleibt Owner-only.

CAS-Predikat in `tryBind`:

```
status NOT IN (CLOSED, ARCHIVED)
AND ( boundConnectionId IS NULL                   -- frei
   OR boundConnectionId = newConnectionId         -- idempotent (gleicher Connect)
   OR lastActivityAt < now - bindStaleAfter )     -- stale takeover
```

`bindStaleAfter` ist großzügig auf das 4-fache des Ping-Intervalls gesetzt: ein einzelner verpasster Ping plus Netzwerk-Jitter verteidigt den Bind weiterhin, erst nachhaltige Stille (≥120 s) gibt ihn frei.

Beim `bring()` wird der Bind zusätzlich explizit gelöscht (siehe [project-lifecycle.md](project-lifecycle.md) §5.1); der bind-Takeover ist die universelle Sicherheit darunter — er greift auch, wenn kein Pod-Wechsel stattfand, an dem man pauschal hätte unbinden können. Im homeless `_tenant` (siehe cluster-project-management.md §2) gibt es keine Sessions.

### 8.2 Stale-Bind-Sweep (Cluster-Master)

Der `tryBind`-Takeover aus §8.1 räumt nur dann auf, wenn jemand auf eine konkrete Session connecten will. Sessions ohne aktiven Reconnect-Versuch — typischerweise User-Hub-Sessions (`_user_*`) und längst archivierte Demo-Projekte — würden sonst ewig auf eine längst tote `boundConnectionId` zeigen. Ohne Aufräumer akkumuliert das mit jedem Pod-Restart (in einer Produktivumgebung wurden so 86 Stale-Binds aus 28 Tagen Laufzeit beobachtet).

`SessionStaleBindSweepTick` (in `vance-brain.cluster`) sweept deshalb periodisch über **alle** Sessions im Cluster, exakt einmal pro Runde — der Tick läuft auf jedem Pod, no-op'd aber auf allen Nicht-Master-Pods (`ClusterMasterService.isLocalPodMaster()`-Gate, gleiches Muster wie cluster-project-management.md §4.6).

**Sweep-Query** — pure `updateMulti` auf der `sessions`-Collection, lädt keine Documents in den JVM:

```
filter:  boundConnectionId != null AND lastActivityAt < now - bindStaleAfter
update:  $set { boundConnectionId: null }
```

`lastActivityAt` wird **bewusst nicht** angefasst: der Original-Timestamp ist Diagnose-Information, daraus kann man hinterher ablesen, wann die Connection effektiv gestorben ist.

**Index** — `bound_activity_idx` auf `SessionDocument` als Compound-Partial:

```
def:            { boundConnectionId: 1, lastActivityAt: 1 }
partialFilter:  { boundConnectionId: { $type: 'string' } }
```

Der Partial-Filter ist der Trick — nur Bound-Sessions liegen im Index, Idle-Sessions (die Mehrheit) tragen nichts bei. Bei Cluster-Größen jenseits zehntausender Sessions bleibt der Sweep konstant billig.

**Defaults** in `application.yml`:

```yaml
vance:
  session:
    bindStaleAfter: PT2M
    staleBindSweep:
      interval: PT60S
      initialDelay: PT2M
```

`interval` darf merklich kleiner sein als `bindStaleAfter` — ein häufigerer Sweep schadet nicht, weil der Filter ohnehin alles Frische überspringt, aber der typische Wartezeitraum bis zur Befreiung wird so auf <90 s gedrückt.

**Verhältnis zum `bring()`-Cleanup** (siehe [project-lifecycle.md](project-lifecycle.md) §5.1): die beiden räumen unterschiedliche Szenarien:

| Szenario | bring()-Cleanup | Master-Sweep |
|---|---|---|
| Pod crashed, neuer Pod übernimmt Projekt | **sofort** (Latenz-Pfad fürs Reconnect) | später, wenn ohnehin nötig |
| Session für Projekt, das kein Pod aktiv hält (`_user_*`, archivierte) | nie | **das ist sein Job** |
| Crash-Erholung nach `bindStaleAfter` | über `tryBind`-Takeover ad-hoc | räumt das stille Backlog |

Der frühere `ProjectStartupReclaimer.clearStaleSessionBindings`-Aufruf beim `ApplicationReadyEvent` wurde **ersatzlos entfernt** — er war effektiv tot, weil `ClusterNodeNameGenerator` bei jedem Boot einen neuen Node-Namen wählt und `projectsOwnedByLocalPod()` direkt nach Boot deshalb immer leer ist. Der Master-Sweep deckt diesen Pfad sauber ab.

### 8.3 Lease-Reclaim: eine lebende Connection stirbt nicht an einer abgelaufenen Lease

Der Pre-Frame-Check in `VanceWebSocketHandler.dispatch` schließt die Connection, wenn `heartbeat` nicht matched. Ein Miss hat aber **zwei** Ursachen, und nur eine rechtfertigt den Close:

- **Die Session gehört jetzt jemand anderem** (anderer Pod/Tab hat übernommen) oder ist `CLOSED`/`ARCHIVED` → Close ist richtig.
- **Die Lease ist bloß verfallen und niemand hat sie geklaut** (`boundConnectionId=null`, typischerweise nach dem Stale-Bind-Sweep) → Close ist falsch: das Frame, das den Check überhaupt ausgelöst hat, ist der Beweis, dass dieser Client lebt.

`dispatch` versucht bei einem Miss deshalb zuerst `tryBind(sessionId, editorId)` (**„reclaim"**). Das CAS-Prädikat aus §8.1 lässt genau die harmlosen Fälle durch (frei / wir selbst / Holder stale) und weist eine echte Fremdübernahme weiterhin ab — dort greift der Close wie vorher.

**Warum das wichtig ist:** ein Close mitten im laufenden Turn kostet den Client alles, was an der Connection hängt — registrierte `client_*`-Tools, in-flight Tool-Dispatches, Busy-/Progress-Tracking — während die Engine im Brain unbeirrt weiterarbeitet. Der Client reconnected, adoptiert per `takeover` und steht mit halbem Zustand vor einer Session, die längst wieder rechnet.

**Client-Pflicht: der Keep-Alive-Ping muss outbound-getrieben sein.** Die Lease lebt von Frames, die **beim Brain ankommen**. Downstream-Traffic (Chat-Chunks, Progress-Pings) beweist eine lebende Socket, erneuert aber **nichts**. Ein Client, der seinen Ping wegen frischem *inbound* Traffic überspringt, verstummt genau während eines langen Engine-Turns — nach `bindStaleAfter` gibt der Sweep die Lease frei. Die Skip-Bedingung eines Keep-Alive-Loops darf deshalb nur auf dem **eigenen letzten Sendezeitpunkt** stehen (so in `ConnectionService.sendKeepAlivePing` in `vance-foot`). Umgekehrt darf ein ausbleibender `PONG` die Connection nur dann als tot verwerfen, wenn auch **kein** inbound Traffic läuft — sonst reißt ein hinter Streaming-Frames wartender Pong eine gesunde Verbindung ab.

---

## 9. Suspend-Cause, `transitionAt`, Sweeper

Beim Übergang in `SUSPENDED` werden drei Runtime-Felder am Session-Document gestempelt:

| Feld | Wert |
|---|---|
| `suspendedAt` | `Instant` — jetzt |
| `suspendCause` | `IDLE` / `DISCONNECT` / `FORCED` |
| `transitionAt` | `Instant` — Zeitpunkt, an dem der Sweeper den nächsten Übergang triggert |

**Naming-Hinweis:** im Code-Stand vom 2026-05 heißt das Feld `deleteAt` aus der Zeit, als der Sweeper ausschließlich gelöscht hat. Rename auf `transitionAt` steht aus; Spec verwendet den neuen Namen.

Berechnung von `transitionAt` ist die einzige Stelle, an der `suspendCause` und `onSuspend` zusammenwirken:

| `suspendCause` | `onSuspend` | `transitionAt` | Ziel-Status |
|---|---|---|---|
| `IDLE` | `KEEP` | `suspendedAt + suspendKeepDurationMs` | `ARCHIVED` |
| `IDLE` | `CLOSE` | `suspendedAt` (sofort eligible) | `CLOSED` |
| `DISCONNECT` | `KEEP` | `suspendedAt + suspendKeepDurationMs` | `ARCHIVED` |
| `DISCONNECT` | `CLOSE` | `suspendedAt` | `CLOSED` |
| `FORCED` | `KEEP` | `suspendedAt + FORCED_FLOOR` | `ARCHIVED` |
| `FORCED` | `CLOSE` | `suspendedAt + FORCED_FLOOR` | `CLOSED` |

`FORCED_FLOOR` ist eine harte System-Konstante, default z.B. 7 Tage, per Setting `vance.session.forced-floor-ms` überschreibbar (Tenant-Level). Recipe-Author können sie *nicht* überschreiben — sie ist eine Safety-Untergrenze, die genau die forced-Suspend-Pathologie absichern soll: Pod stürzt während laufender Arbeit ab, Operator hat Zeit, einzugreifen.

**Sweeper** (`@Scheduled`, etwa alle 60 s):
```
for each session with status=SUSPENDED and transitionAt <= now:
    if abandonedSessionEvaluator.isAbandoned(session):
        closeWithCascade(session, closeReason=ABANDONED)   # überspringt ARCHIVED
    else if session.onSuspend == KEEP:
        archiveWithCascade(session)
    else:
        closeWithCascade(session, closeReason=AUTO_CLOSE)
```
Sweeper kennt keine Policy — nur `transitionAt` und das Abandoned-Prädikat. UI/Admin können `transitionAt` punktuell verlängern (Web-Action „Verlängern") ohne Lifecycle-Code zu fassen.

**Resume** (zurück nach `RUNNING`/`IDLE`) setzt alle drei Runtime-Felder zurück auf `null` (Session ist wieder lebendig). Resume aus `ARCHIVED` ist ein anderer Pfad — siehe §11.2.

### Suspend-Cause-Mapping

| Auslöser | `suspendCause` |
|---|---|
| Idle-Sweep (§7) | `IDLE` |
| Disconnect bei `onDisconnect=SUSPEND` (§8) | `DISCONNECT` |
| Admin-Suspend während laufender Arbeit | `FORCED` |

Die `FORCED`-Markierung ist auch für die Engine später relevant: bei einem Resume kann `engine.resume()` über `process.lastSuspendCause` entscheiden, ob es einen mittendrin abgebrochenen Turn rollback'en will. Das ist Engine-Concern, nicht Lifecycle — aber das Cause-Feld ist die Info, an der das hängt.

### Memory-Cleanup bei Suspend

`SUSPENDED` ist nicht nur ein Status-Schild, sondern soll die Session aktiv aus dem Brain-Memory entfernen — bei langer Pod-Laufzeit summieren sich sonst Lane-Bookkeeping und Engine-lokale Maps. Die Suspend-Cascade räumt deshalb beim Übergang in `SUSPENDED`:

1. **Engine-lokaler State** — jede Engine löscht ihre per-Process-Maps in `engine.suspend()` (z.B. Arthur's `currentTurnHadUserInput`). Eddie schließt zusätzlich seinen Worker-Connection-Pool (`closeAll(processId)`).
2. **Lanes** — nach dem letzten `engine.suspend()` auf einer Process-Lane ruft die Cascade `LaneScheduler.forget(processId)` für jeden Process auf, der nicht `CLOSED` ist. Lane wird lazy beim nächsten Submit (z.B. nach Resume) wieder angelegt.
3. **`pendingMessages`** — bleiben am `ThinkProcessDocument` in Mongo. Sie sind Teil des Daten-Snapshots, nicht des Memory-Footprints, und werden beim Resume gedrained.

Damit lebt eine `SUSPENDED` Session tatsächlich „nur noch in der DB". Reactivate-Pfad (Engine-Resume oder Archive-Reactivate) baut die nötige Runtime-Struktur jedes Mal neu auf — der Cleanup-Pfad muss nichts zurückbauen können.

### 9.1 Abandoned-Detection

Ohne Filter würde sich das Archive mit Test-Sessions, Tippfehlern und abgebrochenen Versuchen füllen. Beim Übergang `SUSPENDED → (ARCHIVED|CLOSED)` evaluiert daher der `AbandonedSessionEvaluator`, ob die Session „abandoned" ist; trifft das zu, geht sie direkt nach `CLOSED` (überspringt `ARCHIVED`).

**Prädikat — alle drei Bedingungen müssen erfüllt sein:**

1. **Kein vollständiges Q&A-Pair.** Über alle `ChatMessageDocument`s der Session: weniger als `min-qa-pairs` (Default 1) abgeschlossene User-Assistant-Paare. Schwelle als Tenant-Setting `vance.session.abandoned-detection.min-qa-pairs`.
2. **Keine Side-Effects.** Kein in dieser Session erstelltes oder geändertes Document, kein abgesetzter Tool-Call mit persistenter Wirkung, kein erzeugter Insight, kein Memory-Eintrag, kein gespawnter Sub-Process.
3. **Keine User-Investition.** Weder `title` (manuell, nicht Auto-Suggest!), Tags, Icon, Color noch Pin wurden vom User gesetzt. Manuelle Änderungen werden über das `userTouchedAt`-Feld am `SessionDocument` markiert; LLM-Auto-Title schreibt nur in `titleAutoGenerated=true` und zählt explizit nicht als User-Investition.

Trifft auch nur eines davon nicht zu (also: ≥1 Q&A-Pair vorhanden, ODER Side-Effects, ODER User-Investition) → regulärer Pfad nach `ARCHIVED`.

**Settings:**

| Setting | Default | Wirkung |
|---|---|---|
| `vance.session.abandoned-detection.enabled` | `true` | Schaltet die Detection insgesamt ab/an (Tenant-Level). |
| `vance.session.abandoned-detection.min-qa-pairs` | `1` | Mindest-Q&A-Pairs. Restriktiver: `2` löscht auch Single-Q&A-Sessions. |

**Implementierung:** Prädikat sitzt in einem `AbandonedSessionEvaluator` in `vance-shared`. Wird vom Sweeper (§9) und vom manuellen `closeWithCascade` aufgerufen. Eine Stelle, ein Predicate, kein verstreuter Heuristik-Stack.

`closeReason=ABANDONED` ist ein eigener Wert, damit Audit-/UI-Schicht „Session war Wegwerf" von „Session wurde aktiv geschlossen" unterscheiden kann.

---

## 10. Forced-Suspend: Auto-Restart und Manual-Resume

Eine `FORCED`-suspendierte Session ist „Arbeit war im Flug, wurde abrupt unterbrochen" — sie liegt in `SUSPENDED` und wartet darauf, wieder hochgefahren zu werden, bevor `transitionAt` (= `suspendedAt + FORCED_FLOOR`) sie nach `ARCHIVED` schiebt.

### 10.1 Auto-Restart per `application.yaml`

```yaml
vance:
  session:
    auto-restart-forced:
      enabled: false              # Default: aus
      max-concurrent: 3           # gleichzeitige Resume-Calls
      delay-between-ms: 500       # kurze Pause zwischen Calls
```

Der Recovery-Pass läuft auf:
- Brain-Boot — nach `ProjectStartupReclaimer` (vorhandene Komponente erweitern oder eine neue daneben).

Für jede gefundene Session mit `status=SUSPENDED`, `suspendCause=FORCED`, im Owner-Set dieses Pods:
1. Pro Engine: `engine.resume(process, ctx)` auf der Process-Lane (serialisiert).
2. Engine-Status `SUSPENDED → IDLE`. Pending-Queue wird gedrained, falls non-empty → `RUNNING`.
3. Session-Status `SUSPENDED → IDLE` oder `RUNNING` (per Rollup).
4. Runtime-Felder (`suspendedAt`, `suspendCause`, `transitionAt`) auf `null`.

Über alle Sessions hinweg gilt das `max-concurrent`-Limit; zwischen Resume-Calls wird `delay-between-ms` gewartet. Schutz vor Thundering-Herd am Boot.

`enabled: false` als Default: ein frisch gebootetes Brain soll nicht von sich aus Sessions wieder hochfahren. Tenants/Deployments mit echten Autonomous-Workflows setzen es auf `true`.

**Nur `FORCED`.** `IDLE` und `DISCONNECT`-Suspends bleiben liegen — die waren absichtlich, der Trigger für Wakeup ist nicht der Pod-Boot, sondern Reconnect / nächstes Event / Manual-Resume.

### 10.2 Manual-Resume per REST + Web UI

Unabhängig vom Auto-Restart-Flag gibt es immer zwei manuelle Pfade.

**REST-Endpunkt:**

```
POST /brain/{tenant}/session/{sessionId}/resume
```

- Auth über das Standard-Tenant/User-Permission-Schema (Owner oder Admin).
- Funktioniert für alle Suspend-Causes (`IDLE`, `DISCONNECT`, `FORCED`) — generisch.
- Wirkt wie der Auto-Restart-Schritt: Engines auf `IDLE`, Pending drainen, Runtime-Felder null.
- Antwort: aktueller Session-State.

Resume **aus `ARCHIVED`** ist ein anderer Endpunkt (`/reactivate`, §11.2) — die Engines existieren dort nicht mehr und müssen neu gespawnt werden, während `resume` eine SUSPENDED-Engine wieder hochfährt.

**Web UI:**

Eine Session-Übersicht mit Filter `status=SUSPENDED` zeigt:
- `suspendCause` (FORCED bekommt Warn-Akzent)
- `suspendedAt`, `transitionAt` (Countdown bis Archive)
- Engine-Anzahl + Stati
- **Resume**-Button → ruft den REST-Endpunkt
- **Verlängern**-Button → setzt `transitionAt` weiter, ohne zu resumen

In v1 reicht eine einfache Liste. Filter nach Cause / Owner kommen mit der Praxis.

---

## 10a. Lifecycle-Hooks: was an einer Session hängt, zieht mit

`SessionLifecycleService` räumt die **eigenen** Zeilen einer Session
gründlich weg — ChatMessages, Processes, Memories, Gruppen-Mitgliedschaft.
Von Dingen, die *anderswo* an einer Session hängen, weiß es nichts, und
ein Subsystem, das so etwas hält, hatte bisher keinen verlässlichen
Zeitpunkt zum Reagieren.

```java
public interface SessionLifecycleHook {
    default void onSessionArchived(SessionDocument session) {}
    default void onSessionUnarchived(SessionDocument session) {}
    default void onSessionDeleted(SessionDocument session) {}
}
```

Implementierungen sind Spring-Beans; `SessionLifecycleService` ruft alle
an den drei Übergängen.

- **`onSessionDeleted` feuert *vor* dem Entfernen der Zeilen** — die
  Verknüpfung zum Anhängsel liegt typischerweise in den `engineParams`
  eines Processes, und die sind gleich weg.
- **`onSessionUnarchived` feuert *vor* dem Spawn** des frischen
  Chat-Processes, damit ein Hook vorbereiten kann, was der Bootstrap
  aufgreift.
- **Ein werfender Hook wird geloggt und übersprungen.** Die Transition,
  die der Nutzer angefordert hat, muss stattfinden — ein fehlgeschlagener
  Hook hinterlässt sein eigenes Chaos, keine halb archivierte Session.
- **Idempotenz ist Pflicht:** „schließen, dann löschen" lässt zwei Pfade
  laufen.

**Lifetime, nicht Steuerung.** Archivieren, Reaktivieren und Löschen
gehören hierher. Pause, Halt und Suspend enden bewusst an der
Session-Grenze — ein headless Worker soll weiterlaufen, während niemand
zusieht.

Erster (und bisher einziger) Konsument ist Trillian: dessen Worker lebt
in einer zweiten, headless Session und folgt seiner Control-Session über
alle drei Übergänge. Details und die Sonderrolle des Service-Accounts
bei Archivierung: [trillian-engine](trillian-engine.md) §9a.

## 11. ARCHIVED-Lifecycle

`ARCHIVED` ist der Default-Ruhezustand jeder User-Session. Sie ist kein „weggelegt und vergessen", sondern ein bewusst leichtgewichtiger Knowledge-Container: alle aktiven Ressourcen sind freigegeben, die persistierten Artefakte (Conversation-History, User-Metadaten, Insights) sind intakt und durchsuchbar.

### 11.1 Archive-Cascade

`archiveWithCascade(session)` ist die Transition `OPEN/SUSPENDED → ARCHIVED`:

1. **Engines aus.** Pro non-`CLOSED`-Engine: `engine.stop(process, ctx)` mit `closeReason=ARCHIVED`. Engine-Status terminal.
2. **Pending-Queues geleert.** Alle `pendingMessages` an `ThinkProcessDocument`s werden geleert. Conversation-History in `ChatMessageDocument` bleibt unverändert — sie *ist* das Archiv.
3. **Ressourcen freigegeben.** Connection-Bind geclearedt, Memory-Cache-Refs gelöst.
4. **Runtime-Felder gecleared.** `suspendedAt`, `suspendCause`, `transitionAt`, `boundConnectionId` → `null`.
5. **`archivedAt = now`** gestempelt.
6. **Session-Status** `→ ARCHIVED`.

Ergebnis: Session existiert in der DB, ist filter-/such-/list-bar, kostet aber keine Runtime-Ressourcen (kein Wakeup, kein Sweeper-Touch).

`archiveWithCascade` ist idempotent: zweimal aufgerufen ist no-op auf einer bereits archivierten Session.

### 11.2 Reactivate from Archive (User-Action)

> **Das Recipe zieht mit.** Der frische Chat-Process wird mit dem
> `recipeName` des archivierten Vorgängers gespawnt. Ohne das fällt der
> Spawn auf den Tenant-Default zurück — eine reaktivierte
> `trillian`-Session kam als **Arthur**-Session zurück, und die
> Trillian-Verpaarung unterblieb, weil deren Bootstrap auf der
> Control-Engine keyt. Betroffen war jedes Nicht-Default-Recipe; nur bei
> Arthur-Sessions fiel es nicht auf, weil das Ergebnis zufällig stimmte.

Aus `ARCHIVED` ist Resume ausschließlich über expliziten User-Trigger möglich (kein Auto-Wakeup, keine Sweeper-Reaktivierung):

**REST-Endpunkt:**

```
POST /brain/{tenant}/session/{sessionId}/reactivate
```

Effekt:
1. Bootstrap-Recipe wird re-resolved (gleiche Recipe wie beim Original-Create; Profile = aktueller Caller-Profile).
2. Neue Engine-Instanz wird per Recipe gespawnt. Die Conversation-History aus `ChatMessageDocument` wird ihr als Memory-Context bereitgestellt — Engine-spezifisch entweder als voller Re-Play (kleine Chats) oder als Summary plus Tail (lange Chats). Engine-Layer entscheidet, nicht der Lifecycle-Layer.
3. Engine-Status `INIT → IDLE`.
4. Session-Status `ARCHIVED → IDLE`.
5. `archivedAt` cleared, `reactivatedAt = now` gestempelt (Audit-Feld, nicht Lifecycle-relevant).

`reactivate` ist **kein** direktes Pendant zu `resume`: die alten Engine-Instanzen sind tot, eine neue Generation wird gespawnt. Aus User-Sicht ist es „da weitermachen, wo ich aufgehört habe"; technisch ist es „Engine startet frisch mit der alten Conversation als Memory".

Reactivate ist immer User-initiiert (Web/CLI) — Auth über Owner oder Tenant-Admin.

### 11.3 Manual Archive (User-Action)

Web-/foot-User können eine `RUNNING`/`IDLE`/`SUSPENDED`-Session jederzeit manuell archivieren:

```
POST /brain/{tenant}/session/{sessionId}/archive
```

Effekt: identisch zu Archive-Cascade aus §11.1. Sinnvoll vor allem für „Working-Session ist erledigt, ich hake sie ab" — User signalisiert, dass die Session inhaltlich abgeschlossen ist, ohne sie zu löschen.

### 11.4 Manual Delete

Aus `ARCHIVED` kann eine Session explizit gelöscht werden:

```
DELETE /brain/{tenant}/session/{sessionId}
```

Wirkung:
1. Session-Status `ARCHIVED → CLOSED` mit `closeReason=USER_DELETE`.
2. Hard-Delete der abhängigen Collections: alle `ChatMessageDocument`s, `ThinkProcessDocument`s, `ProcessEvent`s, session-scoped `MemoryDocument`s der Session.
3. `SessionDocument` selbst wird gelöscht.

`DELETE` aus `RUNNING`/`IDLE`/`SUSPENDED` archiviert implizit zuerst, dann löscht — vermeidet halb-offene Resource-Locks.

Auth: nur Owner oder Tenant-Admin. Hard-Delete ist nicht-undobar; UI muss confirm-prompt zeigen.

---

## 12. User-Operationen

### 12.1 Process-Ebene (per `processId`)

Fünf Operationen, Status-Übergänge im Detail in [think-engines §3 + §5](think-engines.md).

#### Start
- Engine-Methode: `start(process, ctx)`
- Status: `INIT → IDLE` (oder `INIT → RUNNING`, wenn `start` direkt einen Turn fährt)

#### Pause
- Engine-Methode: `pause(process, ctx)` — neu, siehe think-engines §3
- Status: `RUNNING / IDLE / BLOCKED → PAUSED`
- Lane fährt aktuellen Turn bis zum nächsten Boundary zu Ende. Steuermessages werden weiter angenommen, lösen aber **kein** Wakeup aus, bis `resume`.
- Trigger: WS `process-pause`, REPL `/pause` / ESC, Web-Pause-Button, Brain-Tool `process_pause`.
- **Session-weites `process-pause` (ohne `processName`, das ist der ESC-Fall) filtert serverseitig** über `SessionLifecycleService.isInterruptible`: gepaused wird nur, was tatsächlich etwas zu unterbrechen hat — `RUNNING` (mitten im Turn) und `INIT` (gespawnt, erster Turn steht an). `IDLE` bleibt `IDLE` (nichts zu halten; ein Flip auf `PAUSED` würde die nächste User-Message mit einem falschen „USER INTERRUPTED — RECONSIDER"-Preamble aus `ProcessSteerHandler` versehen), `BLOCKED` bleibt `BLOCKED` (wartet auf eine Antwort — pausieren würde den Antwortgeber stranden; dafür ist `/stop` da), `PAUSED`/`SUSPENDED`/`CLOSED` sind schon gestoppt. Die `ENGINE_HALT_REQUESTED`-Pings benutzen denselben Filter, ein ESC auf einer ruhenden Session bleibt also still.
- **Clients senden ESC bedingungslos.** Die Entscheidung „lief überhaupt was?" gehört auf die Brain-Seite: ein clientseitiger Busy-Zähler ist aus Turn-Boundary-Pings rekonstruiert und wird bei einem Reconnect mitten im Turn falsch — ein Gate darauf würde dem User genau dann den Stop-Knopf wegnehmen, wenn er ihn braucht (siehe §8.3).

#### Steer (Korrektur)
- Engine-Methode: `steer(process, ctx, message)`
- Status: keiner; Korrektur landet in `pendingMessages`.
- Erlaubt in `RUNNING`, `IDLE`, `BLOCKED`, `PAUSED`. Im `PAUSED`-Fall wartet die Korrektur auf `resume`.

#### Continue (Resume)
- Engine-Methode: `resume(process, ctx)`
- Status: `PAUSED / SUSPENDED → IDLE → (drain pending) → RUNNING`

#### Stop
- Engine-Methode: `stop(process, ctx)`
- Status: → `CLOSED` mit `closeReason=STOPPED`. Terminal.
- Ausführung auf der Lane des Prozesses, gebundenes Warten (30 s Backstop).
  Steht die Lane hinter einem Modell-Call, bleibt `engine.stop` **queued**
  und läuft trotzdem — ein Stop, der nicht innerhalb des Fensters bestätigt,
  ist kein fehlgeschlagener Stop.

#### Force-Stop (hart)
- **Keine Engine-Methode** — der Schnitt, kein Lifecycle-Call. Für Prozesse,
  die hinter einem Modell-Call feststecken und deren Lane `engine.stop` nicht
  mehr erreicht: `requestHalt` raus (der Prompt-Kanal, den eine laufende Turn
  an ihrer nächsten Loop-Head-Prüfung liest), dann `CLOSED` **sofort und
  off-lane** mit `closeReason=FORCE`, plus `laneScheduler.forget`.
  `engine.stop` wird bewusst **nicht** gerufen — Engine-Shutdown läuft per
  Kontrakt auf der Lane, und auf die Lane wartet hier niemand.
- Wartet auf nichts. Bereits laufende Tool-Calls werden nicht abgewartet,
  ihre halbe Arbeit bleibt liegen: Force ist ein Schnitt, kein Rollback.
  Gequeuede Lane-Work räumt sich selbst auf, weil Engines `CLOSED`-Prozesse
  überspringen.
- `FORCE` vs. `STOPPED` ist die einzige sichtbare Spur: Audit/UI kann
  „sauber gestoppt" von „abgeschnitten" unterscheiden.

### 12.2 Session-Ebene (per `sessionId`)

Drei User-Operationen, die das ganze Session-Document plus alle Engines betreffen:

#### Archive
- REST: `POST /brain/{tenant}/session/{sessionId}/archive`
- Wirkt: Archive-Cascade (§11.1). Beliebig oft aufrufbar (idempotent).

#### Reactivate
- REST: `POST /brain/{tenant}/session/{sessionId}/reactivate`
- Wirkt: §11.2. Nur aus `ARCHIVED`.

#### Delete
- REST: `DELETE /brain/{tenant}/session/{sessionId}`
- Wirkt: §11.4. Hard-Delete, erfordert Confirm.

Plus der Resume aus §10.2 für SUSPENDED → OPEN.

**Stop/Force-Stop auf Session-Ebene (Insights-Admin):** zusätzlich zu den
Owner-Operationen stoppt die Insights-Oberfläche über eigene Admin-Endpoints
(`POST /brain/{tenant}/admin/sessions/{sessionId}/stop` und `/force-stop`,
`Action.ADMIN` auf der Session) **alle** non-`CLOSED`-Prozesse der Session —
anders als der foot-`/stop`, der nur die Kinder des Chat-Prozesses stoppt
(`stopChildrenOfChat`) und den Chat-Prozess selbst nie schließt. Dasselbe
Paar pro Prozess:
`POST /brain/{tenant}/admin/processes/{processId}/stop|force-stop`.
Semantik je Stufe wie §12.1 (`FORCE` = der Schnitt). Begründung: die
Insights-Sicht administriert auch *fremde* Sessions (deshalb `Action.ADMIN`,
nicht Owner-Gate); die Owner-Operationen bleiben unverändert
(`SessionLifecycleController`, WS `process-stop`). Die Antworten sind 204
ohne Body — der Inspector liest seine Zeilen über die Read-Endpoints neu.

---

## 14. Session-Metadata: Title, Icon, Color, Tags, Pin

Damit Sessions als langlebige Knowledge-Container in einer UI mit potenziell tausenden Einträgen navigierbar bleiben, trägt jedes `SessionDocument` ein kleines Set User-facing Metadaten. Alle Felder sind optional und mutable — sie sind explizit *nicht* Teil der Lifecycle-Properties (§5), sondern reine UI-/Such-Schicht.

| Feld | Typ | Wer setzt | Bedeutung |
|---|---|---|---|
| `title` | `String` (nullable, ≤ 200 chars) | User (manuell) oder LLM (Auto-Suggest) | Display-Name. Fallback in UI: erste User-Message gekürzt, dann „Untitled" |
| `titleAutoGenerated` | `boolean` | System | `true` solange Title aus LLM-Auto-Suggest; `false` sobald User manuell editiert. Steuert Abandoned-Detection (§9.1) |
| `icon` | `String` (nullable, ≤ 8 chars) | User oder LLM | Unicode-Emoji (einzelne Codepoints oder ZWJ-Sequenzen wie 👨‍💻). Kein Font-Icon-Set — Emoji ist portabel über Web/CLI, kein Versioning, in Volltextsuche findbar |
| `color` | `enum` (nullable) | User oder LLM | Eine von 12 festen Farben: `slate`, `red`, `orange`, `amber`, `green`, `teal`, `cyan`, `blue`, `indigo`, `purple`, `pink`, `rose`. Theme bestimmt die konkreten Hex-Werte. `null` = keine Akzentfarbe. Enum heißt `AccentColor` und wird mit Documents geteilt (`DocumentDocument.color`, gesetzt via `doc_set_color`-Tool) — gleiche Palette, gleiche TS-Repräsentation |
| `tags` | `List<String>` (lowercase, ≤ 20 tags, jeder ≤ 50 chars) | User | Freie Tags zur Kategorisierung. Normalisiert: lowercase, trim, deduped, max-Länge cap. Multi-Filter im UI |
| `pinned` | `boolean` (default `false`) | User | Pinned-Sessions stehen in der Default-Liste oben, sortiert vor allen anderen nach `lastActivityAt` |
| `userTouchedAt` | `Instant` (nullable) | System | Stempel auf erste manuelle User-Änderung an Metadaten oder Properties. `null` solange User die Session nicht angefasst hat. Wird in §9.1 ausgewertet |

### 14.1 LLM-Auto-Suggest

Nach dem ersten abgeschlossenen Q&A-Pair triggert der `SessionMetadataSuggester` einen kleinen LLM-Call (`tier=SMALL`, kein Streaming) mit dem Conversation-Anfang als Input und einer strukturierten Antwort `{title, icon, color}`. Resultat:

1. Wenn `title == null && titleAutoGenerated == false` → setze `title`, `titleAutoGenerated=true`.
2. Wenn `icon == null` → setze `icon`.
3. Wenn `color == null` → setze `color`.

Bestehende User-Werte werden **nicht** überschrieben — Auto-Suggest greift nur in leere Felder. `titleAutoGenerated=true` bleibt bis zur ersten manuellen Edit-Aktion auf `title`, danach flippt es auf `false` und Auto-Suggest fasst das Feld nie wieder an.

Tags und Pin werden **nie** automatisch gesetzt — beides sind reine User-Signale.

### 14.2 REST-Endpunkte

```
PATCH /brain/{tenant}/session/{sessionId}/metadata
Body: { title?, icon?, color?, tags?, pinned? }
```

Setzt jedes übergebene Feld (null/missing = unverändert). Setzt `userTouchedAt = now` beim ersten Aufruf einer Session, wenn das Patch mind. ein Feld ändert. Setzt `titleAutoGenerated = false` wenn `title` im Patch ist.

Owner oder Tenant-Admin. Funktioniert auf jedem Session-Status außer `CLOSED`.

---

## 15. Suche

Bei wachsender Session-Zahl wird Suche zur Hauptnavigation. Drei Stufen, gestaffelt nach Aufwand und Suchqualität:

### Stufe 1 — Metadata-Match (v1, default)

Mongo Text-Index über `SessionDocument`-Felder `title` und `tags`:

```java
@CompoundIndex(name = "session_text_search",
               def = "{ 'title': 'text', 'tags': 'text' }",
               weights = "{ 'title': 10, 'tags': 5 }")
```

Tags als Filter (nicht Text-Search) zusätzlich: regulärer Index `{ 'tags': 1 }`.

`pinned` + `lastActivityAt` Compound für Default-Sortierung: `{ 'pinned': -1, 'lastActivityAt': -1 }`.

Scope: User sieht standardmäßig nur eigene Sessions; Tenant-Admin kann scope-up. Project-Filter ist Standard-Pflicht-Filter (Sessions hängen an Projects, eine Cross-Project-Suche kommt nur explizit über Admin-UI).

### Stufe 2 — Volltext über Conversation-History (v1)

Mongo Text-Index auf `ChatMessageDocument`:

```java
@CompoundIndex(name = "chat_msg_text_search",
               def = "{ 'content': 'text' }")
```

Such-Query joint dann gegen `SessionDocument` (`sessionId`, Owner-Filter, Projekt-Filter, Archive-Filter) und liefert „Sessions, die das Wort X enthalten" plus Match-Snippets.

Mongo hat **ein** Text-Index pro Collection; falls später weitere durchsuchbare Felder dazukommen, in den bestehenden Index gemerged.

Performance-Grenze: bis ~1M Messages pro Tenant problemlos. Bei größerem Volumen → Stufe 3.

### Stufe 3 — Semantische Suche (v2, optional)

Vancetope hat schon RAG-Embedding-Infrastruktur für das Memory-System (siehe [memory-knowledge-management.md](memory-knowledge-management.md)). Re-use für Session-Search:

- Embedding-Index über Conversation-Chunks (vorhandene RAG-Pipeline).
- Such-Query embeddet, vector-search, Re-Rank gegen Stufe 1 + 2.
- Triggered ausschließlich, wenn User „Semantische Suche" explizit anwählt — Embedding-Calls sind langsamer und kosten Quota.

Stufe 3 wird **nicht** in v1 gebaut. Spec hält den Pfad offen, damit die Suchschicht von Anfang an drei-stufig modelliert ist (`SessionSearchService` mit Strategy-Plugins).

### 15.1 UI-Konventionen

- Default-Listenansicht: nur `RUNNING`/`IDLE`/`SUSPENDED`. Filter „auch archiviert" zeigt `ARCHIVED` mit visueller Differenzierung (graue Icon-Wash). `CLOSED` ist in der UI nie sichtbar — Session ist tot.
- Sortierung: `pinned` zuerst, dann nach `lastActivityAt` desc.
- Filter-Chips: Status, Projekt, Tag, Owner (für Tenant-Admin).
- Suchleiste: Stufe-1-Hits inline (Sessions mit Title/Tag-Match), Stufe-2-Hits unter „Treffer in Conversations" (Message-Snippets mit Session-Link).

Details der Web-UI in [web-ui.md](web-ui.md).

---

## 16. Was diese Spec nicht regelt

- **Trigger-Definitions-Schema** (Cron-Eintrag, Webhook-Spec) für event-driven Sessions — eigene Spec.
- **Lane-Re-Queue / 5xx-Resilience** auf Engine-Layer — orthogonal, eigene Spec.
- **Stale-Detection-Kriterien** im Detail (Heartbeat-Drift, Engine-Version-Mismatch, RUNNING-ohne-Aktivität-Timeout) — eigene Spec.
- **Engine-/Recipe-Auswahl pro Profile** — regelt [recipes.md](recipes.md).
- **Permissions:** wer darf eine event-driven Session anstoßen, wer darf Monitor-Reattach machen — eigene Spec.
- **Reactivate-Engine-Mechanik im Detail** (voller Re-Play vs. Summary, Memory-Hydration) — regelt der Engine-Layer pro Engine.
- **Embedding-Schema für Stufe-3-Suche** — regelt [memory-knowledge-management.md](memory-knowledge-management.md).

---

## 17. Bezug zu anderen Specs

- [architecture-scopes-clients §2](architecture-scopes-clients.md) — Session-Grundmodell, Client-Bindung. Die dortige Zwei-Typen-Tabelle (Interactive/Autonomous) ist überholt; das primäre Differenzierungs-Merkmal sind die Lifecycle-Properties (§5), gespeist aus dem Profile (§6).
- [execution-and-persistence §3 + §5](execution-and-persistence.md) — Pod-Lease, Pod-Shutdown, Command-Routing. Mechanik gilt unverändert.
- [recipes.md §6a](recipes.md) — Profile-Block-Schema, in dem die Lifecycle-Defaults sitzen.
- [think-engines §3](think-engines.md) — Lifecycle-Methoden-Tabelle. Inklusive `pause(process, ctx)`.
- [think-engines §5](think-engines.md) — Engine-Status-Tabelle.
- [think-engines §6](think-engines.md) — Disconnect-Verhalten. Von dort verweist auf §8 hier.
- [memory-knowledge-management.md](memory-knowledge-management.md) — RAG-Infrastruktur, die Stufe-3-Suche (§15) ggf. nutzt.
- [web-ui.md](web-ui.md) — UI-Konventionen für Session-Liste, Metadata-Editor, Suche.
