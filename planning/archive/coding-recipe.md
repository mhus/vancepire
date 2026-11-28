# Coding-Recipe (Pi-Equivalent auf Foot-Tools)

> Status: **PRODUKTIV 2026-06-20.** Recipe lebt unter
> `vance-brain/src/main/resources/vance-defaults/_vance/recipes/coding.yaml`.
> Engine: Frankie (siehe specification/public/frankie-engine.md).
> Generic-Dispatch via WorkTarget (siehe
> [work-target-and-tool-rename.md](work-target-and-tool-rename.md)) —
> kein direktes `client_file_*`-Listing im Recipe mehr, das
> `file_*` / `exec_*` Tool-Set kommt aus Frankies Engine-Default
> ({@code BaseEngineTools.WORK_TARGET}). Recipe setzt nur den
> Default-`workTarget` (WORK; Foot-Profile überschreibt zu CLIENT)
> plus Coding-Domain-Prompt + Manuals.
>
> Dieses Dokument hält die Design-Rationale fest. Das aktuelle Recipe
> ist die Quelle der Wahrheit für die konkrete YAML-Struktur.
>
> **Rolle:** Coding-Recipe ist der **Frankie-Validator**. Wenn
> Frankie coden kann, ist das Pi-Pattern in Vance bewiesen. Spätere
> Recipes (`frankie-fook-upstream`, `frankie-repair`, …) sind dann
> Varianten desselben Patterns — kein Engine-Code mehr, nur Recipe +
> Manuals + Trigger-Wiring.
>
> Auslöser: Pi-Analyse (`instructions/pi-analyse.md`). Erkenntnis: Foot
> hat Pi's Tool-Surface schon (`vance-foot/.../tools/file/`,
> `.../tools/exec/`), Brain bekommt mit Frankie den passenden Loop.
> Was fehlt ist nicht Infrastruktur, sondern ein **Recipe + Skill-Set**
> auf der neuen Engine.

## 1. Vance-Diff zu Pi/Claude-Code/Cursor

Worauf das Coding-Recipe aufbauen kann (statt nur dasselbe noch mal zu
bauen):

