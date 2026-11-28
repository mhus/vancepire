# Script Document-API + Cortex Run-Management

> Implementation-Plan für Document-Zugriff aus JS- und Python-Scripten heraus,
> ENV-Injection für ExecJobs, Labels als generisches Filter-Mechanismus, und
> ein Runs-Panel im Cortex pro Script-Dokument. Hervorgegangen aus der
> Diskussion 2026-06-12 zwischen User und Claude.

## 1. Ziel

Heute laufen JS- und Python-Scripte in Vance, haben aber **keinen Zugriff auf
Documents**. Documents leben in MongoDB, nicht im Filesystem; Scripts sehen
nur den Workspace-Scratch-Ordner. Diesen Bruch wollen wir schließen — sauber,
ohne Sonderlocken, mit symmetrischem Verhalten zwischen JS und Python.

Zusätzlich kriegt der Cortex ein Management-Panel pro Script-Dokument, das
laufende und kürzliche Runs zeigt — basierend auf einem Label-System auf
`ExecJob`s. Daraus folgen ein paar Begleit-Patches: ENV-Injection in
`ExecManager`, Schutz von Sessions vor Idle-Sweep solange ein ExecJob für
sie läuft.

**Was wir wollen** (klar abgegrenzt):

- Symmetrische Document-API in JS und Python: `read`, `write`, `list`,
  `delete`, `meta`. Gleicher Vertrag, sprachidiomatisches Binding.
- Sichere ENV-Injection beim Subprocess-Spawn: kein Leak der JVM-Environment,
  expliziter Token + Brain-URL + Project-ID.
- Generisches Label-System auf `ExecJob`/`ExecutionRegistryEntry`, das nicht
  nur die Cortex-Doc-Linkage abdeckt, sondern auch Sprache, Quelle, etc.
- Cortex Runs-Panel pro Script-Dokument: aktive Runs + History (10 Stück) +
  Tail/Kill.
- `SessionIdleSweeper`/`SuspendSweeper` respektieren laufende ExecJobs.

**Was wir NICHT wollen** (v1):

- Keine eigene Script-Engine als ThinkProcess. Scripts bleiben ExecJobs (für
  Python) bzw. in-JVM-Calls (für JS) — kein Lane-Lock, kein Status-Set wie
  ThinkProcess.
- Kein Resume/Restart laufender Scripts nach Brain-Restart. Stop = Failed.
  Der User triggert manuell neu.
- Keine eigene `script_runs`-Mongo-Collection. History lebt als gekapptes
  Array auf dem Doc-Meta (max 10). Forensik darüber hinaus = Log-Files lesen.
- Keine k8s-Worker-Pods für Long-Running. Subprocess stirbt mit Pod —
  bewusst aus dem Scope.
- Keine Cross-Document-Run-View (à la "alle laufenden Scripte tenant-weit") —
  das gibt's später ggf. als Admin-View, nicht jetzt.

## 2. Stand: was es schon gibt

### 2.1 ExecManager + Execution-Registry (Brain)

`vance/vance-brain/src/main/java/de/mhus/vance/brain/tools/exec/ExecManager.java`
ist das Subsystem für Shell-Subprocess-Execution:

- Spawnt via `ProcessBuilder("/bin/sh", "-c", command)` (siehe Zeile 428-430).
  **Keine ENV-Injection** — Subprocess erbt die komplette JVM-Environment.
  → **Lücke 1.**
- Project-scoped Job-Map (`Map<projectId, Map<jobId, ExecJob>>`).
- Working directory = WorkspaceService-RootDir des Projekts.
- Live-Output in StringBuilder + persistent in stdout/stderr-Logfiles.
- Watchdog für deadline-basiertes Hard-Kill.
- Tool-Surface vorhanden: `exec_run`, `exec_status`, `exec_check`,
  `exec_kill`, `exec_tail`, `exec_stat` (siehe `tools/exec/`).
