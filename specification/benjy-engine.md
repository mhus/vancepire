# Vancetope — Benjy Think Engine

> **Benjy** ist die **iterative Orchestrierungs-Engine für kleine /
> lokale Modelle**. Sie trägt die Loop-Kontrolle in der **Engine**:
> Zustand, Verifikation, Retries und Eskalation sind deterministischer
> Code; das Modell wird nur an schmalen, schema-gebundenen Rändern
> gerufen — Entscheiden (interpret / route), Tun (ein frischer
> Ford-Worker pro Item), Bewerten (evaluate / reflect).
>
> Wo Frankie die **LM-Agency**-Variante ist (das Modell steuert den
> Loop selbst), ist Benjy die **Engine-Agency**-Variante für Setups,
> deren Modelle Loop-Disziplin nicht tragen können. Codename nach
> H2G2: Frankie und Benjy sind die beiden Labormäuse — zwei
> Coding-Worker, ein Geschwisterpaar.
>
> Design-Plan und -Historie (22 Entscheidungen mit Begründungen,
> verworfene Varianten): `planning/archive/benjy-engine.md`. Implementierung:
> `readme/benjy-engine.md`.
>
> Siehe auch: [think-engines](think-engines.md) | [frankie-engine](frankie-engine.md) | [ford-engine](ford-engine.md) | [light-llm-service](light-llm-service.md) | [recipes](recipes.md)

---

## 1. Rolle und Einordnung

| Engine | Agency | Modell-Annahme | Stop |
|---|---|---|---|
| `arthur` | LLM (konversationell) | groß — Hub trägt den Faden | nie DONE |
| `frankie` | **LM-Agency** — Modell steuert Loop | groß — Loop-Disziplin im Modell | natural / terminate / safety-net |
| `marvin` | Upfront-Plan-Tree | groß (PLAN-Call vorab) | DONE wenn Root abschließt |
| `vogon` | eingefrorener Plan, denkt nicht selbst | n/a (Urteile = gespawnte Worker) | Plan-Ende |
| **`benjy`** | **Engine-Agency, Übergänge LLM-validiert** | **klein/lokal — Disziplin in der Engine** | **DONE wenn Reflektions-Gate `achieved: yes`** |

**Use Cases:**

- **Iterative Aufgaben mit verifizierbarem Ergebnis** —
  `benjy-coding`: Item-Arbeit an Ford-Doer delegieren, mechanisch
  prüfen (Build/Test/Lint als Ground Truth), gegen Kriterien
  bewerten, am Ende gegen das Ziel reflektieren.
- **Setups ohne großes Modell**: alle Calls laufen klein — die
  Engine degradiert sauber (Menüwahl statt Planung, Retry statt
  Eskalation, mechanische Fallbacks statt Route-LLM).

**Drei Abgrenzungssätze** (die jeder Reviewer fragt):

- *Warum kein `benjy`-Recipe auf Frankie?* Weil Frankie LM-Agency
  hat: ein kleines Modell **entscheidet** weiterhin selbst, wo es
  überfordert ist. Der Unterschied ist strukturell (wo der Loop
  wohnt), nicht parametrisch — Engine vs. Recipe gilt hier richtig
  herum.
- *Warum nicht Marvin mit kleinem Modell?* Marvin braucht einen
  großen strukturierten PLAN-Call vorab — genau das, was kleine
  Modelle nicht zuverlässig können. Benjy interpretiert minimal
  (gebundene erste Charge, `maxInitialItems`) und dekomponiert
  inkrementell an Verzweigungen.
- *Warum nicht Vogon?* Vogon führt einen vorab geschriebenen,
  eingefrorenen Plan aus und denkt nicht selbst. Benjy denkt an den
  Übergängen (Route/Eval sind LightLm-Calls der Engine), seine
  Items sind Laufzeit-Daten. Kombination: Vogon-Phase kann
  `agent_task` mit Recipe `benjy-coding` Mikro-Iteration übergeben.

## 2. Kernprinzip

> **Frankie trägt die Loop-Kontrolle im Modell. Benjy trägt sie in
> der Engine.** Mechanik (Zustand, Verifikation, Retries, Eskalation)
> ist deterministischer Code; das Modell wird nur an schmalen,
> schema-gebundenen Rändern gerufen.

Konsequenzen:

- Jeder Controller-Call ist ein **LightLm-Single-Shot mit Schema**
  (`callForJson`, Jeltz-Retry-Loop) — kein Tool-Use, kein Spawn pro
  Urteil (im Gegensatz zu Vogon, wo jedes Urteil ein Worker ist).
- Jeder Doing-Call startet mit **jungfräulichem, winzigem Kontext**:
  ein Item pro Ford-Doer-Spawn; ein Retry ist ein **neuer** Spawn
  mit Fehlerkontext im Prompt, nie ein Re-Steer (Worker-History
  wächst nicht).
- **Zweistufige Evaluation**: mechanische Verifikation zuerst
  (Fakten, kein LLM), LLM-Eval nur für das Nicht-Mechanisierbare —
  und Doing klein/ billig (viele Calls), Eval groß erlaubt (wenige
  Calls; ein falsches Urteil verbrennt alle Ersparnisse).
- **„Gut gelöst" ist zu jedem Zeitpunkt eine prüfbare Liste** im
  Process-Doc: der Interpret-Call legt Goal-Deutung und
  Acceptance-Kriterien fest; alles Folgende wird daran gemessen.

## 3. Architektur: die Task-Queue ist der Zustand

Benjys Zustand ist eine **persistierte FIFO-Queue von Tasks** in
`engineParams.benjyState`; jeder LLM-Call, jeder Worker-Spawn, jeder
Check ist ein Task. Der Loop: `pop → dispatch → Result-Handler
enqueued Nachfolger`.

```
┌─ INTERPRET  LightLm: Goal → taskType, Kriterien, erste Item-Charge
├─ DO         Ford-Doer spawnen (async) → IDLE; Reply weckt die Lane
├─ CHECK      exec_run über WorkTarget (Ground Truth, kein LLM)
├─ EVALUATE   LightLm: Item-Result vs Kriterien → pass|fail|needs_change
├─ CLOSE      Mechanik: Item abschließen, Todos-Projektion
├─ REFLECT    LightLm: Ziel-Ebene — achieved? (Gate vor DONE)
├─ ROUTE      LightLm: NUR an Verzweigungen → Queue-Operationen
└─ DONE       Mechanik: Abschlusssynthese, closeProcess(DONE)
```

**Wo die Intelligenz sitzt:**

- **Happy-Path-Nachfolger sind Mechanik** — Chain-Template pro
  `taskType` (§4): `do → check → evaluate → close` für Coding usw.
  Eval-`fail` ist ein **mechanischer Retry** mit Fehlerkontext bis
  zum Versuchs-Cap — kein Route-Call.
- **Route feuert nur an Verzweigungen**: Check fehlgeschlagen,
  Item-Cap erreicht, neue Inbound-Message, Reflect-Gaps, Queue leer
  bei offenen Items. Route **emittiert Queue-Operationen**
  (`retry | split | revise | escalate | ask_parent | done | reset |
  blocked`), es gibt keinen abstrakten Aktionstyp.
- **Persistenz-Ordnung** (Crash-Konsistenz): jede Queue-Transition
  wird zuerst atomar in `benjyState` persistiert (ein Mongo-Doc),
  erst danach laufen Seiteneffekte (Todos-Projektion, Journal,
  Spawn). Queue und Items sind Autorität; Todos und Journal sind
  Projektionen und regenerieren aus dem nachgeholten
  Result-Handling. Stop/Restart jederzeit: Resume = weiterpoppen.

**Async-Grenzen**: Ein `do`-Task spawnt den Doer (parented an Benjy)
und beendet den Turn (Status IDLE). Die Antwort des Doers kommt als
`SteerMessage.Reply` über die Pending-Queue und weckt die Lane
(Auto-Wakeup); der Reply-Handler enqueued die Restkette des Items.
`ask_parent` parkt auf BLOCKED — die Frage läuft als ProcessEvent
zum Parent, die Antwort kommt als Steer zurück in den Drain.

**Inbound → Queue-Operationen** (zwei Ebenen, ein Übersetzungspunkt;
am Zyklus-Rand gedrained):

| Inbound | Queue-Operation |
|---|---|
| Erste User-Message (Goal) | Goal setzen, Interpret enqueued |
| Nachricht während des Laufs | Route-Task mit der Nachricht |
| Antwort auf `ask_parent` | Frage geleert, Route-Task mit der Antwort |
| Reply des in-flight Doers | Restkette enqueued, Doer geschlossen |
| Terminal-Event des Doers ohne Reply | Route-Task (Worker vor Antwort beendet) |
| Alles Übrige (ToolResult, PeerEvent …) | ignoriert (geloggt) |

