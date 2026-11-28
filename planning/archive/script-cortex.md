# Script Cortex — Web UI für JavaScript-Scripte

## Ziel

Eine Web-UI-Seite, auf der ich JavaScript-Scripte erstellen, bearbeiten, validieren und ausführen kann — plus Markdown- und JSON-Files daneben (Daten, Notizen, Manuals zu den Scripten). Plus: per Deep-Thought-Prompt ein Script generieren oder verbessern lassen.

Status: nichts existiert. Voraussetzungen: `GraaljsScriptExecutor`, `JsValidationService`, `DocumentService`, `HactarEngine` — alle vorhanden.

## Scope

**Drin in v1:**
- CRUD für `kind="script"` Documents (file tree mit Folders, virtuelle Pfade wie `utils/sum.js`)
- CodeMirror-Editor multi-language (js/md/json)
- Tabs für mehrere offene Files
- Quick Validate (Parse-only) + Deep Validate (LLM-Review)
- Async Execute mit Live-Log-Stream + Cancel
- Hactar-Spawn aus Prompt zur Script-Generierung / Improvement
- Cross-Hop nach `documents.html` (Button im Header)

**Nicht in v1:**
- File-from-Script-Loading (`vance.script.load(path)`) — Follow-up
- Split-View (mehrere Editoren nebeneinander) — Tabs reichen
- Versionierung / History / Diff — `DocumentDocument` hat das nicht, Out-of-Scope
- Binary-File-Upload — `DocumentController` `/upload` existiert, später wiederverwendbar
- Multi-Language jenseits JS — kein Python o.ä.

## Architektur

### Datenmodell — kein Migration nötig

`DocumentDocument.kind` ist ein freies String-Feld. Wir setzen `kind="script"` für alle Files unter Script Cortex. Differenzierung Datei-Typ über Extension am `name`-Feld:

| Extension | Verhalten in UI | Ausführbar? |
|---|---|---|
| `.js` | CodeMirror JS-Mode, Validate-Button aktiv, Execute-Button aktiv | Ja |
| `.json` | CodeMirror JSON-Mode, Parse-Validate, kein Execute | Nein |
| `.md` | CodeMirror MD-Mode + MarkdownView-Toggle, kein Validate, kein Execute | Nein |
| sonst | CodeMirror Plain-Text | Nein |

Virtuelle Pfade: `path="utils/sum.js"`, `path="data/seed.json"`, `path="docs/readme.md"`. Der `DocumentService.create()`-Aufruf parsed nur bei Markdown den Header — wir setzen `kind` explizit nach Create per atomic update; alternativ später eine `createWithKind`-Overload.

### Backend-Module

**Neu in `vance-brain/script/`:**

1. **`ScriptCortexController.java`** — REST-Endpoints. Dünnschicht über `DocumentService` (Document-CRUD) + `ScriptExecutionService` (Execute) + `JsValidationService` + `DeepValidateService` + `HactarSpawnService`.
2. **`ScriptExecutionService.java`** — wraps `GraaljsScriptExecutor` in einen Async-Service. Map<executionId, RunningExecution>. Cancel via Context-close. Log-Stream via WS-Push.
3. **`DeepValidateService.java`** — One-shot LLM-Call: nimmt Script, prompted „findest du Endlosschleifen, Blocking-I/O, Header-Probleme?" → strukturierte Warnings.
4. **`ScriptLogTee.java`** — captured `console.log` / `vance.log` per Execution; pusht Chunks via WS.

**Modified bestehend:**
- `VanceScriptApi` — `console.log/warn/error` zusätzlich zu `vance.log.*`; bereits dispatched über `ScriptLog`, leichte Erweiterung damit Logs auch an `ScriptLogTee` gehen wenn aktiv.

### Frontend-Module

**Neu in `vance-face/`:**

