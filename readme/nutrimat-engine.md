# Nutrimat (Loop-Labor) — Implementierung

> Gebaut 2026-10-03/04 als Addon `vance-addon-brain-nutrimat`. Design-Plan
> und -Historie: `planning/archive/nutrimat-engine.md` (dort stehen die
> Entscheidungen mit Begründungen — diese Datei beschreibt, *wie* es gebaut
> ist). Produkt-Spec: `specification/nutrimat-engine.md`.

Nutrimat ist die experimentelle Think Engine zum Vergleich von Loop-Typen.
Die Turn-Schale steckt in `AbstractNutrimat`, die Loop-Typen in
austauschbaren **Natures** — jede Nature ist eine eigene `ThinkEngine`-Bean
namens `nutrimat-<nature>`. Die Loop-Logik ist bewusst *adaptiert*, nicht
verlinkt, gegen den Produktiv-Strang (Ford/`StructuredActionEngine`):
geteilt wird nur Infrastruktur (AiChat, LightLlm, Chat-Log, Compaction,
Guards). Kaputte Zwischenstände dürfen im Tree stehen, `mvn install` dürfen
sie nicht brechen.

## Modul-Aufbau

```
vance-addon-brain-nutrimat/src/main/java/de/mhus/vance/addon/brain/nutrimat/
  AbstractNutrimat            Turn-Schale + Loop-Primitive, runLoop abstrakt
  NutrimatInterruptedException  ESC/Pause aus round() — die Schale parkt den Turn
  NutrimatExhaustedException  „exhausted" als Exception, kein persistierter State
  NutrimatJudge               LightLlm-Judge für clubmate (Fail-Degrade)
  NutrimatCommandHandler      //nutrimat Control-Plane (EngineCommandHandler)
  janx/ redbull/ clubmate/ absint/ salitos/   je eine Nature + package-info
                              (janx zusätzlich JanxSafetyNet — eigene Netze)
  doppio/                     Entscheidung nach jeder Runde
  filter/ cappuccino/ espresso/ ristretto/ mokka/ affogato/ macchiato/ cortado/ lungo/
                              die Kaffee-Natures (ristretto: RistrettoSafetyNet,
                              affogato: AffogatoCritic — je eigene Kopie/eigener Service)
```

Ressourcen: geteilter Prompt `_vance/prompts/nutrimat-prompt.md`, ein
Recipe pro Nature (`nutrimat-<nature>` für alle fünfzehn, `listed: true`,
Kategorie `experimental`), zwei interne LightLlm-Recipes
(`nutrimat-judge-clubmate`, `nutrimat-critic-affogato`, `internal: true`), das
Chat-Theme `_vance/chat-themes/nutrimat.css` und das Creator-Manual
`_vance/creator/manuals/nutrimat-experiment.md`. Das Addon hängt in den
Dev-Bundles `vance-brain-all1`/`all2` mit.

## Die Turn-Schale

Die Lifecycle-Methoden (`start`/`steer`/`runTurn`/`resume`/`suspend`/
`stop`) sind `final` und implementieren den Ford-Worker-Vertrag
(`asyncSteer=false`, eine Reply pro Turn, eine Antwort lässt den Prozess
`IDLE`, Hard-Failure → Worker terminal `INCOMPLETE`). Eine Nature bricht den
Vertrag nicht — **die Basis liefert Rahmen und Mechanik, die Nature besitzt
den Loop.** `runLoop` ist abstrakt; jede Nature baut ihn aus den Primitiven:

- `round(process, ctx, in)` — ein Model-Call. Prüft **zuerst** den Interrupt
  und wirft `NutrimatInterruptedException`; die Schale fängt sie und parkt
  den Turn ohne Antwort. ESC geht damit in jedem Loop, ohne dass die Nature
  daran denken muss — sie darf die Exception nur nie schlucken.
- `dispatchTools(process, in, reply)` — Reply anhängen, alle Tool-Calls
  ausführen, Ergebnisse anhängen; liefert die Ergebnisgröße.
- `appendInterimRoundText`, `narrate`/`narrateRound` (Wortlaut der Nature),
  `haltRequested`.
- `report(process, text)` — Abrechnungs-Kanal: live in
  `nutrimatState.roundReports` vermerkt, als NOTIFY gepusht (120-Zeichen-Ping;
  Hidden-from-UI-Prozesse schweigen, die Aufzeichnung läuft weiter).
- `jsonObjectOf(text)` — das JSON-Objekt in einer Modell-Antwort (Fences und
  Prosa tolerant), für Loops, die ein strukturiertes Urteil verlangen.
