# Marvin Agent-Identity — Tree-Maschine als Mechanik, Agent als Identität

> Status: **IMPLEMENTIERT (Session 2026-10)** — gebaut nach diesem Plan; alle
> F-Entscheidungen (§8) wurden abgenickt. Implementierungs-Beschreibung:
> `readme/marvin-agent-identity.md`, Produkt-Spec:
> `specification/public/marvin-engine.md` (§-Nachtrag).
>
> Blaupause: `readme/vogon-agent-identity.md` (implementiert), davor
> `planning/archive/hactar-agent-identity.md` (implementiert, Commit
> `0ec2bb333`). Dieses Dokument bleibt Design-Plan und Design-Historie.
>
> Codename-Kontext: im H2G2-Universum ist Marvin der geniale, chronisch
> ignorierte Androide mit „a brain the size of a planet" — dem niemand
> zuhört. Hier bekommt Marvin eine **Stimme**: ein Ford-adaptierter Agent
> über dem bestehenden Task-Tree. **Die Node-Maschine bleibt die
> Mechanik, der Agent wird die Identität.** Persona-Experiment („endlich
> spricht Marvin selbst") ist bewusst erstmal optional — erst die
> Mechanik, dann die Depression.

---

## 0. Auslöser und Live-Befund

- User-Befund (Session 2026-10): „marvin gibt es zwar schon als Recipe,
  aber wenn ich den Chat öffne, kann ich nicht chatten." Das `marvin`-
  Recipe ist `listed: true` — es IST der Chat-Einstieg. Analyse zeigt
  zwei Ursachen im Code, die zusammen genau dieses Erlebnis erzeugen:

  1. **Chat-Input wird bewusst ignoriert.** `MarvinEngine.consumePending`
     loggt `UserChatInput` und verwirft sie — „Marvin doesn't talk
     directly". Mid-run-Fragen des Users („wie läuft's?", „nimm noch X
     rein") versickern kommentarlos; `steer()` weckt nur den nächsten
     Tree-Schritt.
  2. **Das Endresultat erreicht den Chat nie.**
     `emitFinalReplyIfTreeTerminal` returnt sofort, wenn
     `parentProcessId` leer ist — der REPLY-Kanal ist reine
     Parent-Sache. Danach schließt `finalizeIdle` den Process mit DONE.
     Ein direkt im Chat geöffneter Marvin läuft den kompletten Tree ab
     (der User sieht den Plan in der Run-Sicht — `planShaped()=true`)
     und **verschwimmt dann mit dem Ergebnis**: keine Antwort im Chat,
     Process zu, Follow-up unmöglich. Nicht „schlechtes Chatten" — kein
     Chatten.

- Mid-run gibt es heute genau einen User-Kanal: USER_INPUT-Nodes legen
  ein Inbox-Item an und parken (BLOCKED); die Antwort kommt als
  `InboxAnswer`-Steer zurück. Der Chat erfährt von der Frage nichts.

- Wie bei Vogon gilt die User-Entscheidung: *kein* Wrapper-Agent über
  Arthur — die Identität ist Marvin selbst, ein Process, ein Chat.

## 1. Bestandsaufnahme — was schon da ist

Wie bei Vogon ist der Kernumbau **gratis**: Marvins Tree-Treiber ist
bereits turn-entkoppelt und lane-frei zwischen den Schritten.

| Baustein | Befund |
|---|---|
| `MarvinEngine.runTurn` | **Ein Node-Phase-Schritt pro Turn** (`findNextActionableNode` → `executeNode`), danach `scheduleTurn`-Selbstlauf — oder Parken bei externem Warten (Kinder: `awaitingPostChildren`, Inbox: `NEEDS_USER_INPUT`). Die Lane ist zwischen den Schritten frei: die Vogon-Prämisse (Mechanik hinter der Lane) ist erfüllt, **kein MarvinRunService nötig**. |
| Phase-Turns | **Memoryless** (`[system, user]`, keine Chat-History) — der Tree IST das Gedächtnis; was ein Worker weiß, steht komplett in `buildPhaseUserMessage` (bewacht von `MarvinEnginePhaseMessageTest`, Live-Fund #61). Die Identität fasst diese Invariante nicht an — sie ist eine *zweite* Turn-Sorte, keine Änderung der Phasen. |
| Status-Substanz | `PlanSnapshotRenderer` + `emitPlanSnapshot` pro Turn + `planShaped()=true`: Tree-Snapshot, Node-Statistik, Phasen — der Status-Block der Identität ist ein Rendern über Bestehendes, plus offene Inbox-Fragen (`nodeService.findByInboxItemId` …). |
| Inbox-Weg | USER_INPUT-Nodes → Maximegalon-Item → `InboxAnswer`-Steer → Node DONE mit `userAnswer`-Artefakt. Bestehender, auditierter Antwortweg — bleibt unverändert (F6). |
| Worker-Vertrag | `emitFinalReplyIfTreeTerminal` (idempotent via `claimFinalReplyEmission`) + `summarizeForParent` (Root-CONCLUDE) + Terminal-Close. Parent-Spawns (Arthur-DELEGATE, Eddie) sehen null Verhaltensänderung. |
| Blaupause | `VogonSessionLoop` (inkl. Review-16-Fixes) — die **vierte** Ford-Adapt-Instanz nach Wowbagger, Hactar, Vogon. Der Vogon-Plan sagte: „bei der vierten Instanz wird extrahiert" — das ist jetzt (F2). |
| `start()` | Fail-fast ohne `process.goal`. In der Chat-Form muss ein leerer Spawn parken können (F1) — ein Chat-Spawn trägt sein Goal aber fast immer (erste Message = Spawn-Task). |
| TodoList-Infra | `thinkProcessService.setTodos` + `emitTodosUpdated` (`todos-updated`-WS-Frames, Full-Replace mit stabilen IDs) — generisch, genutzt von Zaphod (Session-Mode), `PlanModeService` und Frankies Todo-Tools. Für Marvin als reine Tree-Projektion (§3.5, F8). |
| `allowedTools()` | **Restriktive 8-Tool-Liste** (`whoami`, `current_time`, `recipe_list`/`describe`, `manual_list`/`read`, `web_search`, `web_fetch`) — die Phase-Surface. `allowedTools()` ist prozessunabhängig (kein Process-Parameter), kann also nicht per Spawn auf „Ford-voll" schalten, ohne die Phase-Sites mitzuändern (F5). |

## 2. Zielbild

**Ein Modus-Flag, Spawn-Form nach Parent, eine Identität.**

- `engineParams.sessionMode` (bool, Default `false`) schaltet die
  Reaktivität — nie das Tree-Verhalten (Phasen, Bounds, DFS, Memoryless).
- **Spawn-Form entscheidet der Parent, nicht das Goal** (F1 — der
  Unterschied zu Vogon/Hactar: ein Chat-Spawn hat *immer* ein Goal, denn
  die erste Chat-Message wird der Spawn-Task; das unterscheidende Merkmal
  ist, *wer zuhört*):
  - **Mit Parent** → Worker-Form: Auto-Kick des Trees (Goal vorhanden),
    mid-run steerable („wie läuft's mit der Analyse?"), Terminal →
    `emitReply` + Close wie heute — der Parent-Vertrag bleibt
    byte-identisch.
  - **Ohne Parent** → Chat-Form: der Mensch im Chat ist der Adressat.
    Goal vorhanden → Auto-Kick **plus** erste Message an die Identität
    (statt ins Leere); Goal leer → warten, Tree per `marvin_start`.
    **Re-arm statt close**: Tree-Terminals und Stop sind Ereignisse des
    *Laufs*, die Identität überlebt sie, erzählt das Resultat im Chat und
    nimmt das nächste Goal entgegen. Das ist die Antwort auf den
    Live-Befund — das Ergebnis landet finally im Gespräch.
- **Agent = Supervisor, nie Mechanik.** Die Identität führt keine Node-
  Phase aus und editiert keinen Tree-Knoten; sie startet und stoppt
  Läufe, liest den Snapshot, relais't offene Inbox-Fragen und erzählt,
  was der Tree tut. Feinsteuerung (Knoten umlenken, Phasen nachschieben,
  Zwischenergebnisse umschreiben) ist Non-Goal — der Tree ist die
  Autorität über seine eigene Arbeit.
- Lazy identity: kein Pending, kein Turn — ein Session-Mode-Marvin ohne
  Verkehr macht null zusätzliche LLM-Calls (der Tree macht ohnehin
  welche; die Identität kostet nur ihre eigenen Turns).
### 2.1 Das Zielszenario im Gespräch

Der User-Szenario-Walkthrough (Session 2026-10) — so sieht ein
Chat-Lebenszyklus in der Chat-Form aus, jede Zeile nennt den Mechanismus:

1. **„Analysiere mal X" / „mach mal Y"** im offenen Chat → UCI-Turn der
   Identität → sie ruft `marvin_start(goal)` → Root-Worker entsteht, der
   Tree läuft über `scheduleTurn`. („gibt das intern an seine Engine" —
   das Tool ist die Grenze: die Identität formuliert das Goal, die
   Maschine übernimmt.) Frisch geöffneter Chat mit erster Message als
   Spawn-Task: Auto-Kick + dieselbe Message an die Identität.
2. **Während des Laufs:** „wie läuft's?" → Identität antwortet aus dem
   Status-Block (kein Tool-Call); die TodoList tickt die offene Front
   (§3.5); der Plan in der Run-Sicht zeigt den ganzen Tree.
3. **„Stopp mal"** → UCI-Turn → Identität ruft `marvin_stop` → Nodes
   terminal, Prozess bleibt offen, Identität berichtet Partielles.
   Mechanische Wege bleiben daneben bestehen (ESC/Session-Pause via
   `OrchestratorInterrupt`); bewusst KEIN Keyword-Fast-Path auf freiem
   Text (False-Positive-Risiko; ein Agenten-Turn ist die ehrliche
   Latenz).
4. **Ende des Laufs** → Chat-Form: kein Close — `[tree] done`-Notiz +
   Identität erzählt das Resultat im Chat (reparierter Live-Befund).
5. **Weiter mit den Erkenntnissen** → die Identität überlebt (re-arm),
   das Resultat steht in der Chat-History; „prüfe jetzt Z" wird zum
   neuen `marvin_start`-Goal, in das die Identität die relevanten
   Befunde des vorigen Laufs destilliert (§3.1 Folge-Lauf-Regel — der
   Tree liest nur das Goal).

## 3. Architektur — drei Bauteile

### 3.1 `MarvinSessionLoop` (neu) — die Identität

Ford-Adapt nach der Vogon-Blaupause (Streaming, Compaction, Guards,
History-Strength-Filter, Halt-Check vor dem Drain, Interrupt ohne
Re-Drain, Discovery-Blöcke, renderForLlm-Maschinen-Fakten) — ob als
Kopie oder als Extraktion der gemeinsamen Basis, entscheidet F2:

- `turnFor(process, ctx, inbox)` — ein Agenten-Turn über den Batch; Tree-
  und Child-Events im Batch werden als `[tree]`-History-Notiz
  persistiert (F3, Vogon-Parität: das Terminal überlebt einen LLM-Fehler,
  `process_history_text`-Forensik) und als Turn-Extras gerendert.
- **Status-Block pro Turn aus dem Tree** (frisch gerendert, die Node-Docs
  sind die Autorität): Root-Goal, Tree-Statistik (Nodes done/running/
  pending/failed, Tiefe, Budget `maxTreeNodes`), aktueller DFS-Knoten
  (Goal + Phase), Snapshot-Tail, **offene Inbox-Fragen** (USER_INPUT-
  Nodes mit pendingem Item: Frage + Hinweis „der Mensch antwortet über
  das Inbox-Formular"), letztes Result am Terminal. „Wie läuft's?"
  ohne Tool-Call.
- Prompt-Datei `_vance/prompts/marvin-prompt.md` (Recipe-overridable):
  Supervisor-Rolle, die Start/Stop/Status-Verben, die Inbox-Relais-
  Disziplin (erklären und erinnern — die Antwort geht über das
  Inbox-Formular, du hast kein Tool, das sie schreibt), die
  Resultat-Erzähl-Pflicht am Terminal (das Wichtigste: der User hat
  vorher nichts gesehen).
- Terminal-Erzählung: Root-CONCLUDE-Resultat via `summarizeForParent`
  gerendert — derselbe Text, den ein Parent bekäme, jetzt im Chat.
- **Folge-Lauf-Regel (das Tree liest nur das Goal):** der Tree ist
  memoryless, und `inheritContext` liest die *Parent*-History — ein
  Chat-Marvin hat keinen Parent, also fließt der vorige Lauf NICHT
  automatisch in den nächsten ein. Die Erkenntnisse leben in deiner
  Chat-History. Wenn der User aus einem Resultat weitersieht
  („prüfe jetzt Y", „vertiefe Punkt 2"), destillierst du die relevanten Befunde des
  vorigen Laufs **in das neue `marvin_start`-Goal** — der Satz allein
  reicht dem Tree nicht. Umgekehrt gilt: ein laufender Tree sieht
  nachträglichen Chat nicht mehr — wer die Richtung ändert, sagt es, du
  stoppst und startest neu.

### 3.2 `MarvinEngine` — Session-Mode-Gabel

Die zweite, parallele Codebahn in derselben Engine; geteilt sind
Node-Maschine, `consumePending`, Inbox-Weg, `summarizeForParent`,
Worker-Vertrag. Headless bleibt byte-identisch.

| Verb | Session-Mode (`sessionMode: true`) |
|---|---|
| `start` | Form persistieren als `engineParams.chatIdentity` (= `parentProcessId == null`, F1). Worker-Form: Auto-Kick wie heute (Goal-Pflicht bleibt fail-fast). Chat-Form mit Goal: Auto-Kick — die nachgepushte erste Message geht an die Identität, nicht verloren. Chat-Form ohne Goal: IDLE, warten (kein Gruß-Turn), Tree per `marvin_start`. |
| `steer` | UCI → Identitäts-Turn (Vogon-Parität, auch non-human Sender: der Parent fragt mid-run). Alles andere → `scheduleTurn` (Tree-Schritt draint es wie heute). |
| `runTurn` | Drain; **Batch mit UCI → ein Identitäts-Turn** (Split-Inbox + `[tree]`-Notizen), danach `scheduleTurn`, wenn der Tree weiterzuarbeiten hat — der Identitäts-Turn ersetzt den Node-Schritt dieses Turns, der Tree setzt im nächsten an. **Batch ohne UCI → Tree-Schritt wie heute**, inkl. `consumePending` (Child-Events, InboxAnswers). Halt-Check vor dem Drain (Pause-Vertrag, Review-16-Formel). |
| Tree-Terminal (`nextOpt` leer) | Worker-Form: `emitFinalReplyIfTreeTerminal` + Close wie heute. **Chat-Form: kein Close** — `[tree] done`-Notiz mit `summarizeForParent`-Text + ein Identitäts-Turn (der aktuelle runTurn hat den ctx — kein synthetisches Pending nötig) + IDLE (re-arm). Idempotenz-Latch wie beim Parent-Pfad (`claimFinalReplyEmission` wiederverwenden). |
| Tree-BLOCKED (Inbox-Warten) | Status BLOCKED wie heute (Notification-Cascade) — Chat-Form **zusätzlich**: `[tree] waiting for: <Frage>`-Notiz + Identitäts-Turn, die die Frage im Chat relais't. Re-Assert BLOCKED nach dem Turn (der Turn-Exit überschreibt). |
| TodoList | **Tree-Projektion** (§3.5): pro Tree-Schritt voll ersetzt — der Chat sieht tickenden Fortschritt, auch im Headless-Mode. |
| `suspend` | Chat-Form: nur die Gesprächs-Lane parken (Vogon-Parität — der Tree ist Mongo-persistenter Zustand, kein Chunk-Reset; Nodes warten ohnehin auf Events). `resume`: Tree wie heute weiter (`scheduleTurn`). |
| `stop` | Process-Close ist ein hartes Tree-Ende auch in der Chat-Form (F4-Wortlaut: kein drain-wait). Lauf-Stop ohne Process-Ende = `marvin_stop`-Tool. |

### 3.3 Tools — Steuer-Verben, keine Mechanik

| Tool | Wirkung |
|---|---|
| `marvin_start` | Kick eines Tree-Laufs: `goal` (Pflicht — Marvin without a goal has nothing to think about), optional `availableRecipes`-Override und Phase-Caps (`maxTreeNodes`, `maxTreeDepth`). **Voraussetzung: kein aktiver Lauf** (Terminal oder gestoppt — Hactar-F2-Formel; nach Terminal freier Neustart). Erzeugt die Root-Worker-Node via `nodeService.createRoot` — derselbe Start-Pfad wie `start()`. |
| `marvin_stop` | Hart-Stop des laufenden Trees: laufende/pendende Nodes terminal markieren (FAILED, reason „stopped by request"), Child-Prozesse stoppen, Timer/Inbox-Items aufräumen (best-effort). Prozess bleibt offen (Chat-Form re-armt); Partielles bleibt möglich — benennen, nicht verstecken. |
| `marvin_status` | On-demand Tree-Lesezugriff: volle Statistik, Snapshot, offene Inbox-Fragen, Root-Resultat am Terminal. Roll-gated. |

Role-gated über `requiresEngineRoles("marvin")` + `primary()`
(VogonBaseTool-Muster) — der Familie sind andere Engines unsichtbar.
Bewusst **kein** `marvin_hint`/Knoten-Steuer-Tool und **kein** Tool, das
Inbox-Items beantwortet (F6, §6).

### 3.4 `//marvin` — Diagnose ohne Agent

`//marvin` (Vollbild: Tree-Statistik, aktueller Knoten + Phase, Budget,
offene Inbox-Fragen, Resultat) und `//marvin state` (Einzeiler) —
read-only, `runsOnLane=false`, funktioniert auch im Headless-Mode
(Hactar-§4.6-Argument: ein Diagnose-Verb, das hinter einem hängenden
Turn wartet, ist nutzlos genau dann, wenn man es braucht).

### 3.5 TodoList — der Tree als Tick-Liste (Zaphod-Muster, als Projektion)

Zaphods Session-Mode führt eine TodoList (`thinkProcessService.setTodos` +
`emitTodosUpdated` → `todos-updated`-WS-Frames, Full-Replace mit stabilen IDs —
dieselbe Infrastruktur, die `PlanModeService` und Frankies Todo-Tools nutzen).
Bei Marvin ist das keine zusätzliche Pflicht, sondern eine **Projektion des
Trees** — sauberer als bei Zaphod, wo die Engine die Liste pro Turn neu
baut:

- **Engine-gepflegt, agentenfrei:** `updateTreeTodos` hängt am selben Hook wie
  `emitPlanSnapshot` (runTurn-finally) und rendert die Node-Docs in
  `TodoItem`s — kein LLM-Call, keine Drift-Möglichkeit, kein Tool in der
  Identitäts-Hand. Item-ID = Node-ID (stabil → das UI tickt in-place),
  Content = Node-Goal (gekürzt), activeForm = „<Phase>: <Goal>“
  (SCOPE/REFLECT/CONCLUDE …).
- **Status-Mapping** nach Zaphod-Präzedenz: PENDING/RUNNING→PENDING/
  IN_PROGRESS, DONE und FAILED→COMPLETED (TodoStatus kennt kein FAILED —
  Failures laufen über die Notizen und die Run-Sicht, genau wie bei
  Zaphod die Turn-Failures).
- **Cap (F8):** ein Tree kann bis `maxTreeNodes`=200 Nodes haben, eine
  TodoList nicht. Projektion der **offenen Front**: laufende Nodes zuerst,
  dann pending in DFS-Reihenfolge, gedeckelt (Neigung: 12) — abgeschlossene
  Äste tauchen nicht mehr auf (die Run-Sicht zeigt den ganzen Tree, die
  Liste zeigt das Jetzt).
- **Beide Modi:** die Projektion ist mode-unabhängig — auch ein
  DELEGATE-gespawnter Headless-Marvin zeigt der UI tickenden Fortschritt.
  Terminal: die Liste läuft aus (letzte Items COMPLETED), der `marvin_start`
  des nächsten Laufs baut sie neu auf.

Die komplementäre Sicht bleibt: `emitPlanSnapshot` zeigt den Tree als
Plan-Ansicht (Run-Sicht, `planShaped()=true`), die TodoList ist die lineare
Chat-Flächen-Projektion desselben Zustands.

## 4. Umstellungs- und Kompatibilitätsentscheidungen

### 4.1 Headless bleibt byte-identisch

Alle bestehenden Spawner (Arthur-DELEGATE, Eddie, `process_spawn` mit
`engine: marvin` von anderen Engines) sehen null Verhaltensänderung.
`MarvinEnginePhaseMessageTest` (die Memoryless-/Render-Invariante) und
die Phase-Tests laufen unverändert weiter — die Phasen werden nicht
angefasst.

### 4.2 `process.goal` wird konditional

Heute wirft `start()` ohne Goal. Neu: Pflicht im Headless/Worker-Pfad
und in der Chat-Form *mit* Goal aus dem Spawn; die Chat-Form *ohne*
Goal parkt stattdessen IDLE (der Goal-Kick kommt per `marvin_start`).
Der Fail-fast bleibt fail-closed für den Worker (ein Parent-Spawn ohne
Goal ist kaputt und soll sofort scheitern, nicht still warten).

### 4.3 Spawn-Form nach Parent, nicht nach Goal

Anders als bei Hactar (`scriptRef`) und Vogon (`workflow`) ist das Goal
kein Form-Merkmal: Chat-Spawns tragen fast immer eines (erste Message).
Das unterscheidende Merkmal ist der Adressat: Parent → Ergebnis an den
Parent (Worker-Vertrag), kein Parent → Ergebnis in den Chat (Identität).
`chatIdentity = (parentProcessId == null)` — zur Spawn-Zeit bekannt,
persistiert wie bei Vogon als engineParams-Flag.

### 4.4 Der parentless-Skip in `emitFinalReplyIfTreeTerminal` bleibt

Der frühe Return ohne Parent ist in der Chat-Form korrekt (die
Identität erzählt das Resultat, kein REPLY-Frame nötig) und im
Headless-Parentless-Fall (Scheduler o.ä. ohne Parent) heute schon
Wirklichkeit — kein Resultat-Kanal, Process schließt DONE. Mit
`sessionMode: true` im Recipe (F7) gibt es den Fall im Chat-Einstieg
nicht mehr; der Headless-Restfall wird als Befund notiert, nicht hier
gefixt (kein bekannter Spawner trifft ihn).

### 4.5 State-Kompatibilität

Additiv neu: `engineParams.sessionMode`, `engineParams.chatIdentity`
(Wrapper-Typen, Missing-Keys = null = Worker-Vertrag — Jackson-3-Lektion,
Zaphod-Präzedenz). Der Tree-Zustand (Node-Docs) ist von der Form
unberührt — ein laufender Tree zur Deploy-Zeit gehört einem
Worker-Prozess, der die Headless-Bahn weiterläuft.

## 5. Recipes

| Recipe | Modus | Zweck |
|---|---|---|
| `marvin` (bestehend, listed) | `sessionMode: true` (F7) | Der Deep-Think-Einstieg: direkt im Chat geöffnet → Chat-Form (kein Parent) → Auto-Kick mit der ersten Message, Identität relais't und erzählt, Resultat im Chat, Follow-up = neuer Lauf. Per DELEGATE gespawnt → Worker-Form, Parent-Vertrag unverändert. |
| `marvin-worker` / `marvin-architect` | unberührt | Kind-Worker des Trees bzw. Slart-Preset — nicht Teil dieses Auftrags. |

## 6. Was NICHT gebaut wird (Non-Goals)

- **Keine Änderung an den Phase-Turns.** Memoryless-Design,
  `buildPhaseUserMessage`, Phase-Caps, Bounds, DFS — unverändert; die
  Identität ist eine zweite Turn-Sorte, kein Eingriff in die Maschine.
- **Keine Tree-Feinsteuerung.** Kein `marvin_hint`, kein Knoten-Umlenken,
  kein Nachschieben von Subtasks durch die Identität — der Tree ist die
  Autorität über seine Arbeit; wer Richtung ändern will, stoppt und
  startet neu mit präziserem Goal.
- **Kein Inbox-Chat-Antwortpfad in v1** (F6): offene USER_INPUT-Fragen
  werden relais't, beantwortet wird über das Inbox-Formular (der
  bestehende, auditierte Weg). Ein Chat-Antwort-Parser (analog
  `MagratheaGateChatAnswerService`) wäre ein eigener Baustein.
- **Kein Recovery-Loop im Tree.** Terminal ist terminal; der
  konversationelle Loop (FAILED → Identität berichtet → neues Goal über
  `marvin_start`) lebt in der Identität.
- **Kein Persona-Experiment im selben Schritt** (Hactar-F6-Vorbild):
  erst der Supervisor, dann — auf Wunsch — der stimulierte Androide.

## 7. Tests

- `MarvinSessionLoopSplitInboxTest` — UCI → Chat-Log, Tree-/Child-Events
  → `[tree]`-Notiz + Extra, InboxAnswer bleibt Tree-Sache.
- `MarvinEngineSessionTest` — Form-Persistierung (Parent ja/nein),
  Chat-Form-Autokick + erste Message an die Identität, UCI-Turn vs
  Tree-Schritt (Batch ohne UCI macht den Node-Schritt), **Tree-Terminal
  re-armt und erzählt das Resultat** (der Live-Befund als Test),
  BLOCKED-Relais + Re-Assert, Worker-Form-Terminal schließt +
  emitReply (Regression), Goal-fail-fast nur noch im Worker-Pfad,
  suspend parkt die Lane.
- `MarvinStartToolTest` / `MarvinStopToolTest` / `MarvinStatusToolTest` —
  Live-Run-Gate, Terminal-Neustart, Stop markiert Nodes terminal +
  Prozess offen.
- `//marvin`-Command-Test — read-only, auch headless.
- `MarvinTreeTodoProjectionTest` — Status-Mapping, stabile Item-IDs (= Node-IDs), Front-Cap (laufende zuerst, DFS-Pending gedeckelt, DONE/FAILED tauchen nicht mehr auf), Full-Replace pro Tree-Schritt, auch im Headless-Mode.
- Headless-Regression — `MarvinEnginePhaseMessageTest` und die Phase-
  Tests unverändert grün (gleiche Codebahn).

## 8. Entscheidungen (Session 2026-10)

> Alle F-Fragen sind **entschieden** — die Neigungen wurden abgenickt
> (inkl. §2.1 Zielszenario und §3.5 TodoList-Projektion, F8).

| # | Entscheidung |
|---|---|---|
| F1 | **Spawn-Form nach Parent statt nach Goal:** Chat-Form = `parentProcessId == null` (der Mensch im Chat ist der Adressat), Worker-Form = Parent vorhanden (Vertrag unverändert). Chat-Spawn mit Goal kickt automatisch UND gibt die erste Message an die Identität. | ✅ Ja — Goal unterscheidet die Formen nicht (Chat-Spawns haben fast immer eines); der Parent tut es. |
| F2 | **Vierte SessionLoop-Instanz — extrahieren oder kopieren?** Marvin ist die vierte Ford-Adapt-Kopie (Wowbagger → Hactar → Vogon); der Vogon-Plan sagte „bei der vierten Instanz wird extrahiert". Weg A: Extraktion einer gemeinsamen Basis (Tool-Loop, Streaming, Halt/Pause-Vertrag, renderForLlm, Split-Inbox-Kern; instanzspezifisch: Status-Block, Prompt-Pfad, Engine-Name) + Migration Hactar/Vogon. Weg B: vierte Kopie, Extraktion als separater Folgeauftrag. | ✅ **Weg B** für diesen Auftrag — die drei bestehenden Loops sind live erprobte Copys mit jeweils bewusst unterschiedlichen Vereinfachungen; eine Basis unter Zeitdruck ist das größere Risiko. Marvin wird als Kopie gebaut, aber **schlank**: was Marvin nicht braucht (Vogon-Gate-Block, Hactar-Console), entfällt sofort. Die Extraktion wird als eigener, kleiner Auftrag mit eigener Test-Migration vorbereitet — Marvin soll der letzte Klon sein. |
| F3 | **Ein runTurn, zwei Arbeiten:** Batch mit UCI → Identitäts-Turn (Tree-Schritt fällt diesen Turn aus), danach `scheduleTurn` wenn Treearbeit ansteht; Batch ohne UCI → Tree-Schritt wie heute. | ✅ Ja — Serialisation über die Lane genügt; die Memoryless-Invariante der Phasen bleibt unberührt. |
| F4 | **Tree-Terminal/Stop in der Chat-Form:** re-arm statt close; das Resultat wird als `[tree] done`-Notiz persistiert UND von der Identität erzählt (idempotent). Session-/Process-Close stoppt hart und schließt. | ✅ Hactar-F1-Wortlaut — kein Grund abzuweichen. |
| F5 | **Tool-Pool der Identität:** die restriktive Phase-Liste (8 Tools) + `marvin_*` erben — oder die Identität mit voller Ford-Fläche ausstatten? `allowedTools()` ist prozessunabhängig; „voll pro Spawn" hieße, auch die Phase-Sites mitzuändern. | ✅ **Restriktiv** — die Identität ist Supervisor (lesen, relais't, steuern), nicht Ausführender; die Phase-Surface ist ein Stabilitätsvertrag (auch: der Jeltz-/Phase-Output-Parser lebt von klarer Textform, nicht von Tool-Calls). Falls live schmerzt, ist die Öffnung ein eigener, kleiner Schritt. |
| F6 | **Inbox-Fragen im Chat:** v1 nur Relais (Identität zeigt die Frage im Status-Block und erzählt sie; Antwort via Inbox-Formular) oder direkt ein Chat-Antwort-Pfad für USER_INPUT-Items (analog Vogon-Gate)? | ✅ **Relais** in v1 — der Inbox-Weg existiert, ist auditiert und genau-once; der Chat-Antwort-Parser ist ein eigener Baustein (und hätte dieselben Human-Sender-Guards zu klären wie Vogons F1). |
| F7 | **`marvin.yaml` bekommt `sessionMode: true`:** der listed Chat-Einstieg bekommt die Identität; DELEGATE-/Parent-Spawns bleiben über die Form am Worker-Vertrag. | ✅ Ja — genau das behebt den User-Befund; `marvin-worker`/`marvin-architect` unberührt. |
| F8 | **TodoList als Tree-Projektion (§3.5):** engine-gepflegt am `emitPlanSnapshot`-Hook (kein Agent, kein Tool, kein LLM-Call), Item-ID = Node-ID, Status-Mapping nach Zaphod-Präzedenz (FAILED→COMPLETED, Failures über Notizen/Run-Sicht), **Cap auf die offene Front** (laufende zuerst, dann pending in DFS-Ordnung, Neigung 12 Items), mode-unabhängig (auch Headless zeigt Fortschritt). | ✅ Ja — der User-Vorschlag; bei Marvin sauberer als bei Zaphod, weil die Liste eine reine Projektion ist und nicht driften kann. Der Cap ist die einzige echte Designfreiheit: Wer die volle Historie sehen will, hat die Run-Sicht. |

## 9. Bezüge

- Blaupausen: `readme/vogon-agent-identity.md` (implementiert, Session
  2026-10 — der direkte Vorläufer mit derselben Struktur),
  `planning/archive/hactar-agent-identity.md` (implementiert, `0ec2bb333`),
  `planning/archive/wowbagger-engine.md` §4a (Ursprung des Musters),
  `specification/public/zaphod-engine.md` (SESSION-Mode, re-arm statt
  close, TodoList-Muster — §3.5)
- Marvin selbst: `specification/public/marvin-engine.md` (Spezifikation;
  Session-Mode wird nach dem Bau als eigener Abschnitt ergänzt —
  Vogon-§6-Vorbild), `agent/subsystems.md` (Memoryless-Fallstrick,
  Live-Fund #61, `needMoreDataMax`-Livelock-Deckel)
- Framework: `specification/public/think-engines.md`,
  `specification/public/recipes.md`,
  `specification/public/engine-commands.md` (`//`-Verben,
  `runsOnLane=false`), `specification/public/server-tools.md` §14
  (Tool-Surface-Budget, Discovery),
  `specification/public/memory-compaction.md` (die Identität bringt
  History mit — der Tree nicht)
