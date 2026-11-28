# Run-Sicht — Läufe beider Laufzeiten unter einer Oberfläche

Status: **Konzept, nichts gebaut.** v1 ist read-only (§7); das Aktions-Konzept (§5) ist festgelegt,
wird aber erst in v2 implementiert — damit v2 die v1-Datenstrukturen nicht umbaut. Die
Entscheidungen aus der Konzeptrunde stehen in §11.

Drei Quellen: Magrathea-Runs, plan-förmige ThinkProcesses (Vogon, Marvin), Compose-Runs.

## 0. Problem

Ein Workflow-Run, den der User in Cortex startet, ist danach unsichtbar. Der Start-Button zeigt eine
`workflowRunId` und sonst nichts: kein Fortschritt, kein Ergebnis, kein Weg dorthin. Der
Workflows-Tab in Insights hilft nicht — der listet **Definitionen** aus `_vance/workflows/` und deren
Runs, ein aus einem beliebigen Dokument gestarteter Lauf taucht dort nicht auf.

Dasselbe Loch gibt es bei Vogon: eine Strategie fährt Phasen ab, und wer nicht in der Session sitzt,
sieht davon nichts.

Und beide haben denselben Fehlerfall: **ein Lauf, der nicht richtig läuft.** Es gibt heute keine
Stelle, an der man ihn anhält.

## 1. Begriffe

| Begriff | Bedeutung |
|---|---|
| **Definition** | Das geschriebene Artefakt — Workflow-YAML, Vogon-Strategie. Lebt im Document-Layer, hat eine eigene Editor-Sicht. |
| **Run** | Eine laufende oder gelaufene Instanz einer Definition. Hat einen Anfang, einen Zustand, ein Ende. |

Die Sicht in diesem Dokument zeigt **Runs**, nie Definitionen. Deshalb heißt sie `runs.html` und
nicht `workflows.html`: „Workflow" ist die Definition, und sobald Vogon mit drin ist, wäre der Name
genau die Gleichsetzung, die das Verständnis kaputt macht.

## 2. Zwei Laufzeiten, ein Begriff

| Eigenschaft | Magrathea-Run | ThinkProcess-Run (Vogon, Marvin, Frankie …) |
|---|---|---|
| Identität | `workflowRunId` (32-Hex, dash-stripped) | `ThinkProcessDocument.id` (Mongo-Id) |
| Besitzer | keiner — projekt-scoped | eine **Session** |
| Persistenz | Append-only Journal (`magrathea_journal`) + `magrathea_tasks` | Mutable Document + Chat-Messages |
| Status | `RUNNING/DONE/FAILED/TERMINATED/PAUSED`, projiziert | `ThinkProcessStatus` (7) + `CloseReason` (8) |
| Fortschritt | aktueller **State** im Automaten | aktuelle **Phase** (`StrategyState.currentPhasePath`) |
| Existiert ohne Chat | ja | nein |

Sie fühlen sich gleich an, weil beide **ein Lauf mit Schritten** sind. Darunter teilen sie fast
nichts — deshalb ist die Vereinheitlichung eine Frage der Modellierung, nicht des Zusammenkopierens.

### 2.1 Nicht jede Engine ist ein Lauf

Naheliegend wäre, die Prozess-Quelle nach Engine-Namen zu filtern. Das trifft es nicht: das
Unterscheidungsmerkmal ist nicht die Engine, sondern ob es einen **inspizierbaren Plan** gibt.

- **Vogon** — Phasen. Ja.
- **Marvin** — Task-Tree. Ja.
- **Frankie** — endloser Worker ohne Plan. Nein; es gäbe keinen Fortschritt zu zeigen.
- **Arthur, Ford, Eddie** — Konversation bzw. eine Aufgabe. Nein.

