# Eddie Plan-Mode + Worker-Plan-Forwarding

> Entwurf für eine spätere Implementierung. Erweiterung von
> `specification/public/plan-mode.md` (heute Arthur-only) auf Eddie, plus
> Eddie-spezifischer Mechanismus zum **Mirroring und Fusionieren** von
> Worker-Plänen Richtung User-Client.
>
> Geteilte Datenstruktur `WorkerLinkSnapshot` mit
> `planning/archive/eddie-moderator-erweiterung.md` (Triage-Pfad).
>
> **2026-05-11 Update — Architekturwechsel.** Statt Eddie ihre **eigene
> Kopie** der Plan-Action-Handler zu geben (so der Original-Entwurf
> in §1 unten), wandert Plan-Mode in eine **shared Schicht** —
> `PlanModeActionSchema` + `PlanModeService` in `vance-brain.thinkengine.plan`
> (siehe `planning/archive/plan-mode-shared.md`). Eddie konsumiert diesen
> Service über dasselbe Dispatch-Pattern wie Arthur. Das, was §1 als
> „Eddie-spezifisches Action-Vokabular" beschreibt, reduziert sich
> auf **Persona-Prompts + Tool-Filter-Recipe** — die strukturellen
> Action-Handler sind nicht mehr Eddie-Code.
>
> §2 (Worker-Plan-Mirror + Fusion zum User-Client) ist orthogonal zur
> Extraktion und bleibt inhaltlich unverändert. Teile davon
> (`EddiePlanFrameHandler`, `PlanFusionService`) existieren schon im
> Code.

## Voraussetzung (neu, vor §1)

`planning/archive/plan-mode-shared.md` muss umgesetzt sein. Erst dann hängt
sich Eddie an die geteilte Schicht. Reihenfolge der drei Strecken:

```
plan-mode-shared (Refactor, kein Funktionsgewinn)
    ↓
eddie-plan-mode  (dieses Doc — Eddie konsumiert Shared Layer)
    ↓
topic-recompaction (Hook in PlanModeService — automatisch in Eddie + Arthur)
```

## Problem

Zwei Aspekte:

1. **Eddie hat heute keinen Plan-Mode.** `plan-mode.md` §1 schließt
   das explizit aus („Plan-Mode ist Arthur-spezifisch — Ford, Marvin,
   Eddie, Vogon kennen ihn nicht"). Mit Eddies erweitertem Tool-Set
   im User-Projekt (`eddie-engine.md` §4 — Web, Workspace, Exec,
   Client-Files) macht ein Approval-Gate vor schreibenden Aktionen
   („Soll ich dieses Script auf deinem Rechner ausführen?") aber Sinn.

2. **Eddie sieht Worker-Pläne nicht im User-Client.** Arthur emittiert
   heute `todos-updated`, `plan-proposed`, `process-mode-changed` an
   seine eigene Session — die geht aber nicht an den User-Client, weil
   der mit Eddies Hub-Session verbunden ist. Eddie hat den Plan zwar
   abrufbar (über die Working-WS), reicht ihn aber nicht weiter.
   Konsequenz: User sieht keine Pläne von Workers, die Eddie für ihn
   spawnt.

## Lösung in zwei Bausteinen

### 1. Eddie-eigener Plan-Mode (Erweiterung von plan-mode.md)

> **2026-05-11 Reframe.** Original-Entwurf nahm an, Eddie bekommt eine
> eigene Kopie der Action-Handler. Mit `planning/archive/plan-mode-shared.md`
> verschiebt sich das: die strukturellen Handler kommen aus dem
> Shared-Layer; Eddie-spez bleibt nur Prompts + Tool-Set + Dispatch-
> Verkabelung. Der Aufwand sinkt von „Plan-Mode in Eddie nachbauen"
> auf „Eddie auf Shared-Service aufschalten".

Mechanik wie Arthurs — physisch dieselbe Logik durch `PlanModeService`.
Eddie-spezifisch bleibt nur:

**Was wiederverwendet wird (steht schon, siehe `plan-mode.md` + Shared-Layer):**

- `ProcessMode`-Enum (`NORMAL | EXPLORING | PLANNING | EXECUTING`) —
  generisch.
- `TodoItem` / `TodoStatus` auf `ThinkProcessDocument.todos` — generisch.
- `ThinkProcessService.updateMode/setTodos/updateTodoStatus`-Atomics —
  generisch.
- WS-Notifications `process-mode-changed`, `todos-updated`,
  `plan-proposed` über `PlanModeEventEmitter` — generisch.
- **Action-Handler `handleStartPlan` / `handleProposePlan` /
  `handleStartExecution` / `handleTodoUpdate` — sitzen in
  `PlanModeService` (shared, NEU nach `plan-mode-shared.md`).** Eddie
  ruft den Service genauso wie Arthur.
- **Action-Konstanten `TYPE_START_PLAN` etc. — kommen aus
  `PlanModeActionSchema` (shared).** Eddie's `EddieActionSchema`
  referenziert sie direkt, kein Re-Define.

**Was Eddie-spezifisch dazu kommt:**

- **Dispatch-Verkabelung** in `EddieEngine.handleAction(...)`: vor dem
  eigenen Switch zuerst `planModeService.dispatch(action, process, ctx)`
  rufen — wenn nicht null, das Ergebnis zurückgeben. Wenn null →
  Eddie-eigene Actions (RELAY, DELEGATE_PROJECT, …) durchschalten.
  ~10 Zeilen Code.
- `EddieActionSchema` um die Plan-Mode-Action-Typen erweitern (Aufnahme
  in `ALL_TYPES`/`NORMAL_MODE_TYPES` etc.) — Strings kommen aus
  `PlanModeActionSchema`, kein eigenes Vokabular.
- `eddie-prompt-exploring.md`, `eddie-prompt-planning.md`: separate
  System-Prompts pro Mode, mit Eddie-Persona und Trigger-Beispielen.
  Eddie hat einen anderen Anwendungsbereich als Arthur (Hub-Orchestrator
  vs. Worker-Spawner) → eigene Prompt-Varianten.
- **Recipe-Update für Eddie**: per Mode `allowedToolsRemove`-Filter
  schließt Write/Side-Effect-Tools in EXPLORING/PLANNING aus. Tabellen
  unten.

**Was im Original-Entwurf gestrichen ist:**

- `Eddie.READ_ONLY_TOOLS_FALLBACK` als Java-Konstante — nicht nötig,
  das Recipe-Label-System (`allowedToolsRemove: ["@write", ...]`)
  trägt das schon engine-agnostisch (gleicher Mechanismus, den Arthur
  nutzt — `arthur.yaml` §modes.EXPLORING). Eddie's `eddie.yaml` bekommt
  einfach denselben Block.

**Read-only-Tool-Set für Eddie** (aktiv in EXPLORING und PLANNING):

| Sphäre | read-only Tools |
|---|---|
| Hub | `project_list/open`, `process_list/status`, `recipe_list/describe` |
| User-Projekt (Mongo) | `doc_read/list/find`, `scratchpad_get/list`, `data_get`, `relations_find` |
| Web | `web_search`, `web_fetch` |
| Client | `client_file_read/list`, `client_exec_status` |
| Lokaler Workspace | `exec_status` |

**Bewusst gesperrt im EXPLORING/PLANNING:**

- `project_create/archive`, `process_create/command/observe`,
  `inbox_forward_to_user`, `peer_notify` (organizational write)
- `doc_create_text`, `scratchpad_set/delete`, `data_set`,
  `relations_add` (User-Projekt write)
- `client_file_edit/write`, `client_exec_run/kill`, `client_javascript`
  (Client write)
- `exec_run/kill` (lokaler Workspace write)

**Tagging-Aufgabe:** Tools dieser Sphären müssen mit `"read-only"`
markiert sein, sofern noch nicht. Plan-Mode-Filter liest das Label
generisch, kein Eddie-Sonderpfad nötig.

**Trigger-Heuristik (im System-Prompt `eddie-prompt.md`):** Plan-Mode
für Eddie ergibt Sinn bei:

- Mehreren parallelen Workspace-Operationen („richte mir Python-Env ein,
  installiere die 3 Pakete, schreibe das Script") — Approval-Gate vor
  `exec_run`/`client_exec_run`.
- Cross-Sphäre-Tasks („recherchiere X, leg eine Doc dazu an, mail mir
  einen Auszug") — User sieht den Plan vorab.
- Multi-Worker-Pipelines („spawn Arthur in projA und Marvin in projB,
  warte auf beide, fass zusammen") — Fusion mit gespawnten Workern
  schon strukturiert vorbereiten.

**Triviale Anfragen** („was ist die Hauptstadt von …", „was hast du
gestern für mich gemacht") laufen weiter im NORMAL-Mode — kein Plan.

### 2. Worker-Plan-Mirror + Fusion zum User-Client

#### 2.1 `WorkerLinkSnapshot` (geteilte Datenstruktur)

Embedded Liste auf Eddies `ThinkProcessDocument`. Hält pro **Worker-
Process** alles, was Eddie für Hub-Funktion + Plan-Forwarding +
Working-Memory braucht.

```java
class WorkerLinkSnapshot {
    // === Identität + Connection ===
    String workerProcessId;
    String workerProcessName;       // z.B. "arthur" / "ford" / "marvin"
    String workerProjectName;       // für ID-Prefix beim Fusion-Render
    String workerSessionId;         // für Reconnect zur Working-WS
    String workerPodAddress;        // ipv4:port (Worker-Project-Home)
    ChannelMode channelMode;        // verbatim|milestones|summary|inbox
    Instant lastSeen;

    // === Plan-Mirror (Doc 3 — dieses Doc) ===
    @Nullable ProcessMode workerMode;
    @Nullable List<TodoItem> workerTodos;
    int planVersion;                // letzte gesehene Version aus plan-proposed

    // === Working-Memory (Doc 2 — eddie-moderator-erweiterung.md) ===
    @Nullable String triageSummary;
    @Nullable Criticality lastCriticality;
    @Nullable String lastInboxItemId;
}
```

WS-Connection (`WebSocketClient`-Instanz) bleibt **in-memory** in
Eddies `EddieEngine`-Bean. Beim Resume wird sie aus
`workerPodAddress + workerSessionId` neu aufgebaut. Snapshot selbst
liegt in Mongo, übersteht Pod-Wechsel ohne weiteres Zutun.

#### 2.2 Plan-Frames im Channel-Adapter abgreifen

Im erweiterten `EddieChannelAdapter` (siehe
`eddie-moderator-erweiterung.md` §3) erkennen wir Plan-Frames separat
und routen sie nicht durch die Triage:

```java
boolean isPlanFrame(Frame f) {
    return f.type() == TODOS_UPDATED
        || f.type() == PLAN_PROPOSED
        || f.type() == PROCESS_MODE_CHANGED;
}

void onPlanFrame(Frame frame, WorkerLinkSnapshot link) {
    switch (frame.type()) {
        case TODOS_UPDATED -> link.workerTodos = frame.todos();
        case PLAN_PROPOSED -> link.planVersion = frame.planVersion();
        case PROCESS_MODE_CHANGED -> link.workerMode = frame.newMode();
    }
    link.lastSeen = Instant.now();
    thinkProcessService.upsertWorkerLink(eddieProcessId, link);  // findAndModify

    planFusionService.recomputeAndPublish(eddieProcessId);
}
```

Atomic via `findAndModify` (embedded array Update).

#### 2.3 PlanFusionService

Deterministischer Service in `vance-brain`. Liest Eddies eigene
`todos` + alle `WorkerLinkSnapshot.workerTodos`, baut konsolidierte
Liste mit prefixed IDs.

```java
TodosUpdatedNotification fuse(ThinkProcessDocument eddie) {
    List<TodoItem> fused = new ArrayList<>();

    // Eigene Todos zuerst, mit "eddie/"-Prefix
    for (TodoItem t : eddie.getTodos()) {
        fused.add(t.toBuilder().id("eddie/" + t.getId()).build());
    }

    // Worker-Todos in Reihenfolge ihrer ersten Beobachtung
    for (WorkerLinkSnapshot link : eddie.getWorkerLinks()) {
        if (link.workerTodos == null) continue;
        String prefix = link.workerProcessName + "-"
                      + link.workerProjectName + "/";
        for (TodoItem t : link.workerTodos) {
            fused.add(t.toBuilder().id(prefix + t.getId()).build());
        }
    }

    return TodosUpdatedNotification.builder()
        .processId(eddie.getId())
        .processName("eddie")
        .sessionId(eddie.getSessionId())
        .todos(fused)
        .build();
}
```

**Render-Beispiel** (was der User-Client letztlich sieht):

```
- [eddie/1.1]            done             Auth-Patterns recherchieren
- [eddie/1.2]            in_progress      Optionen für User aufstellen
- [arthur-projA/2.1]     waiting_approval Migration in 3 Schritten
- [arthur-projA/2.2]     pending          Tests anpassen
- [ford-projA/3.1]       in_progress      Login-Component testen
```

Der Web/Foot-Client braucht keine neue Notification-Klasse — er rendert
genau wie heute, nur eben mit Source-Prefix in der Item-ID. Optional
kann der Client den Prefix für Gruppierung parsen (eigene Section pro
Worker), das ist Render-Detail.

#### 2.4 Push-Trigger

Fusion + Push wird gefeuert bei:

- jedem Plan-Frame vom Worker (siehe §2.2),
- jeder eigenen Plan-Action von Eddie (`PROPOSE_PLAN`, `TODO_UPDATE`,
  Mode-Wechsel),
- jedem `WorkerLink`-Add/Remove (Worker-Process spawned/done).

**Snapshot-Wire bleibt** wie in `plan-mode.md` §8 spezifiziert — keine
Delta-Variante in v1. Die fusionierte Liste hat typisch ≤ 30 Items,
Snapshot ist hinreichend.

#### 2.5 Channel-Mode-Wechselwirkung

Plan-Mirror und Fusion **immer** aktiv, unabhängig vom `channelMode`
(`verbatim | milestones | summary | inbox`). Begründung: der
Plan-View ist eine eigene UX-Dimension neben dem Chat — sie soll
konsistent sein, auch wenn der User für einen bestimmten Worker
`verbatim` Chat-Output gewählt hat.

Bei `verbatim` reicht Eddie zusätzlich das Original `todos-updated`
des Workers durch (1:1 Pass-Through der Plan-Frame). Damit sieht der
User **beide** Pläne — den fusionierten von Eddie und den Worker-eigenen.
Edge-Case-Doku, kein Standardfall.

## Pod-Caveats (`_user_<username>`-Projekt)

- **Plan-State (mode + todos) ist in Mongo** — pod-agnostisch,
  übersteht Reconnect/Pod-Wechsel.
- **`WorkerLinkSnapshot.workerTodos`** ist in Mongo — dito.
- **WS-Connections zu Workern** sind in-memory, müssen beim Pod-Wechsel
  aus dem Snapshot neu hergestellt werden — die nötigen Felder
  (`workerPodAddress`, `workerSessionId`) sind im Snapshot gespeichert.
- **Plan-Mode-Tool-Filter** unterscheidet pod-agnostisch vs.
  pod-lokal nicht — Schreib-Tools sind in EXPLORING/PLANNING gesperrt
  unabhängig davon, ob sie pod-lokal (Workspace-Exec) oder
  pod-agnostisch (Knowledge-Graph-Update) sind.

Es gibt keinen Eddie-Spezialfall durch das fehlende Home Pod — das
Plan-Mode-Pattern funktioniert hier so wie im fachlichen Projekt.

## Konfiguration

Recipe-Properties auf `eddie.yaml` (analog zu `arthur.yaml`):

```yaml
engine: eddie
params:
  planMode: auto              # auto | required | disabled (default auto)
  readOnlyToolsAdd: []        # zusätzlich erlaubt in EXPLORING/PLANNING
  readOnlyToolsRemove: []     # aus dem Default entfernt
  planFusion: enabled         # enabled | disabled (default enabled)
```

`planFusion: disabled` deaktiviert nur das Fusion-Forwarding. Eddie hat
weiter eigenen Plan-Mode, sendet aber an den User-Client nur ihre
eigenen `todos-updated` (kein Worker-Mirror). Use-Case: Debug oder
spezielle Hub-Szenarien, in denen der User Worker-Pläne ohnehin direkt
in der jeweiligen Project-Editor-View sieht.

## Implementierungs-Reihenfolge

> **2026-05-11 Update.** Reihenfolge gestrafft, weil mit
> `plan-mode-shared.md` schon viel Code in der Shared-Schicht sitzt.
> `WorkerLinkSnapshot` ist auch schon implementiert (siehe
> `EddieWorkerConnectionPool`, `EddieChatFrameHandler`).

**Voraussetzung:** `planning/archive/plan-mode-shared.md` vollständig
umgesetzt (`PlanModeActionSchema` + `PlanModeService` leben in
`vance-brain.thinkengine.plan`).

> **2026-05-11 Update.** Schritte 1+2 umgesetzt: EddieEngine bekommt
> `PlanModeService` als Constructor-Dep, `handleAction(...)` dispatcht
> zuerst die Plan-Mode-Actions, EddieActionSchema unioniert
> `PlanModeActionSchema.ALL_TYPES` in `SUPPORTED_TYPES`, das JSON-
> Schema-Enum + Properties enthalten die Plan-Mode-Types und -Params.
> 825/825 vance-brain-Tests grün (war 820, +5 neue in
> `EddieActionSchemaPlanModeTest`).
>
> Was offen bleibt (Schritte 3-7): Recipe-Tool-Filter pro Mode,
> System-Prompts pro Mode, End-to-End-AI-Test. Mit Schritt 1+2 kann
> Eddie Plan-Mode-Actions aber bereits emittieren und ausführen.

1. **Dispatch-Hook in `EddieEngine`** (~10 Zeilen): **Umgesetzt.**
   `handleAction(...)` ruft zuerst `planModeService.dispatch(...)` —
   wenn nicht null, Ergebnis zurückgeben; sonst Eddie-Switch.
2. **`EddieActionSchema` erweitern** um die Plan-Mode-Aktionen aus
   `PlanModeActionSchema`: **Umgesetzt.** `SUPPORTED_TYPES` unioniert
   `EDDIE_OWN_TYPES + PlanModeActionSchema.ALL_TYPES`. Schema-Enum
   + Properties enthalten Plan-Mode-Felder.
3. **Recipe `eddie.yaml`** um `modes.EXPLORING.allowedToolsRemove`
   etc. erweitern — analog zu `arthur.yaml` mit `["@write",
   "@executive", "@side-effect"]`. Label-System trägt das engine-
   agnostisch, keine Java-Konstanten nötig.
4. **System-Prompts pro Mode** (`vance-defaults/prompts/eddie-prompt-{exploring,planning}.md`)
   plus Trigger-Block in `eddie-prompt.md`.
5. (existiert) **`EddieChannelAdapter` / `EddieChatFrameHandler` Plan-
   Frame-Branch** — `EddiePlanFrameHandler` ist im Code, mirrored
   bereits in `WorkerLinkSnapshot`. Hier nur Verifikation.
6. (existiert teilweise) **`PlanFusionService`** ist im Code unter
   `vance-brain.eddie.plan.PlanFusionService` — Status prüfen, ggf.
   die User-Client-Push-Strecke verifizieren.
7. **End-to-End-Test in qa/ai-test/**: Eddie spawnt Arthur, Arthur
   emittiert `PROPOSE_PLAN`, User-Client (vance-foot) empfängt
   fusionierte `todos-updated` mit `arthur-projA/...`-Prefixen; User
   antwortet „nimm Variante B", Eddie routet via Eddie-eigenen
   Plan-Mode → Worker → execution.

**Aufwand:** ~6–8 Tage zusammen (Eddie-Plan-Mode ~3 Tage, Mirror+Fusion
~3 Tage, Test ~1–2 Tage).

## Trennung zu Triage (`eddie-moderator-erweiterung.md`)

Beide Erweiterungen nutzen `WorkerLinkSnapshot`, aber als **disjunkte
Code-Pfade**:

| Frame-Type | Pfad | Doc |
|---|---|---|
| Chat-Output, ProcessEvent | Triage → Pass-Through, Memory-Update | `eddie-moderator-erweiterung.md` |
| `todos-updated`, `plan-proposed`, `process-mode-changed` | Mirror → Fusion → User-Push | dieses Doc |

Die zwei Pfade können unabhängig implementiert werden, müssen aber
beide den `WorkerLinkSnapshot`-Update atomar machen. Das gemeinsame
Service-Interface (`thinkProcessService.upsertWorkerLink`) bleibt
einfach.

## Offene Fragen

- **Eddie-Plan-Mode-Trigger:** soll Plan-Mode beim ersten Multi-Step-
  User-Request automatisch greifen, oder erst nach expliziter
  User-Ansage? Vorschlag: Trigger-Heuristik im System-Prompt mit
  Default-Faustregel „bei mehreren Tool-Calls oder Mehr-als-einem-
  Worker → Plan vorlegen".
- **Plan-Fusion bei `done`-Workern:** Worker-Block aus dem Render
  entfernen, sobald Worker `DONE`? Oder als „abgeschlossen"
  visualisieren bis User-Bestätigung? Tendenz: bleibt sichtbar (alle
  COMPLETED) bis User „danke, fertig" sagt — analog zu Triage-Memory-
  Reset.
- **Plan-Drift in Eddie:** wenn Eddie in EXECUTING merkt, dass ein
  Worker-Status den eigenen Plan invalidiert — Plan-Drift-Konvention
  von `plan-mode.md` §11 übernehmen oder Eddie-spezifisch?
- **Multi-Pod-Plan-Push:** wenn Eddies User-WS auf einem anderen Pod
  ist als der Worker, läuft der Plan-Frame durch den Working-WS-
  Tunnel (siehe `engine-message-routing.md` §2). Performance-Frage:
  Fusion-Recompute pro Frame ist OK, solange Plan-Frames selten sind
  (~ Sekunden-Granularität); bei Burst-Updates ggf. Debounce auf
  100–250ms.
