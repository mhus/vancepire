# Session Exchange — Export & Import von Sessions

Status: **Umgesetzt** (2026-07-28).

Gebaut: `SessionExportEmitter` + `SessionExchangeService` + `SessionImportModel` +
`VanceExportParser` + `ClaudeExportParser` in `vance-shared`
(`de.mhus.vance.shared.session.exchange`); Brain-Export-Endpoint delegiert an den Service;
anus `SessionCommands` (`session export`/`export-all`/`import`/`import-all`). Tests:
`SessionExportEmitterTest`, `VanceExportParserTest`, `ClaudeExportParserTest` (shared,
Unit) + `SessionExchangeE2ETest` (`qa/ai-test`, `@Tag("it")`, Round-Trip + Claude-Import,
2/2 grün). v1-Grenzen wie unten (§6): Format B lossy, Custom-Recipe-Folding nur Format A,
Worker-Prozesse/Traces beim Import noch nicht rekonstruiert (alle Messages aufs Chat-Process
gefaltet).

Ein symmetrisches Export/Import-Paar für ganze Sessions, primär als anus-Commands.
Zweck: Sessions sichern, zwischen Tenant/Projekt verschieben, und **fremde
Transkripte** (Claude-Code-Exports) in Vance anlegen, sodass man **an die Session
anknüpfen** kann. Keine vollständige Assimilation fremder Formate — der lesbare
Gesprächsverlauf reist mit, die client-spezifische Tool-Mechanik wird lesbar
eingefaltet.

## 1. Ausgangslage (verifiziert)

- **Kein anus-`exportSession` existiert.** Der einzige Session-Export heute ist der
  Brain-Endpoint `GET /brain/{tenant}/admin/sessions/{id}/export.jsonl`
  (`InsightsAdminController` → `SessionExportEmitter`), von der Web-UI genutzt.
- **Alle Entities + Services liegen in `vance-shared`**: `SessionDocument`/`Service`,
  `ChatMessageDocument`/`Service`, `MemoryDocument`/`Service`, `ThinkProcessDocument`/`Service`,
  `LlmTraceService`, `MarvinNodeService`, `PrakRunService`. `SessionExportEmitter` +
  `SessionDuplicationService` liegen (heute) in `vance-brain`.
- **anus** hängt an `vance-shared` (nicht an `vance-brain`), bootet genug Spring-Context +
  Mongo, um shared-Services **direkt** zu nutzen (Vorbild `ProjectCommands` → `ProjectService`).
- **Kernfund für „fortsetzbar":** `ThinkProcessDocument` speichert eine **aufgelöste
  Momentaufnahme** des Recipes (`engineParams`, `promptOverride`, `promptOverrideAppend`,
  `allowedToolsOverride`, `allowedSkills`). `recipeName` ist laut Feld-Doku *Audit only* — die
  Engine liest die eingefolteten Felder, nicht den Namen. `ThinkProcessService.create(...)`
  ist reiner Daten-Insert (shared, keine Brain-Auflösung). Beim Reconnect gibt
  `SessionChatBootstrapper.ensureChatProcess` einen gesetzten `chatProcessId` **idempotent**
  unverändert zurück (keine Re-Resolution) und startet die Engine auf der Lane.

  ⇒ Ein fortsetzbarer Chat-Process ist **ohne Brain** rekonstruierbar, solange die
  Momentaufnahme vorliegt (Format A) bzw. die Engine-Defaults akzeptabel sind (Format B,
  `null`-Overrides = dokumentierter Normalzustand).

## 2. Die zwei Formate

**Format A — Vance-Export (`SessionExportEmitter`, NDJSON / `application/x-ndjson`).**
Isomorph zum Vance-Datenmodell. Zeile 1 `session_meta`, dann nach `at` sortiert
`process` / `message` / `memory` / `llm_trace` / `marvin_node` / `prak_run`. Eine
`message`-Zeile ist 1:1 ein `ChatMessageDocument`. Die `process`-Zeile trägt die
**vollständige Recipe-Momentaufnahme**. → nahezu verlustfreier Round-Trip.

**Format B — Claude-Code-Export (`.claude/exports/*.jsonl`).**
Reicheres Client-Transkript, gemischte Zeilen-Typen. `message.content` ist String **oder**
Part-Liste (`text`/`thinking`/`tool_use`/`tool_result`).