Deshalb **erklärt die Engine es selbst**, über eine Default-Methode auf `ThinkEngine` — dasselbe
Muster wie das dort bereits vorhandene `default boolean allowsCrossProjectSpawn()`. Kein
Namens-Hardcode in der Sicht, keine Nutzer-Auswahl, und Frankie kann später opt-in, ohne dass
jemand die Sicht anfasst.

## 3. Die Fassade

Eine Quelle pro Laufzeit hinter **einem** Interface — dasselbe Muster wie `KindHandler`,
`VaultProvider`, `PermissionResolver`, `SearchProtocol`:

```
RunSource                       // SPI, keine Spring-Abhängigkeit → addon-implementierbar
  String sourceId()             // "workflow" | "process" | "compose"
  List<RunSummary> list(RunScope scope, RunFilter filter)
  Optional<RunDetail> get(RunId id)
  Set<RunAction> allowedActions(RunId id)
  void perform(RunId id, RunAction action, String reason)   // default: UnsupportedOperationException
```

Dazu eine `RunSourceRegistry` (sammelt die Beans wie `KindRegistry`), ein Controller
`/brain/{tenant}/runs`, clientseitig ein Store, eine Liste, eine Detail-Shell.

**Warum die Abstraktion trägt und nicht vorschnell ist:** es sind nicht zwei Quellen, sondern
mindestens vier — Magrathea, ThinkProcesses, **Damogran-Compose-Runs** (haben bereits `$run`,
Polling und einen Signals-Kanal) und was Addons künftig an Läufen mitbringen.

**Der stärkste Beleg für die gemeinsame Abstraktion:** beide warten auf **dasselbe Inbox-Item** —
Magratheas `gate_task.inboxItemId` und Vogons `pendingCheckpoint.inboxItemId`. Wenn zwei Dinge über
denselben Mechanismus blockieren, gehören sie hinter dieselbe Abstraktion.

## 4. Gemeinsames Modell

### 4.1 Adressierung

Zusammengesetzter Schlüssel, in URL wie Interface: `workflow:<runId>` / `process:<processId>`. Ohne
Präfix müsste die Sicht aus dem Id-Format raten.

### 4.2 `RunSummary` (Liste)

`runId` · `source` · `name` · `status` · `step` · `startedAt` · `updatedAt` · `startedBy` ·
`projectId` · `parentRunId`

### 4.3 Status-Vokabular

Sechs Werte, auf die beide Laufzeiten abbilden:

| Wert | Magrathea | ThinkProcess |
|---|---|---|
| `RUNNING` | `RUNNING` mit laufendem Task | `RUNNING` |
| `WAITING` | Gate offen, Timer läuft | `IDLE`, `BLOCKED`, offener Checkpoint |
| `PAUSED` | `PAUSED` (v2) | `PAUSED`, `SUSPENDED` |
| `STOPPING` | Abbruch angefordert, ein Task rechnet noch (v2, §5.4) | — |
| `DONE` | `DONE` | `CLOSED` + `DONE`/`AUTO_CLOSE` |
| `FAILED` | `FAILED` | `CLOSED` + `STALE`/`INCOMPLETE` |
| `STOPPED` | `TERMINATED` | `CLOSED` + `STOPPED`/`ABANDONED`/`USER_DELETE` |

`WAITING` fasst bewusst zusammen: für den Betrachter ist „wartet auf einen Menschen" dasselbe,
egal ob Gate oder Checkpoint.

### 4.4 `RunDetail`

Vier gemeinsame Blöcke — sie decken sich weiter, als es zunächst aussieht:

| Block | Magrathea | Vogon |
|---|---|---|
| `steps[]` | States aus dem Journal | `phaseHistory` + `currentPhasePath` |
| `variables` | `vars` (aus `storeAs`) | `flags` + `phaseArtifacts` |
| `children[]` | `subWorkflowRunId`, `subProcessId` | `workerProcessIds` |
| `waitingOn` | Gate-`inboxItemId` | `pendingCheckpoint.inboxItemId` |

