# Vancetope — Trillian Engine

> **Stand Vancepire:** Es gibt genau einen Server-Prozess. Was hier über Wechsel zwischen Pods steht, beschreibt Vancetope.

> **Trillian** ist Vancetope's **Agentic User Loop** — eine Schicht über
> Arthur/Eddie/Marvin/Frankie. Aus Trillian's Sicht sind das die
> Werkzeuge, mit denen ein menschlicher User in Vancetope arbeitet —
> Trillian *benutzt* sie genauso, nur ohne Mensch davor.
> Observe-Think-Act-Reflect als Endlos-Loop, der schläft wenn nichts
> zu tun ist.
>
> Trillian ist **kein** Worker (Frankie ist Worker), **keine**
> Plan-Engine (Marvin / Vogon), **kein** Chat-Host (Arthur / Eddie).
> Trillian ist die **Gegenseite des Menschen** — ein User-
> Stellvertreter mit eigener Identität, eigener Session und eigenen
> Permissions.
>
> **Naming-Hinweis:** Im Adams-Universum ist Trillian die rationale,
> beobachtende Stimme der Heart-of-Gold-Crew — die einzige die das
> übergeordnete Ziel nicht aus den Augen verliert, während Zaphod &
> Ford in der Gegend rumchaosen.
>
> Siehe auch: [think-engines](think-engines.md) | [frankie-engine](frankie-engine.md) | [arthur-engine](arthur-engine.md) | [eddie-engine](eddie-engine.md) | [recipes](recipes.md)

---

## 1. Rolle und Einordnung

| Engine | Charakter | Owner | Terminierung |
|---|---|---|---|
| `arthur` | Reactive Session-Chat-Hub | Mensch | nie DONE — STOPPED/SUSPENDED |
| `eddie` | Tenant-Hub, Cross-Project-Koordinator | Mensch | nie DONE |
| `frankie` | Multi-Turn-Worker, terminate-driven | spawning user | DONE pro Task |
| **`trillian-control`** | **Reply-style Chat-Host, ohne Action-Schema** | **Mensch** | **nie DONE** |
| **`trillian-user`** | **Endless-but-sleepy Orchestrator, cross-project** | **`_trillian-*` Service-Account** | **nie DONE** |
| `trillian-worker` | Frankie-Fork: Per-Task-Worker, darf fragen (§4.3) | `_trillian-*` (Loop) | DONE pro Task |
| `trillian-head` | Frankie-Fork: Gesprächskopf, antwortet im Thread (§6f) | `_trillian-*` (Kopf) | mit dem Thread |

**Use Cases (Vision, ab Nature-A+ tatsächlich nutzbar):**

- PR-Review-Watchdog (Trillian beobachtet GitHub, kommentiert)
- Daily-Briefing aus mehreren Quellen
- CI/CD-Beobachter mit autonomer Reaktion
- Cross-Project-Mail-Triage (Mail mit PDF → in Ziel-Projekt-Workspace verschieben)
- Lange Research-Aufträge die über Tage laufen

## 2. Architektur: Engine-Framework + Nature-Behavior

Trillian wird sich strukturell weiterentwickeln. Statt jede
Generation in die Engine zu verbiegen, liegt die **Behavior-Schicht**
in austauschbaren `TrillianNature`-Implementierungen — die Engine
selbst kennt nur das Interface.

```
┌─────────────────────────────────────────────────────────────┐
│  TrillianControlEngine / TrillianUserEngine (Framework)    │
│  ──────────────────────────────────────────────────────────  │
│  • Loop-Mechanik (drainPending, LLM-Call, Tool-Dispatch)    │
│  • Inbox-Persistenz, ChatLog                                │
│  • Cross-Project-Spawn-Routing                              │
│                                                              │
│         │  pro Turn: natureRegistry.resolve(                 │
│         ▼            engineParams.nature)                   │
│                                                              │
│  ┌──────────────────────────────────────────────────┐       │
│  │ TrillianNature (Interface)                       │       │
│  │   • id(), title()                                │       │
│  │   • controlPromptAddendum / userPromptAddendum   │       │
│  │   • beforeControlTurn / afterControlTurn         │       │
│  │   • beforeUserTurn / afterUserTurn               │       │
│  │   • userLoopMayTerminate()                       │       │
│  └──────────────────────────────────────────────────┘       │
│         ▲                                                    │
│         │ implementiert von                                  │
│  ┌──────┴────────────────┐                                  │
│  │ TrillianNatureVoid    │  Nature `void`: alle Defaults    │
│  │ TrillianNatureA  …    │  Nature-A: Persönlichkeit, …    │
│  └───────────────────────┘                                  │
└─────────────────────────────────────────────────────────────┘
```

**Klassenstruktur.** `TrillianNature` (SPI) → `TrillianNatureBase`
(abstrakt, alle geteilte Mechanik: Attribut-Map und ihr Rendering in
beide Prompts, Peer-Lookup) → **eine Seite der Kopf-Achse** → konkrete
Naturen:

```
TrillianNatureBase (abstrakt)             — was jeder Trillian tut
  ├─ TrillianNatureSingleHead (abstrakt)  — ein Loop trägt alles
  │    ├─ TrillianNatureVoid
  │    ├─ TrillianNatureAdam
  │    └─ (EE) TrillianNatureFunkwill
  └─ TrillianNatureMultiHead (abstrakt)   — ein Kopf pro Gesprächs-Thread
       └─ TrillianNatureColin
```

`TrillianNatureVoid` ist eine **leere** Ableitung von `SingleHead` — genau
das macht sie zur Baseline. Neue Naturen leiten **von einer Achsen-Seite**
ab, nicht von Nature `void`: sonst wären „was jeder Trillian tut" und „was
Generation 0 tut" dieselbe Klasse, und eine spätere Nature `void`-Änderung
(oder ein Experiment dort) landete still in jedem Nachfahren. void und adam
sind Geschwister, keiner erbt vom anderen.

**Die Kopf-Achse.** `TrillianNature.multiHead()` sagt, ob eine Nature
**einen** Loop für alles hat (void, adam, funkwill) oder einen eigenen
Gesprächskopf pro Diskussions-Thread (`colin`, §6f). Die Achse ist
Struktur, kein Schalter: das Interface gibt **keinen** Default vor (wer es
direkt implementiert, muss sich entscheiden), und beide Zwischenklassen
beantworten sie `final` — eine Nature wechselt die Seite, indem sie woanders
ableitet, nicht durch Überschreiben. Was eine Seite mitbringt, liegt in
ihrer Klasse; nur was **jeder** Trillian tut, gehört in die Basis. Die
MultiHead-Seite trägt den Kopf-Prompt-Zusatz: `headSystemAddendum(head)`
ist dort `final` = geteilte Persona (Basis-Rendering `personaOf` über den
Peer) **plus** `headPromptAddendum` — ein eigener Hook, den nur die
Kopf-Engine ruft; `controlPromptAddendum` der Control-Session des Menschen
bleibt unberührt und bekommt nie Kopf-Text.
`//trillian info` zeigt die Seite der aufgelösten Nature (`heads`, §6a).
**Eine neue Nature anlegen** = ein Spring-`@Component` mit der richtigen
`id()` plus Override der relevanten Hooks. Die `TrillianNatureRegistry`
indexiert beim Boot. Recipes pinnen via `params.nature: '<id>'`.

**Nature-Versionierung:**

- **`trillian-void`** — Architektur-Spike. **Aktuelle Implementation.**
  Beweist Zwei-Session-Mechanik, Cross-Project-Spawn, echte
  Identitäts-Trennung. Keine Persönlichkeit, keine Reflexion, keine
  Persistenz — alle Nature-Hooks bei Defaults.
- **`trillian-adam`** (Nature-A) — **die erste Nature mit eigenem
  Verhalten.** Charakter beim Anlegen, haltbare Attribute, Reflexion
  nach Task-Abschluss. Eigene Spec:
  `specification/public/trillian-nature-adam.md`.
- **`trillian-colin`** — **die erste MultiHead-Nature.** Baseline der
  Gesprächs-Seite: Discussion-Threads beantwortet jeweils ein eigener
  Kopf (§6f), der Loop bleibt arbeitsseitig; Rufname „Colin", sonst alle
  Hooks bei Defaults. Plan:
  `../../planning/archive/trillian-exposure.md`.
- Weitere Naturen … — Persönlichkeit, Traits, Mode-Switch, Token-
  Budget.

**Nature-IDs sind Wörter, keine Zeichen.** Erlaubt ist `[a-z0-9]+` —
`0`, `a`, aber auch `alpha` oder `fast`. Die ID wird in den
Account-Namen und in drei Recipe-Namen eingesetzt, deshalb prüft
`TrillianNatureRegistry` sie beim Boot und **bricht den Start ab**, wenn
sie einen Bindestrich enthält (dann ließe sich der Account-Name nicht
mehr zerlegen) oder `user`/`worker` lautet (dann kollidierte das
Control-Recipe `trillian-user` mit der User-Loop-Familie). Eine
*unbekannte* ID ist etwas anderes — sie fällt zur Laufzeit mit WARN auf
Nature `void` zurück, denn das ist ein Konfigurations-Mismatch und darf keine
laufende Engine töten.

Die frühere Konvention „Ziffern = Test, Buchstaben = Produktion" ist
entfallen. Sie hatte keinen Konsumenten, und mit sprechenden IDs steht
die Unterscheidung ohnehin im Namen.

**Recipe-Konvention:**

| Recipe | Bedeutung |
|---|---|
| Recipe | Bedeutung |
|---|---|
| `trillian-void` | Nature `void` — Baseline, keine Persistenz |
| `trillian-adam` | Nature-A `adam` — persistente Attribute |
| `trillian-colin` | Nature `colin` — MultiHead: Diskussionen laufen in Köpfen (§6f) |
| `trillian-user-<n>` | User-Loop-Recipe pro Nature — vom Bootstrap aus `USER_RECIPE_PREFIX + nature` aufgelöst |
| `trillian-worker-<n>` | Per-Task Worker pro Nature — ebenso abgeleitet (`WORKER_RECIPE_PREFIX + nature`) und dem User-Loop als `params.workerRecipe` mitgegeben |
| `trillian-head-<n>` | Gesprächskopf pro Nature (nur MultiHead) — vom Head-Service aus `TrillianNature.headRecipe()` abgeleitet (§6f) |

**Es gibt kein `trillian` mehr.** Solange `void` die einzige Nature war,
war ein Alias auf „die aktuelle" bequem und harmlos. Mit `adam` ist er
falsch geworden: die Naturen unterscheiden sich darin, *was sie sind* —
adams Attribute überleben einen Neustart, voids nicht —, ein Recipe „nimm
die neueste" würde beim nächsten Default-Wechsel also stillschweigend
einen anderen Agenten starten. Genau davor sollen die gepinnten Namen
schützen; ein Alias daneben hebt den Schutz für den auf, der ihn benutzt.
Beide Naturen sind stattdessen `listed: true` und stehen nebeneinander im
Recipe-Picker. Wo trotzdem ein Default nötig ist, weil niemand gefragt
wurde — `trillian_session_create` ohne Recipe-Argument —, steht dort jetzt
`trillian-void` als **benannte** Nature (`DEFAULT_CONTROL_RECIPE`), nicht
als bewegliches Ziel.

