# `work_*` Tool-Family + WorkTarget Generic-Dispatch Layer

> Status: **PRODUKTIV 2026-06-21.** Alle vier Milestones umgesetzt
> und in `repos/vance` (`b840fc656`, `704f46dee`, `ce8380896`,
> `e6bdb3817`, `d540ddd00`, `6bdffcc9f`, `8c70b7be8`, `ff9e9d70f`,
> `50262dd05`). Produktive Spec lebt unter
> `specification/public/work-target.md`;
> dieses Dokument bleibt als Design-Notiz und Migrations-Log.
>
> Auslöser: Frankie-Coding-Recipe braucht entweder `client_file_*`
> ODER `scratch_file_*` als Backend, je nach Profile. Hardcoded im
> Recipe → bricht beim Profile-Switch. LLM-Disambiguation zwischen
> beiden Sets → fehleranfällig. Lösung: ein einheitlicher generischer
> Tool-Layer (`file_*` / `exec_*`), der via per-Process-Target an das
> richtige Backend dispatcht.
>
> Zweite Erkenntnis: die existierenden Tool-Namen `scratch_*` und
> `exec_*` (Brain-side) sind verwirrend. "Scratch" hat negative
> Konnotation ("Wegwerf-Krams"), und `exec_*` ohne Prefix kollidiert
> mit dem geplanten Generic-Layer. Wir benennen die Brain-side-Familie
> in einem Rutsch um zu `work_file_*` / `work_exec_*`.

## 1. Motivation

### 1.1 Naming-Problem

Heutige Tool-Namen pro Storage/Exec-Surface:

| Surface | Wo | Tool-Prefix | Beobachtung |
|---|---|---|---|
| Persistente Documents | Brain MongoDB | `doc_*` | klar |
| Ephemere Files in RootDir | Brain-Server | `scratch_*` | "scratch" wirkt wie Wegwerf; "ist das mein Code da drin?" |
| User-Local Files | Foot-Host | `client_file_*` | klar |
| Brain-Server Exec | Brain-Server | `exec_*` | **ohne Prefix → kollidiert mit Generic-Layer** |
| Foot-Host Exec | Foot-Host | `client_exec_*` | klar |
| Key-Value-Pinboard | Brain MongoDB | `scratchpad_*` | nicht zu verwechseln mit obigem `scratch_*` (anderes Konzept) |

### 1.2 Dispatch-Problem

Coding-Recipe will:
- Im `foot`-Profile: `client_file_*` / `client_exec_*` (User-Code lokal)
- Im `web`-Profile: `work_file_*` / `work_exec_*` (RootDir auf Brain)

Heute: zwei Sets im Tool-Manifest → LLM muss disambiguieren. Bei großen
Tool-Pools (Gemini-Flash bei 35k Token-Manifest) führt das zu
LLM-Collapse. Außerdem brechen Recipes wenn das Profile sich ändert.

### 1.3 Lösung

Drei Schritte:

1. **Brain-side `scratch_*` und `exec_*` → `work_file_*` und `work_exec_*`** umbenennen. Konsistente "work"-Familie, klare Semantik (Worker-Arbeitsbereich, nicht Wegwerf).
2. **Generic Tool-Layer**: `file_*` / `exec_*` als neue primary Tools für alle Engines. Lesen per-Process `engineParams.workTarget` und dispatchen entweder an `client_*` oder `work_*` Backend.
3. **`work_target_get` / `work_target_set`** als LLM-sichtbare Steuerung. Recipe setzt Default per Profile, LLM kann switchen wenn nötig.

## 2. Naming-Entscheidungen

Pyramide nach dem Rename:

```
doc_*                       persistent documents (knowledge)
work_file_*                 Brain-server RootDir files (ephemeral worker workspace)
work_exec_*                 Brain-server shell exec (cwd: RootDir)
client_file_*               Foot-host files
client_exec_*               Foot-host shell exec
scratchpad_*                key-value pinboard (unverändert, anderes Konzept)
```

Generic Tools (primary, in allen Engines):

```
file_read, file_write, file_edit, file_list,
file_find, file_grep, file_head_tail, file_count
exec_run, exec_status, exec_tail, exec_kill
work_target_get, work_target_set
```

WorkTarget-Modell:

```java
record WorkTarget(
    WorkTargetKind kind,         // CLIENT | WORK
    @Nullable String dirName     // for WORK: RootDir name; for CLIENT: ignored
)
```

| `kind` | Backend | `dirName`-Semantik |
|---|---|---|
| `CLIENT` | `client_file_*` / `client_exec_*` | ignoriert (Foot-Workdir ist global) |
| `WORK` | `work_file_*` / `work_exec_*` | RootDir-Name; `null` → process-temp-RootDir |

## 3. Dispatch-Logik