- `submit`-Overloads (Zeile 102, 113, 131): keiner nimmt eine Env-Map an.
- `submitTracked` (Zeile 246): Async-Variante explizit für REST-Caller wie
  `PythonCortexController`.

`vance/vance-brain/src/main/java/de/mhus/vance/brain/execution/ExecutionRegistryService.java`
ist der cross-side Index — kennt Jobs von Brain und Foot. Pro Entry:
`tenantId`, `projectId`, `sessionId`, `processId`, `command`, `dirName`,
`startedAt`, `lastOutputAt`, `status`, `stdoutFile`, `stderrFile`.
**Keine Labels.** → **Lücke 2.**

### 2.2 Python-Cortex (Brain)

`vance/vance-brain/src/main/java/de/mhus/vance/brain/python/cortex/PythonCortexController.java`
ist die REST-Surface der Web-UI für Python-Execution:

- `POST /brain/{tenant}/python/execute` startet Run.
- `GET  /brain/{tenant}/python/executions/{id}` Status-Polling.
- `POST /brain/{tenant}/python/executions/{id}/cancel` Cancel.

Spawnt durch `PythonExecutionService` (RootDir-Bootstrap + Script-File-Write)
+ `ExecManager.submitTracked`. Heute also schon der ExecManager-Pfad — wir
erweitern nur den Spawn, kein Neubau.

LLM-Pfad parallel: `python_run`-Tool
(`vance/vance-brain/src/main/java/de/mhus/vance/brain/tools/python/PythonRunTool.java`)
nutzt denselben `PythonExecutionService`. **Beide Pfade konvergieren auf
identischen Workspace-State.** Gut — beide kriegen die ENV-Injection an
derselben Stelle.

### 2.3 JS-Cortex (Brain)

`vance/vance-brain/src/main/java/de/mhus/vance/brain/script/GraaljsScriptExecutor.java`
führt JS in-JVM aus (GraalJS). `VanceScriptApi`
(`vance/vance-brain/src/main/java/de/mhus/vance/brain/script/VanceScriptApi.java`)
ist das Java-Objekt, das in den GraalJS-Context gebunden wird — Scripts
sehen es als `vance.*`. Heute hat das API Logging und ggf. weitere
Helper, aber **keine Document-Methoden**. → **Lücke 3.**

`ScriptCortexExecutionService` koordiniert den Run.
`ScriptExecutionWsRegistry` und `ScriptExecutionSubscribeHandler` machen den
Live-Output-Stream über WebSocket.

### 2.4 Document-API (Brain)

`vance/vance-brain/src/main/java/de/mhus/vance/brain/documents/DocumentController.java`
hat die volle REST-Surface:

| Method | Path | Use |
|---|---|---|
| GET    | `/brain/{tenant}/documents` | Listing mit Filter |
| GET    | `/brain/{tenant}/documents/folder` | Folder-Nav |
| GET    | `/brain/{tenant}/documents/folders` | Folder-Liste |
| GET    | `/brain/{tenant}/documents/kinds` | Doc-Kind-Inventory |
| GET    | `/brain/{tenant}/documents/by-path` | Lookup by path |
| GET    | `/brain/{tenant}/documents/{id}` | Full Doc |
| POST   | `/brain/{tenant}/documents` | Create |
| POST   | `/brain/{tenant}/documents/upload` | Multipart-Upload |
| GET    | `/brain/{tenant}/documents/{id}/content` | Content-Bytes |
| PUT    | `/brain/{tenant}/documents/{id}/content` | Update-Content |

**Das ist exakt, was Scripts brauchen.** Python kann das via JWT direkt
konsumieren; JS kriegt eine in-JVM-Brücke darüber. → Keine neuen Endpoints
nötig in v1.

### 2.5 Sweeper

