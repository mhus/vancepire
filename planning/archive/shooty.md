# Shooty — Guard-System (Completion Guard wird zum Common Guard)

Status: **in Arbeit**. Entwurf, mit dem User abgestimmt (2026-09-10).
Produkt-Wahrheit wird `specification/public/shooty.md` (aus
`completion-guard.md` hervorgehend); dieses Dokument ist die Design-Historie.

Der bisherige **Completion Guard** (v2, produktiv — siehe
`specification/public/completion-guard.md` bzw. `planning/archive/completion-guard.md`)
läuft nur am Yield-Punkt einer Engine: „bist du wirklich fertig?". Seine Mechanik
ist aber schon generisch — Skript-Lauf über den geteilten `ScriptExecutor`,
Scratch-Stores, opt-in No-op, additive Konfiguration, cap-aware Host. **Shooty**
verallgemeinert das zu einem Guard-System mit mehreren **Points** (Hook-Punkten):

| Point | feuert wann | Beispiel | Fail-Strategie |
|---|---|---|---|
| `STOP` / `TERMINATE` | Yield-Punkt (heute, unverändert) | „Build laufen lassen?" | **fail-open** |
| `START` | pro echtem User-Turn, nach Budget-Reset | Skills automatisch aktivieren | **fail-open** |
| `COMMAND` | vor jedem Engine-Command-Dispatch | per LightLlm urteilen, ob ein Command safe ist | **fail-closed, hart** |