Dazu `links[]` (Definition öffnen, Session öffnen) und ein **typisierter Zusatzblock**, den eine
quellenspezifische Komponente rendert. Ohne den entsteht der Kleinste-Nenner-Effekt: Magratheas
Journal-Timeline und Vogons Worker-Baum würden zu Brei. Muster wie in der Kind-Registry — der Host
verteilt, der Spezialist zeichnet.

## 5. Aktions-Konzept (spezifiziert, v2)

### 5.1 Die Verben

Drei, und alle drei betreffen die **Ausführung** — läuft es, hält es, ist es beendet. Die
Aufzeichnung bleibt in jedem Fall bestehen (§9).

| Verb | Bedeutung |
|---|---|
| `pause` | **Es wird nichts Neues begonnen.** Laufende Arbeit läuft zu Ende. |
| `resume` | Umkehrung von `pause` — **und nur davon**. |
| `stop` | `pause` **plus Abwicklung plus Endmarke.** Nicht fortsetzbar, Aufzeichnung bleibt. |

Die Trennlinie: **`pause` = „nichts Neues", `stop` = „nichts Neues *und* das Laufende aufräumen".**
Das erklärt, warum das eine billig und das andere teuer ist, und beide Laufzeiten können dieselbe
Definition erfüllen.

`resume` gilt ausdrücklich nicht für einen System-Halt: ein `SUSPENDED`-Process hängt an seiner
Session, die hebt das auf. Sonst hätte derselbe Zustand zwei Besitzer.

### 5.2 Was *keine* Verben sind

Sonst bekommt die Oberfläche Knöpfe für Zustände, die ihr nicht gehören:

- **`SUSPENDED`** — Kaskade von der Session. Anzeigen, nicht anbieten.
- **`WAITING`** — der Lauf tut genau das Richtige. Passende Aktion ist „Inbox-Item beantworten".
- **`DONE`/`FAILED`** — natürliche Enden.

### 5.3 Regeln

- **Idempotent**: `stop` auf einen gestoppten Lauf ist ein No-op, kein Fehler.
- **Kaskade**: `stop` auf einen Eltern-Lauf stoppt die Kinder (Sub-Runs, Worker).
- **Serialisiert**: über die Projekt-Lane (Magrathea) bzw. die Prozess-Lane.
- **Zustandsabhängig, nicht quellenabhängig**: `allowedActions` liefert die Menge für *diesen Lauf
  jetzt*. Die Oberfläche rendert Knöpfe aus der Menge — damit hat sie einen Fall, nicht zwei, und
  Magrathea bekommt seine Knöpfe, sobald die Implementierung sie liefert. Kein UI-Anfassen.

### 5.4 `stop` bei Magrathea — keine neuen Tasks, alles Beendbare beenden

1. Keine neuen Tasks mehr — `PENDING` des Runs entwerten.
2. **Den laufenden Task beenden**, soweit er beendbar ist (§5.5).
3. Bleibt etwas Unbeendbares, steht der Lauf auf **`STOPPING`**, bis es von selbst endet.
4. Ist nichts mehr in Arbeit → terminaler `StatusRecord(TERMINATED)`.

### 5.5 Was beendbar ist — korrigiert

Eine frühere Fassung teilte hier nach „Wartezustand vs. rechnende Arbeit": Wartezustände sofort
abräumen, rechnende auslaufen lassen. **Diese Achse ist falsch**, und der Vorfall vom 2026-08-13
(unten) hat es gezeigt: ein `agent_task`, der auf einen Subprozess wartet, ist nach dieser Einteilung
„rechnende Arbeit" — und hätte den Lauf für immer in `STOPPING` gehalten, obwohl sein Abbruch ein
einziger Aufruf ist.

Die richtige Achse ist **deterministisch beendbar vs. undurchsichtig**:

