# Shooty Guard-Handler (Java) — Implementierung

> Gebaut 2026-10-14, TOOL-Point (v3.2) ergänzt 2026-10-07. Spec:
> [`specification/public/shooty.md`](../specification/public/shooty.md)
> (§1, §2.4, §3.3, §4.1, §10). Design und Entscheidungen:
> `planning/archive/shooty-handlers.md`.

Guard-Handler sind die typisierte Java-Form eines Shooty-Guards: eine
benannte Spring-Bean (`GuardHandler`-SPI), die das Recipe im `guard:`-Block
als `handler: <name>` referenziert — dieselbe Evaluations-Maschinerie wie ein
JS-Guard-Skript, nur der „Körper" ist Java statt GraalJS. Sie sind der Ort
für mitgelieferte Defaults; user-getippte, projektspezifische Guards bleiben
Skripte.

## Architektur auf einen Blick

```
recipe guard:-Block                GuardConfig (sealed)
  script / scriptBody  ──────────▶ ScriptGuard ──┐
  handler: <name>      ──────────▶ HandlerGuard ─┤
                                                 ▼
                          ShootyGuardService.runGuard()
                        (ein Loop für beide Formen: Points,
                         Fail-Strategien, Round-Cap, Scratch, Re-Entranz)
                           │                          │
                 ScriptExecutor (GraalJS)   GuardHandlerRegistry.find()
                 + vance.guard.*-Surface                │
                           │                    GuardContext + Point-Hook
                           ▼                          ▼
                     GuardScriptHost  ◀── delegiert ◀─ ctx.continueWith/deny/
                     (cap-aware, point-                 activateSkill/setTurnPrompt
                      beschränkt)
```

**TOOL-Point (v3.2):** `ToolGuardGate` hängt im `ToolDispatcher.invoke` vor
Permission-Enforce und Ausführung; namensabgeleiteter Scope ist `exec_run` plus
`work_`/`client_`-Backends (jede modell-erreichbare Exec-Fläche — sonst gäbe es
einen Trivial-Bypass). Fail-closed auch im Glue-Pfad; die Guard-Logik liegt in
`ShootyGuardService.gateTool` (gleiche Metriken, gleicher Re-Entranz-Marker —
Guard-eigene Exec-Calls werden nicht selbst bewacht). Die Denial erreicht das
Modell als Tool-Fehler ("denied by guard: <Grund>"), es kann umschreiben.

## Bausteine (alle `vance-brain/.../guard/handler/`)

| Baustein | Aufgabe |
|---|---|
| `GuardHandler` | SPI: `name()`, `description()` + Default-No-op-Hooks `onStart` / `onCommand` / `onStop` / `onTerminate`. Ein Handler implementiert nur, was er braucht. |
| `GuardContext` | Point-scoped Kontext-Record — Java-Pendant zu `vance.guard.*`: process, point, task, output, round/maxRounds, naturalStop, command (typed, COMMAND-only), params, **dieselben** Scratch-Maps, Aktionsmethoden, die auf den selben `GuardScriptHost` delegieren wie ein Skript (cap-aware `continueWith`, fail-closed `deny`, …). |
| `GuardHandlerRegistry` | Sammelt alle `GuardHandler`-Beans nach `name()`; doppelte Namen ⇒ Boot-Fail. Addons liefern Handler einfach als Beans. |
| `ExecCheckHandler` (`exec-check`) | Output erwähnt Build/Test-Exec-Commands ohne Ergebnismarker → `continueWith` "run and report". Default-Regexen für `commands`/`results`, per `params` übersteuerbar; `\bmake\b` bewusst nicht in den Defaults (Prosa-Fehltreffer). |
| `ExecDangerHandler` (`exec-danger`) | TOOL-Point-Gefahr-Gate: scannt das `command`-Arg jedes `exec_run`-Calls (inkl. `work_`/`client_`-Backends) und verweigert klar katastrophale Shell-Commands per `deny` — die Denial erreicht das Modell als Tool-Fehler. Defaults bewusst schmal (`rm -rf /`, Fork-Bomben, Raw-Device-Writes, `curl … | sh`, `shutdown`); `patterns` ersetzt die Liste komplett. |

## Config-Modell (`vance-brain/.../recipe/`)

- `GuardConfig` ist seit diesem Change ein **sealed Interface**
  (`ScriptGuard` | `HandlerGuard`) mit den `firesOn*`-Prädikaten
  (seit v3.2 fünf: `firesOnTool` dazu):
  Skripte haben einen `GuardPoint`-Trigger (Default `stop`), Handler ein
  optionales Narrowing (Default = **alle** Points, `trigger: all` explizit);
  `trigger: tool` hängt beide Formen vor die exec-run-Ausführung.
- `RecipeLoader.parseGuards` validiert: genau eines von `script` /
  `scriptBody` / `handler` pro Eintrag; Scripts und Handler mischen frei in
  einer Liste, **Listenposition = Auswertungsreihenfolge** (kein `order:`-Feld).
- Handler-Namen werden **lazy** beim Guard-Lauf validiert — unbekannter Name
  zählt wie ein fehlendes Skript (fail-open START/STOP, fail-closed COMMAND,
  Metrik-Outcome `handler_error`); Rezepte reisen via Kits, die Handler-Menge
  variiert per Distribution.

## Recipe-Beispiel

```yaml
guard:
  - handler: fence-check        # läuft ohne trigger an allen Points
  - handler: exec-danger  # TOOL point: denies dangerous exec_run commands
    trigger: tool
  - handler: exec-check
    trigger: stop               # Narrowing
    params: { commands: ['\bdeploy\b'], results: ['\bdeployed\b'] }
  - script: _vance/guards/dev-done.js   # Mischbetrieb in einer Liste
```

## Tests

- `GuardHandlerRegistryTest` — Name-Vertrag, Duplikat-Boot-Fail.
- `GuardConfigTest` — Validierung beider Formen, Trigger-Prädikate.
- `RecipeLoaderTest` — Handler-Entries, `trigger: all`/`tool`, Quellen-Exklusivität.
- `ShootyGuardServiceTest` (Abschnitte "HANDLER guards" / "TOOL point") — Dispatch
  pro Point, cap-aware `continueWith`, Fail-open/-closed, Scratch-Teilung mit
  Skripten, unbekannte Namen, Metrik `handler_error`, Re-Entranz am TOOL-Gate.
- `FenceCheckHandlerTest` / `ExecCheckHandlerTest` / `ExecDangerHandlerTest` —
  Scan-Fälle inkl. 4-Backtick-Fence, Prosa-Fehltreffer-Schutz und
  Katastrophen-Defaults.
- `ToolGuardGateTest` — exec-run-Scope, Process-Lookup, Fail-closed im Glue-Pfad.

## Offen

- Andere Tool-Familien am TOOL-Point (`file_delete`, `python_run`) — der
  `ToolGuardGate`-Scope ist bewusst exec-run-only (shooty.md §2.4).
- Optionaler LightLlm-Judge am TOOL-Point für die Grauzone zwischen den
  `exec-danger`-Default-Patterns.
