# Exec-Guards — die Schichtenkette um `exec_*`

> Stand 2026-10-07. Specs:
> [`specification/public/shooty.md`](../specification/public/shooty.md) §2.4 (TOOL-Point),
> [`specification/public/foot-sandbox.md`](../specification/public/foot-sandbox.md) (Foot-Sandbox),
> [`specification/public/work-target.md`](../specification/public/work-target.md) (Runner-Confinement),
> [`specification/public/permission-system.md`](../specification/public/permission-system.md).
> Implementierung des TOOL-Points: [`shooty-guard-handlers.md`](shooty-guard-handlers.md).

Ein Exec-Call des Agenten durchläuft mehrere Schichten — jede hat eigene
Regelwerke, eigene Defaults und sitzt an einem anderen Ort. Die Übersicht:

| Schicht | Ort | Regelwerk | Default |
|---|---|---|---|
| Permission-System (`Action.EXECUTE`) | Server, **jeder** Tool-Call | Permission-Provider (`PermissionService.enforce` im `ToolDispatcher`) | immer an |
| **Shooty TOOL-Point** (v3.2) | Server, **vor** der Ausführung | Recipe: `guard:`-Eintrag mit `trigger: tool` (JS-Skript **oder** Java-`GuardHandler`) | **aus** — ohne Eintrag No-op |
| Runner-Confinement | Exec auf dem Runner | Prozess-Contract (`runner_exec_run` läuft im versiegelten RootDir des Runners, `HOME` pro Projekt, Exec-Wrapper) | immer an |
| **Foot-Sandbox** | User-Maschine, nur `client_exec_run` | User-Policy: `commands.allow`/`commands.deny` (Regex) in `~/.vancetope/permissions.yaml` + projekt-lokal, `deny → allow → ASK` | **ASK** (Rückfrage im REPL; `--no-sandbox` = aus) |

## Die zwei konfigurierbaren Gates im Detail

### 1. Foot-Sandbox (`client_exec_run`) — User-Policy, keine fixen Patterns

Die Sandbox ist ein Permission-Gate auf der **Foot-Seite**. Wichtig für die
Einordnung:

- Die Patterns sind **nicht** einkompiliert — der User schreibt seine Regeln
  selbst (`commands.allow` / `commands.deny`, Regex per `find()` auf den rohen
  Command-String). Impliziter Default-Deny-Floor existiert nur für **Pfade**
  (`~/.ssh` etc.), nicht für Commands.
- Außerhalb des Gates: `client_exec_status/_tail/_kill/_stat`, `client_javascript`
  und Pack-Tools (v1) — eigene Vertrauensgrenze, siehe Spec.
- Sie sieht **nur** die User-Maschine. Der Brain-Workspace (`runner_exec_run`,
  Container) läuft nicht durch die Sandbox.

### 2. Shooty TOOL-Point — Recipe-Sicht, alle Exec-Flächen

Der TOOL-Point (v3.2) hängt im `ToolDispatcher.invoke` **vor** Permission-Enforce
und Ausführung; namensabgeleiteter Scope ist `exec_run` plus `runner_exec_run` /
`client_exec_run` — jede Fläche, die das Modell erreichen kann. Fail-closed wie
COMMAND, Re-Entranz-Marker greift, headless Calls ohne Process sind nie
Gegenstand. Skripte sehen `vance.guard.tool = {name, args}`; Handler bekommen
`onTool(GuardContext)` mit getyptem `GuardToolCall`.

**By default keiner:** ohne `guard:`-Eintrag im Recipe ist der Punkt ein reines
No-op. Der mitgelieferte `exec-danger`-Handler (deterministischer Gefahr-Scan
des Command-Strings) ist **verfügbar, aber in keinem gebündelten Recipe aktiv** —
bewusste Entscheidung: ein Recipe-Autor/Projekt aktiviert ihn, wenn es den
Gefahr-Check will:

```yaml
guard:
  - handler: exec-danger
    trigger: tool
    # params: { patterns: [...] }   # ersetzt die Katastrophen-Defaults komplett
```

## Zusammenspiel

Ein `client_exec_run` läuft **nacheinander durch beide Gates**: erst der
Shooty-TOOL-Point (server-seitig, Recipe-Sicht, kann per `deny` hart verweigern),
dann die Foot-Sandbox (user-seitig, User-Policy, kann ASK zurückfragen). Die
Gates antworten auf unterschiedliche Herren — Recipe/Autor vs. User — und
kommunizieren nicht miteinander; eine Denial auf einer Seite braucht kein Veto
der anderen.

## Abgrenzung nach oben

- `exec-status`/`_tail`/`_kill` (Job-Inspektion) tragen keinen Command-String
  und liegen bewusst außerhalb des TOOL-Scopes.
- Weitere Tool-Familien (`file_delete`, `python_run`) sind **nicht** im
  TOOL-Scope (v3.2-Grenze) — Erweiterung ist eine `ToolGuardGate.guardsTool`-
  Zeile plus Spec-Entscheidung, siehe
  `planning/archive/shooty-handlers.md`.