Generic-Tool ruft Backend via `ContextToolsApi.invoke()`:

```java
class FileReadTool implements Tool {
    public Map<String,Object> invoke(Map<String,Object> params, ToolInvocationContext ctx) {
        WorkTarget t = workTargetService.current(ctx.processId());
        switch (t.kind()) {
            case CLIENT -> return ctx.tools().invoke("client_file_read", params);
            case WORK -> {
                Map<String,Object> p2 = injectDirNameIfMissing(params, t.dirName());
                return ctx.tools().invoke("work_file_read", p2);
            }
        }
    }
}
```

Pfad-Mapping ist **nicht** im Wrapper — die Backend-Tools bringen ihre
eigenen Sandboxes mit (`ClientFilePaths` + `ClientSecurityService` für
Foot, `WorkspaceService.resolve(...)` mit Escape-Check für Work).

## 4. Migration — Tool-Renames

### 4.1 File-Tools (Brain-side `scratch_*` → `work_file_*`)

| Old | New | Datei |
|---|---|---|
| `scratch_read` | `work_file_read` | `WorkspaceReadTool.java` |
| `scratch_write` | `work_file_write` | `WorkspaceWriteTool.java` |
| `scratch_list` | `work_file_list` | `WorkspaceListTool.java` |
| `scratch_find` | `work_file_find` | `WorkspaceFindTool.java` |
| `scratch_grep` | `work_file_grep` | `WorkspaceGrepTool.java` |
| `scratch_head_tail` | `work_file_head_tail` | `WorkspaceHeadTailTool.java` |
| `scratch_count` | `work_file_count` | `WorkspaceCountTool.java` |
| `scratch_delete` | `work_file_delete` | `WorkspaceDeleteTool.java` |
| **NEU** | `work_file_edit` | `WorkspaceEditTool.java` (Patch-Semantik wie `ClientFileEditTool`) |

### 4.2 Exec-Tools (Brain-side `exec_*` → `work_exec_*`)

| Old | New | Datei |
|---|---|---|
| `exec_run` | `work_exec_run` | `ExecRunTool.java` |
| `exec_status` | `work_exec_status` | `ExecStatusTool.java` |
| `exec_tail` | `work_exec_tail` | `ExecTailTool.java` |
| `exec_kill` | `work_exec_kill` | `ExecKillTool.java` |
| `exec_check` | `work_exec_check` | `ExecCheckTool.java` |
| `exec_stat` | `work_exec_stat` | `ExecStatTool.java` |
| `exec_list` | `work_exec_list` | `ExecListTool.java` |

### 4.3 Bridge-Tools

| Old | New | Datei |
|---|---|---|
| `scratch_to_doc` | `work_file_to_doc` | `WorkspaceToDocTool.java` |
| `doc_to_scratch` | `doc_to_work_file` | `DocToWorkspaceTool.java` |

### 4.4 Recipe-Files updaten

Recipes die alte Namen referenzieren:

- `arthur.yaml` — `scratch_delete` → `work_file_delete`
- `eddie.yaml` — `scratch_delete` → `work_file_delete`
- `code-read.yaml` — `scratch_write`, `scratch_delete` → `work_file_*`

### 4.5 Manuals + Description-Strings

- `_vance/manuals/python.md` — `exec_run`-Erwähnungen
- `_vance/manuals/storage-surfaces.md` — alle `scratch_*`/`exec_*` raus, `work_*` rein
- `_vance/manuals/tools.md` — dito
- Description-Strings in den umbenannten Tools selbst (Self-Referenzen)
- Cross-Refs in `WorkspaceWriteTool`, `PythonRunTool`, `WakeupInTool`, etc. (siehe grep-Ergebnisse vom 2026-06-20)

## 5. WorkTarget-Layer (neu)

### 5.1 Datenmodell

```java
// vance-shared/.../worktarget/
record WorkTarget(WorkTargetKind kind, @Nullable String dirName) {
    public static WorkTarget client() { return new WorkTarget(CLIENT, null); }
    public static WorkTarget work(@Nullable String dirName) { return new WorkTarget(WORK, dirName); }
    public static WorkTarget defaultFor(ThinkProcessDocument p) {
        // CLIENT if foot connected else WORK with null (→ process-temp-RootDir)
    }
}

enum WorkTargetKind { CLIENT, WORK }
```

Persistierung: `process.engineParams["workTarget"]` als Map mit `kind`
und `dirName`. Standard Recipe-Param-Copy beim Spawn funktioniert
out-of-the-box.

### 5.2 Service

```java
// vance-brain/.../tools/worktarget/
class WorkTargetService {
    WorkTarget current(String processId);
    void set(String processId, WorkTarget target);
    /** Default-Resolution wenn engineParams nichts hat */
    WorkTarget defaultFor(ThinkProcessDocument process,
                         @Nullable ClientToolRegistry clientRegistry);
}
```

