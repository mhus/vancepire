# Zentrale Execution-Registry

> Implementation-Plan für einen schlanken Brain-zentralen Index aller
> laufenden Shell-Executions — auf Brain UND Foot. Kein neuer
> Lifecycle-Manager: die existierenden lokalen Services (`ExecManager` im
> Brain, `ClientExecutorService` im Foot) bleiben Hoheitsträger über ihre
> Processes. Brain hält nur den **Index** und routet Steuerbefehle
> (kill/stat/tail) über die bestehende Tool-Pipe an den Owner.
> Hervorgegangen aus der Diskussion in `instructions/tools.md` §
> "Zentraler execute service".

## 1. Ziel

Heute existieren Executions in zwei voneinander isolierten Welten:

- **Brain-Seite:** `ExecManager` (Tenant/Project-gescoped, Logs in Jobdir
  persistiert) + LLM-Tools `ExecRunTool/StatusTool/KillTool`.
- **Foot-Seite:** `ClientExecutorService` (global, ohne Scope) + ClientTools
  `ClientExecRun/Status/Kill`, vom Brain via `CLIENT_TOOL_INVOKE`
  aufgerufen.

Brain weiß von Foot-Jobs nur, solange der LLM-Turn läuft, in dem
`client_exec_run` aufgerufen wurde. Sobald der Turn vorbei ist, fehlt der
Faden zum laufenden Process. Es gibt keine projekt- oder
session-übergreifende Sicht „was läuft gerade wo".

**Was wir wollen** (klar abgegrenzt):

- Brain-zentrale Liste aller laufenden Executions, beider Seiten,
  per Tenant/Project/Session/Process zuordenbar.
- Operationen `kill`, `stat`, `tail(n)` als Tools (für LLM und
  später Web-UI), unabhängig davon ob die Execution auf Brain oder
  Foot läuft.
- „Macht der noch was?" ehrlich beantwortbar via `lastOutputAt`.
- Späterer Log-Truncate-Stream auf Owner-Seite ist kompatibel — die
  Tool-Surface (`tail/stat`) bleibt gleich.

**Was wir NICHT wollen:**

- Brain übernimmt keinen Lifecycle. Spawn/Kill bleiben auf der Owner-Seite.
  Brain darf nur **anfragen**, nicht remote Processes starten.
- Keine Log-Suche über RAG.
- Keine Log-Aggregation in Mongo. Logs bleiben als Files beim Owner;
  Pull-on-demand via existierendem `client_file_upload` ins
  Brain-Workspace, wenn der LLM/Nutzer sie wirklich braucht.
- Keine zweite Execution-Protokoll-Schicht parallel zur Tool-Pipe.

## 2. Stand: was es schon gibt

### 2.1 Brain-Seite

`vance-brain/src/main/java/de/mhus/vance/brain/tools/exec/`

- `ExecManager` — parallele Shell-Execution, Tenant/Project-Scope,
  Logs in Jobdir persistiert, Limit 32 Jobs/Project, Status
  `RUNNING|COMPLETED|FAILED|KILLED|ORPHANED`, API
  `start/get/list/kill/waitFor/killAllForProject`.
- `ExecJob` — Job-Metadaten + In-Memory stdout/stderr-Buffer.
- LLM-Tools: `ExecRunTool`, `ExecStatusTool`, `ExecKillTool`,
  `ExecJobRenderer`.

### 2.2 Foot-Seite

`vance-foot/src/main/java/de/mhus/vance/foot/tools/exec/`

- `ClientExecutorService` — Registry mit bis zu 32 Jobs **global** (kein
  Project/Session-Scope), Logs unter `data/client-exec/<jobId>/`,
  API `kill/list/get/waitFor`.
- `ClientExecJob` — Status-Tracking (`RUNNING|COMPLETED|FAILED|KILLED`).
- ClientTools (Brain-aufrufbar): `ClientExecRunTool`,
  `ClientExecStatusTool`, `ClientExecKillTool`.

### 2.3 Cross-Side-Mechanik

- Brain → Foot: `ClientToolService` registriert Tools beim Connect via
  Frame `CLIENT_TOOL_REGISTER`; Brain ruft `CLIENT_TOOL_INVOKE` und
  bekommt Reply. Genau die Pipe für `kill/stat/tail` an einen
  bestimmten Foot-Client.
- Foot → Brain: heute **nur als Reply** auf einen Brain-initiierten
  Request. Kein Foot-initiierter Push-Frame vorhanden.
- Workspace-Transfer: `BrainTransferService` ↔ `FootTransferService`,
  Tools `ClientFileUploadTool` / `ClientFileDownloadTool`. Log-File-Pull
  ist damit eine Einzeile (`client_file_upload` auf
  `data/client-exec/<jobId>/stdout.log`).

