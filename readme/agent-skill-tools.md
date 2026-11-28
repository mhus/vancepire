# Agent-Skill-Tools — `skill_activate` / `skill_fire` / `skill_clear`

> Wie das LLM selbst Skills steuert — und warum Aktivieren und Anstoßen
> am Agent-Pfad zwei Werkzeuge sind. Foundation:
> `specification/public/skills.md` §4e (dort steht die verbindliche
> Fassung), §2a (`action:`-Regeln), §2c (`run: spawn`).

## Die drei Werkzeuge

| Tool | Was es tut | Entspricht auf der User-Surface |
|---|---|---|
| `skill_activate` | Schaltet einen Skill **an**: Body ab dem nächsten Turn im System-Prompt, `tools:` in der Whitelist, `activate:`-Sequenzen laufen. **Feuert nie einen `action:`-Turn** | `/skill <name> [--once] [args…]` — nur der An-Schalt-Teil |
| `skill_fire` | Plant den `action:`-Prompt des Skills (bei `shot`: den Body) als **neuen Turn** in die Pending-Queue + `scheduleTurn` | der Auto-Kick-off, den ein frisches `/skill` mitliefert |
| `skill_clear` | Räumt Skills ab (benannt oder alle nicht-recipe-gebundenen), `deactivate:` feuert best-effort | `/skill clear [name]` |

Alle drei: prozess-gebunden (ohne `processId` → klare `ToolException`),
nicht-`primary` (Tool-Budget-§14-Demotion), Labels
`eddie`/`skill`/`process`, derselbe Funnel (`SkillSteerProcessor`) wie
die `/skill`-Surface — Recipe-`allowedSkills`-Locks, Argument-Binding und
Disabled-Verweigerung verhalten sich identisch.

## Warum die Trennung — `ActivationRoute`

„Skill aktivieren" ist nicht ein Verhalten. Zwei Achsen hängen am Caller,
nicht am Skill, und sind **nicht** auseinander ableitbar:

1. **Feuert eine frische Aktivierung den `action:`-Turn?** User: ja
   („aktivieren + anstoßen" ist eine Geste). Worker-Child: ja
   (`action:` ist dort die erste Message, Pflicht bei Spawn-Skills).
   Agent: **nein** — der Call passiert mitten im Turn, ein geplanter
   Kick-off würde die laufende Arbeit duplizieren. Implizite Pfade
   (Auto-Trigger, Guard-Skripte): nie — ihr Turn deckt die Arbeit ab.
2. **Darf die Aktivierung einen Worker starten** (für
   `run.target: spawn`-Skills)? Explizite Gesten (User, Agent): ja.
   Implizite Pfade: leises No-op (nichts registriert, nichts gespawnt).

Das Kodiert `ActivationRoute` (`USER`, `AGENT`, `IMPLICIT`, `WORKER`) als
Enum an `SkillSteerProcessor.activate(...)`. Die alte
`runAction`/`allowSpawn`-Booleschen sind weg — die Kombinationen waren
nicht mehr mit zwei Flags ausdrückbar, sobald der Agent „spawnen, aber
nicht feuern" wollte.

## `skill_fire` — die Details

- **Sticky-Skill muss aktiv sein** (`NOT_ACTIVE`-Outcome nennt den
  `skill_activate`-Pfad — honest note statt Exception, dieselbe Regel wie
  `skill_clear`). Fire ist keine versteckte Aktivierung: es registriert
  nie etwas auf `activeSkills`.
- **`shot`-Skill feuert direkt** — das ist die Prompt-Macro-Ausführung.
  `skill_activate` auf einem `shot`-Skill läuft nur dessen
  `activate:`-Commands (Config-Macro-Installation); wer das Macro
  ausführen will, ruft `skill_fire`.
- **Spawn-Skills** antworten mit dem Worker-Pfad statt zu feuern — ihr
  `action:` gehört dem Child.
- **Args:** eigene `args` überschreiben für *diesen* Fire die
  Render-Args (ohne den Skill zu rekonfigurieren — der Ref bleibt
  unangetastet); ohne eigene Args re-rendert der Fire mit den
  Aktivierungs-Args des Refs. Validierung (fehlende `required`
  Argumente) läuft gegen die Args, die tatsächlich rendern.
- **`activate:`-Sequenzen laufen nie im Fire** — Commands gehören zur
  Aktivierung. Sonst verwischt der Fire die Control-Plane-/Turn-Ebene,
  die das Skill-Schema selbst zieht (`activate:` vs `action:`).

## Outcome-Modell

`fire()` liefert Fakten (`FireResult` mit `Outcome`:
`FIRED`/`NOT_ACTIVE`/`NO_TURN_PROMPT`/`SPAWN_SKILL`), das Tool
komponiert daraus die Note fürs Modell — jeder Nicht-gefeuert-Fall nennt
den „was stattdessen tun"-Pfad. Unbekannt/disabled/re-locked bleiben
Exceptions wie im Activate-Funnel.

## Kurz-beispiel: Agent will ein Review starten

```
skill_activate(name="code-review")     → Body/Tools an; action: NICHT gefeuert
skill_fire(name="code-review")         → "Review the current changes now." als Turn geplant
```

Bei `run: spawn`-Skills genügt `skill_activate` — es startet den Worker;
das Child bekommt sein `action:` über die Worker-Route.

## Aktivierungs-Modus und die Liste „Available skills"

Der Aktivierungs-Modus (`planning/archive/skill-activation-levels.md` §3.9, Spec
[skills](../specification/public/skills.md) §4g/§7e) regelt nur, **wo** eine
Skill angeboten wird — kein Recht. `skill_activate`/`skill_fire` aktivieren
jede enabled Skill, auch eine `manual`-Skill, die der Agent über `how_do_i`
gefunden hat; gesperrt sind nur `disabled` und Skills außerhalb von
`allowedSkills`.

Woher der Agent die Namen kennt:

- **Liste „Available skills"**: `SkillTurnSupport.advertiseSection`
  komponiert `## Available skills — activate with the skill_activate tool`
  direkt hinter die Active-Skills-Sektion — Ford, Frankie, Arthur, Eddie
  (Frankie inkl. `TrillianWorkerEngine`, das erbt). Aufgenommen wird, was
  effektiv auf Stufe `agent` steht: Modus `agent` **und** vom Prozess-Recipe
  per `relevantSkills` als relevant ausgewählt (`SkillLevelResolver`, pro
  Turn aus dem Recipe gelesen). Zeile = `- name: description`, nie der Body; aktive Skills fallen
  heraus; stabile Namens-Sortierung; Cap 12 mit „+M more"; Gates `enabled`
  und Whitelist.
- **`how_do_i`** bleibt Discovery für den Rest.

Die Tool-Beschreibungen von `skill_activate`/`skill_fire` zeigen auf die
Sektion statt „use how_do_i to discover what exists" — Namen stehen nie im
statischen Schema (die Menge ist scope-abhängig).