Codename **Shooty** (H2G2: Shooty & Bang Bang, die beiden Weltraum-Polizisten —
ein Guard, der zwischenschießt) nach der Repo-Konvention wie Milliways, Jaglan,
Maximegalon, Bistromath. Der **Codename benennt das Subsystem** (Service-Klasse,
Spec-Datei, Planning-Doc); die **Oberflächen bleiben `guard`**: `vance.guard.*`
im Skript-API, `//guard`-Verb, `guard:`-Recipe-Block. Das ist public contract —
Skills, gebündelte Skripte (`llm-judge.js`), Manuals und Manuals-Referenzen
nutzen `guard`; ein Umbenennen dort bricht jede existierende Installation ohne
Gewinn (Muster: Maximegalon — Codename innen, „Inbox" bleibt die Sicht).

## 1. Entscheidungen (mit dem User abgestimmt)

1. **Recipe-only-Aktivierung bleibt.** Shooty feuert nur, wenn der Recipe-Block
   `guard:` einen Guard für den Point konfiguriert (plus der additive
   Runtime-Override für den STOP-Point, unverändert). Ohne Konfiguration: No-op,
   null Kosten. Die heutige Completion-Guard-Funktionalität bleibt
   byte-identisch — Shooty ist die Verallgemeinerung, kein Umbau.
2. **Guard bewacht sich nicht selbst.** Alles, was aus einem Guard-Skript-Lauf
   heraus entsteht, liegt außerhalb von Shootys Urteil: LightLlm-Calls des
   Skripts, Commands, die das Skript feuert (Skill-Aktivierung!), künftige
   Hooks, die das Skript triggert. Umgesetzt als **Re-Entranz-Marker**
   (InheritableThreadLocal im Service, gesetzt für die Dauer jedes
   Skript-Laufs); das COMMAND-Gate überspringt Commands mit aktivem Marker.
   Inheritable, weil die GraalJS-Watchdog-Evals auf einem Kind-Thread laufen
   (gleiche Begründung wie die Log-Tees in `VanceScriptApi`).
3. **START: pro echtem User-Turn, Entscheidung im Skript.** Keine Config-Frage
   „Spawn oder Turn" — der START-Point feuert einmal pro echtem User-Turn
   (Erkennung wie `resetIfUserTurn`: `fromUser ≠ _guard`), und das Skript
   entscheidet per Scratch, ob es etwas tut („erster Turn → Setup",
   „jeder Turn → Kontext nachziehen"). Per-Process-Flags gehören in
   `sessionValues` (überleben den Loop-Reset), Loop-Flags heißen „pro
   Arbeitseinheit". Die Reihenfolge am Turn-Start ist verbindlich: **erst**
   Budget-Reset + Loop-Scratch-Wipe (`resetIfUserTurn`), **dann** START-Guard.
4. **COMMAND: fail-closed, hart.** Wenn ein COMMAND-Guard konfiguriert ist und
   failed (Skript-Fehler, Timeout, Skript nicht gefunden) oder verweigert
   (`vance.guard.deny(reason)`) — dann failed der Command-Aufruf hart:
   `EngineCommandResult` mit `outcome=ERROR` und `deniedByGuard=true`. Die
   Sequence-Loop (Skill-`activate:`/`deactivate:` über den
   `SkillCommandRunner`) **stoppt** — die restlichen Commands laufen nicht still
   weiter. „Der Guard blockiert nie" gilt damit nur noch für STOP/START;
   am COMMAND-Point *ist* Blockieren die Aufgabe. Die Regel wird pro Point
   geführt, nicht mehr pro Guard.

## 2. Points und `trigger:`-Konfiguration

`GuardTrigger` wird zu `GuardPoint` (Wertebereich erweitert):

- `START`, `COMMAND` — neu
- `STOP`, `TERMINATE`, `BOTH` — heute; `BOTH` bleibt Stop+Terminate (Legacy-Kürzel)

Das YAML-Feld heißt weiter **`trigger`** (Recipes brechen nicht), Werte:
`start | command | stop | terminate | both`, Default `stop`. `maxRounds` wird
nur am STOP/TERMINATE-Point ausgewertet (continueWith-Cap); START läuft einmal
pro Turn, COMMAND einmal pro Command — dort ist der Backstop das Skript-Timeout.

## 3. Skript-Oberfläche `vance.guard.*` (erweitert)

Neu gegenüber v2:

- `guard.point` — `'start' | 'command' | 'stop' | 'terminate'`
- `guard.command` — am COMMAND-Point ein Objekt `{name, args}` (der zu
  urteilende Engine-Command), sonst `null`
- `guard.deny(reason)` — nur am COMMAND-Point; verweigert den Command hart
  (außerhalb: `ScriptHostException`, also ein Skript-Fehler → am START/STOP
  fail-open wie jeder andere Skript-Bug)
- `guard.setTurnPrompt(text)` — nur am START-Point; ersetzt den System-Prompt
  des Turns komplett (Details §8)
- `guard.activateSkill(name, args?)` — auf **allen** Points; aktiviert einen
  Skill über `SkillSteerProcessor.activate(…, oneShot=false, runAction=false)` —
  auto-trigger-artig: aktiviert und markiert, feuert keinen eigenen Action-Turn.
  Am START-Point vor dem Prompt-Bau gerufen, greift der Skill im selben Turn.
  `guard.task` steht am START-Point auf den genuine User-Input dieses Turns
  (nicht die erste Historien-Message).

`continueWith(prompt)` bleibt unverändert und ist nur am STOP/TERMINATE-Point
sinnvoll — der Host wirft außerhalb eine `ScriptHostException` (Skript-Bug).

## 4. COMMAND-Gate: Platzierung und Ausnahmen

- **Platz:** `EngineCommandDispatcher.dispatch`, nach Handler-Lookup, vor
  `handler.handle` — unknown Verbs werden nicht geprüft (sie führen ohnehin
  nichts aus). Läuft damit auf der Lane, mit frischem Process.
- **Ausnahmen vom Gate:** (a) Verb **`guard`** — Self-Management muss
  erreichbar bleiben, sonst sperrt ein defekter COMMAND-Guard den User von
  `//guard clear` aus; (b) **Re-Entranz-Marker aktiv** (Guard-Ursprung, §1.2).
  `ping`/`echo` werden normal geprüft — das Skript entscheidet.
- **Ergebnis:** Verweigerung/Fehler → `EngineCommandResult.error(...)` mit
  `deniedByGuard=true`, Message führt den Grund; Metrik
  `vance.guard.evaluations{outcome=denied|passed|script_error|fired}`.
- **Sequence-Abort:** `SkillCommandRunner` bricht die restliche Sequenz ab, wenn
  ein Resultat `deniedByGuard` trägt (bestehende Best-Effort-Regel für
  reguläre Handler-Fehler bleibt — gerade für `deactivate:`-Aufräum-Sequenzen).
- **v1-Grenze (abgestimmt):** Das Gate urteilt nur über **Engine-Commands**
  (Control-Plane: `//verb`, Skill-Sequenzen, künftig LLM/Scheduler-Quellen).
  **LLM-Tool-Calls** (`file_*`, `exec_*` — `ToolDispatcher`) sind ein möglicher
  späterer Point (`tool`), bewusst nicht Teil von v1 (heißerer Pfad, eigener
  Budget-Mechanismus).

## 5. Laufzeitumgebung: geteilt über alle Points

Die Scratch-Stores sind per **Process** (`loopValues`) bzw. per **Session**
(`sessionValues`) keyed — nicht per Point. Alle Guard-Läufe eines Processes
teilen dieselben Stores: ein START-Guard setzt `skillsActivated=true`, ein
STOP-Guard liest es. Tool-Surface (Supervisor-Default / `allowTools`),
Skript-Laden (Document-Cascade + Cross-Project-Permission-Check), Skript-
Timeout (30s), Fortschritt-/Notify-Bridges: alles unverändert aus v2.

## 6. Anker im Ist-Code (v2 → v3 Umbau)

- `vance-brain/.../recipe/GuardTrigger.java` → **`GuardPoint`** (START/COMMAND
  neu); `RecipeLoader.parseGuardTrigger` lernt `start`/`command`
- `vance-brain/.../guard/CompletionGuardService.java` → **`ShootyGuardService`**
  (neu: `runStartGuards(process, inbox)`, `gateCommand(process, command)` →
  `@Nullable EngineCommandResult`, statischer Re-Entranz-Marker `inGuardRun()`)
- `vance-brain/.../script/GuardScriptHost.java` — `continueWith` + neu `deny`,
  `activateSkill`
- `vance-brain/.../script/VanceScriptApi.java` `ScriptGuardApi` — neu `point`,
  `command`, `deny`, `activateSkill`
- `vance-brain/.../command/EngineCommandDispatcher.java` — Gate-Aufruf
- `vance-brain/.../command/EngineCommandResult.java` — `deniedByGuard`
- `vance-brain/.../skill/SkillCommandRunner.java` — Sequence-Abort
- Turn-Start-Wiring: `StructuredActionEngine.guardsOnTurnStart`
  (Arthur/Eddie) + `FrankieEngine.runTurn` nach `drainPending` (vor
  Prompt-Bau, damit START-aktivierte Skills im selben Turn greifen) +
  `Ford.runTurnFor` am Turn-Kopf; Trillian erbt Frankies Anker
- Dependency-Zyklen: Dispatcher → `ObjectProvider<ShootyGuardService>`,
  Shooty → `ObjectProvider<SkillSteerProcessor>` (beide lazy; Muster wie der
  bestehende `ThinkEngineService`-Provider gegen den Engine-Zyklus)

## 7. Offene Punkte / spätere Schritte

- Point `tool` (LLM-Tool-Call-Gating) — Ausblick, v1 bewusst nicht gebaut
- Sichtbarkeit eines COMMAND-Denials in der Web-UI (v1: ERROR-Response-Message
  + Log + Metrik, wie Engine-Command-Fehler heute)
- Spec `completion-guard.md` → `shooty.md` (Referenzen in CLAUDE.md,
  `agent/subsystems.md`, `frankie-engine.md`, `engine-commands.md`,
  `skills.md`, `script-document-api.md` §7a mitziehen)

## 8. Nachtrag: Turn-Prompt-Ersetzung am START-Point (2026-09-10)

Der START-Point kann den Prompt des Turns **komplett ersetzen** — mit dem User
abgestimmt: *nicht* additiv („komplett ersetzen"), *ein Text pro Turn* (nur
Manipulation), und *by default wird der Prompt nicht manipuliert*.

- **Aktion:** `vance.guard.setTurnPrompt(text)` — nur am START-Point (wirft
  anderswo). Letzter Aufruf gewinnt; Store im Service (bounded LRU, pro
  Process), geräumt am nächsten echten User-Turn **vor** dem Start-Guard-Lauf —
  ein `_guard`-Folge-Turn erbt die Ersetzung (dieselbe Arbeitseinheit).
- **Umsetzung:** `GuardTurnContextHandler` (`TurnContextHandler`) ersetzt vor
  jedem LLM-Request alle `SystemMessage`s durch den Guard-Text — ephemere
  Request-Augmentierung, nie in History/Replay/Kompaktierung. Engine-Abdeckung
  gratis über die bestehende `TurnContextHandlerRegistry` (Ford, Frankie,
  Arthur/Eddie — exakt die START-Engines); kein neues Wiring.
- **Bewusst nicht additiv:** der Guard, der ersetzt, besitzt die ganze Framing
  des Turns; was er braucht (Skills, Datum), muss er in den Text falten.
  Additive Fragmente sind Skills (`activateSkill`) — die bleiben der Weg für
  wieder verwendbaren Prompt-Inhalt.
