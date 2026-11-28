# Vancetope — WorkTarget & Generic File/Exec Tool-Layer

> Ein **WorkTarget** beschreibt pro `ThinkProcess`, gegen welchen
> Backend die generischen `file_*` und `exec_*` Tools dispatchen:
> die User-lokale Maschine via session-gebundene Foot CLI (**CLIENT**),
> ein RootDir auf dem Runner des Projekts (**RUNNER**) oder eine benannte
> `profile=daemon`-Foot im selben Projekt (**DAEMON**). Die Tools
> selbst sind dünne Wrapper — sie kennen weder Filesystem-Pfade noch
> die Sandbox-Logik; sie rufen `ContextToolsApi.invoke(...)` auf dem
> per Target gewählten Backend-Tool auf.
>
> Effekt für Engines: ein einheitlicher Tool-Manifest-Eintrag pro
> Operation (`file_read`, `exec_run`, …), egal wo der Worker landet.
> Frankie nutzt das produktiv; andere Engines können den Layer
> on-demand übernehmen.
>
> Siehe auch: [frankie-engine](frankie-engine.md) | [prompts-and-manuals](prompts-and-manuals.md)

---

## 1. Rolle und Einordnung

Vancetope hat drei parallele Storage/Exec-Surfaces:

| Surface | Wo | Tool-Prefix | Lifetime |
|---|---|---|---|
| User-Local Files | Foot-Host | `client_file_*` / `client_exec_*` | persistent (User owns) |
| RootDir auf dem Runner | Runner des Projekts (eigener Prozess) | `runner_file_*` / `runner_exec_*` | Projekt-Lebensdauer, Arbeitsfläche |
| Persistente Documents | MongoDB | `doc_*` | persistent, indexiert |

Das Brain selbst hat keinen Workspace: Dateien und Kommandos auf der Serverseite
laufen immer auf einem Runner (`readme/runner.md`).

Engines (insbesondere Frankie + `coding`-Recipe) wollen die ersten
zwei **nahtlos** nutzen — abhängig davon ob ein Foot-Client connected
ist oder nicht. Direktes Hardcoding eines Sets bricht beim
Profile-Switch und überfrachtet das LLM-Manifest mit zwei
quasi-identischen Operationen pro Datei-Action.

**Lösung**: ein per-Process **WorkTarget** + 13 generische Tool-Wrapper
(`file_*` × 9, `exec_*` × 4). Wrapper sind LLM-sichtbar, Backends
deferred. Beim Wrapper-Call entscheidet der `WorkTargetDispatcher`
welches Backend tatsächlich ausgeführt wird.

`file_delete` ist der jüngste Zugang und zeigt, warum die Wrapper-Ebene
keine Kosmetik ist: seine beiden Backends (`runner_file_delete`,
`client_file_delete`) sind **deferred**, stehen also in keinem
Turn-Manifest. Auffindbar wären sie nur, wenn das Modell von sich aus
`how_do_i` oder `tool_list` bemüht — bei einer geradlinigen Aufgabe tut
es das nicht. Ohne Wrapper wäre Löschen implementiert und in der Praxis
trotzdem unerreichbar. Auf der
CLIENT-Seite hängt daran zusätzlich ein eigenes Sandbox-Gate — eine
Lese-Freigabe erlaubt kein Löschen, siehe
`specification/public/foot-sandbox.md` §3.1.

## 2. Datenmodell

```java
// vance-shared/.../worktarget/
record WorkTarget(WorkTargetKind kind, @Nullable String targetName)
enum WorkTargetKind { CLIENT, DAEMON, RUNNER, NONE }
```

`targetName` ist ein **kind-abhängiger Qualifier** in einem einzigen
Feld (früher zwei getrennte Felder `dirName`/`daemonName`):

| Feld | Bedeutung |
|---|---|
| `kind = CLIENT` | dispatch nach `client_*` über den session-gebundenen Client. `targetName` wird ignoriert — der Client operiert gegen sein eigenes Workdir (Foot: `--workdir`; Desktop-App: per-Account-Workdir). CLIENT kann durch die Foot-CLI **oder** die Facelift-Desktop-App erfüllt werden ([desktop-agent-tools](desktop-agent-tools.md) §4.1) — gleiche `client_*`-Namen, gleiche session-gebundene WS. |
| `kind = DAEMON` | dispatch nach `client_*`, aber **nicht** über die Session — sondern über die benannte `profile=daemon`-Foot, die `targetName` adressiert. Routing via `DaemonRegistry` (`(tenantId, projectId, targetName)`). `targetName` ist **Pflicht** (Record-Konstruktor wirft sonst). Offline-Daemon → `ToolException` mit klarer Botschaft. |

| `kind = RUNNER` | dispatch nach `runner_*` — der **Runner** des Projekts (oder des Mandanten, oder der zentrale Fallback-Runner `vance.runner.fallback.*`), ein eigener Prozess mit eigenen RootDirs (runner). `targetName` wählt die RootDir auf dem Runner; `null` → Temp-RootDir des Prozesses dort (Label `proc-<processId>`, beim ersten Gebrauch angelegt, danach wiedergefunden). **Unabhängig von CLIENT:** beide können gleichzeitig existieren, der Agent wählt per `work_target_set`. Ohne eingetragenen Runner → `ToolException` („No runner is registered …“). |

