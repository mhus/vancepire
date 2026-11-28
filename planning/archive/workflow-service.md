# Magrathea — Workflow Service (Projekt-Scoped Event-Driven Automation)

> **Magrathea** ist der Workflow-Service von Vance: kein Engine, sondern eine
> Schicht *über* den Engines. Er spawnt Jeltz/Ford/Marvin/Vogon/Script als
> Sub-Tasks, evaluiert Bedingungen auf strukturierten Outputs, und
> persistiert seine Läufe als append-only Journal.
>
> **Naming:** Magrathea war im Adams-Universum der größte je gebaute Computer
> — aus Staub-Partikeln, jeder ein eigener Sub-Computer, die zusammen eine
> verteilte Rechenmaschine ergaben. Genau die Metapher: ein Workflow ist
> ein Komposit aus vielen kleinen Sub-Computern (Engines, Skripten, Tools),
> die zusammen eine längere Aufgabe abarbeiten. Computer, kein Schiff,
> keine Person.
>
> Layer: `vance-brain/magrathea/` — neue Pakete (`de.mhus.vance.brain.magrathea.*`).
> Berührt: `DocumentService` (YAML-Resolver), `ThinkProcessService`
> (Sub-Spawn), `InboxItemService` (Gates), `LaneScheduler`
> (Pod-Lane-Serialisierung).
>
> Vorbild für Datenmodell: Nimbus `WorkflowService` (Journal-based,
> Job-Queue-pattern). Vorbild für State-Machine-Sprache: GitHub Actions +
> BPMN-2.0 (states + transitions + gates). Vorbild für Snapshot-Semantik:
> Vogon §3.1 (Frozen-Plan beim Spawn).

## Naming-Konvention — User vs. Intern

| Schicht | Begriff |
|---|---|
| User-facing (YAML, Tool, REST/WS, UI, Inbox-Payload) | **Workflow** (`workflows/<name>.yaml`, `workflow_start`, `/projects/{p}/workflows/{name}/start`, `payload.kind = "workflow.gate"`, `originKind: WORKFLOW_RUN`) |
| Java-Identifier (Klassen, Pakete, Mongo-Collections) | **Magrathea*** (`MagratheaWorkflowService`, `MagratheaProcess`, `MagratheaTask`, `magrathea_journal`, …) |

Der **MagratheaProcess** ist eine laufende Workflow-Instanz — also was die
User-Sicht „Workflow-Run" nennt. „Process" ist die Java-Domain-Bezeichnung
und ist bewusst **nicht** identisch mit `ThinkProcess` (siehe §9, harte
Trennung). Die Pakete und Klassennamen unter `de.mhus.vance.brain.magrathea`
machen das ohne weitere Disambiguierung klar.

Das **MagratheaWorkflow** ist die YAML-Definition (data class, ggf. zusätzlich
ein `MagratheaWorkflow`-Interface falls Java-Bean-Workflows analog Nimbus'
`MethodBasedWorkflow` später benötigt werden — v1 nur YAML).

Felder, die durch die API laufen (REST-JSON, WS-Frames), behalten die
User-Begriffe: `workflowRunId`, `workflowName`, `workflowState` — sie sind
das, was Web-Clients und externe Systeme sehen.

## 1. Ziel

Pro Projekt YAML-definierte Workflows ablegen, die durch Events (manuell,
Tool-Aufruf, später Scheduler/Hooks/Webhooks) gestartet werden,
projekt-lokal ausgeführt werden, und über Stunden bis Wochen persistent
laufen können — mit menschlichen Gates über Inbox, Timern, strukturierten
LLM-Tasks und expliziten Exception-Branches.

**Use Cases:**

- **PR-Review-Workflow** — `pr.opened` triggert: Plan → Tests → Review →
  Human-Approval → Merge. Mit Retry bei flaky Tests und Eskalation an
  Maintainer bei wiederholtem Fail.
- **Compliance-Check-Workflow** — täglich um 06:00: alle neuen Documents im
  Project scannen, jeden mit einem Decider-LLM prüfen, Treffer in Inbox.
- **Onboarding-Workflow** — User wird angelegt: Welcome-Email, 3 Tage warten,
  Feedback-Inbox-Item, 7 Tage warten, Reminder.
- **Multi-Stage-Research-Workflow** — Sammelphase (4h Timer für Web-Suchen),
  dann Aggregation, dann Lektorat-Loop bis Score ≥ 0.8 oder maxIterations.

**Was Workflows NICHT sind:**

- Keine User-Session-Orchestrierung (das macht Arthur).
- Kein Multi-Phasen-Plan, den ein User in der Session anstößt (das macht
  Vogon — Vogon-Process überlebt die Session, aber sein Trigger ist
  immer ein User-Steer in einer Session).
- Kein Task-Tree mit dynamischer Decomposition (das macht Marvin).
- Keine Recipe-Synthesis (das macht Slartibartfast).

## 2. Abgrenzung zu existierenden Engines

| Aspekt | Vogon | Slart | Marvin | **Workflow** |
|---|---|---|---|---|
| Scope | Session-bound | Single-shot | Single-shot Task-Tree | **Projekt-scoped, session-unabhängig** |
| Trigger | Arthur spawnt aus Session | Spawn aus Session/Tool | Spawn aus Session/Tool | **Tool + REST + Scheduler + Hooks + Events** |
| Lebensdauer | Minuten–Stunden | 30–90s | Minuten–Stunden | **Sekunden–Wochen mit Timern** |
| State | mutable `strategyState` | mutable `architectState` | mutable `taskTree` | **append-only Journal** |
| Restart-Verhalten | Snapshot YAML, State-Replay | replay phases | TaskTree-Restore | **Full Journal-Replay** |
| Pod-Affinität | Session/Projekt-Lane | Session/Projekt-Lane | Session/Projekt-Lane | **Projekt-Lane, ohne Session** |
| User-Wait | Inbox-Checkpoint | Inbox-Confirmation/Escalation | Marvin-USER_INPUT-Node | **Inbox-Gate mit Timeout** |
| Sub-Spawn | Worker pro Phase | LLM-Phasen intern | Sub-Tasks | **beliebige Engine (Jeltz/Ford/Marvin/Vogon/Script/Tool)** |
| YAML lebt in | `strategies/<name>.yaml` | n/a (generiert) | `recipes/<name>.yaml` | `workflows/<name>.yaml` |

**Wann was?**

- Trigger ist ein Event/Timer/Hook außerhalb einer User-Session → **Workflow**
- User redet ad-hoc und will einen strikten Multi-Phasen-Plan → **Vogon-Recipe**
- User will Task-Decomposition mit dynamischem Wachstum → **Marvin-Recipe**
- User braucht strukturierte JSON-Antwort auf eine Frage → **Jeltz-Recipe**

Ein Workflow-Task **kann** einen Vogon-Process spawnen (Komposition aus
großer Workflow-Schicht → kleinerer Vogon-Phase). Andersrum nicht — eine
Vogon-Strategy spawnt keinen Workflow.

## 3. Datenmodell

Drei Mongo-Collections plus ein Document-Pfad für die YAML-Definitionen.

### 3.1 MagratheaWorkflow — `workflows/<name>.yaml`

Wie Recipes/Strategien: Document im Project-Scope oder `_tenant`-Tenant-Scope
oder bundled unter `vance-brain/src/main/resources/vance-defaults/workflows/`.
Cascade Project → `_tenant` → Bundled, erstes-Treffer-gewinnt.

```yaml
name: pr_review_workflow
version: "1"
description: "Plan + Tests + Review + Merge mit Gates"

# Welche Caller-Params sind erlaubt/erforderlich beim Start
parameters:
  pr_url:    { type: string,  required: true }
  reviewer:  { type: string,  required: false, default: "@maintainers" }

# Welcher State wird zuerst betreten
start: plan

# Globale Bounds (analog Vogon §11)
bounds:
  maxTotalCostUsd:      10.0
  maxWallclockSeconds:  604800       # 7 Tage
  maxTaskSpawns:        100

states:
  plan:
    type: agent_task
    recipe: jeltz
    params:
      prompt: |
        Analyse PR ${params.pr_url}, identifiziere Risiken, schlage Review-Plan.
      schema:
        risk:           { type: string, enum: [low, medium, high] }
        focus_areas:    { type: array,  items: { type: string } }
    on:
      success: run_checks
      failure: escalate

  run_checks:
    type: script_task
    run: "npm test && npm run lint"
    retry:
      maxAttempts: 2
      on: [technical_error, timeout]
    on:
      success: review
      business_error: debug
    catch:
      technical_error: escalate
      timeout:        escalate

  debug:
    type: agent_task
    recipe: ford
    params:
      prompt: |
        Diagnose den letzten Check-Failure und schlage einen Fix vor.
        Letzter stderr: ${state.last_error}
    on:
      success: run_checks
      failure: escalate

  review:
    type: gate_task
    inbox:
      kind: APPROVAL
      title: "PR ${params.pr_url} — Review-Ergebnis akzeptieren?"
      body:  "${state.review_summary}"
      assignedTo: "${params.reviewer}"
      timeoutSeconds: 604800      # 7 Tage
      onTimeout: escalate         # oder default | abort
    on:
      approved: merge
      rejected: plan

  merge:
    type: tool_task
    tool: github.merge_pr
    params:
      url: "${params.pr_url}"
    on:
      success: done

  escalate:
    type: gate_task
    inbox:
      kind: APPROVAL
      title: "Workflow blockiert: ${state.failure_reason}"
      body:  "Bitte manuell prüfen"
      assignedTo: "@maintainers"
    on:
      approved: plan             # Retry vom Anfang
      rejected: done

  done:
    type: terminal
```

**Variable-Substitution** (analog Vogon):

| Token | Bedeutung |
|---|---|
| `${params.X}` | Caller-Param beim Start |
| `${state.X}` | Workflow-Variable (gesetzt durch `storeAs:` oder Task-Output) |
| `${tasks.<name>.output}` | Output eines vorigen Task-Laufs |
| `${tasks.<name>.error}` | Error-Detail bei Fail |

Resolved beim Lesen aus Journal-State. String-Substitution in v1. Strukturierte
Werte (Listen, Maps) via direkter `${var}`-Substitution ohne `.`-Pfad-
Indirektion in v1 — sonst `tasks.X.output.field`.

### 3.2 `magrathea_journal` — append-only Audit

Eine Collection, ein Dokument pro Journal-Record. Indexed auf
`(tenantId, projectId, workflowRunId, createdAt)`. Datenmodell folgt
**1:1 dem Nimbus-`WWorkflowJournalService`-Pattern** (siehe
`.../workflow/`):
generischer Container-Record + typisierte `JournalRecord`-Subklassen,
serialisiert per Jackson.

```java
@Document(collection = "magrathea_journal")
public class MagratheaJournalRecord {
    @Id String       id;
    String           tenantId;
    String           projectId;
    String           workflowRunId;      // 8-hex UUID-Prefix
    String           type;                // FQN der JournalRecord-Subklasse
    String           data;                // Jackson-JSON-Body
    Instant          createdAt;
    String           podId;               // welcher Pod das Record geschrieben hat
}
```

**Typisierte Record-Subklassen** (Marker-Interface `JournalRecord`,
serialisiert über `data`-Feld). Eine Subklasse pro semantischem Typ —
analog Nimbus' `StartRecord`/`StatusRecord`/`NoteRecord`/`ResultRecord` plus
Workflow-spezifische:

| Subklasse | Felder | Wann |
|---|---|---|
| `StartRecord` | `{name, version, params, definitionYaml, startedBy}` | Beim Workflow-Start; `definitionYaml` ist Frozen-Snapshot |
| `StateEnteredRecord` | `{state}` | Bei jedem State-Übergang |
| `TaskStartedRecord` | `{state, type, subProcessId?, claimedBy}` | Wenn Task-Execution beginnt |
| `TaskResultRecord` | `{state, outcome, output?, error?, durationMs}` | Wenn Task fertig |
| `VarRecord` *(siehe §3.2.1)* | typisierte Subklassen pro Variable | Wenn ein Task `storeAs:` setzt |
| `TimerScheduledRecord` | `{timerId, fireAt, targetState}` | Timer eingereiht |
| `TimerFiredRecord` | `{timerId, targetState}` | Timer feuert |
| `InboxRequestedRecord` | `{inboxItemId, state, inboxKind}` | Gate-Task |
| `InboxAnsweredRecord` | `{inboxItemId, outcome, value}` | User antwortet |
| `StatusRecord` | `{status}` (RUNNING / DONE / FAILED / TERMINATED) | Status-Übergang |
| `ResultRecord` | `{result}` (final summary) | Vor Terminal |
| `NoteRecord` | `{note}` | Debug/Audit-Notiz (analog Nimbus) |

Status-Rekonstruktion analog Nimbus' `WorkflowContext.getStatus()`:
letztes `StatusRecord` aus dem Journal. Kein separates Status-Document
nötig.

#### 3.2.1 Variablen — typisierte System-Records + generischer VarRecord

Nimbus speichert State-Werte **nicht** als `{key, value}`-Map, sondern als
**eigene typisierte Record-Klassen** (`CompositionDocIdRecord`,
`WorldNameRecord`, `InstructionsDocIdRecord`). Vorteile: Schema-validierte
Daten, IDE-Autocomplete für Workflow-Implementierer, kein String-Casting.
Nachteil: jede Workflow-Variable braucht eine eigene Klasse.

Für Vance-Workflows passt das aber **nicht** sauber: die Variablen werden
**deklarativ im YAML** über `storeAs:` benannt, nicht im Java-Code. Ein
Generator müsste pro YAML eine Record-Klasse erzeugen — Overkill.

**Hybrid-Ansatz:**

- **Built-in Records** (`StatusRecord`, `ResultRecord`, `NoteRecord`,
  `TaskResultRecord`, …) sind typisiert mit echten Java-Klassen.
- **User-defined Variables** aus `storeAs:` landen in einem einzigen
  generischen `VarRecord {key, value (JSON-Tree)}`. Lookup via
  `WorkflowContext.getVar(key) → JsonNode`, Caster-Helpers für gängige
  Typen.

So bleibt Nimbus' Pattern für die System-Records (audit-stabile Klassen),
während User-Workflow-Variablen leichtgewichtig deklariert werden können
ohne Java-Code-Generierung.

**Restart-Verhalten:** Beim Pod-Boot scannt der Workflow-Service alle
Runs mit `status != terminal` (rekonstruiert aus letztem `StatusRecord`),
lädt ihr Journal, projiziert den State, und verifiziert die
`magrathea_tasks`-Queue-Konsistenz.

### 3.3 `magrathea_tasks` — Open-Task-List

Aktuell auszuführende Tasks. Eine Zeile = ein Task, der auf Execution wartet
oder gerade läuft. Indexed auf `(projectId, status, nextAttemptAt)` und
`(claimedBy, claimedAt)`.

```java
@Document(collection = "magrathea_tasks")
public class MagratheaTask {
    @Id String      id;
    String          tenantId;
    String          projectId;
    String          workflowRunId;
    String          workflowName;        // Audit-Marker
    String          stateName;           // State im YAML, der ausgeführt wird
    TaskStatus      status;              // PENDING | CLAIMED | DONE | FAILED
    Instant         createdAt;
    Instant         nextAttemptAt;       // für Timer: fireAt; für PENDING: createdAt
    int             attemptCount;
    @Nullable String claimedBy;          // podId
    @Nullable Instant claimedAt;
    @Nullable Instant heartbeatAt;       // gesetzt bei Long-Running-Tasks
    @Nullable String runStatus;          // RUNNING | WAITING_SUBPROCESS | WAITING_INBOX
    Document        payload;             // state-input vars Snapshot
    @Version long   version;             // Optimistic Locking für Claim
}
```

Lifecycle:

```
PENDING (nextAttemptAt <= now, kein claimedBy)
   │
   │  Claim-Scanner: findAndModify status=PENDING → CLAIMED, claimedBy=this-pod
   ▼
CLAIMED (executing)
   │
   ├─ Sync (script/tool/condition/agent_task mit Jeltz): nach Done
   │     → TaskResultRecord-Journal, Transitions evaluieren, neuer Task → PENDING,
   │       alter Task → DONE/FAILED
   │
   ├─ Wait-for-Subprocess (agent_task mit reaktiver Engine):
   │     runStatus=WAITING_SUBPROCESS, heartbeatAt periodisch
   │     ParentNotificationListener-Equivalent feuert bei Sub-DONE
   │     → wieder PENDING auf demselben Task (mit Sub-Output)
   │
   └─ Wait-for-Inbox (gate_task):
         runStatus=WAITING_INBOX, kein heartbeatAt nötig
         InboxAnswerHandler postet TaskResultRecord, Task → DONE
```

### 3.4 `magrathea_timers` — geplante Aufweck-Events