## 3. Lücken

1. **Kein Brain-Index für Foot-Jobs.** Brain weiß sie nur transient
   während eines Tool-Calls. Sobald der Turn vorbei ist, fehlt der
   Faden.
2. **Kein `lastOutputAt`.** Weder `ExecJob` noch `ClientExecJob` tracken
   „zuletzt etwas geschrieben" — daher keine ehrliche
   „macht-der-noch-was"-Antwort.
3. **Kein dediziertes `tail(n)`-Tool.** Logs nur über generischen
   File-Read/Upload zugänglich; LLM müsste Pfade kennen.
4. **Foot-Scope fehlt.** `ClientExecJob` wird ohne Tenant/Project/Session-
   Bind angelegt. Für die Registry-Sicht muss der aktive Session-Bind
   beim Spawn mitgehen.
5. **Kein Foot→Brain-Push.** Für „Foot meldet Spawn/Tick/Ende" gibt es
   heute keinen Frame-Typ. Das ist der einzige neue Protokoll-Punkt.

## 4. Design

### 4.1 Datenmodell `ExecutionRegistryEntry`

In-Memory im Brain (kein Mongo — flüchtig, lebt mit dem Brain-Pod).
Pro Eintrag:

- `executionId` — global eindeutig (UUID)
- `owner` — `BRAIN` | `FOOT(clientId)`
- `tenantId`, `projectId`, `sessionId`, `processId` (letzteres optional;
  wenn ein Think-Process die Execution gespawnt hat)
- `command`, `args`, `dirName`
- `startedAt`, `lastOutputAt`, `endedAt` (nullable)
- `status` — gespiegelt aus dem Owner-Status-Enum (RUNNING / DONE /
  FAILED / KILLED / ORPHANED)
- `exitCode` (nullable), `logPath` (Owner-Pfad, für späteres Pull)

### 4.2 Service `ExecutionRegistryService` (Brain)

Drei Eingangsquellen:

1. **Brain-Spawn:** `ExecManager.start(...)` ruft am Ende
   `registry.register(...)`; bei Status-Change `registry.update(...)`.
2. **Foot-Push:** neuer Frame `EXEC_EVENT` mit Varianten
   `started | tick | ended`. Foot sendet bei eigenem Spawn (auch wenn
   nicht durch Brain-Tool initiiert), bei Output-Tick (gedrosselt) und
   beim Beenden. Brain-Handler ruft `registry.applyEvent(...)`.
3. **Reconciliation beim Reconnect:** Foot sendet beim Connect zusätzlich
   zum `CLIENT_TOOL_REGISTER` einen `EXEC_LIST_SNAPSHOT` mit allen
   aktuell laufenden Jobs. Brain überschreibt damit den Foot-Teil seiner
   Registry für diese `clientId` (verhindert Geister-Einträge nach
   Brain-Restart oder Foot-Reconnect).

API zur Konsumation:

- `list(scopeFilter)` — Filter nach Tenant/Project/Session/Process/Owner.
- `find(executionId)`.
- `route(executionId, op)` — interner Helper, der Owner heraussucht
  und die richtige Tool-Invocation auslöst (Brain-lokal oder
  `CLIENT_TOOL_INVOKE` an den richtigen Foot-Client).

### 4.3 Tools (LLM-facing, Brain-Seite)

Neue Brain-Tools, die intern über `route(...)` an den Owner delegieren:

- `exec_list(scope?)` — Registry-Sicht, nicht nur Brain-Jobs.
- `exec_stat(executionId)` — `status, startedAt, lastOutputAt, endedAt,
  exitCode, runtimeSec, logSize, logMtime`. Wird vom Owner geliefert.
- `exec_tail(executionId, n=10, stream=stdout|stderr|merged)` —
  letzte N Zeilen direkt, ohne File-Transfer.
- `exec_kill(executionId)` — bestehende `ExecKillTool`/`ClientExecKillTool`
  bekommen einen Wrapper, der über Registry routet. Die alten
  jobId-basierten Tools bleiben als Direktpfad.

Owner-Seite muss dafür drei interne Methoden anbieten (auf beiden
Seiten gleich benannt):

- `stat(jobId) -> ExecStat`
- `tail(jobId, n, stream) -> List<String>`
- `kill(jobId)` — existiert schon

Auf Foot-Seite zusätzlich als ClientTool veröffentlicht
(`client_exec_stat`, `client_exec_tail`), damit `route(...)` sie über
`CLIENT_TOOL_INVOKE` ansprechen kann.

