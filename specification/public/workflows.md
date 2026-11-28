# Vancetope — Workflows

> Ein **Workflow** ist eine projekt-scoped Automation: ein State-Machine-Plan aus typisierten Tasks (Agent / Shell / Script / Tool / Gate / Timer / Condition / Sub-Workflow / Terminal), der durch externe Auslöser gestartet wird und über append-only Journal-Records läuft. Workflows leben als YAML-Dokumente unter `_vance/workflows/<name>.yaml` im Document-Layer.
>
> Workflows sind **kein** Ersatz für Session-getriebene Chat-Engines (Arthur). Sie sind die Schicht *über* den Engines: sie spawnen Jeltz/Ford/Marvin als Sub-Tasks, evaluieren Bedingungen auf strukturierten Outputs, und überleben Session-Boundaries — manche Workflows laufen Wochen.
>
> **Vogon ist derselbe Runner mit anderer Bindung**: ein Lauf, der einer Session und einem Prozess gehört, statt nur einem Projekt. Eine Grammatik, ein Journal, zwei Betriebsarten — siehe §13a und [vogon-engine](vogon-engine.md).
>
> Jede Workflow-Definition ist deklarative Konfiguration. Bei jedem Start friert die Engine den vollständigen YAML als Snapshot in den Run ein — Edits am Source-Document beeinflussen laufende Runs nicht.
>
> Siehe auch: [kits](kits.md) | [scheduler](scheduler.md) | [events](events.md) | [recipes](recipes.md) | [jeltz-engine](jeltz-engine.md) | [vogon-engine](vogon-engine.md) | [user-interaction](user-interaction.md)

---

## 1. Begriffe

| Begriff | Was es ist |
|---|---|
| **Workflow-Doc** | YAML-Document unter `_vance/workflows/<name>.yaml` im Projekt oder im `_tenant`-Tenant-Scope. Dateiname (ohne `.yaml`) ist der Workflow-Name. |
| **Workflow-Run** | Eine laufende Instanz, identifiziert durch eine `workflowRunId` (volle 32-Hex-UUID, dash-stripped — eindeutig über alle Scopes). Persistiert als append-only Journal in der Mongo-Collection `magrathea_journal`. |
| **State** | Eintrag unter `states:` in der YAML. Trägt einen Task-Typ, eine optionale `storeAs:`-Variable, Transitions (`on:`/`catch:`) und ggf. einen Retry-Block. |
| **Task** | Eine Execution-Instanz eines State. Persistiert in der Mongo-Collection `magrathea_tasks` während sie pending/claimed/running ist. |
| **Outcome** | String, den eine Task am Ende produziert (`success`, `failure`, oder type-spezifisch wie `approved`, `business_error`, `timeout`, `fired`). Wird vom Transition-Resolver gegen `on:`/`catch:` gematched. |
| **Journal** | Append-only Audit-Trail aus typisierten Records (`StartRecord`, `StateEnteredRecord`, `TaskStartedRecord`, `TaskResultRecord`, `VarRecord`, `StatusRecord`, `ResultRecord`, …). Quelle der Wahrheit für jeden Run; alle Status-Sichten sind Projektionen. |
| **Frozen Snapshot** | Der vollständige YAML-Body, der beim `start()` in den `StartRecord` gespeichert wird. Laufende Runs lesen ausschließlich daraus. |

**Workflow ↔ Recipe ↔ Engine:** Engines sind Code (Arthur/Ford/Vogon/Marvin/Jeltz). Recipes sind benannte Engine-Konfigurationen. Workflows orchestrieren Tasks — manche dieser Tasks spawnen Recipes. Eine Workflow-State-Definition referenziert ein Recipe per Name; Inline-Recipe-Definitionen sind nicht erlaubt.

---

## 2. Workflow-YAML-Schema

```yaml
# _vance/workflows/pr-review.yaml

description: |
  Pull-Request-Review-Flow: Plan, Tests, Review-Gate, Merge.

version: "1"
start: plan

parameters:
  pr_url:    { type: string,  required: true }
  reviewer:  { type: string,  required: false, default: "@maintainers" }

bounds:
  maxTotalCostUsd:     10.0
  maxWallclockSeconds: 604800       # 7 Tage
  maxTaskSpawns:       100

allowedTools:
  - github.merge_pr
  - github.add_comment
  - web_search

tags: [pr, review]

states:
  plan:
    type: agent_task
    recipe: jeltz
    params:
      prompt: "Analyse PR ${params.pr_url}, identify risks, propose review plan."
      schema:
        type: object                  # Pflicht — Jeltz lehnt alles andere ab
        properties:
          risk:        { type: string, enum: [low, medium, high] }
          focus_areas: { type: array,  items: { type: string } }
    storeAs: plan_output
    timeoutSeconds: 600
    on:
      success: run_checks
    catch:
      agent_error: human_review

  run_checks:
    type: shell_task
    run: "npm test && npm run lint"
    dirName: workspace
    timeoutSeconds: 1800
    retry:
      maxAttempts: 2
      on: [technical_error, timeout]
      backoffSeconds: 60
    on:
      success: route
    catch:
      business_error: debug
      technical_error: escalate

  route:
    type: condition_task
    transitions:
      - if: "#state['plan_output']['risk'] == 'low'"
        to: merge
      - else: human_review

  human_review:
    type: gate_task
    inbox:
      kind: APPROVAL
      title: "PR ${params.pr_url} approve?"
      assignedTo: "${params.reviewer}"
      criticality: NORMAL
    timeoutSeconds: 604800
    storeAs: review_decision
    on:
      approved: merge
      rejected: plan
    catch:
      timeout: escalate

  merge:
    type: tool_task
    tool: github.merge_pr
    params:
      url: "${params.pr_url}"
    on:
      success: done
    catch:
      permission_error: escalate
      technical_error:  retry_or_abort

  debug:
    type: agent_task
    recipe: ford
    params:
      prompt: |
        Diagnose the failing checks and propose a fix.
        stderr: ${state.check_output.stderr}
    on:
      success: run_checks
      failure: escalate

  retry_or_abort:
    type: gate_task
    inbox:
      kind: DECISION
      title: "Merge tool kept failing — retry or abort?"
      options: [retry, abort]
    on:
      retry: merge
      abort: escalate

  done:
    type: terminal
    outcome: success
    result:
      summary: "${state.review_summary}"

  escalate:
    type: terminal
    outcome: failure
```

### 2.1 Top-Level-Felder

| Feld | Pflicht | Bedeutung |
|---|---|---|
| `$meta` | optional | Reservierter Header-Block des Document-Layers. Trägt `kind: vance-workflow` (§2.5). Vom Workflow-Parser ignoriert. |
| `description` | optional | Audit-Marker, in Web-UI-Listings sichtbar. |
| `version` | optional | Frei-String, landet in `StartRecord.workflowVersion`. |
| `start` | **ja** | Name des initialen States. Muss in `states:` existieren. |
| `parameters` | optional | Map von Caller-Param-Schemas. Permissive Pass-through: Caller-Params außerhalb des Schemas werden durchgereicht. |
| `bounds` | optional | Globale Schutzschienen pro Run (§9). |
| `allowedTools` | optional | Workflow-spezifische Tool-Whitelist; AND-kombiniert mit Project + Tenant-Pools (§10). |
| `tags` | optional | Audit-Labels. |
| `layout` | optional | **Nur für die Zeichnung.** Map State-Name → `[x, y]`, die linke obere Ecke des States im Diagramm (`plan: [120, 40]`, ganze Zahlen, ein 20er-Raster). Fehlt der Block, ordnet der Editor selbst an (§13.1). Die Engine liest ihn nicht; er steht im eingefrorenen YAML eines Laufs und die Run-Sicht zeigt damit die Anordnung des Autors. Ein Eintrag, der kein Zahlenpaar ist, wird übersehen. |
| `states` | **ja** | Map state-name → state-spec. Mindestens ein State, muss `start` enthalten. |

### 2.2 Gemeinsame State-Felder

| Feld | Bedeutung |
|---|---|
| `type` | Pflicht. Einer von `agent_task` / `shell_task` / `script_task` / `tool_task` / `gate_task` / `timer_task` / `condition_task` / `workflow_task` / `for_each_task` / `end` / `terminal`. |
| `description` | Audit-String. |
| `timeoutSeconds` | Task-level Timeout. Synchrone Typen (`shell_task`/`script_task`) blocken die Lane bis `waitMs`. Die asynchronen — `gate_task`, `agent_task`, `workflow_task` — haben nichts zu blocken und bekommen stattdessen einen parallelen Timer, den der Scanner mit Outcome `timeout` feuert (§5.4). Läuft der Timer zuerst, wird ein wartender `agent_task` zusätzlich abgeräumt: sein ThinkProcess wird geschlossen, damit kein Agent an einer Antwort weiterrechnet, die niemand mehr liest. Ein `workflow_task` lässt seinen Sub-Run weiterlaufen — einen Lauf von außen zu beenden braucht den Stop-Pfad, den es noch nicht gibt. |
| `storeAs` | Variable-Key. Bei nicht-null Output schreibt der Dispatcher einen `VarRecord(key, value)` ins Journal. |
| `on:` | Map outcome → next-state. Wird vom Resolver zuerst geprüft. |
| `catch:` | Map error-kind → next-state. Outcome als `ErrorKind`-Enum interpretiert (case-insensitive, dashes→underscores). |
| `retry:` | Spec mit `maxAttempts`, `on: [error-kinds]`, `backoffSeconds`. State-level Retry preempted die Resolver-Routing (§4.3). |
| `enterCounter:` | Name einer Variable, die bei **jedem** Eintritt in diesen State um 1 erhöht wird (§2.2a). |
| `resetCounters:` | Liste von Variablen, die beim Eintritt auf 0 gesetzt werden — vor `enterCounter`. |

### 2.2a Zähler — wie ein Plan seine Runden zählt

Eine Rückkante ist erst dann eine Schleife, wenn sie begrenzt ist. `enterCounter:` zählt Eintritte in einen State, `resetCounters:` setzt zurück. Beides sind **gewöhnliche Variablen** (`VarRecord` im Journal): lesbar als `#state['rounds']` in einer Condition, als `${state.rounds}` in einem Prompt, sichtbar in der Run-Sicht. Kein zweiter Zustandsbegriff, keine zweite Stelle zum Nachsehen.

```yaml
setup:
  type: condition_task
  resetCounters: [rounds]        # am State, der den Abschnitt BEGINNT
  transitions:
    - else: work

work:
  type: agent_task
  enterCounter: rounds
  ...

check:
  type: condition_task
  transitions:
    - if: "#state['rounds'] >= 5"
      to: escalate
    - else: work
```

**Der Reset ist nicht optional.** Ein rein monotoner Zähler ist beim zweiten Betreten desselben Abschnitts falsch — und das passiert, sobald ein `catch:` dorthin zurückroutet. Der Fehler ist still: der Plan gibt nach einer Runde auf statt nach fünf, und nichts sagt es.

Reihenfolge: erst `resetCounters`, dann `enterCounter`. Ein State, der einen Abschnitt beginnt *und* dessen erster Schritt ist, kann daher beides deklarieren und landet auf 1.

Nicht-numerische Werte (weil der Plan dieselbe Variable anderweitig benutzt) starten die Zählung neu, statt den Lauf zu killen — ein kaputter Zähler ist ein Plan-Bug zum Nachsehen im Journal, kein Grund, mitten im Lauf abzubrechen.

### 2.3 YAML-1.2-Boolean-Semantik

Der Workflow-Parser verwendet einen Custom-Resolver mit YAML-1.2-Boolean-Regeln: nur `true`/`false` werden coerced. Die barewords `on:`/`off:`/`yes:`/`no:` bleiben Strings — sonst würden SnakeYAML-Defaults (YAML 1.1) das `on:`-Transition-Block-Keyword in `Boolean.TRUE` umschreiben.

### 2.4 Dataflow — `${params.X}` / `${state.X}`

Jeder String-Wert in einer State-Spec darf Platzhalter tragen, die **unmittelbar vor** der Task-Ausführung aufgelöst werden (zentral im Dispatcher über die gesamte Spec-Map, bevor der Type-Executor sie sieht):

- `${params.<key>}` — ein Run-Parameter (aus `parameters:`).
- `${state.<key>}` — eine Variable, die ein **früherer** State via `storeAs: <key>` geschrieben hat. Verschachtelter Zugriff funktioniert: `${state.review.summary}`.

So fließen Daten von Task zu Task: eine Task schreibt ihren Output mit `storeAs`, eine spätere liest ihn per `${state.<key>}` in Prompt, Tool-Param, Gate-Titel/-Body oder Terminal-`result`. Ein fehlender Key löst zu einem leeren String auf (kein Crash). Werte ohne `${…}` bleiben unangetastet.

Das ist **verschieden** von der SpEL in `condition_task.transitions[].if` (`#state['k']` / `#params['k']`, §3.6) — SpEL evaluiert Bedingungen, `${…}` substituiert Text.

### 2.5 Dokument-Kind `vance-workflow`

Ein Workflow-Dokument trägt den Document-Kind **`vance-workflow`** — der erste Vertreter der `vance-*`-Kind-Familie, die Vance-eigene Konfigurationsdokumente typisiert (`vance-scheduler` ist umgesetzt — [scheduler](scheduler.md) §2a; künftig `vance-recipe`, …). Gesetzt wird er wie bei jedem YAML-Dokument über den reservierten `$meta`-Block am Dateianfang:

```yaml
$meta:
  kind: vance-workflow

start: plan
states:
  …
```

`YamlHeaderStrategy` spiegelt `$meta.kind` in das `kind`-Feld des Dokuments; der Workflow-Parser liest ausschließlich benannte Top-Level-Keys und ignoriert `$meta`. Bestandsdokumente ohne Header bleiben damit gültig — sie sind lediglich untypisiert.

**Kind und Ort sind unabhängig.** Der Kind sagt *was das Dokument ist*, der Pfad sagt *ob es aktiv ist*:

- Ein Dokument mit `kind: vance-workflow` ist überall im Projekt eine Workflow-Definition — als Entwurf, Vorlage oder archivierte Kopie — und wird überall gleich validiert.
- **Per Namen auflösbar** ist nur, was unter `_vance/workflows/<name>.yaml` liegt: nur dort greift die Cascade (§6). Alle namensbasierten Trigger (§8) — Tool, Scheduler, Ursahook, Sub-Workflow — finden einen Workflow ausschließlich dort. Der Pfad ist kein Bestandteil des Typs, und der Kind macht ein Dokument nicht startbar.
- **Direkt startbar** ist dagegen jedes Dokument, über den pfadbasierten Start (§8.7) — der Weg, den die Run-Sicht für „Dieses Dokument ausführen“ nimmt.

**Validierung.** Der `WorkflowKindHandler` (`vance-shared`, Package `magrathea`) delegiert an denselben Parser, den `start()` fährt (`MagratheaWorkflowLoader.parseYaml`) — ein Finding bedeutet also exakt das, was ein Start ablehnen würde: fehlendes `start:`/`states:`, unbekannter Task-Typ oder Error-Kind, Transition auf einen nicht deklarierten State. Der Handler ist **nicht** an `vance.services.magrathea` gekoppelt: der Kind bleibt auf jedem Pod bekannt und prüfbar, auch wo kein Workflow läuft. Sichtbar über `kind_validate`, `GET /brain/{tenant}/documents/validate` und den Auto-Check der Body-Write-Tools.
Der dritte Schreibpfad ist `doc_write` ohne `kind`: `WorkflowKindHandler.detectsPath` beansprucht genau die Pfade, die der Lader liest (`<prefix><name>.yaml`), sodass ein ungetypter Write als `vance-workflow` landet statt als `text` und die Validierung oben läuft.

---

## 3. Task-Types

Elf Typen, alle teilen sich dasselbe Lifecycle-Modell: jede Task produziert ein `TaskCompletedEvent` mit einem Outcome-String, das den Transition-Resolver triggert. Sync- vs. Async-Typen unterscheiden sich nur darin, **wer** das `TaskResultRecord` schreibt.

| Typ | Synchron? | Was er tut |
|---|---|---|
| `condition_task` | ja | SpEL-Branch-Match über `transitions:`-Liste. Setzt `nextStateOverride`. |
| `tool_task` | ja | Ruft `tool:` via Tool-Dispatcher. Output = Tool-Result-Map. |
| `shell_task` | ja (blockt Lane bis `timeoutSeconds`) | Shell-Command auf dem Runner des Projekts. Output = `{status, exitCode, stdout, stderr, durationMs}`. |
| `script_task` | ja (blockt Lane bis `timeoutSeconds`) | JS-Script via den Unified-Script-Executor (`ScriptActionExecutor`). Output = Script-Return-Value. |
| `terminal` | ja | Schreibt `StatusRecord(DONE/FAILED)` + optional `ResultRecord`. Keine Transitions. |
| `agent_task` | nein | Spawnt ThinkProcess via Recipe. Completion via ThinkProcess-Termination-Event. |
| `gate_task` | nein | Erzeugt Inbox-Item. Completion via Inbox-Answer-Event. |
| `timer_task` | nein | Plant Eintrag in `magrathea_timers`. Completion via Timer-Scanner. |
| `workflow_task` | nein | Spawnt Sub-Workflow. Completion via Sub-Run-Terminal-Event. |
| `for_each_task` | ja | Schleife über eine Liste im selben Workflow: entscheidet `each` (in den Körper) oder `done`, setzt das Element als Variable (§3.9). |
| `end` | ja | Ende des umgebenden Blocks, heute: eines Schleifendurchlaufs — schickt den Lauf zurück zur Schleife; kein weiterer Pfeil (§3.9). |

### 3.1 `agent_task`

```yaml
plan:
  type: agent_task
  recipe: jeltz
  params:
    prompt: "Analyse the PR ..."
    schema: { ... }
  storeAs: plan_output
  timeoutSeconds: 600
  on:
    success: run_checks
  catch:
    agent_error: human_review
```

`recipe:` ist Pflicht, wird über die normale Recipe-Cascade aufgelöst. `params:` landet als `engineParams` auf dem gespawnten ThinkProcess. Jeltz konsumiert `prompt`+`schema` direkt; Ford/Vogon/Marvin lesen Recipe-spezifische Felder.