| Task wartet auf | Beenden durch | Griff vorhanden |
|---|---|---|
| Gate | Inbox-Item zurückziehen | `inboxItemId` |
| Timer | Timer löschen | `timerId` |
| Subprozess (`agent_task`) | `closeProcess(id, STOPPED)` | `subProcessId` |
| Sub-Run (`workflow_task`) | rekursiv `stop` | `subWorkflowRunId` |
| Shell / Script | `ExecManager`-Kill (existiert: `KILLED` → `timeout`) | ExecJob |

Alle vier Griffe liegen bereits am `MagratheaTaskDocument` (§6). Damit ist praktisch **alles**
beendbar; `STOPPING` bleibt der seltene Rest, nicht der Normalfall. Der Watchdog gegen ein zu lange
stehendes `STOPPING` bleibt trotzdem sinnvoll.

### 5.6 Granularität: Task-Abbruch statt Lauf-Abbruch

Beim hängenden Lauf war **nicht der Lauf kaputt, sondern ein Task**. Ihn mit `stop` zu erschlagen
umgeht die Fehlerbehandlung, die der Workflow selbst mitbringt: das Dokument sagte
`catch: { agent_error: failed }` — es wusste, was zu tun ist.

Deshalb ein Verb auf **Task-Ebene**:

**`abort task`** — beendet den laufenden Task mit einem erzwungenen Outcome (Default
`technical_error`) und lässt den Transition-Resolver normal routen. Der Lauf geht seinen eigenen
Fehlerweg und endet sauber im Graphen, statt von außen abgeschnitten zu werden.

Die Maschinerie existiert: `MagratheaTaskExecutor.publishFailure` erzeugt genau so ein
`TaskCompletedEvent` mit `technical_error`. Es fehlt nur der Aufruf von außen.

Damit hat die Steuerung zwei Ebenen mit klar verschiedener Bedeutung — *„dieser Schritt ist tot,
lauf deinen Fehlerweg"* gegen *„dieser ganze Lauf soll aufhören"*. `allowedActions` gilt entsprechend
auch pro Task, nicht nur pro Lauf.

### 5.7 Der eigentliche Fix ist kein Knopf

`timeoutSeconds` steht pro State im Dokument und wird von `GateTaskExecutor`, `ShellTaskExecutor` und
`ScriptTaskExecutor` beachtet — **nicht** von `AgentTaskExecutor` und `WorkflowTaskExecutor`, also
genau von den zwei Typen, die auf einen anderen Lauf warten und deshalb am ehesten hängen bleiben.

Im Vorfall stand `timeoutSeconds: 900` neben `catch: { agent_error: failed }`. Der Workflow hatte den
Fall vollständig vorgesehen; durchgesetzt hat ihn niemand. Hätte der Timeout gegriffen, wäre daraus
ein `timeout`-Outcome geworden, geroutet durch das bestehende `catch:` — ohne Oberfläche, ohne
Eingriff, ohne dass jemand den Lauf überhaupt sucht.

**Reihenfolge daraus:** erst den deklarierten Timeout auf den async-Pfaden durchsetzen, dann
`abort task`, dann `stop`. Manuelle Steuerung ist der Rückfallweg für das, was die Automatik nicht
fängt — nicht die erste Antwort.

## 6. Ist-Zustand (verifiziert)

| Quelle | ansehen | pause | resume | stop |
|---|---|---|---|---|
| Magrathea | ✅ `GET /workflows/runs/{runId}` | ❌ | ❌ | ❌ |
| ThinkProcess | ⚠️ DTO ohne Phasenstand | ✅ nur WS | ✅ nur WS | ✅ nur WS |
| Compose | ⚠️ nur in-memory (§6.1) | ❌ | ❌ | ✅ `cancelComposeRun` |

Belege:

- **`TERMINATED` ist deklariert, aber unerreichbar.** Nur zwei Stellen schreiben einen
  `StatusRecord` (`MagratheaWorkflowService:398` outcome-abgeleitet, `:571` `FAILED`). Nichts
  schreibt je `TERMINATED` oder `PAUSED`.
