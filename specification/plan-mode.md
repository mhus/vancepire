# Vancetope — Plan-Mode

> **Plan-Mode** ist Vances Mechanik für *Erkundung-vor-Ausführung* bei
> nicht-trivialen Anfragen. Plan, Todo-Liste und expliziter Übergang
> zur Ausführung sind als eigenständige Actions im Schema modelliert.
>
> Plan-Mode lebt als **shared Layer** unter
> `vance-brain.thinkengine.plan` (`PlanModeActionSchema` +
> `PlanModeService`). Engines, die ihn unterstützen (heute Arthur und
> Eddie), unionen die vier Action-Typen in ihr eigenes Schema und
> rufen `PlanModeService.dispatch(...)` am Anfang ihres Action-Loops.
> Engine-spezifisch bleiben nur Persona-Prompts, Tool-Filter und der
> Dispatch-Stub. Ford, Marvin, Vogon nutzen Plan-Mode nicht.
>
> Siehe auch: [arthur-engine](arthur-engine.md) (Engine-Framework,
> Action-Lifecycle), [eddie-engine](eddie-engine.md) (Hub-Engine),
> [think-engines](think-engines.md) (Mode/Status-Trennung),
> [recipes](recipes.md) (`planMode`-Property), [user-progress-channel](user-progress-channel.md)
> (komplementärer Side-Channel — Plan-Mode ist **nicht** progress).

---

## 1. Rolle und Einordnung

Plan-Mode ist eine **Eigenschaft eines Plan-Mode-fähigen Think-Process**,
kein eigener Process-Typ. Die jeweilige Engine entscheidet pro
User-Anfrage autonom (über System-Prompt-Trigger), ob die Aufgabe ein
Plan-Mode-Lauf wert ist. Heute unterstützen Arthur (Worker-Chat) und
Eddie (Voice-Hub) Plan-Mode; sie konsumieren denselben
`PlanModeService` und verhalten sich strukturell identisch.

**Was Plan-Mode löst:**

- Bei komplexen Implementierungs-Aufgaben (Architektur-Eingriff,
  Multi-Modul-Änderung, unklare Anforderung) zeigt die Engine dem User
  **vorab einen Plan**, holt **Approval** ein, und führt dann
  strukturiert aus.
- Während der Erkundung kann die Engine **physisch keine Schreib-Tools
  aufrufen** (Tool-Filter), das Modell kann gar nicht erst in die
  Versuchung kommen.
- Während der Ausführung pflegt die Engine eine **TodoList**, die der
  User live sieht.

**Was Plan-Mode nicht ist:**

- Kein Ersatz für direkte Antworten / einfache Delegation. Bei
  trivialen Anfragen läuft die Engine unverändert in NORMAL-Mode.
- Kein universelles Engine-Feature — Worker-Engines (Ford, Marvin,
  Vogon) nutzen es nicht. Plan-Mode setzt einen LLM-getriebenen
  Action-Loop voraus, den nur die Chat-/Hub-Engines haben.