**Beide Folge-Recipes leitet der Bootstrap aus der Nature ab**, niemand
tippt sie. Der Worker-Name stand vorher als Literal im User-Loop-Prompt
(„nimm `trillian-worker-void`") — das hätte jede neue Nature gezwungen, den
Prompt nur wegen eines Wortes zu forken, und ein Modell, das sich
vertippt, spawnt nichts. Jetzt liest der Prompt
`{{ params.workerRecipe }}`; abgeleitet wird an genau einer Stelle in
Java.

## 3. Zwei-Session-Architektur

```
Tenant: acme

  Session 1 — Control           Projekt: <Mensch's aktuelles Projekt>
    Owner: Mensch (Session-Owner)
    Profile: foot / web  (bound connection)
    Engine: trillian-control
    Primary process: 'chat'
    Tools: task_enqueue + user_* control-tools + user_activity

         │ task_request ProcessEvent (cross-session)
         ▼

  Session 2 — Trillian-User  (system=true, headless)
    Projekt: _user__trillian-<nature>-<instance>  (Hub des Accounts, mit Home-Pod)
    Owner: _trillian-<nature>-<instance> (Service-Account)
    Engine: trillian-user
    Primary process: 'trillian-user-loop'
    Tools: project_list, process_spawn, cross_process_create,
           process_steer, process_status, process_history_text,
           peer_read_chat_memory, task_complete/failed/needs_input,
           schedule_* (eigene Termine), session_* (Sessions in Projekten)

         │ cross_process_create(projectId=X, recipe=trillian-worker-void)
         ▼

  Worker-Process — per Task, in der Trillian-User-Session aber mit
  process.projectId = <Ziel-Projekt>
    Owner: _trillian-<nature>-<instance>
    Engine: trillian-worker (Frankie-Fork, §4.3; Recipe trillian-worker-<nature>)
    Tools: voller Worker-Toolset (doc_*, file_*, exec_*) +
           trillian_done (Ergebnis, schließt) / trillian_ask (Frage, parkt IDLE)

  Gesprächskopf — nur MultiHead-Naturen (§6f), einer pro Diskussions-Thread,
  in der Trillian-User-Session
    Owner: _trillian-<nature>-<instance>
    Engine: trillian-head (Frankie-Fork; Recipe trillian-head-<nature>)
    Tools: thread_get, thread_message_add, inbox_archive, task_enqueue,
           doc_* (lesen + schreiben, an den Hub gebunden), web/research
```

**Warum zwei Sessions:**

| Aspekt | Sibling-Processes (verworfen) | Zwei Sessions (Nature `void`) |
|---|---|---|
| Identität zur Laufzeit | `userId` aus Session = Mensch — `_trillian-*` ist Phantom | Trillian-User läuft als `_trillian-*` (eigener Session-Owner) |
| Tool-Surface | Trillian erbt foot-Connection vom Menschen → kann `client_*` direkt benutzen | Trillian-User-Session ist headless → `client_*` fehlt strukturell |
| Chat-Pollution | Worker-Replies leaken in Mensch-Chat | Eigene Session = eigener Chat-Container |
| Permissions/Audit | falsche Identität, falscher Writer | korrekte Identität, korrekter Audit-Trail |

## 4. Engine-Klassen

### 4.1 TrillianControlEngine

- **Loop:** reply-style — drainPending → LLM-Turn → ggf. Tool-Calls →
  natural-stop → IDLE. Wakeup auf User-Input ODER eingehende
  task-event ProcessEvents.
- **Kein structured-action-schema** (anders als Arthur/Eddie). Tools
  direkt vom LLM gewählt; spart Token + verhindert die DELEGATE-
  Trichter-Falle (Arthur's strukturierter „DELEGATE"-Action-Type
  zwang den LLM zur process_spawn-Indirektion, die für Trillian
  semantisch falsch ist).
- **Engine-Role:** `trillian-control` — gateet die Control-Tools
  (`task_enqueue`, `user_*`).
- **Modell:** Alias-Cascade `trillian-admin:analyze,trillian:analyze,default:analyze,default:fast`
  (D9) — ohne gesetzte `ai.alias.trillian*` fällt sie auf `default:analyze`.
  Analyze-Tier primär, weil Gemini-Flash bei mehrdeutigen Tool-Sets
  gelegentlich finish=STOP mit Output=null liefert.
- **Single-Retry-on-empty** in der Loop-Logik gegen den Gemini-Quirk.

### 4.2 TrillianUserEngine

- **Loop:** endless-but-sleepy, Frankie-naher Pattern. drainPending →
  LLM → Tools → repeat → natural-stop = IDLE. Kein `_terminate`,
  keine wallclock/idle-stuck Safety-Nets (Orchestrator, nicht Worker).
- **`allowsCrossProjectSpawn=true`** — Trillian-User kann via
  `cross_process_create` Worker in fremden Projekten spawnen.
- **`asyncSteer=true`** — Trillian-Control wartet nicht synchron beim
  `task_enqueue`-Dispatch.
- **Engine-Role:** `trillian-user`.
- **Modell:** Alias-Cascade `trillian-<nature>:analyze,trillian:analyze,default:analyze,default:fast`
  (D9), aufgelöst im Hub — dort, wo der Loop läuft. Vor dem Start prüft
  das Modell-Gate `trillian.allowed-models` (§6b).
- **Ein Turn clusterweit:** Der Home-Pod des Hubs weckt den Loop, aber
  ein Turn kann trotzdem anderswo starten — der Bootstrap startet den
  Loop auf dem Pod der Control-Session, und eine Nachricht, die geroutet
  wird, während der Hub zwischen zwei Haltern steht, wird dort
  zugestellt, wo sie ankommt (die Lane serialisiert nur pro Pod). Ein **Turn-Lease** (`trillian_wakeup_claims`, Schlüssel
  `lease/turn/<tenant>/<loopId>`, TTL 30 min für tote Halter) lässt
  genau einen Turn laufen; ein Pod ohne Lease überlässt seine Inbox dem
  laufenden Turn, der nach dem Release noch einmal nachschaut.

**Memory-Context und Compaction.** Beide Trillian-Engines (Control + User) nutzen denselben `MemoryContextLoader` + `MemoryCompactionService`-Pfad wie Arthur/Eddie/Ford/Frankie: `buildPromptMessages` hängt `composeBlock(...)` (Languages, Agent-Doc, ARCHIVED_CHAT-Summary, RAG-Auto-Inject) an den System-Prompt; `runTurn` ruft `compactIfNeeded(...)` vor dem ersten LLM-Call und baut den Prompt bei `compacted()=true` neu. Sonst würde der `void`-Nature-User-Loop unter dem `_trillian-<nature>-<instance>`-Service-Account autonomously über viele Turns laufen und das Context-Window sprengen / Bill-Shock auslösen. Siehe `planning/archive/memory-compaction.md` §7 und `memory-knowledge-management.md` §10.

### 4.3 Worker-Engine: `TrillianWorkerEngine extends FrankieEngine`

- Eigene Engine `trillian-worker` (seit 2026-08-14), ein **Fork** von
  Frankie: Frankies Loop, Tools, Wallclock-Netz und Guard unverändert, nur
  die Konsequenz von `_terminate` unterscheidet sich (Frankies Nahtstelle
  `onWorkerTerminate`). Recipe `trillian-worker-<nature>` pinnt die Engine.
- Voller doc/file/exec-Tool-Surface plus zwei benannte Ausgänge:
  - **`trillian_done(summary, data?)`** — Ergebnis, schließt den Worker
    (CLOSED/DONE, §11).
  - **`trillian_ask(question)`** — Frage, der Worker **parkt IDLE** mit
    vollem Kontext statt zu schließen; Marker `trillianAskPending` am
    Prozess (beim nächsten Turn-Start gelöscht — der Turn selbst *ist* die
    Antwort). Der Loop reicht die Frage per `task_needs_input` weiter und
    steuert die Antwort per `process_steer` in **denselben** Worker.
- Warum Engine statt Prompt: Das Modell sollte eine Frage per natural-stop
  stellen und hat stattdessen `trillian_done` gerufen — sich selbst
  geschlossen, die Antwort fand keinen Empfänger mehr. In einem
  Tool-Calling-Loop ist „beende den Turn ohne Tool" die schwerste
  Anweisung; ein eigener Ausgang als Tool ist die robuste Form.
- Worker hat `parentProcessId = trillian-user-loop.id` — DONE-Event
  fließt via `ParentNotificationListener` zurück an Trillian-User.

## 5. Task-Lifecycle

```
Mensch                Control               Trillian-User             Worker
  │  "task X"            │                       │                       │
  ├─────────────────────►│                       │                       │
  │                      │ task_enqueue(desc)    │                       │
  │                      ├──────────────────────►│ task_request event    │
  │ "Mach ich."          │                       │                       │
  │◄─────────────────────┤                       │                       │
  │                      │                       │ cross_process_create  │
  │                      │                       ├──────────────────────►│ spawn
  │                      │                       │                       │ doc_list (in X)
  │                      │                       │                       │ trillian_done(summary)
  │                      │                       │                       │ → CLOSED (DONE)
  │                      │                       │ DONE event with       │
  │                      │                       │ enriched summary      │
  │                      │                       │◄──────────────────────┤
  │                      │                       │                       │
  │                      │                       │ task_complete(        │
  │                      │                       │    taskId, result)    │
  │                      │ task_done event       │                       │
  │                      │◄──────────────────────┤                       │
  │ "Fertig — N Docs."   │                       │                       │
  │◄─────────────────────┤                       │                       │
```

Routing zwischen Sessions ist Vancetope-Standard: `EngineMessageRouter`
dispatched by-processId, durchquert Session-/Pod-Grenzen transparent.

## 6. Trillian-spezifische Tools

| Tool | Role-Gate | Caller | Zweck |
|---|---|---|---|
| `task_enqueue(description)` | `trillian-control` | Control | Task in User-Loop-Inbox pushen |
| `user_status` | `trillian-control` | Control | Status + Inbox-Depth des User-Loops |
| `user_stop` / `user_continue` | `trillian-control` | Control | User-Loop pausieren/fortsetzen |
| `user_clear` / `user_reset` | `trillian-control` | Control | Inbox leeren / Soft-Reset |
| `user_attr_set(name, value)` | `trillian-control` | Control | Free-form Attribut auf User-Loop setzen |
| `user_attr_clear` / `user_attr_list` | `trillian-control` | Control | Alle Attribute löschen / auflisten |
| `user_activity` | `trillian-control` | Control | Live-Bild der Arbeitsseite: laufende Worker, Inbox, nächster Self-Check, letzte Zeilen — Antwort auf „was machst du gerade?" (A1) |
| `user_project_request(projectId, …)` | `trillian-control` | Control | Zugriff auf ein weiteres Projekt beantragen |
| `task_complete(taskId, result)` | — | User-Loop | Task-Erfolg an Control |
| `task_failed(taskId, reason)` | — | User-Loop | Task-Fehler an Control |
| `task_needs_input(taskId, question)` | — | User-Loop | Eskalation an Control |
| `cross_process_create(projectId, recipe, name, goal, …)` | `trillian-user` | User-Loop | Worker in beliebigem Projekt spawnen |
| `peer_read_chat_memory(processName)` | — | User-Loop | Sub-Worker live beobachten |
| `schedule_add` / `_list` / `_update` / `_remove` | `trillian-user` | User-Loop | Eigene dauerhafte Termine im Hub (§6c) |
| `session_open` / `_send` / `_read` / `_list` / `_close` | `trillian-user` | User-Loop | Sessions in Projekten unter eigener Identität (§6d) |
| `trillian_done(summary, data?)` | — | Worker | DONE signalisieren + Summary in chatLog |
| `trillian_session_create(initialMessage)` | — | externe Engines | Trillian-Session per Tool spawnen (ohne Recipe-Argument: `trillian-void`) |
| `trillian_session_send(sessionId, message)` | — | externe Engines | Existierende Trillian-Session ansprechen |

**Mechanisches Sicherheitsnetz für den Task-Abschluss** (seit 2026-10-14).
Meldet der Loop eine Aufgabe nicht, obwohl ihr Worker fertig ist — live
beobachtet: auf das DONE des Workers antwortete er mit „Task … done, awaiting
more." und ohne Tool-Call —, erreichte das Ergebnis nie den Auftraggeber. Die
Loop-Engine führt deshalb Buch (`engineParams.taskWorkers`, Worker → Task,
eintragsweise atomar): ein Turn, der **genau eine** Aufgabe empfing und
**genau einen** Worker spawnte, verknüpft beide (alles andere ist mehrdeutig
und bleibt Sache des Modells). Kommt das DONE/FAILED eines verknüpften Workers
an und der Turn meldet die Aufgabe nicht selbst, meldet die Engine sie am
Turn-Ende — DONE als `result`, FAILED als `reason`, Text ist die Summary des
Workers — über denselben Weg wie die Tools
(`TrillianInternalApi.concludeTask`, auch von `task_complete`/`task_failed`
benutzt): an den Kopf, der sie übergab, sonst an Control. Gilt für jede
Aufgabe, nicht nur für Gespräche. Ein gemeldeter Task verliert seine
Verknüpfung.

Der zweite Verlustweg: ein Turn, der eine Aufgabe empfängt und **ohne
einen einzigen Tool-Call** endet (live: „Worker spawned, awaiting result."
ohne `process_spawn`). Die Engine schiebt im selben Turn **einen** Hinweis
nach („spawnen heißt ein Tool aufrufen — handle oder melde"); kommt wieder
kein Tool-Call, meldet sie die Aufgabe als nicht übernommen
(`task_failed`), statt den Auftraggeber auf einen Worker warten zu lassen,
den es nie gab.

Dazu die generischen `wakeup_in(seconds, label, payload)` /
`wakeup_cancel(correlationId)` im User-Loop: der Loop kann sich selbst
später wecken lassen, statt einen Turn ohne Anschluss zu beenden. Die
Wakeup-Registry ist **in-memory** — ein Brain-Neustart verwirft geplante
Wakeups spurlos, und ein `PAUSED`/`SUSPENDED`/`CLOSED`-Process schluckt
sie (sonst stapeln sich bei stundenlanger Pause abgelaufene Ticks in
einer Inbox, die niemand drained). Taugt damit für Polling über Minuten
bis Stunden; die stehende Agenda über Tage sind die `schedule_*`-Termine
(§6c).

**Sichtbarkeit.** Die rollen-gegateten Tools stehen im Basis-Toolset der
jeweiligen Engine (`ENGINE_DEFAULT_TOOLS`) — ein rollen-gegatetes Tool,
das dort fehlt, ist für das Modell unsichtbar, auch wenn es als Bean
registriert ist und per `invoke` funktioniert. Die E2E-Probe dafür ist
`TrillianToolSurfaceE2ETest`.

Wo Vance den Zeitpunkt selbst kennt, ist Polling ohnehin die falsche
Form: `PermissionRequestEffect` benachrichtigt den antragstellenden
Process direkt, sobald über seinen Zugriffs-Antrag entschieden ist —
kein Intervall zu raten, kein LLM-Turn, der „noch nicht" feststellt.

## 6a. Direkte Steuerung: `//trillian`

Die `user_*`-Tools erledigen dasselbe, aber nur wenn Control gerade
antwortet und das passende Tool wählt. Der Command-Kanal ist der Weg für
den **Menschen**: deterministisch, ohne Tokens, und verfügbar während ein
Turn feststeckt — also genau dann, wenn man nachsehen oder etwas anhalten
will.

| Command | Wirkung |
|---|---|
| `//trillian` / `//trillian info` | Zustandsbild: Control (Status/Session/Nature, Kopf-Achse `heads` der aufgelösten Nature — `single`/`multi`, §2), Worker (Account-Name, Status, Inbox-Tiefe, Attribute), Liste der laufenden Task-Worker mit **Zielprojekt** und Alter |
| `//trillian queue` | Inhalt der Worker-Inbox: pro Eintrag Art (`task_request` / `task_done` / …), taskId, gekürzte Beschreibung, Alter |
| `//trillian task <beschreibung>` | Task direkt einreihen, ohne Control-LLM |
| `//trillian stop` | Worker-Loop auf `PAUSED` |
| `//trillian continue` (alias `resume`) | zurück auf `IDLE` + Lane wecken |
| `//trillian clear` | wartende **Task-Requests** verwerfen, Ergebnis-Events bleiben |
| `//trillian clear all` | die ganze Inbox verwerfen, Ergebnisse eingeschlossen |
| `//trillian attr` | Attribute des Workers auflisten |
| `//trillian attr set <name> <wert>` | Attribut setzen — der Rest der Zeile ist der Wert, kein Quoting nötig |
| `//trillian attr del <name>` / `attr clear` | einzelnes Attribut / alle entfernen |

**Die Queue ist keine Task-Liste.** In der Engine-Inbox des Workers
liegen neben wartenden `task_request`s auch die Ergebnis-Events
(`task_done`, Worker-Replies), die der Loop im nächsten Turn abholt und
an Control meldet. Ein pauschales Leeren würde also fertige Arbeit
wegwerfen: der Loop erfährt das Ergebnis nie, und der Task bleibt für
immer offen. Deshalb trennt `clear` die beiden, und `queue` zeigt die Art
pro Eintrag — man sieht vor dem Löschen, was man trifft.

**`task` macht den User-Loop einzeln testbar.** Er hängt sonst an
Control: formuliert der Chat-LLM den Task nicht oder hängt sein
Provider-Call, kommt der Loop gar nicht erst dran. Der Command reiht über
denselben `TrillianInternalApi.enqueueTask` ein wie `task_enqueue` — ein
von Hand gestellter Task ist von einem durch Control gestellten nicht zu
unterscheiden; der Unterschied ist nur, wer den Text formuliert (Control
mit Rückfrage-Disziplin, oder der Mensch wörtlich).

**Lane-Semantik.** Der Handler meldet `runsOnLane() = false`. Jedes
Subcommand liest oder zielt auf den **Peer**, nie auf den adressierten
Control-Process; Mutationen serialisieren auf der **Peer-Lane** (in
`TrillianInternalApi.pausePeer` / `resumePeer`). Auf der Control-Lane zu
warten wäre falsch herum: ein Stop, der hinter dem Turn ansteht, den er
unterbrechen soll, ist kein Stop. Siehe
[engine-commands](engine-commands.md) §5.

**`pausePeer` wartet auch auf der Peer-Lane nicht.** Es setzt sofort das
out-of-band `requestHalt`-Flag und stellt den `PAUSED`-Schreibvorgang nur
noch *ein* — ohne Join. Das ist der Unterschied zwischen „wirkt im
laufenden Turn" und „wirkt nach dem laufenden Turn": beide Trillian-Engines
lesen im Loop-Head `OrchestratorInterrupt.probe(...)`, sehen das Flag also
mitten im Turn und steigen an der nächsten sicheren Grenze aus. Die
eingereihte Lane-Task schreibt danach `PAUSED` und löscht das Flag — dieselbe
Form wie `SessionLifecycleService.pauseActiveInSession`, nur ohne den Join.
Auf die Lane zu warten hieße, auf genau den Turn zu warten, den man abbricht.

`pausePeer` ist idempotent: ein bereits `PAUSED` oder `CLOSED` Peer wird
unverändert zurückgegeben. Das Gegenstück `resumePeer` löscht das Halt-Flag
**immer**, auch wenn der Status nicht `PAUSED` war — ein Pause, der nie einen
Turn erreicht hat, lässt es stehen, und ein Resume ohne Löschen gäbe dem Peer
einen Turn, der an seiner ersten Loop-Head-Prüfung wieder aussteigt.

**Eine Implementierung, zwei Eingänge.** Command-Handler und
`user_*`-Tools rufen denselben `TrillianInternalApi`. Alles andere
driftet auseinander, und dann debuggt man die Steuerung statt der Sache.

**Kein ESC-Ersatz.** ESC / `/pause` wirken pro Session
(`pauseActiveInSession` → `findBySession`) und erreichen die
Peer-Session **nicht** — das ist Absicht: die Recipes setzen
`onIdle: NONE` und der Bootstrapper pinnt dieselbe Daemon-Policy, weil
der Worker weiterlaufen *soll*, wenn der Mensch gerade nichts tut. Eine
Steuerungs-Kaskade über die Session-Grenze würde diese Eigenschaft
zerstören und nebenbei eine fremde, anders-owned Session steuern. Die
Lifetime-Kaskade beim Session-Close (§9) ist davon unberührt — sie ist
Lebenszyklus, nicht Steuerung.

## 6b. Insights-Sicht und Kill-Switch

Die Web-Insights-Oberfläche sieht jeden Trillian des Tenants als **Paar**
und kann den User-Loop anhalten/weiterlaufen lassen. Read und Write sind
bewusst getrennt: die Read-Fläche (`InsightsAdminController`) bleibt
read-only, die zwei Mutationen liegen auf einem eigenen Admin-Controller
(`TrillianLoopController`) — die Read-Only-Garantie des Inspectors soll
als Eigenschaft lesbar bleiben.

| Endpoint | Wirkung |
|---|---|
| `GET /brain/{tenant}/admin/trillian` | Zustandsbild je Paar: Control (Session, haltender User + Titel, Prozess-Status/Nature), Worker (Account + Titel, Session, Status, zuletzt gelaufen, Inbox-Tiefe, Attribute), Task-Worker, Pending-Inbox, `loopsEnabled` |
| `POST /brain/{tenant}/admin/trillian/{controlProcessId}/pause` | Worker-Loop auf `PAUSED` — dieselbe Semantik wie `//trillian stop` |
| `POST /brain/{tenant}/admin/trillian/{controlProcessId}/resume` | zurück + Lane-Wakeup — wie `//trillian continue` |

Die Sicht ist der **Read-Twin von `//trillian info`**: dieselben Quellen
(`TrillianInternalApi.findPeer` / `snapshotPeerState` / `readAttributes` /
`listPending` / `listTaskWorkers`), aber typisierte DTOs
(`TrillianInsightsDto` + Untertypen in `vance-api`) statt gerenderter Maps.
Die Definition „welche Prozesse sind Task-Worker" (die Loop selbst nicht,
`CLOSED` nicht, Zielprojekt sichtbar) liegt genau einmal in
`TrillianInternalApi.listTaskWorkers` und wird von Command und Sicht
gemeinsam gelesen. pause/resume laufen über `TrillianInternalApi.pausePeer`/
`resumePeer` (Lane-Opt-out wie in §6a) und antworten mit dem **neu
gelesenen Zustand des Paars** — die Zeile wird ersetzt statt die ganze
Liste neu zu laden. Adressierung über die **Control-Prozess**-Mongo-id,
Gate `Action.ADMIN` auf der Session.

**Zwei Gatter auf den User-Loop**, beide relaxed-by-default und self-healing
(unterdrückter Loop → nächster Control-Turn versucht erneut zu bauen, die
Control-Konversation sagt einmal warum und bleibt voll bedienbar):

- **Modell-Gate** `trillian.allowed-models` (Default `*`): die Loop-Identität
  läuft nur auf freigegebenen Modellen. Aufgelöst Hub
  (`_user_<trillian>`) → Projekt → `_tenant`, **ohne** think-process-Scope —
  ein `setting_set` darf sein eigenes Gatter nicht öffnen. Erster
  **nicht-leerer** Wert gewinnt: ein leerer Wert (z.B. ein im Setting-Form
  geleertes Feld) wird übersprungen, damit er eine Tenant-Einschränkung nicht
  still auf `*` öffnet — Aufheben für ein Projekt geht nur mit explizitem `*`.
  Gesetzt wird es über das Setting-Form `agent-model-allowlists`, gemeinsam
  mit `wowbagger.allowed-models`.
- **Selbst-Check-Takt** `trillian.wakeup.ladder` (Default `10,20,40,60`) und
  `trillian.wakeup.night-minutes` (Default `120`): wie oft ein ruhiger Loop
  nachsieht — pro Trillian über dieselbe Cascade (Hub-Projekt überschreibt
  Tenant). Details und das sofortige Wecken bei einem Gesprächsbeitrag:
  [trillian-nature-adam](trillian-nature-adam.md) §7.
- **Kill-Switch** `trillian.enabled` (Default an): `false` heißt, es startet
  **kein neuer** User-Loop. Geprüft in `TrillianSessionBootstrapper.doBootstrap`
  **vor** jedem Minten (kein Account, kein Home, keine Session, kein Loop
  bleiben zurück) und fail-fast im Tool `trillian_session_create` (vor dem
  Session-Create, `ToolException`). Dieselbe Cascade, dasselbe Scope-Verbot.

**Laufende Loops sind nie betroffen.** Beide Gatter sperrt Starts; angehalten
wird einzeln — `//trillian stop`, der pause-Endpoint, oder Stop/Force-Stop
aus [session-lifecycle §12.1](session-lifecycle.md). Ein globaler Toggle
tötet keine fremde, evtl. fast fertige Arbeit. `loopsEnabled` in der Sicht
beantwortet mit derselben Cascade „dürfte ein neuer Loop starten?" — also
nicht „läuft gerade etwas", sondern „wird der nächste Turn einen Loop
bauen".

## 6c. Termine und stehende Ziele (A4, A5)

Ein Trillian hat einen eigenen Kalender: ein YAML pro Termin unter
`_vance/trillian/schedules/<name>.yaml` im **Hub** — überlebt Neustarts
und kommt als `[schedule_due]`-Zeile im `<self-check>` zurück. Bewusst
**nicht** `_vance/scheduler/` (dort lädt Ursa seine Runs) und **nicht**
Ursa als Ausführungsweg: Ursa ist nur Semantik-Referenz.

- **Ein Konzept:** `due` (ISO-8601) + optional `next` (`30m`, `2h`, `1d`,
  Floor 5 min). Nach dem Feuern rechnet `next` **ab jetzt** (D10) —
  versäumte Termine materialisieren sich nie, nichts staut sich auf.
  Ohne `next` ein One-Shot: feuert einmal (auch nachgeholt) und setzt
  sich auf `enabled: false`.
- **Namen** sind ein Pfadsegment (`[a-z0-9][a-z0-9_-]{0,63}`) — ein `/`
  hätte den Termin in einen Unterordner gelegt, dessen Namen der Store
  nicht zurückschreiben kann; der Termin feuerte dann bei jedem Wake.
  Hand-editierte Dokumente: ein ungequoteter Zeitstempel (YAML-1.1-Date)
  wird gelesen, ein unberechenbares `next` macht den Eintrag
  unwirksam statt dauerfeuernd.
- **Takt unabhängig von der Leiter.** Die Self-Check-Leiter
  (10/20/40/60 min, gemessen in Stille) sagt, wann der Loop sich
  umschaut; die **Schedule-Marke** (`engineParamOverrides.trillianNextScheduleAt`
  = frühestes aktives `due`) sagt, wann ein Termin dran ist. Der
  Heartbeat feuert Termine im Scan-Raster (≤ 1 min) — auch während ein
  Worker läuft und die Leiter deshalb aus ist. Die Marke schreiben die
  `schedule_*`-Tools und die Zustellung; eine fehlende Marke berechnet
  der Heartbeat, und jeder Leiter-Wake berechnet sie neu (so werden auch
  von Hand editierte Dokumente bemerkt).
- **Zustellung:** fortgeschrieben werden genau die **gemeldeten**
  Termine — nicht „was jetzt fällig ist" (ein dazwischen fällig
  gewordener One-Shot wäre sonst ungesehen abgeschaltet), einzeln, damit
  ein kaputter Eintrag die anderen nicht festhält.