## 4. Chain-Templates und Features

Die Verifikationsstufen gelten pro `taskType` (§4c-Klassifikation —
der Interpret-Call liefert `taskType` als Feld, kein eigener Call):

| taskType | Chain | Per-Item-Eval |
|---|---|---|
| `info` | `do → close` | nein |
| `coding` | `do → check → evaluate → close` | ja |
| `planning` / `analysis` | `do → evaluate → close` | ja (Qualität) |

Features sind **Recipe-Konfiguration** (Mechanik fest, Semantik als
Feature, Komposition im Recipe):

```yaml
params:
  doRecipe: benjy-do-coding            # Pflicht
  taskTypes: [info, coding, planning, analysis]
  features:
    interpret:   { recipe: benjy-interpret }    # Pflicht
    route:       { recipe: benjy-route }         # aus = mechanische Fallback-Politik
    check:       { command: "mvn test" }          # aus = keine mech. Verifikation
    # skills = Stage-Skill-Komposition (§4a): Bodies + INLINE-Docs
    # konfigurierter Skills wandern in den Stage-Prompt
    evaluate:    { recipe: benjy-evaluate, skills: [review-method] }
    reflect:     { recipe: benjy-reflect }        # aus = DONE bei leerer Queue
    escalation:  { recipe: coding }               # Delegation an Frankie
  criteriaSources: [{ ref: "req/checkliste.yaml" }]   # optional
  maxStagnation: 15         # Safety-Net, s. §6 — Tasks ohne Fortschritt, nicht Volumen
  maxReflectNo: 3           # Konvergenz-Cap, s. §6 — reflect-Verdicts ohne DONE
  maxItemAttempts: 3
  maxWallclockMinutes: 30
  maxTokens: 2000000
  maxToolCalls: 15          # → Doer-maxIterations (Tool-Budget pro Item)
  maxInitialItems: 5        # strukturelles Cap pro Item-Charge (#23)
  workTarget: { kind: RUNNER }
```

Regeln:

- **Fail-fast beim ersten Loop-Eintritt**: unbekannte Feature-Keys,
  unbekannte TaskTypes, fehlende Interpret-/Do-Recipe-Meldung mit
  klarer Botschaft — Recipe-Snapshot-Semantik wie überall.