**`params.prompt` wird zugestellt.** Nach dem `start()` schiebt der Executor den Prompt als `USER_CHAT_INPUT` in die Pending-Queue des gespawnten Prozesses — dieselbe Saat, die `SpawnActionExecutor` für `initialMessage` legt. Reaktive Engines brauchen das: sie warten auf eine Nachricht und würden sonst im Leerlauf stehen bleiben. Jeltz liest seinen Prompt aus `engineParams` und ignoriert die Queue.

**Keine Delegation im Schritt.** Der Executor nimmt `process_spawn` aus dem Tool-Surface des Agenten. Ein Agent, der eigene Worker aufmacht, baut einen zweiten Plan neben dem geschriebenen — unsichtbar im Diagramm, unsichtbar in der Run-Sicht, und an `bounds.maxTaskSpawns` vorbei, das Workflow-Tasks zählt und keine agenten-eigenen Prozesse. Fan-out gehört in den Workflow: weitere States oder ein `workflow_task`. Nebeneffekt, auf den das Abschluss-Kriterium unten angewiesen ist: ohne Delegation ist `IDLE` eindeutig „fertig" und nicht „ich warte auf mein Kind".

Outcome-Mapping:

- **Jeltz**: Wrapper-Parse aus letzter Assistant-Message. `success: true` → `outcome=success`, `output=data`. `success: false` → `outcome=agent_error`, `output=lastInvalid`.
- **Turn-Ende (alle anderen Engines)**: Nur Jeltz beendet sich selbst — Ford, Vogon, Marvin und Arthur enden einen Turn bei `IDLE` oder `BLOCKED` und warten auf die nächste Nachricht, die im Workflow nie kommt. Deshalb ist das **Ende des Turns** das Abschluss-Kriterium, nicht das Schließen des Prozesses: `RUNNING → IDLE` → `success`, `RUNNING → BLOCKED` → `needs_input`. Output ist jeweils die letzte Assistant-Message; den Prozess schließt Magrathea danach selbst. Entscheidend ist der **vorherige** Status: `INIT → IDLE` ist ein gestarteter Agent, der noch nichts getan hat, und darf nicht als Abschluss zählen.
- **Terminaler Close**: `DONE`/`AUTO_CLOSE` → `success`. `STALE` → `technical_error`. `STOPPED`/`ARCHIVED`/`USER_DELETE`/`ABANDONED` → `cancelled`.

**Urteile: `decide:` und `score:`.** Ein `agent_task`, dessen Zweck eine Beurteilung ist, kann deklarieren, wie seine Antwort gelesen werden soll. Die Lesung wird zum **Outcome**, also routet `on:` sie wie jeden anderen — kein zweites Verzweigungs-Vokabular.

```yaml
classify:
  type: agent_task
  recipe: ford
  params: { prompt: "Ist die Outline eindeutig, mehrdeutig oder widersprüchlich?" }
  decide:
    options: [unambiguous, ambiguous, contradictory]   # ohne options: [yes, no]
    maxCorrections: 2
  storeAs: clarity
  on: { unambiguous: write, ambiguous: ask_human, contradictory: rebuild }
```

```yaml
review:
  type: agent_task
  recipe: ford
  params: { prompt: "Bewerte. Antworte als JSON-Objekt mit score 0.0–1.0." }
  score:
    bands:
      - { atLeast: 0.7, outcome: approved }
      - { atLeast: 0.2, outcome: revise }
      - { default: true, outcome: rejected }
    maxCorrections: 2
  storeAs: review          # das ganze Objekt, nicht nur der Score
  on: { approved: publish, revise: writer, rejected: escalate }
```

Regeln:

- **Genau eines von beiden** pro State. Zwei Urteile aus einem Schritt würden sich um den Outcome streiten; wer beides braucht, schreibt zwei States.
- **Die Skala ist fest `[0.0, 1.0]`.** Eine Antwort außerhalb wird zurückgewiesen statt gemappt — sonst hieße `0.7` in jedem Plan etwas anderes. Der Score wird aus dem **letzten** JSON-Objekt der Antwort gelesen.
- **Bänder werden von oben nach unten gematcht**, das erste passende gewinnt. Also **absteigend** schreiben, `default:` zuletzt. Aufsteigende Schwellen oder ein `default:` vor anderen Bändern werden beim Laden des Plans abgelehnt — sonst liefe eine `0.9` still ins niedrigste Band, und der Plan routet anders als er sich liest.
- **`decide:` matcht ganze Wörter**, case-insensitiv, erstes Vorkommen gewinnt. „noise" ist kein „no". Zu einem Wort gehören auch `_` und `-`: `needs_work` ist **ein** Token, aus dem kein `work` gelesen wird.
- **Mis-geformte Antworten werden nachgefragt**, nicht bewertet: bis zu `maxCorrections` mal (Default 2) im **selben** Prozess, damit das Modell seinen eigenen Versuch und den Einwand sieht. Erst danach endet der State als `agent_error`. Ein Modell, das Prosa statt eines Tokens liefert, hat die Aufgabe nicht verfehlt — es hat die Frage missverstanden.
- **Kein passendes Band und kein `default:`** ist eine Autoren-Lücke, kein Modellfehler: der State endet als `agent_error`, Nachfragen könnte daran nichts ändern.

`needs_input` ist **kein** Error-Kind, sondern ein regulärer Outcome für `on:` — der Agent hat eine Rückfrage gestellt statt zu scheitern. Der Workflow routet sie typischerweise auf ein `gate_task`:

```yaml
  work:
    type: agent_task
    recipe: ford
    params:
      prompt: "…"
    on:
      success: review
      needs_input: ask_human
```

Vollständig wird das Muster mit einem FEEDBACK-Gate, das die Rückfrage (die letzte Assistant-Message, per `storeAs`) stellt und die Antwort in dieselbe Phase zurückgibt — die Antwort steht als `${state.<key>.text}` im nächsten Prompt, beim ersten Lauf leer. Eine Rückfrage auf ein Freigabe-Gate zu routen legt dem Menschen eine Frage zur Abnahme vor (so war `waterfall` bis 2026-10 verdrahtet):

```yaml
  work:
    type: agent_task
    recipe: ford
    params:
      prompt: |
        …
        Answer to your earlier question (empty on the first run):
        ${state.work_answer.text}
    storeAs: work
    on:
      success: review
      needs_input: ask_work
  ask_work:
    type: gate_task
    inbox: { kind: FEEDBACK, title: "The agent needs input", body: "${state.work}" }
    storeAs: work_answer
    on:
      success: work
```

Ein Ford-Agent liefert `needs_input` nur noch, wenn er feststeckt (Chat-Safety-Stop, [ford-engine §4](ford-engine.md)) — eine Antwort ist `success`.

Sub-ThinkProcesses laufen in einer dedizierten System-Session `_magrathea_<runId>` analog zum Scheduler-Pattern.

### 3.2 `shell_task` & `script_task`

Zwei getrennte Task-Typen — historisch war `script_task` shell-only; die JS-Ausführung ist inzwischen ein eigener Typ, und der Shell-Executor heißt jetzt `shell_task` (Rename in `MagratheaTaskType`, symmetrisch zu `trigger-actions.md` §4).

**`shell_task`** — Shell-Command auf dem Runner:

```yaml
run_checks:
  type: shell_task
  run: "npm test && npm run lint"
  dirName: workspace
  timeoutSeconds: 1800
  on:
    success: review
  catch:
    business_error: debug
    technical_error: escalate
```

Delegiert an den Runner des Projekts (`exec.start`/`exec.status`). `dirName:` referenziert ein RootDir auf dem Runner; fehlt es, legt der Task eines für die Dauer des Befehls an. Hat das Projekt keinen Runner (auch keinen zentralen Fallback), endet der Task mit `technical_error` (`unavailable`). Output = `{status, exitCode, stdout, stderr, durationMs}`.

Outcome-Mapping:

| ExecJob-Status | exitCode | Workflow-Outcome |
|---|---|---|
| `COMPLETED` | `0` | `success` |
| `COMPLETED` oder `FAILED` mit Exit-Code | `≠0` | `business_error` (das Kommando hat „nein“ gesagt) |
| `KILLED` | — | `timeout` (Watchdog-Kill) |
| `RUNNING` | — | `timeout` (waitMs exhausted) |
| `FAILED` ohne Exit-Code / `ORPHANED` | — | `technical_error` (das Kommando konnte nicht laufen) |

**`script_task`** — JS-Script via den Unified-Script-Executor (`ScriptActionExecutor`, derselbe Pfad wie Script-Trigger-Actions — siehe `trigger-actions.md` §4.4):

```yaml
transform:
  type: script_task
  source: document          # document | workspace
  path: _vance/scripts/transform.js
  dirName: workspace        # optional Workspace-RootDir
  timeoutSeconds: 120
  on:
    success: next
  catch:
    technical_error: escalate
```

Der Script-Return-Value ist der Task-Output (via `storeAs` lesbar). Outcomes: `success` / `technical_error`.

### 3.2a Trigger im Service-Katalog

Der Katalog ist **eine Quelle mit zwei Konsumenten**: `tool_task` liest die Tools, Hooks (Events) lesen `triggers:`. Ein Trigger ist
eine **Vorlage**, nichts daran läuft von selbst:

```yaml
triggers:
  - name: push
    description: { en: "A push to a repository" }
    mode: webhook                 # webhook (Default) | poll
    handler: github               # optional: SPI-Klasse für das, was sich nicht deklarieren lässt
    event:                        # webhook: womit der erzeugte Event beginnt (auth.signature, idempotencyHeader, rateLimit, reply, …)
      auth: { signature: { header: X-Hub-Signature-256, secretSetting: webhook.github.secret, prefix: "sha256=" } }
      idempotencyHeader: X-GitHub-Delivery
    subscribe:                    # optionales Paar: Aufrufe, die die URL beim Anbieter an- und abmelden
      tool: github_rest__repos_create_webhook
      params: { owner: "…", repo: "…", config: { url: "${url}", secret: "${secret}", content_type: json } }
      idFrom: json.id             # wo im Ergebnis die ID der Registrierung steht
    unsubscribe:
      tool: github_rest__repos_delete_webhook
      params: { hook_id: "${subscription}" }
    inputs:                       # was die Person beim Einschalten sagt; verfügbar als ${input.<name>}
      - { name: owner, description: { en: "Repository owner" } }
      - { name: repo,  description: { en: "Repository name" } }
    payloadSchema: { type: object }
  - name: new-message
    mode: poll                    # statt eines Events entsteht ein Scheduler
    poll:
      tool: slack_rest__conversations_history
      schedule: "0 0/5 * * * *"      # Quartz-Cron mit Sekunden, wie der Scheduler
      params: { channel: "C0123", oldest: "${cursor}" }
      itemsFrom: json.messages       # Liste im Ergebnis (Default json)
      idFrom: ts                     # ID eines Eintrags (Default id)
      cursorFrom: json.latest        # optional: Wert, den der nächste Abruf als ${cursor} bekommt
      initial: skip                  # skip (Default) | all
```

**Eingaben (`inputs:`).** Was der Dienst nicht wissen kann — ein Kanal, ein Repository — fragt der Trigger beim Einschalten ab
(`name`, `description`, `required`, Default true). Verfügbar als `${input.<name>}` in der Event-Vorlage, in `subscribe`/`unsubscribe` und
in `poll.params`. Fehlende Pflichteingaben und unbekannte Namen werden abgelehnt (ein Tippfehler im Namen ließe den Wert sonst still
ungenutzt). Sie stehen im erzeugten Event unter `inputs:` (die Abmeldung braucht sie wieder) bzw. in den Parametern von `catalog_poll`.

**Tool-Namen.** `tool:` nennt eine Operation entweder vollständig (`slack_rest__conversations_history`) oder kurz
(`conversations_history`). Kurz wird gegen die installierten Packs aufgelöst, die der Eintrag beschreibt (`match`), denn der Name, unter dem
ein Operator ein Pack installiert hat, ist seine Sache; fehlt die Operation, heißt es „is its tool pack installed?“.
Ein Eintrag, der Packs **nach Typ** beschreibt, hat mehrere mögliche Packs; welches gemeint ist, sagt der Trigger über eine Eingabe: `poll.tool` darf
Platzhalter tragen (`${input.pack}__list_messages`), und die Eingabe `pack` nennt den Namen des Packs. Der Trigger `new-mail` des Eintrags `imap` nutzt das
(Standardordner des Postfachs, ungelesene Mails, `idFrom: messageId`; eine Mail wird einmal übergeben, auch wenn sie ungelesen bleibt).

Platzhalter in den `params`: `${url}` (öffentliche URL des Events aus `vance.web.public-base-url`), `${secret}`, `${event}`, beim
Abmelden `${subscription}` (die ID aus `idFrom`).

**Polling.** Ein Poll-Trigger erzeugt zwei gewöhnliche Dokumente, die der Nutzer danach frei bearbeitet: einen **Workflow** `_vance/workflows/<name>.yaml` und einen **Scheduler** `_vance/scheduler/<name>.yaml` (`overlap: skip`, Tags `catalog` und `<service>/<trigger>`), der ihn startet. Es gibt keinen versteckten Hilfs-Workflow. Der Workflow hat sechs States:

```yaml
start: poll
states:
  poll:                                # fragt den Anbieter (nur lesend): neue Einträge + pending
    type: tool_task
    tool: catalog_poll
    params: { name: <name>, from: <service>/<trigger>, inputs: {…} }
    storeAs: polled
    retry: { maxAttempts: 3, on: [rate_limited, unavailable], backoffSeconds: 30 }
    on: { success: each }
  each:                                # die Schleife (§3.9) über die neuen Einträge
    type: for_each_task
    items: "${state.polled.items}"
    on: { each: handle, done: commit }
  handle:                              # der Körper — das ist der Teil des Nutzers; der Eintrag steht in ${state.item}
    type: agent_task
    recipe: ford
    params: { prompt: "Handle this new entry from <service>/<trigger>:\n${state.item}" }
    on: { success: next }
    catch: { agent_error: next, technical_error: next, timeout: next }
  next:                                # das Ende des Körpers (§3.9): zurück zur Schleife
    type: end
  commit:                              # erst jetzt wird der Zustand geschrieben
    type: tool_task
    tool: catalog_poll_commit
    params: { name: <name>, pending: "${state.polled.pending}" }
    on: { success: done }
  done: { type: terminal, outcome: success }
```

Nennt der Aufruf einen vorhandenen **Ziel-Workflow**, der einen Eintrag schon bearbeitet, wird `handle` stattdessen ein `workflow_task` auf ihn (`params.payload: "${state.item}"`, `on: { success: next, failure: next }`) — derselbe Workflow kann dann Webhook und Poll bedienen. Ein Eintrag, der scheitert, wird übersprungen (`catch` bzw. `failure` führen zum `end`), damit der Tick trotzdem committet; ohne diesen Weg bliebe der Lauf stehen und derselbe Eintrag käme bei jedem Tick wieder. Nimmt man die `catch`-Zeile heraus, hält ein Fehler den Lauf an.

Erst das Commit schreibt den Zustand (`_vance/trigger-state/<name>.yaml`: die letzten 1000 IDs und der Cursor) — stirbt ein Tick dazwischen, wird er wiederholt und ein Eintrag kommt **mindestens einmal**, nicht womöglich nie. Der erste Abruf ist eine Grundlinie (`initial: skip`): er merkt sich, was da ist, und liefert nichts; die ganze Geschichte eines Dienstes soll keinen Lauf pro Eintrag auslösen. Eine Fehlerantwort des Anbieters (`ok: false`) gibt `catalog_poll` unverändert zurück, damit das `tool_task` sie sortiert (429 → Wiederholung mit `Retry-After`, 401 → keine). Ein Eintrag, der älter ist als die 1000 gemerkten IDs, würde erneut geliefert.

Weil Workflow und Scheduler gewöhnliche Dokumente sind, **entfernt `DELETE …/workflow-triggers/{name}` nur den Scheduler und den Zustand**: der Workflow bleibt, denn er ist nach der ersten Änderung Arbeit des Nutzers. Der Scheduler zeigt direkt auf den Workflow, deshalb erscheint der Poll-Trigger im Editor als Quelle dieses Workflows (§13.1).

Geprüft beim Laden: eindeutige Namen, bekannter `mode`, `subscribe`/`unsubscribe` nur zusammen (eine Anmeldung, die sich nicht
entfernen lässt, ist ein Leck), `poll` braucht `tool` und `schedule` und schließt `event`/`subscribe` aus. Ausgeliefert wird die Liste mit
dem Katalog des `workflow-tools`-Endpunkts. Daraus einen Event machen: `events.md` §2a. Plan: `planning/integrations-catalog-trigger.md`.

### 3.3 `tool_task`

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
    technical_error: retry_or_abort