| Claude | Vance |
|---|---|
| `user` text | `ChatMessageDocument` role `USER` |
| `assistant` text | role `ASSISTANT` |
| `thinking`-Part | `thinking`-Feld der ASSISTANT-Message |
| `ai-title` (`aiTitle`) | Session-`title` |
| `last-prompt` / erste User-Text-Message | `firstUserMessage` (via `touchChatPreview`/Seed) |
| Message-Timestamp | `createdAt` (bleibt via `insertCopies` erhalten) |
| `tool_use` / `tool_result` | kein 1:1 (Vance kennt nur `USER`/`ASSISTANT`/`SYSTEM`, keine TOOL-Rolle) → in Content einfalten + `TOOL_CALL:*`-Tags |
| command-caveats, file-history, attachments, task-notifications | Rauschen → verworfen |

## 3. Entscheidungen (fix)

- **Kein Brain-Endpoint für den anus-Weg.** Reiner Datenaustausch gehört dorthin, wo die
  Entities liegen: `vance-shared`. anus schreibt lokal direkt an Mongo.
- **`SessionExportEmitter` wandert nach `vance-shared`**, gebündelt in einen neuen
  **`SessionExchangeService`** (Export + Import). Der bestehende Brain-Export-Endpoint
  **delegiert** danach nur noch an diesen Service (Web-UI unverändert).
- **Zwei Import-Formate, Auto-Detection.** Erste Zeile `session_meta` → A; `ai-title`/
  `user`/`assistant`-Zeilen → B. `--format auto|vance|claude` überschreibt.
- **Tool-Calls/Results (Format B):** lesbar in den Content falten
  (`⚙ Name(args)` / `↳ result: …`) + `TOOL_CALL:*`-Tags. Kein Vortäuschen echter
  Vance-Tool-Calls.
- **Engine/Recipe beim Import:**
  - Format A: Chat-Process **verbatim** aus der Export-`process`-Zeile rekonstruieren.
  - Format B: Chat-Process synthetisieren mit gewählter Engine + `recipeName`, Overrides
    `null` (= Engine-Default, dokumentierter Normalzustand). **Ehrliche Grenze:** custom
    Recipe-Param/Prompt/Tool-Tweaks werden bei Format B nicht eingefoldet (das bräuchte den
    brain-only `RecipeResolver`). Für ein fremdes, verlustbehaftetes Transkript ist das die
    richtige Grenze.
  - Param `--recipe` bevorzugt, `--engine` als Alias; Default wie normaler Bootstrap
    (Hub → `eddie`, sonst `arthur`).
- **`--as-memory` (Default aus):** legt zusätzlich zum Chat-Verlauf ein
  `ARCHIVED_CHAT`-`MemoryDocument` im Session-Scope ab, damit die Engine den Alt-Kontext
  auch über die Memory-Cascade findet (nützlich gerade bei Format-B-Verlusten).
- **Neue `sessionId`** bei jedem Import; ID-Remapping der referenzierten IDs
  (`sessionId`/`processId`/`projectId`/`tenantId`) auf das Ziel.

## 4. Architektur

```
vance-shared:
  session/exchange/
    SessionExchangeService     (Business) — export(...) + importSession(...)
    SessionExportEmitter       (aus vance-brain hierher gezogen; NDJSON-Writer)
    SessionExportModel         (ExportData-Record + Zeilen-Records, falls Trennung nötig)
    ClaudeExportParser         (Format B → gemeinsames Zwischenmodell)
    VanceExportParser          (Format A → gemeinsames Zwischenmodell)
    ImportedTurn               (Zwischenmodell: role, content, thinking, at, tags, meta)

vance-brain:
  InsightsAdminController.exportSession  → delegiert an SessionExchangeService (thin)

vance-anus:
  shell/SessionCommands       (@ShellComponent @RequiresAuth) — ruft SessionExchangeService direkt
```

- **Datenhoheit:** `SessionExchangeService` spricht nur über die zuständigen shared-Services
  (`SessionService`, `ChatMessageService`, `MemoryService`, `ThinkProcessService`), nie direkt
  `MongoTemplate`/Fremd-Repository.
