# Wakeup & Long-Running Exec — Timer-Primitive + Push-Completion + Heartbeat-Pattern

> **Status:** Phase 1–4 implementiert (2026-05-13). E2E-Probe in
> `qa/ai-test/.../WakeupAndExecPushE2ETest` (kein API-Key nötig).
> Phase 5 (Foot-seitige Spiegelung) ist nicht im aktuellen Scope.
>
> Implementation-Plan für einen Engine-/Tool-Layer-Primitive „Delayed Event
> Delivery" in eine Process-Inbox, und die darauf aufbauende Erweiterung der
> existierenden Exec-Tools um (a) Push-Completion statt Polling und (b)
> Heartbeat-Watchdog für Long-Running Jobs.
>
> Layer: `vance-brain` — `WakeupRegistry` (neu), `ExecManager` (existiert),
> `ProcessEventService` (existiert), Tool-Surface.
>
> Hervorgegangen aus einer Diskussion zu „LLM-Wakeup-Reminder" + „EXEC_TIMEOUT
> mit Buffer". Eng verwandt mit, aber **nicht** Teil von:
> `planning/archive/central-execution-registry.md` (die löst Cross-Pod-Sicht auf
> laufende Jobs, dieser Plan löst Zeit-getriggerte Events und
> Async-Completion).

## 1. Ziel

Zwei eng verwandte Use-Cases bedienen, mit **einem** Delivery-Primitive
darunter:

**Use Case A — Timer-Wakeup.** Modell sagt „weck mich in N Sekunden mit
diesem Payload" und kommt mit dem Payload in einem späteren Lane-Turn zurück.
Analogon: Claude Codes `ScheduleWakeup`. Beispiele: „in 10 min Build-Status
prüfen", „in 5 min die Slack-Antwort des Users prüfen", „in 1 min die nächste
Iteration starten, falls Inbox leer".

**Use Case B — Long-Running Exec mit Lease/Heartbeat.** Modell startet eine
mehrstündige Berechnung, schaut periodisch nach, verlängert die Lease wenn
sie weiterlaufen soll. Wenn das Modell „schläft" oder den Heartbeat
vergisst, läuft die Lease ab und der Job wird sauber gekillt.

Gemeinsames Primitive: **Delayed Event Delivery** — ein `ProcessEvent` an
einen Ziel-Process in T Sekunden in die Inbox legen, mit Cancel-Möglichkeit.
Push, nicht Pull. Persistiert in der Process-Inbox (`pendingMessages`), der
existierende `drainPending`-Mechanismus + Lane-Wakeup macht den Rest.

**Was wir NICHT bauen:**

- Keinen Persistenz-Layer für Timer (in-memory pro Pod, akzeptierter
  Datenverlust bei Pod-Shutdown — siehe §7).
