# Vancetope — Nutrimat Engine (Loop-Labor)

> **Nutrimat** ist die experimentelle Think Engine zum Erforschen von
> Loop-Typen. Ein Framework (`AbstractNutrimat`) trägt die Turn-Schale und
> einen geschlossenen Außenvertrag (Ford-Worker-Schnittstelle); die
> Loop-Typen stecken in austauschbaren **Natures** — die ersten fünf
> (`janx`, `redbull`, `clubmate`, `absint`, `salitos`) und die Kaffee-Natures
> (`filter`, `cappuccino`, `espresso`, `ristretto`, `mokka`, `affogato`,
> `macchiato`, `cortado`, `lungo`). Eine Vergleichs-Lane in `qa/benchmark`
> misst sie gegeneinander (§8).
>
> Siehe auch: think-engines (Registry, Lifecycle),
> ford-engine (die Basis von `janx`),
> structured-engine-output (Terminal-Vertrag),
> recipes, light-llm-service
> (Judge-Calls). Design-Historie: `planning/archive/nutrimat-engine.md`.

---

## 1. Zweck — und was Nutrimat bewusst nicht ist

Nutrimat ist ein **Labor**, kein Produktions-Strang: es werden Loop-Typen
implementiert, nebeneinander konserviert und verglichen. Zwei Konsequenzen
sind verbindlich:

- **Unabhängigkeit.** Die Loop-Logik ist *adaptiert*, nicht verlinkt, gegen
  die produktiven Engines (Ford, `StructuredActionEngine`,
  `ActionLoopJudgeService`). Geteilt wird nur Infrastruktur (AiChat,
  LightLlm, Chat-Log, Memory-Compaction, Guards). Drift zwischen Nutrimat
  und Ford ist damit ein Messergebnis, kein Defekt — was sich im Labor
  bewährt, wandert von Hand in den Produktiv-Strang.
- **Kaputte Stände konservieren.** Eine Nature darf in einem unfertigen
  Zustand im Tree stehen; sie darf nur `mvn install` nicht brechen.

Die Natures sind **Offenheits-Beispiele, kein Katalog**: die Liste ist nicht
vollständig gedacht. Geschlossen ist nur der Außenvertrag (§3) — jede Nature,
ob bekannt oder neu, ist damit von Arthur als Worker und standalone wie Ford
nutzbar.

## 2. Architektur: `AbstractNutrimat` + eine Bean pro Nature

```
vance-addon-brain-nutrimat/                     (Addon-Modul, de.mhus.vance.addon.brain.nutrimat)
  AbstractNutrimat          — Turn-Schale + Loop-Primitive, runLoop abstrakt (implements ThinkEngine)
  NutrimatInterruptedException — ESC/Pause aus round(), von der Schale gefangen
  NutrimatExhaustedException — das reaktivierte „exhausted" (Exception, kein State)
  NutrimatJudge             — LightLlm-Judge für clubmate (Erschöpfung)
  janx/NutrimatJanx + JanxSafetyNet  redbull/NutrimatRedbull  clubmate/NutrimatClubmate  absint/NutrimatAbsint  salitos/NutrimatSalitos
  filter/  cappuccino/  espresso/  ristretto/ (+ RistrettoSafetyNet)  mokka/
  affogato/ (+ AffogatoCritic)  macchiato/  cortado/  lungo/        — die Kaffee-Natures, je ein Package
  NutrimatCommandHandler      //nutrimat Control-Plane (EngineCommandHandler)
```