- **Die Abwicklungs-Griffe existieren schon.** `MagratheaTaskDocument` trägt `subProcessId`,
  `subWorkflowRunId`, `inboxItemId`, `timerId` — genau die vier Referenzen, die ein `stop` braucht,
  um einen laufenden Task abzuwickeln. Das Datenmodell hat den Abbruch vorgesehen, nur die Operation
  fehlt.
- **Prozess-Steuerung ist WS-only.** `PROCESS_PAUSE`/`_RESUME`/`_STOP` existieren serverseitig für
  jeden Prozess; `InsightsAdminController` ist ausdrücklich read-only. Eine session-lose Sicht hat
  heute keinen Weg dorthin.
- **Vogons Phasenstand ist nicht exponiert.** `StrategyState` (`currentPhasePath`, `phaseHistory`,
  `workerProcessIds`, `pendingCheckpoint`) liegt im Process, aber `ThinkProcessInsightsDto` hat nur
  `engineParams` — kein Feld dafür.

### 6.1 Compose-Runs sind flüchtig

`ComposeRunRegistry` ist eine `ConcurrentHashMap`: **in-memory, pod-lokal, max 128 Runs, terminale
nach 10 Minuten TTL weggekehrt.** Es gibt keine abfragbare Historie — nur einen `$run`-Marker im
jeweiligen Dokument, der als Liste nicht durchsuchbar ist.