- **Frankie nutzt eine reduzierte Variante** ([frankie-engine §9](frankie-engine.md#9-plan-tracking-reduzierte-plan-mode-variante)):
  TodoList-Persistenz + Per-Turn-Prompt-Block + zwei
  Tools (`todo_write`, `todo_update`), aber **kein** Mode-Switch,
  **kein** Approval, **kein** Read-Only-Filter. Selbe `todos`-
  Persistenz und WS-Notifications, andere Mechanik.
- Kein Inbox-Approval-Workflow. User-Antwort auf den vorgelegten Plan
  läuft als ganz normale Chat-Message zurück, kein dediziertes
  Approval-Item. (Ausnahme: der Topic-Recompaction-Hook §15 nutzt
  ein Inbox-Item, aber das passiert *nach* Plan-Completion.)

Architektonisch ist Plan-Mode ein eigener `ProcessMode`-Enum-Wert auf
dem Process, ergänzt um ein mode-aware Action-Schema und eine
mode-aware Prompt-Variante — kein Permission-Layer-Flag, sondern eine
echte Mode-Dimension neben `status`.

---

## 2. Mode-Modell

Neues Feld `mode: ProcessMode` auf
`ThinkProcessDocument`.
Orthogonal zu `status` — Status sagt was die Lane gerade tut (RUNNING /
IDLE / BLOCKED / …), Mode sagt **welche Art von Arbeit** Arthur leistet.

| Wert | Bedeutung |
|---|---|
| `NORMAL` | Default. Arthur antwortet direkt, delegiert, oder triggert Plan-Mode. |
| `EXPLORING` | Erkundungs-Phase. Tool-Filter aktiv (read-only). Action-Set: `PROPOSE_PLAN`, `ANSWER` (Rückfrage), `START_PLAN` (Sub-Erkundung). |
| `PLANNING` | Plan vorgelegt, wartet auf User-Antwort. Tool-Filter weiterhin read-only. Action-Set: `START_EXECUTION`, `PROPOSE_PLAN` (Edit), `ANSWER`, `START_PLAN` (Re-Explore). |
| `EXECUTING` | User hat Plan akzeptiert. Tool-Filter relaxiert. Action-Set: alle Arthur-Actions inkl. `TODO_UPDATE`. Bei Abschluss → `NORMAL`. |

Mode-Transitionen sind atomare DB-Updates via
`ThinkProcessService.updateMode(processId, mode)`. Persistiert und
race-frei.

**Worker-Engines** (Ford, Marvin, Vogon, Slartibartfast, Zaphod)
ignorieren `mode` — die Default-Implementierung von
`ThinkEngine.filterAllowedToolsForMode(...)` lässt das Tool-Set
unverändert. Plan-Mode-fähige Engines (Arthur, Eddie) überschreiben
den Filter analog: in `EXPLORING` / `PLANNING` greift die
read-only-Whitelist (siehe §5).

---

## 3. Action-Vokabular

Vier neue Action-Typen ergänzen Arthurs bestehendes Schema (siehe
[arthur-engine §3](arthur-engine.md)):

### 3.1 `START_PLAN`

Optional: `goal` — vom Modell formulierte Goal-Zusammenfassung.

**Erlaubt in:** NORMAL, EXPLORING, PLANNING, EXECUTING.
**Effekt:** `process.mode = EXPLORING`. Read-only-Tool-Filter aktiv ab
nächstem Turn. Engine läuft auto-continue (siehe §6) ohne User-Input weiter.

### 3.2 `PROPOSE_PLAN`

Required: `plan` (Markdown), `summary` (One-Liner), `todos` (Liste).

**Erlaubt in:** EXPLORING, PLANNING (Edit-Variante).
**Effekt:**
- TodoList wird atomar persistiert (full replace, kein Merge).
- `process.mode = PLANNING`.
- Plan-Markdown landet als `role=ASSISTANT`-ChatMessage.
- WS-Notifications: `TODOS_UPDATED`, `PLAN_PROPOSED`, ggf.
  `PROCESS_MODE_CHANGED`.
- `awaitingUserInput=true` → status = BLOCKED. **Keine** Auto-Continuation.
  Der User muss antworten.

### 3.3 `START_EXECUTION`

Optional: `notes` — Hinweis aus User-Approval (z.B. „Variante B
gewählt").

**Erlaubt in:** PLANNING.
**Effekt:** `process.mode = EXECUTING`. Tool-Filter relaxiert. Engine
läuft auto-continue weiter — die nächste Iteration arbeitet das erste
PENDING-Todo ab.

### 3.4 `TODO_UPDATE`

Required: `updates` — Liste `{id, status}`. Status: `PENDING |
IN_PROGRESS | COMPLETED`.

**Erlaubt in:** EXECUTING (NORMAL toleriert; sonst abgelehnt).
**Effekt:** Atomic per-Item-Update mit Optimistic-Locking-Retry. Items
nicht in `updates` bleiben unangetastet. WS-Notification:
`TODOS_UPDATED` mit der vollständigen aktualisierten Liste.

**Auto-Promote PLANNING → EXECUTING.** Wenn das LLM nach User-Approval
direkt mit `TODO_UPDATE` startet ohne vorher `START_EXECUTION` zu
emittieren (Gemini macht das gelegentlich — sieht User „ok" + den
Plan in der History und legt einfach los), promote `PlanModeService.
handleTodoUpdate` den Mode implizit auf `EXECUTING`, emittiert das
gleiche `MODE_CHANGED`-Event wie ein expliziter `START_EXECUTION` und
setzt den `MODE:execute`-History-Tag. Ohne das bleibt der Process in
PLANNING hängen — die Web-UI zeigt weiter den Approval-Banner, und
mode-aware Tool-Filter bleiben in der read-only Phase.

### 3.5 Per-Mode-Erlaubnis

`ArthurActionSchema.typesForMode(mode)` (bzw. das analoge
Eddie-Pendant) enthält pro Mode den erlaubten Subset. Der Mode-Gate
in der Engine (`ArthurEngine.handleAction` /
`EddieEngine.handleAction`) prüft das vor dem Dispatch — bei
nicht-erlaubter Action kommt ein Re-Prompt-Hint zurück ans Modell.
Die eigentlichen Action-Handler sitzen im shared
`PlanModeService`; die Engine ruft `dispatch(action, process, ctx)`
am Anfang ihres Action-Loops und delegiert nur dann an ihren eigenen
Switch, wenn `dispatch` `null` zurückgibt (Action war kein Plan-Mode-
Typ).

Das Schema selbst ist **flach** (alle Action-Typen immer im
Engine-`*_action`-Tool sichtbar). Begründung: Schema-Stabilität für
Prompt-Caching. Der Mode-spezifische System-Prompt sagt dem Modell,
welche Subset er gerade verwenden darf.

---

## 4. TodoList-Konvention

Embedded Liste `todos: List<TodoItem>` auf
`ThinkProcessDocument`. Persistiert; überlebt Suspend/Resume.

**TodoItem-Schema:**

```java
record TodoItem(
    String id,                  // stabil über Status-Updates und Edits
    TodoStatus status,          // PENDING | IN_PROGRESS | COMPLETED
    String content,             // Imperativ, z.B. "Token-Storage migrieren"
    @Nullable String activeForm // Verlaufsform für Spinner/UI
) {}
```

**Granularität (Pflichtkonvention):**

- **3 bis 8 Einträge** pro Liste.
- Jeder Eintrag ist eine **logische Phase mit Eigenwert** — typisch 1–3
  Tool-Calls oder eine Sub-Delegation.
- **Nicht** atomare Tool-Calls („doc_read auf X.java" → falsch).
- **Nicht** Über-Generalisierung („Refactoring durchführen" → falsch).

System-Prompt-Block in
`prompts/arthur-prompt-exploring.md`
spezifiziert Beispiele für gute / schlechte Listen.

Beim Bearbeiten eines Todos entscheidet Arthur situativ: selbst Tools
rufen, an Worker delegieren, weiter aufsplitten. Konvention: vor jedem
nicht-trivialen Tool-Call das aktuelle Todo auf `IN_PROGRESS` setzen,
danach auf `COMPLETED` (per `TODO_UPDATE`-Action).

**Hinweis: die TodoList ist eine generische Chat-Checklist, nicht
plan-mode-exklusiv.** Arthur/Eddie setzen sie via `PROPOSE_PLAN`/
`TODO_UPDATE`, Frankie via seine `todo_*`-Tools (§9), und Zaphods
Session-Mode treibt sie engine-seitig als Turn-Fortschritt (ein Item pro
Kopf + Conclusion, voll-Replace pro Schritt, geleert am Turn-Ende —
[zaphod-engine](zaphod-engine.md) §15.3). Die UI rendert die Box, wann
immer die Liste nicht-leer ist.

---

## 5. Tool-Filter (Plan-Mode-Sicherheit)

`ArthurEngine.filterAllowedToolsForMode(baseAllowed, mode, ctx)`
schneidet das Engine-`allowedTools()`-Set auf eine **label-getriebene**
Read-Only-Whitelist zurück, wenn `mode ∈ {EXPLORING, PLANNING}`.

### 5.1 Label-Konvention `read-only`

Tools, die **keinen State mutieren** (kein Schreiben in MongoDB /
Filesystem / Workspace, kein Spawn-Process, kein Inbox-Post, kein
Tool-Loop-Trigger), tragen das Label `"read-only"`:

- **Server-Tools** überschreiben `Tool.labels()` und nehmen
  `"read-only"` in das Set auf — neben anderen Selektor-Labels
  (`"eddie"`, `"kind-data"`, …).
- **Client-pushed Tools** (Foot-`ClientTool`) reichen das Label über
  `ToolSpec.labels` weiter; `ClientToolSource.ClientTool.labels()`
  spiegelt das auf der Brain-Seite, sodass sie für selektor-getriebene
  Filter genauso sichtbar sind wie Server-Beans.

Filter-Algorithmus:

```
readOnly = ⋃ { t.name() | t ∈ toolDispatcher.resolveAll(ctx),
                          "read-only" ∈ t.labels() }
        ∪ READ_ONLY_TOOLS_FALLBACK            // Sicherheitsnetz, s.u.

if mode ∈ {EXPLORING, PLANNING}:
    if baseAllowed leer:                    // unrestrict + Plan-Mode
        return readOnly
    return baseAllowed ∩ readOnly
else:
    return baseAllowed                      // NORMAL / EXECUTING
```

Der Lookup läuft **live** pro per-call-Context — neu registrierte
Tools (z.B. ein Foot, das gerade gerade verbunden hat) werden
sofort berücksichtigt, ohne Brain-Restart.

### 5.2 Was `read-only` bedeutet

Aktuell mit Label getaggt (Stand: erstes Plan-Mode-Release):

| Familie | Tools |
|---|---|
| Discovery / Identity | `current_time`, `whoami`, `tool_list`, `tool_description` |
| Web | `web_search`, `web_fetch` |
| Documents (read) | `doc_read`, `doc_list`, `doc_find`, `foreign_project_list`, `foreign_doc_list`, `foreign_doc_search`, `foreign_doc_read` |
| Scratchpad (read) | `scratchpad_get`, `scratchpad_list` |
| Catalog | `project_list`, `project_current`, `recipe_list`, `recipe_describe`, `manual_list`, `manual_read` |
| Data (read) | `data_get` |
| Knowledge-Graph (read) | `relations_find` |
| Process / Status (read) | `process_list`, `process_status` |
| RAG / Kit / Exec (status) | `rag_list`, `kit_status`, `exec_status` |
| Foot Workspace (read) | `client_file_read`, `client_file_list`, `client_exec_status` |

**Bewusst ohne Label:** alles was schreibt, spawnt, inboxiert,
deleget oder Code ausführt — `doc_write`, `process_spawn*`,
`process_steer`, `process_stop/pause/resume`, `inbox_post`,
`scratchpad_set/delete`, `data_set`, `relations_add`, `rag_create`,
`rag_add_*`, `kit_install/apply/export`, `runner_exec_run`/`runner_exec_kill`, `respond`,
`client_file_edit/write`, `client_exec_run/kill`, `client_javascript`,
`runner_root_create`, `runner_root_delete`.

`respond` ist bewusst gesperrt — der Sinn von Plan-Mode ist
Erkundung-vor-Ausführung, kein Final-Answer im Erkundungs-Mode.

### 5.3 Fallback-Liste

`ArthurEngine.READ_ONLY_TOOLS_FALLBACK` ist ein hartkodiertes
Sicherheitsnetz mit denselben Tool-Namen wie §5.2. Solange einzelne
Read-Tools noch nicht mit `read-only` getaggt sind (z.B. neu
hinzugekommen, Tagging-Migration unvollständig), greift die Liste.
Sobald alle relevanten Tools getaggt sind, kann sie bereinigt werden
— der Filter funktioniert dann rein label-getrieben.

### 5.4 Recipe-Override

Properties `readOnlyToolsAdd` / `readOnlyToolsRemove` auf
`arthur.yaml`
modifizieren das Set pro Recipe. Use-Case: ein „Code-Review"-Recipe
darf `relations_add` während der Erkundung nutzen (per
`readOnlyToolsAdd`), oder eine besonders defensive Pipeline kann
`web_fetch` rausnehmen (per `readOnlyToolsRemove`).

### 5.5 Wirkungsweise

Filter wirkt **physisch im Action-Schema**: das Modell sieht das
gesperrte Tool gar nicht im Tool-Manifest seines LLM-Calls und kann
es weder per Action-Schema noch per Free-Form-Tool-Call aufrufen.
Vorteil gegenüber Permission-Layer-Denial: keine Re-Prompt-Loops, kein
„Modell probiert es nochmal mit anderem Wording".

---

## 6. Auto-Continuation nach Mode-Wechsel

Mode-Übergänge wie `START_PLAN` und `START_EXECUTION` setzen
`awaitingUserInput=false` — d.h. die Engine wartet **nicht** auf User.
Aber sie braucht trotzdem einen Folge-Turn, um den neuen Mode-Prompt
anzuwenden.

`ArthurEngine.runTurn` und `EddieEngine.runTurn` lösen das mit einem
**Continuation-Budget**: nach einem Mode-Wechsel wird ein weiterer
Turn mit empty inbox getriggert, sofern der Process nach dem aktuellen
Turn auf Status `IDLE` steht (nicht `BLOCKED`). Budget: max 8
Continuation-Turns pro runTurn-Aufruf — die natürliche Progression
NORMAL → EXPLORING → PLANNING → EXECUTING braucht 3, der Rest puffert
schritt-weise TODO_UPDATE-Folgen während EXECUTING.

`PROPOSE_PLAN` setzt `awaitingUserInput=true` → Status `BLOCKED` →
**keine** Continuation. Der User muss antworten, dann läuft die
Engine über die normale Pending-Pipeline weiter.

**Silent-Turn-Guard.** Zusätzlich zum Continuation-Budget gibt es einen
schärferen Circuit-Breaker: drei Silent-Turns in Folge (kein
ASSISTANT-Chat, keine Tool-Calls) → Process auf BLOCKED, User
übernimmt. Stoppt LLM-Stuck-Loops bevor das volle Budget verbraucht
ist (Gemini liefert manchmal STOP mit empty content, was sonst still
weiterlaufen würde — siehe §14a).

**Continuing-Actions (in-loop apply).** Manche Plan-Mode-Actions
enden die LLM-Turn nicht ab, sondern werden direkt im Action-Loop
angewendet und ihr Ergebnis als Tool-Result-Message in die laufende
Conversation eingespielt — das Modell sieht die neue Lage sofort und
kann im selben Turn weitermachen. Ohne in-loop apply bekommt das
Modell eine LLM-Amnesie: der nächste Turn rebuildet den Prompt aus
der Chat-History, sieht keine Spur der eben emittierten Action und
emittiert sie idempotent erneut.

| Engine | Continuing-Actions | Begründung |
|---|---|---|
| Arthur | `TODO_UPDATE` | START_PLAN / START_EXECUTION bleiben terminal, weil Arthurs Recipe mode-aware Tool-Sets hat (EXPLORING/PLANNING strippen `@write`/`@executive`). Ein in-loop Mode-Wechsel würde das LLM auf dem alten Tool-Manifest sitzen lassen — der Outer-Continuation rebuildet die nächste Turn mit dem korrekten Mode-Tool-Set. |
| Eddie | `START_PLAN`, `START_EXECUTION`, `TODO_UPDATE` | Eddies Recipe definiert nur den NORMAL-Mode-Block (Tool-Set ändert sich nicht beim Mode-Wechsel) — in-loop Mode-Transitionen sind sicher und ersparen einen Continuation-Round-Trip. Beobachteter Effekt: Eddie startet nach `START_EXECUTION` direkt mit der ersten TODO_UPDATE + dem ersten Tool-Call im selben Turn. |

In-loop apply ist implementiert via `StructuredActionEngine.
applyContinuingAction(...)` + `isTerminalAction(...)`. Subklassen
deklarieren ihre Continuing-Set über `CONTINUING_ACTIONS` und
liefern ein Feedback-String (typisch: gerenderte TodoList +
„nächster Schritt"-Hinweis) zurück; dieses Feedback landet als
Tool-Result-Message im LLM-Kontext.

---

## 7. System-Prompts pro Mode

Drei separate Prompt-Dokumente in
`vance-brain/src/main/resources/vance-defaults/prompts/`:

| Datei | Mode | Inhalt |
|---|---|---|
| `arthur-prompt.md` | NORMAL, EXECUTING | Standard-Arthur + Trigger-Block für `START_PLAN` + `TODO_UPDATE`-Doku |
| `arthur-prompt-exploring.md` | EXPLORING | „Du bist read-only. 0–3 Read-Tools, dann `PROPOSE_PLAN`." |
| `arthur-prompt-planning.md` | PLANNING | „User hat geantwortet. Interpretiere als Approval/Edit/Reject." |

`EnginePromptResolver.resolveForMode(process, basePath, mode,
javaFallback)` wählt anhand des aktuellen Modes; Cascade (project →
`_tenant` → classpath) bleibt unverändert. Tier-/Modell-Varianten
leben innerhalb des Templates (Pebble), nicht in Suffix-Files —
siehe `recipes.md` §5.

Trigger-Block in `arthur-prompt.md` listet 5 GOOD-Kategorien
(Architektur-Eingriff, Multi-Modul, Verhaltens-Änderung, unklare
Anforderung, Worker-Pipeline) und 5 BAD-Kategorien
(Recherche/Lookup, klare Delegation, trivialer Fix, spezifische
Anweisung, „Lass uns weitermachen"). Default-Faustregel: „Im Zweifel
plane."

### 7.1 Dynamischer TodoList-Block

Zusätzlich zu den statischen Mode-Prompts bauen Arthur und Eddie pro
Turn ein **dynamisches** Plan-State-System-Message:

- **Mode-Header:** `## Current TodoList (mode=<X>)`.
- **TodoList:** alle Items mit Status-Marker (`[ ]` PENDING, `[~]`
  IN_PROGRESS, `[✓]` COMPLETED) und ID.
- **Guidance:** „nimm den ersten nicht-COMPLETED, setze auf
  IN_PROGRESS, mach die Arbeit, dann COMPLETED" + harte Regeln
  („NEVER downgrade", „NEVER re-emit START_EXECUTION").
- **Empty-Todos-Fallback (Eddie):** wenn der Process in EXPLORING /
  PLANNING ohne Todos ist (frisch nach START_PLAN bzw. nach
  PROPOSE_PLAN bevor Todos persistiert sind), liefert der Renderer
  mode-spezifische Single-Liner-Anweisungen statt einer leeren
  TodoList. Verhindert das beobachtete LLM-Idempotency-Loop, in dem
  das Modell dieselbe Mode-Transition immer wieder emittiert weil es
  keinen In-Prompt-Hinweis darauf hat, dass es **gerade** schon im
  Ziel-Mode sitzt.

Build-Sites: `ArthurEngine.buildTodoListBlock` und
`EddieEngine.buildTodoListBlock`. Inhaltlich nahe-identisch; die
empfohlenen Tool-Familien unterscheiden sich (Arthur:
`client_file_*` / `exec_*`; Eddie: `web_search` / `doc_write`
/ `DELEGATE_PROJECT`).

### 7.2 Progress-Chat-Hits pro COMPLETED

Sichtbares Plan-Progress für den User: nach jedem `TODO_UPDATE`, das
ein Item auf `COMPLETED` flippt, postet die Engine eine einzeilige
ASSISTANT-Message „`✓ <step-content>`" in den Chat. Hängt zwischen
den stummen TODO_UPDATE-Actions und dem finalen `ANSWER` und
schließt das UX-Gap, das vorher eine 2+-Minuten-Plan-Execution
optisch ununterscheidbar von „hängt" machte.

Implementiert in der Engine-spezifischen `applyContinuingAction`-
Override über `appendProgressChatForCompletions(...)` —
diff-basiert gegen die Pre-Update-Todos, damit re-emittierte
TODO_UPDATEs auf bereits-COMPLETED-Items keinen Spam erzeugen.

---

## 8. WS-Notifications an Foot

Drei neue Message-Typen in `vance-api/ws/MessageType`:

| Typ | Payload | Trigger |
|---|---|---|
| `process-mode-changed` | `ProcessModeChangedNotification` (oldMode, newMode) | Jede Mode-Transition |
| `todos-updated` | `TodosUpdatedNotification` (volle Liste) | `PROPOSE_PLAN`, `TODO_UPDATE` |
| `plan-proposed` | `PlanProposedNotification` (summary, planVersion) | `PROPOSE_PLAN` |

`PlanModeEventEmitter` ist die zentrale Emit-Path; Foot-Handler
rendern jeweils einen kompakten Status-Block in der Scrollback. TUI-
Polish (persistenter Status-Block oberhalb des Prompts via
`LineReader.printAbove()`, Mode-Indikator im Prompt selbst) ist
Folgeschritt.

---

## 9. Recipe-Properties

Neu in `arthur.yaml`:

```yaml
engine: arthur
params:
  planMode: auto              # auto | required | disabled (default auto)
  planOutputViaInbox: false   # bei true: Plan in Inbox, nicht Chat (Edge-Case)
  readOnlyToolsAdd: []        # zusätzlich erlaubt in EXPLORING/PLANNING
  readOnlyToolsRemove: []     # aus dem Default entfernt
```

**`planMode`-Werte:**

- `auto` (Default) — Arthur entscheidet pro Anfrage über die
  Trigger-Logik im System-Prompt.
- `required` — Arthur muss für jede nicht-konversationelle Anfrage
  erst `START_PLAN` wählen. Sinnvoll für Production-Pipelines mit
  hohem Risiko.
- `disabled` — `START_PLAN` wird im Action-Handler abgelehnt mit
  Re-Prompt-Hint. Plan-Mode ist effektiv aus.

**Roll-back:** globale Setting `vance.engine.planMode.globalDefault:
disabled` (default `auto`) deaktiviert Plan-Mode tenant-weit ohne
Recipe-Edits, falls Production-Probleme auftreten.

---

## 10. User-Approval-Pfad

Plan-Approval läuft **chat-getrieben**, nicht über Inbox-Items:

1. Arthur emittiert `PROPOSE_PLAN` mit `plan` + `todos`.
2. Plan-Markdown wird als normaler Assistant-ChatMessage gerendert.
   Foot zeigt zusätzlich den `═══ Plan ═══`-Banner via
   `plan-proposed`-Notification.
3. User antwortet im Chat:
   - **„ok" / „mach so" / „klingt gut"** → Arthur emittiert
     `START_EXECUTION`.
   - **„nicht X, dafür Y"** → Arthur emittiert `PROPOSE_PLAN` mit
     überarbeiteten Plan + Todos. Alte Plan-Message bleibt in
     Chat-History (Audit), neue wird angehängt. TodoList wird
     ersetzt.
   - **„nein, anders überlegen"** → Arthur emittiert `START_PLAN`,
     wechselt zurück in EXPLORING.

Die Erkennung ist Aufgabe des LLM (gesteuert durch
`arthur-prompt-planning.md`). Bei Mehrdeutigkeit emittiert Arthur
`ANSWER` mit kurzer Rückfrage, kein erratisches Auto-Routing.

**Engine-Parameter `planOutputViaInbox: true`** ist ein optionaler
Override für Cases, wo der Plan-Adressat ein anderer ist als der
Chat-User. Edge-Case, nicht Default.

---

## 11. Plan-Drift während Execution

Wenn Arthur in EXECUTING einen Tool-Call braucht, der nicht im
ursprünglichen Plan steht:

- **Klein** (zusätzliches Lesen, Hilfs-Tool): direkt machen.
- **Mittel** (TodoList-Erweiterung um 1–2 Einträge): `TODO_UPDATE`
  mit dem neuen Eintrag, kurzer `ANSWER` als User-Hinweis.
- **Groß** (Plan-Architektur ändert sich): `START_PLAN` erneut, neue
  Erkundung + `PROPOSE_PLAN`.

Reine Konvention im System-Prompt (`arthur-prompt.md`,
EXECUTING-Block). Keine technische Erzwingung — Audit über die
emittierten Actions im Trace-Log.

---

## 12. Schnittstelle zu Eddie

Wenn Eddie als Voice-Hub vor Arthur hängt (Cross-Project-Delegation):

- Arthur emittiert `PROPOSE_PLAN` als normale ChatMessage des
  delegierten Worker-Process.
- `ParentNotificationListener` (siehe
  [eddie-engine](eddie-engine.md)) leitet das als ProcessEvent an
  Eddies Pending-Queue.
- Eddies Output-Routing (siehe `eddie-engine.md` §6) entscheidet, ob
  der Plan 1:1 durchgeleitet oder in die Inbox umgeleitet wird.
- User-Antwort an Eddie wird via `STEER_PROJECT(arthur, "...")`
  zurück an Arthur geroutet. Arthur empfängt als regulären
  `process_steer`, erkennt Approval/Edit/Reject im
  PLANNING-Mode-Prompt.

**Kein Sonderpfad in Arthur nötig.** Plan-Mode-Mechanik ist
Eddie-agnostisch.

---

## 13. Mode + Status — orthogonale Felder

| | mode | status |
|---|---|---|
| Was beschreibt es? | Welche Art von Arbeit | Wo die Lane gerade steht |
| Werte | NORMAL / EXPLORING / PLANNING / EXECUTING | INIT / RUNNING / IDLE / BLOCKED / PAUSED / SUSPENDED / CLOSED |
| Wer ändert? | `START_PLAN` / `PROPOSE_PLAN` / `START_EXECUTION` / Engine-Reset auf NORMAL | Engine-internal nach jedem Turn |
| Persistiert | ja | ja |
| In WS-Notification | `process-mode-changed` | `process-progress` (status-tag) |

Eine PROPOSE_PLAN-Action setzt z.B. mode=PLANNING **und** löst
status=BLOCKED aus (über `awaitingUserInput=true`). Beide Felder
evolvieren in ihren eigenen Lifecycles.

---

## 14. Telemetrie

Plan-Mode-Telemetrie ist Teil des bestehenden `llm_traces`-Logs (siehe
[llm-resource-management](llm-resource-management.md) §7). Aus den
emittierten Action-Typen lässt sich rekonstruieren:

- Wie oft wurde Plan-Mode autonom getriggert?
- Wie viele Plan-Edits pro Approval-Phase?
- Wie viele Reject-Loops bevor User akzeptiert?
- Durchschnittliche TodoList-Größe.

Aggregation in einem Insights-Dashboard (siehe
multi-user-collaboration) ist
Folgeschritt. Datengrundlage steht.

---

## 14a. Pacemaker — per-Modell-Action-Loop-Corrections

Plan-Execution treibt das LLM durch lange Tool-Call-Sequenzen
(Marvin/Eddie-Pläne können leicht 10+ Tool-Invocations pro Plan
ansammeln). Bei Gemini 2.5 Pro tritt nach solchen Sequenzen
gelegentlich ein **empty STOP** auf: das Modell stoppt mit
`finishReason=STOP`, ohne Free-Text, ohne Tool-Call. Der Action-Loop
behandelt das als „free text without action call" und re-promptet
mit `noActionCorrection()`. Bei 2 Default-Korrekturen reicht das oft
nicht — das Modell antwortet 2× hintereinander leer und der
Action-Loop fällt auf Free-Text-Diagnose zurück.

**Pacemaker-Pattern.** `ai-models.yaml` trägt pro Modell-Eintrag
einen optionalen `actionLoopCorrections: <int>`-Wert; default 2,
parsed via `ModelCatalog.buildInfo` in `ModelInfo.
actionLoopCorrections()`. `StructuredActionEngine.
runStructuredActionLoop` nimmt das als Parameter; Engines geben den
per-Modell-Wert beim Aufruf mit (`modelInfo.actionLoopCorrections()`).
Action-Loop nutzt diesen Wert statt der globalen Konstante
`MAX_ACTION_CORRECTIONS` für die „free text"- und „invalid action"-
Korrekturen.

**Gesetzte Werte (heute):**

| Modell | actionLoopCorrections | Begründung |
|---|---|---|
| Default global | 2 | konservativ, kostet im Schnitt keinen Extra-Turn |
| `gemini:gemini-2.5-pro` | 4 | empty-STOP nach langen Tool-Ketten beobachtet — 4 Korrekturen lassen das Modell zuverlässig zurück in den Action-Loop finden |

Tenants können den Wert per Document-Override im `_tenant`-Project
oder pro Projekt anheben (selbe Cascade wie alle ai-models.yaml-
Felder).

**Graceful Fallback.** Wenn auch nach `actionLoopCorrections`-vielen
Versuchen kein Tool-Call kommt UND das LLM gar nichts geliefert hat
(`bestFreeText` leer), darf die Engine die User-Antwort nicht durch
einen internen Diagnose-String („internal: action loop produced no
usable output") ersetzen. Stattdessen:

1. **LLM hat Free-Text geliefert** → diesen Text als ANSWER posten.
2. **EXECUTING + alle Todos COMPLETED** → automatischen Plan-
   Completion-Summary aus der TodoList synthetisieren („Plan
   abgeschlossen — alle Schritte erledigt: …").
3. **Sonst** → freundlicher Placeholder („`_Mir ist gerade die Spur
   verloren gegangen — sag mir kurz wo es weitergehen soll._`"); die
   technische Diagnose wandert in eine WARN-Log-Zeile mit
   `loopResult.fallbackReason()` als Trace.

Heute in `EddieEngine.runTurnFor` umgesetzt; analoge Behandlung in
Arthur ist Phase 1 (siehe §17 Implementierungs-Pfad).

---

## 15. Topic-Recompaction-Hook am Plan-Completion

Wenn das letzte Todo eines Plans auf `COMPLETED` flippt und vor dem
`MODE:plan`-Marker substanzielle pre-plan-History lag (≥ 2 USER-Turns),
postet `PlanModeService.maybeOfferRecompaction(process)` automatisch
ein **Recompaction-Offer-Inbox-Item** (`type=APPROVAL`, Tag
`RECOMPACTION_OFFER`) an den User:

> „Plan abgeschlossen — Topic in Memory rollen?"

User-Antwort:

- **Accept** (`outcome=DECIDED, value={"approved": true}`) →
  `RecompactionOfferAnsweredListener` ruft
  `MemoryCompactionService.compactRange(process, planStart, now,
  topicLabel)`. Die plan-range (vom `MODE:plan`-Marker bis jetzt)
  wird zu einem `ARCHIVED_CHAT`-Memory zusammengefasst, die
  Original-Chat-Messages bekommen `archivedInMemoryId` gesetzt
  (fallen aus `activeHistory()` raus, bleiben audit-lesbar in
  `history()`), und ein SYSTEM-Marker mit Tag
  `RECOMPACTION:<topicLabel>` wird am Range-Ende eingefügt.
- **Reject** / **anderer Outcome** → kein-op.

**Warum hier:** Plan-Mode-Strecken sind natürliche Sub-Topics —
isolierte Erkundungen mit klarem Anfang (`MODE:plan`) und Ende
(letztes `PLAN_STEP_DONE`). Das Inbox-Offer-Pattern (statt
LLM-Tool-Call) ist robuster — die LLM würde den Trigger sonst
unzuverlässig setzen ("ist ein Problem" — siehe
`planning/archive/topic-recompaction.md` §11).

**Schwelle:** `MIN_PRE_PLAN_USER_TURNS = 2` (hartkodiert in
`PlanModeService`). Bei weniger USER-Turns vor dem Plan-Start war
der Plan *die* Konversation — Recompaction würde sie leeren.

**Was Plan-Mode-Engines nicht tun müssen:** nichts. Der Hook ist
strukturell (im `handleTodoUpdate`-Pfad nach erfolgreichem
Status-Update), kein Tool-Call. Eddie und Arthur kriegen die
Funktionalität durch reine Nutzung des shared Service.

Details: `planning/archive/topic-recompaction.md`,
[memory-knowledge-management](memory-knowledge-management.md).

---

## 16. Was Plan-Mode in v1 nicht macht

- **Keine Foot-TUI-Integration** (persistenter Status-Block oberhalb
  des Prompts, Mode-Indikator im Prompt-String). v1 rendert
  Plan-Banner und TodoList als Scrollback-Lines. Polish ist
  Folgeschritt.
- **Kein Plan-Versionierungs-UI.** `planVersion` in
  `PlanProposedNotification` zählt mit (1, 2, 3, …), aber alte
  Plan-ChatMessages bleiben sichtbar — der User kann selbst
  vergleichen.
- **Kein Approval-Routing über Inbox** als Default. Optional via
  `planOutputViaInbox: true`.
- **Kein automatischer Mode-Reset** auf NORMAL nach EXECUTING-
  Abschluss. Arthur emittiert beim Plan-Abschluss eine `ANSWER` und
  bleibt logisch in NORMAL für die nächste User-Anfrage; ein expliziter
  Mode-Reset kommt mit dem nächsten Turn.

---

## 17. Implementierungs-Pfad

| Schicht | Wo | Spec-Referenz |
|---|---|---|
| `ProcessMode`-Enum, `TodoItem`, `TodoStatus` | `vance-api/thinkprocess/` | §2, §4 |
| Embedded Felder `mode` + `todos`, atomare Service-Methoden | `vance-shared/thinkprocess/` | §2, §4 |
| `ThinkEngine.filterAllowedToolsForMode(base, mode, ctx)` | `vance-brain/thinkengine/` | §5 |
| **`PlanModeActionSchema` + `PlanModeService`** (shared dispatcher + 4 Action-Handler) | `vance-brain/thinkengine/plan/` | §3 |
| `READ_ONLY_TOOLS_FALLBACK`, label-getriebener Filter | `vance-brain/arthur/` | §3, §5 |
| `ArthurActionSchema` unioned die Plan-Mode-Typen, plus `typesForMode()` | `vance-brain/arthur/` | §3 |
| `EddieActionSchema` unioned die Plan-Mode-Typen | `vance-brain/eddie/` | §3 |
| `Tool.labels()` mit `"read-only"` getaggt — 25 Server-Read-Tools | `vance-brain/tools/**/` | §5 |
| `ToolSpec.labels` + `ClientToolSource.ClientTool.labels()` (Wire-Durchreichung) | `vance-api/tools/`, `vance-brain/tools/client/` | §5 |
| `ClientTool.labels()` (Foot-Default + `toSpec()`) — 3 Read-Tools getaggt | `vance-foot/tools/` | §5 |
| `EnginePromptResolver.resolveForMode` + 2 neue Prompts | `vance-brain/thinkengine/`, `vance-defaults/prompts/` | §7 |
| Auto-Continuation in `runTurn` (Budget 4, Status-Gate) | `vance-brain/arthur/` | §6 |
| `PlanModeEventEmitter` + 3 Notification-DTOs | `vance-brain/arthur/`, `vance-api/thinkprocess/` | §8 |
| `ProcessModeChangedHandler`, `TodosUpdatedHandler`, `PlanProposedHandler` | `vance-foot/connection/handlers/` | §8 |
| **`maybeOfferRecompaction`-Hook in `handleTodoUpdate`** | `vance-brain/thinkengine/plan/` | §15 |
| **`RecompactionTags`** (Konstanten für Inbox-Offer-Tag + Payload-Keys) | `vance-brain/memory/` | §15 |
| **`RecompactionOfferAnsweredListener`** + Filter im `InboxAnsweredListener` | `vance-brain/memory/`, `vance-brain/inbox/` | §15 |
| **`MemoryCompactionService.compactRange`** + `ChatMessageService.findActiveInRange` | `vance-brain/memory/`, `vance-shared/chat/` | §15 |
| **Eddie self-continuation + silent-turn-guard in `runTurn`** (Budget 8) | `vance-brain/eddie/` | §6 |
| **`EddieEngine.buildTodoListBlock`** (mirror Arthur, plus empty-todo mode hints) | `vance-brain/eddie/` | §7.1 |
| **Continuing-Actions in Eddie** (`CONTINUING_ACTIONS = {START_PLAN, START_EXECUTION, TODO_UPDATE}`, `applyContinuingAction` override) | `vance-brain/eddie/` | §6 (Tabelle) |
| **Auto-Promote PLANNING → EXECUTING im `handleTodoUpdate`** | `vance-brain/thinkengine/plan/PlanModeService` | §3.4 |
| **Progress-Chat-Append (`appendProgressChatForCompletions`) in Eddie**, **Arthur** Phase 1 (todo) | `vance-brain/eddie/`, `vance-brain/arthur/` | §7.2 |
| **`ModelInfo.actionLoopCorrections`** + Parser in `ModelCatalog.buildInfo` | `vance-brain/ai/` | §14a |
| **`StructuredActionEngine.runStructuredActionLoop(...)` mit `maxCorrections`-Parameter** | `vance-brain/thinkengine/action/` | §14a |
| **`actionLoopCorrections`-Override für gemini-2.5-pro** | `vance-defaults/ai-models.yaml` | §14a |
| **Graceful action-loop fallback** (Free-Text → use, all-COMPLETED → synthesise, sonst → friendly placeholder) in Eddie, **Arthur** Phase 1 (todo) | `vance-brain/eddie/`, `vance-brain/arthur/` | §14a |
| **`ASK_USER.options` + Picker-Renderer + Gate-Lockerung** in Eddie, **Arthur** Phase 1 (todo) | `vance-brain/eddie/`, `vance-brain/arthur/` | [eddie-engine.md §5.6](eddie-engine.md), [§5.8](eddie-engine.md) |
| **`relayableActionParams` auf `ProcessEvent`** + Worker-Filler + Eddie-RELAY-Reader (Phase 2, todo) | `vance-shared/enginemessage/`, `vance-brain/arthur/`, `vance-brain/eddie/` | [eddie-engine.md §5.8](eddie-engine.md) |
| **Web-UI Picker-Buttons** (Phase 3, todo) | `client_web/packages/vance-face/src/chat/` | [eddie-engine.md §11 Offene Punkte](eddie-engine.md) |

---

## 18. Referenz

- **End-to-End-Test:**
  `qa/ai-test/.../ArthurPlanModeAutoTriggerTest` (LLM-getrieben,
  provider-agnostisch).
- **Deterministische Tests:**
  `vance-brain/.../arthur/ArthurReadOnlyToolFilterTest`,
  `ArthurActionSchemaTest`,
  `vance-shared/.../thinkprocess/ThinkProcessServiceTest` (Plan-Mode-
  Sektion).