`SessionIdleSweeper.hasActiveEngine(session)`
(`vance/vance-brain/src/main/java/de/mhus/vance/brain/session/SessionIdleSweeper.java`
Zeile 94-106) prüft ausschließlich `ThinkProcessStatus.RUNNING|BLOCKED|PAUSED`.
**ExecJobs werden ignoriert.** → **Lücke 4.**

`SuspendSweeper` (analoger Pfad, noch zu lesen) — vermutlich derselbe
Mechanismus.

## 3. Gaps zusammengefasst

| Lücke | Ort | Patch-Größe |
|---|---|---|
| 1. ENV-Injection in ExecManager | `ExecManager`, `ExecJob`, `submit`-Overloads, `ProcessBuilder`-Aufruf | klein |
| 2. Labels auf ExecJob/Registry | `ExecJob`, `ExecutionRegistryEntry`, `ExecutionRegistryService.list(...)` | klein |
| 3. Document-Methods im VanceScriptApi (JS) | `VanceScriptApi` + neuer `DocumentService`-Inject | mittel |
| 4. Sweeper-Predicate auf ExecJobs | `SessionIdleSweeper.hasActiveEngine`, ggf. `SuspendSweeper` | trivial |
| 5. Bundled `vance.py` Python-Helper | neu unter `vance-brain/src/main/resources/python-helpers/` | mittel |
| 6. Script-Run-Token (JWT-Scope) | Token-Service / JWT-Issuer | mittel |
| 7. Cortex Runs-Panel | Web-UI `cortex.html` (Python-Doc-Kind) | mittel |
| 8. Doc-Meta `recentRuns[]` | `DocumentDocument`-Meta-Feld + ExecManager-Callback | klein |

## 4. Architektur

### 4.1 Document-API-Contract (symmetrisch)

Definiert in der Spec einmal, in JS und Python sprachidiomatisch gebunden.
Methoden in Pseudosyntax:

```
read(path)            -> string            (UTF-8)
readBytes(path)       -> bytes
write(path, content)  -> void              (creates if missing, overwrites else)
writeBytes(path, b)   -> void
exists(path)          -> boolean
list(prefix?)         -> [DocumentSummary] (id, name, path, kind, mtime)
delete(path)          -> void              (soft-delete via DocumentService)
meta(path)            -> DocumentMeta      (kind, mimeType, size, mtime, ...)
```

**Path-Semantik**: identisch zu `DocumentDocument.path` (z.B.
`scripts/foo.py`, `data/seed.json`). Scope ist immer das Projekt des Runs —
weder Cross-Project- noch Tenant-Wide-Access in v1.

**Berechtigung**: durch den Script-Run-Token (siehe §4.4). Scripts dürfen
nicht mehr als der Run-Owner.

**Fehlersemantik**: 404 → `DocumentNotFoundException` (Python) / `throw new Error("not found")` (JS); andere Fehler durchgereicht.

### 4.2 JS-Binding (in-JVM)

`VanceScriptApi` kriegt ein neues Sub-Objekt `documents`:

```js
const txt = vance.documents.read("data/seed.json");
vance.documents.write("output/report.md", "# Hello");
const items = vance.documents.list("scripts/");
```

Implementation: `DocumentService` per Constructor-Injection in
`VanceScriptApi`. Aufrufe gehen direkt durch — keine REST, kein JWT,
keine Token-Validierung (der Run-Context kennt schon tenant/project).
Berechtigung wird beim Run-Start einmal gegen den initiierenden User
geprüft; während des Runs gilt: das Script darf alles, was der User darf.

`@HostAccess.Export` an den Java-Methoden, damit GraalJS sie sieht.

### 4.3 Python-Binding (REST + ENV)

Python-Subprocess kriegt beim Spawn diese ENV-Variablen:

| Variable | Wert | Beispiel |
|---|---|---|
| `VANCE_BRAIN_URL` | Basis-URL inkl. Tenant-Pfad | `http://localhost:8080/brain/acme` |
| `VANCE_TENANT` | Tenant-ID | `acme` |
| `VANCE_PROJECT` | Project-ID | `proj-42` |
| `VANCE_SESSION` | Session-ID (falls vorhanden) | `sess-77` |
| `VANCE_RUN_ID` | ExecJob-ID (= Script-Run-ID) | `exec-abc-123` |
| `VANCE_TOKEN` | Script-Run-Token | `eyJhbGc...` |

**Bundled `vance.py`-Helper** im Subprocess-Workdir (oder via
`PYTHONPATH`-Inject in einen ressourcen-globalen Pfad):

```python
import vance

# Module-Level liest beim Import die ENV-Variablen.
txt = vance.documents.read("data/seed.json")
vance.documents.write("output/report.md", "# Hello")
items = vance.documents.list(prefix="scripts/")
```

Implementation: `vance.documents.*` macht `requests.get/post` gegen
`VANCE_BRAIN_URL/documents/...` mit `Authorization: Bearer VANCE_TOKEN`.
Dünne Schicht, keine eigene Pufferung/Cache in v1.

Bundled-Helper kommt aus `vance-brain/src/main/resources/python-helpers/vance/`
(Package-Layout). `PythonExecutionService` packt's beim Run-Setup neben
das Script und setzt `PYTHONPATH` darauf (oder kopiert ins Workdir).

### 4.4 Script-Run-Token

Gesondertes Token, **kein User-Session-JWT-Reuse**. Eigenschaften:

- Scope: tenant + project + (optional) session.
- Subject: der initiierende User (Permission-Quelle).
- TTL: gebunden an den Run — server-seitig invalidierbar wenn der Job
  terminiert (`COMPLETED`/`FAILED`/`KILLED`). Hard-TTL als Safety-Net
  (z.B. 24h), wird vom Watchdog-Path mit dem Job-Kill mitgenommen.
- Permissions: vererbt vom User-Subject zum Zeitpunkt des Spawns; Script
  bekommt **nicht mehr Rechte** als der Spawner.

In v1 kann der Token-Issuer ein simpler Spring-Bean sein, der mit dem
existierenden JWT-Signing-Key arbeitet — eigene Claims (`runId`, `scope`,
`type: "script-run"`). Validation läuft durch den existierenden JWT-Filter
+ einen extra Check `type == script-run` für Document-API-Calls.

**Warum nicht User-Session-Token**: weil der Run die User-Session überleben
kann (User schließt Browser, Cortex-Polling stoppt, Subprocess läuft 10min
weiter und schreibt am Ende ein Output-Doc). Session-Token wäre dann
abgelaufen. Run-Token hat eigenen Lifecycle.

### 4.5 Labels auf ExecJob

`ExecJob` und `ExecutionRegistryEntry` bekommen `Map<String,String> labels`
(immutable, default leer). Keys sind frei, aber Konvention:

**Reserved (system-set) Keys:**

| Key | Wert | Wer setzt |
|---|---|---|
| `cortex.document` | voller Doc-Path (z.B. `scripts/foo.py`) | `PythonCortexController`, JS-Cortex-Run |
| `cortex.source` | `cortex` / `llm-tool` / `manual` | Spawn-Caller |
| `cortex.language` | `python` / `js` / `shell` | Spawn-Caller |
| `cortex.runKind` | `script` / `validate` / `shell` | Spawn-Caller |

**User-/Tool-set Keys**: frei, Konvention `meta.*` oder unprefixed.

`ExecutionRegistryService.list(...)` kriegt einen Overload mit
`Map<String,String> labelSelector` (equals-match, AND über alle Keys).

**Wichtig — Abgrenzung Micrometer-Tags:** Diese Labels sind reine
Per-Instance-Metadaten in einer In-Memory-Map. Sie werden **nicht** an
Micrometer/Prometheus weitergereicht. Die CLAUDE.md-Regel "niemals
projectId/documentPath als Tag" gilt für **Metrik**-Tags (Kardinalität
explodiert im TSDB) — `cortex.document=scripts/foo.py` als ExecJob-Label
ist davon nicht betroffen.