- Abgeschaltete Stufen **fallen aus der Chain** — die Chain
  referenziert nie eine inaktive Stufe. `route: false` ist der
  Billig-Modus („Vogon-light für dynamische Item-Listen"): Retry bis
  Cap → Eskalation → BLOCKED, rein mechanisch.
- `criteriaSources`: Dokumente (Brain) werden über `doc_read`
  injiziert; jedes Kriterium trägt optional `sourceRef`
  (Rückverfolgbarkeit). Der Plan entscheidet pro Kriterium: Item
  oder Ende-Prüfung.
- **Stage-Skills** (`features.<stage>.skills`, nur interpret/route/evaluate/reflect):
  die Controller-Stages sind LightLm-Single-Shots ohne Tool-Loop — konfigurierte Skills
  werden **komponiert**, nicht aktiviert (Body + INLINE-Reference-Docs in den Stage-Prompt;
  Details [light-llm-service](light-llm-service.md) §2a). Die Auswahl liegt bewusst im **Benjy-Recipe**,
  nicht in den geteilten internen Profilen: eine Skill nur für die Evaluate-Stage von `benjy-coding`
  müsste sonst `benjy-evaluate` für den ganzen Scope überschreiben. Der Aktivierungs-Modus des
  Skills spielt keine Rolle (bewusste Recipe-Entscheidung wie `defaultActiveSkills`); die
  `allowedSkills`-Whitelist des Prozesses wird respektiert — refused Names stehen beim Start
  einmal im Journal und werden pro Call gefiltert. **Geprüft wird einmal beim Start**
  (`SingleShotSkillComposer`, gegen den Scope des Prozesses): ein nicht auflösender,
  disableder oder nicht komponierbarer Stage-Skill (ON_DEMAND-Docs, tools-only) parkt den
  Lauf **BLOCKED mit Diagnose, bevor der erste Controller-Call läuft**. Gebündelte Recipes
  bleiben ohne Stage-Skills — Tenant/Projekt konfigurieren via Recipe-Override. Einträge sind **exakte**
  Skill-Namen: ein Stage-Skill wird in den Call komponiert, also bewusst gewählt — ein `@label`
  oder `!`-Eintrag ist ein Konfigurationsfehler (Selektoren entscheiden nur über Relevanz,
  [skills.md](skills.md) §7e). Die Doer haben einen Tool-Loop; ihr Recipe sagt per
  `relevantSkills`, welche Skills Sinn ergeben: `benjy-do-coding` wählt `["@coding", "@design"]`, die
  gebündelten Coding-Skills stehen auf `activation: agent` und damit in der Liste „Available
  skills“ des Doers — er aktiviert selbst, was zum Item passt.
- **Hub-Skill-Vererbung**: aktive (sticky) Skills auf dem Benjy-Prozess wandern in jeden
  Doer-Spawn — als normale Aktivierungen (`fromRecipe=false`, Args übernommen), zusätzlich zu
  den `defaultActiveSkills` des Doer-Recipes, gefiltert durch **dessen** `allowedSkills`-Whitelist.
  Wer `/skill typescript-style` auf einen Benjy-Lauf setzt, meint die Arbeit, nicht das Routing —
  die Controller-Stages bleiben über die Recipe-Konfiguration deterministisch. Ein durch die
  Doer-Whitelist verworfener Skill erzeugt einen sichtbaren Journaleintrag, keinen stillen Drop.
- `maxToolCalls` ist das Tool-Budget pro Item (#16): `>0` Cap,
  Iteration gehört Benjy, nicht dem Doer.
- `maxInitialItems` ist das **strukturelle Item-Charge-Cap** (#23):
  interpret-`initialItems` sowie route-`split`/`revise`-Items werden
  auf den Wert gekappt (Truncate + Journaleintrag — nie still; Cap < 1
  = ausdrücklich „kein Cap"). Die Zahl ersetzt die frühere rein
  promptbasierte Minimal-Regel („erste 1–3 Items"): die Form der Frage
  begrenzt die Form der Antwort. Der Rest einer größeren Aufgabe
  kommt über reflect-gaps → route-split nach — mit den Fakten der
  vorherigen Items im Digest. Default 5 statt 3, weil reflect das
  Fortsetzungs-Organ ist und ein premature-DONE der teurere Fehler
  ist; wer die Struktur einer Aufgabe kennt, hebt den Wert. Per-Task `thinking`
  (Reasoning-Level) kann die Route setzen; kleine lokale Modelle
  degradieren über den Capability-Downgrade automatisch auf OFF.
- **Varianten sind Recipe-Konfiguration** — Mechanik bleibt, nur
  Doer und Stage-Set ändern sich. Gebündelt: `benjy-coding` (volle
  Pipeline, check-Command pinnt das Projekt), `benjy-research`
  (Research-Doer `benjy-do-research` über die `research_*`-Tools,
  taskTypes info/planning/analysis), `benjy-batch` (route-aus-
  Billig-Modus, `maxInitialItems: 10` — Struktur aus dem
  Aufgabentext). Projektspezifische Varianten entstehen als
  Project-Recipe oder via Slart (`benjy-architect`,
  `OutputSchemaType.BENJY_RECIPE`): der Architect validiert gegen
  dasselbe `BenjyFeatureConfig`-Fail-Fast und resolved jede
  Referenz — ein kaputtes Variant-Recipe scheitert im Authoring-
  Gate, nicht erst beim ersten Loop-Eintritt.

## 5. Zustandsmodell: `benjyState` und Chat-Memory

**Zwei Speicher mit unterschiedlichem Schutzbedarf** (kompaktierbar
ist nur der eine):

| | wohin | warum |
|---|---|---|
| **Maschinendaten**: Queue, Items, Kriterien, Zähler, in-flight-Worker-Ref, taskType | `engineParams.benjyState` (strukturiert) | Compaction darf sie **nie** anfassen — ein kompaktierter Zähler ist ein gelöschter Zähler; nach Resume muss die Maschine exakt weiterlaufen |
| **Wissen**: Route-Entscheidungen mit `reason`, Check-Fakten, Eval-Verdicts, Doer-Zusammenfassungen, **Dialog** | **eigene Prozess-Chat-History** | Kompaktierbar **gewollt**; der Digest rendert ohnehin bounded |

Die Chat-History ist **ein chronologischer Thread mit drei
Eintragsarten** (Journal + Dialog, ein Medium):

- **Journal-Einträge** (engine-geschrieben): kurze Task-Records
  (Typ, Item-Ref, Resultat), enden immer mit dem **offenen Rest**
  (Worklist aus der Queue — Laborbuch-Prinzip; ältere Worklist-Blöcke
  sind Historie). Als **Markdown** formatiert — beide Oberflächen
  rendern es (Web: MarkdownView, foot: MarkdownAnsiRenderer), und
  nichts parst das Journal zurück, also ist Stil frei: Record-Kopf
  (Stage + Item-Ref, bis zum ersten `": "`) fett, Worklist als
  `**Open:**`-Zeile mit Inline-Code-Chips (`·`-separiert).
- **User-Turns** (Framework): Spawn-Goal als erste Nachricht, jede
  Steer-Message im **Roh-Wortlaut** — das Journal fasst zusammen,
  der Dialog darf es nicht („Dinge in Folge" braucht den Wortlaut).
- **Assistant-Turns** (engine-geschrieben): ask_parent-Frage,
  BLOCKED-Diagnosen, Abschlusssynthese.

Das LLM schreibt **nie** selbst. Ausführungs-Autorität bleibt die
Queue; das Journal wird nie zurückgeparst.

**Todos als Projektion** (§9): Benjy nutzt `TodoItem` /
`ThinkProcessService.addTodos|updateTodos|removeTodos` mit denselben
Server-IDs (sequenziell, nie wiederverwendet). Der Service persistiert
nur — die Engine emittiert nach jeder Mutation den abgeleiteten
`TODOS_UPDATED`-Frame an die Session (`PlanModeEventEmitter`,
derselbe Emit-Pfad wie Frankies `todo_*`-Tools), sodass foot/Web
dieselbe Progress-Box zeigen. Das LLM bekommt **keine** `todo_*`-Tools;
jede Mutation ist abgeleiteter Effekt validierter Route/Eval-
Ergebnisse. Beim DONE wirft Benjy die Projektion weg (`setTodos` leer +
Empty-Frame): der Abschlussbericht trägt die Item-Liste, foot hält die
letzte Box im Scrollback; beim Reset emittiert die Engine die geleerte
Liste ebenfalls. `TodoItem`/`TodoStatus` bleiben unangetastet — Fails,
Eskalation, Zähler sind `benjyState`-intern.

**Dreischicht-Regel**: Client sieht Todos (Projektion) → Engine
hält `benjyState` (Autorität) → Route/Eval-Call lesen einen
**bounded Digest** aus der Autorität (kleines, strukturell stabiles
Fenster für kleine Modelle, nie die rohe History; offene
Dialog-Turns wortgetreu — solange sie offen sind, sind sie am
Schwanz und überleben das Sliding-Window).

## 6. Safety-Nets (Mechanik, keine Prompt-Ermahnungen)

**Volumen ist keine Gefahr — Stillstand ist es.** Ein Rundenzähler misst die
falsche Größe: zu niedrig köpft er legitime Arbeit, zu hoch verbrennt ein Loop
die Quota, bevor er stirbt — es gibt keinen guten Wert. Die Netze messen
deshalb Zustandsfortschritt und Kosten, nie ausgeführte Task-Menge.

**Zwei Wirkungen, klar getrennt:**

- **Checkpoint-Frage** (BLOCKED mit Frage statt Urteil): die Diagnose geht als
  `pendingQuestion` an User/Parent (ProcessEvent). Die Antwort **gewährt
  neu** (Streak/Convergence-Counter reset, Token-Budget ab aktuellem
  Verbrauch neu baseline, Wallclock-Phase startet neu) und fließt als
  Route-Trigger in die Loop — das Modell wird nie gebeten, über sein eigenes
  Limit zu urteilen. Niemand antwortet oder „stop“ → der Prozess bleibt auf
  BLOCKED stehen.
- **BLOCKED mit Diagnose** (terminal): nur der letzte Ausgang — Route
  entscheidet `blocked`, Route-Stuck, Schema-Erschöpfung, Engine-Fehler.

| Pfad | Quelle | Wirkung |
|---|---|---|
| Stagnations-Streak | `maxStagnation` Tasks **ohne beobachtbaren Fortschritt** | erst mechanische Eskalation der offenen Items an `escalation.recipe` (einmalig), sonst Checkpoint-Frage |
| Wallclock pro Phase | `maxWallclockMinutes` (Frankie-Semantik: pro laufender Arbeit) | Checkpoint-Frage + Diagnose |
| Controller-Token-Budget | Verbrauch (Tokens − Grant-Baseline) > `maxTokens` | Checkpoint-Frage + Diagnose — LightLm läuft an Lane-Locks vorbei, das Budget schützt die Tenant-Quota; Antwort re-granted |
| Konvergenz-Cap | `maxReflectNo`× reflect-`partially/no` ohne DONE | Checkpoint-Frage — das Urteil des Controllers konvergiert nicht (die „Nein-Schleife“) |
| Route-Stuck | identische Route-Entscheidung 3× auf unverändertem Zustand | BLOCKED + Diagnose |
| Item-Versuchs-Cap | mechanische Retries > `maxItemAttempts` | Route (Verzweigung) → Eskalation; Route-`retry` am gedeckelten Item wird mechanisch verworfen: Item `failed`, Reflektions-Gate entscheidet den Ausgang |
| Schema-Erschöpfung | LightLm-Retry-Budget eines Controller-Calls erschöpft | BLOCKED — Eskalations-Trigger, kein Loop |

**Fortschritt (Stagnations-Metrik)** ist explizit und ausschließlich: Item erreicht Terminalzustand, Kriterium wechselt den Status, neue Items oder Kriterien entstehen, Reflektions-/DONE-Gate läuft. Alles Übrige — Spawn, Check, Verdict ohne Zustandseffekt, Retry — zählt als Stillstand. Die Terminal-Gates laufen immer (ihre Konvergenz bewacht der Reflect-Zähler, nicht die Stagnation). Alle Zähler leben im `benjyState` (Compaction-frei); eine beantwortete Frage resettet Streak und Convergence-Counter, nur ein Token-Checkpoint verschiebt die Grant-Baseline — die Kosten-Counter bleiben für den Abschlussbericht wahrheitsgemäß.

Eskalation ist **fehlerbasiert** (das kleine Modell versagt), keine Performance-Optimierung: feuert über Route, nach Item-Cap oder nach Stagnation (die anstehenden Do-Tasks offener Items werden auf `escalation.recipe` umgestellt, statt sie zu duplizieren), Delegation an z. B. Frankies `coding`.

## 7. Lifecycle und Status

- `start`: State initialisieren; bei vorhandenem Goal Interpret
  enqueued; Status IDLE. Kein Greeting — die erste Nachricht treibt.
- `runTurn` / `steer`: Inbox drain → in Queue-Operationen und
  Dialog-Turns übersetzen → Loop, bis Queue leer oder Async-Grenze
  (IDLE bei wartendem Doer, BLOCKED bei Frage).
- `resume`: **weiterpoppen** — die Queue kann bereite Tasks aus vor
  dem Suspend halten; Resume heißt nicht „auf Nachricht warten".
- `suspend`/`stop`: Framework-Statusflips; der Loop prüft den
  Live-Status am Kopf jeder Iteration (wie Frankie).
- `asyncSteer() = true` (wie Marvin): Steers blockieren die
  Parent-Lane nicht; Abschluss über ProcessEvent, `summarizeForParent`
  liefert die Abschlusssynthese (bzw. die offene Frage bei BLOCKED).
- **DONE-Pfad**: `llm:reflect`-Gate hat Vorfahrt vor Routes `done`
  — `achieved: yes` setzt alle offenen Kriterien auf pass und
  schließt mit DONE; `partially/no` geht als Verzweigung an Route
  (Gaps → Items), die Nein-Schleife fängt das Konvergenz-Cap (`maxReflectNo`, §6). Der
  DONE-Report ist eine deterministische Abschlusssynthese aus dem
  Zustand (Goal, Kriterien mit Evidence, Items, Zähler) — kein
  zusätzlicher LLM-Call.

**Spawner**: Arthur (`process_spawn`, Recipe `benjy-coding`) und
Vogon-Pläne (`agent_task`). Nichts an Arthur ist Benjy-spezifisch;
die Auswahl Frankie-vs-Benjy ist Spawner-Sache (Modell-Landschaft
des Tenants), nie Benjy-Laufzeit. Ein Delegations-Manual für
Orchestratoren liegt unter `_vance/manuals/benjy-delegation.md`.

**RootDir-Pinning**: Ein RUNNER-Target ohne `targetName` löst sich
prozess-lokal auf (lazy temp RootDir). Benjy löst den RootDir-Namen
einmal pro Do-Spawn und pinnt ihn in die Doer-Params — Check und
Doer teilen sich einen Workspace. (Ohne Pinning verifizierte der
Check ein Verzeichnis, in das niemand geschrieben hat.) Artefakte,
die den DONE-Close überleben sollen, brauchen einen **benannten**
RootDir (`workTarget.targetName` setzen) — Temp-RootDirs werden beim
Schließen des Creator-Prozesses entsorgt.

## 8. Modell-Strategie (heterogen, per Alias)

| Call-Art | Frequenz | Modell |
|---|---|---|
| `benjy-route` | mittel (nur Verzweigungen) | klein (z. B. `default:fast`) |
| Doing (Ford-Doer) | hoch | klein mit Fallback-Kette (`default:code`) |
| `benjy-evaluate` | niedrig (1× pro Item) | mittel/groß zulässig (`default:analyze`) |
| `benjy-interpret` | 1× pro Task | mittel/groß zulässig |
| `benjy-reflect` | 1–2× pro Task | mittel/groß zulässig |

Alles Alias-basiert über die Settings-Kaskade; der Tenant konfiguriert
um, Benjy-Code bleibt unverändert. Auf rein lokalem Setup laufen alle
Calls klein — Machbarkeit ist das Primärziel (Geschwindigkeit ist
kein Auswahlkriterium gegen Frankie).

## 9. Was Benjy NICHT ist / v1-Grenzen

- **Kein Hub** — kein User-Chat; Ambiguität geht als `ask_parent` raus.
- **Kein Upfront-Plan-Tree** (Marvin), **keine Phasen-YAML** (Vogon),
  **keine LM-Agency-Loop** (Frankie — bleibt für große Modelle der
  billigere Coding-Worker: ein Turn bei Frankie kostet weniger als
  drei LightLm-Calls, wenn das Modell die Disziplin tragen kann).
- **Keine `todo_*`-Tools**, kein Tool-Use in Controller-Calls
  (LightLm ist Single-Shot), kein Direktzugriff auf MongoDB.
- **v1 ist seriell und Worker-Mode**. Benannte v2-Punkte (Modus-Tabelle
  im Plan §12.1): Session-Primary (Session bleibt offen für
  Folge-Tasks), parallele Items (zwei ready-Tasks poppen), `plan`-
  Feature (Step-Templates), `report` (Compliance-Matrix als Doc),
  Engine-Commands (`/benjy …`), Lunkwill-Anbindung.

## 10. Tests

- **Unit** (deterministisch — Engine-Agency-Vorteil: LightLm-Antworten
  sind mockbare Single-Shots, Queue-Handler sind reine Funktionen):
  State-Codec-Roundtrip, Feature-Config fail-fast + Chain-Templates,
  Digest-Bounding, Recipe-Konsistenz der gebündelten Recipes,
  Checkpoint-Grant-Semantik (Antwort re-granted, Counter bleiben wahr).
- **E2E** (`qa/ai-test`, `@Tag("llm")`, `BenjyCodingAiTest`): echte
  Aufgabe, volle Kette bis DONE; dreifache Akzeptanz — mechanisch
  (Dateien + Test-Run des Tests), strukturell (Doer-Prozesse,
  Kriterien pass, Journal) und ein **unabhängiger LLM-Judge**.
- **Implementierungs-Grenze** (Plan §11a): andere Think Engines und
  Framework-Flächen bleiben unberührt; geteilte LightLm-Ergänzungen
  (`params.thinking`, Usage in `LightLlmJsonAnswer`) sind additiv.

## 11. Bezug

- `planning/archive/benjy-engine.md` — Design-Plan und -Historie (verbindlich
  für *warum*; diese Spec ist die Produkt-Wahrheit für *was*)
- `readme/benjy-engine.md` — Implementierungsdoku (Dateien, Details)
- [think-engines](think-engines.md) — Lifecycle-Kontrakt, Registry
- [frankie-engine](frankie-engine.md) — Geschwister (LM-Agency)
- [light-llm-service](light-llm-service.md) — Controller-Calls
- [recipes](recipes.md) — Recipe-System, Spawn-Pfad
- Belcak et al. (NVIDIA Research 2025), arXiv 2506.02153 — analysierte
  Grundlage (ohne den ML-Pfad)