### 4.4 Heartbeat / `lastOutputAt`

- `ExecJob`/`ClientExecJob` bekommen `volatile long lastOutputAt`.
- Beim Lesen von stdout/stderr in den Reader-Threads: Timestamp
  aktualisieren (atomar, kein Lock).
- Foot sendet `EXEC_EVENT.tick` gedrosselt (z.B. min. 5 s Abstand pro
  Job, nur wenn `lastOutputAt` sich geändert hat). Ziel: Brain-Sicht
  ist „eventually consistent", aber ohne Frame-Spam.
- Brain-eigene Jobs aktualisieren die Registry direkt im Reader-Thread.

### 4.5 Foot-Scope

- `ClientExecutorService.start(...)` erhält Bind-Kontext aus dem
  aktiven Session-State (`SessionService` kennt `tenantId/projectId/
  sessionId`). Bei Spawn ohne aktiven Bind: Job läuft, aber `owner=FOOT`
  ohne Scope (für CLI-Direktnutzung außerhalb einer Session).
- Limit 32 Jobs bleibt **total**, nicht pro-Project (Foot ist
  Single-User-Client, anders als Brain).

### 4.6 Web-UI / spätere Log-Truncate-Stream

- Web-UI bekommt initial nur `exec_list` als REST-Snapshot (keine
  Live-Updates v1, konsistent mit `specification/public/web-ui.md` § 3 — Live
  nur im Chat-Editor).
- Truncating Log-Stream auf Owner-Seite ist eine reine Owner-Änderung;
  `tail`-Tool-Surface bleibt unverändert. Nicht Teil dieses Plans.

## 5. Implementierungsreihenfolge

1. **`lastOutputAt` in `ExecJob` + `ClientExecJob`** ergänzen + Reader-
   Threads patchen. Lokal, billig, sofort nützlich für `stat`. Tests:
   `ExecManagerTest` / neue `ClientExecutorServiceTest`-Cases die
   prüfen dass `lastOutputAt` nach Output-Bursts wandert.
2. **`stat(jobId)` + `tail(jobId, n, stream)`** auf beiden Seiten als
   Service-Methoden, dazu Brain-Tools `ExecStatTool`/`ExecTailTool` und
   ClientTools `ClientExecStatTool`/`ClientExecTailTool`.
   Tests: pures-Logik, Stream-Buffer-Tail-Verhalten, Empty-Job.
3. **`ExecutionRegistryService` (Brain)** + Hook in `ExecManager.start/
   updateStatus`. Erstmal nur Brain-Jobs sichtbar.
   Tests: Registry-Konsistenz bei Start/End/Kill.
4. **Foot-Scope nachziehen** — `ClientExecutorService.start(...)` nimmt
   Bind-Kontext, `ClientExecJob` trägt `tenantId/projectId/sessionId`.
   Tests: Spawn ohne Bind funktioniert (CLI-Use), Spawn mit Bind hängt
   Scope an.
5. **Frame `EXEC_EVENT` (Foot→Brain) + `EXEC_LIST_SNAPSHOT` beim
   Connect.** Foot sendet bei Spawn/Tick/End. Brain-Handler ruft
   `registry.applyEvent(...)`. Reconciliation beim Reconnect.
   Tests: Reconnect-Reconciliation, Geister-Eintrag-Cleanup.
6. **`exec_list` + `route(...)` für `kill/stat/tail`** als
   Registry-Tools. Wrapper-Tools nutzen `route(...)`. Bestehende
   jobId-basierten Direktwerkzeuge bleiben.
   Tests: Routing pro Owner-Variante, Foot-not-connected-Pfad.

Schritte 1–3 sind unabhängig vom Foot-Scope-Umbau und können sofort.
Schritt 4 ist isolierbar. 5 + 6 hängen aneinander und schließen den
Cross-Side-Loop.

## 6. Bewusst NICHT in v1

- Persistenz der Registry in Mongo. Lebt mit Brain-Pod; Reconciliation
  beim Reconnect reicht.
- Log-Suche / RAG über Logs.
- Live-Tail-Stream als WS-Subscription. v1: Pull via `exec_tail`.
- Log-Truncate-/Rotation-Mechanik im Owner-Stream — separater Plan.
- Multi-Pod-Aware Registry (mehrere Brain-Pods sehen sich gegenseitig).
  Hängt am noch offenen „Stale-Pod-Takeover"-Thema aus
  `instructions/tools.md`.
- Eigene UI für Execution-Browsing — kommt mit dem späteren
  `tools.html`-Editor oder als eigener `executions.html`, je nachdem
  was sich anbietet.
