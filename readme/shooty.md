# Shooty (Guard-System) — Implementierung

> Gebaut 2026-09-10. Spec: [`specification/public/shooty.md`](../specification/public/shooty.md).
> Design-Historie und die mit dem User abgestimmten Entscheidungen:
> `planning/archive/shooty.md`. Hervorgegangen aus dem
> Completion Guard v2 — der Umbau war bewusst additiv: ohne `guard:`-Config
> ist jeder Point ein No-op, und die STOP/TERMINATE-Semantik ist unverändert.

Shooty läuft als JS-Skript an vier **Points**: Yield-Punkt (STOP/TERMINATE,
weiterhin fail-open, Round-Cap), Turn-Start (START, pro echtem User-Turn,
fail-open) und Command-Dispatch (COMMAND, **fail-closed** — Veto oder
Skript-Fehler failed den Command hart und bricht die Skill-Sequenz ab).
Codename innen (`ShootyGuardService`), Oberflächen bleiben `guard`
(`vance.guard.*`, `//guard`, `guard:`-Recipe-Block).

## Kernstücke

| Datei | Rolle |
|---|---|
| `recipe/GuardPoint.java` | Trigger-Modell (umbenannt aus `GuardTrigger`): `START`, `COMMAND`, `STOP`, `TERMINATE`, `BOTH`; YAML-Feld heißt weiter `trigger`, `maxRounds` wird nur am Yield-Punkt ausgewertet |
| `guard/ShootyGuardService.java` | der Service (umbenannt aus `CompletionGuardService`): `evaluate` (Yield), `runStartGuards` (Turn-Start, nach `resetIfUserTurn`), `gateCommand` (Command-Gate), geteilter `runGuardScript`-Lauf, Re-Entranz-Marker `inGuardRun()` |
| `script/GuardScriptHost.java` | Point-Hooks: `continueWith` (STOP/TERMINATE, cap-aware), `deny` (COMMAND), `activateSkill` (jeder Point), `setTurnPrompt` (START — ersetzt den System-Prompt des Turns komplett); Point-fremde Ops werfen `ScriptHostException` |
| `script/VanceScriptApi.java` (`ScriptGuardApi`) | Surface `vance.guard.*` + `point`, `command` (`{name, args}`), `deny`, `activateSkill` |
| `command/EngineCommandDispatcher.java` | Gate zwischen Handler-Lookup und `handle`; exempt: Verb `guard` (Abschaltweg `//guard clear`) und aktiver Re-Entranz-Marker |
| `command/EngineCommandResult.java` | 4. Komponente `deniedByGuard` (+ Factory `guardDenied`) — Outcome bleibt `ERROR`, aber die Sequence erkennt das Veto |
| `skill/SkillCommandRunner.java` | Sequence-Abort bei `deniedByGuard` (auch `deactivate:`-Cleanup); Best-Effort bleibt für reguläre Handler-Fehler |
| `guard/GuardTurnContextHandler.java` | `TurnContextHandler`: wendet die START-Guard-Prompt-Ersetzung an — ersetzt vor jedem LLM-Request alle `SystemMessage`s durch den Guard-Text (ephemeral, nie in der History); ohne gesetzten Text No-op |

## Verdrahtung

- **Yield:** `StructuredActionEngine.runCompletionGuard` (Arthur/Eddie) +
  `FrankieEngine` (beide Stop-Pfade) — unverändert aus v2.
- **Turn-Start:** `StructuredActionEngine.guardsOnTurnStart` (Arthur/Eddie,
  nach `resetIfUserTurn` — verbindliche Reihenfolge: erst Budget/Scratch-Reset,
  dann Start-Guards auf sauberer Tafel) + `FrankieEngine.runTurn` direkt nach
  `drainPending` (vor Prompt-Bau, damit `activateSkill` im selben Turn greift)
  + `Ford.runTurnFor` am Turn-Kopf (der `steer()`-Eingang läuft mit über
  dieselbe Methode). Trillian erbt `FrankieEngine.runTurn` — START läuft
  über Frankies Anker mit, kein eigenes Wiring nötig.
- **Command:** `EngineCommandDispatcher.dispatch` → `gate()` →
  `ShootyGuardService.gateCommand`.