- **Long-Term Memory** über Sessions hinweg
- **Marvin-Deep-Think-Spawn** mitten in einer Coding-Session ("sollen
  wir das wirklich so refactoren?")
- **Inbox/Approval-Loops** bei riskanten Edits
- **Knowledge-Graph** zwischen Projekt-Insights und Code

Diese Differenzen entstehen nicht durch das Recipe selbst, sondern
durch die Vance-Umgebung in die der Frankie-Loop eingebettet ist.

## 2. Was wir schon haben (kein Neubau nötig)

| Pi-Komponente | Vance-Pendant | Status |
|---|---|---|
| File-Tools | `ClientFileReadTool`, `ClientFileEditTool`, `ClientFileWriteTool`, `ClientFileFindTool`, `ClientFileGrepTool`, `ClientFileListTool`, `ClientFileHeadTailTool`, `ClientFileCountTool` | ✅ Foot |
| Bash | `ClientExecRunTool`, `ClientExecKillTool`, `ClientExecStatTool`, `ClientExecTailTool`, `ClientExecStatusTool` | ✅ Foot (Job-Modell reicher als Pi's `bash`) |
| Skills | `manual_read`, bundled manuals | ✅ |
| Compaction | `CompactionTriggerService` (3-tier) | ✅ |
| Sessions | `SessionDocument` + `ThinkProcess` | ✅ |
| Output-Truncation | `ToolResultStorage` (head-only, Byte-Budget) | ⚠ Verbesserung in tool-output-truncation-modes.md — nicht-blockend |
| Streaming | Live-WS Multi-Channel | ✅ |
| Engine-Loop | **Frankie** (Pi-style focused worker, siehe [frankie-engine.md](frankie-engine.md)) | 🚧 zu bauen |

**Engine-Wahl:** Arthur fällt raus — er ist Gastgeber/Hub mit
Mode-System, Worker-Delegation, Peer-Notifications. Coding braucht
keinen Hub. Ford fällt raus — er ist strukturierter Single-Shot-Worker
mit Schema-Validation, Coding ist konversational-multi-turn. Frankie
ist der Pi-style Leaf-Worker mit terminate-driven Loop — exakt das
richtige Match. Detailbegründung in
[frankie-engine.md](frankie-engine.md) §1-§2.

**Voraussetzung:** Coding-Recipe geht produktiv erst nach Frankie-
Stufe-2 (siehe frankie-engine.md §10). Bis dahin: als Skizze hier,
nicht in `recipes.yaml` aktivieren.

## 3. Recipe-Entwurf

Pfad: `vance-brain/src/main/resources/vance-defaults/_vance/recipes/coding.yaml`

```yaml
description: |
  Coding-Worker mit Foot-Filesystem-Tools. Liest und editiert Files
  im Foot-CWD, führt Build/Test/Run über client_exec_run aus.
  Geeignet für: Bug-Fix in benannten Files, Test-Schreiben, kleine
  Refactorings, Code-Reviews mit Edits. Spawnt für tiefere Strategie-
  Fragen (Architektur-Refactor, ungewisser Plan) einen Marvin-Worker.

engine: frankie

params:
  model: default:coding,default:fast
  inheritContext: strong
  manualPaths:
    - frankie/manuals/      # Frankie-engine-spezifisch (vgl. eddie/manuals/)
    - manuals/               # globale Vance-Manuals (Fallback)
  tools:
    # File-Reading
    - client_file_read
    - client_file_head_tail
    - client_file_find
    - client_file_grep
    - client_file_list
    - client_file_count
    # File-Mutation (mit Confirm-Hooks — siehe §5)
    - client_file_edit
    - client_file_write
    # Bash / Exec
    - client_exec_run
    - client_exec_tail
    - client_exec_status
    - client_exec_kill
    # Knowledge / Memory
    - manual_read
    - how_do_i
    # Vance-Specials
    - process_create   # für Marvin-Deep-Think-Spawn
    - vance_notify     # Inbox-Items bei Approval-Bedarf

  # Keine stopConditions: Frankie ist endless-by-design. Stop kommt aus
  # natural-stop, task_complete-Tool, External-Interrupt (UI-Stop-Button)
  # oder Safety-Nets (Wallclock/Idle). Siehe
  # planning/archive/agent-stop-conditions.md und planning/archive/frankie-engine.md §5.

promptPrefix: |
  You are a coding worker. You operate on files in the user's local
  working directory through the Foot client. Foot exposes file-read,
  file-edit, file-write, find, grep, exec-run, exec-status tools.

  ## Operating principles

  1. **Read before edit.** Always `client_file_read` a file before
     `client_file_edit` — never edit blind.
  2. **One change at a time.** A single `client_file_edit` call should
     address one logical change. If you need to touch 5 files for one
     refactor, make 5 calls in sequence.
  3. **Verify after edit.** After a non-trivial change, run the
     relevant tests (`client_exec_run` with the project's test
     command) or at least a syntax-check.
  4. **Skill-load on-demand.** Before claiming "I cannot do X", call
     `manual_read('coding/X')` — check if there's a workflow manual.
  5. **Spawn for hard plans.** If the task is "refactor the whole
     auth-stack" or "decide between architecture A and B": call
     `process_create(recipe='marvin', goal='…')` and wait for the
     reply before touching code. Don't plan deeply yourself — that's
     not your strength.
  6. **Ask before destructive.** If you're about to delete a file,
     run `git reset --hard`, or modify > 50 lines in one edit, emit
     `vance_notify` with severity WARN and wait for inbox approval.

  ## Anti-patterns

  - Never edit a file without reading it first.
  - Never run `client_exec_run` with `rm -rf`, `sudo`, or anything
    touching paths outside the project root without explicit user OK.
  - Never assume a test passes — always run it and check exit code.
  - Don't write trivial comments. The codebase has a no-comment
    convention by default (see project's CLAUDE.md if present).

  ## What "done" means

  - The requested change is applied to all relevant files.
  - The relevant tests (or syntax-check) pass.
  - You've summarised what you changed and which files were touched.

# Voice-Mode: usually false for coding (no point speaking diffs).
# Wenn explizit gewünscht: per Wizard.
voiceMode: false
```

## 4. Manual-Outline

Pfad: `vance-brain/src/main/resources/vance-defaults/_vance/frankie/manuals/`

Konvention analog zu Eddie (`_vance/eddie/manuals/`): Engine-spezifischer
Manual-Pool, der **nicht** für andere Engines gedacht ist (andere Engines
haben weder die passenden Tools noch den passenden Loop-Charakter).
Recipe-übergreifend nutzbar — `frankie-repair` und
`frankie-fook-upstream` würden sich aus demselben Pool bedienen, aber
mit eigenen, recipe-spezifischen Hooks im Prompt.

Initial-Set für `coding` (jeweils <100 Zeilen Markdown, keine
Frontmatter — vgl. `specification/public/prompts-and-manuals.md`):

| Manual | Trigger im Prompt | Inhalt |
|---|---|---|
| `coding-bug-fix.md` | "User meldet einen Bug" | Reproduzieren → Lokalisieren → Test schreiben → Fix → Test grün |
| `coding-add-test.md` | "Test schreiben" | Test-File finden, AAA-Struktur, Naming-Convention |
| `coding-refactor-small.md` | "Refactor eines Symbols / einer Datei" | Read, plan rename, apply via mehrfachem edit, run tests |
| `coding-read-codebase.md` | "Code verstehen / erklären" | grep für Entry-Points, find für Struktur, manual_read für Konventionen |
| `coding-commit-discipline.md` | "Vor Commit" | CLAUDE.md-Conventions checken, kein -A, keine Secrets, sinnvolle Messages |
| `coding-run-tests.md` | "Tests laufen lassen" | Test-Command-Detection (npm test / pytest / mvn / cargo), Output interpretieren |

**Engine-intrinsische Manuals** (Frankie-weit, recipe-übergreifend) —
kommen aus dem Engine-Bauteil mit, nicht aus diesem Recipe:

| Manual | Inhalt |
|---|---|
| `frankie-loop.md` | Wie der Stop-Loop tickt: natural-stop, task_complete-Tool, was passiert bei leerer Inbox |
| `frankie-task-complete.md` | Wann `task_complete` aufrufen, was Summary enthalten soll |
| `frankie-spawn.md` | Wann `process_create` zu einem anderen Recipe sinnvoll ist (Marvin für Plan, Slartibartfast für Phase) |

**Bewusst nicht in v1**: `coding-architecture-refactor.md`, `coding-migration.md`,
`coding-debug-complex.md` — die brauchen Marvin-Spawn, kein Solo-Manual.

**Naming-Konvention:** Recipe-spezifische Manuals tragen das
Recipe-Präfix (`coding-*`, `repair-*`, `fook-upstream-*`). Damit bleibt
der gemeinsame Frankie-Manual-Pool eindeutig sortierbar, und ein
Recipe-Prompt sieht beim Lazy-Load sofort, ob das Manual zu seinem
Domain gehört oder nicht.

## 5. Approval / Safety-Hooks

Coding-Tools sind die gefährlichsten Tools im System (kann `rm -rf /`
ausführen). Drei Sicherheits-Layer, von außen nach innen:

### 5.1 Foot-Side Sandbox

`ClientFilePaths` + `ClientSecurityService` machen heute schon
Path-Bounding. Prüfen ob das für Coding-Use ausreicht: Edit/Write
darf nur unterhalb des per `--workdir` gesetzten Verzeichnisses
landen. **Status: müsste geprüft werden** — wenn schon richtig: kein
Aufwand. Wenn nicht: ein paar Tests + Fix.

### 5.2 Brain-Side Tool-Permission

`ToolPermissionService` schränkt die File-/Exec-Tools auf das
`coding`-Recipe ein — andere Recipes (Arthur-Default, Ford,
Eddie-Default) bekommen sie nicht. Wer Coding will, spawnt explizit
`process_create(recipe='coding', …)` — das ist die bewusste
Aktivierung.

**Kein separates `codingEnabled`-Setting:** Frankie+coding ist
selbst der Opt-in. Ein zusätzlicher Boolean-Schalter wäre redundant
(User würde ihn an haben weil er sonst nicht spawnen würde).

### 5.3 LLM-Side Approval-Trigger

Im Prompt-Prinzip 6: bei >50 Zeilen Edit, `rm`, `sudo` → `vance_notify`
+ Inbox-Item, warten bis User Approval gibt. Das ist
LLM-Disziplin, nicht hart erzwungen — Lapse möglich. Für strikte
Garantie wäre ein Brain-side `BeforeToolCallInterceptor` nötig (vgl.
[brain-hooks.md](brain-hooks.md) §?), der bei bestimmten
Tool-Argumenten zwingend Approval einfordert.

## 6. Web-UI-Integration

**v1 = keine.** Coding läuft im Chat-Editor wie jeder andere Worker.
Edits sehen User über die normalen Tool-Result-Anzeigen.

**v2-Ideen (nicht in diesem Doc):**
- Editor-Tab "Code" mit Foot-File-Browser
- Live-Diff-View während Edits
- Approval-Buttons direkt am Tool-Result

Eigenes Planning-Item wenn v1 läuft und Bedarf da ist.

## 7. E2E-Tests

In `qa/ai-test/`:

1. `CodingRecipeSimpleEditTest`: User: "Fix the typo in README", Recipe
   liest, editiert, bestätigt. Assertion: File geändert, Diff korrekt.
2. `CodingRecipeTestRunTest`: User: "Run the tests", Recipe ruft
   `client_exec_run` mit der richtigen Test-Command, Output landet im
   Reply. Assertion: Exit-Code 0 erkannt, Summary korrekt.
3. `CodingRecipeMarvinSpawnTest`: User: "Refactor the whole auth
   stack", Recipe erkennt Scope, ruft `process_create(recipe='marvin')`,
   wartet auf Reply. Assertion: kein Edit gemacht vor Marvin-Reply.
4. `CodingRecipeApprovalTest`: Recipe will `rm` ausführen, soll
   `vance_notify` + Inbox-Item triggern statt direkt zu callen.

Setup: Foot-Subprocess + Mongo-Testcontainer + temporäres Working-
Directory (wie `qa/kits/` aber als `qa/coding-fixtures/`).

## 8. Offene Fragen

1. **Multi-File-Working-Directory.** Pi öffnet *ein* Verzeichnis. Foot
   hat heute *ein* `--workdir`-Flag. Reicht das, oder brauchen wir
   Multi-Repo-Support (z.B. Vance's eigene `repos/` mit mehreren
   Subrepos)? Vorschlag v1: ein Verzeichnis, Multi-Repo ist YAGNI.
2. **Git-Awareness.** Soll das Recipe `git status`, `git diff`,
   `git log` selbstverständlich nutzen, oder wartet das auf ein
   dediziertes Git-Tool-Set? v1: über `client_exec_run` ist git
   verfügbar, kein Extra-Tool.
3. **MCP-Integration als Coding-Backend.** Foot kann IntelliJ-MCP
   (`IdeMcpClient`). Soll das Recipe IDE-Features (Go-To-Def, Find-
   References) nutzen, oder nur grep? Offen — eigenes Item, wenn das
   MCP-Bridge produktiv ist.
4. **Was passiert wenn Foot disconnected?** Brain hat eine laufende
   Coding-Session, Foot stirbt — was sehen die noch nicht ausgeführten
   Tool-Calls? Vermutlich Timeout via existierender Lane-Logik. Test
   schreiben.
5. **Strafft Pi-style Skill-XML in den Prompt?** Pi rendert alle
   Skills als XML-Block. Vance macht Lazy via `manual_read`. Sollte
   das Coding-Recipe ausnahmsweise eager rendern (Argument: Coding-
   Skills sind häufig genutzt)? Vorschlag v1: nein, lazy bleiben,
   Konsistenz wichtiger.

## 9. Aufwand

**Direkt fürs Recipe** (setzt produktive Frankie-Engine voraus):

| Stück | Aufwand |
|---|---|
| `coding.yaml`-Recipe | ½ Tag |
| 6 Coding-Manuals | 2-3 Tage (jeweils Schreiben + ein E2E-Probelauf) |
| ToolPermission-Wiring (File-/Exec-Tools auf `coding`-Recipe einschränken) | ½ Tag |
| 4 E2E-Tests | 1-2 Tage |
| Foot-Sandbox-Verification | ½ Tag |
| **Recipe-Summe** | **5-7 Tage** |

**Vorgelagert** (blockierend):

| Stück | Aufwand | Quelle |
|---|---|---|
| Frankie-Engine produktiv (inkl. interner StopConditions + Safety-Nets) | 15-22 Tage | [frankie-engine.md](frankie-engine.md) §14 |

→ **Gesamt-Lead-Time bis Coding-Recipe produktiv: ~3-5 Wochen.**

Kein separates StopConditions-Schema vorgelagert — Frankie bringt das
intern mit (siehe [agent-stop-conditions.md](agent-stop-conditions.md)).

**Nicht-blockierend, parallel (orthogonal zu Frankie):**
- Output-Truncation-Polish (`planning/rejected/tool-output-truncation-modes.md`) — eigenständige
  Verbesserung an `ToolResultStorage`, unabhängig vom Coding-Recipe

## 10. Nicht in diesem Doc

- Container/VM-Backend statt Foot — Pi-Containerization-Pattern, nicht
  Vance's Use-Case heute
- Multi-User-Same-Repo Collab — Future-Feature
- Coding-spezifische Web-UI — siehe §6
- IDE-Plugin (VSCode/JetBrains-Bridge) — eigene Roadmap

## Bezug

- `instructions/pi-analyse.md` — Vergleichsnotizen
- `specification/public/recipes.md` — Recipe-Konzept
- `specification/public/prompts-and-manuals.md` — Manual-Konvention
- `planning/archive/frankie-engine.md` — Ziel-Engine für dieses Recipe (Voraussetzung)
- `planning/archive/agent-stop-conditions.md` — Stop-Pfad-Katalog
- `planning/rejected/tool-output-truncation-modes.md` — Output-Polish (orthogonal)
- Pi-Referenz: `packages/coding-agent/src/core/tools/`,
  `packages/coding-agent/docs/skills.md`
