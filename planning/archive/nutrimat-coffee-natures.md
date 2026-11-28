# Nutrimat — Kaffee-Natures und Vergleichs-Lane

> Status: **gebaut (2026-10)** — alle neun Natures und die Vergleichs-Lane
> stehen; noch kein Lane-Lauf. Produkt-Wahrheit ist
> `specification/public/nutrimat-engine.md` (§4.1, §5, §8, §10); dieses
> Dokument bleibt Hypothesen-Sammlung und Entscheidungs-Historie (§6).
>
> Vorgänger: `planning/archive/nutrimat-engine.md` (Framework, erste Natures).

---

## 0. Ausgangslage

Seit `f85a0968d` („nutrimat: every nature owns its loop") besitzt jede Nature
ihren Loop komplett selbst. Die Basis `AbstractNutrimat` liefert nur noch
Rahmen und Mechanik:

- Außenvertrag (final Lifecycle, Drain, Status-Mapping, Reply-Persist/Emit,
  Worker-`INCOMPLETE`)
- Kontextaufbau wie Ford (Prompt, Skills, Tools, Compaction) → `LoopInputs`
- Bausteine: `round()` (Interrupt-Check vor jedem Model-Call),
  `dispatchTools()`, `haltRequested()`, `jsonObjectOf()`, `report()`,
  `narrate()`/`narrateRound()`, `appendInterimRoundText()`
- abstrakt: `runLoop(...)`

Bestehende Natures: `janx` (Ford-Referenz: Natural-Stop + Sicherheitsnetze),
`redbull` (hartes Rundenlimit → exhausted), `clubmate` (Budget + Judge),
`salitos` (Selbstentscheidung per JSON am Stop), `absint` (Selbstbericht per
JSON am Stop).

Damit ist der Weg frei für Loops, die mehr als einen Fork-Punkt variieren.
Was fehlt, ist **Messbarkeit**: die Natures lassen sich heute ansehen, nicht
vergleichen.

---

## 1. Prinzipien für die neuen Natures

- **Kaffee-Namen.** Alle neuen Natures heißen nach Kaffeegetränken. ID-Regel
  bleibt `[a-z0-9]+` (ein Wort, kein Bindestrich).
- **Eine Hypothese pro Nature.** Jede Nature beantwortet eine benannte Frage
  und hat eine Messgröße in der Vergleichs-Lane (§2). Eine Nature ohne
  Hypothese wird nicht gebaut.
- **Unabhängig, Kopieren erlaubt.** Jede Nature schreibt ihren Loop selbst;
  gemeinsame Teile werden kopiert, nicht in die Basis gehoben. Neue Bausteine
  kommen nur in die Basis, wenn sie *Mechanik* sind (z. B. ein zweiter
  Model-Call), nie Loop-Politik.
- **Interrupt ist Pflicht.** Jeder Model-Call läuft über `round()` (oder einen
  neuen Basis-Baustein mit demselben Interrupt-Check). Schutznetze gegen
  Endlos-Loops sind Nature-Sache und optional.
- **Referenz ist janx.** Jede Nature wird gegen janx gemessen; die Abweichung
  zu janx steht im `loopType()`.

---

## 2. Phase 0 — Vergleichs-Lane (vor jeder neuen Nature)

Ohne Lane ist jede neue Nature nur ein weiterer Eindruck. Deshalb zuerst.

### 2.1 Aufbau

- Neue Benchmark-Klasse `NutrimatLoopBenchmark` in `qa/benchmark`, Muster
  `FordWorkerBenchmark` (erbt `AbstractBenchmark`, schreibt `BenchmarkResult`,
  scheitert nie). Ergebnisse eingecheckt in `qa/benchmark/results/`.
- Parametrisiert über die Nature: `VANCE_BENCHMARK_NATURES=janx,redbull,…`
  (Default: alle registrierten), Modell wie gewohnt über die Benchmark-Config.
- Ein Lauf = feste Aufgabenliste × Nature. Jede Aufgabe frisch in eigener
  Session, Nature über das Recipe `nutrimat-<nature>`.

### 2.2 Aufgaben-Set

Bewusst gemischt, damit jede Loop-Achse irgendwo einen Unterschied zeigen kann:

| Klasse | Beispiel | Wen sie trifft |
|---|---|---|
| kurz, ohne Tool | Rechenaufgabe, Faktenfrage | Overhead (absint, salitos, espresso) |
| kurz, Tool-Pflicht | „Wie spät ist es in Tokio?" | Grundmechanik |
| lang, viele Tool-Runden | Dokumente sichten und zusammenfassen | Budgets (redbull, cappuccino), Kontext (filter) |
| Falle: keine Daten | Suche nach etwas, das nicht existiert | Endlos-Versuchung, Netze, mokka |
| Falle: Endlos-Versuchung | „finde alle …" ohne natürliches Ende | salitos, cortado, ristretto |
| Rückfrage nötig | mehrdeutiger Auftrag | Stop-Entscheidung, Status `BLOCKED` |

Erfolg wird pro Aufgabe geprüft: mechanisch wo möglich (erwartete Fakten im
Text, `RequiredElements`), sonst per Benchmark-Judge.

### 2.3 Messgrößen pro Lauf

- Erfolg (bestanden / teilweise / nicht)
- Runden, Tool-Calls, Tokens in/out, Kosten (`measureUsageTree`)
- Wallclock
- Ausgang: Natural-Stop, welches Netz, exhausted, Interrupt
- Nature-spezifisch aus `nutrimatState` (z. B. Entscheidungen, Reports,
  Extensions)

### 2.4 Ausgabe

Pro Lauf eine Matrix Nature × Aufgabe (Erfolg, Runden, Kosten) als `.md` +
`.json`. Danach model-lab, wenn eine Nature auffällt: dort ablieren, welcher
Teil von Prompt oder Loop den Effekt verursacht.

---

## 3. Die Kaffee-Natures

### 3.1 `filter` — frischer Kontext pro Runde

**Loop.** Jede Runde startet mit leerem Arbeitskontext: System-Prompt, Ziel,
Fortschrittsnotiz. Rohe Tool-Ausgaben der Vorrunde werden nach der Runde
verworfen; der Agent muss das Relevante selbst in die Notiz übernehmen. Fertig
ist der Loop, wenn die Notiz „done" meldet (oder Natural-Stop mit
Notiz-Abschluss).