```

Direkt-Aufruf via `ToolDispatcher`. Der Tool-Invocation-Context trägt `tenantId`/`projectId`/`userId=startedBy`, aber `sessionId`/`processId` sind null — Tools, die diese brauchen, müssen defensiv validieren.

Outcome: `success`, `permission_error` (PermissionDeniedException) und die Fehlerarten aus §4.2 — ein Fehlschlag wird nach HTTP-Status eingeordnet (`rate_limited`, `auth_error`, `not_found`, `unavailable`, sonst `technical_error`/`business_error`).

**Welche Tools gibt es, und was kommt zurück?** `GET /brain/{tenant}/project/{project}/workflow-tools` (Project READ) listet
die Tools, die ein `tool_task` aufrufen kann, **gruppiert nach Service** (`ToolServiceDto`: `service`, `tools`), jedes
als `ToolSpec` mit `paramsSchema` (was hinein geht) und `outputSchema` (was zurückkommt). Das ist die Grundlage für einen
Editor, der „Tool wählen, Parameter ausfüllen, in das Ergebnis greifen“ anbietet, und für Slart. Gelesen wird aus
demselben Dispatcher, durch den der `tool_task` ruft — was gelistet ist, läuft auch; es gibt keine zweite Liste zu
pflegen. Tools, die ein `tool_task` ablehnt (an eine Engine-Rolle gebunden), fehlen. Ob der Aufrufer ein Tool benutzen
**darf**, entscheidet erst der Aufruf.

- **`outputSchema` beschreibt das Ergebnis, wie der Workflow es sieht** — die Map, die `storeAs:` behält und in die
  `${state.x.…}` greift. Bei einem **REST-Pack** ist das der Umschlag `{ status, ok, headers, body, json }`; `json` trägt
  das Schema der 2xx-Antwort der Operation aus der OpenAPI-Spec (200 und 201 zuerst, nur JSON-Bodies) und fehlt, wenn die
  Spec keines nennt. Der Umschlag selbst ist immer bekannt. Bei einem **MCP-Tool** ist es `{ structuredContent, isError }`;
  `structuredContent` hat das `outputSchema`, das der Server in `tools/list` angibt (optional im Protokoll — ohne es bleibt
  das Schema leer).
- **`service`** ist das Pack (REST, MCP), zu dem das Tool gehört; Tools ohne Service stehen unter dem Namen ihrer
  Quelle.
- **Service-Katalog.** Jede Gruppe trägt, wenn es einen Eintrag gibt, `catalog` (`ServiceCatalogDto`): Titel und Beschreibung in der
  gewünschten Sprache (`?lang=`, Rückfall Englisch), Icon (`icon:` — der Name eines Icons aus dem UI-Vokabular oder der Pfad eines Logos unter `_vance/webui/`, etwa `icons/jira.svg`, siehe webui-assets), die **Anmeldung** (`loginProvider`, ob der Aufrufer sie hat: `connected`,
  und das Manual dazu) und **Highlights** — die Operationen, zu denen man zuerst greift, mit dem vollen Tool-Namen, einer Zeile
  Beschreibung und einem Beispiel der Parameter, von dem ein Formular ausgehen kann. Ein Highlight, das das Pack nicht anbietet,
  entfällt. Der Katalog ist **keine zweite Liste der Tools**: Tools, Parameter und Ergebnisse kommen aus den Packs; ein Eintrag
  beschreibt nur den Dienst und zeigt auf Operationen. Ein Dienst ohne Eintrag erscheint trotzdem, nur ohne Beschreibung.
  Einträge sind Dokumente `_vance/service-catalog/<name>.yaml` im üblichen Cascade (mitgeliefert → Tenant → Projekt; innen gewinnt
  nach Namen), also beschreibt ein Tenant seine eigenen Integrationen auf dieselbe Weise. Mitgeliefert sind `jira` (Anmeldung
  `atlassian`) und `slack` (Anmeldung `slack`; die REST-Tools nehmen das Token als Parameter, das Beispiel zeigt
  `{{secret:user:oauth.slack.access_token}}`). `match:` nennt die Pack-Namen — `jira` trifft `jira` und `jira_rest`. Ein Eintrag kann statt der Namen einen **Typ** nennen (`type: imap_mailbox`): er beschreibt dann jedes Pack, das aus diesem Server-Tool-Typ
  gemacht ist, **gleich wie der Operator es genannt hat** (`sales`, `support`) — erkannt am Label `<typ>:<pack>`, das die Tools eines solchen Packs
  tragen. Dafür melden die Mail-Packs (`imap_mailbox`, `smtp_sender`) ihren Pack-Namen als `service`; in der Palette bilden sie also je eine eigene
  Gruppe statt in der großen Gruppe `server` zu stehen. Mitgeliefert sind `imap` (Highlights `list_messages`, `preview_message`, `get_message`,
  `set_seen`, `move_message`; Trigger `new-mail`) und `smtp` (`send_message`).
- **Unbekannt ist erlaubt.** Ein Tool, das sein Ergebnis nicht beschreibt, listet ohne `outputSchema`; der Editor fällt auf
  ein freies Feld zurück. Eingebaute Tools deklarieren es nach und nach selbst — ein neues Tool braucht keinen
  Katalogeintrag.

### 3.4 `gate_task`

Pause auf einem User-Inbox-Item. Drei Varianten:

```yaml
review:
  type: gate_task
  inbox:
    kind: APPROVAL                # APPROVAL | DECISION | FEEDBACK
    title: "Approve?"
    body: "${state.summary}"
    assignedTo: "@maintainers"    # oder ein User-Name oder Tag
    criticality: NORMAL           # LOW | NORMAL | CRITICAL
    tags: [pr-review]
    options: [approve, reject]    # nur für DECISION
  timeoutSeconds: 604800          # optional: paralleler Timeout-Timer
  storeAs: review_decision
  on:
    approved: merge
    rejected: plan
  catch:
    timeout: escalate
```

**`assignedTo`-Fallback:** Spec-Wert → `startedBy` → `"@system"`.

**Outcome-Mapping nach Answer-Outcome × MaximegalonType:**

| Type \ Answer | DECIDED | INSUFFICIENT_INFO | UNDECIDABLE |
|---|---|---|---|
| APPROVAL | `approved`/`rejected` (aus `value.approved` bool) | `insufficient_info` | `undecidable` |
| DECISION | `<chosen option>` (aus `value.chosen` string) | `insufficient_info` | `undecidable` |
| FEEDBACK | `success` (text in `value.text`) | `insufficient_info` | `undecidable` |

Das Inbox-Item trägt `payload.kind = "workflow.gate"` als Diskriminator plus `workflowRunId`, `workflowName`, `workflowState` für die UI.

**Timeout-Mechanik:** wenn `timeoutSeconds:` gesetzt ist, legt der Executor zusätzlich zum Inbox-Item einen Timer-Eintrag mit `firedOutcome = "timeout"`. Zwei race-Pfade konkurrieren:

- User antwortet zuerst → Inbox-Listener fires Outcome → Timer-Fire wird später durch `appendIfAbsent`-Idempotenz verworfen.
- Timer fires zuerst → `outcome=timeout`, Run advanced via `catch.timeout:`. Subsequente User-Antwort landet noch im Inbox, der Run reagiert aber nicht mehr.

### 3.5 `timer_task`

```yaml
wait_for_feedback:
  type: timer_task
  duration: "7d"
  on:
    fired: send_reminder
```

`duration:` parser-Format: ISO-8601 (`P7D`, `PT5M30S`) oder Shortcuts (`7d`, `4h`, `30m`, `45s`, `250ms`).

Outcome: immer `fired`. Timer fallen nicht aus — der Scanner-Pfad ist deterministisch.

### 3.6 `condition_task`

```yaml
route_by_risk:
  type: condition_task
  transitions:
    - if: "#state['plan_output']['risk'] == 'low'"
      to: merge
    - if: "#state['plan_output']['risk'] == 'high'"
      to: review
    - else: triage
```

Reine SpEL-Evaluation. Erste matchende Regel gewinnt; `else:` muss als letzte Regel stehen (Loader-Validation).

SpEL-Variablen:

- `#state['<key>']` — Workflow-Variablen aus vorherigen `storeAs:`-Writes.
- `#params['<key>']` — Caller-Params (gesetzt beim `start()`).
- `#tasks['<state>']['output']` — reserviert für künftige Nutzung.

Sandbox: `T(...)`, `new ...` und Method-Calls sind blockiert. Operatoren `==`, `!=`, `<`, `<=`, `>`, `>=`, `&&`, `||`, `!`, `in {...}`, `matches '<regex>'`, ternary `? :`, Elvis `?:` sind erlaubt.

### 3.7 `workflow_task`

```yaml
build_subprojects:
  type: workflow_task
  workflow: build-and-test
  params:
    repo_url: "${state.repo_url}"
  storeAs: build_result
  timeoutSeconds: 3600
  on:
    success: deploy
  catch:
    failure: escalate
```

Spawnt einen Sub-Run und wartet auf dessen Terminal. Variable-Übergabe:

- **Eingehend** (Parent → Sub): nur über `params:`. Kein impliziter Vererbungs-Mechanismus.
- **Ausgehend** (Sub → Parent): der Terminal-State des Sub-Runs schreibt `ResultRecord(result)`. Der Parent capturet das via `storeAs:`.

Parent-Identity (`workflowRunId`, `state-name`) wird in `StartRecord.parentMagratheaProcessId` + `parentState` des Sub-Runs persistiert — Audit-Chain durch beliebig tiefe Verschachtelung.

Outcome: `success` (Sub `DONE`), `failure` (Sub `FAILED`/`TERMINATED`).

#### 3.7a For-Each: `items:`

> Für eine Schleife **im selben Workflow** — der Körper sind States dieses Dokuments, kein zweites — gibt es `for_each_task` (§3.9). `workflow_task` mit `items:` bleibt für „führe einen anderen, wiederverwendbaren Workflow je Element aus“.

Mit `items:` startet der State **pro Element einen Sub-Run** — Fan-out gehört in den Workflow (§3.1), und ein
Sub-Run je Element liefert Journal, Eintrag in der Run-Sicht (als Unterlauf von diesem State) und Debugbarkeit
ohne neue Mechanik.

```yaml
handle_each:
  type: workflow_task
  workflow: handle-one              # der Sub-Workflow für ein Element
  items: "${params.tickets}"        # eine Liste (typisiert, siehe unten)
  as: ticket                        # Parametername des Elements, Default: item
  params: { channel: "#ops" }       # gilt für jedes Element
  onItemError: continue             # fail (Default) | continue
  maxItems: 50                      # Default 100, harte Grenze 1000
  storeAs: handled
  on:
    success: report
```

- **Reihenfolge:** die Elemente laufen **nacheinander**; das nächste startet, wenn der Sub-Run des vorigen
  endet. (Parallelität ist ausdrücklich nicht Teil von v1 — sie hängt an der Projekt-Lane.)
- **Eingang pro Element:** `params:` plus der Name aus `as:` (das Element, mit seiner Struktur), `index`
  (ab 0) und `count` (Anzahl der Elemente). Die Namen `index` und `count` sind fest; ein gleichnamiger Eintrag
  in `params:` wird überschrieben.
- **Ergebnis:** `storeAs:` bekommt eine **Liste** der Sub-Run-Ergebnisse in der Reihenfolge der Elemente.
- **Fehler:** bei `onItemError: fail` beendet der erste fehlgeschlagene Sub-Run den State mit `failure`
  (die späteren Elemente laufen nicht). Bei `continue` laufen alle Elemente; an der Stelle eines
  fehlgeschlagenen steht `{ "failed": true, "message": "…" }`, und der State endet `success`.
- **Leere Liste:** der State endet sofort `success` mit der Ergebnisliste `[]`.
- **Fehler im Eingang:** ist `items:` keine Liste oder länger als `maxItems`, endet der State mit `failure`,
  ohne dass ein Sub-Run startet.
- **Stop:** ein Stop des Parent-Laufs beendet den gerade laufenden Sub-Run; weitere Elemente starten nicht.
  Eine **Pause** hält die schon laufende Reihe **nicht** an — sie ist keine Task des Parent, ihre Sub-Runs
  starten weiter (bekannte Grenze von v1).
- **Typisierte Platzhalter:** in `params:` und `items:` eines `tool_task` oder `workflow_task` behält ein Wert, der
  genau aus einem Platzhalter besteht (`"${state.list}"`), seinen **Typ** — Liste, Objekt, Zahl, Boolean — statt zu
  Text zu werden. Überall sonst (Prompts, Titel, Bodies) bleibt ein Platzhalter Text. Der Zugriff auf
  Listenelemente geht mit `${state.items[0]}` (feste Indizes; ein dynamischer Index wird nicht ausgewertet).

### 3.8 `terminal`

```yaml
done:
  type: terminal
  outcome: success                # success | failure (Default success)
  result:
    summary: "..."
```

Endknoten. Schreibt:
- `StatusRecord(DONE)` wenn `outcome: success`, `StatusRecord(FAILED)` sonst.
- `ResultRecord(state, result)` wenn `result:` gesetzt.
- Bei Sub-Workflows: triggert `WorkflowCompletedEvent` an den Parent.

Mehrere Terminal-States sind erlaubt und üblich — typische Namen: `done`, `merged`, `escalated`, `aborted`.

### 3.9 `for_each_task`

Eine Schleife über eine Liste, **im selben Workflow**: der Körper der Schleife sind gewöhnliche States dieses Dokuments, im Diagramm ein Pfad, der zur Schleife zurückführt.

```yaml
handle_all:
  type: for_each_task
  items: "${state.polled.items}"    # eine Liste; ein reiner Platzhalter behält seinen Typ
  as: message                       # Name des Elements, Default item
  maxItems: 100                     # Default 100, harte Grenze 1000
  collect: "${state.reply}"         # optional: was ein Durchlauf an die Ergebnisliste gibt
  storeAs: handled                  # die Liste der gesammelten Werte (nur mit collect)
  on:
    each: handle                    # der erste State des Körpers — für jedes Element
    done: report                    # nach dem letzten Element, auch bei einer leeren Liste

handle:
  type: agent_task
  recipe: ford
  params: { prompt: "Beantworte: ${state.message.text}" }
  storeAs: reply
  on:
    success: next                   # das Ende des Körpers
  catch:
    agent_error: next               # ein Element, das nicht geht, wird übersprungen

next:
  type: end                         # zurück zur Schleife: das nächste Element
```

**`each` und `done` sind gewöhnliche Outcomes** in `on:`. Resolver, `catch:` und `retry:` arbeiten wie überall; der Loader verlangt beide Ausgänge und weist `on: each` auf den Loop selbst zurück (der Körper wäre leer). Der State führt nichts aus — wie `condition_task` entscheidet er nur, wohin es weitergeht, ist synchron und blockt die Lane nicht; `timeoutSeconds:` hat bei ihm keine Wirkung.

**Der Körper** ist nirgends deklariert, er ergibt sich aus den Pfeilen: alle States, die von `each` aus erreichbar sind, ohne den Loop-State zu durchlaufen (`on:`, `catch:` und `transitions:` zählen).

**Das Ende des Körpers: `end`.** Ein State `type: end` beendet einen Durchlauf, so wie `terminal` den Lauf beendet: er führt nichts aus, hat **keinen** `on:` und kein `catch:` (der Loader weist beides ab) und schickt den Lauf zurück zur Schleife, die dann das nächste Element nimmt. Ein Körper darf mehrere `end`-Knoten haben — einen am normalen Ende, einen, auf den ein `catch:` zeigt („Element überspringen“). Welche Schleife gemeint ist, steht nirgends: es ist die **innerste**, in deren Körper der `end` liegt (der Körper einer inneren Schleife gehört zum Körper der äußeren; ein `end` hinter dem `done` der inneren gehört zur äußeren). Liegt ein `end` in keinem Schleifenkörper oder in den Körpern zweier Schleifen, die nicht ineinander liegen, lehnt der Loader den Workflow ab. Ein `end` außerhalb einer Schleife beendet nicht den Lauf — dafür gibt es `terminal`. Dieselbe Wirkung hat auch eine **Kante direkt zurück auf den Loop-State** (`on: success: <loop>`); der `end` ist die lesbare Form ohne Rückpfeil im Diagramm.

**Elementzugriff.** Vor jedem Durchlauf schreibt der State drei gewöhnliche Variablen: das Element unter dem Namen aus `as:` (`${state.message}`, bei einem Objekt mit Pfad `${state.message.text}`), `${state.index}` (ab 0) und `${state.count}` (Länge der Liste). `index` und `count` sind als Elementname verboten. Die Variablen bleiben nach der Schleife stehen; einen eigenen Gültigkeitsbereich gibt es nicht. Verschachtelte Schleifen überschreiben `index` und `count` des äußeren Durchlaufs, solange der innere läuft; endet der innere (auch leer), setzt der Motor beide auf den Platz des äußeren zurück. Wer `index`/`count` des äußeren *während* des inneren Laufs braucht, kopiert vorher mit `storeAs:`.

**Nächstes Element oder neue Schleife.** Der State unterscheidet an dem State **davor**: kommt der Lauf aus einem State des Körpers (ein `end` oder eine Kante zurück), ist es das nächste Element; kommt er von irgendwo sonst, **beginnt die Schleife neu** — mit frisch ausgewerteter Liste und Index 0. Eine Schleife, die über eine Kante aus dem Körper heraus verlassen wurde (ein `break`), setzt deshalb nichts Halbes fort, wenn der Lauf später wieder von außen ankommt. Eine abgeschlossene Schleife (`done` war da) beginnt bei erneutem Eintritt ebenfalls neu.

**`collect:`** wird bei jeder Rückkehr zur Schleife ausgewertet — also mit den Variablen, die der Durchlauf gerade geschrieben hat (`${state.reply}`) — und an die Ergebnisliste gehängt. Am Ende bekommt `storeAs:` die Liste in Elementreihenfolge. Ein reiner Platzhalter behält seinen Typ (Objekt, Liste, Zahl). Ohne `collect:` entsteht keine Liste und `storeAs:` bleibt ohne Wirkung.

**Fehler.** Es gibt kein `onItemError:`; ein Fehler im Körper wird dort mit `catch:` gefangen, wie überall. Eine `catch:`-Kante auf einen `end` des Körpers (oder zurück auf den Loop-State) heißt „nächstes Element“ (der Durchlauf zählt dann mit dem `collect:`-Wert, der gerade steht), eine Kante auf einen anderen State heißt „Schleife verlassen“. Was nicht geroutet ist, beendet den Lauf mit `failure` — wie jeder State. Ist `items:` keine Liste oder länger als `maxItems:`, endet der **Loop-State** mit Outcome `failure` (ohne dass ein Körper läuft); die Fehlermeldung nennt Typ bzw. Länge und Grenze.

**Leere Liste:** sofort `done`, mit `[]` als Ergebnis, wenn `collect:` gesetzt ist.

**Reihenfolge:** die Elemente laufen **nacheinander**; Parallelität ist, wie beim `workflow_task`, nicht Teil von v1.

**Grenzen.** Jeder Durchlauf startet die States des Körpers, einen `end` und den Loop-State erneut; `bounds.maxTaskSpawns` (§9) zählt jeden `TaskStartedRecord` mit — eine Schleife über 50 Elemente mit drei States im Körper kommt auf rund 250. Wer `bounds:` setzt, muss das einrechnen; `maxItems:` ist die zusätzliche Obergrenze der Elemente selbst.