1. **`scripts.html`** — MPA-Entry. `<div id="app">`, `<script type="module" src="/src/scripts/main.ts">`.
2. **`src/scripts/main.ts`** — boot, mount `ScriptCortexApp.vue`.
3. **`src/scripts/ScriptCortexApp.vue`** — Top-Level. EditorShell + Sidebar + Tabs + Editor + Right-Panel.
4. **`src/scripts/components/FileTreeSidebar.vue`** — Folder-Tree (rekursiv aus `path`-Listen abgeleitet). Click→openFile.
5. **`src/scripts/components/EditorTabs.vue`** — VSCode-Style Tab-Bar.
6. **`src/scripts/components/ValidatePanel.vue`** — Quick + Deep Validate, Errors/Warnings als Liste.
7. **`src/scripts/components/HactarPanel.vue`** — Prompt-Textarea, Generate/Improve-Buttons, Phase-Progress.
8. **`src/scripts/components/ExecutionDialog.vue`** — Modal mit Args-Form, Live-Log, Cancel-Button.
9. **`src/scripts/stores/scriptStore.ts`** — Pinia-Store: openTabs, activeTabId, fileTree, dirtyFlags.

**Vite config:** `scripts.html` als neuer Entry in `vite.config.ts`.

### REST-Endpoints (`/brain/{tenant}/scripts/...`)

| Method | Path | Beschreibung |
|---|---|---|
| GET | `/scripts?projectId=X` | Liste aller `kind=script` Files im Projekt (DocumentSummary) |
| GET | `/scripts/{id}` | Full Doc (DocumentDto) |
| POST | `/scripts?projectId=X` | Create — Body `ScriptCreateRequest { path, title?, inlineText, mimeType? }`, setzt automatisch `kind=script` |
| PUT | `/scripts/{id}` | Update inlineText |
| DELETE | `/scripts/{id}` | Soft-delete |
| POST | `/scripts/validate` | Quick Validate. Body `{ code, sourceName? }` → `JsValidationResult` |
| POST | `/scripts/validate-deep` | Deep Validate (LLM). Body `{ code, sourceName? }` → `{ warnings: [...], reviewedAt }` |
| POST | `/scripts/execute?projectId=X` | Start Execution. Body `{ scriptId? \| code, args, timeoutMs?, sourceName? }` → `{ executionId }` |
| POST | `/scripts/executions/{executionId}/cancel` | Cancel |
| GET | `/scripts/executions/{executionId}` | Status/Final-Result polling fallback |
| POST | `/scripts/generate?projectId=X&sessionId=Y` | Hactar-Spawn. Body `{ prompt, existingScriptId? }` → `{ thinkProcessId }` |

### WS-Messages

Neue MessageType-Konstanten in `vance-api/MessageType.java`:

```java
public static final String SCRIPT_EXECUTION_STARTED  = "script-execution-started";
public static final String SCRIPT_EXECUTION_LOG      = "script-execution-log";
public static final String SCRIPT_EXECUTION_FINISHED = "script-execution-finished";
public static final String SCRIPT_EXECUTION_FAILED   = "script-execution-failed";
public static final String SCRIPT_EXECUTION_CANCELLED = "script-execution-cancelled";
```

Topic-Filter: jedes Frame trägt `executionId`. Client subscribed initial im `ExecutionDialog`. Sender = `WebSocketSender.sendNotification(...)` an die WS-Session, die den Execute-Call gemacht hat.

→ Pragmatik: wir schicken die Frames nur an die WS-Session des Initiators (über `ConnectionRegistry.findByUserAndTenant(userId, tenantId)`-Lookup). Cross-Tab-Sync ist v1 Out-of-Scope.

### Async-Execution-Service — Lifecycle

```
POST /scripts/execute
  → ScriptExecutionService.start(...)
      - newId = UUID
      - submit to ExecutorService (cached thread pool, max 8)
      - register {executionId → RunningExecution(context, future, logBuffer)}
      - WS-Push SCRIPT_EXECUTION_STARTED
      - return executionId immediately

(worker thread:)
  ctx = Context.newBuilder(...).build()
  GraaljsScriptExecutor.run() within ctx
  on each console.log/vance.log → append to logBuffer + WS-Push SCRIPT_EXECUTION_LOG
  on finish:
    success → WS-Push SCRIPT_EXECUTION_FINISHED { value, duration }
    error   → WS-Push SCRIPT_EXECUTION_FAILED   { error, durationMs }
  remove from registry after 5min (for status-poll grace)

POST /scripts/executions/{id}/cancel
  → registry.get(id).context.close(true)  (interrupt)
  → WS-Push SCRIPT_EXECUTION_CANCELLED
```

`logBuffer` = bounded ring (max 10k Zeilen, älteste fallen raus). Wird für `GET /executions/{id}` als Snapshot ausgeliefert (Poll-Fallback wenn WS weg).

