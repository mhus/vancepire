# Session-Loop-Extraktion — der geteilte Kontroll-Loop der Engine-Identitäten

> Status: **IMPLEMENTIERT (Session 2026-10)** — F1–F7 abgenickt und gebaut.
> Implementierungs-Beschreibung: `readme/session-loop-extraction.md`.
> Auslöser: Die Marvin-F2-Entscheidung sagte bewusst „4. Kopie, Extraktion
> sobald eine vierte Engine dasselbe braucht" — die vierte Kopie ist mit
> `MarvinSessionLoop` gebaut. Diese Analyse ist jener Folgeschritt.
>
> Befragte Loops: `HactarSessionLoop` (767 Z.), `VogonSessionLoop`
> (780 Z.), `MarvinSessionLoop` (800 Z.) — plus `ZaphodEngine` Session-Mode
> als Grenzfall. Codebasis: `vance-brain/.../{hactar,vogon,marvin}/`.

---

## 0. Befund — was wirklich identisch ist

Mechanischer Vergleich (normalisiert: Engine-Namen ersetzt, Kommentare
weg, Whitespace kollabiert; Methoden-Hash-Vergleich über alle drei Loops):

**Normalisiert byte-identisch in allen dreien** (~330 Zeilen pro Loop):

| Methode/Record | Umfang | Inhalt |
|---|---|---|
| `turnFor` | ~65 Z. | kompletter Turn: Status RUNNING, Guards, splitInbox, EngineChat-Bundle, Compaction, Tool-Loop, Reply-Persistenz + `emitReply`, Exit-Status im finally. **Einzige Differenz: ein Log-Wort** („Hactar.steer" vs „Marvin.turn" — Zufall, kein Semantik-Unterschied) |
| `runToolLoop` | ~55 Z. | Status-/Halt-Interrupt-Checks pro Iteration, ChatRequest-Bau, Best-Free-Text-Recovery, `maxIters`-Backstop, awaiting-Semantik (`parentProcessId == null`) |
| `streamOneIteration` | ~48 Z. | Chunk-Batching, WS-Stream-Publish, LlmCallTracker, Timeouts |
| `buildPromptMessages` | ~55 Z. | Composer + Memory-Block + Status-Block-Hook + Discovery-Blöcke + dynamische Hälften + History-Strength-Filter + Extras |
| `renderForLlm` / `renderPayloadValue` / `escapeAttr` / `escapeText` | ~35 Z. | `<process-event>`-Rendering, Machine-Facts-zuerst |
| `invokeOne` / `parseArgs` / `errorJson` ×2 | ~25 Z. | Tool-Dispatch, ToolException-als-Result |
| `lastUserInputAt`, `param`/`paramString`/`paramInt`, `engineDefaultPrompt` | ~25 Z. | Helfer |
| `TurnOutcome` / `ToolLoopResult` / `StreamResult` | ~8 Z. | Records (identische Felder in allen dreien) |

**Mit Varianz — aber Varianz ist klein und strukturiert:**

| Methode | Varianz-Achse |
|---|---|
| `splitInbox` | (a) Skip-Predikat: Hactar verwirft `WAKEUP_SENDER`-UCIs (synthetische Wecks), Vogon/Marvin kein Skip. (b) Note-Predikat: Hactar schreibt keine Event-Notes (seine Engine schreibt `[phase]`-Notes selbst), Vogon `[run]`, Marvin `[tree]`. |
| `statusBlock` | **Der einzige echte engine-spezifische Teil**: Hactar (Phase-Zustand + Live-Console-Tail), Vogon (Journal-Projection + offenes Gate), Marvin (Node-Dokumente + offene Inbox-Fragen). Das ist die Authority-Projektion der jeweiligen Engine — Kopieren wäre genau falsch. |
| `preview` | Hactar 1-arg (fix 400), Vogon/Marvin 2-arg. Trivial. |
| `SYSTEM_PROMPT` / `DEFAULT_PROMPT_PATH` | Engine-Persona und Prompt-Pfad. |

**Nur in einer Engine:** `appendRunNote`/`describeRun`/`isTerminal`/
`elapsedSeconds` (Vogon), `appendTreeNote`/`appendUserControls` (Marvin),
`renderValue` (Hactar+Vogon) — alles Status-Block-Werkzeug.

**Bilanz:** Von je ~800 Zeilen sind ~330 der geteilte Kontroll-Loop, ~150
Status-Block + engine-spezifische Deps, der Rest Javadoc/Importe/Notizen.
Extraktion: 2347 Z. → Basisklasse ~400 Z. + 3 Adapter ~200 Z. ≈ 1000 Z.,
und eine künftige Identität kostet ~200 statt ~800 Zeilen.

## 1. Zaphod-Abgrenzung — andere Familie