**Wo der Zustand liegt.** Die Schleife merkt sich ihren Platz in gewöhnlichen Variablen, im Journal, nichts hängt an einem Pod: `_loop_<state>_items` (die Liste, einmal beim Start), `_loop_<state>_index`, `_loop_<state>_done` und je Element `_loop_<state>_result_<i>`. Nach dem Index und dem einen Ergebnis wird je Element nichts neu geschrieben — das Journal wächst linear mit der Liste. Die Variablen erscheinen in der Run-Sicht; die Run-Sicht zählt die Eintritte je State (`×N`) und zeigt so die Durchläufe. Haltepunkte an einem State des Körpers halten bei jedem Eintritt an, also je Element; der Loop-State selbst ist wie `condition_task` nicht simulierbar.

**Gegen `workflow_task` mit `items:` (§3.7a).** Die Schleife im selben Workflow ist der Normalfall: ein Pfad, ein Diagramm, ein Journal. Der Sub-Run je Element lohnt, wenn der Körper ein **eigener, wiederverwendbarer** Workflow ist, wenn jedes Element ein eigenes Journal und einen eigenen Eintrag in der Run-Sicht haben soll, oder wenn ein Element für sich neu gestartet werden können soll.

---

## 4. State-Übergänge

### 4.1 Resolver-Reihenfolge

1. **`nextStateOverride`** — nur `condition_task` setzt das.
2. **`on:`** — exact-string-match gegen Outcome.
3. **`catch:`** — Outcome als `ErrorKind`-Enum interpretiert.
4. Kein Match → Run failed mit `StatusRecord(FAILED, reason="no transition for outcome '<x>'")`.

### 4.2 ErrorKind-Vokabular

Elf Kategorien, die `catch:` und `retry.on:` verstehen. Sie sagen, was man **tun** soll — warten, neu anmelden,
den „gibt es nicht“-Zweig nehmen —, nicht welche Statusnummer zurückkam.

| Kind | Wann |
|---|---|
| `technical_error` | Tool/API/Shell-Infra kaputt (IOException, 5xx, …). |
| `business_error` | Erwarteter Fachfehler (exit !=0, Validation-Fail). |
| `agent_error` | LLM produzierte invalides Output (Jeltz `schema_violation`). |
| `timeout` | Task-Timeout oder Gate-Timeout. |
| `permission_error` | Tool nicht erlaubt für diesen Workflow/Caller. |
| `human_rejected` | Alias für gate-`rejected` falls einheitlich katchen. |
| `cancelled` | Workflow per `cancel`/Bounds-Exhaustion gestoppt, oder ein Schritt per `ABORT` abgebrochen (§8.11). |
| `rate_limited` | Der Dienst bittet um Langsamkeit (HTTP 429). Retry lohnt; der Backoff folgt `Retry-After`. |
| `auth_error` | Der Dienst lehnt die Anmeldung ab (HTTP 401): Token abgelaufen oder nie gegeben. Ein Retry mit denselben Daten hilft nicht — an ein Gate leiten, das einen Menschen neu anmelden lässt. |
| `not_found` | Das Gesuchte gibt es nicht (HTTP 404) — ein normaler Ausgang des Suchens, kein Fehler. |
| `unavailable` | Der Dienst ist nicht erreichbar oder liefert gerade nicht (Verbindungsfehler, HTTP 408, 502, 503, 504). Retry lohnt; übrige 5xx bleiben `technical_error`. |

**Einordnung eines `tool_task`.** Ein Tool-Aufruf wird nach dem **HTTP-Status** sortiert, wo es einen gibt: 401 →
`auth_error`, 403 → `permission_error`, 404 → `not_found`, 429 → `rate_limited`, 408/502/503/504 → `unavailable`,
übrige 5xx → `technical_error`, übrige 4xx → `business_error`; ein Netzfehler des REST-Packs ist `unavailable`.
Zwei Wege führen dorthin: ein Aufruf, der **warf** (ein MCP-Server mit Status; der Status wird auch gefunden, wenn
der Fehler verpackt ist), und ein REST-Aufruf, der ein Ergebnis `{ ok: false, status, … }` **zurückgab** — das war
früher für den Workflow ein `success`, jetzt ist es der passende Fehler, und das Ergebnis bleibt als Ausgabe
(`storeAs:` behält den Body, den der Dienst schickte). **Verhaltensänderung:** ein Workflow, der `ok: false` bisher
per `condition_task` selbst auswertete, bekommt jetzt einen Fehler-Outcome und braucht dafür ein `catch:`.

### 4.3 Retry preempt Resolution

```yaml
flaky:
  type: shell_task
  run: "npm test"
  retry:
    maxAttempts: 3
    on: [technical_error, timeout]
    backoffSeconds: 60
  on:
    success: review
  catch:
    technical_error: escalate
```

Reihenfolge in `handleCompletion`:

1. `TaskResultRecord` writes (idempotent).
2. `VarRecord` für `storeAs:`.
3. Terminal-Spezialfall (StatusRecord+ResultRecord wenn `type: terminal`).
4. **Retry-Check**: wenn Outcome match `retry.on:` und `retryCount+1 < maxAttempts` → re-enqueue im selben State mit `retryCount+1` und `backoffSeconds`. Catch wird übersprungen.
5. **Bounds-Check** (§9).
6. Transition-Resolver (on → catch → fail).

`maxAttempts` zählt **inklusive** des ersten Versuchs. `maxAttempts: 3` = original + 2 retries.

**`Retry-After`.** Nannte der Dienst, wann man wiederkommen soll (Header `Retry-After`, Sekunden oder HTTP-Datum), merkt
sich der Task das (`retryNotBefore`), und der Retry startet **nicht früher** als das — er wartet auf das Spätere aus
`backoffSeconds` und dem Wunsch des Dienstes. Ein Wunsch über **einer Stunde** wird auf eine Stunde gekappt; wer länger
warten will, schreibt ein `timer_task` davor. `rate_limited` und `unavailable` sind die Arten, für die das gedacht
ist: `retry: { maxAttempts: 5, on: [rate_limited, unavailable], backoffSeconds: 10 }`.

---

## 5. Lifecycle eines Workflow-Runs

```
start(name, params, startedBy)
  ↓
  StartRecord (mit Frozen-YAML, parent-Identity wenn Sub-Run)
  StateEnteredRecord(<start-state>)
  magrathea_tasks.insert(PENDING)
  ↓
Claim-Scanner (alle 2s, pro Pod):
  CLAIMED → ProjectLane.submit(execute)
  ↓
TaskExecutor:
  TaskStartedRecord
  TypeExecutor.execute()
  ↓
  ├── Sync: TaskCompletedEvent direkt
  └── Async: WAITING_*, Listener feuert später
  ↓
handleCompletion (auf der Projekt-Lane):
  TaskResultRecord (idempotent appendIfAbsent)
  VarRecord für storeAs
  Terminal-Spezialfall ODER:
    Retry-Check → re-enqueue same state
    Bounds-Check → fail run
    Transition resolve → enqueue next state
  ↓
  ... bis Terminal-State
  ↓
StatusRecord(DONE/FAILED) — Run beendet.
```

Jeder Run hat eine eigene `workflowRunId` (volle 32-Hex-UUID, dash-stripped). Pro Run läuft maximal ein Task gleichzeitig — Tasks werden über die Projekt-Lane serialisiert (§11).

---

## 6. Cascade — wie Workflows aufgelöst werden

```
project/_vance/workflows/<name>.yaml   (project-lokales Override)
  ↓ fällt zurück auf
_tenant-tenant/_vance/workflows/<name>.yaml   (tenant-weit)
  ↓ fällt zurück auf
UnknownWorkflowException
```

**Es gibt keinen Resource-Tier** (Classpath/Bundled) für Workflows. Workflows sind immer projekt- oder tenant-spezifisch. Bundled-Beispiele werden über **Kits** verteilt (siehe [kits](kits.md)) — ein Kit kopiert seine `documents/_vance/workflows/*.yaml` in den Document-Layer des Ziel-Projekts.

Der Resolver liest pro `start()` direkt aus Mongo. Es gibt **keinen** Refresh-Endpunkt — anders als bei Schedulers, wo die Cron-Registry separat gepflegt werden muss.

---

## 7. Frozen Snapshot

Beim `start()` kopiert der Service den gesamten YAML-Body in `StartRecord.definitionYaml`. Jede nachfolgende Task-Execution re-parst aus diesem Snapshot.

**Konsequenzen:**

- Edits am Source-Document beeinflussen **keine** laufenden Runs.
- Lange Workflows (Tage/Wochen mit Gates) sind robust gegen mid-flight-Schema-Drift.
- Bug-Fix-Rollouts: erst neuer Run, alte Runs müssen explizit gecancelt werden.
- Audit: `StartRecord.definitionYaml` ist die authoritative Antwort auf "was hat dieser Run ausgeführt", auch wenn die Source-Doc gelöscht oder umgeschrieben wurde.

---

## 8. Trigger-Pfade

### 8.1 Agent-Tool `workflow_start`

```yaml
# Tool-Schema
name: workflow_start
params:
  name:   { type: string, optional }   # über die Cascade
  path:   { type: string, optional }   # exakt dieses Dokument (§8.7)
  params: { type: object, optional }
  debug:  { type: boolean, optional }          # Schrittmodus, §8.10
  breakpoints: { type: array, optional }       # Haltepunkte (State-Namen), §8.10
```

Genau eines von `name` / `path` — beides zusammen ist ein Fehler, keines auch. Das Schema sagt das nicht (`required: []`), weil ein `anyOf` von Modellen schlecht gelesen wird; `invoke()` erzwingt es mit einer klaren Meldung. Ein `name`, der wie ein Pfad aussieht (Slash oder `.yaml`/`.yml`-Endung), wird als Pfad gelesen statt abgelehnt — der Wert sagt bereits, wie er aufgelöst werden will, und die Alternative, zu der ein Agent sonst greift, ist das Kopieren der Datei.

Default nicht im Recipe-Pool. Engines, die Workflows starten dürfen sollen (typisch Marvin/Vogon, nicht Arthur-Chat), nehmen es in `allowedToolsAdd` auf.

Rückgabewert: `{ workflowRunId, workflowName }`, bei Pfad-Start zusätzlich `workflowPath`. `workflowName` ist dann der Datei-Stem. Mit `debug`/`breakpoints` kommt `debug: true` und ein Hinweis dazu: der Lauf steht dann vor seinem ersten haltenden State (§8.10) und wird mit den Tools aus §8.12 freigegeben. Ein Haltepunkt auf einen Namen, der kein State des Workflows ist, ist ein Tool-Fehler (wie `400` im REST-Start).

Der Run ist **immer headless** (`MagratheaRunBinding.headless()`) — auch wenn der Aufrufer in einer Session sitzt. Wer auf das Ergebnis wartet, spawnt stattdessen das `vogon`-Recipe (§13a).

### 8.2 REST

```
POST /brain/{tenant}/project/{project}/workflows/{name}/start
  Body: { params: {...} }
  Reply: { workflowRunId, workflowName }

GET  /brain/{tenant}/project/{project}/workflows/runs/{runId}
  Reply: MagratheaProcessDto (status, currentState, vars, params, result, timestamps)

GET  /brain/{tenant}/project/{project}/workflows/runs?workflow=<name>
  Reply: List<MagratheaProcessDto>, newest first, max 100
```

`GET /runs/{runId}` macht Tenant/Project-Cross-Check und returnt 404 (nicht 403) wenn der Run zu einem anderen Scope gehört — Existenz wird nicht geleaked.

### 8.3 WebSocket

`MessageType.WORKFLOW_START` — Symmetrisch zu REST, läuft über die bound Session des Clients (Foot, Web-UI).

```
client → brain: { type: "workflow-start", data: { name, params? } }
brain → client: { type: "workflow-start", data: { workflowRunId, workflowName } }
```

### 8.4 Scheduler-Trigger

Ein Scheduler-Doc (`_vance/scheduler/<name>.yaml`) kann ein `workflow:`-Feld statt `recipe:` tragen — siehe [scheduler](scheduler.md) §4.2. Beim Cron-Tick (oder One-Shot-`at:`) ruft der `UrsaSchedulerService` `MagratheaWorkflowService.start(tenantId, projectId, workflowName, params, runAs)`. Das Scheduler-Event-Log bekommt die `workflowRunId` als Payload-Feld, damit das Web-UI die Verbindung zwischen Scheduler-Tick und Workflow-Run rekonstruieren kann.

```yaml
# _vance/scheduler/daily-audit.yaml
description: "Daily-Audit-Workflow um 06:00 starten"
cron: "0 0 6 * * *"
workflow: daily-audit                  # statt recipe:
params:
  scope: "production"
runAs: "ops"
```

`recipe:` und `workflow:` sind mutually exclusive — wer beide setzt, kriegt einen Parse-Error vom UrsaSchedulerLoader.

### 8.5 Ursahook-Trigger

Ursahooks (siehe [ursahooks](ursahooks.md)) können Workflows aus ihrem Host-API heraus starten — sowohl JS-Ursahooks als auch LLM-Ursahooks (über die `workflow.start`-Action im strukturierten Action-Schema).

**JS-Ursahook:**

```javascript
// hooks.js
const runId = workflows.start("pr-review", { pr_url: event.pr.url });
log.info("started workflow", { runId });
```

**LLM-Ursahook (strukturierte Action):**

```json
{ "kind": "workflow.start", "name": "pr-review", "params": { "pr_url": "..." } }
```

Der UrsaHookDispatcher pinnt `tenantId`/`projectId` aus dem Ursahook-Scope — Skripte können nicht cross-tenant oder cross-project spawnen. Der Lauf gehört der Ausführungs-Identität des Hooks (`runAs` bei privilegiertem Dokument, sonst sein Ersteller). Hat ein Hook keine solche Identität, wird der Start verweigert — ein Lauf ohne Identität gibt es nicht (§10a).

Wenn Magrathea nicht aktiv ist (`vance.services.magrathea=false`), liefert `workflows.start()` `null` zurück und loggt WARN — das Script entscheidet, wie es darauf reagiert.

### 8.6 Event-Trigger (extern, REST)

Events sind der externe, REST-erreichbare Trigger-Pfad — `GET|POST /brain/{tenant}/event/{project}/{event}`, JWT-frei, optional Bearer-authentisiert. Ein Event-Doc trägt nur `workflow:`-Name + Auth-Config + statische Params; ein POST-Body wird unter `params.payload` an den Workflow durchgereicht. Siehe [events](events.md).

```yaml
# _vance/events/github-pr.yaml
description: "GitHub-PR-Hook → pr-review"
workflow: pr-review
methods: [POST]
auth:
  tokenSetting: events.github.token
```

Events sind explizit ohne Rate-Limit, Signatur-Validierung oder Replay-Protection — Operator-Verantwortung, oder per dediziertem Provider-Receiver vor dem Brain.

### 8.7 Pfad-basierter Start (Cortex „Start")

```
POST /brain/{tenant}/project/{project}/workflows/start-document
  Body: { path, params?, debug? }
  Reply: { workflowRunId, workflowName }
```

**Die Identität des Laufs kommt nie aus dem Request.** `startedBy` bestimmt, unter welchem
`SecurityContext` `tool_task`, `script_task` und `shell_task` handeln. Es ist deshalb immer der
authentifizierte Aufrufer (REST: JWT-User, WS: User der Session, Tool: `ctx.userId`) und kein
Body-Feld — sonst könnte ein Projekt-MEMBER einen Plan als TENANT_ADMIN laufen lassen
([permission-system](permission-system.md) §5.2). Ohne authentifizierten User antwortet die
REST-Route mit 401, statt headless (= SYSTEM) zu starten.

Startet das Dokument **an diesem Pfad**, statt einen Namen über die Cascade aufzulösen. Das ist der
Weg, den die Run-Sicht nimmt, wenn der Cortex mit `runs.html?project=…&start=<pfad>` dorthin
verweist (§13): der User schaut auf eine Definition und meint *diese*, unabhängig davon, wo sie liegt.
Der Body kennt zusätzlich `debug` (§8.10).

Der Ort war nie eine Bedingung der Ausführung — jeder Task re-parst das eingefrorene YAML aus dem
`StartRecord`, und der Cascade-Prefix kommt außerhalb des Loaders nirgends vor. Es fehlte nur der
Ausdruck dafür.

**Same-project by construction:** das Projekt steht im URL-Pfad, das Dokument wird darin aufgelöst —
ein Cross-Project-Start ist über diese Route nicht ausdrückbar. Autorisierung wie beim
namensbasierten Start (`Project WRITE`).

**Was im Journal landet:** `workflowName` ist der Datei-Stem (damit Runs in Listings weiter
gruppieren), zusätzlich hält `StartRecord.sourcePath` den vollen Pfad. Sobald ein Run überall
beginnen kann, identifiziert der Name die Quelle nicht mehr eindeutig — zwei `helloworld.yaml` in
verschiedenen Ordnern heißen gleich. Bei namensbasierten Starts bleibt `sourcePath` leer.

**Kein Kind-Zwang:** der Parser ist das Gate, nicht der `$meta`-Header. Würde `kind: vance-workflow`
verlangt, ließen sich Bestandsdefinitionen ohne Header nicht mehr aus Cortex starten, während der
namensbasierte Weg sie klaglos nimmt. Der Kind entscheidet, wer den Knopf *anbietet* (§2.5), nicht
wer laufen darf.

#### 8.7a Über das Tool ist der Ort doch eine Bedingung

Für `workflow_start(path=…)` — und **nur** dort, die REST-Route oben bleibt unverändert — muss das
Dokument entweder unter `_vance/workflows/` liegen **oder** `$meta.privileged: true` tragen.
`WorkflowStartTool.requireAuthoredPlan` prüft das vor dem Start; sonst eine `ToolException`, die
beide Auswege benennt.

Der Grund ist der Unterschied zwischen den beiden Aufrufern. An der REST-Route fragt ein **Mensch**
mit `Project WRITE`, und dort war der Ort nie eine Bedingung. Am Tool fragt ein **Agent** — und ein
Plan ist keine inerte Datei: `shell_task` läuft auf dem Runner, `tool_task` ruft den
Dispatcher direkt, keiner von beiden passiert den Tool-Filter des Recipes. Ein Agent, der
`documents/foo.yaml` schreiben darf (jeder WRITER darf das), hätte sich damit einen Weg um genau
das Tool-Set gebaut, das sein Recipe ihm genommen hat — ein `doc_write`, dann ein `workflow_start`.