### 4.6 Cortex Runs-Panel + Doc-Meta `recentRuns[]`

Im Python-Doc-Editor des Cortex (siehe `specification/public/cortex.md`) kommt ein
kleines Runs-Panel:

- **Aktiver Run** (falls vorhanden, max 1 sichtbar): Status, Started-At,
  Duration, Tail-Stream via existierender `ScriptExecutionWsRegistry` /
  `EXEC_*`-Events, Kill-Button.
- **Recent Runs** (max 10): Liste mit Status, Started-At, Dauer, Exit-Code,
  Click → Log-Viewer (lädt stdout/stderr-File aus `ExecJob.stdoutFile`).

**Discovery** (welche Runs gehören zu diesem Doc?):

- Live: `ExecutionRegistryService.list(tenant, project, {cortex.document: docPath})`.
- History: `DocumentDocument.meta.recentRuns[]`, gepflegt vom Spawn-Pfad.

`recentRuns[]`-Struktur (auf `DocumentDocument.meta`, NICHT im Content —
sonst triggert jeder Run eine neue Version):

```yaml
recentRuns:
  - id: exec-abc-123
    status: COMPLETED       # RUNNING | COMPLETED | FAILED | KILLED | ORPHANED
    startedAt: 2026-06-12T14:23:01Z
    finishedAt: 2026-06-12T14:23:08Z
    exitCode: 0
    durationMs: 7012
    triggeredBy: wile.coyote     # User-Login
    source: cortex          # entspricht cortex.source-Label
  # ... max 10
```

Update-Logik:

- Beim Spawn: vorne pushen mit `status=RUNNING`, ältesten droppen wenn >10.
- Beim Terminal-Event (`EXEC_FINISHED`/`EXEC_TIMEOUT`/Kill): in-place
  updaten via `DocumentService.updateMeta(...)` oder atomar via
  `MongoTemplate.updateFirst(...)` mit Array-Operator
  (`$set: { "meta.recentRuns.$[r]....": ... }`).
- Verlust-Toleranz: wenn das Update fehlschlägt (z.B. Brain-Crash zwischen
  Spawn und Terminal), bleibt `status=RUNNING` stehen — beim nächsten
  Doc-Open zeigt die UI eine stale-RUNNING-Entry, die wir beim Open via
  Registry-Lookup auflösen (ist sie noch aktiv? wenn nein: ORPHANED).

### 4.7 Sweeper-Erweiterung

`SessionIdleSweeper.hasActiveEngine(session)` erweitern um:

```java
if (executionRegistryService.hasActiveJobsForSession(
        session.getTenantId(), session.getSessionId())) {
    return true;
}
```

Analog `SuspendSweeper` (nach Lesung anpassen).

`ExecutionRegistryService.hasActiveJobsForSession(...)` neue Methode:
iteriert über In-Memory-Index, prüft `status == RUNNING && sessionId
matched`. O(n) über Active-Jobs, trivial.

## 5. Phasen

### Phase 1: ExecManager-Labels + Sweeper

**Scope**: nur die Infrastruktur, noch keine Script-API.

- `ExecJob` + `ExecutionRegistryEntry` bekommen `Map<String,String> labels`.
- `ExecManager.submit(...)`-Overloads durchreichen, `submitTracked` auch.
- `ExecRunTool` / `python_run` / Cortex-Spawn füllen die Reserved-Keys
  (`cortex.source=llm-tool` resp. `cortex.source=cortex`,
  `cortex.language=...`, `cortex.runKind=...`, `cortex.document=...`
  wenn anwendbar).
- `ExecutionRegistryService.list(...)` + `hasActiveJobsForSession(...)`.
- `SessionIdleSweeper` + `SuspendSweeper` Predicate-Add.
- Unit-Tests: Label-Filter-Match, Sweeper-Skip.