Default-Strategie:
- Falls Recipe `params.workTarget` setzt → use that
- Falls `clientRegistry.isConnected(sessionId)` → `CLIENT`
- Sonst → `WORK` mit `dirName=null` (process-temp via `WorkspaceDirResolver`)

### 5.3 Tools

**`work_target_get`** — gibt aktuellen Target + Optionen zurück:
```json
{
  "current": { "kind": "WORK", "dirName": "main" },
  "available": {
    "clientConnected": true,
    "rootDirs": ["main", "tmp52", "build-output"]
  }
}
```

**`work_target_set`** — setzt Target. Schema:
```json
{ "kind": "CLIENT" | "WORK", "dirName": "optional, only for WORK" }
```

Beide als primary in Engine-Default-Tools.

## 6. Generic Dispatch-Tools

`vance-brain/.../tools/worktarget/`:

| Tool | Dispatch nach (CLIENT) | Dispatch nach (WORK) |
|---|---|---|
| `file_read` | `client_file_read` | `work_file_read` (dirName aus target) |
| `file_write` | `client_file_write` | `work_file_write` (dirName aus target) |
| `file_edit` | `client_file_edit` | `work_file_edit` (dirName aus target) |
| `file_list` | `client_file_list` | `work_file_list` (dirName aus target) |
| `file_find` | `client_file_find` | `work_file_find` (dirName aus target) |
| `file_grep` | `client_file_grep` | `work_file_grep` (dirName aus target) |
| `file_head_tail` | `client_file_head_tail` | `work_file_head_tail` (dirName aus target) |
| `file_count` | `client_file_count` | `work_file_count` (dirName aus target) |
| `exec_run` | `client_exec_run` | `work_exec_run` (dirName aus target als cwd) |
| `exec_status` | `client_exec_status` | `work_exec_status` |
| `exec_tail` | `client_exec_tail` | `work_exec_tail` |
| `exec_kill` | `client_exec_kill` | `work_exec_kill` |