Die beiden erlaubten Orte sind deshalb die, die ein Agent nicht selbst herstellen kann: der
`_vance/`-Prefix ist reserviert (ADMIN, R4), und `$meta.privileged` zu setzen ist ebenfalls ADMIN
(`DocumentService.enforcePrivilegedAdmin`) — dasselbe Wort, das der Baum schon für „dieses Dokument
darf in fremdem Namen ausführen" benutzt (Ursas `runAs`-Gate). Der namensbasierte Weg hatte diese
Eigenschaft immer gratis; erst der Pfad-Parameter hat sie eingebüßt.

### 8.8 Aus einem JavaScript-Script — `vance.workflow`

```js
const run = vance.workflow.start({
    path: "workflows/helloworld.yaml",   // ODER: name: "release"
    params: { ticket: vance.params.ticket }
});
run.workflowRunId;

const s = vance.workflow.status(run.workflowRunId);   // null wenn unbekannt
s.status;         // "RUNNING" | "WAITING" | "DONE" | …
s.currentState;   // aktueller State-Name
s.vars.version;   // materialisierte Variablen

vance.workflow.current;   // null — außer in einem script_task, siehe unten
```

`start(...)` ist ein dünner Wrapper über `vance.tools.call("workflow_start", …)` — genau wie
`vance.process.spawn` über `process_spawn`. Der Call geht also durch denselben `ToolDispatcher`, und
damit greifen Allow-Set, Server-Tool-Cascade, Quoten und die trigger-scoped Spawn-Sperre unverändert.
Ein Script kann über diesen Weg nichts starten, was der ausführende Process im LLM-Tool-Loop nicht
auch starten könnte. Am Dispatcher vorbeizugehen wäre bequemer und würde genau die eine Fähigkeit
aushändigen, die einem Scheduler-Script vorenthalten werden soll.

`status(...)` liest dagegen direkt die Journal-Projektion (`MagratheaStateProjector`) — es gibt
bewusst **kein** `workflow_status`-Tool. Das Manual `plans` sagt Agenten in klaren Worten, einen Run
*nicht* zu pollen, und ein Tool ist genau die Einladung dazu; ein Script, das selbst gestartet hat und
das Urteil braucht, ist ein anderer Fall als ein Modell, das nachschauen möchte. Wer einen Lauf
*untersuchen* will (warum ist er fehlgeschlagen, wo steht er), nimmt `workflow_run_get` aus §8.12 —
dort ist es Diagnose mit gedeckeltem Warten, nicht Statusabfrage in einer Schleife. Fehlt Magrathea auf
diesem Brain, wirft `status` einen benannten Fehler statt still `null` zu liefern. Ein Run aus einem
fremden Tenant/Projekt liest sich wie ein unbekannter (`null`) — dieselbe Form wie die REST-Route,
damit Existenz nicht über die Scope-Grenze leakt.

**Ein Snapshot, kein Warten.** Ein Script läuft geradeaus durch und endet; es kann nicht auf einen Run
blocken. Wenn ein Schritt auf einen anderen Plan warten muss, ist das ein `workflow_task` (§3.7) im
umgebenden Plan.

**Wo `start` geht, entscheidet der Scope-Level** des Script-Laufs, nicht der Aufrufer:
`workflow_start` trägt `@SpawnTool`, und in `TRIGGER_SCOPED`-Läufen sind Spawn-Tools hart abgelehnt
(`trigger-actions.md` §8).

| Script-Kontext | Scope | `workflow_start` |
|---|---|---|
| Cortex-/Hactar-Run (`ExecutingPhase`) | `PROCESS_SCOPED` | ja |
| `script_task` in einem Workflow | `PROCESS_SCOPED` (`TriggerKind.WORKFLOW`) | ja |
| Damogran-`js`-Task, Skill-Script, `execute_javascript` | `PROCESS_SCOPED` (`TriggerKind.TOOL`) | ja |
| Scheduler-, Hook-, Event-Trigger-Script | `TRIGGER_SCOPED` | **nein** — `ScriptHostException` |
| Completion-Guard-Script | `PROCESS_SCOPED`, aber Supervisor-Tool-Set | nur mit `allowTools: true` |

Zusätzlich muss `vance.services.magrathea=true` sein (sonst existiert die Tool-Bean nicht) und
`workflow_start` im effektiven Allow-Set liegen — leeres Allow-Set heißt unrestricted, ein
`@allowTools`-Header kann nur verengen (`script-engine.md` §3.5.6). Dass das Tool `deferred()` ist,
stört nicht: der direkte Aufruf aktiviert es. `status` und `current` sind von der Spawn-Sperre **nicht**
betroffen — sie starten nichts.

#### 8.8.1 `vance.workflow.current` — der eigene Run im `script_task`

In einem `script_task` ist `current` gefüllt, überall sonst `null`:

```js
const run = vance.workflow.current;
if (run) {
    run.runId;         // workflowRunId
    run.workflowName;  // Definitions-Name (Datei-Stem bei Pfad-Start)
    run.state;         // Name des laufenden States — also dieser Task
    run.taskId;        // Zeile in magrathea_tasks
    run.startedBy;     // null bei headless
    run.params.version;  // Caller-Params des Runs
    run.vars.sha;        // bisher via storeAs geschriebene Variablen
}
```

Bis dahin sah ein Task nur, was der Plan-Autor ihm über `params:` mit `${state.X}`/`${params.X}`
hineinsubstituiert hat — eine vergessene Variable löst zum Leerstring auf und fiel als schlechte
Daten auf, nicht als Fehler. `current` schließt das auf der **Lese**-Seite.

**Es gibt keinen Setter, und das ist Absicht.** Variablen sind eine Projektion des Journals, und
`MagratheaTaskContext` formuliert die Regel, auf der das Subsystem ruht: Type-Executors fassen das
Journal nicht an — der `MagratheaTaskExecutor` leitet jeden persistenten Effekt aus dem
zurückgegebenen `TaskOutcome` ab. Ein Out-of-band-Write aus einem Script bräuchte einen eigenen
Record-Typ und würde den Replay aufweichen. Der Schreibweg bleibt Return-Wert + `storeAs:` (§3.2).

### 8.9 Geplant (außerhalb v1)

- **Provider-spezifische Webhook-Receiver** (GitHub `X-Hub-Signature-256`, Stripe-Signatur, …) mit eingebauter Signatur-Verifikation, vor dem Event-Endpoint vorgeschaltet.
- **Async/SSE-Antwort** für Events, die auf Workflow-Completion warten wollen.

### 8.10 Debug-Lauf und Haltepunkte

Ein Lauf kann **debuggbar** gestartet werden. Zwei unabhängige Wege, auch kombiniert:

- `debug: true` (**Schrittmodus**): der Lauf hält vor **jedem** State an.
- `breakpoints: ["<state>", …]` (**Haltepunkte**): der Lauf läuft frei und hält nur vor den **genannten**
  States an. Die Namen müssen States des Workflows sein, sonst `400`.

Beides steht im Body von `…/workflows/{name}/start` und `…/workflows/start-document`. Die Aufrufe sind
echt — Debug ist **kein** Trockenlauf. Ein Lauf ohne beides ist ein gewöhnlicher Lauf und zahlt nichts dafür
(kein zusätzlicher Journal-Zugriff bei seinen Übergängen).

- **Anhalten** nutzt die Pause-Mechanik: Beim Eintritt in einen State schreibt der Service
  `StatusRecord(PAUSED, "<Grund>: before state '<name>'")` und legt den Task als `HELD` an; Grund ist `debug`
  (Schrittmodus) oder `breakpoint`. Der Run-Status ist `PAUSED`, `currentState` der State, vor dem er steht.
  Auch der erste State wartet, wenn er ein Haltepunkt ist oder der Lauf Schritte macht.
- **Schritt (`STEP`)** gibt genau diesen State frei und hält vor dem **nächsten** an — egal ob der ein
  Haltepunkt ist. **Weiter (`RESUME`)** beendet den Schrittmodus: der Lauf geht bis zum nächsten Haltepunkt
  oder zum Ende. Ein späterer `STEP` schaltet den Schrittmodus wieder ein. `STOP` gilt wie immer. Freigegebene
  Tasks gehen sofort an die Lane und warten nicht auf den nächsten Claimer-Durchlauf.
- **Haltepunkte ändern** geht, solange der Lauf nicht beendet ist: `PUT /brain/{tenant}/runs/{runId}/breakpoints`
  (Body: die **ganze** Menge, leer löscht). Die neue Menge gilt für jeden State, den der Lauf ab jetzt betritt;
  ein Lauf, der schon vor einem State steht, bleibt dort. Nur ein debuggbar gestarteter Lauf hat Haltepunkte;
  bei einem gewöhnlichen ist der Aufruf wirkungslos.
- **Journal:** `StartRecord.debug` (Schrittmodus am Start) und `StartRecord.breakpoints` (Start-Menge);
  `DebugRecord(stepping)` schaltet den Schrittmodus ein und aus, `BreakpointsRecord(breakpoints)` ersetzt die
  Menge. Der aktuelle Stand ist jeweils der letzte Eintrag, sonst der vom Start (ohne `DebugRecord` steht ein
  im Schrittmodus gestarteter Lauf im Schrittmodus, ein nur mit Haltepunkten gestarteter nicht).
- **`STEP` wird nur angeboten**, wenn der Lauf debuggbar ist **und** angehalten (`PAUSED`).
- **Simulieren (`POST /brain/{tenant}/runs/{runId}/simulate`, Body `{ outcome, output?, errorMessage? }`)**
  gibt einem **angehaltenen** Debug-Lauf ein Ergebnis, **statt** den State auszuführen, vor dem er steht. Der Task
  läuft nicht: kein Tool-Aufruf, kein Skript, kein Agent, kein Inbox-Eintrag, kein Warten. Das Ergebnis wird als
  das des Tasks journalliert (`TaskStartedRecord`, `TaskResultRecord(simulated: true)`), `storeAs:`, Zähler und
  Übergänge laufen wie bei jedem Ergebnis, und der Lauf hält danach wie nach einem **Step** vor dem nächsten State
  an (Schrittmodus an).
  - **Simulierbar** sind `tool_task`, `shell_task`, `script_task`, `agent_task`, `gate_task`, `timer_task`,
    `workflow_task`. **Nicht** `condition_task` (rein, hat keine Wirkung zu ersetzen) und `terminal`.
  - **Outcome:** nur einer, für den der Plan einen Weg kennt — die Schlüssel von `on:`, dann die Fehlerarten von
    `catch:`. Ein anderer ergibt `400`, weil der Lauf sonst mit „no transition“ scheitern würde. Der Zustand
    ändert sich dabei nicht.
  - **Kein Retry:** ein simuliertes Fehler-Outcome löst den `retry:`-Block nicht aus (der Retry würde ausführen).
  - **Angeboten** wird es über `RunDetailDto.simulation` (`state`, `kind`, `outcomes`), nur solange der Lauf
    angehalten und debuggbar ist und vor einem simulierbaren State steht. Kein `RunAction`, weil Verben keine
    Parameter kennen. `Project WRITE`; ein Lauf, der nichts anbietet, ignoriert den Aufruf.
  - Schrittliste und Plan zeigen „simuliert“; eine Dauer gibt es nicht.
- **Unterläufe werden mitdebuggt.** Ein Unterlauf (`workflow_task`, auch jedes Element eines For-Each §3.7a)
  übernimmt das Debug-Setup des Laufs, der ihn startet — ist der Parent nicht debuggbar, ist es der Unterlauf auch
  nicht:
  - **Schrittmodus:** der Unterlauf steppt, **solange der Parent jetzt steppt** (letzter `DebugRecord`, sonst
    Start-Flag), und hält vor seinem ersten State. `STEP` auf dem Parent vor dem `workflow_task` heißt damit
    „hineinsteigen". Der Parent bleibt `RUNNING`, solange ein Unterlauf angehalten ist; die Run-Sicht zeigt den
    Status je Unterlauf und einen Hinweis mit Link auf den angehaltenen.
  - **Haltepunkte gehören dem Workflow, nicht dem Lauf:** `StartRecord.subBreakpoints` und
    `BreakpointsRecord.workflows` halten Haltepunkte **je Workflow-Name** für die Unterläufe eines Laufs. Ein
    Unterlauf nimmt den Eintrag seines Workflows als seine Haltepunkte (Namen, die der Workflow nicht mehr kennt,
    entfallen) und reicht die ganze Map an seine eigenen Unterläufe weiter. Wer in einem Unterlauf Haltepunkte
    setzt (`PUT …/breakpoints`), setzt sie damit für den Workflow: sie werden in jedem noch laufenden, debuggbaren
    Vorfahren vermerkt, und das nächste Element des For-Each hält an derselben Stelle.
  - **`RESUME` in einem Unterlauf** beendet auch den Schrittmodus der Vorfahren (sonst stiege jeder weitere
    Unterlauf wieder im Schrittmodus ein). Soll nur dieses Element durchlaufen, wird es per `STEP` zu Ende
    gesteppt; das nächste Element hält dann wieder vor seinem ersten State.
  - Haltepunkte direkt am Parent vorzubelegen, bevor ein Unterlauf existiert, gibt es nicht: der erste Unterlauf
    hält im Schrittmodus, dort werden sie gesetzt.
- Retries halten nicht an — sie gehören zum selben State. Den Flag und die Haltepunkte setzen können der
  REST-Start (Run-Sicht) und das Agent-Tool `workflow_start` (§8.1); der WebSocket-Start kennt sie nicht.
  Gesteuert wird ein debuggbarer Lauf ebenso von Agenten, mit den Tools aus §8.12.

### 8.11 Schritt abbrechen, Schritt überspringen, Lauf wiederholen

Ablaufsteuerung am einzelnen Schritt und über das Ende eines Laufs hinaus. Alles in der Run-Sicht, alles `Project WRITE`.

- **Schritt abbrechen (`ABORT`, Verb im `RunAction`-Vokabular):** beendet den Task, auf den der Lauf wartet, als
  Fehlerart **`cancelled`**. Der Lauf geht seinen eigenen `catch: { cancelled: … }`-Weg; gibt es keinen, scheitert er
  mit „no transition for outcome 'cancelled'“. Ein `retry:` greift für `cancelled` **nicht** — abgebrochen heißt
  „nicht nochmal“. Angeboten wird `ABORT` nur, solange ein Task **einen Griff hat, den ein Aufruf lösen kann**: ein
  Gate (Item verworfen), ein Agent (Prozess geschlossen), ein Sub-Run (gestoppt, auch ein For-Each-Element) oder ein
  Timer (verbraucht). Ein `shell_task`/`script_task` mitten im Lauf hat keinen — dafür gibt es kein Abbrechen, weil ein
  Knopf, der nur den Status ändert und den Prozess weiterlaufen lässt, schlimmer wäre als keiner (der Lauf selbst
  lässt sich über `STOP` auslaufen). Bei einem For-Each beendet der Abbruch des **States** das laufende Element und
  startet kein weiteres; der Abbruch des Tasks **in** einem Element lässt das Element scheitern, und `onItemError`
  entscheidet.
- **Schritt überspringen (`skip task`):** ist **Simulate** (§8.10) ohne die Debug-Voraussetzung. Ein **pausierter**
  Lauf (Pause oder Debug-Halt), dessen nächster Task `HELD` ist, bietet `simulation` an; der Task läuft nicht, der Lauf
  bekommt das gewählte Outcome und die Ausgabe. Bei einem Debug-Lauf gilt weiter „danach wie nach einem Step“; ein
  nur pausierter Lauf **bleibt pausiert** — der nächste Task wird vom Status gehalten, der Leser macht mit `RESUME`
  weiter.
- **Wiederholen (`POST /brain/{tenant}/runs/{runId}/restart`, Body `{ fromState?, debug?, breakpoints? }`,
  Antwort `{ runId }`):** startet aus einem **beendeten** Lauf (`DONE`/`FAILED`/`TERMINATED`) einen **neuen** Lauf. Der
  alte wird nicht wiedereröffnet — sein Journal bleibt, wie es war. Ein Lauf, der noch geht, ergibt `409`
  (erst `STOP`), ein State, den der Lauf nie betreten hat oder der ein Terminal ist, `400`.
  - **`rerun`** (ohne `fromState`): dieselben Parameter, ab dem Start-State.
  - **`retry from`** (`fromState`): der neue Lauf beginnt in diesem State mit den Variablen, die der alte Lauf beim
    **letzten** Eintritt dort hatte — sein Journal wird bis zu diesem `StateEnteredRecord` abgespielt, nicht der
    Endstand, der Werte von Schritten enthält, die danach liefen.
  - **Definition:** immer der **eingefrorene Snapshot** des alten Laufs; eine geänderte aktuelle Definition passte
    nicht zu den alten Variablen. `DetailDto.restartableStates` nennt die möglichen States (die betretenen ohne
    Terminals, in Eintrittsreihenfolge), `null` solange der Lauf geht.
  - **Verknüpfung:** `StartRecord.restartOf` (alter Lauf) und `restartFrom` (State). **Kein** Parent: niemand wartet
    auf den neuen Lauf, ein Stop kaskadiert nicht. Die Run-Sicht zeigt den Link „Repeats an earlier run“.
  - **Identität:** der neue Lauf gehört dem, der wiederholt (`startedBy`), und läuft headless; Berechtigung wie
    Start (Project WRITE).
  - **Debug:** `debug`/`breakpoints` wie beim Start — „Wiederholen im Debugger“ ist der Weg, einen Trigger-Lauf
    (Webhook, Cron) ohne Dokumentänderung anzusehen.
  - **Seiteneffekte:** ab dem State laufen die Schritte **echt** wieder (Tool-Aufrufe, die schreiben oder senden,
    ebenso); die Run-Sicht sagt das im Hinweis der Karte „Run again“, rechnet es aber **nicht** pro Schritt aus.
    Gates erzeugen neue Inbox-Items, Timer laufen ab Eintritt neu, Agenten werden neu gestartet.
  - Wiederholt man einen **Sub-Lauf**, entsteht ein eigenständiger Lauf ohne Parent; der alte Parent erfährt nichts.