**Daemon-Routing-Detail:** Eine `profile=daemon`-Foot registriert ihr
Manifest unter genau den `client_*`-Namen (`client_file_read`,
`client_exec_run`, …) — dieselben Backend-Namen, die der Dispatcher
für CLIENT kennt. DAEMON schickt den `client_*`-Namen also unverändert
als Wire-Tool-Namen an die Daemon-WS; nur die WS-Auflösung und die
Pending-Registry (`DaemonRegistry`, Correlation-Prefix `dt-`)
unterscheiden sich vom session-gebundenen CLIENT-Pfad (`ct-`). Beide
Pfade teilen sich den `DaemonToolInvoker`-Seam bzw. das identische
`CLIENT_TOOL_INVOKE`/`CLIENT_TOOL_RESULT`-Protokoll. Daemon-
Registrierung + Routing siehe `planning/archive/foot-daemon-tools.md`.

**System-Projekte (`_user_<login>`, `_tenant>`):** kein Sonderpfad. Recipes auf
ihnen setzen typischerweise **keinen** `targetName`; die Calls landen dann im
Temp-RootDir des Prozesses auf dem Runner, das beim Process-Close verschwindet.

**Persistierung:** als Map unter
`ThinkProcessDocument.engineParams["workTarget"]`. Standard
Recipe-Param-Copy beim Spawn trägt den Default rein, `work_target_set`
schreibt zur Laufzeit. Keine eigene Mongo-Collection — schema-free,
ein Eintrag pro Process.

```yaml
# engineParams nach Spawn
workTarget:
  kind: RUNNER          # CLIENT | RUNNER | DAEMON
  targetName: src       # RUNNER: RootDir-Name (optional) · DAEMON: Daemon-Name (Pflicht) · CLIENT: ignoriert
```

## 3. Inheritance beim Spawn

Sub-Worker erben den `workTarget` ihres Spawn-Parents
(Unix-cwd-Stil — Snapshot beim Spawn, danach process-lokal). Damit
sehen alle Worker einer Session **automatisch** denselben Backend
ohne dass Recipes oder Caller das jedes Mal explizit setzen müssen.

Inheritance-Pipeline beim `process_spawn` (höchste → niedrigste Priorität):

1. **Caller-Param**: `process_spawn(workTarget: {kind:RUNNER, targetName:"foo"})` — explizite Override.
2. **Recipe-Default**: `params.workTarget` aus dem Recipe (z.B. `coding.yaml` Foot-Profile → CLIENT).
3. **Parent-Inheritance**: vom spawnenden Process kopieren wenn nichts der Punkte 1-2 zog.
4. **Engine-Default-Resolution**: `WorkTargetService.defaultFor(process)` — siehe §4.

Implementiert in `WorkTargetService.resolveSpawnParams(recipeParams, parentProcessId)`
und vom `SpawnActionExecutor` vor jedem `ThinkProcessService.create`-Call
aufgerufen. Caller-Override und Recipe-Default landen in `recipeParams`
(höchste Prio); fehlt dort der `workTarget`, schaut der Service auf
das Parent und kopiert dessen Eintrag in die fresh-engineParams.

**Wichtig — Copy, kein Live-Link:** der Kind-Process kriegt eine
**Kopie** der Parent-Map. Wenn der Kind später `work_target_set`
ruft, ändert das nur sein eigenes `engineParams.workTarget` —
Parent und Geschwister bleiben unberührt. Damit ist ein sicherer
Sandbox-Switch in einem einzelnen Worker möglich ohne andere
Worker zu sabotieren.

## 4. Default-Resolution

Wenn nach §3 immer noch kein expliziter `workTarget` auf `engineParams`
steht, resolved `WorkTargetService.defaultFor(process)`:

```
if (Foot gebunden)          return WorkTarget(CLIENT, null);
else if (Runner vorhanden)  return WorkTarget(RUNNER, null);   // Process-Temp-RootDir
else                        return WorkTarget(NONE, null);
```

Heißt: Foot-Connected → CLIENT (default Coding-UX), sonst der **Runner** des
Projekts (eigener, dann zentraler Fallback-Runner), sonst `NONE`: `file_*` /
`exec_*` lehnen dann mit Anleitung ab („connect a foot client … or select a
daemon“).

**Recipe-Defaults** überschreiben die Auto-Resolution. Beispiel
`coding.yaml`:

```yaml
params:
  workTarget:
    kind: RUNNER            # Default für web / API-Profile
profiles:
  foot:
    params:
      workTarget:
        kind: CLIENT        # Foot-Profile schaltet auf User-Local
```

## 4. Dispatch-Logik

`WorkTargetDispatcher` ist ein Spring-`@Service`. Per Wrapper-Call:

1. Process auflösen, `WorkTarget` lesen (oder defaulten).
2. Bei `CLIENT`: Foot-Connectivity prüfen. Falls disconnected →
   `ToolException` mit klarer Botschaft ("call `work_target_set` or
   reconnect"). Params bereinigen (Foot-Tools kennen `dirName` nicht).
3. Bei `DAEMON`: `dirName` aus Params strippen (Foot-Client-Tools
   kennen es nicht), `DaemonKey` aus `(process.tenantId,
   process.projectId, targetName)` bauen und den `client_*`-Backend-
   Namen über `DaemonToolInvoker.invoke(key, clientName, params,
   timeout)` an die Daemon-WS schicken. **Early-return** — kein
   `ToolBus`/`ToolDispatcher`-Pfad. Offline/stale Daemon → der Invoker
   wirft eine klare `ToolException`. Timeout via
   `vance.worktarget.daemon-timeout-seconds` (Default 60s).
4. Bei `RUNNER`: Runner-Verfügbarkeit prüfen; wenn der Caller `dirName` nicht
   selbst gesetzt hat und der Target einen `targetName` hat → als
   `dirName`-Param injizieren (das WorkTarget-Feld ist generisch, der
   Tool-Param-Name bleibt `dirName`). Sonst weiterreichen — `RunnerWork.rootDir`
   fällt dann auf das Process-Temp-RootDir auf dem Runner zurück.
5. Backend-Aufruf (CLIENT / RUNNER):
   - Mit `ToolBus` (3-arg `Tool.invoke`): via `bus.invoke(backendName, params)` —
     respektiert Engine-Allow-Set / primary-defer-Filter.
   - Ohne Bus (2-arg `Tool.invoke`, z.B. Agrajag-Probes): via
     `ToolDispatcher.invoke(backendName, params, ctx)` direkt —
     Backend-Permission-Checks greifen weiterhin.

### 4.1 Param-Kontrakt — drei Schemas, eine Wahrheit

Jeder Wrapper hat **drei** Schemas im Spiel: sein eigenes und je eines pro Backend. Die driften, und der Dispatcher reicht Params unverändert weiter — ein Param, den das aktive Backend nicht liest, verschwand deshalb **lautlos**. Für einen Aufrufer ist „ignoriert" nicht von „hat nichts bewirkt" zu unterscheiden; ein Agent probiert dann eine größere Zahl, dann eine andere, und fängt schließlich an, das Tool zu diagnostizieren. (Konkret am 2026-08-11: `file_read maxChars` war als „RUNNER only" deklariert, das CLIENT-Backend paginiert stattdessen über `startLine`/`maxLines` — was der Wrapper nicht anbot. Ein Frankie-Turn verbrannte 8 Iterationen und vier gespawnte Agrajag-Diagnose-Prozesse daran.)

Drei Regeln daraus:

1. **Der Wrapper-Param muss auf beiden Backends dasselbe bedeuten.** Wo nur ein Backend eine Fähigkeit hatte, wird die andere Seite nachgezogen, nicht der Param als target-spezifisch dokumentiert. Ein Wrapper-Param, der einen Namen erfindet, den kein Backend liest, ist ein Bug.
2. **Der Wrapper deklariert die volle Union.** Ein Param, den beide Backends unterstützen, der Wrapper aber verschweigt, ist eine Fähigkeit, die das LLM nicht erreicht — und der Grund, warum ein Agent `exec_run "grep -n -i -A3 …"` schreibt, statt `file_grep` zu benutzen.
3. **Nicht unterstützte Params werden gemeldet, nicht geschluckt.** `WorkTargetDispatcher.rejectUnknownParams` kennt zwei Fälle: *unbekannt bei allen* (halluzinierter Name) und *deklariert-aber-wirkungslos* (der Wrapper bewirbt ihn, das aktive Backend implementiert ihn nicht) — der zweite ist der gefährlichere, weil der Aufrufer den Namen aus dem Schema gelesen hat. Params, die nur das **Backend** deklariert, bleiben erlaubt (Backends bieten legitim mehr an als der Wrapper bewirbt). **Fail-open**: ist das Backend nicht auflösbar oder deklariert keine Properties, wird nichts abgelehnt. Eine Validierungs-Schicht darf nie der Grund sein, dass ein funktionierender Call zu scheitern beginnt.

`dirName` ist die eine bewusste Ausnahme zu „deklariert heißt es wirkt": RUNNER-only, auf CLIENT/DAEMON still entfernt, in jedem Wrapper als dort ignoriert dokumentiert. Bei den Job-ID-Tools (`exec_status`/`exec_tail`/`exec_kill`) gibt es sie gar nicht — die adressieren einen laufenden Prozess, kein Verzeichnis.

**Geteilte Walk-Defaults.** Tiefenlimit, Default-Zeilencap und der Generated-Content-Filter (`node_modules`, `target`, `dist`, `.git`, …) liegen in `de.mhus.vance.api.tools.FileWalkDefaults` — in `vance-api`, weil das das einzige Modul ist, das **beide** Seiten sehen dürfen (`vance-foot` ist per Design auf `vance-api` beschränkt). Ein `file_grep`, das auf einem Target `node_modules` überspringt und auf dem anderen hineinläuft, wäre der Wrapper, der an seiner einzigen Aufgabe scheitert. Die `limit`-**Obergrenzen** bleiben bewusst pro Tool (grep 1000 Match-Zeilen, find 2000 Datei-Zeilen — verschiedene Einheiten); übereinstimmen müssen sie nur zwischen CLIENT und WORK desselben Tools.

### 4.2 Der Symmetrie-Guard

Konvention hält das nicht: die drei Klassen liegen in zwei Maven-Modulen ohne Abhängigkeit zueinander und werden unabhängig erweitert. Deshalb `WorkTargetToolSymmetryTest` in **`qa/ai-test`** (`@Tag("it")`, kein LLM, kein Container, reine Schema-Reflection) — `qa/` ist das einzige Modul, das `vance-brain` **und** `vance-foot` sieht. Dafür attached `vance-foot` neben dem Boot-Fat-Jar ein `classes`-Artefakt; das Boot-Jar behält Namen und Rolle.

Der Test iteriert über alle 13 Tripel und prüft:

- **Backend-Symmetrie** — `client_x` und `work_x` deklarieren dieselben Params (modulo `dirName`).
- **Wrapper-Treue** — der Wrapper deklariert **genau** die gemeinsame Menge, plus `dirName` dort, wo das RUNNER-Backend eines nimmt. Weniger versteckt eine Fähigkeit, mehr verspricht, was kein Backend liefert.
- **`required`-Gleichheit** — ein Param, der auf einem Target Pflicht und auf dem anderen optional ist, lässt denselben Call je nach Worker-Standort gelingen oder scheitern.

**Ohne Ausnahmeliste.** Wenn ein künftiger Param wirklich nur auf einem Target Sinn hat, ist die ehrliche Kodierung ein eigenes Tool — kein Wrapper, der über die Hälfte seiner Oberfläche lügt.

### 4.3 Vokabular — ein Konzept, ein Parametername

Die Symmetrie-Regeln aus §4.1 sichern, dass ein Tool auf beiden Targets dasselbe versteht. Sie sagen nichts darüber, ob **zwei** Tools dasselbe Konzept gleich nennen — und genau daran hatten die `file_*`- und `doc_*`-Familien Schulden: ein Zeilenfenster hieß in `doc_read_lines` `offset`/`limit` und in `file_read` `startLine`/`maxLines`, ein Pfad-Scope war je nach Listing-Tool `folder`, `parentPath` oder `pathPrefix`, ein Edit `old_string` hier und `oldText` dort. Jede Variante kostet das Modell einen Rateversuch, und ein Fehlversuch ist still: der unbekannte Key fällt weg, das Tool antwortet über etwas anderes.

Kanonisch, für die Familien `doc_*`, `file_*`, `client_file_*`:

| Konzept | Name | ersetzt |
|---|---|---|
| Zeilenfenster (Start + Anzahl) | `startLine`, `maxLines` | `offset`, `limit` (als Zeilenzahl) |
| Zeilenbereich (inklusiv von–bis) | `fromLine`, `toLine` | `from`, `to` (als Zeilennummer) |
| Zeichenbereich (0-basiert, Ende exklusiv) | `fromChar`, `toChar` | `from`, `to` (als Offset) |
| Erste/letzte N Zeilen | `head`, `tail` | — |
| Verzeichnis-Scope | `path` | — |
| Pfad-Prefix-Scope | `pathPrefix` | `folder`, `parentPath` |
| Ziel einer Schreiboperation | `newPath` | `targetPath`, `target` |
| Such-/Ersetztext | `oldText`, `newText`, `replaceAll` | `old_string`, `new_string`, `replace_all` |
| Ergebnis-Obergrenze | `limit` | — |
| Projekt | `projectId` | `project` |
| Dokument-Id | `id` | `documentId` |
| If-Match-Guard (Content-Checksumme) | `contentHash` (Result) / `expectedContentHash` (Parameter) | — |

Nach der Umbenennung bedeutet `limit` **nur noch** „Obergrenze der Ergebnisse" und `maxLines` **nur noch** „Anzahl Zeilen" — vorher war `limit` in `doc_read_lines` das eine und in `doc_find`/`doc_grep`/`file_find` das andere.

**Ein Name pro Konzept heißt auch: ein Name pro Einheit.** `doc_replace_lines` adressiert Zeilen und heißt darum `fromLine`/`toLine`; `doc_get_selection` schneidet mit `substring()` und heißt darum `fromChar`/`toChar`. Beide auf `fromLine`/`toLine` zu vereinheitlichen wäre schlimmer als das ursprüngliche `from`/`to` gewesen: ein Modell, das `fromLine=12` an einen Zeichen-Offset übergibt, bekommt keinen Fehler, sondern den falschen Ausschnitt. Wo die Vereinheitlichung die Einheit verschleiern würde, gewinnt die Einheit.

**Die Enge des Geltungsbereichs ist Teil der Regel, keine Abkürzung.** Außerhalb dieser Familien bedeuten dieselben Wörter etwas anderes und behalten ihre Schreibweise: `from`/`to` sind Zeiträume in den Calendar-/Gantt-/Journal-Tools und Knoten-Ids in `canvas_edge_add`; `folder` ist der App-Ordner in rund 35 Application-Tools (`kanban_*`, `gtd_*`, `issue_*`, …); `targetPath` ist die Ausgabedatei der sieben `image_*`-Tools; `target` ist ein Kantenende in den Graph- und Relations-Tools. Eine globale Umbenennung wäre falsch gewesen.

**Aliase bleiben lesbar, aber undeklariert.** Die alten Schreibweisen werden zur Laufzeit weiter akzeptiert (`KindToolSupport.paramStringAliased` und Geschwister), damit Prompts, Manuals und Calls, die schon unterwegs sind, nicht brechen. Im Schema stehen sie **nicht** — sonst wäre der zweite Name wieder eine Wahlmöglichkeit. Guard: `ToolVocabularyTest` (`vance-brain`, läuft in `mvn install`) prüft die deklarierte Seite gegen die Tabelle und schlägt mit „`offset` → use `startLine`" fehl, wenn eine alte Schreibweise zurückkehrt.

## 5. Tools

### 5.1 Generic Wrappers (primary in Engines die `BaseEngineTools.WORK_TARGET` nutzen)

| Tool | Backend (CLIENT / RUNNER) |
|---|---|
| `file_read` | `client_file_read` / `runner_file_read` |
| `file_write` | `client_file_write` / `runner_file_write` |
| `file_edit` | `client_file_edit` / `runner_file_edit` |
| `file_list` | `client_file_list` / `runner_file_list` |
| `file_find` | `client_file_find` / `runner_file_find` |
| `file_grep` | `client_file_grep` / `runner_file_grep` |
| `file_head_tail` | `client_file_head_tail` / `runner_file_head_tail` |
| `file_count` | `client_file_count` / `runner_file_count` |
| `exec_run` | `client_exec_run` / `runner_exec_run` |
| `exec_status` | `client_exec_status` / `runner_exec_status` |
| `exec_tail` | `client_exec_tail` / `runner_exec_tail` |
| `exec_kill` | `client_exec_kill` / `runner_exec_kill` |

Spring-Bean-Namen sind `workTargetFileRead`, `workTargetExecRun`, … —
explizit gesetzt um Class-Name-Kollisionen mit Brain-side
`tools.exec.ExecRunTool` etc. zu vermeiden.

### 5.2 Meta-Tools (primary=false, via `tool_list` erreichbar)

| Tool | Zweck |
|---|---|
| `work_target_get` | Aktuellen Target + verfügbare Alternativen reporten (Foot-Connected, RootDir-Namen, Namen der online `profile=daemon`-Foots im Projekt). |
| `work_target_set` | Target umschalten. `kind` ∈ {CLIENT, DAEMON, RUNNER, NONE}, optionaler `targetName` (RUNNER: RootDir auf dem Runner; DAEMON: Daemon-Name, Pflicht). Persistent auf `engineParams.workTarget`. |

Nicht primary, weil das Recipe den Target normalerweise stabil setzt
und der LLM ihn nicht inspizieren oder umschalten muss. Bei
außergewöhnlichem Bedarf via `tool_list(prefix='work_target')` erreichbar.

### 5.3 Backend-Tools

Bleiben in der Engine-Allow-Set (sonst kann der Dispatcher sie nicht
aufrufen), aber:

- In Recipes via `allowedToolsDefer` aus dem LLM-Manifest **entfernen**
  damit der LLM nicht zwischen drei Sets der gleichen Operation
  wählen muss. Beispiel `coding.yaml` listet alle 24
  `client_*`/`work_*`-Namen unter `allowedToolsDefer`.
- Tool-Level `primary=true/false` ist orthogonal: Foot-Tools sind
  `primary=true` für Direct-Use in anderen Engines (Arthur, etc.),
  Recipe-Defer überschreibt das pro-Recipe.

### 5.3a Runner-Backends (`runner_*`)

Sechzehn Tools; dreizehn davon Zwillinge eines `work_*`-Tools mit **denselben Parametern und
Ergebnisformen**: `runner_file_read|write|edit|list|find|grep|count|head_tail|delete`,
`runner_exec_run|status|tail|kill`. Der Dispatcher setzt für `RUNNER` den Namen
`work_x` → `runner_x`; fehlt ein Zwilling, sagt die Fehlermeldung, wie man das
Ziel wechselt. Die vier Suchen (`find`, `grep`, `count`, `head_tail`) und
`list` laufen auf demselben Code wie die Datei-Operationen des Runners: `RootDirSearch` in
`vance-exec` (samt `SubPaths`, `FileWalkDefaults`, `GlobMatchers`, `RegexGuard`);
die Runner-Tools übernehmen das Schema ihres `work_*`-Zwillings. Die Tools laufen über `RunnerWork` → `RunnerClient` (verschlüsselter
Umschlag + Runner-Token, `planning/archive/runner.md` §4) und sind `deferred`,
`primary=false`; ob ein Projekt einen Runner hat, ist eine Eigenschaft des
Projekts, nicht des Pods — sie stehen darum nur Projekten mit Runner zur Verfügung
(§5.3b; `work_target_get` meldet `available.runner`).

**Härtung des Runners** (Review 2026-10-28; Betrieb in `readme/runner.md`, Stand in `planning/archive/runner.md` §10d):
Ohne `VANCE_RUNNER_EXEC_WRAPPER` verweigert der Runner `exec.start` (`exec-unsandboxed`), außer der Betreiber setzt
`VANCE_RUNNER_ALLOW_UNSANDBOXED_EXEC=true` (das Image tut es: der Container ist dann die Grenze). Clone-Quellen sind
http(s) (`VANCE_RUNNER_ALLOW_LOCAL_REPOS=true` nur für Entwicklung), `git` läuft mit festen `-c`-Werten (kein Hook,
kein fsmonitor, kein Credential-Helper, Protokolle nur http/https) und `file.write|edit|delete` lassen `.git/` in Ruhe.
`pythonPath` muss ein Systeminterpreter sein. Ein auf eine RootDir gepinntes Token sieht über `exec.*` nur die Jobs
dieser RootDir (Job-Label `rootDir`). Projekt- und Tenant-IDs im `RootDirStore` sind genau ein Pfadsegment.
Die RootDir-Typen auf dem Runner: `temp`, `ephemeral`, `git`, `node`, `python`. Dafür gibt es drei
Tools ohne generischen Zwilling — `runner_root_list`, `runner_root_create`, `runner_root_delete`; die
Credentials eines Git-Checkouts wählt der Brain selbst (`GitCredentialResolver`): der Host der `repoUrl` (und
bei mehreren Konten der User in der URL, `https://user@host/…`) wählt den Eintrag `credential.git.<user>@<host>`
(`GitCredentialKey`, gilt für Speichern und Laden); gibt es keinen, ist das Repository öffentlich, `public: true`
erzwingt das. Das Modell nennt kein Credential. Der Runner bekommt nur den Token für diesen einen Clone, nur über
https. `repoUrl` ist http(s) und besteht die `SsrfGuard`-Prüfung. Gilt auch für `git_checkout` und Damogran. Skripte in einer venv laufen über `exec_run`, nicht über `python_run`.
`ExecOperations` auf dem Runner antworten im Format von `runner_exec_status`
(Inline-Ausgabe 20/80-gekürzt, ohne die runner-lokalen Log-Pfade). Der Brain
fragt laufende Jobs ab, es gibt kein Push und noch keinen `EXEC_FINISHED`.
`BaseEngineTools.WORK_TARGET` enthält die `runner_*`-Namen im Allow-Set.

### 5.3b Runner und das Tool-Inventar

Ob ein Projekt einen Runner hat, ist eine Eigenschaft des Projekts, nicht des Pods. Das Inventar
folgt dem: die `runner_*`-Tools verlangen die Capability `runner` ({@code ToolCapabilities.RUNNER}) und
stehen nur Projekten mit Runner zur Verfügung; ohne Runner existieren sie für das Projekt nicht („Unknown
tool"). `ProjectCapabilities` bildet aus Pod-Fähigkeiten und dem, was der Runner in `info` meldet, die
Fähigkeiten des Projekts. Dasselbe Prinzip trägt die Audio-Tools (`audio_*`): Hat der Pod kein ffmpeg,
bringt sie der Runner mit ffmpeg — und nur dort. Details: `planning/archive/runner.md` §10c.

### 5.4 Exec-Output: Truncation und Paging

`exec_run` / `exec_status` streamen den vollen `stdout`/`stderr` eines
Jobs in zwei Dateien auf Disk; die Pfade kommen als `stdoutPath` /
`stderrPath` im Tool-Result. Inline mitgeschickt wird nur ein Fenster
mit `inlineOutputCharCap` (Default **8.000** chars,
`vance.exec.inlineOutputCharCap`).

Liegt einer der beiden Streams über dem Cap, schneidet der Renderer
**HEAD_TAIL**: ~20 % Anfang + Sentinel + ~80 % Ende. Format des
Sentinels:

```
<head><newline>…[truncated, N chars omitted]<newline><tail>
```

Begründung: Shell-Output ist tail-heavy — Exit-Status, Stack-Traces,
Compile-Fehler stehen am Ende. Reines HEAD würde dem LLM nur die
harmlosen Startup-Zeilen zeigen und einen zweiten Tool-Call zum
`tail`-en erzwingen.

Zusätzlich gesetzt im Render:

- `truncated: true` wenn mindestens ein Stream gekürzt wurde.
- `hint`: Anweisung an den LLM, für gezieltes Paging weitere
  `exec_run`-Aufrufe mit bounded Commands gegen `stdoutPath`/
  `stderrPath` zu nutzen (`head -N`, `tail -N`, `sed -n 'A,Bp'`,
  `grep -m N`).

Andere Tools im WorkTarget-Layer (z.B. `file_read`, `file_grep`) haben
**eigene** Paging-Parameter und nutzen diese Truncation nicht — sie
gehört konzeptionell zu `exec_*`, weil dort Output dynamisch in
unbekannter Länge anfällt.

### 5.5 Client-Plattform im Prompt (`## Environment`)

Beim `CLIENT`-Target läuft `exec_run`/`file_*` auf der **User-lokalen
Maschine** — deren OS/Shell kennt der Server nur, wenn der Client sie
meldet. Foot legt dazu beim Handshake ein `ClientContext`
(`os`/`arch`/`shell`/`cwd`/`sandboxEnabled`) auf den Header
`X-Vancetope-Client-Context` (siehe [websocket-protokoll](websocket-protokoll.md)
§2); der Server parkt es im `ConnectionContext`.

Für Turns mit gebundener Client-Verbindung injizieren die Engines daraus
einen **dynamischen** `## Environment`-System-Block (`PromptEnvironmentBlock`,
angehängt neben dem Datums-Block über `PromptDateContextResolver`). Der Block
nennt OS, Working-Directory, den tatsächlichen Exec-Shell (`/bin/sh` vs.
`cmd.exe`) und den Sandbox-Zustand — damit das LLM Kommandos im richtigen
Dialekt erzeugt (Windows-`cmd.exe` statt bash), statt POSIX zu unterstellen
und auf einem Windows-Foot ins Leere zu laufen. Der Lookup ist
`process → sessionId → ClientToolRegistry.entry → ConnectionContext`; er
ist **no-op** ohne gebundenen Client (headless / web) oder ohne gesendetes
`ClientContext`. Ephemer, nicht persistiert — der Block existiert nur solange
die Verbindung steht.

### 5.6 If-Match: `contentHash` / `expectedContentHash`

Bis 2026-09 matchte `file_edit` blind auf dem aktuellen Dateiinhalt: hatte
irgendwer (User im Editor, zweiter Process, Skill) zwischen `file_read` und
`file_edit` geändert, wurde das Snippet still in veraltetem Kontext ersetzt —
kein Fehler, kein Hinweis, nur ein kaputteres File („silent stale edit“). Der
If-Match-Guard schließt genau diese Lücke, mit demselben Muster, das der
[documents-channel](documents-channel.md) mit ETag/`If-Match` fährt — nur auf
File-Ebene und ohne Session-Status.

**Protokoll:** `file_read` liefert in jedem Result `contentHash` — SHA-256
(64 Hex-Zeichen) über die **komplette Datei** in UTF-8, unabhängig davon,
welches Fenster (`startLine`/`maxLines`) oder welcher `maxChars`-Cap bedient
wurde. `file_edit` und `file_write` nehmen optional `expectedContentHash`
entgegen: fehlt der Param, gilt das alte Verhalten unverändert; stimmt er
mit dem aktuellen Datei-Hash nicht überein, wird die Änderung **verweigert**
mit der Anweisung, die Datei neu zu lesen. Der Hash identifiziert den
Datei-Zustand, nicht die servierte Sicht — jede Änderung irgendwo in der
Datei invalidiert (konservativ, aber korrekt). Erfolgreiche Edits und Writes
liefern selbst den neuen `contentHash` zurück, sodass aufeinanderfolgende
Änderungen ohne Re-Read ketten können.

**Details:**

- Symmetrisch auf beiden Targets: Wrapper `file_edit`/`file_write` und beide
  Backends deklarieren denselben Param (Guard: `WorkTargetToolSymmetryTest` in
  `qa/`; Vokabular-Guard: `ToolVocabularyTest`). Der Dispatcher lehnt
  undeclared Params ab — der Guard ist nie auf einer Seite lautlos inert.
- Check-Ordnung im Edit: Hash **vor** dem Snippet-Match. Ein stale File macht
  das oldText meist auch unfundbar — dann soll das Modell „read again“ als
  Rat bekommen, nicht „expand your snippet context“.
- `file_write` mit `expectedContentHash` auf einer verschwundenen Datei:
  Verweigerung („no longer exists“), kein stilles Resurrect. Ohne Guard bleibt
  Write unverändert der bewusste Full-Overwrite.
- Blanker `expectedContentHash` (Leerstring) wird abgelehnt statt ignoriert — ein
  leerer Wert signalisiert einen verwirrten Caller, kein fehlendes Guard-Wollen.
- Implementierung: `ContentHashes` in `vance-toolpack` (`core`), von foot und
  brain geteilt. Foot-Reads hashen windowed per Streaming (8-KB-Buffer),
  unwindowed aus dem bereits gelesenen Content; Runner-Seite hasht in der Datei-Operation selbst
  (Confinement greift dort) und streamt likewise.
  `vance-shared` bleibt bewusst ohne toolpack-Dependency — dort gibt es kein
  Hashing, die Tools hashen selbst.
- Der Hash kostet pro Read einen zusätzlichen Stream-Durchlauf der Datei —
  bewusst in Kauf genommen: der Edit liest die Datei sowieso ganz, und
  Korrektheits-Gewinn schlägt I/O.
- Kein Session-Status, kein Registry: der Hash lebt ausschließlich im
  Tool-Result und im nächsten Tool-Call. Foot-Reconnects, Compaction,
  Cross-Pod — alles egal; ein überalterter Hash failt einfach sauber.

### 5.7 Doc-Seite: If-Match-Zwilling und Scan-Budget

Die `doc_*`-Familie (Storage-Surface, §7) fährt **dasselbe If-Match-Protokoll**
seit 2026-09-16 — dort mit höherem Realitätsgehalt, weil Dokumente genau der Ort
paralleler Edits sind (Cortex-Tab des Users + Agent im selben Doc):

- `doc_read` und `doc_read_lines` liefern in jedem Result `contentHash` (SHA-256
  über den **vollen** Body, nie über das getruncatete Fenster),
- `doc_edit`, `doc_append`, `doc_replace_lines`, `doc_write` nehmen optionales
  `expectedContentHash`: fehlt der Param → altes Verhalten; Mismatch → Verweigerung
  mit „read again“-Rat; Blank-String → Fehler; `doc_write` mit Hash auf verschwundenem
  Pfad → Verweigerung (kein stilles Resurrect); Hash-Check **vor** jedem Content-Match
  (Snippet/Zeilenanker), damit ein stale Read den „read again“-Rat produziert statt
  eines Content-Mismatch-Hinweises,
- erfolgreiche Writes liefern den neuen `contentHash` zurück (chainable),
- Implementierung: Guard zentral in `KindToolSupport` (`enforceContentHashMatch`,
  `checkContentHash`), Hash über `ContentHashes` (vance-toolpack, von file_* geteilt).

**Scan-Budget (Klasse-3-Kosten).** Multi-Doc-Scans (`doc_grep_path`, `doc_count` im
Präfix-Modus) kosten O(Anzahl Docs) Storage-Fetches — der Match-Limit begrenzt einen
Miss-Scan nicht. `DocScanBudget` (vance-brain, `tools.kinds`) begrenzt:

- `maxScannedDocs` — Param, Default 500, Hard-Cap 2000; Stop → `truncated: true` +
  `warning` („… narrow the pathPrefix“). Statt `maxDepth`: Dokumentenpfade sind ein
  flacher virtueller Baum, ein Top-Folder kann 10.000 Docs halten.
- Per-Doc-Cap 2 MB (wie `file_grep`/`MAX_FILE_BYTES`) — geprüft am `size`-Metadatum,
  Oversize-Docs werden **nie gelesen**, nur als `skippedOversized` gezählt.
- Total-Bytes-Budget 50 MB als zweite Ablaufbedingung.
- Deterministische Reihenfolge (Pfad-Sortierung), damit Early-Stops fair sind.
- `'*'` (ganzer Projekt-Scan) schließt Mounts aus (`_ext/`): ein Mounted-Read kann ein
  externer Fetch sein — anderes Kostenprofil. Explizites `_ext/…`-Präfix scannt
  bewusst. Age-verschlüsselte Docs sind generell außen vor (Ciphertext).

Dazu Parität mit der file-Familie: `doc_head_tail` (head/tail-Zeilen, 1-basiert,
mit `lineNumber`-Rows), `doc_count` (ein Doc oder Präfix-Scan, optionales Regex-
Matching à la `file_count`), `doc_find` mit `pathGlob` (relativ zum `pathPrefix`,
`GlobMatchers`), `minSizeBytes`/`maxSizeBytes`, `createdAfter`/`createdBefore`
(Doc-Reihen tragen kein updatedAt — createdAt ist das ehrliche Äquivalent) und
`sortBy` (`path`/`size`/`created`). Planung + Kostenabschätzung:
`planning/archive/doc-file-tool-parity.md`.

## 6. Engine-Integration

```java
public class FrankieEngine implements ThinkEngine {
    private static final Set<String> ENGINE_DEFAULT_TOOLS;
    static {
        Set<String> base = new LinkedHashSet<>();
        base.add("tool_list"); /* … */
        base.addAll(BaseEngineTools.WORK_TARGET);
        ENGINE_DEFAULT_TOOLS = unmodifiableSet(base);
    }

    @Override
    public Set<String> allowedTools() {
        return ENGINE_DEFAULT_TOOLS;
    }
}
```

`BaseEngineTools.WORK_TARGET` (in `tools.worktarget`) enthält die 12
Wrapper + 2 Meta-Tools + alle 24 Backend-Namen. Eine Engine die den
Layer übernimmt nimmt das Set in ihre `allowedTools()` und ist fertig.
Recipes müssen die Backends per `allowedToolsDefer` aus dem Manifest
nehmen — sonst sieht der LLM Duplikate.

## 7. Was NICHT zum WorkTarget-Layer gehört

- **Document-Operations (`doc_*`)** — ander Storage-Surface mit anderer
  Semantik (persistent, indexed, ranked). Document-Tools sind separat,
  kein Dispatch über WorkTarget.
- **Skill-Tools** — Skills haben eigene Aktivierungs-Mechanik via
  `SkillResolver`. WorkTarget greift hier nicht.
- **Process-Control-Tools** (`process_stop` etc.) — global, kein
  File/Exec-Surface.

## 8. Confinement & Exec-Isolation (Runner)

Die Runner-Backends laufen **headless** auf dem Runner — es gibt keine Rückfrage
wie bei der Foot-Sandbox. Die Regel ist hart: **alles außerhalb des RootDirs ist
verboten.** Details und Betrieb: `readme/runner.md`, Spec `planning/archive/runner.md`.

- **Dateien — Pfad-Confinement.** Jeder relative Pfad wird vom Runner über
  `RootPaths` aufgelöst und auf Containment geprüft: syntaktisches `..`-Kollabieren
  und Symlink-Escape (Real-Path-Vergleich). Verstoß → Fehler `rootdir`, kein Prompt.
  `.git` ist für die Datei-Operationen tabu (`git-internals`) — Git läuft über das
  `git`-Programm selbst.
- **Exec — Isolation.** Ein Kommando läuft mit versiegelter Umgebung (`ExecEnvPolicy`)
  und eigenem `HOME` pro Projekt. Ohne `VANCE_RUNNER_EXEC_WRAPPER` verweigert der Runner
  `exec.start` (`exec-unsandboxed`), außer der Betreiber setzt
  `VANCE_RUNNER_ALLOW_UNSANDBOXED_EXEC=true` (der Runner-Pod ist dann selbst die Grenze).
  Der Wrapper ist ein Argv-Template (bwrap-Default im Image) mit `{workdir}`, `{home}`
  und `{cmd}`.
- **Mandanten.** Ein Runner pro Mandant kennt nur dessen Schlüssel. Der zentrale
  Fallback-Runner einer Ein-Pod-Installation (`VANCE_RUNNER_TENANT=*`) vertraut dem
  Systemschlüssel; die Daten bleiben pro `tenant/project` getrennt, Prozesse teilen
  sich ohne Wrapper den Runner-Benutzer — für Single-Tenant-Betrieb gedacht.
- **Plattenlast.** Ab dem harten Limit verweigert der Runner Schreiben und Kommandos,
  Lesen und Kill bleiben möglich.
- **Hilfsprogramme im Brain** (npm für Script-Bibliotheken, ffmpeg/Whisper/yt-dlp,
  LaTeX, Rserve) starten über den versiegelten `ProcessLauncher` des Brains
  (`vance.exec.isolation.process-wrapper`). Auf einem geteilten Mehr-Mandanten-Pod
  (`vance.exec.isolation.strict=true`) brechen Selbsttests (Prozess-Wrapper,
  Script-Sandbox) den Start ab, und Werkzeuge mit `ToolCapabilities.LOCAL_EXEC`
  (R-Daemon, lokales LaTeX, stdio-MCP-Server) fehlen im Inventar.

## 9. Bezug

- `vance-shared/.../worktarget/` — Record + Enum
- `vance-shared/.../runner/` — `RunnerBindingService` (Projekt → Mandant → Konfiguration), `RunnerClient`
- `vance-brain/.../tools/worktarget/` — Service, Dispatcher, Tools, BaseEngineTools
- `vance-brain/.../tools/runner/` — `runner_*`-Backends, `RunnerWork`, `RunnerJobs`
- `vance-brain/.../daemon/DaemonToolInvoker` — gemeinsamer Daemon-Invoke-Seam (von `WorkTargetDispatcher` DAEMON-Pfad + `FootDaemonToolFactory` genutzt)
- `vance-brain/.../daemon/DaemonRegistry` — project-scoped Registry der `profile=daemon`-Foots (Lookup, Pending-Lifecycle `dt-`)
- `vance-foot/.../tools/file/` — Foot-side Backends (`client_file_*`)
- `vance-runner`, `vance-exec` — Runner-Prozess und die geteilte Mechanik (RootDirs, Exec-Jobs, Suche)
- `specification/public/frankie-engine.md` — Engine die das Layer produktiv nutzt