- **`[bored]` (A5), opt-in pro Nature** (`TrillianNature.acceptsBoredFindings`,
  heute `adam`): nach einer Stunde Stille und mit stehenden Zielen in
  `_vance/trillian/goals.yaml` trägt der Self-Check eine `[bored]`-Zeile —
  der Loop gibt bewusst Leerlauf-Tokens für einen kleinen Schritt aus.
  Eine Watchdog-Nature bleibt beim Empty-Discard.
- **`goals.yaml` schreibt der Mensch.** Der Trillian ist MEMBER (§8), `_vance/`
  ist für ihn nur lesbar (Projekt-ADMIN nötig); ein SYSTEM-Schreibweg wie bei Terminen und
  Attributen existiert für Ziele bewusst nicht.

Doktrin für das Modell: Manual `trillian-schedules`, Hook im Loop-Prompt.

## 6d. Sessions in Projekten (A6, D6)

Statt einen Worker zu spawnen, kann der Loop in ein Projekt **gehen** und
mit dem dortigen Agenten reden (Geschmacksrichtung 2): `session_open`
legt eine Session im Zielprojekt an — **Owner = der Trillian-Account**,
nie `system=true`, Client-Name `trillian-session:<mode>:<account>`.

- **Eigene Sessions, bewiesen durch den Owner.** Der Client-Name ist ein
  Anspruch (ein WS-Client setzt ihn beim Handshake frei), der Owner der
  Beweis: jede Stelle prüft `session.userId == <account im Namen>`. Ein
  Mensch, der seine Session nach einem Trillian benennt, erreicht nichts.
  Die Home-Session des Loops trägt keine Markierung — `session_close`
  kann den eigenen Loop nicht beenden.