### 8.12 Agent-Tools: Läufe untersuchen und debuggen

Ein Agent soll einen Workflow so untersuchen und debuggen können wie ein Mensch in der Run-Sicht (§8.10, §8.11).
Dafür gibt es eine Tool-Familie **`workflow_*`**, zusammen mit `workflow_start` (§8.1). Sie ist eine zweite
Oberfläche über **derselben** Schicht wie die Run-Sicht — `RunSourceRegistry`/`RunSource` (`runs-view.md`) —, kein
eigener Pfad: was ein angehaltener Lauf anbietet, welches Outcome eine Simulation annimmt, von wo ein Neustart
möglich ist, entscheidet die Run-Quelle, nicht das Tool. Ein Tool kann deshalb nicht von der Run-Sicht abweichen.

**Warum `workflow_*` und nicht `run_*`.** Haltepunkte, Simulieren, Neustart ab State und Schritt gibt es nur
für Workflow-Läufe; `ThinkProcessRunSource` und `ComposeRunSource` verweigern sie. Ein Präfix `run_*` würde
eine Allgemeinheit versprechen, die nicht gilt. Pause/Resume/Stop eines Think-Prozesses bleiben bei der Familie
`process_*` (`process_status`, `process_stop`, …) — eine zweite Tür dafür gäbe dem Modell nur eine Frage mehr.

**Die Tools** (alle `deferred`, `Set.of(worker, …)`; Einführung über das Manual `workflow-debug`, nicht über den Prompt):

| Tool | Zweck | Recht |
|---|---|---|
| `workflow_start` | Lauf starten, auch halbiert (`debug`, `breakpoints`), §8.1 | wie bisher |
| `workflow_list` | Definitionen, die per Name startbar sind (Name, Beschreibung, Version, Herkunft, Start-State) | Project READ |
| `workflow_get` | eine Definition: YAML, **State-Namen** (gültige Haltepunkte), Start-State, Parameter | Project READ |
| `workflow_runs` | Läufe des Projekts, neueste zuerst; Filter `workflow`, `status`, `limit` | Project READ |
| `workflow_run_get` | ein Lauf: Status, State, Schritte mit Outcome/Ausgabe, Variablen, Params, Ergebnis, Fehler, Unterläufe, Kosten — und was er als Nächstes anbietet | Project READ |
| `workflow_control` | `step`, `resume`, `pause`, `stop`, `abort` (das `RunAction`-Vokabular, §8.10/§8.11) | Project WRITE |
| `workflow_breakpoints` | die **ganze** Haltepunkt-Menge ersetzen (`[]` löscht), §8.10 | Project WRITE |
| `workflow_simulate` | einem angehaltenen Lauf ein Ergebnis statt der Ausführung geben, §8.10 | Project WRITE |
| `workflow_restart` | neuen Lauf aus einem beendeten starten: Rerun oder `fromState`, optional `debug`/`breakpoints`, §8.11 | Project WRITE |

- **Lauf-ID.** Die Tools sprechen die **native** `workflowRunId` — den Wert, den `workflow_start` liefert. Die
  zusammengesetzte Run-Sicht-ID (`workflow:<id>`) bleibt intern; wird sie übergeben, wird sie als die native gelesen,
  und in Antworten (Kinder, Eltern, Neustart) stehen immer native IDs. Ein unbekannter oder fremder Lauf ist ein
  Tool-Fehler mit derselben Meldung — Existenz leakt nicht über die Projektgrenze (wie `404` im REST).
- **Berechtigung** ist die der Run-Sicht: `Project READ` zum Ansehen, `Project WRITE` zum Steuern, geprüft über
  `PermissionService` mit dem Subjekt des Aufrufers (ohne gebundenen User das System-Subjekt, wie bei `workflow_start`).
  Dass `visibleTo` der Run-Quelle zusätzlich filtert, bleibt unverändert.
- **`workflow_run_get`.** Schrittausgaben sind auf 1 500 Zeichen gekürzt (`outputCut: true`), damit ein langer Lauf
  lesbar bleibt; `step: "<state>"` liefert die Ausgabe dieses States vollständig (die Quelle selbst kürzt bei 20 000,
  das Journal hält den Rest). Die Definition des Laufs steht nicht in der Antwort — sie ist der eingefrorene Snapshot,
  `workflow_get` zeigt die *aktuelle*; wer beides braucht, liest beides. Die Felder `allowedActions`, `simulation`
  (`state`, `kind`, `outcomes`) und `restartableStates` sind die Antwort auf „was darf ich jetzt?“ und ersetzen Raten.
- **`workflow_control` führt nur Angebotenes aus.** Die Run-Sicht behandelt eine nicht angebotene Aktion als stilles
  No-op, weil ihr Knopf aus einem Schnappschuss stammt. Ein Modell hat keinen Knopf; ein stilles No-op läse sich als
  Erfolg. Das Tool prüft deshalb vorab gegen `allowedActions` und antwortet `applied: false` mit einem Hinweis, wenn
  die Aktion nicht angeboten wird. Wiederholen hilft dann nicht; `allowedActions` sagt, was geht.
- **Gedeckeltes Warten.** `workflow_run_get` und `workflow_control` (`step`/`resume`) nehmen `waitSeconds`
  (höchstens 20): es wartet, bis der Lauf nicht mehr `RUNNING` ist — angehalten, wartend oder beendet. Bei einer
  Freigabe zählt dazu, dass der Lauf sich **bewegt** hat (anderer Status oder State als vor dem Aufruf): ein soeben
  freigegebener Lauf steht für einen Augenblick noch als angehalten in der Sicht, und das wäre die Antwort auf eine
  Frage, die niemand gestellt hat. Das Tool hält einen Turn so höchstens 20 Sekunden; ein Lauf, der danach noch geht,
  wird von `workflow_control` mit einem Hinweis zurückgegeben (`workflow_run_get` zeigt den Stand, wie er ist). Das ist **kein** Freibrief zum Pollen (§8.8, Manual `plans`): `waitSeconds`
  ist für den einen Fall, in dem Warten der Sinn ist — ein Lauf, den man eben freigegeben hat und der gleich wieder
  stehen wird.
- **`workflow_simulate`** verlangt, dass der Lauf eine Simulation **anbietet** (`simulation` in der Sicht), und sagt
  sonst, wie ein Lauf dahin kommt (debuggbar neu starten, vor einem simulierbaren State anhalten). Ein Outcome, das der
  State nicht kennt, wird mit der Liste der gültigen abgelehnt.
- **`workflow_breakpoints`** gilt nur für einen debuggbar gestarteten Lauf; bei einem gewöhnlichen sagt das Tool, dass
  er keine Haltepunkte hat und wie man einen debuggbaren Lauf bekommt (`workflow_restart` mit `debug`/`breakpoints`),
  statt wie die Run-Sicht stillschweigend nichts zu tun.
- **`workflow_restart` ist ein Spawn-Tool** (`@SpawnTool`, wie `workflow_start`): es startet Ausführung und ist in
  `TRIGGER_SCOPED`-Läufen gesperrt (`trigger-actions.md` §8). Der neue Lauf ist headless und gehört dem Aufrufer
  (§8.11). **Die Schritte laufen wieder echt**; die Beschreibung des Tools und das Manual sagen es, und der empfohlene
  Weg zum Nachstellen ist `debug`/`breakpoints` plus `workflow_simulate` für den riskanten Schritt. Ein Lauf, der noch
  geht, ist ein Fehler, der auf `workflow_control(action=stop)` verweist.
- **Manual statt Prompt.** Die Familie wird über das Manual `workflow-debug` eingeführt (Trigger auf Fehlschlag,
  Hängen, Haltepunkt, Schrittmodus; Kurzfassung des Ablaufs *untersuchen → neu starten im Debugger → steuern → simulieren*).
  Die Tool-Beschreibungen verweisen darauf mit `manual_read('workflow-debug')`; `plans` verweist im Related-Abschnitt.
  Zugewiesen wird nichts einzeln: Die Familie wird **über Labels** erreicht (`server-tools.md` §15).
  Jedes Tool trägt die Freigabe `worker` und das Familien-Label `workflow` (dazu die Wirkungs-Labels `read-only` bzw.
  `write`/`side-effect`). Die Worker-Engines (Ford, Frankie, Trillian-Head) bekommen sie damit pro Turn über den
  Worker-Pool als `deferred`; eine Engine ohne Pool (Arthur, Eddie) oder ein Recipe, das sie ins Manifest ziehen will,
  schreibt `allowedToolsAdd: ["@workflow"]` — so tun es die gebündelten Recipes `arthur` und `eddie` (Modus `NORMAL`); deren `allowedToolsDefer` auf `@write`/`@side-effect` lässt die steuernden Tools deferred. Eine Auswahl entsteht durch Kombination der vorhandenen Labels, nicht
  durch Namenslisten — nur Lesen: `@workflow` plus `allowedToolsRemove: ["@write"]`; ohne die Tools, die Ausführung auslösen:
  `allowedToolsRemove: ["@side-effect"]` (`workflow_control`, `workflow_restart`, `workflow_start`). Ein später
  hinzukommendes Familien-Tool landet so ohne Recipe-Änderung korrekt. Alle Tools der Familie sind `deferred` und belegen im Standard keinen Platz im Tool-Surface-Budget (`server-tools.md` §14).
- **Für externe Agenten** (Claude Code, Cursor) steht dieselbe Familie auf der projektscharfen MCP-Tür
  `POST /mcp/{project}` bereit, wenn ein Eintrag in `_vance/config/mcp-access.yaml` die Capability
  `workflow` freigibt ([mcp-project-access](mcp-project-access.md) §4.2). Die Tools erzwingen
  `Project READ`/`WRITE` selbst, weil diese Tür ohne Dispatcher-Schranke ruft; `workflow_start` nimmt dort
  nur `name`, kein `path`.
- **Bewusst nicht.** Kein Tool zum Ändern von Variablen eines Laufs (§8.8.1: Variablen sind Projektion des Journals;
  der Schreibweg ist Rückgabewert + `storeAs:`, im Debugger also `workflow_simulate` mit `output`). Kein
  `workflow_status` (§8.8). Kein Löschen von Läufen (`RunAction`: das Journal ist der Beleg).

---

## 9. Bounds

```yaml
bounds:
  maxTotalCostUsd:     5.0           # reserviert, siehe unten
  maxWallclockSeconds: 604800        # 7 Tage hard limit
  maxTaskSpawns:       100           # absoluter Cap inkl. Retries
```

Der Bounds-Check läuft **nach jeder Task-Completion** und **vor** dem nächsten Enqueue. Wird ein Bound überschritten, schreibt der Service `StatusRecord(FAILED, reason="bounds exhausted: …")` und beendet den Run. Bounds routen **nicht** über `catch:` — sie sind ein harter Stop.

> **Bounds sind kein Hänger-Schutz.** Sie werden nur ausgewertet, wenn etwas fertig wird — ein Run, in dem nichts fertig wird, erreicht seinen `maxWallclockSeconds` nie. Gegen Stillstand greifen die Fristen und der Watchdog aus §12a, die aus dem Scanner kommen statt aus dem Completion-Pfad.

| Bound | Was er prüft |
|---|---|
| `maxWallclockSeconds` | `now - firstJournalEntry.createdAt > maxWallclockSeconds`. |
| `maxTaskSpawns` | Anzahl `TaskStartedRecord`-Einträge im Journal. Retries zählen mit. |
| `maxTotalCostUsd` | Summe der Modellkosten der **Agenten** des Laufs und seiner Unterläufe in USD (§9a). Überschritten → `FAILED` mit `bounds exhausted: maxTotalCostUsd=…`. |

---

## 9a. Kosten eines Laufs

Ein `agent_task` schreibt beim Spawn einen `ProcessSpawnedRecord(taskId, processId)` ins Journal — die Task-Zeile vergisst ihren
Prozess, sobald der Schritt endet, das Journal nicht. Die Kosten eines Laufs sind die Summe der Modellaufrufe dieser Prozesse im
Usage-Ledger (`LlmUsageService.costOfProcesses`, Detailzeilen nach `processId`, Fehlversuche nicht mitgerechnet) **plus** die der Läufe
darunter: ein Unterlauf (ein Element eines For-Each, ein `workflow_task`) ist ein Lauf mit eigenem Journal und wird über den
Parent-Zeiger auf seinem `StartRecord` gefunden. Mehrere Währungen bleiben mehrere Beträge, nichts wird umgerechnet.