Jeder Wrapper ein dünner `@Component`-Spring-Bean, ~50 Zeilen Code.
Tool-Description statisch ("dispatches to the active work target —
see work_target_get for current value").

### 6.1 Originale werden `secondary`

`client_file_*`, `client_exec_*`, `work_file_*`, `work_exec_*` bleiben
in der Registry, aber sind in Engine-Defaults **nicht** mehr Primary —
sie sind via `find_tools` / `describe_tool` lazy erreichbar.

Recipe-Autor kann sie weiterhin explizit als `allowedToolsAdd` setzen
wenn er sie direkt LLM-sichtbar machen will (Spezialfälle).

## 7. Integration in Engines

### 7.1 BaseEngineTools

```java
// vance-brain/.../tools/worktarget/BaseEngineTools.java
public final class BaseEngineTools {
    /** Generic file/exec tools available to all worker engines via WorkTarget dispatch. */
    public static final Set<String> WORK_TARGET = Set.of(
        "file_read", "file_write", "file_edit", "file_list",
        "file_find", "file_grep", "file_head_tail", "file_count",
        "exec_run", "exec_status", "exec_tail", "exec_kill",
        "work_target_get", "work_target_set"
    );
}
```

### 7.2 Frankie-Integration

`FrankieEngine.allowedTools()` inkludiert `BaseEngineTools.WORK_TARGET`
zusätzlich zum bestehenden Engine-Baseline.

### 7.3 Andere Engines (später, nicht in diesem PR)

Ford, Marvin, … können nach Bedarf ebenfalls `BaseEngineTools.WORK_TARGET`
in ihre `allowedTools()` aufnehmen. Nicht im Scope dieses PR — die haben
funktionierende Recipes und brauchen keinen sofortigen Wechsel.

## 8. Coding-Recipe-Aufräumung

Nach Integration:

```yaml
# coding.yaml — vorher (heute)
allowedToolsAdd:
  - client_file_read
  - client_file_write
  # ... 12 client_*-Tools

# coding.yaml — nachher
params:
  workTarget:
    kind: WORK              # Default für Web/Default-Profile

profiles:
  foot:
    params:
      workTarget:
        kind: CLIENT        # Foot-Profile schaltet auf User-Local

# kein allowedToolsAdd mehr — file_*/exec_* sind Engine-Default,
# Backend kommt aus workTarget
```

Sauber, kompakt, profilbasiert. LLM-Manifest enthält 12 generische
Tools statt 24 backend-spezifische.

## 9. Code-Touchpoints

| Datei / Pfad | Aktion |
|---|---|
| `vance-brain/.../tools/workspace/Workspace*Tool.java` | name() rename + Description |
| `vance-brain/.../tools/workspace/WorkspaceEditTool.java` | **NEU** (Patch-Semantik) |
| `vance-brain/.../tools/exec/Exec*Tool.java` | name() rename + Description |
| `vance-brain/.../execution/ExecListTool.java` | name() rename |
| `vance-brain/.../tools/kinds/WorkspaceToDocTool.java` | name() rename |
| `vance-brain/.../tools/kinds/DocToWorkspaceTool.java` | name() rename |
| `vance-defaults/recipes/arthur.yaml` | name update |
| `vance-defaults/recipes/eddie.yaml` | name update |
| `vance-defaults/recipes/code-read.yaml` | name update |
| `vance-defaults/manuals/python.md` | name update |
| `vance-defaults/manuals/storage-surfaces.md` | name update |
| `vance-defaults/manuals/tools.md` | name update |
| `vance-shared/.../worktarget/WorkTarget.java` | **NEU** (record) |
| `vance-shared/.../worktarget/WorkTargetKind.java` | **NEU** (enum) |
| `vance-brain/.../tools/worktarget/` | **NEU PACKAGE** — Service, 14 Tools, BaseEngineTools |
| `vance-brain/.../frankie/FrankieEngine.java` | `allowedTools()` erweitern |
| `vance-defaults/recipes/coding.yaml` | `allowedToolsAdd` raus, `workTarget` rein |
| `specification/public/frankie-engine.md` | §3 Datenmodell-Hinweis aktualisieren wenn fertig |

## 10. Migration — Reihenfolge

Vier Milestones, jeder commit-fähig:

### Milestone A: Backend-Renames + neues `work_file_edit`

1. 9 `scratch_*` → `work_file_*` (rename `name()`-returns + Descriptions)
2. 7 `exec_*` → `work_exec_*`
3. 2 Bridge-Tools (`scratch_to_doc` → `work_file_to_doc`, `doc_to_scratch` → `doc_to_work_file`)
4. Neuer `WorkspaceEditTool` mit Patch-Semantik (analog `ClientFileEditTool`)
5. Recipe-Files updaten (`arthur.yaml`, `eddie.yaml`, `code-read.yaml`)
6. Manual-Files updaten + Description-Self-References
7. Tests laufen lassen — keine Verhaltensänderung

### Milestone B: WorkTarget-Layer

8. `WorkTarget`-Record + `WorkTargetKind`-Enum (in vance-shared)
9. `WorkTargetService` (in vance-brain)
10. `WorkTargetGetTool`, `WorkTargetSetTool`
11. Unit-Tests

### Milestone C: Generic Dispatch-Tools

12. 8 `file_*` Generic-Tools (Wrapper)
13. 4 `exec_*` Generic-Tools (Wrapper)
14. `BaseEngineTools` Konstante
15. Dispatch-Tests (Mock-Tools verifizieren Routing)

### Milestone D: Integration

16. `FrankieEngine.allowedTools()` erweitern
17. `coding.yaml` aufräumen — workTarget-Block, allowedToolsAdd raus
18. E2E-Test: Coding-Worker im Foot-Profile schreibt File via `file_write`
19. `specification/public/frankie-engine.md` §3 nachziehen wenn workTarget produktiv

## 11. Aufwand

| Milestone | Aufwand |
|---|---|
| A: Renames + new edit | 1 Tag |
| B: WorkTarget-Layer | 1 Tag |
| C: Generic Tools | 2 Tage |
| D: Integration + E2E | 1 Tag |
| **Summe** | **5 Tage** |

## 12. Was NICHT in diesem Plan

- **Ford/Marvin/Eddie auf `BaseEngineTools.WORK_TARGET` umstellen** —
  optional, jede Engine separat wenn der Bedarf da ist
- **Per-Recipe Whitelist statt `allowedToolsAdd`** — Framework-Erweiterung,
  separates Item (siehe Diskussion in Frankie-Spec-Phase)
- **`WorkTargetKind.DOC`** (Vance-Documents als Target) — interessant,
  aber `doc_*` hat eine andere Semantik (Knowledge-Store, nicht File-Tree).
  Wenn überhaupt, später als eigene Erweiterung
- **`work_target_set` mit Permission-Gate** — z.B. "User-spawned darf
  nicht CLIENT setzen wenn Foot nicht connected" — Default-Resolution
  in §5.2 löst das schon, Hardening kommt mit konkretem Use-Case

## 13. Bezug

- `specification/public/frankie-engine.md` — Engine die das Pattern primär nutzt
- `planning/archive/coding-recipe.md` — Recipe das den Generic-Layer braucht
- `planning/archive/frankie-engine.md` — Original-Design der Frankie-Engine
- `instructions/pi-analyse.md` — Pi-Vergleichsnotizen
- `vance-brain/.../recipe/RecipeResolver.java::computeAllowed` —
  bestehende Semantik (`(engineDefault ∪ add) ∖ remove`)