Zaphods Session-Mode ist **kein Ford-Loop** und kann hier weder geben
noch nehmen: Seine „Identität" ist der Synthesizer über Head-Antworten —
Turn-Boundary (drain → UCIs zu einem `turnGoal` falten) → Head-Fan-out →
ein einziger Synthese-LLM-Call. Kein Tool-Loop, kein Streaming-Agent, der
mit dem Nutzer führt. Was Zaphod teilt, sind engine-seitige Session-Idiome
(`sessionMode`-Param, „Prozess überlebt seine Turns", TodoList-Pflege,
Drain-nur-an-der-Boundary) — je ~5 Zeilen pro Engine, idiommäßig gepflegt,
keine Extraktions-Substanz. **Fazit: Zaphod bewusst draußen lassen.** Ein
erzwungenes gemeinsames Abstrakt über Ford-Loop und Head-Fan-out wäre
eine falsche Verallgemeinerung (zwei Kontrollmodelle, eine Schale gäbe
eine Schale, die keins von beiden gut ist).

## 2. Was NICHT in die Extraktion wandert

- **Status-Blöcke** (F3): Authority-Projektion je Engine — bleiben
  abstrakt/im Adapter.
- **Wake-Semantiken**: liegen ohnehin in den Engines
  (`prepareSessionMessage`/Gate-Fast-Path bei Vogon, `narrateTerminal`/
  `relayOpenQuestion` bei Marvin) — nicht Teil der Loops.
- **Engine-Gabeln** (`sessionMode`/`chatIdentity`/`runSessionTurn`):
  engine-spezifisch per Design.
- **Hactars RunService/StateStore/ProgressRing-Abhänglichkeiten**: nur
  Status-Block-Konsumenten, nicht Loop-Kern.

---

## 3. F-Fragen (alle entschieden — Neigungen wurden umgesetzt)

### F1 — Vererbung oder Komposition?

- **Weg A: Template-Methoden-Basis** (`AbstractEngineSessionLoop`):
  `turnFor`/`runToolLoop`/Streaming/Prompt-Assembly als `final` im
  Basistyp, abstrakte Hooks: `engineName()`, `noteTag()`,
  `fallbackSystemPrompt()`, `defaultPromptPath(process)`,
  `statusBlock(process)`, `skipUserInput(uci)`, `eventNote(event)`.
  Vorbild im Codebase: `AbstractNutrimat` („Turn-Schale"). Nachteil:
  Lombok `@RequiredArgsConstructor` vererbt nicht — die Basis braucht
  einen expliziten protected Konstruktor über die ~18 geteilten Deps
  (oder ein Deps-Bundle-Record), und jeder Adapter ruft `super(...)`
  expliziv auf.
- **Weg B: Komposition** (`EngineTurnDriver` @Component + kleines
  `SessionLoopProfile`-Record): Adapter bleiben dünne @Component-Klassen
  mit ihren eigenen Deps + dem Driver; `turnFor` delegiert. Kein
  Konstruktor-Problem, Driver isoliert testbar. Nachteil: das Profil ist
  ein Parameter-Bündel, Hooks sind Lambdas statt sichtbarer
  überschriebener Methoden.

**Neigung: Weg A.** Das AbstractNutrimet-Precedent passt, abstrakte
Hooks sind im Review sichtbarer als Lambda-Profile, und die drei Adapter
bleiben echte Typen statt Delegations-Fassaden. Das
Konstruktor-Ärgernis ist einmalig und ehrlich (explizite Deps sind ein
Feature, kein Bug).

### F2 — `splitInbox` als Vorlage mit zwei Predikaten?

`splitInbox` ist heute `static` (Testzugriff). Variante 1: bleibt
static, bekommt die zwei Hooks als Parameter
(`Predicate<UserChatInput> skip`, `Function<ProcessEvent,String> note`)
— die drei statischen Tests bleiben fast unangetastet. Variante 2: wird
Instanzmethode auf der Basis und die Adapter überschreiben die zwei
Predikate als Methoden. **Neigung: Variante 1** — die statischen
SplitInbox-Tests aller drei Loops prüfen genau den heiklen F3-Vertrag
(Note-Writer, Skip, Best-Effort) und bleiben so als Regressionsschild
byte-nah erhalten.

### F3 — Status-Block: abstrakt, mit welcher Signatur?

`abstract String statusBlock(ThinkProcessDocument process)` — die
Adapter holen ihre frische Authority (Projection/Journal/Nodes) selbst.
Kein Cache, kein Interface dazwischen; die „Node-Dokumente sind die
Autorität"-Regel bleibt im Adapter sichtbar. **Neigung: so schmal wie
das.**

### F4 — Extraktionsumfang in v1: alles oder staging?

Option „nur der heiße Kern" (Tool-Loop + Streaming + Helfer, aber turnFor
bleibt pro Engine) wirkt sicherer, ist aber der schlechtere Deal: turnFor
ist die eigentliche Kopie (65 Z., nur ein Log-Wort Differenz), und der
nächste Loop-Autor würde ihn wieder kopieren. **Neigung: komplett —
turnFor inclusive**, Log-Präfix als `engineName()`-Hook. Die `preview`-
Differenz kollabiert auf die 2-arg-Form (Hactar-Call-Sites sind intern).