- **Anzeige:** `RunDetailDto.cost` (`currency`, `amount`, `unpricedCalls`) und in der Run-Sicht neben dem Startzeitpunkt („Agent cost").
  `null`, solange der Lauf keinen Agenten gestartet hat.
- **Grenze:** `bounds.maxTotalCostUsd` wird nach **jedem** abgeschlossenen Schritt gegen die USD-Summe geprüft, vor dem nächsten
  Enqueue (§9). Die Kosten eines Agenten stehen im Ledger, sobald seine Aufrufe fertig sind, die Prüfung sieht also alles bis zum
  Ende des gerade beendeten Schritts. **Ein einzelner Schritt kann die Grenze überschreiten**, bevor sie greift — sie hält den Lauf
  an, sie unterbricht keinen Agenten mitten im Turn.
- **Was nicht darin ist:** Modellaufrufe ohne Prozess (ein `LightLlm`-Einzelaufruf aus einem Tool hat keinen), Aufrufe, die älter sind als die
  Detailzeilen des Ledgers (`vance.usage.detail-retention-days`, Default 60 Tage — ein älterer Lauf zeigt, was noch da ist), und Modelle ohne
  Preis (sie stehen als `unpricedCalls`, nicht im Betrag). Es sind die Kosten der **Agenten**, und dort fließt das Geld.
- Das ist **kein** Budget im Sinne von `llm-resource-management.md` §5a: das Tenant-/Projekt-Budget bleibt das Gate in der
  Decorator-Kette und stoppt Aufrufe; `maxTotalCostUsd` stoppt einen *Lauf*.

---

## 10. Tool-Permission-Cascade

```
allowed = tenant.allowedTools  ∩  project.allowedTools  ∩  workflow.allowedTools
denied  = tenant.denied  ∪  project.denied  (überschreibt jedes allow)
```

Drei Schichten, AND-kombiniert. Workflow-Definitionen können den Projekt-Pool nur **verengen**, nie erweitern. Wer kein `allowedTools:` deklariert, bekommt den Default-Pool ohne Side-Effects (`web_search`, `doc_read`, `doc_list`, `inbox_read`).

Tool-Calls in `tool_task` und indirekt aus `agent_task`-Sub-Engines werden gegen diesen Pool geprüft.

---

## 10a. Identität und Verengung eines Laufs

**Ein Lauf hat immer eine Identität.** `startedBy` bestimmt den `SecurityContext`, unter dem `tool_task`,
`script_task` und `shell_task` handeln. `MagratheaWorkflowService` verweigert deshalb jeden Start ohne
nicht-leeres `startedBy`: der `ToolDispatcher` bildet einen fehlenden User auf `SecurityContext.SYSTEM` ab, ein
Lauf ohne Identität liefe still mit Systemvertrauen (etwa ein Hook, dessen Ersteller gelöscht ist). Die Identität
kommt nie aus dem Request (§8.7).

**Ein verengtes Credential bleibt verengt.** Startet ein projekt-gepinnter Token (Integration- oder OAuth-Token,
[integration-tokens](integration-tokens.md) §3.2) einen Lauf, friert der Start den Pin als
`StartRecord.confinedToProject` ein (`MagratheaRunBinding.confinedTo`). Von dort aus:

- **`tool_task`** reicht ihn in den `ToolInvocationContext` weiter; `forToolSubject(ctx)` und der Dispatcher bilden
  daraus einen verengten Kontext. Der Lauf kann so nie mehr als der Token, der ihn gestartet hat.
- **Sub-Runs** (`workflow_task`, `for_each`) erben den Pin aus dem `StartRecord` ihres Parents, nicht aus dem
  Binding des Aufrufers — wer den Child anders startet, kann ihn nicht abwerfen.
- **Restarts** (`rerun` / `retry from`) sind nie weniger verengt als der alte Lauf **und** nie weniger als der
  Aufrufer des Restarts.
- **`agent_task`, `script_task`, `shell_task` sind unter einem Pin nicht zulässig.** Agent, Skript-Token und Runner
  handeln über Sessions und eigene Tokens, in denen der Pin nicht ankommt. Der Start verweigert den Plan, über alle
  States geprüft (wie `requireLogins`), statt ihn mit still verlorenem Pin laufen zu lassen. Erlaubt sind `tool`,
  `condition`, `gate`, `timer`, `workflow`, `for_each` und die Terminals.

Dieselbe Regel schließt eine Lücke an der MCP-Projekt-Tür: `workflow_start` ist dort ohne Dokument-`path` erreichbar,
und ein Plan unter `_vance/workflows/` rief seine Tools bisher mit den vollen Rechten des Users auf.

---

## 11. Pod-Lane-Serialisierung

Pro Projekt läuft maximal **eine** `ProjectLane` gleichzeitig — ein Single-Thread-Executor pro `(projectId)`. Jede Task-Execution, jede Completion-Verarbeitung und jede Transition-Resolution läuft auf dieser Lane. Race-Schutz für die Variable-Map und die Task-Queue kommt von der Lane-Serialisierung.

Tasks werden cross-pod via Mongo-Optimistic-Locking geclaimt (CAS auf `version`). Pro Pod läuft ein `TaskClaimer` (alle 2s) der `PENDING`-Tasks claimt und in die lokale ProjectLane wirft. Wenn ein Pod stirbt, übernimmt der nächste Claim-Versuch eines anderen Pods (siehe §12).

Within-Run-Serialisierung: pro `workflowRunId` ist zu jedem Zeitpunkt maximal ein Task in der Queue, weil der nächste Task erst beim Completion des aktuellen enqueued wird.

---

## 12. Reclaim & Heartbeat

Pod-Crash-Resilience:

- **WAITING_*-Tasks** (`agent_task`/`gate_task`/`timer_task`/`workflow_task`) brauchen im Normalfall **keinen** Reclaim — ihre Completion-Listener feuern Pod-unabhängig. Ein 7-Tage-Gate auf einem gestorbenen Pod wird vom Inbox-Listener auf einem anderen Pod weitergetragen. **Ausnahme `WAITING_SUBPROCESS`:** geht das In-Memory-Completion-Event bei einem Pod-Crash verloren, würde der Task dauerhaft verklemmen — ein Recovery-Scanner (`ReclaimScanner.recoverLostSubprocessCompletions`, nach 5-Minuten-Grace) rekonziliiert solche Tasks gegen den persistierten ThinkProcess-Status.
- **Sync-Tasks** (`condition_task`/`tool_task`/`shell_task`/`script_task`/`terminal`) mit `runStatus = null` können stale werden, wenn der Pod mitten in der Execution stirbt. Der `ReclaimScanner` (alle 60s, pro Pod) findet `CLAIMED`-Tasks mit `claimedAt < now - 5min` und re-queued sie als `PENDING` (Optimistic-CAS).
- **Heartbeat** für lang laufende Sync-Executors: der Dispatcher (`MagratheaTaskExecutor`) pingt automatisch alle 60s `touchHeartbeat(taskId)`, während ein synchroner Type-Executor läuft — kein Executor ruft das selbst. Der Scanner respektiert `heartbeatAt`, sodass ein Task, der länger als die Reclaim-Grace läuft, nicht fälschlich doppelt ausgeführt wird; ein Crash stoppt den Heartbeat, ein echt toter Task wird also weiterhin stale.
- **Exhausted attempts**: nach `maxClaimAttempts` (Default 3) failed der Task terminal mit `outcome=technical_error` — der `catch:`-Block routet wenn deklariert.

---

## 12a. Stillstand — die zwei Netze

§12 beantwortet **benannte** Fehler: der Pod ist gestorben, das Completion-Event ist verloren gegangen. Die Liste solcher Fehler ist aber nicht endlich — ein Defekt im Type-Executor, eine verklemmte Lane, ein Timer, der nicht eingefügt werden konnte, ein `catch:`, das in denselben Hänger zurückroutet. Jeder davon hinterlässt einen Run, der lebt und sich nicht bewegt, und jeder ist ein anderer Bug. Ein Netz, das erst greift, wenn man die Ursache benennen kann, greift bei der nächsten Ursache nicht.

Deshalb zwei ursachen-blinde Schranken, die nur fragen *wie lange schon*:

### 12a.1 Default-Deadline pro Task-Typ (erholbar)

Ein **fehlendes** `timeoutSeconds:` heißt nicht „keine Frist". Die drei Typen, die Kontrolle nach außen geben — `agent_task`, `gate_task`, `workflow_task` — bekommen ohne Deklaration die konfigurierte Typ-Default-Frist:

| Property | Default | Wartet auf |
|---|---|---|
| `vance.magrathea.default-agent-timeout` | `2h` | einen ThinkProcess |
| `vance.magrathea.default-gate-timeout` | `7d` | einen Menschen |
| `vance.magrathea.default-sub-workflow-timeout` | `24h` | einen Sub-Run |

Die Fristen unterscheiden sich um Größenordnungen, weil die wartende Partei es tut. Ein deklariertes `timeoutSeconds:` gewinnt immer — **auch die 0**, die genau dafür da ist zu sagen „dieser hier darf wirklich ewig warten".

Ein abgelaufener Timer ist **erholbar**: er trägt `outcome: timeout` in die `on:`/`catch:`-Routing des States, der Workflow darf also reagieren, statt einfach zu sterben.

### 12a.2 Watchdog (terminal)

Dahinter der `MagratheaWatchdogScanner` (`vance.magrathea.watchdog-interval`, Default stündlich): ein Task, der länger als `vance.magrathea.stall-ceiling` (Default `14d`) in einem nicht-terminalen Status sitzt, bedeutet, dass sein Run steht — egal warum. Der Run wird `FAILED` mit derselben Abwicklung wie ein Stop (Agenten geschlossen, Gates verworfen, Sub-Runs gestoppt) und der Grund `watchdog: no progress for …` im `StatusRecord`.

Das Ceiling liegt bewusst weit über den Typ-Fristen: die sollen zuerst greifen. Beim Watchdog anzukommen heißt, dass auch das Netz darüber versagt hat — deshalb ist sein Urteil terminal und nicht erholbar.

Takt und Ceiling sind zwei verschiedene Fragen: der Takt entscheidet, wie **spät** ein Urteil sein darf, nicht wann es fällig ist. Gegen 14 Tage ist eine Stunde Verspätung nichts — ein Lauf, der zwei Wochen steht, ist nicht dringlicher, weil er zwei Wochen und fünf Minuten steht.

Alle fünf Werte stehen als Defaults in der `application.yml` unter `vance.magrathea:`.

**Ein langsamer Aufruf hält das Projekt nicht an.** Jeder Schritt eines Projekts läuft auf **einer** Lane (ein Thread,
ein Schreiber des Journals). Ein `tool_task` ruft aber oft einen fremden Dienst, und ein synchroner Aufruf der Dauer *d*
hielt jeden anderen synchronen Schritt desselben Projekts *d* lang an (gemessen: ein 3-s-Aufruf ließ einen trivialen
Lauf im selben Projekt 2,8 s warten, in einem anderen Projekt 70 ms; zwanzig Läufe mit je 500 ms Dienstzeit brauchten in
einem Projekt 11 s, auf sechs Projekten verteilt 2,2 s — `planning/archive/magrathea-praxistauglichkeit.md` §3.5). Deshalb läuft
der Aufruf eines `tool_task` **neben** der Lane: `MagratheaTypeExecutor.runsOffLane()` stellt ihn auf einen eigenen
(virtuellen) Thread, die Lane ist sofort wieder frei, und das Ergebnis kommt — wie bei einem Agenten — als
`TaskCompletedEvent` zurück und geht für Journal und Übergang wieder **durch die Lane**. Nur das Warten ist
heruntergenommen, die Reihenfolge der Schreibvorgänge nicht.
- **Obergrenze:** `vance.magrathea.max-concurrent-calls` (Default `5`) Aufrufe je Projekt gleichzeitig. Ein Aufruf darüber
  wartet auf einen freien Platz, er wird nicht abgelehnt; `0` hebt die Grenze auf. Sie schützt den Dienst vor einem Stoß
  von Läufen, nicht die Lane.
- **Stop und Abbruch erreichen den Aufruf:** ein laufender Aufruf auf diesem Pod wird unterbrochen und sein späteres Ergebnis
  verworfen (`MagratheaTaskExecutor.cancelInFlight`); damit ist ein `tool_task` jetzt auch per `ABORT` abbrechbar (§8.11).
  Ein Aufruf auf einem anderen Pod ist von hier nicht erreichbar und läuft aus.
- **Reclaim wie bisher:** der Task bleibt `CLAIMED`, solange der Aufruf läuft, und der Heartbeat hält die Anspruchnahme
  am Leben; stirbt der Pod, bleibt der Heartbeat aus, der Task wird veraltet und nach der Karenzzeit wieder `PENDING`
  (ein Seiteneffekt kann dabei doppelt laufen — das galt für synchrone Tasks schon).
- **`shell_task` und `script_task` laufen ebenso neben der Lane** (`runsOffLane()`); ein Skript wird bei Stop oder Abort
  nur über die Thread-Unterbrechung beendet (nach bestem Bemühen, die Skript-Engine prüft das an ihren Kontrollpunkten) —
  Skripte sollen kurz geschnitten sein. Die Obergrenze zählt **je Projekt und je Task-Art** (Tool-Aufrufe, Shell-Befehle und Skripte
  getrennt), damit fünf lange Shells keinen Tool-Aufruf am Start hindern.
- **`shell_task` läuft nur auf dem Runner:** hat das Projekt (oder sein Mandant, oder die zentrale Fallback-Konfiguration) einen **Runner**, läuft der Befehl dort (`exec.start`, danach `exec.stat`, am Ende `exec.status` für die Ausgabe). Ohne Runner endet der Task mit `unavailable`; ein gebundener, aber **nicht erreichbarer** Runner ist ebenfalls ein Fehler (`unavailable`). Die Frist (`timeoutSeconds`, Default 30 s) geht als Deadline an den Runner, der den Job dort beendet.
- **`dirName` darf fehlen:** dann bekommt der Task ein eigenes RootDir für die Dauer des Befehls (auf dem Runner mit
  `root.create`) und es wird danach entfernt (`root.delete`). Schritte, die einander Dateien übergeben, nennen dasselbe
  `dirName`.
- **Stop und Abort beenden den Befehl wirklich:** `cancelRunning` tötet den Job (auf dem Runner mit `exec.kill`) —
  ein Thread-Interrupt allein ließe das Programm auf dem Host weiterlaufen. Damit ist ein laufendes `shell_task` zum ersten Mal per `ABORT`
  abbrechbar.
- Einen Zugriff auf RootDirs **serialisiert das System nicht** (weder `ExecJobs` noch der Runner): zwei Runs mit demselben
  `dirName` können gleichzeitig dort arbeiten, wie auch Agenten es können. Das ist Sache des Workflow-Autors.

`HELD`-Tasks sind ausgenommen: ein pausierter Run steht mit Absicht.

**Ausgenommen ist auch ein State mit deklariertem `timeoutSeconds: 0`** — aus demselben Grund. Die 0 ist die einzige Art, wie ein Autor „dieser hier darf wirklich ewig warten" sagt (§12a.1); ohne diese Ausnahme widersprächen sich die beiden Netze, und der Watchdog gewänne: ein absichtlich offen gelassenes Gate würde nach dem Ceiling mit dem Grund „no progress" beendet, also als Defekt gemeldet, obwohl es die geschriebene Absicht war. Der Scan liest dafür pro Kandidat den eingefrorenen Plan (ein Journal-Read plus ein YAML-Parse, stündlich, maximal 64 Zeilen). Ein Plan, der sich **nicht** parsen lässt, gilt dabei **nicht** als ausgenommen: ein unlesbares Run-Dokument ist genau die Art Defekt, für die dieses Netz da ist.

**Master-only.** Der Watchdog läuft — anders als Claimer und Reclaim-Scanner — auf **einem** Pod. Die beiden anderen dürfen pod-lokal laufen, weil jeder ihrer Schritte ein Mongo-CAS ist und ein Rennen einfach einen Gewinner produziert. Die Watchdog-Abwicklung ist dagegen eine Kette von Seiteneffekten ohne Compare-and-Set: Prozesse schließen, Inbox-Items verwerfen, Sub-Runs stoppen, terminalen Record anhängen. Zwei Pods gleichzeitig würden denselben Run doppelt abwickeln und zwei terminale Records journalen. Er nimmt deshalb das Master-Lease wie die anderen cluster-weiten Sweeps (`ClusterCleanupTick` & Co.); ohne `ClusterMasterService` (Feature aus ⇒ Single-Pod) läuft er unbedingt.

Nicht Projekt-Home-Pod: Magrathea kennt keine Projekt-Pod-Affinität — Tasks werden cross-pod per CAS geclaimt, die `ProjectLane` serialisiert nur pod-lokal. Eine Home-Pod-Zuordnung nur für den Watchdog wäre ein Konzept, das das Subsystem sonst nirgends hat.

`FAILED` statt `TERMINATED` ist kein Kosmetik-Unterschied. Ein Stop ist eine Entscheidung, die jemand getroffen hat; ein Stillstand ist ein Defekt. Eine Run-Liste, die beides gleich anzeigt, versteckt genau das, was man ansehen müsste.

Jede Setting-Null schaltet das jeweilige Netz ab.

---

## 13. Web-UI

- **Listing**: `GET /workflows/runs` returniert MagratheaProcessDto-Liste, newest first.
- **Detail**: `GET /workflows/runs/{runId}` liefert Status, currentState, vars, params, result, timestamps.
- **Workflow-YAML-Editor**: der Edit-Tab des generischen Document-Editors (Pfad `_vance/workflows/`) bleibt der Weg zum rohen YAML; der grafische Editor (§13.1) schreibt in dasselbe Dokument.
- **Flow-Ansicht**: ein Dokument mit `kind: vance-workflow` (§2.5) bekommt im Cortex einen View-Tab (`WorkflowFlowView`), der die State-Machine als Diagramm zeichnet — in zwei Modi: **Show** (nur lesen) und **Build** (bearbeiten, §13.1). Das Zeichnen ist die geteilte, rein lesende Komponente `WorkflowGraph` (`src/workflowGraph/`, VueFlow + Dagre-Auto-Layout, Top-Down oder Links-Rechts); der Tab fügt den Knopf **Ausführen** hinzu, der `runs.html?project=…&start=<pfad>` in einem neuen Tab öffnet. **Gestartet wird ausschließlich in der Run-Sicht** (Parameter, Debug, Schritt), nicht im Cortex und nicht im Insights-Tab, der nur dorthin verweist. Der Graph ist rein abgeleitet: es gibt keine gespeicherten Knoten-Positionen, auch im Build-Modus nicht. Der **Körper einer Schleife** (§3.9) ist mit einem gestrichelten Rahmen umgeben, der den Namen der Schleife trägt; verschachtelte Schleifen geben ineinanderliegende Rahmen. Der Rahmen wird nicht gezeichnet, sondern vom Layout erzwungen: der Körper ist ein Cluster des Layout-Graphen (Dagre, compound), seine States bleiben zusammen und kein fremder State liegt im Rahmen. Der Name der Schleife steht **über** der gestrichelten Linie, im Abstand zum nächsten äußeren Rahmen, damit er keine Kantenbeschriftung verdeckt. Knoten tragen das **Icon ihres Task-Typs** (eine Bedeutung je Typ im UI-Vokabular, `task-agent`, `task-shell`, `task-script`, `task-tool`, `task-gate`, `task-timer`, `task-condition`, `task-workflow`, `task-for-each`, `task-end`, `task-terminal`; die Zuordnung steht in `workflowGraph/taskIcon.ts`), den Task-Typ — bei einem `tool_task` statt des Typ-Icons das **Logo des Dienstes**, dem das Tool gehört (Icon des Katalog-Eintrags; der Dienst steht in der Tool-Liste, die der Editor beim ersten `tool_task` holt; ohne Eintrag oder Icon bleibt das Typ-Icon, ein nicht ladbares Logo fällt darauf zurück) —, Start-Marker, Retry-Marker und die typ-spezifische Kernangabe (Recipe / Tool / Command / Duration / …); Kanten sind nach Herkunft unterschieden — `on:` durchgezogen, `catch:` gestrichelt-warm, `condition:`-Branches in Akzentfarbe. Kanten zwischen denselben zwei States (etwa mehrere `catch:`-Arten auf einen Handler) werden **als eine Kante gezeichnet**, deren Beschriftung alle Namen nennt (`success, business_error, technical_error`); sie trägt Id und Stil der ersten. Das gilt nur für die Zeichnung: der Inspektor des Quell-States listet weiterhin jede Kante einzeln, und ein Klick auf die gemeinsame Kante wählt die erste. Strukturprobleme, die das Bild zeigen kann (Transition auf einen nicht deklarierten State, unbekannter Task-Typ, `start` ohne Ziel), erscheinen als Banner über dem Canvas plus Ghost-Knoten — die verbindliche Prüfung bleibt serverseitig.
- **Run-Sicht** (`runs.html`, [runs-view](runs-view.md)): Liste, Detail, Steuerung (Pause/Resume/Stop/Step) und der **Plan des Laufs** — dieselbe `WorkflowGraph`-Komponente, gezeichnet aus dem **eingefrorenen** YAML des `StartRecord` (nicht aus dem Dokument, wie es inzwischen aussieht), mit dem Laufzustand je State als Overlay (erledigt, Fehler, läuft, angehalten, Anzahl der Eintritte).
- **Trennung:** Bearbeitungscode liegt unter `cortex/workflowEdit/` und wird von Run-Sicht und `WorkflowGraph` nie importiert; eine ESLint-Regel (`vance/read-only-workflow-views`) erzwingt die Richtung für `@/cortex/*` und `@/kindViews/*`, auch für Unterordner. Geteilt wird nur, was nichts über Bearbeiten weiß (§13.1, „Aufbau“): Codec, Layout, Knotenkarte, Kantenstil.

Event-Stream und Live-Updates sind v2 (Pause/Resume/Stop gibt es, siehe runs-view) — der Snapshot-Endpoint reicht für die v1-"was läuft gerade?"-Sicht und ist günstig (eine Journal-Read).

### 13.1 Der Editor (Modus „Build“)

**Aufbau.** `WorkflowGraph` (Show) und der Editor-Canvas `WorkflowEditGraph` (Build) zeichnen mit denselben Bausteinen in `workflowGraph/`: dem Codec `parseWorkflowGraph`, dem Layout (`layout.ts`, Dagre), der Knotenkarte `WorkflowNodeCard.vue` und dem Kantenstil (`flowElements.ts`). Der Editor erweitert `WorkflowGraph` nicht — Handles, Auswahl und Verbindungs-Drag lägen sonst im Bundle der Run-Sicht. Ein Umschalter „Show | Build“ im Tab wechselt zwischen beiden; Build ist bei einem schreibgeschützten Dokument gesperrt. Rechts zeigt ein Inspektor den gewählten State (in Show nur lesend) oder die gewählte Verbindung.

**Schreiben.** Jede Aktion ist eine Funktion Text → Text auf einem `yaml`-Document (`workflowMutations.ts`, ohne Vue): sie ändert genau den betroffenen Knoten und druckt das Dokument neu. Kommentare, Reihenfolge, `$meta` und unbekannte Felder bleiben erhalten; ein Aufruf ohne Wirkung liefert den Text byte-gleich zurück. Eine Ausnahme: ein Kommentar am Zeilenende direkt hinter einem Schlüssel ohne Wert (`plan:  # …`) rutscht in die Zeile darunter. Eine Änderung verlässt den Editor als neuer Dokumenttext (`update:doc`); **Speichern, Dirty-Anzeige und ETag macht die Shell** wie bei jedem anderen Edit, der Editor hat keinen eigenen Schreibpfad. Was die Mutationsschicht verweigert, wäre strukturell kaputt (doppelter State-Name, Übergang auf einen nicht vorhandenen State, zweites `else`); ob das Ergebnis läuft, entscheidet der Server (§2.5).

**Anordnung.** Das Diagramm ordnet sich ohne weitere Angabe **selbst** an (Dagre, jedes Mal neu). Im Build-Modus lassen sich States mit der Maus verschieben; sie rasten auf einem 20er-Raster ein. Beim ersten Verschieben wird die Anordnung **für alle States** festgehalten — ein Block `layout:` (§2.1) im Workflow, damit nichts anderes springt —, danach ändert jedes Verschieben nur den Eintrag dieses States. Ein neuer State bekommt in einer festgehaltenen Anordnung sofort einen Platz unter dem gewählten (oder dem State, von dem aus er angelegt wurde), dem Nachbarn weicht er aus. Umbenennen und Löschen führen den Block mit. **„Re-arrange“** entfernt den Block: die automatische Anordnung ist wieder da. Solange ein Block besteht, ist der Umschalter Vertikal/Horizontal gesperrt (er gilt nur für die automatische Anordnung); ein State, den der Block nicht nennt, wird automatisch platziert. Der Rahmen einer Schleife (§13) ist das Rechteck um ihre Körper-States an den Stellen, an denen sie stehen — er folgt einem verschobenen State; ob dabei fremde States hineinragen, prüft nichts. Das Speichern geht wie jeder Edit durch die Shell und ändert damit das Dokument (Version, Diff).

**States.** „Add state“ öffnet eine durchsuchbare **Palette**: die elf Task-Typen mit je einem Starter-Rumpf und ihrem Icon, darunter jedes Tool, das ein `tool_task` aufrufen kann (`GET …/workflow-tools`, §3.3), nach Service gruppiert mit dem Katalog-Eintrag (Titel, fehlende Anmeldung, Highlights mit Parameter-Beispiel). Die Gruppe trägt das Icon oder Logo ihres Eintrags in der Überschrift; ein Tool legt ein `tool_task` mit `tool:` und dem Beispiel an. Im Inspektor: umbenennen (`start:` und alle Übergänge ziehen mit), „Make start“, löschen (die Rückfrage nennt die Übergänge, die mit verschwinden; war der State der Start, wird der erste verbleibende zum Start).

**Verbindungen.** Eine Linie vom unteren Handle eines States zu einem anderen fragt in einem Dialog nach **Art** (`on`, `catch`, Branch einer `condition_task`, `else`) und **Name**; auf leerem Canvas losgelassen öffnet sie zuerst die **Palette** — Task-Typ oder Tool, dieselbe Auswahl wie bei „Add state“ — und fragt danach nach Art und Name; die Verbindung legt dann den gewählten State neu an. Wird die Palette ohne Wahl geschlossen, entsteht nichts. Die angebotenen Wörter sind Vorschläge je Task-Typ (Outcomes wie `approved`/`rejected`/`fired`, die elf Fehlerarten aus §4.2), kein Zwang. Eine gewählte Verbindung lässt sich umhängen, umbenennen und löschen. Regeln der Mutationsschicht: ein `terminal` hat keine Ausgänge, Branches und `else` nur an einer `condition_task`, ein `else` steht zuletzt und nur einmal, ein Outcome nur einmal je State.

**Parameter.** Der Inspektor zeigt pro Task-Typ ein Formular (Recipe, Prompt, Command, Duration, Inbox, Items, `timeoutSeconds`, `storeAs`, Zähler, …; `stateFieldSpecs.ts`). Text wird geschrieben, sobald das Tippen pausiert; ein leeres Feld entfernt den Schlüssel und eine dadurch leere Map. Beim `tool_task` entsteht das Formular aus dem `paramsSchema` des Tools: Pflichtparameter und schon gesetzte zuerst, der Rest eingeklappt; Zahlen, Booleans und Enums sind getypt, Verschachteltes ist ein kleines YAML-Feld, und ein **Platzhalter** (`${state.x}`) ist immer erlaubt und bleibt Text (§3.7a, typisierte Platzhalter). Ist das Tool unbekannt oder ohne Schema, bleiben die Parameter als YAML editierbar. Darunter zeigt ein aufklappbarer Block **„Was das Tool zurückgibt“** die Felder des `outputSchema` (§3.3) als Pfade mit Typ und Beschreibung — den Umschlag (`status`, `ok`, `headers`, `body`, `json`, bei MCP `structuredContent`) und darunter das Schema der Antwort, Listen mit `[0]`. Ist `storeAs:` gesetzt, steht jedes Feld als der Platzhalter da, der es in einem späteren State liest (`${state.msgs.json.messages[0].ts}`), und lässt sich kopieren; sonst weist der Block auf `storeAs:` hin. Ein großes Schema wird mit einem Suchfeld eingegrenzt (es zeigt 40 Treffer, behält höchstens 400 Felder). Beschreibt ein Tool sein Ergebnis nicht, sagt der Block das. Alles, was kein Feld abdeckt (`retry`, `decide`, `score`, `result`), steht als **YAML-Fragment** darunter. Geteilte Blöcke (`inbox.tags`, `params.schema` eines Agents) bleiben beim Schreiben erhalten, sind aber nur im Raw-Tab sichtbar.

**Quellen.** Eine Zeile „Starts with“ listet die Events (`workflow:` nennt diesen Workflow) und Scheduler (`workflow:` ebenso), die ihn starten, als Chips (`GET …/events`, `GET …/scheduler`, §8.4, §8.6). In Build öffnet „Add source“ einen Dialog: ein **Service-Trigger** aus dem Katalog (Eingaben wie Kanal oder Repository, `POST …/workflow-triggers` — Event, Secret und Anmeldung beim Dienst bzw. Poll-Scheduler, §3.2a), ein schlichter **Webhook** (`POST …/events`: Event mit generiertem Bearer-Token, der **einmal** im Dialog angezeigt wird, [events](events.md) §2b) oder ein **Zeitplan** (Name, Beschreibung, Cron; `PUT …/scheduler/{name}`). Entfernen kann der Editor jedes Event und jeden Scheduler des Projekts (ein vom Tenant geerbter bleibt stehen): Katalog-Events über den Katalog (der Dienst wird abgemeldet), andere Events mit ihrem Token über `DELETE …/events/{name}`. Grenzen: nur ein Workflow unter `_vance/workflows/` ist per Namen auffindbar, sonst steht in der Zeile ein Hinweis statt der Quellen. Ein **Poll-Trigger** legt einen neuen Workflow samt Scheduler an (§3.2a); im Dialog steht ein entsprechender Hinweis, und die Quelle erscheint als Chip des **neuen** Workflows, nicht des geöffneten.

**Prüfen.** Strukturprobleme, die das Bild zeigen kann, stehen live über dem Canvas (wie in Show). „Check on server“ ruft `GET /brain/{tenant}/documents/validate` auf — dieselbe Prüfung wie ein Start (§2.5), aber auf der **gespeicherten** Fassung des Dokuments, nicht auf dem getippten Text.

Plan und Verlauf: `planning/archive/workflow-editor.md`.

---

### 13.2 Mitgelieferte Vorlagen

Neue Workflows entstehen aus **Dokument-Vorlagen** (`_vance/templates/workflow-*.yaml` + `.tmpl.yaml`, siehe document-templates):
Ein Formular, das einen Workflow erzeugt, der sofort läuft. Die Vorlagen tragen die Schritte, die man sonst von Hand baut — Tool-Aufrufe der
Dienste, eine Schleife, ein Tor zum Menschen. Mitgeliefert sind:

| Vorlage | Was sie tut |
|---|---|
| `workflow` | der leere Rahmen: ein Agent arbeitet, ein Mensch prüft |
| `workflow-draft-approve-act` | Entwurf → Freigabe → Aktion (ein beliebiges Tool) |
| `workflow-triage-route` | einen Eingang einordnen (dringend, normal, ignorieren) und verteilen — für Events und Webhooks |
| `workflow-iterate-until-good` | Schreiben und Prüfen in Runden |
| `workflow-wait-and-follow-up` | Ergebnis, Warten, Nachfassen |
| `workflow-call-with-sign-in` | Dienst aufrufen, bei Bedarf neu anmelden |
| `workflow-mail-triage` | die ungelesenen Mails eines IMAP-Postfachs holen, **jede bewerten** (dringend, normal, ignorieren), bei dringenden eine Nachricht in den Posteingang legen (`inbox_post`, wartet nicht), auf Wunsch als gelesen markieren (`set_seen`) |
| `workflow-mail-reply` | zu jeder ungelesenen Mail eine Antwort entwerfen, **im Posteingang freigeben lassen**, über ein SMTP-Pack senden, die Mail als gelesen markieren |
| `workflow-mail-send` | eine Mail nach Anweisung schreiben, auf Wunsch freigeben lassen, über ein SMTP-Pack senden — für Zeitpläne und Events |
| `workflow-slack-digest` | die letzten Nachrichten eines Slack-Kanals lesen, zusammenfassen, die Zusammenfassung in den Posteingang legen |
| `workflow-for-each-item` | die Vorlage für „für jedes … tu …“: eine Schleife (§3.9) über eine Liste, ein Agent je Element, die Ergebnisse werden eingesammelt |

Die Mail- und Slack-Vorlagen nennen das Pack **beim Namen**, den der Operator ihm gab (`pack`, `imapPack`, `smtpPack`); der Rest — Tool-Namen,
Parameter, wohin eine Schleife schließt — ist festgelegt. Wer neue Mails **eintreffen** lassen will statt sie im Zeitplan zu holen, nimmt den Trigger
`new-mail` des Katalog-Eintrags `imap` (§3.2a) und lässt `handle` den Körper der Vorlage übernehmen. Ein Wert, der in ein YAML-Block-Skalar
fällt (`criteria`, `instruction`), ist **einzeilig**; ein Wert in Anführungszeichen (`subject`, `to`) enthält keine.

## 13a. Prozess-gebundener Betrieb (Vogon)

Derselbe Runner, dieselbe Grammatik, ein anderer Start: wird ein Lauf von einem **ThinkProcess** gestartet statt von Scheduler, Event oder Tool, gehört er dieser Session und diesem Prozess. Das ist die [Vogon-Engine](vogon-engine.md).

Was daran hängt:

| | headless | prozess-gebunden |
|---|---|---|
| Gate | Inbox-Item | Inbox-Item **plus** `ProcessEvent(BLOCKED)` an den Owner; Antwort auch als durchgereichter Chat-Text |
| Ergebnis | `ResultRecord` im Journal | zusätzlich `REPLY` an den Owner-Prozess |
| Fortschritt | still | ein Status pro State-Eintritt (außer `condition_task`/`terminal` — Kontrollfluss, kein Fortschritt) |
| Session der `agent_task`-Worker | `_magrathea_<runId>` (system) | die Session des Owners |
| `inheritContext:` | nicht verfügbar | verfügbar |

**Capabilities.** Ein State kann deklarieren, dass er ohne bestimmte Bindung nicht laufen *kann* (`MagratheaTypeExecutor.requires`) — heute genau ein Fall: `inheritContext:` braucht einen Owner-Prozess. Geprüft wird **beim Start**, über alle States, nicht nur die erreichbaren: ein Plan, der je nach Pfad läuft oder stirbt, ist schlechter als einer, der abgelehnt wird, solange jemand hinsieht.

Wer den Fall behandeln will, deklariert `catch: { capability_missing: <state> }` — dann lässt der Start durch und die Unmöglichkeit ist ein Outcome, den der Autor eingeplant hat.

Capabilities werden beim Start in den `StartRecord` eingefroren. Eine später gelöschte Session darf einen laufenden Plan nicht nachträglich illegal machen.

**Anmeldung des Benutzers.** Dasselbe Muster, eine andere Frage: ruft ein `tool_task` ein Tool, das das **OAuth-Token des
Benutzers** schickt, muss dieser Benutzer das Konto verbunden haben. `MagratheaTypeExecutor.unmetLogins` beantwortet das
**beim Start**, ebenfalls über alle States; der Start wird mit einem Satz abgelehnt („user 'alice' has not connected
'slack'“), statt in der Mitte des Laufs an einem 401 zu scheitern. Ein Tool meldet seine Anmeldungen über
`Tool.requiredUserLogins()` — ein REST-Pack aus den `{{secret:user:oauth.<provider>.access_token}}`-Verweisen seiner
`auth`-Felder; eine **projekt- oder tenantweite** Anmeldung braucht keinen Benutzer und taucht dort nicht auf. Ein Lauf
**ohne Benutzer** hat kein Konto und wird abgelehnt, wo ein solches Tool aufgerufen wird. Ein Tool, dessen Name aus einem
Platzhalter entsteht oder das das Projekt nicht kennt, wird nicht geprüft; das entscheidet der Aufruf.

Wer den Fall behandeln will, deklariert `catch: { auth_error: <state> }` am State — dann lässt der Start durch, und das
Fehlen der Anmeldung ist ein Outcome, den der Autor eingeplant hat (§4.2). Das übliche Muster ist ein Gate, das einen
Menschen neu anmelden lässt, und ein Schritt zurück zum Aufruf; die Vorlage **„Workflow: Dienst aufrufen, bei Bedarf neu
anmelden“** (`workflow-call-with-sign-in`) bringt es fertig mit — Retry mit Wartezeit für `rate_limited`/`unavailable`,
höchstens zwei Anmelde-Runden über `enterCounter`, `not_found` als gewöhnlicher Ausgang.
Grenze: MCP-Server mit OAuth-Anmeldung des Benutzers bieten ihre Tools **nur an, solange die Anmeldung besteht**; ohne sie
fehlt das Tool, und der Start sieht es nicht als „Anmeldung fehlt“.

**Sichtbarkeit.** Ein gebundener Lauf gehört zur Session eines Menschen; die Projekt-Prüfung des `RunController` deckt das nicht ab. `MagratheaRunSource.visibleTo` lässt ihn deshalb nur für den Session-Owner oder einen Projekt-Admin durch, und hängt einen Session-Link an die Detailsicht.

## 14. Implementation-Hinweise

Java-Implementierung unter `de.mhus.vance.brain.magrathea.*` (Service-Layer) und `de.mhus.vance.shared.magrathea.*` (Persistenz). Die Bezeichnung **Magrathea** (Adams-Universum: ein Computer aus Sub-Computern, der Aufgaben durch Komposition löst) ist die interne Namensgebung; user-facing bleiben alle Surfaces "Workflow" benannt.

Mongo-Collections:

| Collection | Inhalt |
|---|---|
| `magrathea_journal` | Append-only Audit-Records pro Run. Indexed auf `(tenantId, projectId, workflowRunId, createdAt)`, plus partial-unique-Index auf `(tenantId, projectId, workflowRunId, taskId, type=TaskResultRecord)` für idempotente Completion-Append. Reads sind durchgängig tenant/project-scoped (nicht mehr rein über `workflowRunId`). |
| `magrathea_tasks` | Pending/Claimed/Done-Tasks. Indexed auf `(projectId, status, nextAttemptAt)` für Claim-Scan, `(claimedBy, claimedAt)` für Reclaim. |
| `magrathea_timers` | Pending Timer mit `linkedTaskId` + `firedOutcome`. Indexed auf `(firedAt, fireAt)` für Scanner, unique auf `linkedTaskId`. |

Service-Aktivierung über `vance.services.magrathea: true` in `application.yml`. 

Vollständige Implementierungs-Details: `planning/archive/workflow-service.md`.

---

## 15. Was v1 NICHT macht

- **Webhooks von außen.** Externe HTTP-Calls bräuchten ein Gateway-Modul mit Auth/Rate-Limit/Tenant-Routing — das Event-Subsystem dafür existiert noch nicht.
- **Cross-Project-Workflows.** Ein Workflow lebt im Scope eines Projekts. Cross-Project geht nur über `workflow_start`-Tool-Calls mit explizitem Cross-Project-Routing.
- **Inline-Recipe-Definitionen** im YAML. Tasks referenzieren nur Recipe-Namen.
- **Parallele Branches** (Fan-Out / Fan-In). Heute nur sequenzielle Transitions. Wer Parallelität braucht: mehrere `workflow_task`-Sub-Spawns + manuelle Aggregation.
- **Versionierte Run-Migration.** Wenn eine Workflow-Definition geändert wird, laufen aktive Runs auf ihrem Frozen-Snapshot weiter.
- **Live-Event-Stream im Web-UI.** Snapshot-Refresh statt Push.
- **Visueller Workflow-Editor.** YAML-Authoring über den Document-Editor.

---

## 16. Offene Punkte

- **Cross-Project-Globale-Locks.** Variablen leben pro Run; ein "nur ein Deploy zur Zeit"-Lock über mehrere Workflows hinweg braucht eine separate Project-Level-Lock-Collection.
- **Cross-Pod-ThinkProcess-Termination.** Aktuell muss der ThinkProcess auf dem gleichen Pod wie sein parent-Workflow leben (Projekt-Lane-Affinität). Wenn ThinkProcesses später pod-übergreifend deployt werden, braucht der `ThinkProcessCompletionListener` einen Mongo-vermittelten Sync-Pfad.
- **`condition_task`-Fast-Path.** v1 schreibt für jeden 1-µs-Eval einen `TaskStartedRecord` + `TaskResultRecord`. Ein Hot-Path könnte beide Records in einem einzigen Mongo-Write zusammenfassen.
- **Auto-Default für `criticality: LOW` Gates.** Vogon §2.3 hat das Pattern; Magrathea v1 implementiert es nicht.
- **Listing-Pagination.** `GET /runs` ist auf 100 Treffer gecappt. Echte Pagination kommt, wenn ein Projekt regelmäßig viele Runs hat.

---

## 17. Vorgänger-Konzept (historisch)

Vor dem Magrathea-Workflow-Subsystem gab es ein anderes "Workflow"-Konzept: **Templates für Marvin-Task-Bäume** mit `fixed:`-Knoten, die der LLM nicht umstrukturieren darf. Diese Idee ist in der Marvin-Engine selbst aufgegangen — siehe [marvin-engine](marvin-engine.md). Der Begriff "Workflow" gehört seitdem dem Magrathea-State-Machine-Subsystem.

`instructions/workflows.md` (Designdiskussion vom 2026-05-14) ist die Quelle des hier dokumentierten Magrathea-Konzepts.