- **Import-Ablauf:** parse → `sessionService.create(tenant,user,project,displayName,profile,ver,client)`
  → Chat-Process anlegen (A: verbatim; B: Engine-Default + `recipeName`) →
  `sessionService.setChatProcessId` + Status `IDLE` (`markBootstrapped`) →
  Messages auf `thinkProcessId` mappen → `chatMessageService.insertCopies(...)`
  (Reihenfolge + `createdAt` bleiben) → `sessionService.touchChatPreview`/`firstUserMessage`-Seed
  → optional `memoryService.save(...)`.
- **Export-Ablauf:** wie heute (`ExportData` aus den Services sammeln), nur aus shared heraus.
  Vorbild fürs Bauen des Chat-Process + Timestamp-Erhalt: `SessionDuplicationService`
  (`copyMessages`/`copyMemories`).

## 5. Command-Surface (anus `SessionCommands`)

```
session export      --tenant -T  --session <sessionId>  --out <file|dir>
session export-all  --tenant -T  [--project <name>]     --out <dir>
session import      --tenant -T  --project <name> --user <name>
                    [--recipe <name> | --engine <name>]   # default: eddie/arthur
                    --file <path>  [--title ...] [--format auto|vance|claude] [--as-memory]
session import-all  --tenant -T  --project <name> --user <name>
                    [--recipe ... | --engine ...] --dir <path>
                    [--format auto] [--as-memory]
```

- Optionsnamen nach anus-Konvention (`--tenant`/`-T`, `--project`, `--user`, …).
- `export-all` listet Sessions über die shared-Services (optional nach `--project` gefiltert),
  schreibt eine `.jsonl` pro Session ins `--out`-Verzeichnis.
- `import-all` iteriert `*.jsonl` im `--dir`.
- Ausgabe (neue `sessionId`, Message-/Memory-Counts) über die anus-`Tables`/String-Helper.

## 6. Offene Punkte / Grenzen

- **Format B verliert** Tool-Mechanik-Details (in Content eingefaltet), Attachments,
  File-History, Task-Notifications. Bewusst — das ist die „anknüpfbar, nicht assimiliert"-Grenze.
- **Custom-Recipe-Anwendung bei Format B** nicht abgedeckt (siehe §3). Falls je gewünscht:
  optionaler brain-assistierter Modus, der `RecipeResolver` einbindet — nicht in v1.
- **Große Dateien** (Claude-Exports bis ~40 MB): Parser streamt zeilenweise, kein
  Full-DOM-Load.
- **`llm_trace`/`marvin_node`/`prak_run`** (Format A): beim Round-Trip mit-importieren
  (Services liegen in shared) — v1 mindestens `message`+`memory`+`process`; die restlichen
  Records additiv, wenn der Aufwand klein bleibt.

## 7. Bau-Reihenfolge

1. `SessionExportEmitter` → `vance-shared` verschieben, `SessionExchangeService.export(...)`
   drumherum; Brain-Endpoint auf Delegation umstellen. `./wb build` grün, Web-UI-Export
   unverändert. Unit-Test für den Emitter (aus `SessionExportEmitterTest` mitziehen).
2. `VanceExportParser` + Format-A-Import (verbatim Process-Rekonstruktion). Unit-Tests:
   Round-Trip export→import, Timestamp-/Reihenfolge-Erhalt, ID-Remapping.
3. `ClaudeExportParser` + Format-B-Import (Content-Faltung, `thinking`, Title, `--as-memory`).
   Unit-Tests gegen ein kleines Fixture (Part-Listen, Command-Rauschen, tool_use/tool_result).
4. anus `SessionCommands` (export/export-all/import/import-all).
5. E2E in `qa/ai-test` (`@Tag("it")`, kein LLM): Session anlegen → export → import in anderes
   Projekt → Messages/Reihenfolge/Chat-Process prüfen; Format-B-Fixture importieren →
   Session `IDLE` + Chat-Process vorhanden + History replaybar.

## 8. Tests

- shared Unit-Tests (JUnit5/AssertJ/Mockito): Parser (beide Formate), Emitter, ID-Remapping,
  Timestamp-Erhalt, Tool-Faltung, `--as-memory`-Seed.
- E2E `qa/ai-test` `@Tag("it")`: Round-Trip + Format-B-Import, deterministisch, kein Model-Call.