- **Ein Aufenthalt pro (Projekt, Recipe):** ein zweites `session_open`
  liefert die offene Session (`status: reused`). Leerlauf beendet ihn:
  `onIdle SUSPEND` nach 4 h, `onSuspend CLOSE`.
- **Rechte:** `START` im Zielprojekt beim Öffnen, `EXECUTE`/`READ` auf der
  Session bei **jedem** `session_send`/`session_close`/`session_read` —
  eine entzogene Mitgliedschaft beendet auch das Steuern.
- **Adressierung wie beim Menschen:** `session_send` setzt `@ai` voran; eine
  Nachricht, die mit `@<person>` beginnt, landet nur im Chat, die Engine
  läuft nicht. Zustellung über den `EngineMessageRouter` (cross-pod).
- **Kollaborationsstärke entscheidet die Nature** (`sessionCollab`, Default
  `JOIN`) beim Öffnen; der Modus steht im Client-Namen. `JOIN` und `SOLO`
  (privat, `allowMultipleClients=false`) fließen zurück, `WATCH` nicht.
- **Rückfluss** (`TrillianSessionReplyListener`): die Antwort des
  Chat-Prozesses und Zeilen von **Menschen** werden zum
  `<session-reply session from>`-Event; nicht weitergeleitet werden
  Interim-Notizen, Worker-Zeilen, die eigenen Nachrichten und Zeilen ohne
  Absender. Ziel ist der **jetzt lebende** Loop des Accounts (der Loop ist
  fluid, D1); mehrere Zeilen vor dem nächsten Turn werden zusammen
  gedrained. Der Text ist fremd und wird mit «…» und Herkunftshinweis
  gerendert.
- **Ende:** schließt die Control-Session, schließt der Lifecycle-Hook alle
  offenen Sessions des Accounts mit (§9).

Doktrin für das Modell: Manual `trillian-sessions`, Hook im Loop-Prompt.

## 6e. Arbeitsweise „operator" (P7)

Die Recipe legt die Tool-Surface fest, die Nature die Doktrin — der Turn
wählt keine Arbeitsweise. `trillian-operator` ist dieselbe Nature `void`,
pinnt aber über `params.userRecipe` den Loop `trillian-user-operator`,
der zusätzlich die `foreign_*`-Dokument-Tools trägt (`foreign_project_list`,
`foreign_doc_list|search|read|copy`): kleine Cross-Project-Jobs („schau
nach", „hol das Dokument rüber") macht der Loop selbst, längere gehen
weiter an Worker. Schreiben *in* einem fremden Projekt bleibt beim Worker,
der dort Rechte und Kontext hat.

## 6f. Gesprächsköpfe (MultiHead, Nature `colin`)

Eine MultiHead-Nature beantwortet jeden **Diskussions-Thread**, der an
ihren Account adressiert ist, mit einem eigenen Gesprächskopf-Process —
der Loop bleibt frei von fremden Gesprächstexten. Plan und Entscheidungshistorie:
`../../planning/archive/trillian-exposure.md` (Phase 1 und 2 umgesetzt; die Tür nach außen:
[trillian-exposure](trillian-exposure.md)).

**Was ein Gespräch ist** (`TrillianHeadService.isConversation`): ein offener
Thread mit dem Tag `discussion` (`MaximegalonService.TAG_DISCUSSION` —
gesetzt von jedem Diskussions-Opener: `POST /inbox/discussions`, die
Agents-Tür), der keine Ask ist und keinen Effect trägt. Eine Benachrichtigung,
die nur auf dem Tisch des Trillian landet — ein geteiltes Dokument, ein
Prozess-Output, eine Scheduler-Notiz — trägt zwar oft einen Body, wurde aber
nicht geöffnet, um beantwortet zu werden: kein Kopf, kein Sweep, kein
Abschluss. Ohne diese Grenze würde jede Benachrichtigung einen Kopf-Platz und
einen Modell-Call kosten und „system" antworten. Der Eröffnungsbeitrag eines
Body-only-Threads (die Form jedes Openers) zählt als Beitrag — für den
Listener wie für den Sweep (`TrillianHeadService.openerOf`).