- Keinen Cron-Scheduler („jeden Tag um 09:00"). Das ist ein anderes Problem
  und gehört in ein eigenes Plan-Dokument, wenn überhaupt.
- Keinen Cross-Pod-Mechanismus. Wenn der Process auf einen anderen Pod
  umzieht, verfallen seine Timer. Akzeptiert.
- Keine zweite Exec-Engine parallel zum existierenden `ExecManager`. Wir
  erweitern, nicht ersetzen.

## 2. Vergleich zu Claude Code

| Aspekt | Claude Code | Vance |
|---|---|---|
| Timer-Primitive | `ScheduleWakeup(delaySeconds, prompt, reason)` — Harness setzt Timer, Prompt wird in T Sekunden als User-Message injiziert | `wakeup_in(seconds, payload)` — `WakeupRegistry` setzt Timer, `ProcessEvent(SCHEDULED_WAKEUP, payload)` landet in Process-Inbox, Lane drained beim nächsten Turn |
| Dynamic-Pacing | Sentinel-String `<<autonomous-loop-dynamic>>` für Self-Pacing | nicht in v1 — der Use-Case („autonom loopen") läuft bei uns über Eddie's existing Worker-Loop, nicht über Wakeup |
| Long-Running Tools | `TaskCreate(prompt, run_in_background=true)` → `TaskGet/Output/Stop`, persistiert in `~/.claude/tasks/<uuid>/` | bestehend: `exec_run` (blockt bis Polling-Timeout, dann jobId), `exec_status`/`exec_tail`/`exec_kill`. Neu: `exec_check` mit Force-Decision, Push-Completion via `EXEC_FINISHED`-Event, optional Lease |
| Heartbeat-Pattern | nicht explizit modelliert | erstklassig — `wakeup_in` + `exec_check` als Tool-Kombination, mit dokumentierter Konvention |
| Persistenz | Disk pro Session | in-memory pro Pod, Process-Inbox in Mongo (für gelieferte Events) |

**Strukturelle Anpassungen für Vance:** Wir liefern in die existierende
**Process-Inbox** (`pendingMessages` am `ThinkProcessDocument`), nicht in
einen neuen Side-Channel. Das hält die Engine-Semantik (jeder Lane-Turn
beginnt mit `drainPending`) konsistent — Wakeup, Sibling-Event, User-Input,
Tool-Result sind aus Engine-Sicht alle dieselbe Art von Inbound.

## 3. Architektur

### 3.1 WakeupRegistry (neu)

Spring-Bean in `vance-brain`, ein Stück pro Pod.

```java
package de.mhus.vance.brain.wakeup;

@Service
public class WakeupRegistry {

    // Map<ProcessId, Map<CorrelationId, ScheduledFuture<?>>>
    private final Map<String, Map<String, ScheduledFuture<?>>> futures = ...;
    private final ScheduledExecutorService scheduler = ...;

    public String schedule(String processId, Duration delay, JsonNode payload, String label);
    public boolean cancel(String processId, String correlationId);
    public void cancelAll(String processId);                  // bei Process-Stop
    public List<WakeupSummary> list(String processId);        // für Debugging / Tools
}
```

Fire-Callback ruft `processEventService.enqueue(processId, ProcessEvent.scheduledWakeup(correlationId, label, payload))`, was atomar `pendingMessages` am ThinkProcessDocument anhängt und die Lane weckt.

Pool-Sizing: ein `ScheduledThreadPoolExecutor` mit moderater Core-Size (z.B. 8), nicht pro Process, weil Wakeups selten und kurzlebig sind.

### 3.2 ProcessEvent-Erweiterung (existierend)

Neue Event-Typen im bestehenden `ProcessEvent`-Enum:

- `SCHEDULED_WAKEUP` — Payload `{ correlationId, label, userPayload }`
- `EXEC_FINISHED` — Payload `{ jobId, exitCode, outputSummary, deadlineMissed }`
- `EXEC_TIMEOUT` — Payload `{ jobId, killedAfterSeconds }` (separater Event vom natürlichen Finish, weil das Modell unterscheiden muss „selbst beendet" vs. „von uns gekillt")

### 3.3 ExecManager-Erweiterung

`ExecManager` bekommt zwei neue Concerns:

1. **Push-Completion-Listener:** wenn ein Job natürlich fertig wird, statt nur intern den Status zu setzen und auf das Polling zu warten, postet er `ProcessEvent(EXEC_FINISHED, jobId, ...)` an den Owner-Process. Bestehender Polling-Pfad (`exec_status`) bleibt funktional — das ist additiv, nicht ersetzend. Vorteil: das Modell bekommt das Result auch ohne Polling-Tool-Call.
2. **Lease/Deadline:** Job-Record bekommt ein optionales `deadline: Instant`. Ein Watchdog im ExecManager checkt periodisch (z.B. jede Sekunde) `deadline < now() && status=running` und killt. Beim Kill durch Watchdog kommt `EXEC_TIMEOUT` statt `EXEC_FINISHED` raus. Lease lässt sich von außen verlängern via `extendDeadline(jobId, newDeadline)`, atomar per Mongo-CAS (oder in-memory mit Lock — Job-State ist eh Process-affin).

## 4. Tool-Surface

### 4.1 Wakeup-Tools (neu)

```
wakeup_in(seconds: int, label: string, payload?: object) → { correlationId }
```

Plant eine Self-Wakeup für den aufrufenden Process. `label` ist ein
Klartext-Hinweis für Logs/UI („check long-build #execId"), `payload` ist
free-form JSON für strukturierte Folge-Aktionen. Beim Fire landet
`ProcessEvent(SCHEDULED_WAKEUP, { correlationId, label, payload })` in der
Inbox.

```
wakeup_cancel(correlationId: string) → { cancelled: bool }
```

Storniert eine geplante Wakeup. Idempotent, schon-gefeuerte
correlationIds geben `cancelled: false` zurück.

```
wakeup_list() → [ { correlationId, label, fireAt } ]
```

Optional, primär für Debugging und für das Modell, das nachfragen will „was
habe ich noch laufen". v1 kann das auch nur in Logs ausgeben, je nach
Schmerzgrad.

### 4.2 Exec-Tools — neu und geändert

**`exec_check` (neu) — Force-Decision-Check:**

```
exec_check(jobId: string, ifRunning: "extend" | "kill" | "wait", extendSeconds?: int)
   → { status: "finished", exitCode, outputTail }
   → { status: "running",  newDeadline }         # bei ifRunning=extend
   → { status: "killed" }                        # bei ifRunning=kill
   → { status: "running",  deadline }            # bei ifRunning=wait (kein Side-Effect)
```

Pflichtfeld `ifRunning` zwingt das Modell zur Entscheidung **beim Check**.
`wait` ist explizit erlaubt für „ich gucke nur, lasse aber so", aber das
Modell muss bewusst dieses Token wählen — kein impliziter Default. Bei
`extend` ist `extendSeconds` Pflicht.

Co-existiert mit `exec_status`, das bleibt als passiver Read-Only-Check für
Tools, die Force-Decision nicht brauchen (z.B. UI, oder Hooks).

**`exec_run` (existiert) — bekommt optionalen `deadline`-Parameter:**

```
exec_run(cmd, ..., deadlineSeconds?: int) → existing return shape
```

Wenn `deadlineSeconds` gesetzt: ExecManager setzt Job-Deadline auf
`now+deadlineSeconds`. Ohne den Parameter: kein Watchdog, klassisches
Verhalten. **Wichtig:** `deadlineSeconds` ist nicht das `exec_run`-Block-Timeout
(das ist die Wartezeit, bis `jobId` zurückgegeben wird) — es ist das
Hard-Kill-Limit für den Subprocess. Tool-Doc muss das klar trennen.

**`exec_kill` (existiert) — unverändert.**

### 4.3 Was im Tool-Inventar dazu kommt vs. bleibt

| Tool | Status | Zweck |
|---|---|---|
| `exec_run` | erweitert um `deadlineSeconds` | Synchron + Polling-Fallback, jetzt mit optionalem Watchdog |
| `exec_status` | unverändert | Passives Polling, bleibt |
| `exec_tail` | unverändert | Output-Snippet |
| `exec_kill` | unverändert | Explizites Kill |
| `exec_check` | **neu** | Force-Decision-Watchdog-Check |
| `wakeup_in` | **neu** | Self-Wakeup-Timer |
| `wakeup_cancel` | **neu** | Timer stornieren |
| `wakeup_list` | **neu, optional** | Übersicht laufender Timer |

## 5. Heartbeat-Pattern (Verwendungsbeispiel)

Modell-Pseudo-Code für einen 3-Tage-Job (z.B. „berechne 100M Primzahlen"):

```python
# Start: 30min Lease, sofortiger Return mit jobId
exec_run(cmd="./compute_primes 1e8", deadlineSeconds=1800)
# → { jobId: "j-abc", status: "running" }

# Plan den ersten Heartbeat in 10 min
wakeup_in(600, label="check j-abc", payload={"jobId": "j-abc"})
# → { correlationId: "w-1" }

# Lane-Turn endet, Engine wartet auf neue Events.

# 10min später: SCHEDULED_WAKEUP landet in Inbox, Lane-Turn startet
# Modell sieht den Event und entscheidet:
exec_check(jobId="j-abc", ifRunning="extend", extendSeconds=1800)
# → { status: "running", newDeadline: "..." }

# Nächster Heartbeat
wakeup_in(600, label="check j-abc", payload={"jobId": "j-abc"})

# ... das wiederholt sich bis ...

# (a) Job natürlich fertig: ExecManager pushed EXEC_FINISHED in die Inbox,
#     Modell sieht es im nächsten Turn (kann mit dem Heartbeat-Wakeup
#     zusammenfallen oder davor), verarbeitet Output, cancelt offene
#     Wakeups via wakeup_cancel.
#
# (b) Modell entscheidet zu killen: exec_check(..., ifRunning="kill")
#     → status: killed, fertig.
#
# (c) Modell vergisst Heartbeat (LLM-Glitch, Bug, Crash):
#     Lease läuft in spätestens 30min ab. ExecManager-Watchdog killt
#     den Job, postet EXEC_TIMEOUT. Modell (oder Eskalation) sieht es
#     beim nächsten Turn.
```

**Konventionen (in Tool-Docs nennen, nicht erzwingen):**

- `wakeupInterval ≤ deadlineSeconds / 2` — sonst rennt der Timeout dem
  Heartbeat davon.
- Bei Push-Completion (`EXEC_FINISHED`) kommt der Event **vor** dem nächsten
  Heartbeat-Wakeup — das Modell sollte daher beim Verarbeiten von
  `EXEC_FINISHED` offene Wakeups dieses Jobs canceln.
- Modell soll im Heartbeat **eine Entscheidung treffen** (extend/kill),
  nicht passiv `wait` wählen — sonst läuft das `deadline` einfach durch und
  der Job wird gekillt. `wait` ist nur für „ich gucke aus anderem Grund,
  mein Heartbeat-Pattern läuft separat".

## 6. Lifecycle-Matrix

| Trigger | Wakeup-Timer | Exec-Job |
|---|---|---|
| Session/Process `paused` | **läuft weiter** (Wallclock-Semantik), Event landet beim Resume in der Inbox | Subprocess läuft weiter, Lease läuft weiter — Pause bedeutet „kein Lane-Turn", nicht „kein Subprocess" |
| Session/Process `done` oder `stopped` | gecanceled (`cancelAll(processId)`) | offene Jobs gekillt (existing behavior) |
| Process `stale` (Pod-Wechsel ohne Cleanup) | weg (war in-memory) | offene Jobs auf altem Pod werden vom OS gekillt wenn der Pod stirbt; auf neuem Pod kein Re-Spawn |
| Pod-Shutdown (graceful) | `@PreDestroy` → `scheduler.shutdownNow()`, alle Timer weg | offene Jobs werden vom ExecManager im Shutdown-Hook beendet |
| Pod-Shutdown (crash) | weg | Subprocesses verwaisen, OS killt sie mit dem Pod-Container |
| Process zieht auf anderen Pod (User-Projekt-Reconnect) | weg | nicht migrierbar — der Subprocess lebte auf dem alten Pod |

**Konsequenz für die Tool-Doc:** Wakeup und Exec-Lease sind **best-effort
Pod-lokal**. Garantien gelten nur für die Lebenszeit des Pods. Das ist
explizit dokumentiert, sodass das Modell sich nicht darauf verlässt, dass
ein 24h-Wakeup wirklich nach 24h kommt — bei Deploy in der Zwischenzeit ist
er weg. Realistisch sind Wakeups im Minuten- bis wenige-Stunden-Bereich.

## 7. Pod-Shutdown / Persistenz-Erwägung

Wir persistieren Timer **nicht**. Begründung im Wegwerf-Set:

- Exec-Jobs hängen ohnehin am Pod (Subprocess läuft dort). Pod-Shutdown
  killt den Job, da kann der Timer auch sterben. Persistenter Timer ohne
  persistenten Subprocess wäre eine Inkonsistenz.
- Long-Wakeups (Stunden, Tage) sind nicht der LLM-Hauptanwendungsfall —
  das sind eher User-Reminder, und die gehören in die Inbox/Notifications,
  nicht in Wakeup.
- Komplexität: Polling-Loop, Leader-Election (welcher Pod feuert?),
  Doppelt-Feuern verhindern, Migration auf neue Pods. All das für einen
  Edge-Case.

Wenn sich später zeigt, dass „Wakeup überlebt Pod-Restart" oft genug
gebraucht wird, kann eine **persistente Tier** als Phase 2 nachgezogen
werden: Mongo-Collection `delayed_events`, beim Boot lädt der Pod alle
nicht-stornierten Events neu in den `WakeupRegistry`. Vorerst NICHT im
Scope.

## 8. Race-Conditions

**Timeout-Fire vs. `exec_check ifRunning=extend`:** atomares Update auf den
Job-Record. Pseudo-Code im ExecManager:

```java
synchronized(jobLock) {
    if (job.status != RUNNING) return AlreadyTerminated;
    if (job.deadline != null && job.deadline.isBefore(now)) {
        // Watchdog hat gewonnen
        killSubprocess(job);
        job.status = KILLED;
        postEvent(EXEC_TIMEOUT, ...);
        return AlreadyTerminated;
    }
    job.deadline = newDeadline;
    return Extended(newDeadline);
}
```

Da Jobs Pod-affin sind und der ExecManager auf demselben Pod läuft wie der
Watchdog, reicht ein lokales `synchronized`. Kein Cross-Pod-Locking nötig.

**Push-Completion vs. Polling-`exec_status`:** beide lesen denselben
Job-Record. `EXEC_FINISHED`-Event ist **idempotent** in der Inbox-Sicht —
wenn das Modell ihn nicht sieht (z.B. weil es gerade `exec_status` aufruft
und das Result schon hat), schadet das nichts. Engine-seitig dedupliziert
der Drain den Event nicht — das Modell wird ggf. „erfährt zwei Mal vom
selben Finish". Das ist akzeptabel (und passiert auch jetzt schon bei
Sibling-Events).

**Wakeup-Cancel vs. Wakeup-Fire:** Race zwischen `wakeup_cancel` und dem
Scheduler-Thread, der gerade feuert. Resultat: entweder Event landet in der
Inbox (Cancel kam zu spät, `cancelled: false`) oder Event wird unterdrückt
(Cancel gewinnt, `cancelled: true`). Beide Outcomes sind valide, der Caller
sieht den Return-Wert.

## 9. Implementierungsphasen

**Phase 1 — Wakeup-Primitive (1-2 Tage):**

1. `WakeupRegistry` Service mit `ScheduledExecutorService`,
   `schedule/cancel/cancelAll/list`.
2. `ProcessEvent.SCHEDULED_WAKEUP` als neuer Typ.
3. Tools `wakeup_in`, `wakeup_cancel`. Optional `wakeup_list`.
4. Hook in `ProcessLifecycleService` (oder Äquivalent): bei
   Process-Terminierung `wakeupRegistry.cancelAll(processId)`.
5. Spring `@PreDestroy` Hook auf `WakeupRegistry` für graceful shutdown.

**Phase 2 — Push-Completion für ExecManager (1-2 Tage):**

1. `ExecManager` postet `ProcessEvent.EXEC_FINISHED` an den Owner-Process,
   wenn ein Job natürlich beendet (Exit-Code, Output-Tail). Existierende
   Polling-Pfade bleiben funktional.
2. Decision: bekommt **jeder** `exec_run`-Call diesen Push automatisch, oder
   nur wenn `pushOnFinish: true` gesetzt? — Vorschlag: **immer**, ist
   konsistenter und das Modell kann den Event ignorieren wenn es vorher
   gepollt hat.

**Phase 3 — Lease & Watchdog (2-3 Tage):**

1. `Deadline`-Feld auf Job-Record.
2. Watchdog (sekündlich oder via `ScheduledExecutorService`) → killt
   abgelaufene Jobs, postet `EXEC_TIMEOUT`.
3. `exec_run` bekommt `deadlineSeconds`-Parameter.
4. `exec_check` Tool mit `ifRunning`-Force-Decision-Schema.
5. `ExecManager.extendDeadline(jobId, ...)` API für `exec_check`.

**Phase 4 — Tool-Doc + Tutorial-Recipe (1 Tag):**

1. Heartbeat-Pattern als Beispiel in den Tool-Descriptions referenzieren.
2. Optional: ein `long-running`-Recipe mit Prompt-Prefix, der das Pattern
   in den System-Prompt einbaut („für Jobs > 5 min nutze diese
   Schritte: ..."). Nicht Pflicht — das Modell soll es aus den
   Tool-Beschreibungen ableiten können.

## 10. Tests

- `WakeupRegistryTest` (Unit): schedule + fire, cancel before fire, cancel
  after fire, cancelAll, mehrere parallele Wakeups pro Process.
  Mockt `ProcessEventService`, prüft Call-Reihenfolge und Argumente.
  Verwendet `awaitility` oder kleine `Thread.sleep`-Toleranzen — die
  Wakeup-Granularität ist Sub-Sekunde, kein Stress.
- `ExecManagerWatchdogTest` (Unit): Job mit Deadline, Watchdog killt nach
  Ablauf, postet `EXEC_TIMEOUT`. Race-Test: `extendDeadline` während
  Watchdog gerade prüft — atomar genau eines von beiden gewinnt.
- `ExecCheckToolTest` (Unit): jeder `ifRunning`-Pfad, plus Verhalten bei
  bereits beendetem Job.
- Integrations-Test (`qa/ai-test`, opt-in): Recipe mit Heartbeat-Pattern,
  echter Subprocess (`sleep 30`), Modell führt zwei Heartbeat-Iterationen
  durch, dann `kill`. Asserted: `EXEC_FINISHED` kommt nicht (gekillt),
  `EXEC_TIMEOUT` kommt auch nicht (im Limit). Pendant für Timeout-Fall
  mit zu kurzem Deadline.

## 11. Entschiedene Fragen (Implementierungs-Anker)

1. **`wakeup_list` in v1 — verschoben.** `WakeupRegistry.list(processId)`
   existiert intern (für Debugging / Logs), aber das Tool wurde
   weggelassen. Begründung: das Modell rekonstruiert den State aus den
   `correlationId`-Returns; wenn das in der Praxis nicht reicht,
   trivial nachzuziehen.
2. **`exec_check` als neues Tool, nicht Pflicht-Parameter auf
   `exec_status`.** `exec_status` ist und bleibt passiv-read (auch für
   die Web-UI / Audit-Konsumenten); Force-Decision ist semantisch eine
   andere Operation. Klare Trennung der Tool-Surface gewinnt gegen
   Tool-Anzahl-Minimierung. Tool-Docs verlinken einander.
3. **`deadlineSeconds` Name beibehalten**, nicht `killAfterSeconds`.
   Konsistent zur etablierten Domain (`timeoutSeconds` in Tool-Sprache,
   `deadline` als Job-Field-Name). Die Trennung von `waitMs` ist im
   Schema-Doc nochmal explizit beschrieben.
4. **Foot-seitige `client_exec_*` Tools — aufgeschoben.** Foot ist
   Single-User, Sessions sind kurz, Long-Running läuft eh über
   Brain-Exec. Wenn Bedarf entsteht, lässt sich dasselbe Pattern
   anwenden (Foot-seitiger Watchdog + `EXEC_FINISHED`-Frame via
   bestehende `EXEC_EVENT`-Pipe).
5. **Self-Wakeup-only**, kein Cross-Process-Wakeup. Wakeups sind
   strikt an den aufrufenden Process gebunden (`ctx.processId()`).
   Sibling-/Parent-Steuerung läuft über die bestehenden
   `ParentNotificationListener`- und `process_steer`-Pfade.
6. **Watchdog pro Job statt globalem Scanner.** Pro-Job-`ScheduledFuture`
   im `ExecManager.watchdog`-Executor (ein Daemon-Thread). Cancel +
   Reschedule bei `extendDeadline` — atomar via Map-`put`/`cancel`.
   Re-Check der `job.deadline()` im Fire-Callback fängt den Edge-Case
   ab, wenn `extendDeadline` während des Schedule-vs-Fire-Fensters
   feuerte.
7. **Push erfolgt bei JEDEM terminalem Status**, nicht nur natural
   completion. Modell sieht `status` und differenziert selbst —
   konsistenter als Sonder-Logik für „selbst gekillt".

## 12. Realisierte Komponenten

```
vance-api:
  ProcessEventType {                         (3 neue Werte)
    + SCHEDULED_WAKEUP
    + EXEC_FINISHED
    + EXEC_TIMEOUT
  }

vance-brain.wakeup:
  WakeupRegistry           (Spring @Service, in-memory, daemon scheduler)
  WakeupLifecycleListener  (cancelAll on CLOSED via @EventListener)
  WakeupHandle             (record for list())

vance-brain.tools.wakeup:
  WakeupInTool             ("wakeup_in", primary, executive)
  WakeupCancelTool         ("wakeup_cancel", primary, executive)

vance-brain.tools.exec  (erweitert):
  ExecJob:
    + ownerProcessId       (final, optional)
    + deadline             (volatile, nullable)
    + killedByWatchdog     (volatile flag)
    + attemptWatchdogKill  (synchronized CAS)
    + extendDeadline       (synchronized CAS)
  ExecManager:
    + 5-arg submit(owner)  + 6-arg submit(owner, deadline)
    + extendDeadline       (public API for exec_check)
    + watchdog scheduler   (per-job ScheduledFuture)
    + pushCompletionIfTracked  (EXEC_FINISHED vs EXEC_TIMEOUT)
  ExecRunTool:
    + deadlineSeconds      (optional param)
  ExecCheckTool            (NEU — force-decision: extend|kill|wait)
```

## 13. Test-Inventar

```
vance-brain.wakeup:
  WakeupRegistryTest                  11 unit tests
vance-brain.tools.exec:
  ExecManagerPushCompletionTest        3 tests (real subprocess)
  ExecManagerWatchdogTest              5 tests (real subprocess)
  ExecCheckToolTest                    9 unit tests (mocked manager)
qa/ai-test:
  WakeupAndExecPushE2ETest             1 method covers all 5 scenarios
                                       (no API key — chat lane suspended)
```