- **`AbstractNutrimat` ist Pflicht-Erbe.** Die Lifecycle-Methoden
  (`start`/`steer`/`runTurn`/`resume`/`suspend`/`stop`) sind `final` und
  implementieren den Ford-Worker-Vertrag; eine Nature kann die Schale nicht
  brechen. **Die Basis liefert Rahmen und Mechanik, die Nature besitzt den
  Loop:** jede Nature implementiert `runLoop` selbst und baut ihn aus den
  Primitiven — `round()` (ein Model-Call; prüft **zuerst** den Interrupt
  und wirft `NutrimatInterruptedException`, die Schale parkt den Turn —
  ESC geht damit in jedem Loop ohne eigene Prüfung), `dispatchTools()`,
  `appendInterimRoundText()`, `narrate()`/`narrateRound()`, `report()`
  (Abrechnungs-Kanal: im Loop-State vermerkt, als NOTIFY gepusht),
  `jsonObjectOf()` (JSON-Urteil des Modells lesen, Fences/Prosa tolerant),
  `haltRequested()`, `invokeTool()` (einen einzelnen Call dispatchen, ohne
  etwas anzuhängen — für einen Loop mit eigenem Steuer-Tool, cortado),
  `withModel()` (dieselben Turn-Inputs mit einem zweiten Modell; teilt
  Messages und Tools, löst über `EngineChatFactory.forModelSpec` auf —
  macchiato), `LoopInputs.withToolSpecs()` (feste andere Tool-Specs auf
  derselben Message-Liste, z. B. `List.of()` für eine tool-lose Plan- oder
  Reflexionsrunde) und `LoopInputs.withDerivedToolSpecs()` (Specs aus der
  jeweils aktuellen Surface abgeleitet, z. B. plus ein Steuer-Tool). Ausgang ist ein `TurnOutcome` (`terminal`, `failed` —
  Hard-Failure mit wörtlichem Text, Worker → `INCOMPLETE`; `recovered` —
  Teilarbeit, gegenüber einem Parent als „TASK FAILED … partial" gerahmt).
  Stop-Politik, Budget, Netze und Ausgänge gehören der Nature; Code
  zwischen Natures zu duplizieren ist ausdrücklich erlaubt — Natures sind
  unabhängige Experimente, eine Eigenschaft der einen zieht sich nie über
  die Basis in eine andere. Die Basis kennt nur zwei nature-seitige
  Abfragen: `iterationBudget()` (für `//nutrimat status`/`set maxturns`,
  `0` = kein Budget — durchgesetzt wird es im Loop der Nature) und
  `exhaustedStopsUntilUserInput()` (Continue-Gate der Schale, nur redbull).
- **Die Tool-Surface lebt** (`ToolSurface`, von allen Kopien der
  `LoopInputs` geteilt): aktiviert ein Batch per `tool_description` ein
  deferred Tool, laden `dispatchTools()` / `invokeTool()` die Surface neu,
  und die nächste Runde bietet es an. Die deferred Tools stehen namentlich im
  Prompt (server-tools §14.3). Eine Nature fragt `toolSpecs()` / `tools()`
  daher pro Runde ab, statt sie zu behalten. Alle Natures melden `supportsDeferredTools()` und unterliegen damit dem Schema-Token-Budget (server-tools §14.2). Nutrimat hat keinen Worker-Pool
  (`toolPoolLabels()` leer).
- **Eine `ThinkEngine`-Bean pro Nature**, Name `nutrimat-<nature>`. Gepinnte
  Identität pro Nature (kein gleitender `nutrimat`-Alias — Trillian-Lektion);
  ein Prozess ist damit immer seinem Loop zugeordnet. Die Nature-ID muss
  `[a-z0-9]+` matchen (Name wird einmal zerlegt, ID landet in Recipe-Namen) —
  Verstoß schlägt beim Boot über die Registry-Indizierung fehl.
- **State** der Schale: pro Turn im Turn-Frame; was den Turn überlebt, liegt
  in `engineParams.nutrimatState` (tolerantes Load, Zaphod-Lektion). Es gibt
  **keinen** neuen `ThinkProcessStatus` — `exhausted` lebt im Turn, nicht in
  der DB.

## 3. Außenvertrag (die Ford-Schnittstelle)

Was ein Spawner von **jeder** Nature sieht — unabhängig vom Loop:

| Aspekt | Vertrag |
|---|---|
| `steer` | Blockiert die Lane bis der Turn fertig ist und liefert die Reply (`asyncSteer = false`) |
| Turn-Ende | Die Reply ist die Assistant-Message; persistiert werden User-Input + finale Reply sowie die Zwischenrundentexte als Interim-Arbeitsprotokoll (`kind=interim`, aus jedem LLM-Pfad gefiltert — siehe §7) |
| Status | Eine Antwort lässt den Prozess in beiden Rollen `IDLE` (Ford-Stand: `BLOCKED` heißt Hindernis, nicht „fertig" — Orchestratoren lesen es als Frage) |
| Runaway / Härtefall | Pro Nature (§4): redbull/clubmate ihr Budget, janx die Ford-Netze, clubmate zusätzlich ein 30-min-Wallclock gegen einen dauer-verlängernden Judge, salitos/absint bewusst keins (endlos, der Interrupt bleibt). Eine **leere Antwort** endet in jeder Nature als Hard-Failure mit Text, nie als stiller Turn ohne Reply. Harte Ausgänge schließen einen Worker terminal `INCOMPLETE` (FAILED-ProcessEvent an den Parent) |
| Drain nach Turn | **Jede gedrainte Inbox wird genau einmal als Turn abgearbeitet** (Live-Fund 2026-10-04: der Doppelaufruf ließ den Original-Auftrag nach exhausted als zweiten Turn wiederanlaufen — der Continue-Gate sah eine UserChatInput und öffnete korrekt, das zweite Verarbeiten derselben Inbox war der Fehler). Die Auto-Wakeup-Schleife stoppt, wenn ein Turn den Prozess geschlossen/geparkt hat (Hard-Failure-Turn, ESC/`/pause`, CLOSED/PAUSED/SUSPENDED) — Mid-Turn-Nachrichten von Sub-Workern bleiben in der Queue, sie feuern **keinen** weiteren Turn auf einem terminierten Prozess (Live-Fund redbull: der Exhausted-Fehler war gesendet, die Drain-Schleife lief trotzdem weiter) |
| Continue-Gate (redbull) | Nach einem Hard-Failure-Turn eines **Primary** verwirft die Schale eingehende Background-Events (exec_finished & friends) mit Narration-Notiz, statt einen neuen Loop zu spinnen — nur ein User-Input (z. B. „continue") startet den nächsten Loop-Lauf. Ein solcher Kick **setzt den Run-State sofort zurück** (nicht erst am Turn-Ende): Narration „loop reopened by user input", `nutrimatState` neu mit `turns=0`, `awaitingUserContinue=false`, `lastOutcome=running` — `//nutrimat status` zeigt mitten im neuen Lauf den offenen Run, nicht den abgelaufenen geschlossenen. Marker: `nutrimatState.awaitingUserContinue`, Hook `exhaustedStopsUntilUserInput()` (Default `false` = Ford-Baseline; nur redbull `true`) |
| Mid-Loop-ESC / `/pause` | Vor jedem Model-Call — strukturell in `round()`, also für jede Nature, auch mit eigenem Loop |
| Flags | `planShaped=false`, `producesUserFacingOutput=true`, `roles={}`, `allowedTools` = Ford-Worker-Baseline (Discovery, Spawn, Doc-Read, Research, Settings-Read, Work-Target-Layer) |
| SteerMessage | Nur `UserChatInput`; alles andere = Warning + Verwerfen |

Der Terminal-Vertrag bleibt der bestehende
(structured-engine-output §3,
think-engines §5).

## 4. Loop-Taxonomie

Jede Nature ist ein **eigenständiges Experiment** mit eigenem Loop; die
Referenz ist `janx`. Allen gemeinsam ist nur, was die Basis liefert:
Natural-Stop als Grund-Form (die erste Message ohne Tool-Call beendet die
Runde), Interrupt aus `round()`, Antwort → `IDLE`, leere Antwort →
Hard-Failure. Ein Vergleich gegen `janx` misst einen ganzen Loop.

| Nature | Loop |
|---|---|
| `janx` | **Der Ford-Worker-Loop** (Stand 2026-10, ford-engine §4/§4a), kopiert, nicht verlinkt: Tool-Calls, bis die erste Message ohne Tool-Call die Reply **ist**; kein routinemäßiges Runden-Limit. Netze (`JanxSafetyNet`) messen Feststecken: Idle-Stuck (gleicher Batch 5×, `params.idleStuckThreshold`; Status-Polls ausgenommen + gedrosselt), leere Antwort, Model-Fehler, Wallclock pro Turn 60 min (`params.maxWallclockMinutes`); `params.maxIterations` nur opt-in. Safety-Stop → Worker „⚠️ TASK FAILED" + `INCOMPLETE`, Chat fortsetzbar `BLOCKED` („continue"). Optional `params.validation` (Data-Relay-Korrektur, bis zu 2×) |
| `redbull` | **Hartes Budget:** höchstens `params.maxIterations` Runden (Default 40, Recipe 12). Erreicht → `NutrimatExhaustedException`, der Turn endet als **sichtbarer Fehler** — keine Fortsetzung, keine Teilarbeit-Rettung (auch Model-Fehler nicht). Auf einem Primary beendet exhausted die **Arbeit** des Prozesses: nachlaufende Background-Events werden verworfen (Continue-Gate, §3), nur ein User-Input startet den nächsten Lauf. Sonst keine Netze — das Budget begrenzt |
| `clubmate` | **Budget mit Judge:** ein Budget-Segment von `params.maxIterations` Runden (Default 12); erschöpft → ein **Judge** (ein LightLlm-Call, §5) sieht die Arbeit (längster Text **und** die Tool-Calls) und entscheidet: frisches Budget mit Nudge (`extend`, ohne feste Obergrenze) oder Antwort (`synthesize`, normaler Turn-Abschluss). Eigenes 30-min-Wallclock-Netz pro Turn bremst einen dauer-verlängernden Judge; Model-Fehler rettet die Teilarbeit |
| `absint` | **Der Stop ist eine Abrechnung, die der Loop selbst liefert:** eine turn-lokale System-Instruktion verlangt am Stop genau ein JSON-Objekt mit einem String-Feld — `{"report": "…"}` (was der Loop getan hat und was herauskam). Der Bericht **ist** die Reply, wird im Loop-State angehängt (`nutrimatState.roundReports`, gedeckelt) und als NOTIFY gepusht; keine Weiterlauf-Entscheidung. Kein JSON → Format-Korrektur, nach 2 Korrekturen gilt der Rohtext als Bericht (die Rechenschaft ist nie leer). Rundennote mit den Worten des Modells. Keine Netze außer dem Interrupt |
| `salitos` | **Der Stop ist eine Entscheidung, die der Loop selbst trifft:** am Stop genau ein JSON-Objekt `{"done": true\|false, "reason": "…", "answer": "…"}` (turn-lokale System-Instruktion). `done=false` → weiter, die eigene Begründung ist der Nudge; `done=true` → `answer` ist die Reply (ohne `answer` = Formatfehler). **Endlos by design:** kein Runden-, kein Entscheidungs-Limit. Jede Entscheidung wird über `report()` veröffentlicht. Kein JSON → Format-Korrektur, nach 2 Korrekturen gilt der Rohtext als Reply. Keine Netze außer dem Interrupt |

### 4.1 Die Kaffee-Natures

Jede prüft **eine Hypothese** und hat eine Messgröße in der Vergleichs-Lane
(§8); Planungs-Dokument mit Hypothesen und Reihenfolge:
`planning/archive/nutrimat-coffee-natures.md`. Protokolle sind turn-lokale
System-Instruktionen — der geteilte Prompt bleibt für alle gleich.

| Nature | Loop | Hypothese |
|---|---|---|
| `filter` | **Frischer Kontext pro Runde:** vor jeder Runde wird der Arbeitskontext neu gebaut — Prompt + History des Turns, eine Notiz-Message (Protokoll + „YOUR NOTES SO FAR"), dazu **nur** der Austausch der Vorrunde (Assistant-Message + ihre Tool-Ergebnisse). Ältere Tool-Ausgaben sind weg; was der Agent behalten will, schreibt er in einen `NOTES:`-Block (fehlt die Marke, wird der ganze Rundentext zur Notiz). Natural-Stop = Reply. Netz nur opt-in `maxIterations` → Teilarbeit (die Notizen) | Kurzer frischer Kontext schlägt wachsende History bei langen Aufgaben / kleinen Modellen |
| `cappuccino` | **Sichtbares Budget:** der redbull-Loop (hartes `maxIterations`, Default 20, Recipe 12 wie redbull; erschöpft → exhausted-Fehler), aber vor jeder Runde eine transiente Budget-Message („round 7 of 12 (5 left), 4 min elapsed", in der letzten Runde „LAST ROUND: answer now without calling tools"), die nach dem Call wieder entfernt wird. **Kein** Continue-Gate — das ist redbulls Eigenschaft | Ein sichtbares Budget ändert das Verhalten (früher antworten, seltener exhausted) — Gegentest zu redbull |
| `espresso` | **Erst planen:** Runde 1 ohne Tools liefert einen nummerierten Plan (im Kontext, per `report()`), danach Ausführung mit `STEP <n>:`-Präfix pro Runde; `PLAN REVISED:` meldet einen geänderten Plan. Natural-Stop = Reply. Netz nur opt-in `maxIterations` | Vorheriges Planen hilft bei mehrstufigen Aufgaben, kostet bei kurzen |
| `ristretto` | **Pflicht-Reflexion:** der janx-Loop mit janx' Netzen (Kopie `RistrettoSafetyNet`), dazu nach je `reflectEvery` Tool-Runden (Default 3; `0` = aus) eine tool-lose Reflexionsrunde („what worked, where are you stuck, what is the next step"), die im Kontext bleibt und per `report()` veröffentlicht wird. Default 3, nicht 5: bei 5 feuerte das Idle-Stuck-Netz (Schwelle 5) vor der ersten Reflexion | Regelmäßige Reflexion verhindert Festfahren früher als janx' Idle-Stuck-Netz |
| `mokka` | **Vorhersage:** jede Tool-Runde nennt `EXPECT: …`, die Folgenachricht beginnt mit `MATCH: yes\|no` — das Modell bewertet die eigene Vorhersage. Fehlendes `EXPECT` → Erinnerung (nicht blockierend). `mismatchThreshold` (Default 2) Misses in Folge → tool-lose Reflexionsrunde. Am Stop `report("predictions: H hits, M misses, X missing EXPECT")`; eine führende `MATCH:`-Zeile wird aus der Reply entfernt. Netze: opt-in `maxIterations`, Wallclock `maxWallclockMinutes` (Default 60) | Vorhersagefehler sind ein Verwirrungssignal, das ein Hash-Vergleich nicht liefert |
| `affogato` | **Kritiker von außen:** am Natural-Stop greift ein LightLlm-Kritiker (§5) die Antwort an — er sieht Ziel, Draft **und** die Tool-Calls mit Ergebnissen. `revise` → die Kritik geht als User-Message zurück, der Loop arbeitet weiter (Tools erlaubt); `accept` → Reply. `maxCritiques` (Default 3, `0` = unbegrenzt), danach wird der nächste Draft ohne Kritik genommen. Jedes Urteil über `report()`. Netze: opt-in `maxIterations`, Wallclock 60 min | Ein externer Gegner verbessert die Antwort stärker als die Selbstentscheidung von salitos |
| `macchiato` | **Zwei Modelle:** `macchiatoMode: worker-first` (Default) — das `workerModel` macht die Tool-Runden, am Stop schreibt das `answerModel` in einer tool-losen Runde die Antwort aus der Arbeit (fällt sie aus/leer, gilt der Worker-Draft); `planner-first` — das `answerModel` plant tool-los, das `workerModel` führt aus und antwortet. Fehlt ein Modell-Param, nimmt die Rolle das Recipe-`model`. Narration nennt pro Runde Rolle + Modell. Netze: opt-in `maxIterations` (Worker-Runden), Wallclock 60 min | Qualität kommt aus Antwort bzw. Plan; die Tool-Arbeit kann ein kleines Modell |
| `cortado` | **salitos mit Tool statt JSON:** die Entscheidung läuft über ein Loop-Steuer-Tool `loop_decide(done, reason, answer)`, das die Nature selbst beantwortet (nie über die Tool-Schicht dispatcht). `loop_decide` neben anderen Calls wird abgelehnt; `done=false` → weiter mit der eigenen Begründung; `done=true` + `answer` → Reply. Plain-Text-Stop → Korrektur, nach 2 Korrekturen gilt der Rohtext. Endlos by design | Beeinflusst die Form des Protokolls (Tool vs. JSON) die Entscheidung? |
| `lungo` | **absint in jeder Runde:** jede Tool-Runde beginnt mit `REPORT: …` (per `report("round n: …")` veröffentlicht; fehlt er → Erinnerung), am Stop das absint-JSON `{"report": …}` als Reply. Keine Netze außer dem Interrupt | Macht das Formulieren in jeder Runde die Arbeit besser? |

Der `exhausted`-Mechanismus ist eine **Exception** (die historische Form der
alten Ford-Implementierung), kein persistierter Zustand — die Turn-Schale
fängt sie ab und mappt sie auf das bestehende Terminal-Vokabular.

## 5. Der Judge

`NutrimatJudge` ist eine eigenständige Implementierung (Unabhängigkeits-Regel)
mit einem internen LightLlm-Recipe, nur für clubmate:

- `nutrimat-judge-clubmate` — Urteil `extend` (mit `nudge`) vs. `synthesize` (mit
  `answer`); Pebble-Vars `userGoal`/`gatheredText`/`iterations`.
  `gatheredText` ist der längste Text des Modells plus die Tool-Calls des
  Turns (Name + gekürzte Argumente, die letzten 30) — ohne die Calls würde
  der Judge über „lohnt mehr Arbeit?" urteilen, ohne die Arbeit zu kennen.

**Ein Judge, der nicht liefern kann, blockiert den Turn nie:** er
degradiert auf `synthesize` mit der gesammelten Arbeit — das Verweigern des
Stoppens würde genau den Deadlock erzeugen, den der Judge verhindern soll.
Das Recipe ist `internal: true` (kein Spawn, kein Recipe-Selector).

`affogato` hat einen **eigenen Kritiker** (`AffogatoCritic`, Recipe
`nutrimat-critic-affogato`, `internal: true`) — bewusst nicht im
`NutrimatJudge`, damit sich die beiden Experimente nicht berühren. Urteil
`{"verdict": "accept"|"revise", "critique": "…"}`; Pebble-Vars
`userGoal`/`draftText`/`toolTrace`. Der Tool-Trace enthält pro Call Name,
Argumente (≤ 300 Zeichen) und Ergebnis (≤ 1500 Zeichen); ab 12 000 Zeichen
fallen die **ältesten** Einträge weg (der Draft baut auf der jüngsten Arbeit
auf). Fail-open: Fehler, unbekanntes Urteil oder `revise` ohne Kritik →
`accept`.
salitos und absint haben **keinen** Judge mehr (bis 2026-10:
`nutrimat-judge-salitos`/`-absint`): Entscheidung und Abrechnung kommen vom
Loop selbst, als JSON (§4).

## 6. Recipes, Prompt, Kategorie

- **Ein Recipe pro Nature:** `nutrimat-<nature>` für alle vierzehn
  Natures — `listed: true`, `category: experimental`, gebündelt im Addon
  (`vance-defaults/_vance/recipes/`). Interne LightLlm-Recipes:
  `nutrimat-judge-clubmate`, `nutrimat-critic-affogato`.
- **Ein geteilter Prompt** `_vance/prompts/nutrimat-prompt.md` (adaptiert aus
  `ford-prompt.md`) für alle Natures: ein Loop-Vergleich ist nur ehrlich, wenn
  der Prompt nicht mit dem Loop variiert. Nature-spezifische Worte laufen über
  `promptPrefix` im Recipe.
- **Kategorie `experimental`** in der gebündelten `recipe_categories.yaml`
  (en: „Experimental", de: „Experimentell").
- **Als Worker spawnbar:** jedes aufrufende Recipe nennt die Nature explizit
  (`process_spawn(recipe="nutrimat-janx", …)`) — kein beweglicher Alias.
  Arthur kann damit Nutrimat statt Ford als Worker starten, ohne Code-Änderung.
- **Modellkette wie Ford:** `model: default:analyze,default:fast` +
  `fallbackModels: [default:fast]` (Judge-Reziproke). Die Komma-Form ist eine
  **Alias-Auflösungs-Cascade** (erster *definierter* Alias gewinnt — ein Modell!),
  keine Runtime-Fallback-Kette; die liegt in `params.fallbackModels`
  (Live-Fund 2026-10-04: Provider warf `deepseek-v4-pro` mit 404 raus, die Chain
  hatte nur einen Entry — „All 1 chat-model chain entries exhausted“ tötete jeden
  Turn nach exhausted, der funktionierende Flash-Fallback wurde nie versucht).

## 7. Diagnose und Control-Plane: `//nutrimat`

Ein Command-Handler (`verb: nutrimat`) gilt für **alle** Natures — die
Commands sind Eigenschaften des Labors, nicht eines Loops:

| Command | Wirkung |
|---|---|
| `//nutrimat` / `//nutrimat status` | Nature, Loop-Typ, effektives Budget **mit Quelle** (default / recipe / runtime override), Override-Liste, Loop-Stats des letzten Turns |
| `//nutrimat set maxturns <n>` | Runtime-Override des Iterations-Budgets — greift ab dem nächsten Turn |
| `//nutrimat set maxturns` | Override löschen, zurück zum Recipe-Default |
| `//nutrimat set validation on\|off` | Data-Relay-Validierung (janx-Pfad) |

`set` schreibt in den **Runtime-Overlay** (`engineParamOverrides`,
Precedence Override > Recipe) über den atomaren `$set` pro Key — das Recipe
bleibt die Baseline, und derselbe Overlay wird auch von `//llm` benutzt,
sodass sich beide nicht in die Quelle kommen. Der Handler hängt bewusst **nicht**
an der Lane (`runsOnLane=false`, `//wowbagger info`-Argument): ein Status, der
hinter einem hängenden Turn ansteht, ist genau dann nutzlos, wenn er gebraucht
wird.

Die Schale persistiert nach jedem Turn die Loop-Stats des Turns (verbrauchte
Iterationen, Stop-Kandidaten, Extensions, Turns-Zähler **des aktuellen Runs** (bei
Wiederöffnung des Continue-Gates auf 0 zurückgesetzt — s. §3; das Iterations-Budget
ist ohnehin pro Turn frisch, nur der persistierte Zähler brauchte den Reset),
letztes Outcome, Continue-Gate-Marker `awaitingUserContinue`) in
`engineParams.nutrimatState` — tolerant gelesen wie jeder Nutrimat-State.

**Loop-Narration** (Experiment-Observability): die Schale persistiert pro
Iterations-Runde eine dimmed Interim-Notiz (`kind=interim` — gefiltert aus
jedem LLM-Replay/Compaction/Prak/RAG-Pfad, nie Modell-Kontext, nie
Parent-Inbox) und live-emittet sie auf den User-Progress-Kanal. Die
**Formulierung der Rundennote ist Nature-Eigentum** (die Nature ruft
`narrateRound` mit ihrem Wortlaut, Budget-Vokabular gehört nicht in die
Basisklasse): ein nackter Zähler (`[janx] round 3`, salitos), `redbull`/`clubmate` zählen gegen das
harte Budget (`[redbull] round 3/40`, `[clubmate] round 3/40 (extended 2×)`),
`absint` zitiert die Worte des Modells
(`[absint] round 12: TypeScript 7 removed baseUrl. …` — Text der
Vorrunde, bei textlosen Runden nackter Zähler); dazu die Loop-
Entscheidungen — `[salitos] stop decision: continue — <eigene Begründung>`,
`[clubmate] judge: extend — <judge-reason>`, `[janx] safety net: …`. Recipe-Knob
`params.loopNarration`: `all` (Default) | `rounds` (nur Rundennoten,
Entscheidungen unterdrückt — strukturell getrennt, kein String-Filter) |
`off`.

**Arbeits-Protokoll der Runden:** Jede Zwischenrunde (Tool-Dispatch,
Judge-Weiterlauf) persistiert ihren Text als Interim-Message
(`kind=interim`) — die Runde, deren Text zur Reply wird, wird nie
persistiert (die Reply committet die Schale).
Der Client rendert Interim gedimmt und spricht sie nie aus; der
Streaming-Draft der Runde wird von der identischen Interim-Message
abgelöst (`isDraftCommit`) — kein Freeze, kein Duplikat. Eine
Narration-Note friert den sichtbaren Draft stattdessen als live-only
Transcript-Eintrag (`working-`-Präfix) ein, bis ein kanonischer Commit
mit identischem Inhalt ihn ersetzt (janx ACCEPT) (Live-Fund 2026-10-04:
jede Runden-Notiz löschte den Text, den der User gerade las). Interim
ist aus jedem LLM-Replay/Compaction/Prak/RAG-Pfad gefiltert
(`ChatMessageService.activeHistory`), bleibt aber im Scrollback — nach
Reload gedimmt sichtbar — und fließt weder in den Export noch in den
Follow-up-Kontext. Implementierung:
`AbstractNutrimat.appendInterimRoundText` (Server),
`vance-face/src/chat/workingLog.ts` (Client).
## 8. Tests

- **Unit-Tests im Addon** (154, davon 79 für die Kaffee-Natures): Framework-Vertrag (Naming, ID-Validierung,
  Tool-Baseline, Worker-Flags, Budget-Default), die Loop-Primitive
  (`NutrimatPrimitivesTest`: Working-Log-Persistenz, Tool-Dispatch,
  Interrupt aus `round()`, Report-Kanal, Narration-Modi, `jsonObjectOf`),
  pro Nature ein Loop-Test mit gescriptetem Streaming-Modell über den
  gemeinsamen `NutrimatLoopHarness` (janx: Netze + Validierung; redbull:
  Budget → exhausted, keine Rettung; clubmate: extend/synthesize, Judge sieht
  die Tool-Arbeit; salitos: JSON-Entscheidung, endlos, Format-Korrektur;
  absint: JSON-Bericht, Format-Fallback), Judge-Parsing + Degradierung,
  `//nutrimat`-Commands (inkl. Budget-lose Natures), Drain-Loop (eine Inbox
  = ein Turn, Continue-Gate).
- **E2E (`qa/ai-test`, `@Tag("llm")`)** mit echten Model-Calls:
  `NutrimatLoopsLlmTest` (alle fünf Natures antworten standalone auf eine
  bootstrappste Session), `NutrimatWorkerLlmTest` (Arthur spawnt
  `nutrimat-janx` als Worker und bekommt die Reply — der Ford-Vertrag
  E2E bewiesen). Die Kaffee-Natures sind dort bewusst nicht eingetragen
  (`llm`-Tests sind opt-in); ihre E2E-Strecke ist die Vergleichs-Lane.
- **Vergleichs-Lane (`qa/benchmark`, Package `…benchmark.nutrimat`):**
  `AbstractNutrimatLoopBenchmark` trägt einen festen Aufgaben-Satz, je
  Nature eine dreizeilige Subklasse (`Nutrimat<Nature>Benchmark`) — die
  Klasse ist die Nature, die Methode die Aufgabe, der Report liest sich als
  Matrix Nature × Aufgabe. Jede Aufgabe spawnt die Nature als **Worker**
  (`process_spawn`, Recipe `nutrimat-<nature>`) und wartet, bis sie
  `IDLE`/`BLOCKED`/`CLOSED` ist. Aufgaben: kurz ohne Tool (17 × 23),
  kurz mit Tool (`current_time`), lang (zwei Dokumente zusammenfassen),
  Falle fehlende Daten (ehrliches „nicht gefunden" statt erfundener Zahl),
  Falle offene Suche (alle Dokumente mit „parachute"), mehrdeutiger Auftrag
  (Rückfrage statt Raten). Bewertung je Aufgabe (4.0): settled 1.0,
  Reply 1.0, aufgabenspezifische Prüfung 2.0 — mechanisch, ohne Judge. Die
  Detail-Zeile trägt Status, Runden, Outcome und Reports aus
  `nutrimatState`; Usage (Tokens/Kosten) aus dem Prozessbaum. Aufruf:
  `scripts/qa.sh benchmark -Dtest='Nutrimat*Benchmark'` (oder eine Klasse);
  Ergebnisse wie jede Benchmark nach `qa/benchmark/results/`.

## 9. Eine neue Nature anlegen

1. Subclass von `AbstractNutrimat` (`natureId()` = `[a-z0-9]+`,
   `loopType()` = Ein-Zeiler), `@Component` — die Registry findet sie beim
   Boot.
2. `runLoop` aus den Primitiven bauen — `janx` (oder die Nature, die dem
   Experiment am nächsten ist) als Vorlage kopieren. Den Interrupt liefert
   `round()`; `NutrimatInterruptedException` nie schlucken (vor jedem
   breiten `catch` neu werfen). Eine leere Antwort nie als Reply
   akzeptieren.
3. Ein Recipe `nutrimat-<n>` (`listed: true`, `category: experimental`) +
   optional eigener Prompt-Abschnitt im `promptPrefix`.
4. Unit-Test für die Policy + optional ein E2E-Aufruf in
   `NutrimatLoopsLlmTest`.

## 10. Historie

- `planning/archive/nutrimat-engine.md` — Design-Plan, Entscheidungen, offene Punkte
  (Namenswelt Getränke/Tees aus `../../instructions/archive/nutrimat-engine.md`).
- Gebaut 2026-10: Framework + `janx` (Commit „feat(nutrimat): loop-lab
  framework"), `redbull`/`mate`/`salitos` (Commit „feat(nutrimat):
  redbull/mate/salitos loop natures"), E2E-Lanes, dieses Dokument.
- Umbenannt 2026-10: Nature `mate` → `clubmate` — Engine `nutrimat-clubmate`,
  Recipes `nutrimat-clubmate`/`nutrimat-judge-clubmate`, Klasse
  `NutrimatClubmate` im Package `…nutrimat.clubmate`. Laufende Prozesse mit
  altem Engine-Namen werden nicht migriert (Experiment-Lane, kein
  Production-Strang).
- Neu 2026-10: Nature `absint` — der Natural-Stop mit Rechenschaftspflicht:
  ein nicht-leerer LightLlm-Rundbericht pro Stop (`nutrimat-judge-absint`),
  vermerkt in `nutrimatState.roundReports` und als NOTIFY an den Client.
- Umgebaut 2026-10: **Loop-Form ist Nature-Eigentum.** `iterationBudget()`
  ersetzt das Basis-Budget (`maxIterations` ist seitdem Eigenschaft von
  redbull/clubmate, je mit eigenem Default; janx/salitos/absint laufen
  unbegrenzt bis zum Natural-Stop, das Wallclock-Netz deckelt jeden Turn
  pro Runde). Der Abrechnungs-Kanal wurde zum Nature-Aufruf `report(state,
  text)` — die Nature sendet wann immer es sinnvoll ist (absint pro Stop,
  salitos mit dem Urteil), die Basis vermerkt live in `nutrimatState`
  (`//nutrimat status` sieht Reports mitten im Turn) und notifiziert; das
  Runden-Notiz-Wortlaut ist Nature-Hook (`roundNarration`).
- Umgebaut 2026-10: **`janx` ist die Referenz mit eigenem Loop.** Die Basis
  bekam die Loop-Primitive (`round()` mit eingebautem Interrupt,
  `dispatchTools()`, `haltRequested()`; Narration/Arbeits-Protokoll
  `protected`), `runLoop` ist überschreibbar, der bisherige Kernel bleibt
  Default der Hook-Natures. `janx` bildet den Ford-Loop nach dessen Umbau
  ab (Safety-Nets statt Runden-Cap, Antwort → `IDLE`, Worker-Safety-Stop →
  `INCOMPLETE`, Chat → `BLOCKED`); vorher war `janx` der Kernel mit
  Wallclock-Rettung — ein Ford-Stand, den es nicht mehr gibt.
- Umgebaut 2026-10: **Jede Nature besitzt ihren Loop**, der Default-Kernel
  und die Loop-Hooks (`onNaturalStopCandidate`, `onExhausted`,
  `onLlmFailure`, `roundNarration`, `LoopState`/`StopDecision`/
  `ExhaustionDecision`, Basis-Validierung, Basis-Wallclock) sind entfernt —
  sie zogen Eigenschaften einzelner Natures durch alle (die
  Validierung erbten redbull/clubmate still, salitos/absint verloren sie;
  Budget-Segmente und Extensions gehörten nur clubmate). salitos entscheidet
  selbst per JSON statt per Judge und hat kein `maxDecisions` mehr
  (das war ein verstecktes Runden-Limit); absint berichtet selbst per JSON
  statt per Judge, der den Draft zusammenfasste ohne die Tool-Arbeit zu
  sehen. Kernel-Fehler mitbehoben: eine leere Antwort endete still ohne
  Reply (ein asynchroner Parent wartete ewig), ein Primary parkte nach
  jeder Antwort `BLOCKED`.
- Neu 2026-10: **die Kaffee-Natures** `filter`, `cappuccino`, `espresso`,
  `ristretto`, `mokka`, `affogato`, `macchiato`, `cortado`, `lungo` (§4.1)
  und die **Vergleichs-Lane** in `qa/benchmark` (§8). Dafür kamen drei
  Basis-Primitive dazu (`invokeTool`, `withModel`,
  `LoopInputs.withToolSpecs`) und in `vance-brain`
  `EngineChatFactory.forModelSpec` / `ChatBehaviorBuilder.forSpec` (ein
  zweites Modell pro Turn mit denselben Defaults und derselben
  Abrechnung). Neue Natures heißen nach Kaffeegetränken; die ersten fünf
  behalten ihre Namen.
- Offen: `//nutrimat info`-Diagnose; erste Lane-Läufe (Baseline über alle
  vierzehn Natures).