Die `RunSource` selbst ist damit trivial (Registry umhüllen), aber was sie zeigt, ist ein
Zehn-Minuten-Fenster des eigenen Pods. Das deckt den Motivationsfall („ich habe gerade gestartet, wo
ist es") vollständig ab und taugt für nichts darüber hinaus.

**Konsequenz für v1:** mitnehmen, aber die Liste muss die Flüchtigkeit **benennen** — sonst sieht
ein verschwundener Lauf wie ein Fehler aus. Compose-Runs zu persistieren ist eine eigene
Entscheidung (§11.3), kein Nebenbei.

## 7. v1 — read-only

1. `RunSource`-SPI + Registry + `RunSummary`/`RunDetail`/`RunAction`-Typen.
2. `MagratheaRunSource` — projiziert aus dem Journal, nutzt den bestehenden Projektor.
3. `ThinkProcessRunSource` — nur Engines, die sich selbst als plan-förmig deklarieren (§2.1); das
   heißt: neue Default-Methode auf `ThinkEngine`, gesetzt bei Vogon und Marvin. Dazu muss
   **`StrategyState` ins DTO** (§6).
4. `ComposeRunSource` — umhüllt die `ComposeRunRegistry`; Flüchtigkeit sichtbar machen (§6.1).
5. `GET /brain/{tenant}/runs` (Liste, Filter: Projekt, Status, Quelle) und `GET …/runs/{runId}`.
6. `runs.html` — Liste + Detail-Shell + Zusatzblock-Komponente je Quelle.
7. Verlinkung: aus der RunId in der Cortex-Flow-Ansicht und aus Insights heraus.
   **Kein** Eintrag in `index.html`.
8. `allowedActions` ist im DTO vorhanden und überall leer.

Kein Push, kein Live-Update: Snapshot + Refresh-Knopf, wie der bestehende Workflows-Tab.

## 8. v2 — Steuerung

1. **Magrathea `stop`** nach §5.4: `PENDING` entwerten, Wartezustände sofort räumen (Inbox
   zurückziehen · Timer löschen), rechnende Tasks auslaufen lassen, dann terminaler `StatusRecord`.
   Sub-Runs kaskadierend, Parent benachrichtigen. `STOPPING`-Watchdog.
2. **Magrathea `pause`**: braucht neuen Zustand. Der Claimer scannt `magrathea_tasks` nach `PENDING`
   und sieht die Run-Status nicht — die leben nur in der Journal-Projektion. Vorschlag: neuer
   Task-Status `HELD`, Pause setzt die `PENDING`-Tasks des Runs darauf, Resume zurück. Der Claimer
   bleibt unverändert. Falte: ein Task, der *während* der Pause durch einen Abschluss neu entsteht,
   käme als `PENDING` herein — der Transition-Resolver muss den Hold kennen (er läuft ohnehin auf der
   Lane, wo die Projektion sitzt).
3. **REST für Prozess-Steuerung** — die WS-Verben brauchen ein session-loses Gegenstück.

## 9. Nicht-Ziele

- Kein Ersatz für den Insights-Workflows-Tab: der zeigt **Definitionen**, diese Sicht **Läufe**.
- Kein Chat-Ersatz. Ein Prozess-Detail verlinkt in die Session, es rendert sie nicht.
- Kein Live-Push in v1.
- Kein Eintrag in `index.html`, solange die Sicht nur über Deep-Links erreichbar ist.
- **Kein Löschen von Läufen** — weder per Knopf noch als Retention-Politik. Ein beendeter Lauf
  bleibt. Bei Magrathea ist das Journal „die authoritative Antwort auf: was hat dieser Run
  ausgeführt"; ein Löschen entfernt genau diesen Audit-Trail. Sollte die Datenmenge je zum Problem
  werden, ist das eine Aufbewahrungsfrage für den Betrieb, keine Aktion an einem einzelnen Lauf —
  und dann eine eigene Story.

## 10. Verhältnis zu `process-visibility.md` §5.1

Dort wurde am 2026-08-10 entschieden: sichtbar und steuerbar sind nur die Prozesse der **gebundenen
Session**; alles andere sei „Sache von Inspector / Admin-UI". `runs.html` **ist** diese Admin-Sicht —
kein Widerspruch, sondern der dort offen gelassene zweite Adressraum.

Die Fußangel aus §5.1 gilt hier weiter und verschärft sich: `process-list` enforced
`Resource.Session` + `READ`, `GET /process/{id}/messages` dagegen nur `Resource.Project` + `READ`.
Jede `RunSource` enforced **selbst**; die Fassade darf die Rechte-Prüfungen nicht zusammenziehen,
sonst verschiebt sich eine Grenze unbemerkt. Konkret: Magrathea prüft heute `Project WRITE` beim
Start und `Project READ` beim Lesen, die Prozess-Insights `Action.ADMIN` auf der Process-Resource.

## 11. Entscheidungen (2026-08-13)

1. **Kein Löschen** — die Verben beschränken sich auf `pause`/`resume`/`stop`; die Aufzeichnung
   bleibt immer (§9).
2. **Plan-Förmigkeit statt Engine-Filter** — Vogon und Marvin ja, Frankie nein; die Engine erklärt es
   selbst (§2.1).
3. **`stop` = keine neuen Tasks + Wartezustände räumen**, mit `STOPPING` als Übergang (§5.4).
4. **Compose-Runs ab v1 dabei**, mit ausgewiesener Flüchtigkeit (§6.1).

## 12. Stillstand — warum Stop nicht die Antwort ist (2026-08-13)

Aus dem ersten echten Gebrauch: zwei Läufe hingen dauerhaft, der Stop-Knopf hat sie beendet, und
genau das war das Problem. „Es kann immer wieder einen Workflow geben, der wegen eines technischen
Defekts nicht richtig weitergeht" — wenn der einzige Ausweg ein Mensch ist, der die Run-Liste öffnet
und aufräumt, ist die Laufzeit nicht robust, sondern hat nur eine Beerdigungsfunktion.

Der Fehler in der bisherigen Konstruktion war ein Kategorienfehler: **jedes vorhandene Netz
beantwortete einen benannten Fehler.** Der Reclaim-Scanner beantwortet „der Pod ist tot", der
Subprocess-Reconciler „das Event ist verloren", die `timeoutSeconds:`-Frist „das Ding kam nicht
zurück". Das deckt die Fehler ab, die man schon gesehen hat — die Menge der Fehler, die man sehen
kann, ist aber nicht endlich.

Dazu kam eine Schranke, die genau falsch herum hing: `bounds.maxWallclockSeconds` ist gegen zu lange
Läufe gebaut, wurde aber nur in `handleCompletion` ausgewertet. Ein Lauf, in dem nichts fertig wird,
prüft seine Wallclock-Grenze nie. Die einzige Schranke gegen ewige Läufe war für ewige Läufe
unerreichbar.

Gebaut (siehe `specification/public/workflows.md` §12a):

1. **Default-Deadline pro Typ** in `MagratheaTimeoutScheduler` — ein fehlendes `timeoutSeconds:` ist
   keine fehlende Frist mehr, sondern die konfigurierte. Getrennt nach wartender Partei (Agent 2h,
   Gate 7d, Sub-Run 24h), weil sich die legitimen Wartezeiten um Größenordnungen unterscheiden.
   Erholbar über `on:`/`catch:` — der Workflow darf reagieren. Ein deklariertes `0` bleibt der
   Opt-out.
2. **`MagratheaWatchdogScanner`** — Task länger als `stall-ceiling` (14d) nicht-terminal ⇒ Run
   `FAILED` mit voller Abwicklung. Ursachen-blind mit Absicht: er fragt nur *wie lange schon*.
   `HELD` ausgenommen (pausiert ist Absicht). **Master-only**, im Gegensatz zu seinen Nachbarn im
   Package: Claimer und Reclaim-Scanner dürfen pod-lokal laufen, weil jeder ihrer Schritte ein CAS
   ist; die Abwicklung hier ist eine Kette von Seiteneffekten ohne Compare-and-Set und würde von
   zwei Pods doppelt ausgeführt. Kein Projekt-Home-Pod — Magrathea hat keine Pod-Affinität pro
   Projekt, die müsste man erst erfinden.
3. **`errorMessage` in der Detailsicht** — Stop, Frist und Watchdog sahen bis dahin identisch aus.

`stopRun` und der Watchdog teilen sich jetzt `endRun(…, terminalStatus, reason)`; der Unterschied ist
`TERMINATED` gegen `FAILED`, und der ist bedeutungstragend: eine Entscheidung gegen einen Defekt.

Nebenbefund: die Stop-Log-Zeile meldete `0 held, in-flight work remaining: false` und verschwieg,
dass sie einen Agenten geschlossen hatte — sie las sich wie „nichts passiert". Zählt jetzt beides.

### Bleibt offen

1. **Compose-Runs persistieren?** Ohne das bleibt die Quelle ein Zehn-Minuten-Fenster des eigenen
   Pods. Erst zu entscheiden, wenn sich zeigt, ob jemand ältere Compose-Läufe sucht.
2. **`STOPPING`-Watchdog-Frist** — ab wann gilt ein *rechnender* Task als hängend? §12 löst den
   stehenden Fall; ein `shell_task`, der nicht zurückkommt, hält den Stop weiter auf.
3. **Marvins Zusatzblock** — der Task-Tree hat mit `MarvinTreeItem.vue` bereits eine Darstellung in
   Insights; wiederverwenden oder eigene Sicht?
4. **Stillstand sichtbar machen, bevor er terminal ist.** Der Watchdog räumt nach 14 Tagen auf; die
   Liste sollte einen Lauf schon nach Stunden ohne Fortschritt als solchen ausweisen, statt ihn
   unverändert `RUNNING` zu zeigen.
5. **Der Abwickel-Pfad ist cross-pod nur weich geschützt.** `endRun` läuft auf der `ProjectLane` des
   *ausführenden* Pods, während der betroffene Task auf einem anderen Pod geclaimt sein kann — die
   Lane serialisiert pod-lokal. Das gilt für `stopRun` aus der Run-Sicht genauso und ist keine neue
   Eigenschaft des Watchdogs; die tatsächlichen Wächter sind der CAS auf der Task-Zeile und
   `appendIfAbsent` im Journal. Sauber wäre ein Claim auf den Run, bevor abgewickelt wird.