```
Beitrag im Thread T (nicht vom Trillian selbst)
  → MaximegalonMessageEvent / MaximegalonCreatedEvent
  → TrillianThreadListener: Conversation? MultiHead? live Loop?
  → TrillianHeadService.ensureHead(loop, nature, T)
  → EngineMessageRouter → Kopf für T: <thread-message …> als Turn-Eingang
  → Kopf: liest/schreibt Hub-Dokumente, recherchiert, task_enqueue für Langläufer
  → Turn-Ende: die Antwort wird in T gepostet (onNaturalStop)
  → Abschied der Gegenstelle / agent_close / Leerlauf → T archiviert
  → Sweep schließt den Kopf (eine Stelle, alle Ursachen)
```

- **Der Kopf ist eine eigene Engine: `TrillianHeadEngine extends
  FrankieEngine`** — derselbe Fork wie der Per-Task-Worker
  (`TrillianWorkerEngine`, §4.3): Frankies Loop-Form (drainPending → LLM →
  Tools → natural-stop → IDLE, kein Terminations-Tool), mit der
  Gesprächsfläche statt der Arbeitsfläche. Fünf Nahtstellen des Forks,
  keine berührt Frankies Protokoll (Frankies Seite: [frankie-engine](frankie-engine.md) §Ableitungen):
  - **Oberfläche und Rolle.** `allowedTools()` ist die Fläche des Kopfes:
    das Gespräch (`thread_get`, `thread_message_add`, `inbox_archive`), die
    **Hub-Dokumente** lesend (`doc_list`/`find`/`count`/`grep`/`read`/
    `info`/`summary`, `pdf_read`) und schreibend (`doc_write`/`edit`/
    `append`/`replace_lines` — dieselben wie die Trillian-Worker; Rechte sind
    die des Accounts, MEMBER, also nie `_vance/`), **Recherche** (`web_fetch`,
    `web_search`, `research_*`), `task_enqueue` plus Discovery und
    Scratchpad. Der Kopf schaut selbst nach — der Live-Test (2026-10-14)
    zeigte, dass ein Kopf, der für jedes Nachschauen delegieren muss, die
    Übergabe nicht findet und absagt. Nicht dabei: `exec`/`file`,
    und **bewusst kein Worker-Pool** — der trägt `process_list`/`stop`/
    `steer`, `inbox_list` und die `wakeup_*`-Tools, und der Kopf lebt in der
    Loop-Session neben Loop und allen anderen Köpfen: eine Gegenstelle darf
    sie weder auflisten noch steuern oder stoppen und keine anderen Gespräche
    auflisten. Das kann nur Control.
  - **Die Grenze ist der Trillian, nicht der Kopf** (entschieden 2026-10-14).
    Ein Kopf ist ein Gesicht des Trillian, kein eigener Akteur: er handelt
    mit den Rechten des Trillian-Accounts, und alle Gespräche — auch die
    fremder Gegenstellen anderer Köpfe — sind Gespräche dieses Accounts. Die
    Thread-Tools prüfen deshalb das Recht des Accounts, **nicht**, ob die
    `threadId` der eigene Thread des Kopfes ist; einen fremden Thread
    erreicht ein Kopf nur über eine bekannte Id (kein `inbox_list`). Ebenso
    liest er den ganzen Hub **einschließlich `_vance/`** (Journal,
    `goals.yaml`, `exposure.yaml`, Attribute) — bewusst, der Inhalt gilt als
    unkritisch gegenüber der Gegenstelle. Geschützt ist nur das Schreiben:
    `_vance/` per R4, und die stehenden Anweisungen liegen deshalb unter
    `_vance/trillian/agent.md` (Recipe-Param `agentDocument` in allen
    Trillian-Recipes, [agent-document](agent-document.md)) statt im
    Hub-Root — ein Kopf ist MEMBER auf dem Hub und darf nicht umschreiben,
    was Loop und Worker befolgen. Der Kopf-Prompt erwähnt diese Grenzen
    nicht: eine abgelehnte Schreibaktion ist dem Kopf Antwort genug.
  - **An den Hub gebunden**
    (`ThinkEngine.confinedToOwnProject()`): der Trillian ist MEMBER auf dem
    Projekt seines Menschen (§8) — ein `projectId`-Argument oder eine Dokument-Id
    außerhalb des Hubs wird **abgelehnt** („out of reach"), nicht still auf
    den Hub umgebogen: sonst meldet das Modell das fremde Projekt als leer
    (live beobachtet). Ein Active-Project-Slot wird ignoriert
    (`EddieContext.resolveProject` / `requireReadableById`). Sub-Prozesse
    behalten das stille Umbiegen — dort ist es Halluzinations-Schutz, keine
    Grenze. Für Arbeit, die lange läuft, bleibt `task_enqueue` an den Loop. Keine
    `user_*`. Rolle ist
    `trillian-task-requester`, **nicht** `trillian-control`: `task_enqueue`
    ist auf die Requester-Rolle gegatet, die Control und Köpfe teilen; die
    Control-Rolle würde die `user_*`-Steuerung freigeben, und ein
    `allowedToolsAdd` im Kopf-Recipe könnte sie dann tatsächlich holen.
  - **Prompt.** Eigenes Engine-Prompt `_vance/prompts/trillian-head-prompt.md`
    (Gesprächsdoktrin: die Antwort ist der Turn-Abschluss, nachfragen
    dürfen, selbst arbeiten, Langläufer per Task abgeben, Abschluss durch die
    Gegenstelle) statt Frankies Worker-Prompt — der sagt
    „kein Chat-Partner, keine Rückfragen", und ein Recipe-`promptPrefix`
    kann nur anhängen, nicht zurücknehmen. Dazu hängt die Engine
    `TrillianNature.headSystemAddendum(head)` an: auf der MultiHead-Seite
    `final` = geteilte Persona (die Attribute des Loops, über den Peer-Link
    gelesen) + `headPromptAddendum` der Nature. Control bekommt nie Kopf-Text.
  - **Rendering.** Beiträge als `<thread-message>` mit Provenance/«…»,
    Task-Ergebnisse mit vollem `result`/`reason`.
  - **Persistenz** der Steer-Messages als Chat-History (§10-Kontrakt — ein
    Gespräch lebt über Turns, ein Worker-Task ist turn-lokal).
  - **Die Antwort ist der Turn-Abschluss** (`onNaturalStop`, seit
    2026-10-14). Endet ein Kopf-Turn mit Text, postet die Engine ihn als
    Beitrag des Accounts in den Thread — einmal (stand derselbe Text seit der
    letzten Nachricht der Gegenstelle schon da, per `thread_message_add`,
    nicht nochmal) und immer ohne Reasoning-Markup
    (`LlmResponseSanitizer.stripUnconditional`, auch ein verwaistes
    `</think>`), weil der Thread nach außen geht. `thread_message_add`
    bleibt für Zwischenstände. Anlass Live-Test: Antworten, die das Modell
    als Klartext schrieb — der natürliche Turn-Abschluss —, erreichten
    niemanden; die Reminder-Leiter fing das erst nach Minuten.

  **Abschluss: die Gegenstelle beendet das Gespräch.** Antworten oder eine
  erledigte Aufgabe beenden es nicht; der Kopf archiviert nur auf ein
  Abschiedssignal der Gegenstelle (oder `<thread-conclude>`), alles andere
  schließt der Inaktivitäts-Sweep. Live beobachtet: ein Kopf, dem „wenn die
  Sache erledigt ist, archivieren" gesagt wird, archiviert nach der ersten
  Antwort — die nächste Frage läuft dann in „conversation archived".

  Das Recipe `trillian-head-<nature>` pinnt nur Engine, Nature und Modell
  und klassifiziert die worker-deferred gebauten Thread-Tools mit
  `allowedToolsAdd` auf *primary* (dasselbe Muster wie adams Loop-Recipe).
- **Ein Kopf pro Thread, im Hub, in der Loop-Session.** Der Join ist der
  `engineParams`-Marker `trillianHeadThread`. Name `trillian-head-<threadId>`,
  für jeden weiteren Kopf desselben Threads `-2`, `-3`, … — Namen sind pro
  Session eindeutig, **auch für CLOSED-Prozesse**; ein Thread, dessen Kopf
  gestorben ist (Force-Stop, Absturz, Thread wieder geöffnet), bekommt so
  einen neuen statt einer ewigen Kollision. Der Name ist deterministisch aus
  dem Session-Stand: zwei Pods, die denselben Thread gleichzeitig bedienen,
  kollidieren am Unique-Index, der Verlierer liest neu und übernimmt den
  Kopf des Gewinners — der Beitrag in der Hand geht nicht verloren.
  Kopf-Limit pro Trillian (`TrillianNature.headLimit()`, Default 5) begrenzt
  parallele Gespräche — die Exposure-Config kann es senken, nie anheben (es
  ist die Schranke gegen Kosten und Thread-Flut); Kopf-Modell-Gate wie das des Loops
  (`trillian.allowed-models`).
- **Task-Rückfluss: Ergebnisse gehen an den Auftraggeber.** `task_enqueue`
  trägt die eigene Process-Id als `replyTo` — außer sie ist der Peer des
  Loops (Control): dessen Ergebnisse gehen ohnehin dorthin. Der Loop zeichnet
  die Zuordnung beim Drain auf (`engineParams.taskReplies`);
  `task_complete`/`task_failed` verbrauchen sie, `task_needs_input` liest
  sie nur (die Aufgabe ist nicht zu Ende, ihr Ergebnis muss den Kopf noch
  finden). Ein Kopf bekommt das Ergebnis als `<process-event>` (mit vollem
  `result`/`reason`) und schreibt es in den Thread. Schließt ein Kopf,
  nimmt er die Adressen, die noch auf ihn zeigen, mit — ein spätes
  Ergebnis fällt dann an den Peer zurück.
- **Schreibdisziplin auf `engineParams` des Loops.** Zwei Lanes schreiben
  denselben Prozess: der Loop (`taskReplies`) und Control (`attributes` via
  `user_attr_*` / `//trillian attr`). Beide schreiben deshalb **nur einzelne
  Einträge atomar** (`ThinkProcessService.setEngineParamEntry` —
  `$set`/`$unset` auf `engineParams.<key>.<entry>`), nie die ganze Map
  zurück; ein Ganz-Map-Write würde die Änderung der anderen Lane zurückrollen.
- **Kopf und Thread enden zusammen.** Der Sweep (`TrillianHeadSweepTick`,
  Home-Pod des Hubs, Standardtakt 60 s) ist die **eine** Schließ-Stelle für
  Köpfe: Ein Thread, der archiviert ist (vom Kopf selbst, von der
  Gegenstelle, von einem Menschen, vom Sweep), nimmt seinen Kopf mit —
  bewusst **nicht** per Archiv-Event, denn der Kopf, der im Turn archiviert,
  würde mitten im Turn geschlossen. Dazu die mechanischen Enden:
  Unbeantwortete Beiträge bekommen nach `vance.trillian.head.reminder-after-ms`
  (Default 5 min) eine Nachrunde (`reminder=true`), nach `fallback-after-ms`
  (Default 1 h) einen festen Fallback-Beitrag; das Message-Limit schließt bei
  ~480 mit Nudge und ~495 mechanisch (harte Wand bleibt `MAX_MESSAGES` = 500);
  **Leerlauf** schließt der Sweep mit Abschieds-Beitrag: nichts geschuldet
  (die letzte Nachricht ist vom Trillian), der Kopf läuft nicht
  (RUNNING/INIT), keine seiner Aufgaben ist im Loop offen (`taskReplies`),
  und seit der letzten Aktivität — letzter Beitrag oder letzter Kopf-Turn,
  je nachdem, was später war — ist das Fenster abgelaufen
  (`vance.trillian.head.idle-ms`, Default 1 h; pro Trillian `idleMinutes` in
  der Exposure-Config). Gemessen am Kopf, nicht nur am Thread: wer eine
  Stunde arbeitet oder auf seinen Loop wartet, ist nicht leer, auch wenn
  niemand schreibt. Ein geschuldeter Beitrag läuft erst durch Nachrunde und
  Fallback; dessen Post startet das Fenster. Köpfe haben keine
  Weckruf-Tools — Termine sind Sache des Loops.
- **Gespräche ohne Kopf.** Ein offener Thread mit unbeantwortetem Beitrag
  und ohne lebenden Kopf (beim Eingang am Kopf-Limit oder Modell-Gate
  abgewiesen, Kopf gestorben, Beitrag kam, während der Loop lag — auch ein
  unbeantworteter Body-only-Opener) wird pro
  Runde erneut zugestellt — ein frei gewordener Platz holt ihn ab. Gelingt
  das bis zum Ende des Reminder-Fensters nicht, lehnt der Sweep im Thread ab
  („kann dieses Gespräch gerade nicht annehmen, bitte später erneut") — die
  Gegenstelle wartet nie auf Stille; schreibt sie wieder, beginnt es von vorn.
- **`headConcluded`: einmal pro Gespräch, mit der echten Ursache.**
  `COMPLETED` (Kopf oder Mensch archiviert), `LIMIT`, `INACTIVITY`,
  `ACCOUNT_ENDED`. Beendet der Sweep ein Gespräch mit Kopf, legt er die
  Ursache **vor** dem Archivieren als Override-Marker (`headConclusion`) an
  den Kopf; die Schließ-Runde liest sie und meldet. Ein Gespräch ohne Kopf
  hat keine Schließ-Runde und meldet beim Beenden direkt. Ein Thread, an dem
  der Trillian nie beteiligt war (kopflos, von Hand archiviert), meldet
  nichts.
- **Trillian-Ende archiviert offene Gespräche mit.** Der Lifecycle-Hook
  schließt für MultiHead-Naturen jeden offenen Conversation-Thread mit
  Abschieds-Beitrag, bevor Account und Hub fallen — die Gegenstelle soll
  nicht in einen Thread schreiben, den niemand mehr liest. Die Köpfe sind da
  schon mit der Kaskade der Loop-Session gestorben (ohne Schließ-Runde),
  deshalb meldet dieser Pfad `ACCOUNT_ENDED` selbst, einmal pro Thread. SingleHead-Threads
  sind menschliche Angelegenheiten und bleiben unberührt.
- **Köpfe sind keine Task-Worker** (`listTaskWorkers` filtert sie): sie sind
  der Trillian im Gespräch, nicht der Trillian bei der Arbeit.
- **Abgrenzung zu `inbox_unread`:** das ist SingleHead-Verhalten (adam §7).
  Der Loop einer MultiHead-Nature hat weder Thread-Tools noch Thread-
  Findings — ein Thread, der bei Kopf und Loop ankäme, würde zweimal
  beantwortet.

## 7. Cross-Project-Mechanik

Trillian-User kann Worker in fremden Projekten spawnen via
`cross_process_create(projectId, …)`. Mechanik:

1. Tool validiert: `projectId` existiert im Tenant + ist nicht
   SYSTEM.
2. Tool dispatcht über `ActionExecutorRegistry` mit `TriggerContext.
   sessioned(tenantId, projectId=ZIEL, …)` — überschreibt
   `ctx.projectId()` im Action-Pfad.
3. `SpawnActionExecutor` ruft `ThinkProcessService.create` mit
   `projectId=ZIEL`. Voraussetzung: Engine muss
   `allowsCrossProjectSpawn=true` deklarieren — Trillian-User tut's.
4. Spawned Worker hat `process.projectId=ZIEL`,
   `process.sessionId=Trillian-User-Session.id`.

**Anders als Eddie:** Eddie's `DELEGATE_PROJECT`/`STEER_PROJECT`
laufen über structured-action-schema und erzeugen eine NEUE Session
im Ziel-Projekt. Trillian's `cross_process_create` ist ein direktes
Tool ohne structured-action-Trichter, und der Worker landet in
Trillian's eigener Session mit projectId-Override — kein neuer
Session-Lifecycle pro Task. Folge: weniger Sessions im Tenant, alle
Worker eines Trillian unter einer Session zusammenhalten,
parallelisierbar.

## 8. Bootstrap

`TrillianSessionBootstrapper` wird von `SessionChatBootstrapper`
aufgerufen, nachdem der Chat-Process erzeugt wurde, und — weil der Loop
fluid ist (D1) — am Kopf jedes Control-Turns und jedes `//trillian`-
Kommandos (`ensureUserLoop`). Trigger:
`process.thinkEngine == "trillian-control"` (Nature-agnostisch).

**Serialisiert pro Control-Prozess, clusterweit:** ein Bootstrap-Lease
(`trillian_wakeup_claims`, `lease/bootstrap/<tenant>/<controlId>`, TTL
2 min für tote Halter). Wer den Lease nicht bekommt, überlässt den Bau dem
Halter. Unter dem Lease wird der Control-Prozess **frisch gelesen** — eine
Kopie von vor dem Warten trüge die Verdrahtung nicht, die der Halter
inzwischen geschrieben hat.

Sequenz — alles, was ablehnen kann, **vor** dem Minten:

1. **Kill-Switch** `trillian.enabled` (§6b). Aus → Loop unterdrückt,
   nichts angelegt.
2. Nature aus `controlProcess.engineParams.nature` (Default `void`).
3. Account **adoptieren oder einen Namen wählen**. Trägt ein Process
   dieser Session einen `trillianUserName` und existiert der Account noch,
   wird er wiederverwendet (Reaktivierung, Neubau des fluiden Loops).
   Sonst ein frischer Name **`_trillian-<nature>-<instance>`** (vier
   Zufallsziffern; frei heißt: kein Account **und kein Hub** dieses
   Namens — ein unvollständig gefegter Hub würde sonst vererbt). Nur
   wählen, noch nichts schreiben.
4. User-Recipe (`params.userRecipe` oder `trillian-user-<nature>`) via
   `RecipeResolver.applyDefaulting` auflösen.
5. **Modell-Gate** `trillian.allowed-models` (§6b): Modell aufgelöst im
   künftigen Hub, Allowlist über Hub → Control-Projekt → `_tenant`.
   Abgelehnt → Loop unterdrückt, einmal angesagt, **nichts gemintet**.
6. Engine des User-Recipes auflösen.
7. **Minten** (nur bei frischem Namen): `createServiceAccount`, Titel
   `Trillian <nature>-<instance>`; der Name wird **sofort** auf den
   Control-Prozess geschrieben — scheitert danach etwas, adoptiert der
   nächste Versuch diesen Account statt einen weiteren zu münzen.
8. **Hub** `ensureHome` → `_user__trillian-<nature>-<instance>`; nach dem
   Anlegen des Loops `ownerRequired` neu ableiten (ein lebender Loop ist
   wartende Arbeit) und den Hub hier platzieren (`bring`; hält ihn schon
   ein anderer Pod, weckt der).
9. **Autorität seeden** — `RoleBootstrap.grantProjectMember(tenant,
   controlProject, account)`, bei **jedem** Bootstrap (idempotent; ein
   Versuch, der zwischen Mint und Seed starb, hinterlässt sonst einen
   Account ohne Recht). Scope bewusst nur das Control-Projekt; weitere
   Projekte per Antrag (§13). **MEMBER, nie ADMIN** (seit 2026-10-14): ein
   Trillian arbeitet im Projekt seines Menschen, er verwaltet es nicht —
   ADMIN hieße Mitglieder vergeben und `_vance/` umschreiben, und ein
   Trillian wird von Agenten gesteuert, ab Exposure auch von Gegenstellen.
   Re-Seeden senkt das ADMIN, das frühere Versionen geseedet haben; einen
   bewusst von einem Menschen gesetzte Rolle lässt es stehen. Auf
   seinem eigenen Hub ist der Trillian als Service-Account ebenfalls MEMBER
   ([permission-system](permission-system.md) §3.1) — seine Stores (Attribute, Journal, Schedules)
   schreiben als `WriteReason.SYSTEM`.
10. Loop-Session im **Hub** — Owner = Account-**Name**, Profile
    `headless`, `system=true`, Daemon-Lifecycle.
11. Primary Process `trillian-user-loop`, `parentProcessId =
    controlProcess.id` (cross-session parent); getragene Attribute
    (`carriedWorkerAttributes`, sonst `Nature.initialAttributes`).
    Scheitert der Create am Doppel-Prozess, wird die eben angelegte leere
    Session wieder gelöscht.
12. Verdrahtung in `engineParams` beider Processes (`peerProcessId`,
    `peerSessionId`, `trillianUserName`).
13. **Identität im Control-Chat ankündigen** — persistente ASSISTANT-
    Zeile mit Account-Name und Hub. Best-effort.
14. User-Process auf eigener Lane starten.

**Neubau des fluiden Loops** (`ensureUserLoop`): ist Loop-Prozess oder
-Session tot, werden die Attribute des alten Loops geparkt und die
Verdrahtung entfernt — **in einem** Schreibvorgang (zwei Schreibvorgänge
aus derselben Kopie hatten die geparkten Attribute wieder gelöscht) —, dann
läuft die Sequenz oben mit Adoption. Fehler hier lassen den Control-Turn
nicht auf `RUNNING` hängen; `//trillian` nennt bei unterdrücktem Loop den
Grund.

## 9. Cleanup-Lifecycle

**Lebensdauer = Control-Session (D1).** `TrillianSessionLifecycleHook`
(§9a) entfernt den Trillian beim **Schließen und beim Löschen** der
Control-Session vollständig, in dieser Reihenfolge:

1. Loop-Session schließen (`closeWithCascade`) — die Prozesse laufen *als*
   der Account und müssen vor ihm enden.
2. Gespeicherte Attribute der Nature verwerfen (`accountDiscarded`).
3. Rollen einziehen (`RoleBootstrap.revokeAll`) — eine Rolle darf ihr
   Subjekt nicht überleben, auch wenn der Account schon weg ist.
4. **Alle offenen Sessions des Accounts schließen** — auch die per
   `session_open` in fremden Projekten (§6d).
5. **Hub fegen** über `TrillianHubSweeper` (`UserHubSweeper`-SPI): lebende
   Sessions des Hubs schließen, dann **jeden `ProjectDataHandler`** auf
   dem Hub laufen lassen, das Projekt-Dokument erst danach und nur, wenn
   alle durchkamen. Nur das Projekt-Dokument zu löschen (früher:
   `ProjectService.deleteUserHub`) ließ Schedules, Ziele, Settings,
   Loop-Session und Chat unter dem Hub-Namen liegen — geerbt vom nächsten
   Trillian gleichen Namens. Der Sweeper ist die **benannte Ausnahme** zu
   „das Brain ruft keine Wartungs-Handler": Gate ist das Schließen der
   Session durch den Menschen, eng durch die **Form** (er verweigert alles
   außer `_user__trillian-…`).
6. **Account löschen** — nur wenn der Hub weg ist. Sonst bleibt er als
   Namensreservierung stehen, bis ein erneuter Lauf (oder `user delete`)
   den Hub fertig fegt.

Archivieren der Control-Session pausiert nur (Account und Hub bleiben,
§9a). Das Ende eines Trillian über **Projekt-Löschung** (anus
`project delete`) läuft über `TrillianProjectDataHandler` (Order 50): er
fegt pro Account zuerst dessen Hub über denselben `UserHubSweeper` (in der
Shell implementiert über `ProjectMaintenanceService.deleteUserHub`) und
löscht den Account nur, wenn der Hub weg ist — sonst bleibt der Account,
der Handler meldet den Lauf als unvollständig, und `user delete` auf dem
Account ist der Reparaturweg.

### 9a. Session-Lifecycle-Kaskade

Der Process-Status ist der falsche Aufhänger für etwas, das an der
**Session** hängt: Jeder Pfad, der eine Session beendet, ohne genau
diesen Process auf CLOSED zu setzen, umging die Aufräumarbeit
lautlos — ein gelöschtes Control ließ die Worker-Session mitsamt
ChatMessages, Processes und Memories als Hülle zurück (unsichtbar, weil
`system=true`).

`TrillianSessionLifecycleHook` implementiert deshalb den generischen
[`SessionLifecycleHook`](session-lifecycle.md) und zieht die
Worker-Session mit:

| Control | Worker-Session | Service-Account |
|---|---|---|
| geschlossen | geschlossen | **gelöscht**, Hub gefegt (§9) |
| archiviert | **archiviert** | **bleibt** (mit Hub) |
| reaktiviert | alte gelöscht, neue gebaut | **derselbe** (Adoption, §8) |
| gelöscht | **hart gelöscht** | gelöscht, Hub gefegt |

Die Loop-Session selbst ist **fluid**: wird sie geschlossen oder
archiviert, ohne dass die Control-Session endet, baut der nächste
Control-Turn sie mit demselben Account neu (§8) — ihr Ende entfernt
nichts.

**Attribute reisen mit.** Sie liegen in den `engineParams` des
Worker-**Processes** (§10a) — Mongo-persistent, überstehen also Neustart,
Pod-Wechsel und die Archivierung selbst. Nur das Reaktivieren löscht die
alte Worker-Session und damit ihren Träger. Der Hook rettet sie deshalb
vorher auf den geschlossenen Control-Process
(`engineParams.carriedWorkerAttributes`), und der Bootstrap setzt sie beim
Adoptieren auf den neuen Worker — und räumt den Zwischenspeicher wieder
ab, damit keine veraltete Persona wiederaufersteht.

**Der Account überlebt die Archivierung** — archiviert heißt weggelegt,
nicht weggeworfen. Ein Trillian, der mit anderer Identität, ohne
Attribute und ohne Rechte zurückkommt, ist nicht zurückgekommen.
Kehrseite: Ein archivierter Trillian hält seine Projekt-Mitgliedschaften
weiter, obwohl sie niemand nutzt (sichtbar über `role_list`); wer
sie zurückholen will, **löscht** die Session statt sie zu archivieren.

**Rekursionsschutz über die Engine, nicht über die Verdrahtung.** Der
Hook wird nur auf einer Session tätig, die einen Process mit der Engine
`trillian-control` hat. Die Verdrahtung taugt dafür nicht: **beide**
Seiten tragen `peerSessionId`, jeweils auf die andere zeigend (der
Bootstrap setzt sie in §8 Schritt 6 auf Control *und* User-Loop). Wer
darauf keyt, schickt das Löschen zwischen den zwei Sessions hin und her,
bis der Stack voll ist — beobachtet als `StackOverflowError` beim ersten
Reactivate — und lässt unterwegs die Worker-Seite den gemeinsamen
Service-Account löschen, weil auch `trillianUserName` auf beiden steht.

Ephemeral bleibt Nature `void` insofern, als der Account an *seine* Session
gebunden ist — über deren Ende hinaus existiert er nicht. Über
Brain-Neustarts, Pod-Wechsel und Archivierung hinweg bleibt er
dagegen erhalten (§10b).

## 10. ProcessEvent-Persistenz

Beide Engines (`TrillianControlEngine`, `TrillianUserEngine`)
persistieren **alle** nicht-UserChatInput SteerMessages
(ProcessEvent, Reply, ToolResult, ExternalCommand) als USER-Rolle in
`ChatMessageDocument`. Hintergrund:

Ohne Persistenz lebt eine ProcessEvent nur im aktuellen Lane-Turn
(als extras-Liste). Nach natural-stop verschwindet sie. Bei
Multi-Turn-Korrelation — task_request (Turn N) ↔ worker-reply
(Turn N+M) — kann der LLM den `taskId` im N+M nicht mehr finden.
Persistierung macht das XML-gerenderte Event-Markup zum dauerhaften
Bestandteil der Chat-History, die der LLM in jedem Turn als Kontext
sieht.

`SteerMessage.Reply` (Worker-natural-stop) und
`SteerMessage.ProcessEvent` (terminale DONE/FAILED) werden
unterschiedlich gerendert (`<worker-reply …>` vs.
`<process-event type="done" …>`) — beide werden im
Trillian-User-Prompt als gültige Task-Result-Signale erklärt.

## 10a. Trillian-User-Attribute (free-form)

Control kann via `user_attr_set(name, value)` beliebige
Key-Value-Paare auf dem Trillian-User-Loop-Process setzen. Storage:
`process.engineParams.attributes` (`Map<String, Object>`) — zur
Laufzeit für **jede** Nature, auch für `adam`. Was die Naturen
unterscheidet, ist die **Haltbarkeit** (§10a, „Haltbarkeit").

Die aktive `TrillianNature` entscheidet wie die Attribute interpretiert
werden. Nature `void` macht beides:

- **`userPromptAddendum(process)`** — rendert
  `process.engineParams.attributes` (= die eigenen Attribute der
  User-Loop) als Markdown-Block in den User-Loop-Prompt.
- **`controlPromptAddendum(process)`** — folgt
  `process.engineParams.peerProcessId` zur User-Loop und rendert
  **dieselben** Attribute auch im Control-Prompt.

Damit verhalten sich Control + User-Loop **konsistent**: setzt der
Mensch via `user_attr_set(persona="witziger Schwabe …")`, redet
sowohl Control's Chat-Antwort als auch alle gespawnten Worker im
Stil dieser Persona. Storage bleibt single-source-of-truth auf der
User-Loop; Control liest cross-process per Peer-Lookup.

**Schreiben nur eintragsweise.** `user_attr_set`/`_clear` und
`//trillian attr` schreiben jedes Attribut als einzelnen atomaren Eintrag
(`engineParams.attributes.<key>`, `ThinkProcessService.setEngineParamEntry`),
nie die ganze `engineParams`-Map zurück: der Loop schreibt in denselben
Prozess von seiner eigenen Lane (`taskReplies`, §6f), und ein Ganz-Map-Write
der einen Seite rollte die Änderung der anderen zurück. Die Nature bekommt
in `attributesChanged` die Map so, wie sie nach dem Write in Mongo steht.

Render-Beispiel (gleiches Markup auf beiden Seiten, nur ein Wort
Kontext anders):

```markdown
## Attributes (currently active on this Trillian)
- **persona:** witziger Schwabe der nur Schwäbisch redet
- **language:** Deutsch
- **tone:** sachlich
```

Nature-A+ können dieselbe Map als typisiertes Persona-Schema lesen
(Traits-Vektor, Mode-Default, Token-Budget-Hint), als Memory-Cascade-
Quelle für Reflexion-Phasen, oder als Routing-Hint für Sub-Worker-
Recipe-Wahl. Die Konvention der Attribut-Namen liegt beim Control-
LLM — Nature-Doku empfiehlt well-known names pro Nature. Und ja:
Nature-A kann **anders entscheiden** ob Control die Attribute auch
sehen soll (z.B. wenn Control statt selbst zu antworten nur noch
delegiert) — der Hook ist überschreibbar.

Tools: `user_attr_set` / `user_attr_clear` / `user_attr_list`,
alle engine-role-gated auf `trillian-control`. API:
`TrillianInternalApi.setPeerAttribute` /
`clearPeerAttributes` / static `readAttributes(process)`.

### Nature-spezifisch: Haltbarkeit, Charakter, Reflexion

Wie eine Nature mit den Attributen umgeht, ist ihre Entscheidung und
nicht die des Frameworks. Nature `void` hält sie in `engineParams`, wo sie mit
den Process-Zeilen sterben. Nature-A `adam` gibt jedem Trillian einen
Charakter mit, legt die Attribute als Dokument ab und führt ein
Reflexions-Journal — alles über die Hooks unten, ohne dass die Engine
davon weiß.

Vollständig beschrieben in **`specification/public/trillian-nature-adam.md`**.

Die Hooks, die das Framework dafür anbietet:

| Hook | Wer ruft | Wozu |
|---|---|---|
| `callName(attributes)` | Bootstrap (Begrüßung) | Rufname, Default `"Trillian"` |
| `initialAttributes(tenant, project, account)` | Bootstrap, wenn nichts übergeben wurde | Startwerte für einen frischen Worker-Loop |
| `attributesChanged(worker, attributes)` | `TrillianInternalApi` nach jeder Mutation | Haltbarkeit herstellen |
| `taskConcluded(worker, taskId, outcome, summary)` | `dispatchTaskEvent`, nur `done`/`failed` | Aus einem Abschluss lernen |
| `accountDiscarded(tenant, project, account)` | `TrillianSessionLifecycleHook`, vor der Account-Löschung | Alles freigeben, was unter dem Namen liegt |
| `controlPromptAddendum` / `userPromptAddendum` | Beide Engines pro Turn | Prompt-Überlagerung |
| `headSystemAddendum(head)` → `headPromptAddendum(head)` | Kopf-Engine pro Turn (nur MultiHead, §6f) | Persona + Nature-Text im Kopf |
| `headConcluded(tenant, account, thread, cause)` | Kopf-Sweep / Trillian-Ende (§6f) | Einmal pro beendetem Gespräch |
| `beforeControlTurn` / `afterControlTurn` / `beforeUserTurn` / `afterUserTurn` | Beide Engines | Turn-Lifecycle |

`attributesChanged` hängt bewusst am **Mutations-Trichter** in
`TrillianInternalApi`, nicht an den Tools: `user_attr_set` und
`//trillian attr set` teilen sich diese API, und eine Nature, die nur von
einem der beiden erführe, wäre schlimmer als eine, die von keinem erfährt.
Dasselbe gilt für `taskConcluded` und `dispatchTaskEvent`. Alle Hooks
schlucken Fehler — der maßgebliche Schreibvorgang ist zu diesem Zeitpunkt
schon passiert.

## 10b. Resilience: Pod-Restart, Cross-Pod-Move, Suspend

Trillian ist persistent in Mongo (Session/Process-Documents,
ChatMessage-History, Engine-Inbox-Messages, engineParams.attributes).
In-Memory ist nur die Lane-Queue + das Foot-WS-Binding der
Control-Session — beides ist beim Boot rekonstruierbar.

**Der Loop lebt im Hub, und der Hub hat einen Home-Pod** (seit
2026-10-13 — D2 „kein Home-Pod" ist revidiert, Plan
`planning/user-hub-home.md`). Der Hub `_user__trillian-…` wird wie jedes
Projekt über eine Lease platziert:

- **Platzierung:** ein lebender Loop ist wartende Arbeit —
  `TrillianOwnerRequirement` meldet ihn an `ProjectOwnerRequirementService`
  (`ownerRequired`), Distributor und Boot-Pull halten den Hub damit auf
  einem Pod. Neu abgeleitet beim Bootstrap und beim Schließen des Loops.
- **Wecken:** `TrillianHeartbeatTick` weckt nur die Loops in Hubs, die
  sein Pod hält (`findRunningByHomePodId` + eine indizierte Abfrage der
  lebenden Loops, `engine_status_idx`). Ob ein Termin oder Self-Check
  fällig ist, steht am Prozess (`engineParamOverrides`) — stirbt der
  Halter, platziert der Distributor den Hub neu, und dessen nächste Runde
  findet den Loop noch fällig.
- **Turn:** der Turn-Lease (§4.2) hält den Loop clusterweit auf einem
  Turn; die Lane serialisiert nur pro Pod.
- **Bau:** der Bootstrap-Lease (§8) hält den Neubau des Paars auf einem
  Pod.

Die **Control-Session** folgt weiter dem Home-Cluster ihres Projekts.

**Suspend-Verhalten:** Trillian läuft daemon-style — die Control-Recipes
(`trillian-void.yaml`, `trillian-adam.yaml`) setzen explizit
`onIdle: NONE`, und `TrillianSessionBootstrapper` pinnt dieselbe
Daemon-Policy explizit auf die User-Session via
`SessionService.applyLifecycleConfig`. Damit:

- Async `task_done`-Events vom User-Loop werden auch dann verarbeitet
  wenn der Mensch gerade nicht aktiv chattet
- Control wartet beim Reconnect nicht erst auf Resume-Cascade
- Sweeper (`SessionIdleSweeper`) skippt NONE-Sessions automatisch

`onSuspend: KEEP` mit Default `suspendKeepDurationMs: 24h`. Bei
expliziter Suspend-Aktion (z.B. via `process_pause`) gibt es 24h
Frist bevor der Suspend-Sweeper schließt — genug Puffer für längere
Auszeiten.

**Cross-Project-Worker beim Pod-Move:** Worker-Process hat
`process.projectId = Ziel-Projekt`, der Pod der dieses
Ziel-Projekt claimt fährt die Lane. Wenn Trillian-User-Session in
Projekt A liegt (Pod 1) und Worker für Projekt B spawned (Pod 2),
ist das normaler Vancetope Cross-Pod-Betrieb — `EngineMessageRouter`
routed ProcessEvents zwischen den Pods.

## 11. Worker-Termination und `enrichWithLastReply`

Frankie in worker-mode überspringt bei tool-terminate seinen
normalen `persistAssistantReply`-Pfad — daher müssen Worker, die
über `trillian_done` terminieren, die Summary **selbst** in
`chatLog` schreiben. `TrillianDoneTool` macht das vor dem Return
des `_terminate=true`-Result:

1. Aktueller Process aus `ctx.processId()` lookuppen
2. Summary als ASSISTANT-Message in `ChatMessageDocument` appenden
3. Result-Map mit `_terminate=true` + summary zurückgeben

Damit findet `ParentNotificationListener.enrichWithLastReply` die
Summary und hängt sie an das DONE-ProcessEvent. Trillian-User
bekommt die echte Summary statt des generischen „Child process X
status=done".

**Der zweite Ausgang: `trillian_ask`.** Auch er verlässt den Turn über
`_terminate`, aber `TrillianWorkerEngine.onWorkerTerminate` sieht den
Marker `trillianAskPending` und parkt den Worker **IDLE** statt ihn zu
schließen (§4.3). Weil der `_terminate`-Pfad niemanden benachrichtigt,
stellt `TrillianAskTool` die Frage selbst zu: ASSISTANT-Message in den
`chatLog` und `emitReply` — derselbe Kanal wie ein natural-stop, sodass der
Loop die bekannte `<worker-reply>`-Form sieht —, dazu eine Quittung als
USER-Message in der Historie des Workers (sonst stellt das Modell die Frage
im nächsten Turn erneut).

## 12. Vancetope-Core-Anpassung — `ThinkEngineService.newContext`

Vor Trillian las `ThinkEngineService.newContext()` den `projectId`
für den `ToolInvocationContext` immer von der Session
(`session.getProjectId()`). Für Cross-Project-Worker
(`process.projectId != session.projectId`) führte das dazu, dass
Tools wie `doc_*` / `file_*` immer auf dem Session-Projekt
operierten, nicht auf dem Worker-Projekt.

Fix (Trillian-Vorbedingung, generell gültig):

```java
String processProjectId = process.getProjectId();
String projectId = (processProjectId != null && !processProjectId.isBlank())
        ? processProjectId
        : session.getProjectId();
```

Process-projectId hat Vorrang. Risikolos für nicht-cross-project
Engines (dort sind beide gleich). Eddie's `DELEGATE_PROJECT` ist
unbetroffen, weil dort ohnehin eine neue Session im Ziel-Projekt
erzeugt wird.

## 13. Begrenzungen Nature `void`

Bewusst ausgeklammert (kommt ab Nature-A; was `adam` davon bereits
einlöst, ist markiert):

- **Persönlichkeit** (Traits, Prinzipien)
- **Reflexions-Phasen** (leicht / voll / Error-Analysis / periodisch) —
  eine einfache Form in Nature-A `adam` gebaut (eine Zeile pro
  Abschluss, Erfolg wie Fehlschlag); die Staffelung nach Typ ist offen
- **Mode-Switch** Low/High/Sleep mit Cadence-Tiering
- **Token-Budget** Soft/Hard mit Setting-Cascade
- **Plan-Revision** / Correction-Check zwischen Sub-Goals
- **Trillian-User-Persistenz** über Session-Destroy hinaus — für
  Attribute in Nature-A `adam` gelöst (siehe deren Spec), für den Rest
  offen
- **Automatische Cross-Project-Rechte** für `_trillian-*`. Der Bootstrap
  macht ihn MEMBER **genau eines** Projekts (dem der Control-Session, §8
  Schritt 9); `cross_process_create` in ein fremdes Projekt läuft ohne
  Freigabe in ein DENY. Das bleibt so — ein ephemerer, LLM-gesteuerter
  Account kann sich Rechte nicht selbst geben (sonst Selbst-Eskalation).
  Der Weg dorthin ist seit 2026-08-10 die **explizite Freigabe**:
  `user_project_request(projectId, reason)` (control-role-gated) stellt
  einen Antrag, den ein Administrator des Zielprojekts über die Inbox
  genehmigt — erst dann greift `allowsCrossProjectSpawn=true` (§7)
  praktisch. Der generierte Account-Name bleibt dabei intern; das Tool
  füllt Subject und Rolle (MEMBER) selbst. Mechanik:
  `planning/archive/permission-request-inbox.md`.
- **Selbst-Evolution** von Traits zwischen Runs
- **Cortex-Right-Panel-Darstellung** für Trillian-User-Status

Diese Punkte schlagen sich in Nature-A+ als Override der
`TrillianNature`-Hooks nieder — kein neuer Engine-Bau nötig.

## 14. Tenant-Setup & Discovery

Bundled-Default-Recipes (in der Cascade unter
`vance-brain/src/main/resources/vance-defaults/_vance/recipes/`):

- `trillian-void.yaml` — Nature `void` Control (`listed`)
- `trillian-user-void.yaml` — Nature `void` User-Loop
- `trillian-operator.yaml` / `trillian-user-operator.yaml` — Nature `void`,
  Arbeitsweise „operator" mit `foreign_*`-Tools (§6e)
- `trillian-worker-void.yaml` — Nature `void` Worker
- `trillian-adam.yaml` — Nature `adam` Control (`listed`)
- `trillian-user-adam.yaml` / `trillian-worker-adam.yaml` /
  `trillian-adam-reflect.yaml` — die adam-Familie
- `trillian-colin.yaml` / `trillian-user-colin.yaml` /
  `trillian-worker-colin.yaml` — die colin-Familie (Control `listed`,
  Loop **ohne** Thread-Tools, §6f)
- `trillian-head-colin.yaml` — der Gesprächskopf (§6f), `listed: false`:
  nie von Menschen gepickt, vom Head-Service nach Namen gespawnt

Foot-Start:

```bash
java -jar vance-foot.jar --recipe trillian-void     # Nature `void`
java -jar vance-foot.jar --recipe trillian-adam     # Nature `adam`
```

Brain-Logs beim Bootstrap zeigen Identitäts-Vergabe + Session-Pair:

```
Minted Trillian service-account '_trillian-<nature>-<instance>' for control session '…'
Trillian user-session created id='…' owner='<trillian-id>' project='…'
TrillianUser.start tenant='…' session='<user-session>' id='<user-process>'
Bootstrapped Trillian pair: control id='…' session='…' / user id='…' session='…' trillianUser='_trillian-<nature>-<instance>'
```

## 15. Referenzen

- `planning/archive/trillian-engine.md` — Designprozess-Historie (v1
  Sibling-Processes → v2-Pivot zu Zwei-Sessions, Diskussion der
  Eddie-Wiederverwendung, Cross-Project-Pattern-Entscheidung,
  Stille-Post-Analyse). Bleibt als Designnotiz; diese Spec ist
  authoritative.
- `planning/archive/trillian-next-gen.md` — Trillian Next-Gen: Home, Identität,
  Modell-Gate, Termine, Sessions (A1–A6, D1–D10).
- Manuals `_vance/manuals/trillian-schedules.md` und
  `_vance/manuals/trillian-sessions.md` — Doktrin des Loops für §6c/§6d.
- `specification/public/trillian-nature-adam.md` — Nature-A `adam`:
  Charakter, haltbare Attribute, Reflexions-Journal, Worker-Episoden.
- `specification/public/think-engines.md` — Engine-Registry,
  `allowsCrossProjectSpawn`, Lifecycle-Kontrakt.
- `specification/public/frankie-engine.md` — Worker-Loop-Pattern,
  `_terminate`-Konvention, ParentNotificationListener.enrichWithLastReply.
- `specification/public/eddie-engine.md` — Cross-Project-Pattern via
  structured-action-schema; Trillian wählt bewusst einen anderen Weg.
- `specification/public/recipes.md` — Recipe-Cascade, `allowedToolsAdd` vs.
  spawn-time-membership.
- `specification/public/architektur-scopes-clients.md` — Session/Process-
  Scope-Hierarchie.
- `CLAUDE.md` Abschnitt „Think-Process / Scope Besonderheiten" —
  ProcessEvent, drainPending, Auto-Wakeup.