**Risiko**: gering, keine API-Breakage (Labels haben Default = leer).

### Phase 2: ENV-Injection

- `ExecJob` bekommt `Map<String,String> env` (immutable, optional).
- `ExecManager.submit(...)`-Overloads durchreichen.
- `runJob` (private) ruft `pb.environment().clear(); pb.environment().putAll(env)` —
  **clean env, kein Leak**. Default-Verhalten der existierenden
  Caller (`ExecRunTool` u.a.): keine env-Map mitgegeben → kein
  `clear`-Aufruf, alte Semantik bleibt erhalten (Inherit). Erst wenn ein
  Caller explizit env passt, wird's gestripped.
- Unit-Test: Subprocess sieht NUR die übergebenen Vars, wenn env mitgegeben.

**Risiko**: gering. Backward-compatible weil Default = null.

### Phase 3: Script-Run-Token + Document-API JS

- Script-Run-Token: neuer `ScriptRunTokenService` mit `issue(runId, scope)`
  und `invalidate(runId)`. JWT-Claims: `runId`, `tenantId`, `projectId`,
  `sessionId?`, `subject`, `type=script-run`, `exp` (24h hart).
- JWT-Filter / Permission-Resolver akzeptiert den neuen `type`.
- `VanceScriptApi.documents` Sub-Objekt mit `read/write/list/delete/exists/meta/readBytes/writeBytes`.
  Constructor-Injection von `DocumentService`.
- `@HostAccess.Export` Markierungen.
- Integration-Test: JS-Script liest+schreibt Doc, sieht es danach in `list`.

**Risiko**: Token-System hat Cross-Schnitt zur Auth — sorgfältig.

### Phase 4: Python-Helper + ENV-Wiring + Cortex Spawn

- `vance-brain/src/main/resources/python-helpers/vance/__init__.py` +
  `vance/documents.py`: dünne `requests`-Wrapper.
- `PythonExecutionService` setzt beim Spawn:
  - ENV-Map mit `VANCE_BRAIN_URL`, `VANCE_TENANT`, `VANCE_PROJECT`,
    `VANCE_SESSION?`, `VANCE_RUN_ID`, `VANCE_TOKEN`.
  - Helper-Package wird ins Workdir kopiert oder via `PYTHONPATH` injected.
- Token wird beim Spawn via `ScriptRunTokenService.issue(...)` erzeugt,
  beim Terminal-Event invalidiert.
- `PythonRunTool` + `PythonCortexController` beide nutzen denselben
  Service — keine Asymmetrie zwischen LLM- und Cortex-Pfad.
- E2E-Test in `qa/ai-test/`: Python-Script schreibt Doc, validiert via
  `DocumentService` dass es da ist.

**Risiko**: mittel — Python-Package-Layout muss in allen Spawn-Pfaden
auffindbar sein. Wenn `PYTHONPATH`-Inject schmutzig wird, alternativ:
Helper jedes Mal ins Workdir kopieren.

### Phase 5: Cortex Runs-Panel + Doc-Meta `recentRuns[]`

- `DocumentDocument.meta.recentRuns[]` Feld (Liste von Sub-Objekten).
- Update-Logik: Spawn-Pfad pusht `RUNNING`, Terminal-Event-Handler
  updated zu Terminal-Status. Stale-Erkennung beim Doc-Open.
- Web-UI: `cortex.html` Python-Doc-Tab kriegt Runs-Panel-Komponente.
  REST-Surface: `GET /brain/{tenant}/documents/{id}` liefert
  `meta.recentRuns[]` schon mit; aktive Runs kommen aus
  `GET /brain/{tenant}/executions?labelSelector=cortex.document:<path>`
  (neuer Endpoint auf `ExecutionsController`).
- Kill-Action via existierendem `POST /python/executions/{id}/cancel`
  (oder generischer auf `ExecutionsController`).