- **Lazy-Kanten gegen Zyklen:** Dispatcher → `ObjectProvider<ShootyGuardService>`,
  Shooty → `ObjectProvider<SkillSteerProcessor>` (beide Muster wie der
  bestehende `ThinkEngineService`-Provider).

## Die Entscheidungen, die man wissen muss

1. **Fail-Strategie ist eine Point-Regel, keine Guard-Regel**: STOP/START
   fail-open (Skript-Fehler blockiert nie), COMMAND fail-closed (definierter
   Guard + Fehler = hartes Verweigern). „Der Guard blockiert nie" gilt
   nur noch für die ersten zwei.
2. **Der Guard bewacht sich nicht selbst**: ein `InheritableThreadLocal`-Marker
   (inheritable, weil GraalJS auf einem Watchdog-Kind-Thread evaluiert) läuft
   um jeden Skript-Lauf; das COMMAND-Gate überspringt damit alles aus einem
   Guard-Lauf — LightLm-Calls des Skripts und die Activate-Sequenz von
   `activateSkill`. Gespawnte Children sind nicht erfasst (neuer Process,
   eigenes Recipe, eigene Guards — gewollt).
3. **START entscheidet im Skript, nicht in der Config**: der Point feuert pro
   echtem User-Turn (`fromUser ≠ _guard`, gleiche Erkennung wie
   `resetIfUserTurn`); „einmal pro Process" macht das Skript selbst über
   `sessionValues` (überlebt den Loop-Scratch-Wipe pro User-Turn).
4. **`maxRounds` nur am Yield-Punkt**: START feuert einmal pro Turn, COMMAND
   einmal pro Command — dort ist der Backstop das 30s-Skript-Timeout, eine
   continueWith-Spirale kann an diesen Points strukturell nicht entstehen.
5. **Geteilte Laufzeitumgebung:** die Scratch-Stores sind per Process bzw.
   Session keyed, nicht per Point — Start-Guard-Flags sind im Stop-Guard lesbar.
6. **Turn-Prompt-Ersetzung (Nachtrag):** `setTurnPrompt` am START-Point ist
   bewusst **nicht additiv** — der Guard, der ersetzt, besitzt die Framing des
   Turns; ein Text pro Turn (letzter Aufruf gewinnt), geräumt am nächsten
   echten User-Turn vor dem Start-Guard-Lauf, `_guard`-Folge-Turns erben ihn.
   By default kein Eingriff: ohne `setTurnPrompt` bleibt der Recipe-Prompt.
   Umgesetzt über `GuardTurnContextHandler` — Engine-Abdeckung gratis über die
   `TurnContextHandlerRegistry`, kein Per-Engine-Wiring.

## Tests

- `ShootyGuardServiceTest` (27): v2-Szenarien plus START (Task = Turn-Input,
  Ignorieren von `_guard`-Turns, Fail-open) und COMMAND (Deny mit Grund,
  Fail-closed bei Skript-Fehler und fehlendem Skript, Pass-Through, Re-Entranz).
- `GuardScriptExecutionTest` (8): echte GraalJS-Läufe inkl. `point`/`command`-
  Sichtbarkeit, `deny` am Command-Point, `continueWith`-Wurf dort.
- `SkillCommandRunnerTest` (3): Best-Effort bei Handler-Fehlern, Abort bei
  Guard-Denial (auch `deactivate:`).
- `RecipeLoaderTest`: `trigger: start`/`command`-Parsing, unbekannter Trigger
  = Load-Fehler.
- `GuardTurnContextHandlerTest` (neu): Ersetzung aller SystemMessages, Reihen-
  folge der Non-System-Messages, No-op ohne gesetzten Text, Prepend als
  defensive Form. Service-Tests: Speichern, Räumen am nächsten User-Turn,
  last-wins, Default null; GraalJS-Tests: `setTurnPrompt` am Start-Point,
  Blank-Text wirft.

## Offen (v2-Ausblick, nicht gebaut)

- Point `tool` (LLM-Tool-Call-Gating im `ToolDispatcher`) — heißerer Pfad,
  eigener Budget-Mechanismus, bewusst v1 nicht.