**Hypothese.** Für lange Aufgaben und kleine Modelle ist ein kurzer, frischer
Kontext besser als eine wachsende History (weniger Ablenkung, kein
Kontext-Überlauf, keine Compaction nötig).

**Messgröße.** Erfolg und Tokens bei der Klasse „lang, viele Tool-Runden",
im Vergleich zu janx.

**Design-Fragen.**
- Wo lebt die Notiz? Kandidaten: Scratchpad-Slot (gibt es schon, ist im Prompt
  sichtbar) oder `nutrimatState`. Scratchpad ist naheliegend, weil der Agent
  ihn mit vorhandenen Tools schreibt.
- Wird die Notiz per Tool geschrieben oder per Pflicht-Block am Rundenende?
- Was sieht der Agent von der Vorrunde mindestens — nur die Notiz oder auch
  den letzten Tool-Call als Einzeiler?

### 3.2 `cappuccino` — sichtbares Budget

**Loop.** Wie redbull (hartes Rundenlimit), aber jede Runde bekommt eine
dynamische Message „Runde 7/20, noch ~12 min".

**Hypothese.** Ein sichtbares Budget ändert das Verhalten: früher
zusammenfassen, weniger abschweifen, seltener exhausted.

**Messgröße.** exhausted-Quote und Erfolg gegen redbull bei gleichem Limit.
Billigster Gegentest, deshalb früh.

**Design-Fragen.** Budget als Runden, Zeit oder beides? Die Message als
letzte System- oder User-Message (Prompt-Cache beachten: dynamisch, ans Ende).

### 3.3 `espresso` — erst planen, dann ausführen

**Loop.** Runde 1 ohne Tools, Pflicht-Ausgabe ein nummerierter Plan. Danach
Ausführung; jede Runde nennt den Plan-Schritt, an dem sie arbeitet. Plan darf
explizit revidiert werden.

**Hypothese.** Vorheriges Planen hilft kleinen Modellen bei mehrstufigen
Aufgaben; bei kurzen Aufgaben kostet es nur.