**Risiko**: gering — UI-Arbeit, kein neues Backend-Konzept mehr.

## 6. Offene Fragen

1. **JS-Run als ExecJob oder bleibt's in-JVM?** Wenn JS-Cortex-Run heute
   nicht durch `ExecManager` geht (sondern direkt in `GraaljsScriptExecutor`),
   dann hat ein JS-Run keinen ExecJob, keine Labels, keine Recent-Runs. Soll
   das Runs-Panel auch für JS-Docs funktionieren? Tendenz: ja — dann muss
   JS-Run einen "synthetischen ExecJob"-Eintrag in der Registry kriegen, oder
   die Registry kriegt eine zweite Job-Sorte ("InProcessJob"). Zu klären.

2. **Sweeper schützt Session — aber was, wenn kein Session-Scope?** Wenn ein
   ExecJob nur projekt-scoped ist (kein `sessionId` gestempelt), wird er vom
   Sweeper-Check ignoriert. Macht Sinn in der Sweeper-Logik (Sessions-Sweeper
   sweept Sessions, nicht Projekte), aber wir müssen sicherstellen, dass
   alle Cortex/Python-Spawns die `sessionId` korrekt mitschreiben — sonst
   ist die Session-Protection durchlässig.

3. **`PYTHONPATH` vs. Helper-in-Workdir.** Wenn Cortex-Workspaces
   `requirements.txt` haben und `pip install` läuft, kann `PYTHONPATH`-Inject
   überschrieben werden. Sicherer: Helper als Workdir-Datei (z.B.
   `_vance/vance/__init__.py`) und doc'd User-Anti-Pattern "nicht überschreiben".
   Praktischer: `pip install`-Hook der den Helper mit-installiert. Zu
   entscheiden.

4. **Token-Permissions-Snapshot vs. live**. Wenn der User mitten im Script-Run
   suspendiert wird (Admin-Action), soll der laufende Script-Run dann sofort
   verwehrt werden oder zu Ende laufen dürfen? V1: Snapshot, lebt bis
   Job-Ende. Spätere Iteration: Live-Check pro Request.

5. **JS-Bytes-API**: `vance.documents.readBytes()` in JS — was ist der Typ
   am GraalJS-Boundary? `byte[]` wird zu `Int8Array` mappen müssen, was
   für JS-Devs ungewohnt ist. Ggf. `Uint8Array` über Conversion erzwingen.
   Klären bei Implementierung.

## 7. Was anschließend möglich wird (out of scope, aber als Ausblick)

- **Workflow-Scripte**: JS-Scripte triggern eigene LLM-Runs via einem
  Document-gespeicherten Prompt — der Loop "lies Doc → llm-call → schreib Doc"
  ist dann nur noch JS.
- **Data-Mining-Jobs in Python**: lange laufende Analyse, schreibt Ergebnisse
  als Doc, läuft im Hintergrund weiter wenn User Cortex schließt.
- **Script-Run-as-ThinkProcess** (nur falls jemals nötig): aktuell explizit
  abgelehnt, aber wenn Scripts mit Inbox/ProcessEvent/`drainPending` arbeiten
  sollen (z.B. Tool-Calls aus dem Script raus mit Backpressure), dann wäre
  die Hactar-Familie der konzeptionelle Pfad. Heute nicht.

## 8. Reihenfolge & Größe

Phasen 1-2 sind Infrastruktur ohne sichtbares Feature, in einer PR
zusammen denkbar. Phase 3 ist die größere — Token-System + JS-API.
Phase 4 ergänzt Python symmetrisch. Phase 5 ist UI.

Empfehlung: **Phase 1 + 2 in einem PR**, dann **Phase 3** alleine,
dann **Phase 4**, dann **Phase 5**. Vier PRs, jeweils mit eigenen
Unit-Tests; nur Phase 4 zieht einen E2E-Test in `qa/ai-test/` nach
sich.