- Ausgang ist ein `TurnOutcome`: `terminal(text, awaiting)`, `failed(text)`
  (Hard-Failure mit wörtlichem Text) oder `recovered(text)` (Teilarbeit,
  gegenüber einem Parent als „TASK FAILED … partial" gerahmt).

Die Natures — eigenständige Experimente, Code darf zwischen ihnen dupliziert
sein:

| Nature | Loop |
|---|---|
| `janx` | Referenz: der Ford-Worker-Loop (Stand 2026-10), kopiert. Kein Runden-Cap, Netze in `JanxSafetyNet` (Idle-Stuck mit Poll-Ausnahme/-Drossel, leere Antwort, Model-Fehler, Wallclock 60 min, opt-in `maxIterations`); Worker-Safety-Stop → „⚠️ TASK FAILED" + `INCOMPLETE`, Chat → fortsetzbar `BLOCKED` |
| `redbull` | Hartes Budget `maxIterations` (Default 40) → `NutrimatExhaustedException`, keine Rettung; Continue-Gate auf dem Primary |
| `clubmate` | Budget-Segment (Default 12), bei Erschöpfung Judge mit Text **und** Tool-Calls: `extend` oder `synthesize`; eigenes 30-min-Wallclock |
| `salitos` | Am Stop JSON `{done, reason, answer}` vom Loop selbst; `done=false` → weiter mit der eigenen Begründung; endlos, kein Limit; jede Entscheidung über `report()` |
| `absint` | Am Stop JSON `{report}` vom Loop selbst; der Bericht ist die Reply und wird über `report()` vermerkt |
| `doppio` | Nach jeder Arbeitsrunde ein eigener Entscheidungsaufruf `{done, reason, answer}`; Tool-Calls entscheiden nichts, nur `done=true` beendet den Turn; endlos |
| `filter` | Kontext pro Runde neu: Prompt/History + Notiz-Message + nur der Austausch der Vorrunde; der Agent trägt Wissen per `NOTES:` weiter |
| `cappuccino` | redbull-Budget (Recipe 12), aber jede Runde sieht „round n of N, x min elapsed" (transient, nach dem Call entfernt); kein Continue-Gate |
| `espresso` | Tool-lose Planrunde, danach Ausführung mit `STEP n:`; `PLAN REVISED:` wird gemeldet |
| `ristretto` | janx-Loop + janx-Netze (kopiert) + tool-lose Reflexion alle `reflectEvery` (3) Tool-Runden |
| `mokka` | `EXPECT:` vor jedem Tool-Call, `MATCH: yes\|no` danach (Selbstbewertung); Miss-Serie (2) → tool-lose Reflexion; Bilanz per `report()` |
| `affogato` | Am Stop greift `AffogatoCritic` (LightLlm, sieht Tool-Trace) an: `revise` → weiterarbeiten, `accept` → Reply; `maxCritiques` 3 |
| `macchiato` | Zwei Modelle über `withModel()`: worker-first (billiger Worker, starkes Modell schreibt die Antwort) oder planner-first |
| `cortado` | salitos mit eigenem Steuer-Tool `loop_decide` statt JSON — von der Nature beantwortet, nie dispatcht |
| `lungo` | absint + `REPORT:`-Zeile in jeder Tool-Runde |

Allen gemeinsam: eine leere Antwort ist ein Hard-Failure mit Text, nie ein
stiller Turn ohne Reply; salitos und absint korrigieren ein fehlendes JSON
bis zu zweimal und nehmen danach den Rohtext. Die Basis kennt nur zwei
nature-seitige Abfragen: `iterationBudget()` (für `//nutrimat status`/`set
maxturns`; durchgesetzt im Loop der Nature) und
`exhaustedStopsUntilUserInput()` (Continue-Gate, nur redbull). Tests: pro
Nature ein Loop-Test über den gemeinsamen `NutrimatLoopHarness`.

Primitive für Natures mit eigenem Loop, über `round()`/`dispatchTools()`
hinaus: `invokeTool()` (einzelner Call ohne Anhängen — cortado),
`withModel()` (zweites Modell im Turn, `EngineChatFactory.forModelSpec` —
macchiato), `LoopInputs.withToolSpecs()` (tool-lose Plan-/Reflexionsrunden
auf derselben Message-Liste), `LoopInputs.withDerivedToolSpecs()` (cortado:
aktuelle Specs plus `loop_decide`).

`ToolSurface` hält Dispatcher und Specs des Turns. Nach einer Aktivierung per
`tool_description` laden `dispatchTools()` / `invokeTool()` sie neu
(`ctx.tools()` plus Tools der aktiven Skills); `buildPromptMessages` nennt die
deferred Tools, die vom Budget demotierten in einer dynamischen
System-Message.

## Loop-Mechanik, die hält

- **Drain-Loop in `runTurn`:** die ganze Inbox pro Pass, eine
  LLM-Runde; gedrainte Inbox wird **genau einmal** verarbeitet. Der Loop
  stoppt, sobald ein Turn den Prozess geschlossen oder geparkt hat
  (CLOSED/PAUSED/SUSPENDED oder Interrupt) — Mid-Turn-Nachrichten von
  Sub-Workern feuern keinen weiteren Turn auf einem terminierten Prozess.
- **Continue-Gate (redbull):** nach einem Hard-Failure-Turn eines Primary
  verwerfen nachlaufende Background-Events mit Narration-Notiz; nur ein
  `UserChatInput` öffnet den nächsten Loop-Lauf. Der Run-State wird dabei
  **sofort** zurückgesetzt (`nutrimatState` neu mit `turns=0`,
  `awaitingUserContinue=false`), nicht erst am Turn-Ende.
- **State** pro Turn im Turn-Frame; was den Turn überlebt, liegt in
  `engineParams.nutrimatState` (tolerantes Load). Kein neuer
  `ThinkProcessStatus` — `exhausted` lebt im Turn, nicht in der DB.
- **Interim-Arbeitsprotokoll:** Zwischenrundentexte werden pro Runde
  persistiert (`kind=interim`) und laufen im Web-Chat als gedimmte
  Zwischennotizen; die finale Reply ist die kanonische Message.

## Der Judge

`NutrimatJudge` macht für clubmate genau einen schema-gebundenen
LightLlm-Call bei Erschöpfung (`nutrimat-judge-clubmate` =
`extend`/`synthesize`); er sieht den längsten Text des Modells plus die
Tool-Calls des Turns. **Ein Judge, der nicht liefern kann, blockiert den Turn
nie:** er degradiert auf `synthesize` mit der gesammelten Arbeit. salitos und
absint haben keinen Judge — Entscheidung und Abrechnung kommen vom Loop
selbst, als JSON.

## Control-Plane: `//nutrimat`

`NutrimatCommandHandler` (lazy über `ObjectProvider<AbstractNutrimat>` —
der Bean-Zyklus über den Command-Handler war der erste Live-Fund) liefert
`//nutrimat status|info|reset` für laufende Prozesse: Run-State, Budgets,
Stop-Kandidaten, Extensions. Dazu die Creator-Manual-Schnittstelle
für Loop-Experiment-Recipes.

## Tests

- Unit: `NutrimatFrameworkTest` (Schale/Vertrag), `NutrimatDrainLoopTest`
  (exactly-once, Terminal-Gates), `NutrimatPrimitivesTest` (Interim-Log,
  Tool-Dispatch, Interrupt, Report-Kanal, Narration, `jsonObjectOf`),
  `NutrimatCommandHandlerTest`, pro Nature ein Loop-Test über
  `NutrimatLoopHarness` (alle fünfzehn Natures) plus
  `NutrimatJudgeTest`. Tool-Surface pro Runde prüfen die Tests über einen
  `ArgumentCaptor` auf `in.aiChat().streamingChatModel()`.
- E2E (`qa/ai-test`, über `scripts/qa.sh`): `NutrimatBootE2ETest` (`@Tag("it")`,
  Addon-Context bootet), `NutrimatLoopsLlmTest` / `NutrimatWorkerLlmTest`
  (`@Tag("llm")`, echte Loop-Läufe inkl. Narration; nur die ersten fünf
  Natures).
- Vergleichs-Lane (`qa/benchmark`, Package `de.mhus.vance.benchmark.nutrimat`):
  `AbstractNutrimatLoopBenchmark` (sechs Aufgaben, mechanisch bewertet) +
  eine Subklasse pro Nature. `scripts/qa.sh benchmark -Dtest='Nutrimat*Benchmark'`.

## Eine neue Nature anlegen

1. Package `nutrimat/<name>/`, Klasse `Nutrimat<Name>` extends
   `AbstractNutrimat`, `@Component` — die Registry-Indizierung prüft die
   ID (`[a-z0-9]+`).
2. `runLoop` aus den Primitiven bauen — die Nature, die dem Experiment am
   nächsten ist, als Vorlage kopieren. `NutrimatInterruptedException` nie
   schlucken, eine leere Antwort nie als Reply akzeptieren.
3. Recipe `_vance/recipes/nutrimat-<name>.yaml` (`listed: true`,
   `category: experimental`) auf Basis der anderen — gleicher Prompt,
   `promptPrefix` für nature-spezifische Worte.
4. Testklasse + eine Subklasse `Nutrimat<Name>Benchmark` in der
   Vergleichs-Lane.

Details und Verträge: `specification/nutrimat-engine.md` (§3
Außenvertrag, §4 Loop-Taxonomie).