Eigene Collection, weil Timer-Records auch ohne aktiven Task entstehen
können (z.B. „in 7 Tagen reminder") und der Timer-Scanner unabhängig vom
Task-Claim-Scanner läuft.

```java
@Document(collection = "magrathea_timers")
public class MagratheaTimer {
    @Id String      id;
    String          tenantId;
    String          projectId;
    String          workflowRunId;
    String          targetState;
    Instant         fireAt;
    @Nullable Instant firedAt;          // gesetzt, sobald → magrathea_tasks geschoben
    Document        payload;             // wird als vars-snapshot mitgegeben
    @Version long   version;
}
```

Index: `(firedAt: null, fireAt)`. Pod-Scanner (siehe §6.3) iteriert
`firedAt == null AND fireAt <= now`, schiebt jedes Match atomar als neue
Zeile in `magrathea_tasks` und setzt `firedAt = now`.

## 4. Task-Type-Inventar

Acht Typen, in der `type:`-Property des YAML-States. Alle teilen sich
**ein einziges Lifecycle-Modell** (siehe §4.0); die Typen unterscheiden
sich nur darin, **wer** das terminale `TaskResultRecord` schreibt.

### 4.0 Uniformes Task-Lifecycle — status + event

Jeder Task — vom 1-µs-`condition_task` bis zum 7-Tage-`gate_task` — durchläuft
denselben Zustandsautomaten:

```
PENDING  →  CLAIMED  →  STARTED         (TaskStartedRecord)
                            │
                            ▼
                        WAITING_*         (optional, executor-spezifisch)
                            │
                            ▼
                        DONE / FAILED     (TaskResultRecord → CompletionEvent)
                            │
                            ▼
                  MagratheaWorkflowService.onTaskCompleted
                  → Transitions evaluieren
                  → nächsten Task in magrathea_tasks einreihen
```

**Drei Akteure pro Task:**

1. **`MagratheaTaskExecutor`** dispatched anhand `type:` an den Type-Executor,
   schreibt `TaskStartedRecord`, ruft den Type-Executor.
2. **Type-Executor** macht die eigentliche Arbeit. Schreibt
   `TaskResultRecord` entweder **synchron** (für kurze Tasks) oder
   **trigger-getrieben** über einen Listener (für lange/wartende Tasks).
3. **`MagratheaCompletionEventBus`** verteilt `TaskCompletedEvent` →
   Workflow-Engine reagiert (Transitions, nächster Task).

**Mapping pro Task-Type:**

| Task-Type | Wer schreibt `TaskResultRecord` | Latenz |
|---|---|---|
| `condition_task` | Type-Executor synchron, sofort nach SpEL-Eval | µs |
| `tool_task` | Type-Executor synchron, nach Tool-Return | ms–s |
| `script_task` | Type-Executor synchron, nach `Process.waitFor()` | s–h |
| `agent_task` (Jeltz, sync) | Type-Executor synchron, auf Sub-Lane gewartet | s |
| `agent_task` (reaktive Engine) | `MagratheaThinkProcessCompletionListener` bei `ThinkProcess`-DONE | s–h |
| `gate_task` | `MagratheaInboxCompletionListener` bei User-Antwort | min–Tage |
| `timer_task` | `MagratheaTimerScanner` bei `fireAt ≤ now` | min–Wochen |
| `workflow_task` *(siehe §4.7)* | `MagratheaSubWorkflowCompletionListener` bei Sub-`MagratheaProcess`-DONE | min–Wochen |

Alle Listener münden in denselben Pfad: schreibe `TaskResultRecord` →
publish `TaskCompletedEvent` → `onTaskCompleted` evaluiert Transitions.
**Keine Sondercode-Pfade pro Task-Type**, nur unterschiedliche
Completion-Trigger.

**Pod-Crash-Recovery** ist dadurch uniform: Task ohne `TaskResultRecord`
nach Grace-Window → re-enqueue (siehe §11). Egal welcher Type. Jeder
Type-Executor muss **idempotent re-startbar** sein (siehe §11.1).

**Spring `@EventListener` als Bus-Implementation:** `MagratheaCompletionEventBus`
ist v1 ein dünner Wrapper um Springs `ApplicationEventPublisher`.
Listener (für ThinkProcess-Termination, Inbox-Answer, Sub-Workflow-DONE,
Timer-Fire) sind `@EventListener`-Methoden auf
`MagratheaWorkflowService`. Vorteil: zero-config, In-process,
Transaction-aware. Nachteil: nicht cross-pod — was egal ist, weil
MagratheaProcess-Lane-Affinität ohnehin pro Pod gehalten wird (§10).

### 4.1 `agent_task` — Engine-Spawn

```yaml
plan:
  type: agent_task
  recipe: jeltz                          # oder name eines Project-Recipes
  params:                                 # → ThinkProcess.engineParams
    prompt: "..."
    schema: { ... }                       # nur bei Jeltz
  storeAs: plan_output                    # → state.plan_output = task.output
  timeoutSeconds: 600                     # task-level timeout
  on:
    success:        run_checks
    failure:        debug                 # generischer Error-Pfad
  catch:
    invalid_output: debug                 # nur Jeltz-spezifisch
    timeout:        escalate
```

**Mechanik:**

1. `MagratheaTaskExecutor` liest Task, schreibt `TaskStartedRecord`.
2. Ruft `ThinkProcessService.create` mit `recipe` + `params`,
   `parentProcessId = null` (Workflow ist kein ThinkProcess), `workflowRunId`
   in custom Metadaten. Setzt Task auf `WAITING_SUBPROCESS`.
3. **Jeltz-Optimierung** (optional): wenn das Recipe als terminal-quick
   markiert ist (Jeltz, terminal: true), kann der Executor auf der
   Sub-Lane synchron warten und das Result direkt schreiben — ohne
   Listener-Hop. Funktional identisch, nur kürzerer Codepfad. v1
   verzichtet darauf, alle agent_tasks gehen den Listener-Pfad.
4. Sub-Process erreicht Terminal-Status →
   `MagratheaThinkProcessCompletionListener` (`@EventListener` auf
   `ThinkProcessStatusTransitionedEvent`) sieht den Übergang, matched
   Task via `payload.subProcessId`, mapped Outcome, schreibt
   `TaskResultRecord`, fires `TaskCompletedEvent`.
5. Outcome-Mapping:

| Sub-Process-Status | Workflow-Outcome |
|---|---|
| `DONE` mit Jeltz-Wrapper `success: true` | `success` |
| `DONE` mit Jeltz-Wrapper `success: false` | `invalid_output` (Sub-Type via `error`-Feld) |
| `DONE` ohne Jeltz-Wrapper (Ford/Vogon/Marvin) | `success` (output = letzte Assistant-Message) |
| `STALE` / `STOPPED` / `FAILED` | `technical_error` |
| Task-Timeout erreicht | `timeout` |

6. `MagratheaWorkflowService.onTaskCompleted` schreibt `VarRecord` für
   `storeAs:`, evaluiert Transitions, schiebt nächsten Task in `magrathea_tasks`.

**Recipe-Auswahl:** `recipe:` muss ein bekanntes Recipe sein
(`RecipeResolver` cascade). Inline-Recipe-Definition wird **nicht** in v1
unterstützt — wer ein eigenes Recipe braucht, legt es als Document an.
Begründung: jede Inline-Recipe-Variante verdoppelt die Cascade-Logik und
macht Audits schwer.

### 4.2 `script_task` — Shell-Command

```yaml
run_checks:
  type: script_task
  run: "npm test && npm run lint"
  workdir: "${params.repo_path}"
  env:
    NODE_ENV: test
  timeoutSeconds: 1800
  storeAs: check_output
  on:
    success:        review
    business_error: debug                 # exit code != 0 aber Process lief
  catch:
    technical_error: escalate             # Shell startet nicht / OS-Error
    timeout:         escalate
```

Backend: `script-engine` (existiert, siehe `specification/public/script-engine.md`).
Outcome-Mapping:

| Exit-Code / Error | Outcome |
|---|---|
| `0` | `success`, output = stdout |
| `!= 0`, Process ran | `business_error`, output = stdout + stderr |
| ProcessBuilder/IOException | `technical_error` |
| Wall-clock > timeoutSeconds | `timeout` |

Pod-Lokalität: Script-Tasks laufen auf dem Pod, der den Workflow-Task
claimt. Wenn das Working-Directory nicht auf dem Pod existiert
(Cross-Pod-Workspace), schlägt der Task fehl. Workflow-Designer muss
`workdir` so wählen, dass er auf dem Pod-File-System liegt — oder das
Skript pulled selbst seinen Context. Cross-Pod-Workspaces sind ein
separates Problem (siehe `planning/archive/central-execution-registry.md`).

### 4.3 `tool_task` — Direkter Tool-Call

```yaml
merge:
  type: tool_task
  tool: github.merge_pr
  params:
    url: "${params.pr_url}"
  storeAs: merge_result
  on:
    success: done
  catch:
    permission_error: escalate
    technical_error:  retry_or_abort
```

Tool wird via `ContextToolsApi.invoke` aufgerufen, ohne Engine-Spawn.
Erfordert dass das Tool im Workflow-Tool-Pool registriert UND durch die
Projekt-Tool-Cascade (§7.1) freigegeben ist. Synchron, kein Sub-Process.

### 4.4 `gate_task` — User-Inbox

```yaml
review:
  type: gate_task
  inbox:
    kind: APPROVAL                        # APPROVAL | DECISION | FEEDBACK
    title: "PR ${params.pr_url} reviewen?"
    body:  "${state.review_summary}"
    assignedTo: "${params.reviewer}"      # User-ID, Tag, oder "@role"
    criticality: NORMAL
    tags: [workflow, pr-review]
    options: [approve, reject, defer]     # nur für DECISION
    timeoutSeconds: 604800                # 7 Tage
    onTimeout: escalate                   # escalate | default | abort
    default: reject                       # nur bei onTimeout=default
  storeAs: review_decision
  on:
    approved: merge                       # bei APPROVAL: outcome=approved/rejected
    rejected: plan
    deferred: review                      # für DECISION: option-name == transition
```

**Mechanik analog Vogon §2.3, eingebettet in das uniforme Lifecycle (§4.0):**

1. `MagratheaTaskExecutor` schreibt `TaskStartedRecord`, setzt Task auf
   `WAITING_INBOX`.
2. `InboxItemService.create(...)` mit `originKind = WORKFLOW_RUN`,
   `originWorkflowRunId`, `payload.kind = "workflow.gate"`,
   `payload.workflowState`. Idempotent: vor Create lookup auf
   `(originWorkflowRunId, payload.workflowState)`, bei Treffer wiederverwenden.
3. NotificationDispatcher informiert User (WS-Push wenn online).
4. User antwortet → `InboxAnswerHandler` matched `payload.kind ==
   "workflow.gate"` → fires `InboxAnsweredEvent`.
5. `MagratheaInboxCompletionListener` (`@EventListener`) matched
   `(workflowRunId, state)`, schreibt `TaskResultRecord`, fires
   `TaskCompletedEvent`.
6. Timeout: `MagratheaTimerScanner` (§6.3) prüft Inbox-Items mit
   `payload.workflowTimeoutAt ≤ now`, ruft `onTimeout`-Aktion ab → schreibt
   selbst `TaskResultRecord` mit Outcome aus `onTimeout`.

`criticality: LOW` mit `default: ...` übernimmt sofort (Vogon §2.3).

### 4.5 `timer_task` — Delay

```yaml
wait_for_user_feedback:
  type: timer_task
  duration: "7d"                          # ISO-8601 Duration oder vereinfacht
  on:
    fired: send_reminder
```

Erzeugt einen Eintrag in `magrathea_timers` mit `fireAt = now + duration`,
`targetState = send_reminder`. Task selbst geht sofort auf DONE. Wenn der
Timer feuert, wird eine neue Workflow-Task-Zeile für `send_reminder`
eingereiht.

**Duration-Syntax:** Apache Commons / Java `Duration.parse("PT7D")` plus
vereinfachte Shortcuts `7d`, `4h`, `30m`, `45s`. Negative oder null →
sofortiges Feuern.

### 4.6 `condition_task` — pure Logic

```yaml
check_risk:
  type: condition_task
  transitions:
    - if: 'state.plan_output.risk == "low" && state.tests_passed == true'
      to: merge
    - if: 'state.plan_output.risk == "high"'
      to: human_review
    - else: debug
```

Kein Sub-Spawn, keine LLM. Reine Expression-Evaluation gegen
Workflow-Variablen, terminate fast. Sinnvoll als Fan-Out-Punkt nach einem
`agent_task` mit strukturiertem Output.

### 4.7 `workflow_task` — Sub-Workflow blocking

```yaml
build_subprojects:
  type: workflow_task
  workflow: build-and-test               # Name eines anderen MagratheaWorkflow
  params:
    repo_url: "${state.repo_url}"
    branch:   "${params.branch}"
  storeAs: build_result                  # → state.build_result = sub.ResultRecord
  timeoutSeconds: 3600
  on:
    success: deploy
  catch:
    technical_error: escalate
    timeout:         escalate
```

Spawnt einen Sub-`MagratheaProcess` mit der angegebenen Workflow-Definition,
wartet auf dessen Terminal-Status, übernimmt `ResultRecord` des Sub-Runs
als Output.

**Mechanik (uniform mit §4.0):**

1. `MagratheaTaskExecutor` schreibt `TaskStartedRecord`, setzt Task auf
   `WAITING_SUBWORKFLOW`.
2. Ruft `MagratheaWorkflowService.start(workflow, params)` — neuer
   `MagratheaProcess` entsteht, `parentMagratheaProcessId = currentRunId` im
   `StartRecord` des Sub-Runs vermerkt. Idempotent: Lookup auf
   `(parentRunId, parentState)` vor Spawn, bei Treffer Sub-Run
   wiederverwenden.
3. Sub-Workflow läuft seinen eigenen Lifecycle.
4. Sub-Workflow erreicht Terminal (`StatusRecord(DONE)` oder
   `StatusRecord(FAILED)`) → fires `WorkflowCompletedEvent` mit
   `(parentRunId, parentState, status, result)`.
5. `MagratheaSubWorkflowCompletionListener` (`@EventListener`) matched den
   Parent-Task, schreibt `TaskResultRecord` mit dem Sub-`ResultRecord` als
   Output, fires `TaskCompletedEvent`.

**Variable-Übergabe:**

- **Eingehend** (parent → sub): nur über `params:`. **Kein** impliziter
  Vererbungs-Mechanismus, kein Zugriff des Sub-Runs auf
  Parent-Variablen. Analog `process_create_delegate` in den
  ThinkProcess-Engines.
- **Ausgehend** (sub → parent): `storeAs:` mappt den `ResultRecord` des
  Sub-Runs in eine Parent-Variable. Der Sub-Workflow setzt seinen
  Result via `terminal`-State `outcome` + `storeAs:` (§4.8).

**Bounds:** Sub-Run-Bounds (`maxTotalCostUsd`, `maxWallclockSeconds`,
`maxTaskSpawns`) sind **lokal** zum Sub-Run, nicht kumulativ mit dem
Parent. Wenn cross-Workflow-Budgets gewünscht sind, ist das ein eigenes
LLM-Resource-Management-Thema (§14).

### 4.8 `terminal` — Endknoten

```yaml
done:
  type: terminal
  outcome: success                        # success | failure (Default success)
  storeAs: final_result                   # optional: state.final_result = "..."
  result:                                 # optional: Result-Payload für Caller
    summary: "${state.review_summary}"
    cost:    "${state.total_cost_usd}"
```

Schreibt `StatusRecord(DONE)` oder `StatusRecord(FAILED)` ins Journal
plus `ResultRecord` mit `result:`-Payload. Keine Transitions. Wird vom
`MagratheaSubWorkflowCompletionListener` an einen `workflow_task` im
Parent-Run weitergereicht (§4.7).

## 5. Workflow-YAML — vollständiges Schema

```yaml
name:        string, required
version:     string, default "1"
description: string, optional
start:       state-name, required

parameters:
  <name>:
    type:     string | integer | boolean | object | array
    required: boolean, default false
    default:  any

bounds:
  maxTotalCostUsd:     number, optional
  maxWallclockSeconds: integer, optional
  maxTaskSpawns:       integer, optional

states:
  <state-name>:
    type:           agent_task | script_task | tool_task | gate_task | timer_task | condition_task | workflow_task | terminal
    description:    string, optional
    timeoutSeconds: integer, optional      # alle Task-Types außer timer/condition/terminal

    # type-spezifisch (siehe §4)
    recipe:         string                  # agent_task
    params:         map                     # agent_task / script_task / tool_task / workflow_task
    run:            string                  # script_task
    workdir:        string                  # script_task
    env:            map                     # script_task
    tool:           string                  # tool_task
    inbox:          map                     # gate_task
    duration:       string                  # timer_task
    transitions:    list                    # condition_task
    workflow:       string                  # workflow_task — Name eines anderen Workflows
    result:         map                     # terminal — Payload für ResultRecord

    # gemeinsam
    storeAs:        string, optional        # state.<key> = task.output
    retry:
      maxAttempts:  integer, default 1
      on:           list<error-kind>
      backoffSeconds: integer, default 30

    on:                                     # outcome → next-state (string oder list)
      <outcome>: <state-name>

    catch:                                  # error-kind → recovery-state
      <error-kind>: <state-name>
```

**Error-Kinds (catch):**

```
technical_error      Tool/API/Shell-Infra kaputt (IOException, 5xx, ...)
business_error       erwarteter Fachfehler (exit code != 0, Validation-Fail)
agent_error          LLM produzierte invalid output (Jeltz schema_violation)
timeout              Task-Timeout
permission_error     Tool nicht erlaubt für diesen Workflow / Caller
human_rejected       Gate von User abgelehnt (alternativ: on: { rejected: ... })
cancelled            Workflow gestoppt (Bounds-Exhaustion, User-Stop)
```

`on:` und `catch:` koexistieren: Engine-Code evaluiert zuerst `on:` mit dem
positiven Outcome, dann `catch:` mit der Error-Kind. Eine Transition aus
`catch:` ist semantisch identisch zu einer aus `on:` — der Unterschied ist
nur Lesbarkeit.

## 6. Workflow-Executor — Pod-Loop

### 6.1 Komponenten

| Komponente | Verantwortung |
|---|---|
| `MagratheaWorkflowResolver` | Cascade Project → `_tenant` → Bundled, Pebble-fähig wie Recipes |
| `MagratheaWorkflowService` | Public API: `start`, `cancel`, `status`, `onTaskCompleted` (zentrale Reaktion auf `TaskCompletedEvent`) |
| `MagratheaJournalService` | Append + Read von `magrathea_journal` |
| `MagratheaStateProjector` | Liest Journal → projiziert `MagratheaState` (status, vars, currentTask) |
| `MagratheaTaskClaimer` | Scheduled Pod-Job, scannt PENDING Tasks, claimt, dispatched an `MagratheaTaskExecutor` |
| `MagratheaTimerScanner` | Scheduled Pod-Job, scannt `magrathea_timers` mit `fireAt <= now`, fired Completion |
| `MagratheaTaskExecutor` | Type-Dispatch: schreibt `TaskStartedRecord`, ruft Type-Executor |
| `MagratheaCompletionEventBus` | Springs `ApplicationEventPublisher` wrapped; alle Completion-Quellen fired `TaskCompletedEvent` hier rein |
| `MagratheaThinkProcessCompletionListener` | `@EventListener` auf `ThinkProcessStatusTransitionedEvent` (Terminal) → schreibt `TaskResultRecord` für `agent_task` |
| `MagratheaInboxCompletionListener` | `@EventListener` auf `InboxAnsweredEvent` → schreibt `TaskResultRecord` für `gate_task` |
| `MagratheaSubWorkflowCompletionListener` | `@EventListener` auf `WorkflowCompletedEvent` → schreibt `TaskResultRecord` für `workflow_task` |
| `MagratheaProjectLane` | Pro Projekt ein single-threaded Executor — verhindert Race-Conditions auf Variablen |
| `MagratheaReclaimScanner` | Findet CLAIMED-Tasks mit stale `claimedAt` und gibt sie frei |
| `MagratheaExpressionEvaluator` | SpEL mit Sandbox (§6.5) |

### 6.2 Task-Claim-Scanner

Spring-`@Scheduled` Job pro Pod, läuft alle 2 Sekunden:

```
loop every 2s:
  candidates := magrathea_tasks
    .find(status=PENDING, nextAttemptAt <= now)
    .sort(nextAttemptAt asc)
    .limit(POD_CLAIM_BATCH)                  // z.B. 32

  for task in candidates:
    // Atomic claim via Optimistic Locking
    claimed := mongoTemplate.findAndModify(
      query: { _id: task.id, status: PENDING, version: task.version },
      update: { status: CLAIMED, claimedBy: thisPodId,
                claimedAt: now, $inc: version },
      returnNew: true
    )
    if claimed != null:
      projectLane(task.projectId).submit(() -> executor.execute(claimed))
```

`MagratheaProjectLane` ist ein per-Project `Executor` (analog zur existierenden
`ThinkProcess`-Lane). Beim ersten Task eines Projekts wird die Lane lazy
angelegt; nach Idle-Timeout (z.B. 5min) wird sie wieder abgebaut. Lane-Tiefe
ist beschränkt (z.B. 8 parallele Workflows pro Projekt) — überzählige Tasks
warten in der Lane-Queue, ihr `magrathea_tasks`-Eintrag bleibt CLAIMED, der
Pod hält die Reservierung.

### 6.3 Timer-Scanner

Spring-`@Scheduled` Job pro Pod, läuft alle 10 Sekunden:

```
loop every 10s:
  fired := magrathea_timers
    .find(firedAt == null, fireAt <= now)
    .sort(fireAt asc)
    .limit(BATCH)

  for timer in fired:
    // Atomic move to magrathea_tasks
    updated := mongoTemplate.findAndModify(
      query: { _id: timer.id, firedAt: null, version: timer.version },
      update: { firedAt: now, $inc: version },
      returnNew: true
    )
    if updated != null:
      magrathea_tasks.insert(new MagratheaTask(
        projectId: timer.projectId,
        workflowRunId: timer.workflowRunId,
        stateName: timer.targetState,
        status: PENDING,
        nextAttemptAt: now,
        payload: timer.payload
      ))
      journal.append(TIMER_FIRED, ...)
```

Pod-Affinität für Timer-Scanner: nicht nötig — der Scanner liest aus globaler
Collection. Der dadurch erzeugte Workflow-Task wandert durch den normalen
Claim-Pfad und respektiert dort Projekt-Lane-Serialisierung.

### 6.4 MagratheaCompletionEventBus — uniformer Completion-Pfad

**Ein einziger Re-Entry-Pfad** für alle Task-Completion-Quellen.
Vermeidet drei separate Code-Pfade (sync-return, ProcessTermination,
InboxAnswer, TimerFire, SubWorkflowDone). Implementation: dünner Wrapper
um Springs `ApplicationEventPublisher`.

```java
public record TaskCompletedEvent(
    String       projectId,
    String       workflowRunId,
    String       taskId,
    String       stateName,
    String       outcome,        // success | failure | technical_error | ...
    JsonNode     output,         // typed payload from Type-Executor
    @Nullable String errorMessage
) {}
```

**Quellen** (alle fired denselben Event-Typ):

```
Sync Type-Executor (condition/tool/script/agent-sync):
   eventBus.publish(new TaskCompletedEvent(...))

MagratheaThinkProcessCompletionListener:
   @EventListener(ThinkProcessStatusTransitionedEvent.class)
   if terminal → lookup waiting magrathea_tasks by subProcessId
              → publish TaskCompletedEvent

MagratheaInboxCompletionListener:
   @EventListener(InboxAnsweredEvent.class)
   if payload.kind == "workflow.gate" → lookup waiting magrathea_tasks
                                       → publish TaskCompletedEvent

MagratheaTimerScanner (für timer_task):
   on fireAt match → publish TaskCompletedEvent(outcome="fired")

MagratheaSubWorkflowCompletionListener:
   @EventListener(WorkflowCompletedEvent.class)
   lookup parent task via parentMagratheaProcessId
   → publish TaskCompletedEvent
```

**Konsumer** (zentrale Reaktion):

```java
@EventListener
public void onTaskCompleted(TaskCompletedEvent ev) {
    MagratheaProjectLane lane = laneManager.get(ev.projectId());
    lane.submit(() -> {
        // 1. TaskResultRecord ins Journal (idempotent: skip if already present)
        journalService.appendIfAbsent(ev.workflowRunId(),
            new TaskResultRecord(ev.stateName(), ev.outcome(),
                                  ev.output(), ev.errorMessage()));

        // 2. storeAs-Variable in Journal (VarRecord)
        if (ev.output() != null && storeAsKey != null) {
            journalService.append(ev.workflowRunId(),
                new VarRecord(storeAsKey, ev.output()));
        }

        // 3. Mark task DONE
        taskRepository.markDone(ev.taskId());

        // 4. Evaluate transitions, enqueue next task
        MagratheaWorkflow def = resolver.resolve(ev.workflowRunId());
        String nextState = transitionEvaluator.evaluate(def, ev);
        if (nextState != null) {
            taskRepository.insert(new MagratheaTask(
                ev.projectId(), ev.workflowRunId(), nextState, PENDING, ...));
        }
    });
}
```

**Idempotenz:** Wenn dasselbe Event durch Race (Pod-Crash + Reclaim) zweimal
ankommt, ist der `TaskResultRecord`-Append idempotent über `(workflowRunId,
seq=expected)` mit Optimistic-Insert; doppelter Insert wird stillschweigend
verworfen. Wer den Race gewinnt, schreibt; der zweite Konsument sieht das
existierende Record und überspringt.

**Cross-pod-Verhalten:** Spring-Events sind in-process. Listener und
Publisher müssen auf demselben Pod sein. Das ist garantiert durch
Projekt-Lane-Affinität (§10) — die Listener leben dort, wo der Workflow
gerade läuft.

**Ausnahme:** `MagratheaThinkProcessCompletionListener` muss auf **jedem** Pod
laufen, weil ein ThinkProcess auf einem anderen Pod terminieren kann als
der Workflow läuft. In dem Fall macht der Listener nur den Mongo-Lookup
auf wartende Tasks und published den `TaskCompletedEvent` lokal — der
Konsumer auf dem richtigen Pod sieht das nicht, also brauchen wir hier eine
Mongo-vermittelte Variante:

```
MagratheaThinkProcessCompletionListener on Pod A:
  task := magrathea_tasks.find(WAITING_SUBPROCESS, subProcessId=X)
  → markiert task.completionPending = true mit den Result-Daten
  → Pod B's TaskClaimer sieht completionPending → published lokal das Event
```

Praktisch: die Inter-Pod-Variante wird in v1 nicht gebaut. ThinkProcesses,
die `agent_task` spawnt, laufen auf der **Projekt-Lane** (siehe §10),
also auf demselben Pod wie der Workflow. Cross-pod Listener-Sync kommt
erst, wenn ThinkProcesses pod-übergreifend deployt werden.

### 6.5 Expression-Evaluator — Spring Expression Language (SpEL)

Spring Boot bringt **SpEL** (`org.springframework.expression.spel`)
mit, ist bereits im Stack, ausreichend mächtig und sandbox-fähig.
Verwendung in `condition_task`-Transitions und in `if:`-Conditions im YAML.

**Konfiguration:**

```java
SpelParserConfiguration cfg = new SpelParserConfiguration(
    SpelCompilerMode.IMMEDIATE,
    classLoader,
    /* autoGrowNullReferences */ false,
    /* autoGrowCollections */    false,
    /* maximumAutoGrowSize */    0);
ExpressionParser parser = new SpelExpressionParser(cfg);

StandardEvaluationContext ctx = new StandardEvaluationContext();
ctx.setRootObject(workflowVarsRoot);
ctx.setVariable("params", run.params());
ctx.setVariable("state",  run.state());
ctx.setVariable("tasks",  run.taskResults());

// Sandbox: kein Type-Locator, kein Constructor-Resolver, kein Method-Resolver
// auf Root-Objekt außerhalb der Whitelist
ctx.setTypeLocator(name -> { throw new SpelEvaluationException(
    SpelMessage.TYPE_NOT_FOUND, name); });
ctx.setConstructorResolvers(List.of());
ctx.setMethodResolvers(List.of(new WhitelistedMethodResolver(
    Set.of("size", "isEmpty", "contains", "matches", "toUpperCase",
           "toLowerCase", "startsWith", "endsWith"))));
```

**Erlaubte Syntax** (Standard-SpEL):

| Konstrukt | Beispiel |
|---|---|
| Property-Access | `#state.plan_output.risk` |
| Vergleich | `#state.risk == 'low'` |
| Boolean-Logik | `#state.tests_passed && #state.risk != 'high'` |
| Listen-Test | `#state.risk in {'low', 'medium'}` |
| String-Match (Regex) | `#state.message matches '^ERR.*'` |
| Whitelisted Method-Call | `#state.focus_areas.size() > 0` |
| Ternary / Elvis | `#state.reviewer ?: '@maintainers'` |

**Nicht erlaubt** (durch Sandbox blockiert):

- `T(...)`-Type-References (Klassen-Zugriff)
- `new ...`-Konstruktor-Aufrufe
- Method-Calls außerhalb der Whitelist
- Bean-References (`@someBean`)
- Assignment-Operator (`=`)

**Begründung gegen eigene Mini-Sprache:** SpEL ist bereits da, gut getestet,
hat eine bekannte Syntax. Eigene Parser-Combinator-Variante hätte gut 300
LOC + Tests gebraucht, plus eigene Doku. Sandbox-Issues von JEXL3
existieren bei SpEL **nicht** in derselben Form — der Risk kommt fast
ausschließlich aus `T(...)` und Method-Resolution; beide sind über die
oben gezeigte Config deaktivierbar.

## 7. Frozen Snapshot

Beim Workflow-Start friert der Service den vollständigen
`MagratheaWorkflow`-YAML in `StartRecord.payload.definitionYaml` ein.
Der laufende Run liest **ausschließlich** aus dem Snapshot — spätere Edits
am Source-Document beeinflussen ihn nicht. Analog Vogon §3.1.

Begründung: Workflows können Wochen laufen. Hot-Reload-Semantik mid-run
würde zu Bugs führen, deren Ursachen weit zurück liegen. Wer einen
Plan-Wechsel will, cancelt den Run und startet einen neuen.

**Versionierung:** `name` + `version` werden im Journal mitgeschrieben.
Parallel-Coexistenz alter und neuer Versionen ist über Tenant-Cascade
machbar (alte Version in `_vance/workflows/`, neue im Projekt) oder explizit
über Naming-Konvention `pr_review@2`. Letztere wird **nicht** als
Engine-Mechanik gebaut — wer mehrere Versionen pflegen will, nennt sie
unterschiedlich.

## 7.1 Tool-Permission-Cascade — Tenant → Projekt → Workflow

Tools, die ein `tool_task` aufrufen oder die ein gespawntes `agent_task`
nutzt, durchlaufen drei Schichten:

```
allowedTools(workflowRun, tool) :=
  if tool NOT IN tenant.allowedTools                    →  PERMISSION_ERROR
  if tool NOT IN project.allowedTools (falls gesetzt)   →  PERMISSION_ERROR
  if tool NOT IN workflowDefinition.allowedTools        →  PERMISSION_ERROR
  else                                                   →  OK
```

**Tenant-Layer:** `_vance/settings/tools.allowed: [...]` per Setting,
existierende `ToolPermissionService`-Mechanik (siehe
`specification/public/llm-resource-management.md`).

**Projekt-Layer** (neu — schärfere Eingrenzung pro Projekt):

```yaml
# In project-Settings: tools.allowed: [...]
tools:
  allowed:
    - web_search
    - doc_read
    - github.*               # Wildcard für Sub-Tools
  denied:
    - exec_shell             # explizites Deny überschreibt allow
```

**Workflow-Layer** im YAML:

```yaml
name: pr_review_workflow
allowedTools:
  - github.merge_pr
  - github.add_comment
  - web_search                # für plan-Phase
# Wenn weggelassen: leerer Pool, nur lese-Tools, die default freigegeben sind
```

Cascade-Reihenfolge ist **AND**, nicht „erstes Match gewinnt": ein Tool
muss **auf allen drei Ebenen** freigegeben sein. `denied` auf Projekt-
oder Tenant-Ebene überschreibt jedes Workflow-`allowedTools`. Damit
können Tenants/Projekte Tools hart blockieren, die ein Workflow-Author
versehentlich aktiviert.

**Default-Pool ohne explizite `allowedTools`-Deklaration im Workflow:**
nur Read-Tools (`web_search`, `doc_read`, `doc_list`, `inbox_read`).
Side-Effect-Tools (`exec_shell`, `doc_write`, `github.*` etc.) müssen
explizit opt-in.

**Sub-Process-Tools (agent_task):** Wenn ein `agent_task` einen Ford- oder
Vogon-Sub-Process spawnt, erbt dieser den Workflow-Tool-Pool als
Hard-Cap — das Recipe darf weniger Tools haben (Recipe-`allowedTools`),
aber niemals mehr als der Workflow erlaubt. Dadurch kann ein Workflow
einem Sub-Process gezielt mehr Macht geben als „normale" Recipe-Spawns
hätten, aber nie mehr als der Projekt-Pool.

## 8. Trigger-API (v1)

Drei Wege zum Start, alle delegieren an `MagratheaWorkflowService.start`:

### 8.1 Tool `workflow_start`

```yaml
name: workflow_start
description: Start a workflow by name with parameters.
input_schema:
  type: object
  properties:
    name:       { type: string, description: "Workflow definition name" }
    params:     { type: object, description: "Parameters per definition.parameters" }
  required: [name]
```

Aufrufbar aus Arthur/Ford/Marvin/Vogon, wenn das Recipe das Tool im Pool
hat. Default: nicht im Pool — Tenants/Recipes opt-in. Return-Value:
`{ workflowRunId, status }`.

### 8.2 REST `POST /brain/{tenant}/projects/{project}/workflows/{name}/start`

Body: `{ params: { ... }, startedBy: "..." }`. Synchron, returnt
`workflowRunId`. Kein Wait-for-Completion — Client pollt `GET .../runs/{runId}`
oder hört WS-Push.

### 8.3 WS-Event `workflow.start`

Analog REST. Symmetrisch für Web-/Foot-Clients.

**Spätere Trigger** (eigene Etappen):

- **Scheduler-Cron** (siehe §15) — `triggers.cron: "0 6 * * *"` im YAML.
- **Hook-Integration** (Plan `planning/archive/brain-hooks.md`) — `triggers.onHook:
  PRE_TOOL_USE` mit Filter.
- **Webhooks** — externer HTTP-POST landet via Gateway-Service, der
  `MagratheaWorkflowService.start` ruft.

In v1 wird das `triggers:`-Feld im YAML nicht ausgewertet. Es darf vorhanden
sein (Forward-Compat), produziert aber nur einen Log-WARN.

## 9. Inbox-Integration

Wiederverwendung der existierenden Inbox-Infrastruktur
(`specification/public/user-interaction.md`). Workflow-Runs sind **bewusst keine
ThinkProcesses** — `InboxItem.originProcessId` ist hier semantisch falsch.
Stattdessen wird das InboxItem-Schema **erweitert**:

```java
public enum InboxOriginKind { THINK_PROCESS, WORKFLOW_RUN }

class InboxItem {
    // bestehend
    @Nullable String originProcessId;       // bei THINK_PROCESS gesetzt
    // neu
    InboxOriginKind  originKind;            // Default THINK_PROCESS (Migration)
    @Nullable String originWorkflowRunId;   // bei WORKFLOW_RUN gesetzt
}
```

Workflow-spezifisch:

- `originKind = WORKFLOW_RUN`
- `originWorkflowRunId = <runId>`
- `payload.kind = "workflow.gate"` — Diskriminator für
  `InboxAnswerHandler`-Routing.
- `payload.workflowState` — damit der Handler weiß, wo die Antwort
  hingehört.

**InboxAnswerHandler:** routet anhand `payload.kind`. Workflow-Routing geht
nicht an `ThinkProcessService.appendPending` (wie bei ThinkProcess-Inboxen),
sondern direkt an `MagratheaWorkflowService.handleGateAnswer(runId, state, answer)`.

**UI-Konsequenz:** Web/Foot-Inbox-Editor muss `originKind` lesen und
entsprechend den Link bauen — entweder „zum Process" oder „zum Workflow-Run".
Workflow-Run-Detail-Editor ist eigener UI-View (`workflows/{runId}`), zeigt
Journal als Timeline.

**Cleanup bei Workflow-Cancel:** Wenn ein Workflow gestoppt wird, müssen
alle offenen Inbox-Items mit `originWorkflowRunId == X` auf
`status=DISMISSED` gehen. `MagratheaWorkflowService.cancel` ruft das aktiv ab.

## 10. Pod-Lane-Serialisierung — explizit

**Regel:** Pro `(projectId)` läuft maximal **ein** `MagratheaProjectLane`-Pod
gleichzeitig — egal wie viele Workflow-Runs des Projekts gerade aktiv sind.
Sie konkurrieren um denselben Lane-Slot.

**Mechanismus:**

- Workflow-Tasks werden via Mongo `findAndModify` claimed. Der Pod, der den
  Task claimt, dispatcht ihn an seine lokale `MagratheaProjectLane(projectId)`.
- Wenn die Lane voll ist (z.B. > 8 wartende Tasks im in-memory Queue),
  hält der Pod weitere Claims zurück — sie verbleiben PENDING, andere Pods
  können claimen.
- **Cross-Pod-Race-Schutz:** Mongo-Optimistic-Locking auf der Variablen-
  Modifikation (`VarRecord`-Journal mit `seq`-monotone Reihenfolge).
  Theoretisch könnten zwei Pods desselben Projekts gleichzeitig Tasks
  claimen, wenn der Claimer pro Pod unabhängig läuft — das ist **OK**,
  solange Tasks innerhalb eines Runs serialisiert werden.
- **Pro Run** (`workflowRunId`) ist zu jedem Zeitpunkt maximal **ein** Task
  CLAIMED. Garantiert durch: bei Task-Done wird der Folge-Task im selben
  Journal-Transaction-Block eingereiht, dass `seq` monoton bleibt. Wenn ein
  Claim-Versuch auf einen Run trifft, der bereits einen CLAIMED-Task hat,
  überspringt der Scanner.

Damit ist „keine Race Conditions im Projekt-Context" nur näherungsweise
wahr: über alle Projekt-Workflows hinweg gibt es keine Parallelität auf
denselben Variablen, weil jeder Run seine eigenen Variablen hat. Über
Projekt-globalen State (z.B. Project-Settings, Document-Edits) müssen
Workflows selbst diszipliniert sein — wie alle anderen Engines auch.

## 11. STALE-Recovery

Pod stirbt mit CLAIMED-Task. Wer übernimmt?

**Reclaim-Scanner** pro Pod, alle 60 Sekunden:

```
threshold := now - graceTimeout                // graceTimeout default 5min
stale := magrathea_tasks.find(
  status=CLAIMED,
  claimedAt < threshold,
  heartbeatAt < threshold OR null
)

for task in stale:
  // Atomic release
  updated := findAndModify(
    query: { _id: task.id, version: task.version, status: CLAIMED },
    update: { status: PENDING, claimedBy: null, claimedAt: null,
              heartbeatAt: null, $inc: { version, attemptCount } }
  )
  if updated != null:
    journal.append(TASK_RECLAIMED, ...)
```

**Heartbeat** für Long-Running:

- Sync-Tasks (`condition_task`, `tool_task` schnell, `agent_task` mit Jeltz)
  brauchen keinen Heartbeat — sie laufen in einem Lane-Thread und sind in
  Sekunden fertig.
- Lang laufende Tasks (`script_task` mit Build, `agent_task` mit
  reaktiver Engine, Wait-for-Subprocess) updaten `heartbeatAt` alle 30s.
  Der Reclaim-Scanner respektiert `heartbeatAt > threshold`.
- Reclaim macht den Task wieder PENDING, sein Counter `attemptCount` steigt.
  Bei `attemptCount > maxClaimAttempts` (default 3) → Task FAILED,
  TaskResultRecord-Journal mit `outcome=technical_error`, Transitions evaluieren.

**Graceful Shutdown:** Spring-`@PreDestroy` auf `MagratheaProjectLane`-Manager
wartet bis zu `shutdownDeadlineSeconds` (default 30s) auf laufende Tasks.
Sync-Tasks beenden ihre Arbeit. Wait-for-Subprocess-Tasks werden auf
PENDING zurückgesetzt (der Sub-Process lebt weiter, der nächste Pod
übernimmt das Warten — über `MagratheaThinkProcessCompletionListener`,
der ohnehin collection-weit hört).

### 11.1 Idempotenz-Anforderung pro Task-Type

Re-Claim bedeutet: ein Task kann mehrfach ab `STARTED` gestartet werden,
bevor `TaskResultRecord` geschrieben wird. Jeder Type-Executor muss
**idempotent re-startbar** sein, sonst entstehen Doppel-Effekte.

| Task-Type | Idempotenz-Strategie |
|---|---|
| `condition_task` | Pure Funktion. Re-Run liefert deterministisch dasselbe Ergebnis. |
| `tool_task` | **Workflow-Author-Verantwortung.** Tools mit Side-Effects (`exec_shell`, `github.merge_pr`) müssen entweder idempotent sein (Tool-API mit Idempotency-Key) oder der Author akzeptiert das Risiko. Engine-seitig: keine automatische Garantie. |
| `script_task` | **Workflow-Author-Verantwortung.** Nicht-idempotente Skripte sind Risiko. Engine setzt `HACTAR_TASK_ID` als ENV-Variable durch — Skripte können das nutzen als Idempotency-Key. |
| `agent_task` | Lookup `subProcessId` vor Spawn — bei Treffer (Process läuft noch oder ist terminal) wiederverwenden statt neu spawnen. Orphan-GC: Listener auf `ThinkProcessStatusTransitionedEvent` räumt Sub-Processes auf, deren `parentMagratheaTaskId` auf einen FAILED-Task zeigt. |
| `gate_task` | Inbox-Item-Lookup auf `(workflowRunId, state)` vor Create. Bei Treffer existierendes Item wiederverwenden. Item ist über die ganze Wartezeit stabil. |
| `timer_task` | Timer-Lookup auf `(workflowRunId, state)` vor Insert. Bei Treffer existierenden Timer wiederverwenden. Idempotent per-se. |
| `workflow_task` | Analog `agent_task` — Sub-`MagratheaProcess`-Lookup auf `(parentRunId, parentState)`. |

**Journal-Append-Idempotenz:** Alle Type-Executor schreiben
`TaskResultRecord` über `journalService.appendIfAbsent(workflowRunId,
taskId)`. Mongo-Unique-Index auf `(workflowRunId, taskId,
recordType="TaskResultRecord")` verhindert Duplikate atomar.

**Konsequenz für `maxClaimAttempts`:** Default 3 ist großzügig. Ein
Task der nach 3 Reclaims immer noch ohne TaskResultRecord steht, hat
ein systematisches Problem (Pod crashed konsistent während dieser Task
läuft) — Task auf FAILED, escalate.

## 12. Workflow-Lookup mit Cascade

`MagratheaWorkflowResolver` löst Workflow-Namen über die übliche Vance-Cascade
auf — **gleiche Mechanik wie Scheduler-Docs** (siehe
`specification/public/scheduler.md`), **nicht** wie Recipes (Recipes haben
zusätzlich Bundled-Defaults in `classpath:/vance-defaults/recipes/`).

```
resolveWorkflow(tenantId, projectId, name) :=
  1. documents.find(path = "_vance/workflows/<name>.yaml", projectId = <project>)
  2. documents.find(path = "_vance/workflows/<name>.yaml", projectId = "_tenant")
  3. throw UnknownWorkflowException
```

**Keine Bundled-Workflows in `resources/`.** Bewusste Asymmetrie zu
Recipes: Recipes haben einen kanonischen Default-Pool (`default`, `arthur`,
`ford`), den die Engine immer braucht — also fail-fast geladen. Workflows
sind dagegen domain-spezifisch: jeder Tenant baut seine eigenen, ein
„Default-Workflow" macht keinen Sinn. Wer Beispiele teilen will, packt sie
in ein **Kit** (siehe §12.1).

Cascade-Pfad ist `_vance/workflows/<name>.yaml`, parallel zur
Scheduler-Konvention (`_vance/scheduler/<name>.yaml`). Im Project-Scope
sucht der Resolver erst `projectId = <current>`, dann fällt auf
`projectId = "_tenant"` (Tenant-Scope) durch. Hot-reloaded — jeder Resolve
liest aktuell aus Mongo, nicht aus Cache. Beim Workflow-Start (§7) wird
der gefundene YAML als Frozen-Snapshot ins `StartRecord` geschrieben,
spätere Document-Edits beeinflussen laufende Runs nicht.

### 12.1 Kit-Distribution

Workflows können in Kits verteilt werden — das Kit-System (siehe
`specification/public/kits.md`) packt beliebige Document-Pfade, und
`_vance/workflows/<name>.yaml` ist ein normaler Pfad. **Keine
Kit-Side-Special-Casing nötig** — derselbe Pfad, den der Resolver liest,
wird vom Kit-Installer geschrieben.

Pattern analog zu Scheduler-Kits:
- Kit-Repo enthält `documents/_vance/workflows/<name>.yaml`
- Kit-Install kopiert in den Project-Document-Layer
- Nächster `resolveWorkflow`-Call findet das frisch installierte Document

Es gibt **keinen** Workflow-Refresh-Endpoint (anders als bei Schedulern,
wo der Cron-Registry-Refresh nötig ist) — der Resolver liest pro Spawn
direkt aus Mongo, ein Kit-Install macht den Workflow sofort spawnbar.

## 13. Beispiel-Durchlauf — `pr_review_workflow`

Annahme: Start via `workflow_start(name="pr_review_workflow",
params={ pr_url: "..." })` aus einem Arthur-Recipe.

```
T+0      MagratheaWorkflowService.start
         ↓
         magrathea_journal.append(StartRecord, { name, version, params,
                                                     definitionYaml, startedBy })
         magrathea_tasks.insert({ stateName: "plan", status: PENDING, ... })

T+0.1    TaskClaimer auf Pod A
         ↓
         claim → status CLAIMED
         MagratheaProjectLane(projectId).submit(execute(task))

T+0.2    Executor: type=agent_task, recipe=jeltz
         ↓
         magrathea_journal.append(StateEnteredRecord, { state: "plan" })
         magrathea_journal.append(TaskStartedRecord, { state: "plan", type: agent_task,
                                                 subProcessId: <jeltz-spawn-id> })
         ThinkProcessService.create(recipe="jeltz", params={ prompt, schema })
         laneSubmit Jeltz, await DONE

T+2.5    Jeltz DONE, output: { risk: "low", focus_areas: [...] }
         ↓
         magrathea_journal.append(VarRecord, { key: "plan_output", value: { risk, ... } })
         magrathea_journal.append(TaskResultRecord, { state: "plan", outcome: "success" })
         evaluateTransitions(plan, success) → run_checks
         magrathea_tasks.update(task.id → status DONE)
         magrathea_tasks.insert({ stateName: "run_checks", status: PENDING, ... })

T+2.6    TaskClaimer claimt run_checks
         ↓
         Executor: type=script_task, run="npm test && npm run lint"
         magrathea_journal.append(TaskStartedRecord, ...)
         scriptEngine.exec(workdir, run, env, timeout=1800)

T+47s    Script exit 0
         ↓
         magrathea_journal.append(VarRecord, { key: "check_output", value: stdout })
         magrathea_journal.append(TaskResultRecord, { state: "run_checks", outcome: "success" })
         → review

T+47.1s  TaskClaimer claimt review
         ↓
         Executor: type=gate_task
         InboxItemService.create({ kind: APPROVAL, title: ..., body: ...,
                                   payload: { kind: "workflow.gate",
                                              workflowRunId, state: "review" },
                                   assignedToUserId: <resolved> })
         magrathea_journal.append(InboxRequestedRecord, ...)
         magrathea_tasks.update(task → runStatus: WAITING_INBOX)
         // Task bleibt CLAIMED auf diesem Pod, heartbeat alle 30s

T+47.5s  Pod A crasht
         ↓
         (60s später) ReclaimScanner findet Task mit stale heartbeatAt
         magrathea_tasks.update(task → status PENDING, claimedBy null)

T+108s   Pod B claimt
         ↓
         Executor erkennt: Inbox-Item existiert noch, runStatus war WAITING_INBOX
         → bleibt CLAIMED, setzt heartbeatAt, wartet weiter

T+3h     User antwortet "approve" in der Inbox
         ↓
         InboxAnswerHandler → workflow.gate-Routing
         → MagratheaWorkflowService.handleGateAnswer(runId, "review", approved=true)
         magrathea_journal.append(InboxAnsweredRecord, { outcome: "approved" })
         magrathea_journal.append(VarRecord, { key: "review_decision", value: "approved" })
         magrathea_journal.append(TaskResultRecord, { state: "review", outcome: "approved" })
         → merge
         magrathea_tasks.insert({ stateName: "merge", status: PENDING })

T+3h+1s  Executor: type=tool_task, tool="github.merge_pr"
         ↓
         contextToolsApi.invoke("github.merge_pr", { url })
         → success
         magrathea_journal.append(TaskResultRecord, { state: "merge", outcome: "success" })
         → done

T+3h+2s  Executor: type=terminal
         ↓
         magrathea_journal.append(StatusRecord(DONE), { finalState: "done", durationMs })
```

Wird ein einzelner State-Übergang als Mongo-Transaction durchgezogen
(Journal-Append + Task-Update + Next-Task-Insert), ist der Run gegen
Pod-Crashs konsistent.

## 14. Was diese Spec **nicht** löst

- **Cron-Scheduler.** `triggers.cron: "0 6 * * *"` ist im YAML erlaubt, wird
  aber in v1 nur ge-warned. Eigene Etappe nötig — pod-resilientes
  Cron-Tracking, Timezone-Handling, Catch-Up-Semantik bei Pod-Downtime.
- **Hook-getriggerte Workflows.** Erfordert `planning/archive/brain-hooks.md` als
  Voraussetzung. Danach trivial: `Hook` ruft `MagratheaWorkflowService.start`.
- **Webhooks von außen.** Erfordert ein Gateway-Modul mit Auth, Rate-Limit,
  Tenant-Routing. Außerhalb v1.
- **Cross-Project-Workflows.** Ein Workflow lebt im Scope eines einzelnen
  Projekts. Cross-Project-Orchestrierung (z.B. „starte Workflow X in
  Project B nachdem Workflow Y in Project A fertig ist") ist nicht
  vorgesehen — wer das braucht, baut eine Bridge mit zwei Workflows und
  einem Tool, das `workflow_start` cross-project ruft.
- **Inline-Recipe-Definitionen** im YAML (siehe §4.1). Tasks referenzieren
  nur Recipe-Namen.
- **Parallele Branches** (Fan-Out / Fan-In). Heute nur sequenzielle
  Transitions. Wer parallel will, startet mehrere Sub-Workflows und
  aggregiert manuell.
- **Workflow-Editor in der Web-UI.** Workflow-YAML wird per Document-Editor
  (existiert) gepflegt. Visueller State-Diagramm-Editor kommt später.
- **Versionierte Run-Migration.** Wenn eine Workflow-Definition geändert
  wird, laufen alle aktiven Runs auf ihrem Frozen-Snapshot weiter. Eine
  Re-Migration auf eine neue Definition ist nicht vorgesehen.
- **Cost-Aggregation pro Run.** `bounds.maxTotalCostUsd` braucht
  LLM-Resource-Management-Integration (`specification/public/llm-resource-management.md`
  §3). Hard-Cap in v1 erst nach dieser Integration, bis dahin nur Bookkeeping.

## 15. Implementation-Etappen

| Etappe | Inhalt | Voraussetzung |
|---|---|---|
| **W1** ✅ | Datenmodell — `vance-api/magrathea/*` (Enums + DTOs), `vance-shared/magrathea/*` (3 Mongo-Documents + 11 typisierte Journal-Records + 3 Repositories), Mongo-Indices inkl. partial-unique-Index für `TaskResultRecord`-Idempotenz. `mvn compile` grün. | — |
| **W2** ✅ | `MagratheaWorkflowLoader` mit Cascade Project → `_tenant` (kein Resource-Tier, Plan §12), YAML-Parser auf SnakeYAML mit Custom-`Resolver` für YAML-1.2-Boolean-Semantik (verhindert `on:` → `Boolean.TRUE`-Falle), Schema-Validation pro Resolve (Start-State existiert, Transition-Targets resolven, Task-Types bekannt, Catch-Error-Kinds bekannt, `else:` als Letztes in `transitions:`). 18 Unit-Tests (10 parse + 8 cascade-mock) grün. **Pebble-Render deferred** auf W5–W9 — Templates rendern beim Task-Execute, nicht beim YAML-Load. | W1 |
| **W3** ✅ | `MagratheaJournalService` (append, appendIfAbsent für TaskResultRecord-Idempotenz via `DuplicateKeyException`, typed readLast/readAll, inferred toRecord über stored FQN) + `MagratheaStateProjector` (full-replay → `MagratheaProcessDto`, status-only-Projection, vars-Map-Replay mit last-write-wins). 10 + 11 Tests grün. | W1 |
| **W4** ✅ | Uniform-Lifecycle End-to-End für `condition_task` + `terminal`: `MagratheaExpressionEvaluator` (SpEL mit Sandbox), `MagratheaCompletionEventBus` (Spring `ApplicationEventPublisher`), `MagratheaTaskContext` + `MagratheaTypeExecutor`-Interface, `ConditionTaskExecutor` (transitions in-order, else als last-row, success→nextStateOverride), `TerminalTaskExecutor` (outcome+result), `MagratheaTaskExecutor` (Type-Dispatch + TaskStartedRecord), `MagratheaProjectLane` + `MagratheaProjectLaneManager` (single-threaded per Projekt, `@PreDestroy`-Shutdown), `MagratheaTaskClaimer` (Spring-Scheduled-2s-Scan, atomic CAS Claim via `MagratheaTaskService`), `MagratheaTaskService` (Mongo-Datahoheit für `magrathea_tasks` — claim, markDone/Failed, setRunStatus), `MagratheaWorkflowService` (start mit Param-Defaulting/Validation, `@EventListener onTaskCompleted` → re-submit to Lane → `handleCompletion`: idempotente `appendIfAbsent`, VarRecord-Write, Terminal-Spezialfall mit StatusRecord+ResultRecord, Transition-Resolve via on/catch/nextStateOverride), `MagratheaWorkflowController` (REST `POST /workflows/{name}/start`). Conditional auf `vance.services.magrathea` durchgezogen. 27 vance-brain-Tests (11 SpEL + 4 Condition + 4 Terminal + 8 Service-State-Machine) grün. | W2, W3 |
| **W5** ✅ | `ScriptTaskExecutor` (delegiert an existierenden `ExecManager.submitTrackedAndRender`, mappt ExecJob-Status → workflow outcome: COMPLETED+exit0=success, COMPLETED+exit≠0=business_error, KILLED/RUNNING=timeout, FAILED/ORPHANED=technical_error); `ToolTaskExecutor` (ToolDispatcher.invoke mit synthetisiertem `ToolInvocationContext`, PermissionDeniedException=permission_error, ToolException=technical_error). `MagratheaTaskContext` um `startedBy` erweitert für Tool-Calls. `application-aitest.yaml` + brain `application.yml` mit `vance.services.magrathea: true`. Ai-Test `MagratheaConditionTerminalE2ETest` (Spring-Boot-Test mit MongoFixture, fährt zwei Workflow-Runs durch Cascade-Resolver → TaskClaimer → ProjectLane → ConditionTaskExecutor → TerminalTaskExecutor und prüft Projektion). 16 weitere Unit-Tests grün (8 Script + 8 Tool); Magrathea-Test-Stand 82 (43 vance-brain + 39 vance-shared). `script_task` ai-test verschoben auf W13 (braucht Workspace-RootDir-Setup das mit Kit-Import zusammenpasst). | W4 |
| **W5.5** | `MagratheaCompletionEventBus` (Spring `ApplicationEventPublisher`-Wrapper), `TaskCompletedEvent`, zentraler `onTaskCompleted`-Listener, Idempotenz via `journalService.appendIfAbsent` | W5 |
| **W6** ✅ | `AgentTaskExecutor` (spawnt ThinkProcess via `RecipeResolver.applyDefaulting` + `ThinkProcessService.create` + `ThinkEngineService.start`, linkt `subProcessId` an die Task vor start damit fast-finishing engines die WAITING_SUBPROCESS row sehen, returnt async `Optional.empty()`); `MagratheaSessionResolver` (lazy-system-session `_magrathea_<runId>` analog Scheduler-Pattern); `MagratheaThinkProcessCompletionListener` (`@EventListener` auf `ThinkProcessStatusChangedEvent`, lookup via `subProcessId`, CloseReason-Mapping DONE/AUTO_CLOSE→success, STALE→technical_error, STOPPED/ARCHIVED/USER_DELETE/ABANDONED→cancelled; Jeltz-Engine-spezifisch: parsed Wrapper aus letzter Assistant-Message für `success` boolean → success+data oder agent_error+lastInvalid+message). `MagratheaTaskService.linkSubProcess` + `findBySubProcessId` helper. 17 Unit-Tests (6 AgentTaskExecutor + 11 Listener) grün. Ai-Test mit echtem LLM verschoben — kostet API-Quota, kommt im W13-Kit-Import-Test mit Jeltz-Recipe. Test-Stand 99 (60 vance-brain + 39 vance-shared). | W5.5 |
| **W7** ✅ | `GateTaskExecutor` (parsed `inbox:`-Block aus YAML, validiert `kind` ∈ APPROVAL/DECISION/FEEDBACK, fallback-chain für `assignedTo` → `startedBy` → `@system`, baut `InboxItemDocument` mit `payload.kind = "workflow.gate"` + `workflowRunId/Name/State`, linkt via `taskService.linkInboxItem`, returnt async); `MagratheaInboxCompletionListener` (`@EventListener` auf `InboxItemAnsweredEvent`, filtert auf `payload.kind`, mappt AnswerOutcome × InboxItemType auf Workflow-Outcomes: APPROVAL→approved/rejected, DECISION→chosen-option, FEEDBACK→success, INSUFFICIENT_INFO→insufficient_info, UNDECIDABLE→undecidable, leitet `AnswerPayload.value` als output durch); `MagratheaTaskService.linkInboxItem` + `findByInboxItemId`. 17 Unit-Tests (8 Executor + 9 Listener) grün. Ai-Test `MagratheaGateE2ETest` mit zwei Szenarien (approved → success-Terminal, rejected → failure-Terminal) — fährt durch `inboxItemService.answer(tenantId, itemId, payload, ResolvedBy.USER)` als simulierter User-Input. Magrathea-Test-Stand 116 (77 vance-brain + 39 vance-shared). | W6 |
| **W8** ✅ | Refactor `MagratheaTimerDocument` auf `linkedTaskId` + `firedOutcome` (statt `targetState`); `MagratheaTimerService` (insert/findByLinkedTaskId/findPending/claimFire mit Optimistic-Version-CAS, deleteRun); `MagratheaDurations` (parser für ISO-8601 + Shortcuts `7d`/`4h`/`30m`/`45s`/`250ms`); `TimerTaskExecutor` (inserts Timer mit `firedOutcome="fired"`, linkt via `taskService.linkTimer`, async return; neuer `MagratheaTaskRunStatus.WAITING_TIMER`); `MagratheaTimerScanner` (`@Scheduled(5s)`, atomic claim via `claimFire`, publish `TaskCompletedEvent` für linked task mit timer's outcome); `GateTaskExecutor` erweitert um optionalen Timeout-Timer wenn `state.timeoutSeconds()` gesetzt — paralleler Completion-Pfad zum Inbox-Answer, race-safe über `appendIfAbsent` Idempotenz. 15 neue Unit-Tests (6 Durations + 4 Timer-Task + 5 Scanner) + 2 erweiterte Gate-Tests. Ai-Test `MagratheaTimerE2ETest` mit zwei Szenarien (timer_task feuert nach 2s → terminal, gate-timeout feuert nach 2s → catch.timeout → terminal). Magrathea-Test-Stand 133 (94 vance-brain + 39 vance-shared). | W7 |
| **W9** ✅ | `WorkflowCompletedEvent` (Spring app-event mit tenant/project/runId/name/status/result/parentRunId/parentState) — `MagratheaWorkflowService.handleCompletion` published bei TERMINAL via `ApplicationEventPublisher`; neue Constructor-Param `ApplicationEventPublisher`. `MagratheaWorkflowService.start`-Overload mit `parentMagratheaProcessId` + `parentState` — Werte landen im `StartRecord` für Audit + Listener-Lookup. `WorkflowTaskExecutor` (parses `workflow:` + `params:` aus YAML, ruft parent-linked start mit context.workflowRunId als parent, linkt sub-RunId an parent-task via `taskService.linkSubWorkflow`, async return; `@Lazy`-Inject von WorkflowService um Circular-Dep zu brechen). `MagratheaSubWorkflowCompletionListener` (`@EventListener` auf `WorkflowCompletedEvent`, ignoriert Top-Level-Runs, lookup parent via `findBySubWorkflowRunId`, DONE→success+result, FAILED/TERMINATED→failure, PAUSED/RUNNING→ignored). `MagratheaTaskService.linkSubWorkflow` + `findBySubWorkflowRunId`. 12 Unit-Tests (5 Executor + 7 Listener) grün. Ai-Test `MagratheaSubWorkflowE2ETest` mit Parent → Sub (Result `{answer:42, label:"ok"}`) → Capture via `storeAs:` → Condition-Routing → Terminal. Magrathea-Test-Stand 145 (106 vance-brain + 39 vance-shared). | W8 |
| **W10** ✅ | `MagratheaReclaimScanner` (`@Scheduled(60s)`, scannt nur **`status=CLAIMED AND runStatus=null`** Tasks mit staler `claimedAt` — WAITING_* Tasks bleiben unangetastet, weil ihre Listener pod-unabhängig completion-events publishen); 5min Grace-Window, max 3 attempts → `attemptCount` Limit; `MagratheaTaskService.reclaim(taskId)` mit Optimistic-Version-CAS (unset claimedBy/At/heartbeatAt/runStatus, status→PENDING, attemptCount unchanged — Scanner-Filter prüft das); `MagratheaTaskService.touchHeartbeat(taskId)` für künftige Long-Running-Sync-Executors; exhausted attempts → publish `TaskCompletedEvent(technical_error)` über den existierenden Event-Bus → normales handleCompletion fängt's via catch-Block. Graceful-Shutdown war bereits in W4 via `MagratheaProjectLaneManager.@PreDestroy` mit 10s drain. 5 Unit-Tests. Ai-Test `MagratheaReclaimE2ETest` mit zwei Szenarien: (1) Mongo-direkt manipulierte stale-CLAIMED row wird durch Scanner re-queued und vom live-pod fortgesetzt; (2) attemptCount=3 in dieselbe Lage → terminales `technical_error` Event, Run endet FAILED. Magrathea-Test-Stand 150 (111 vance-brain + 39 vance-shared). | W9 |
| **W11** ✅ | `retry`-Mechanik in `handleCompletion`: bei matching error-kind in `state.retry().on:` und `retryCount+1 < maxAttempts` → markFailed alte task + neue PENDING-Task im selben State mit `retryCount+1` und `nextAttemptAt = now + backoffSeconds`; sonst fall-through zur catch:-Resolution. Neuer `retryCount`-Feld auf `MagratheaTaskDocument` (state-level retry counter, distinct vom claim-level `attemptCount`). `catch`-Routing war seit W4 in `resolveNextState` (on: dann catch: nach MagratheaErrorKind), nur Tests waren fehlend. Bounds-Enforcement vor jedem Enqueue: `maxWallclockSeconds` (Vergleich gegen `journalService.firstCreatedAt(runId)`) und `maxTaskSpawns` (count TaskStartedRecord-Entries); überschritten → `writeRunFailed` mit Bounds-Reason. `maxTotalCostUsd` reserviert für LLM-Resource-Management-Integration (Plan §14). Neue `MagratheaJournalService`-Helper: `firstCreatedAt(runId)` und `count(runId, recordType)`. 7 neue Unit-Tests (`MagratheaWorkflowServiceRetryAndBoundsTest`): retry-with-room, fall-through-after-max, business_error-skips-retry, success-takes-on-block, maxTaskSpawns, maxWallclockSeconds, within-bounds. Ai-Test `MagratheaRetryCatchBoundsE2ETest` mit zwei E2E-Szenarien (catch-routing für tool_task-Failure, maxTaskSpawns kappt runaway-loop). Magrathea-Test-Stand 157 (118 vance-brain + 39 vance-shared). | W10 |
| **W12** ✅ | Agent-Tool `WorkflowStartTool` (`@Component` mit `vance-brain/tools/magrathea/`, `Tool`-Interface, schema mit `name` + optionalem `params`, deferred=true, labels [write,workflow,side-effect]) — propagates `MagratheaWorkflowException` und `MagratheaWorkflowParseException` als `ToolException`. WS-Variante: neuer `MessageType.WORKFLOW_START` Konstant; `MagratheaWorkflowStartRequest`/`MagratheaWorkflowStartResponse` Wire-DTOs (vance-api, mit `@GenerateTypeScript`); `WorkflowStartHandler` (WsHandler in `ws/handlers/`, validiert payload + bound session, ruft service, sendet Response oder typed-Error). REST-Erweiterung: `GET /workflows/runs/{runId}` (projection-Snapshot mit Tenant/Project-Cross-Check für Leak-Schutz) + `GET /workflows/runs?workflow=<name>` (newest-first Listing via journal StartRecord-Index, max 100, optionaler workflow-Filter). 8 Unit-Tests (`WorkflowStartToolTest`): happy path, params forwarding, missing project, missing name, non-map params, unknown workflow, YAML parse failure, metadata. Magrathea-Test-Stand 165 (126 vance-brain + 39 vance-shared). | W11 |
| **W13** ✅ | Kit-Fixture `qa/kits/workflow-kit/` mit `kit.yaml` + `documents/_vance/workflows/heartbeat-workflow.yaml` (condition_task → 2× terminal mit Branch-Result). Ai-Test `MagratheaKitImportTest` mit zwei `@Order`-Methoden: (1) REST-Kit-Install via `/admin/kits/{project}/install`, assertet `documentsAdded` enthält den Workflow-Pfad, dann ruft `workflow_start`-Tool in-process mit `tier=pro`, pollt Projector bis DONE, assertet `currentState=paid` + `result.branch=paid` + Journal-Sanity (StartRecord enthält frozen YAML, StatusRecord(DONE) vorhanden); (2) REST-Call auf `POST .../workflows/heartbeat-workflow/start` mit `tier=free`, dann `GET .../workflows/runs/{runId}` und assertet `status=DONE` + `currentState=free` + `result.branch=free` — beweist sowohl Kit→Resolver→Loader-Pfad als auch alle drei Trigger-Surfaces (Tool, REST POST, REST GET) gegen denselben kit-installierten Workflow. Bestätigt: keine Magrathea-spezifische Kit-Refresh-Mechanik nötig — Resolver liest pro `start()` aus Mongo. | W12 |
| **W14** ✅ | `workflow-author`-Skill im `vance-author`-Kit (`repos/vance-kits/kits/vance-author/documents/skills/workflow-author/SKILL.md`) mit KEYWORDS-Trigger (workflow, magrathea, state machine, gate task, condition task, retry block, bounds block, …), Tools `manual_list`+`manual_read`, manualPaths auf `manuals/workflow` + `manuals/shared`. Body in Markdown nach skill-author/recipe-author-Konvention: Default-Protocol (use case → states → task-types → transitions → retries/bounds → test), On-Demand-Manuals-Menü, Hard-Rules. Vier Manuals unter `documents/manuals/workflow/`: `workflow-anatomy.md` (top-level YAML, parameters, bounds, cascade, frozen snapshot, YAML-1.2-resolver), `task-types.md` (alle 8 Task-Types mit Beispielen, Sync/Async, Outcome-Tabelle), `transition-patterns.md` (Resolver-Reihenfolge, Outcome-Vokabular pro Type, retry × catch × condition, Pitfall-Patterns), `gate-design.md` (3 inbox-kinds, assignedTo-Fallback, criticality, timeout-Race-Semantik, payload-Schema, Pitfalls). | W13 |
| **W15** ✅ | `specification/public/workflows.md` (669 Zeilen) **ersetzt** die alte Marvin-Task-Tree-Template-Spec — die historische Idee ist in Marvin-Engine aufgegangen, der Begriff "Workflow" gehört jetzt dem Magrathea-State-Machine. 17 Sektionen: Begriffe, YAML-Schema (vollständiges PR-Review-Beispiel + Top-Level + Common-State-Felder + YAML-1.2-Boolean-Hinweis), Task-Types (alle 8 mit Beispiel + Outcome-Tabelle pro Typ), State-Übergänge (Resolver-Reihenfolge, ErrorKind-Vokabular, Retry-Mechanik), Lifecycle, Cascade, Frozen Snapshot, Trigger-Pfade (Tool/REST/WS + geplante Erweiterungen), Bounds, Tool-Permission-Cascade, Pod-Lane-Serialisierung, Reclaim&Heartbeat, Web-UI, Implementation-Hinweise (Mongo-Collections + Magrathea-Naming), Was-v1-nicht-macht, Offene Punkte, Vorgänger-Konzept (historischer Verweis auf Marvin-Templates). Header-Cross-Links auf kits, scheduler, recipes, jeltz, vogon, user-interaction. User-facing durchgehend "Workflow"; "Magrathea" nur in §14 (Implementation) und referenziert auf `planning/archive/workflow-service.md` für volle Implementations-Details. | W14 |

| **W16** ✅ | **Scheduler+Hook-Trigger nachgezogen** (auf User-Wunsch aus §8.4-Plan vorgezogen, Webhooks bleiben Aus-Scope mangels Event-Subsystem). Scheduler: `ResolvedScheduler.recipe` nullable + neues `workflow`-Feld, mutually exclusive im SchedulerLoader-Parser (`SchedulerParseException` bei beidem-oder-keinem); `SchedulerService.spawn` verzweigt via `cfg.isWorkflowTrigger()` auf neuen `spawnWorkflow`-Pfad, der `MagratheaWorkflowService.start` ruft, runId+name ins Event-Log payload schreibt und One-Shot-Trash-after-Fire respektiert; `ObjectProvider<MagratheaWorkflowService>` ist optional (graceful WARN wenn Magrathea inaktiv). Hooks: neuer `HookWorkflowClient` als Host-API-Channel, in `HookHostApi` als `workflows`-Feld exposed (JS: `workflows.start(name, params)`); `HookDispatcher` injiziert via `ObjectProvider`, baut Client beim Run-Setup; `LlmHookRunner` kennt neue Action-Verb `workflow.start`. Specs aktualisiert: `scheduler.md` §4 jetzt mit 4.1 Recipe-Pfad + 4.2 Workflow-Pfad, YAML-Schema-Block mit `recipe:`/`workflow:`-Alternative; `workflows.md` §8.4 + §8.5 mit konkreten Scheduler-/Hook-Trigger-Beispielen, §15 entfernt die Aus-Scope-Punkte. 12 neue Unit-Tests (8 `HookWorkflowClientTest` + 4 `SchedulerLoaderTriggerTest`), Mockito-Konstruktor-Fix in `JsHookRunnerTest`. **Aus Scope bleibt:** Webhooks (Event-Subsystem fehlt), parallele Branches.

## 16. Entscheidungen und offene Punkte

### Entschieden

- **Workflow ist KEIN ThinkProcess.** Harte Trennung. Kein dünner
  ThinkProcessDocument-Pointer. Workflow-Runs haben eigene Mongo-Collection
  und eigenen UI-Editor. Inbox-Items diskriminieren über
  `originKind: WORKFLOW_RUN` + `originWorkflowRunId` (§9).

- **Expression-Language = SpEL.** Spring Boot bringt's mit, Sandbox-fähig
  via abgeschalteter Type-Locator/Constructor-Resolver und whitelisted
  Method-Resolver (§6.5). Keine eigene Mini-Sprache.

- **Variablen via Journal-Records, kein separater State-Document.**
  Built-in Records typisiert (`StatusRecord`, `TaskResultRecord`,
  `InboxRequestedRecord`, …) analog Nimbus' Pattern; user-defined
  `storeAs:`-Variablen als generisches `VarRecord {key, value: JsonNode}`
  (§3.2.1). Status-Lookup analog Nimbus' `WorkflowContext.getStatus()` —
  letztes `StatusRecord`.

- **Tool-Permission Tenant → Projekt → Workflow.** Drei-Schichten-AND-
  Cascade, `denied` überschreibt jedes `allowed`, Default-Pool ohne
  Side-Effects (§7.1). Sub-Processes erben Workflow-Pool als Hard-Cap.

- **Workflow-Status für UI = Journal-Projection + Materialized View.**
  Primary-Source: Journal. Für Listen-Views (alle Runs eines Projekts
  mit Status) eine sekundäre `magrathea_processes`-Collection als Cache —
  vom `MagratheaStateProjector` nach jedem Journal-Append synchron
  upgedated, niemals als Source-of-Truth für Replay. Bei Inkonsistenz
  gewinnt das Journal. Dieselbe Trennung wie Nimbus zwischen Journal
  und projiziertem Status.

- **Naming = Magrathea** (siehe Header). Rechenmaschine aus Sub-Computern —
  strukturell identisch zum Workflow-Service, der Sub-Engines orchestriert.
  Java-Pakete `de.mhus.vance.brain.magrathea.*`. User-facing bleibt
  „Workflow" (YAML, Tool, REST, UI — siehe Naming-Konvention-Sektion am
  Header).

- **Uniformes Task-Lifecycle (status + event)** — alle Task-Types folgen
  demselben Lifecycle `PENDING → CLAIMED → STARTED → DONE/FAILED`. Pro
  Type unterscheidet sich nur, **wer** das terminale `TaskResultRecord`
  schreibt (synchroner Type-Executor vs. `@EventListener` auf
  Sub-Process-/Inbox-/Timer-/Sub-Workflow-Completion). Ein einziger
  Re-Entry-Pfad via `MagratheaCompletionEventBus` (§4.0, §6.4). Vermeidet
  Code-Duplikation und macht `workflow_task` zu einer weiteren
  Listener-Klasse statt eines neuen Patterns.

- **Sub-Workflow = blocking `workflow_task`** (§4.7). Spawn Sub-`MagratheaProcess`,
  `MagratheaSubWorkflowCompletionListener` reicht `ResultRecord` als Output
  zurück. Variable-Übergabe explizit über `params:` (kein impliziter
  Vererbungs-Mechanismus, analog `process_create_delegate`).

- **Idempotenz-Anforderung pro Task-Type** (§11.1) — Re-Claim nach
  Pod-Crash muss alle Type-Executor idempotent re-startbar machen. Engine
  liefert Lookup-Mechaniken (subProcessId, Inbox-Item-Key,
  Timer-Key, parent-task-key); für `script_task`/`tool_task` mit
  Side-Effects ist Workflow-Author-Verantwortung.

### Offen

- **Cross-Project-Globale-Locks.** Variablen leben pro Run, kein
  projekt-globaler Lock-Mechanismus. Wenn ein Workflow für „nur ein
  Deploy zur Zeit" sorgen muss, gibt es heute keine Mechanik — eine
  Project-Level-Lock-Collection wäre eine separate Etappe.

- **Cross-Pod-ThinkProcess-Termination.** §6.4 Ausnahme: ein
  ThinkProcess, der von `agent_task` gespawnt wurde, terminiert
  aktuell konstruktiv auf demselben Pod wie der Workflow (Projekt-Lane,
  §10). Wenn ThinkProcesses später cross-pod migrieren, braucht
  `MagratheaThinkProcessCompletionListener` einen Mongo-vermittelten
  Sync-Pfad (Skizze in §6.4).

- **`condition_task`-Fast-Path.** Heute schreibt auch ein 1-µs-Eval ein
  `TaskStartedRecord` + `TaskResultRecord`. Wenn Profiling Hot-Path-Cost
  zeigt, kann der `MagratheaTaskExecutor` für `condition_task` beide Records
  in einem einzigen Mongo-Write zusammenfassen. v1 verzichtet darauf
  — Uniformität geht vor Mikro-Optimierung.