### Deep-Validate-Cache

`DocumentDocument` bekommt **drei neue optionale Felder** (kein Schema-Migration nötig — Mongo ist schemalos):

```java
private @Nullable String lastDeepReviewedHash;   // sha256(inlineText) zur Cache-Validierung
private @Nullable String lastDeepReviewWarnings; // JSON-array, serialisiert
private @Nullable Instant lastDeepReviewedAt;
```

UI: bei `hash(content) === lastDeepReviewedHash` → grüner Badge „deep-reviewed". Bei Mismatch → grauer Badge „⚠️ änderungen seit Review". Execute zeigt im Pre-Confirm-Modal beide Zustände an.

### Hactar-Spawn — wie funktioniert das

Endpoint `POST /scripts/generate` ruft:

```java
ThinkProcessDocument dt = thinkProcessService.create(
    tenant, projectId, sessionId,
    "script-gen-" + UUID,
    "hactar", "0.1.0",
    "Script Cortex generation",
    prompt,                  // = der goal
    null,                    // no parent
    Map.of(
        HactarEngine.GOAL_KEY, prompt,
        HactarEngine.EXECUTE_ON_DONE_KEY, false,
        HactarEngine.MAX_RECOVERIES_KEY, 5
    ),
    "hactar",           // recipe
    ...);
thinkEngineService.start(dt);
return { thinkProcessId: dt.getId() };
```

UI subscribed über bereits existierende WS-Events (`PROCESS_PROGRESS`, `PROCESS_LIFECYCLE`) auf den DT-Prozess. Wenn `state.status=DONE`, holt die UI `state.generatedCode` per einem neuen `GET /scripts/generations/{processId}/result` Endpoint und bietet „Apply"-Button (replace current tab content).

Für „Improve": wir hängen das existierende Script an den Prompt:
```
{userPrompt}

Existing script to improve:
```js
{currentCode}
```
```

## Phasen

| Phase | Inhalt | Aufwand |
|---|---|---|
| **1: Backend-Core** | REST-Controller, ScriptExecutionService, DeepValidateService, neue DocumentDocument-Felder, MessageType-Konstanten, ScriptLogTee | 1 Tag |
| **2: Web-UI Skelett** | scripts.html, ScriptCortexApp, FileTreeSidebar, EditorTabs, CodeMirror-Integration, Save/Load | 1.5 Tage |
| **3: Execute + Log-Dialog** | ValidatePanel (Quick + Deep), ExecutionDialog mit WS-Subscribe, Cancel | 0.5 Tag |
| **4: Hactar-Integration** | HactarPanel, Generate-Spawn, Phase-Progress, Apply-Result | 1 Tag |
| **5: AI-Test** | E2E: spawn DT-script-generation → save → quick-validate → execute → assert | 0.5 Tag |

Gesamt ~4.5 Tage.

## Test-Strategie

- **Unit-Tests** (in `vance-brain`):
  - `ScriptExecutionServiceTest` — start/cancel-Pfade, Log-Buffer-Verhalten (mit Mock-Executor)
  - `DeepValidateServiceTest` — Prompt-Aufbau + Mock-LLM-Reply-Parsing
  - `ScriptCortexControllerTest` — auf Anfrage; @WebMvcTest nicht prophylaktisch
- **AI-Test** in `qa/ai-test/`:
  - `ScriptCortexGenerateAndExecuteE2ETest` — spawnt DT mit Goal „write JS that doubles args.n", wartet auf DONE, holt generated code via REST, persistiert als SCRIPT-Document, ruft `/scripts/execute` mit `args={n:7}`, asserted result=14

## Offene Punkte (für später)

- `vance.script.load(path)` API im VanceScriptApi für Cross-Script-Loading
- File-Move / Rename (jetzt: delete+create)
- Drag-and-drop im File-Tree
- Multi-User-Edit-Locking — heute überschreibt last-write-wins

## Referenzen

- `specification/public/script-engine.md` — Script-Header, @timeout, Validation-Pipeline
- `specification/public/web-ui.md` — MPA-Pattern, EditorShell, REST/WS-Aufteilung
- `planning/archive/hactar-engine.md` — DT-State-Maschine, engineParams, executeOnDone
- `planning/hactar-engine-script-generation.md` (wenn vorhanden) — Script-Generation-Details
