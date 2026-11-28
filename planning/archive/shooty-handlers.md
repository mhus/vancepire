# Shooty Guard-Handler (Java-Defaults) — Design

> Gebaut 2026-10-14, TOOL-Point (v3.2) ergänzt 2026-10-07. Spec:
> `specification/public/shooty.md`
> (§1 „Guard = Skript oder Java-Handler", §2.4, §3.3, §10). Vorgänger-Design:
> `planning/archive/shooty.md`.

Guard-Handler sind die typisierte Java-Form eines Shooty-Guards — benannte
Spring-Beans statt JS-Skript, referenziert aus dem Recipe-`guard:`-Block als
`handler: <name>`. Sie sind der Ort für **mitgelieferte Defaults**
(`fence-check`, `exec-check`, `exec-danger`); user-getippte, projektspezifische
Guards bleiben JS-Skripte.

## Entscheidung: kein zweites Guard-System

Die Handler laufen durch den **bestehenden** Evaluations-Loop des
`ShootyGuardService` — gleiche Points, gleiche Fail-Strategien (open
START/STOP, closed COMMAND), gleiche Scratch-Stores (Skript- und
Handler-Flags teilen sich `loopValues`/`sessionValues`), gleicher cap-aware
`GuardScriptHost`, gleicher Re-Entranz-Marker, gleiche `maxRounds`-Semantik.
Nur der „Körper" wechselt: `ScriptGuard` → `ScriptExecutor`-Lauf,
`HandlerGuard` → Dispatch an die Point-Hook-Methode mit einem `GuardContext`
(dem Java-Pendant zu `vance.guard.*`, dessen Aktionsmethoden auf denselben
Host delegieren). Zwei Guard-Systeme mit leicht unterschiedlichen Regeln
wären der sicherste Weg, dass die Invarianten der Spec (§7 Loop-Safety) driften.

## Entscheidung: sealed `GuardConfig` statt drittem Nullable-Feld

`GuardConfig` wurde vom Record zum **sealed Interface**
(`permits ScriptGuard, HandlerGuard`) mit den vier `firesOn*`-Prädikaten als
Interface-Methoden. Alternativ wäre ein `@Nullable String handler`-Feld im
Record gewesen — aber ein Guard hat nie „Skript *und* Handler", und die
Form-Invarianten (genau eine Quelle) wären über den Code verstreut. Die vier
`firesOn*`-Booleans ersetzen das bisherige `guard.trigger().firesOnX()`
am Call-Site: Ein Handler-Default-Trigger (null = alle Points) lässt sich
als `GuardPoint`-Nullable nicht in derselben Signatur ausdrücken, als
Booleans schon.

## Entscheidung: Reihenfolge = Listenposition, kein `order:`-Feld

Es gab bereits genau einen Ordnungsmechanismus („nacheinander geprüft — am
Yield-Punkt gewinnt der erste Treffer, am COMMAND-Punkt verweigert der erste
Denial", verankert in der Spec §3). Ein paralleles `order:`-Feld wäre genau
der Drift, den die Spec pro Engine verhindert. Skripte und Handler mischen
frei in einer Liste; die Position ist die Auswertungsreihenfolge.

## Entscheidung: Handler-Namen lazy validiert

Unbekannter Handler-Name schlägt **nicht** beim Recipe-Load fehl, sondern beim
Guard-Lauf — mit derselben per-Point-Fail-Strategie wie ein fehlendes Skript
(fail-open START/STOP, fail-closed COMMAND). Grund: Rezepte sind Tenant-/
Projekt-Dokumente, die reisen (Kits), und die Handler-Menge variiert per
Distribution (Addons contribute Beans). Ein Recipe, das beim Laden brickt,
weil eine Distribution einen Handler nicht mitbringt, wäre strenger als das
gesamte restliche Recipe-System. Die Fehlermeldung listet die verfügbaren
Namen; `GuardHandlerRegistry` boot-failt bei doppelten Namen (ein Name ist
ein stabiler Recipe-Verweis).

## Entscheidung: Fence-Check rein strukturell, kein LLM

`fence-check` validiert Fences nach CommonMark-Regeln (Öffner = 3+ Backticks
am Zeilenanfang mit Info-String; Schließer = reine Backtick-Zeile mit ≥
Öffner-Länge — deshalb bleiben 3-Backtick-Inhalte in einem 4-Backtick-
`vance-columns`-Fence Inhalt). Findings: nie geschlossene Fences, leere
Bodies. **Bewusst kein** Unknown-Kind-Check: unregistrierte `vance-*`-Fences
sind laut Block-Editor-Vertrag legal (rendern als Placeholder) — ein
Kind-Check würde projektlegale Ausgaben verreißen. Inhaltsbewertung bleibt
einem LLM-Guard-Skript überlassen.

## Entscheidung: Exec-Check deterministisch, `make` aus den Defaults

`exec-check` ist der Java-Zwilling der `dev-done.js`-Idee: erwähnt der
Output Build/Test-Exec-Commands ohne Ergebnismarker, fordert er per
`continueWith` laufen+berichteten. Die Default-`results`-Regexen sind breit
gehalten (`passed`, `failed`, `exit`, `errors?`, …) — ein falscher Treffer
dort macht den Guard still (fail-open-Richtung), ein fehlender Treffer
triggert eine maximal harmlose Nachfrage, gedeckelt durch `maxRounds`.
`\bmake\b` wurde aus den Default-`commands` gestrichen: zu häufig in
englischer Prosa („make sure"), Params erlauben das Nachrüsten.
Stateless per Design: Sturheit des Processes ist legitimer Anlass zur
erneuten Nachfrage; der Backstop ist der Round-Cap, nicht ein Scratch-Flag.

## Entscheidung: TOOL-Point (v3.2) — Gefahr-Check vor der Ausführung

Die Frage „ist dieses Exec gefährlich?" ist Prävention — sie muss **vor** der
Ausführung urteilen, nicht am STOP-Punkt post-mortem. Damit ist der `tool`-
Point die eigentliche Heimat des Gefahr-Checks; das COMMAND-Gate sieht nur
Engine-Commands, nie `exec_*`-Tool-Calls.

- **Scope namensabgeleitet** (`ToolGuardGate.guardsTool`): `exec_run` plus
  `work_`/`client_`-Backends — jede Fläche, die das Modell erreichen kann,
  sonst gäbe es einen Trivial-Bypass. Andere Familien bewusst draußen.
- **Fail-closed wie COMMAND** — auch im Glue-Pfad (`ToolGuardGate`): ein nicht
  konsultierbarer Guard lässt keinen ungeprüften Exec durch. Headless-Calls
  ohne Process haben kein Recipe und sind nie Gegenstand des Points.
- **Cycle-Breaking per `ObjectProvider`** (Hausstil):
  `ToolDispatcher → ToolGuardGate → ShootyGuardService → ToolDispatcher`.
- **Perf:** `gateTool` läuft nur für exec-run-Namen (ein String-Vergleich vor
  jedem anderen Tool-Call); Recipe-Resolution fällt nur auf exec_run-Calls an,
  die ohnehin teuer (Subprocess) sind.

## Entscheidung: exec-danger mit katastrophaler Default-Liste

Der `exec-danger`-Handler (`onTool`) scannt das `command`-Arg und verweigert
per `ctx.deny` — die Denial erreicht das Modell als Tool-Fehler mit Grund,
es kann umschreiben statt still abbrechen. Die Defaults müssen **klar
katastrophal** sein (`rm -rf /`, Fork-Bomben, Raw-Device-Writes, `curl … | sh`,
`shutdown`): ein False Positive blockiert Agentenarbeit, ein debatabler
Befehl (`rm -rf` auf Scratch, `--force`-Push, `sudo`) gehört in Projekt-
Patterns, nicht in Ship-Defaults. `patterns` ersetzt die Liste komplett —
komponieren statt mergen, damit ein Projekt die Gate-Stärke auch bewusst
locken kann.

## Offen (Folge-Tickets)

- Andere Tool-Familien am TOOL-Point (`file_delete`, `python_run`): der
  Scope von `ToolGuardGate.guardsTool` ist bewusst exec-run-only —
  Erweiterung ist eine Zeile plus Spec-Entscheidung über die Fail-Strategie.
- `//guard get` könnte die Handler-Registry mit `description()` listen.
- Optionaler LightLlm-Judge am TOOL-Point für die Grauzone zwischen den
  exec-danger-Default-Patterns (der Punkt trägt Skripte genauso wie Handler).