### F5 — Teststrategie

Alle bestehenden Loop-Tests sind verhaltensbasiert (SplitInbox-Tests,
Engine-Session-Tests mit gemocktem Loop) und müssen ohne Semantik-Änderung
grün bleiben. Neu: ein `EngineTurnDriver`/Basisklassen-Test, der den
geteilten Kern einmal testet (Interrupt-Exit, Best-Free-Text-Recovery,
maxIters-Backstop, Exit-Status-Mapping) — heute ist das Logik, die
dreifach ungetestet nur über die Engines indirekt getestet wird.
**Neigung: SplitInbox-Tests adaptieren (F2-Variante 1), einen Kern-Test
neu, Engine-Session-Tests unverändert grün verlangen, `wb build` als
Gate.**

### F6 — Zielort

`de.mhus.vance.brain.thinkengine` (Engine-Infrastruktur, wo auch
`SteerMessage`/`ThinkEngineContext` wohnen) — nicht ein neues
`brain/agent`-Package (kein neues Konzept, nur Umzug von Bestehendem).
**Neigung: `thinkengine`.**

### F7 — Reihenfolge

Ein Schritt, nicht drei: alle drei Loops im selben Commit umstellen —
ein halb extrahierter Zustand (Basis + 1 Adapter + 2 Kopien) wäre der
schlechteste aller Zustände und würde driften, bis der zweite Adapter
nachkommt. **Neigung: ein Commit, alle drei.**

---

## 4. Entscheidungen (Kurzfassung, umgesetzt)

| F | Neigung |
|---|---|
| F1 | Template-Methoden-Basis `AbstractEngineSessionLoop` (AbstractNutrimat-Precedent) |
| F2 | `splitInbox` bleibt static, Predikate als Parameter; statische Tests bleiben |
| F3 | Status-Block abstrakt, einzeilige Signatur, Autorität bleibt im Adapter |
| F4 | komplett: turnFor inclusive; Log-Präfix als Hook; `preview` auf 2-arg vereinheitlicht |
| F5 | SplitInbox-Tests adaptieren, neuer Kern-Test, Engine-Session-Tests unverändert grün |
| F6 | `brain/thinkengine` |
| F7 | alle drei Loops in einem Commit |

## 5. Risiko-Bewertung

- **Verhaltens-Identität**: Die Extraktion ist rein mechanisch (Methoden
  wandern, Hooks sind die einzigen neuen Nähte). Die SplitInbox-Tests
  sichern F3, die Engine-Session-Tests sichern die Gabeln, `wb build`
  sichert den Rest.
- **Drift-Gewinn**: Der `MAX_TOOL_ITERATIONS`/`STREAM_TIMEOUT`/
  Interrupt-/Recovery-Code ist heute dreifach vorhanden und driftet
  bereits („steer" vs „turn"-Log, `preview`-Arity). Ein Ort beendet das.
- **PMD-Baseline**: Zwei `PreserveStackTrace`-Einträge (Vogon+Marvin)
  kollabieren auf einen (oder verschwinden, wenn der Hash-Konflikt in
  der Basis gefixt wird — gleiche Ursache in allen dreien).
- **Kein Nutzen-Risiko**: Zaphod bewusst draußen (§1) — die Extraktion
  zwingt niemandem eine Schale über, der nicht hineinpasst.

## 5a. Abweichungen vom Plan

Eine, klein: `turnFor` ist **nicht `final`** (F1 sah final vor). Die
Engine-Session-Tests mocken die konkreten Loops (`mock(VogonSessionLoop.
class)` + `when(turnFor(...))`), und Mockito kann final deklarierte
Basismethoden auf Subclass-Mocks nicht abfangen. Der Template-Method-
Vertrag steht im Javadoc; alles andere am Plan ist wörtlich umgesetzt.

## 6. Referenzen

- Loops: `vance-brain/.../hactar/HactarSessionLoop.java`,
  `vogon/VogonSessionLoop.java`, `marvin/MarvinSessionLoop.java`
- Zaphod-Session: `vance-brain/.../zaphod/ZaphodEngine.java`
  (`runSessionTurnBoundary`, `runSynthesis`, `finishSessionTurn`);
  `planning/archive/zaphod-session-mode.md`
- Entscheidungen: `planning/archive/hactar-agent-identity.md`,
  `readme/vogon-agent-identity.md` F2/F3,
  `planning/archive/marvin-agent-identity.md` F2 („Marvin soll der letzte Klon
  sein")
- Template-Precedent: `vance-brain/.../nutrimat/AbstractNutrimat.java`