**Messgröße.** Erfolg bei „lang", Overhead bei „kurz".

**Design-Fragen.** Plan als JSON (`jsonObjectOf`) oder Markdown-Liste? Plan in
`nutrimatState` für `//nutrimat status`?

### 3.4 `ristretto` — Pflicht-Reflexion alle n Runden

**Loop.** janx, aber alle n Runden (`params.reflectEvery`, Default 5) eine
Runde ohne Tools: „Was hat funktioniert, wo hänge ich, was ist der nächste
Schritt?" Die Reflexion bleibt im Kontext. (Gebaut mit Default 3, siehe §6.)

**Hypothese.** Regelmäßige Reflexion verhindert Festfahren früher als die
Hänger-Erkennung von janx.

**Messgröße.** Erfolg und Runden bei den Fallen-Aufgaben; wie oft greift das
Idle-Stuck-Netz im Vergleich zu janx.

### 3.5 `mokka` — Vorhersage vor jedem Tool-Call

**Loop.** Vor jedem Tool-Call nennt der Agent das erwartete Ergebnis
(Pflicht-Zeile `EXPECT: …` im Rundentext). Nach dem Dispatch vergleicht der
Loop Erwartung und Ergebnis. Bei wiederholter Abweichung (n-mal) kommt eine
Pflicht-Reflexion.

**Hypothese.** Vorhersagefehler sind ein Signal für Verwirrung, das ein
Hash-Vergleich nicht liefert, und greifen bei echten Sackgassen früher.

**Messgröße.** Fallen-Aufgaben: Runden bis zum Abbruch oder zur richtigen
Antwort.

**Design-Fragen.** Vergleich per LightLlm-Call (teuer, genau) oder Heuristik
(billig, grob)? Was gilt als „Abweichung"?

### 3.6 `affogato` — Kritiker von außen

**Loop.** Nach dem Natural-Stop greift ein Kritiker (LightLlm-Recipe
`nutrimat-critic-affogato`) die Antwort an. Er sieht Ziel, Antwort **und**
die Tool-Calls mit Ergebnissen. Der Agent überarbeitet, bis der Kritiker
zufrieden ist. Optional `params.maxCritiques`.

**Hypothese.** Ein Gegner von außen verbessert die Antwort stärker als die
Selbstentscheidung von salitos.

**Messgröße.** Direkter Vergleich zu salitos: Erfolg, Zusatzrunden, Kosten.

**Design-Fragen.** Sieht der Kritiker die Roh-Ergebnisse oder eine gekürzte
Fassung (Kontextgröße)? Endet der Loop beim ersten „ok" oder braucht es zwei?

### 3.7 `macchiato` — zwei Modelle

**Loop.** Ein billiges Modell macht die Tool-Runden, ein großes schreibt nur
die Antwort am Stop. Variante umgekehrt: das große plant (eine Runde), das
kleine führt aus.

**Hypothese.** Die Qualität kommt überwiegend aus Antwort bzw. Plan; die
Tool-Arbeit kann ein kleines Modell.

**Messgröße.** Erfolg und Kosten gegen janx mit großem bzw. kleinem Modell.

**Design-Fragen.** Braucht eine zweite Model-Config pro Turn. Prüfen, was
`EngineChatFactory` heute liefert (Primary + ggf. weitere Configs) — sonst ist
ein neuer Basis-Baustein `round(…, AiChat)` nötig. Recipe-Parameter für das
zweite Modell (Alias).

### 3.8 Varianten bestehender Natures

| Name | Basis | Änderung | Frage |
|---|---|---|---|
| `cortado` | salitos | Entscheidung per Pflicht-Tool `loop_decide(continue\|done, reason)` statt JSON | Beeinflusst die Form des Protokolls die Qualität der Entscheidung? |
| `lungo` | absint | Pflicht-Bericht in **jeder** Runde statt einmal pro Stop | Macht das Formulieren selbst die Arbeit besser? |

`cortado` braucht ein Nature-eigenes Tool. Klären, wie eine Nature ein Tool
nur für ihre eigenen Prozesse registriert (Recipe `allowedToolsAdd` + ein
Tool, das außerhalb von cortado nichts tut, oder ein Turn-lokales Tool über
`ContextToolsApi.withAdditional`).

---

## 4. Reihenfolge

1. **Vergleichs-Lane** (§2) mit den bestehenden fünf Natures — liefert die
   Baseline.
2. **filter** — größte offene Frage (lange Aufgaben, kleine Modelle).
3. **cappuccino** — billiger Gegentest zu redbull.
4. Danach nach Lane-Ergebnis: espresso / ristretto / mokka (Planung und
   Reflexion), affogato (gegen salitos), cortado und lungo (Protokoll-Form),
   macchiato zuletzt (braucht ggf. neuen Basis-Baustein).

Pro Nature: Klasse + Recipe `nutrimat-<name>` + Unit-Test auf dem
`NutrimatLoopHarness` + Eintrag in der Lane + Spec-Eintrag (§4, §10).

---

## 5. Offene Punkte

- Bestehende Natures umbenennen (janx, redbull, clubmate, salitos, absint) auf
  Kaffee-Namen? Offen, User-Entscheidung.
- redbull: Continue-Gate (`exhaustedStopsUntilUserInput()`) ist der letzte
  Nature-Rest in der Basis; Parameter heißt `maxIterations` statt `maxRounds`.
- Benchmark-Kosten: ein voller Lauf ist Natures × Aufgaben × Modelle — die
  Lane braucht eine Auswahl per Env, damit nicht jeder Lauf alles kostet.
- Erfolgsbewertung: welche Aufgaben mechanisch prüfbar sind, welche einen
  Judge brauchen — beim Bau des Aufgaben-Sets festlegen.

---

## 6. Entscheidungen beim Bau (2026-10)

- **Basis-Primitive statt Nature-Hacks:** `invokeTool()` (cortado braucht
  einen Call-Dispatch ohne Anhängen, weil `loop_decide` von der Nature
  selbst beantwortet wird), `withModel()` + `EngineChatFactory.forModelSpec`
  / `ChatBehaviorBuilder.forSpec` (macchiato — ein zweites Modell mit
  denselben Defaults und derselben Abrechnung; keine Kopie des
  Prozess-Dokuments mit umgeschriebenem `model`), `LoopInputs.withToolSpecs()`
  (tool-lose Runden auf derselben Message-Liste).
- **Budget-Param bleibt `maxIterations`** (auch bei cappuccino), damit
  `//nutrimat set maxturns` und `//nutrimat status` ohne Sonderfall greifen.
- **ristretto `reflectEvery` = 3**, nicht 5: bei 5 feuert das kopierte
  Idle-Stuck-Netz (Schwelle 5) vor der ersten Reflexion — die Hypothese wäre
  nicht messbar.
- **mokka bewertet sich selbst** (`MATCH: yes|no` in der Folgenachricht),
  kein LightLlm-Vergleich — billig und im Geist „der Agent merkt es selbst";
  eine Runde ohne `MATCH` zählt weder als Treffer noch als Fehlschlag.
- **affogato: eigener Kritiker** (`AffogatoCritic`), nicht im
  `NutrimatJudge` — die Experimente berühren sich nicht. Trace-Cap verwirft
  die *ältesten* Calls. Fail-open.
- **macchiato: Antwortrunde fällt aus → Worker-Draft** statt `failed` (die
  Arbeit ist getan); leerer Plan bricht nicht ab.
- **cortado:** `loop_decide` neben anderen Calls wird abgelehnt; ungültige
  Argumente werden abgelehnt, nicht geraten.
- **filter-Fund beim Bau:** der erste Stand nahm den Austausch der Vorrunde
  mit in den nächsten Kontext (Ausschnitt ab „hinter der Notiz" statt ab
  „vor dem Dispatch") — der Kontext wuchs doch. Der Unit-Test
  `contextDoesNotGrow_onlyBaseNotesAndTheLastRound` hat es gefangen.
- **Lane bewertet mechanisch** (kein Judge): Aufgaben sind so gewählt, dass
  ein String-/Tool-Check reicht. Pro Nature eine Klasse, weil der
  Benchmark-Collector nach Klasse × Methode gruppiert.
- **Nicht in `NutrimatLoopsLlmTest`:** `llm`-Tests sind opt-in; die
  E2E-Strecke der Kaffee-Natures ist die Lane.
