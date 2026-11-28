# Workspace raus — der Runner ist der neue Workspace

Plan-Kopie: Entscheidungen und Phasen. Umsetzung schrittweise, je Phase `./wb build`.

## Entscheidungen

- Der brain-lokale Workspace (WORK-Target, `WorkspaceService`, `ExecManager` auf Workspace-Dirs) wird ersatzlos entfernt. Kein Legacy, keine Migration.
- Serverseitige Datei-/Exec-Arbeit läuft nur noch über den Runner (RUNNER-Target).
- Single-Pod: zentrale Fallback-Runner-Konfiguration (`vance.runner.fallback.{id,url,recipient}`), ein Runner für alle Mandanten. Auflösung: Projekt → Tenant → Config.
- Vertrauen: Tokens für den Fallback-Runner signiert der Systemschlüssel (JWT_SIGNING des `_vance`-Tenants). Der Runner läuft im Shared-Modus (`VANCE_RUNNER_TENANT=*`), prüft nur Signatur/Audience/Ablauf/Replay und trennt die Daten weiter pro `tenant/project`. Hebt O-R1 für diesen Modus auf.
- Funktionen ohne Runner-Zwilling: Kern portieren (Cortex-Python, Web-UI-Dateibrowser, MCP-Projekt-Katalog), Rest löschen — vorher einmal mit dem User bestätigen.
- Bleibt im Brain: ScratchArea-Mechanik (ffmpeg, Whisper, yt-dlp, Audio-Tools) und GraalJS. `vance-exec` bleibt.
- Folge, akzeptiert: mit Fallback hängen delete/rename jedes Projekts an der Erreichbarkeit des Runners (`RunnerProjectDataHandler`).

## Entscheidungen aus Phase 3

- Magrathea `shell_task` bleibt, läuft nur noch über den Runner (der Workspace-Zweig im `ShellTaskExecutor` fällt weg).
- Exec-Control: `ExecutionRouter`/Registry bleiben mit den Besitzern Foot und Runner, `Brain` fällt weg. `work_exec_list` → `exec_list`, `work_exec_stat` → `exec_stat` (über den Router). `work_exec_check` (Watchdog) verschwindet mit dem Workspace; bei Bedarf später auf `exec.status`/`exec.kill` des Runners.
- Damogran (Variante B, nach Analyse statt C): auf den Runner portieren. Die Tasks exec/js/python/llm und der State-Store schreiben direkt über `WorkspaceService`; C hätte nichts Lauffähiges übrig gelassen. Vorgehen: `RunnerComposeRunner` (ersetzt `WorkspaceComposeRunner`, Target `WORK` → `RUNNER`), `RunnerFileIo` (Body-Bytes, binärfähig), `RunnerComposeExec` (`exec.start` + Polling), Git über `RemoteComposeGit` auf diesem Exec; Tasks und `DamogranStateService` von `WorkspaceService` auf `ctx.fileIo()` umstellen; `ComposeController` auf `RunnerJobs`; `workspacePath()` entfällt (Output-Artefakte, `r`/`tex` müssen auf Runner-Dateien oder -Exec); `vance-workspace:`-URIs brauchen den Runner-Dateizugriff.
- Skript-Bibliotheken (GraalJS `@requires`): eigener `RootDirStore` im Brain (`vance.script.libraries.*`), `ScriptLibraryProvisioner` ohne Workspace. Die `GraaljsScriptExecutor`-Konstruktoren nehmen den Provisioner statt `WorkspaceService`.
- Cortex-Python (`/python/execute`): läuft jetzt auf dem Runner (`_python`-RootDir, `exec.start`, Status/Kill über `RunnerJobs`). **Einschränkung:** das gebündelte `vance.py` (Brain-Callbacks per `SCRIPT_RUN`-JWT) ist weg, weil `ScriptRunAuthService` nur Loopback-Aufrufer zulässt und ein Runner das nicht ist.

## Phasen

1. Runner: Shared-Modus (`RunnerConfig`, `RunnerServer`).
2. Brain: `RunnerProperties`, `RunnerBindingService` dritte Stufe `CONFIG`, `JwtService.createRunnerToken` mit Signer-Tenant, Anus `runner keys --system`.
3. Funktionen sichten (Tabelle im Plan) und mit dem User bestätigen.
4. Umstellen: `WorkTargetKind.WORK` entfällt, Engines/Prompts/Manuals ohne `workspaceMode`.
5. Löschen: `shared/workspace`, `tools/workspace|exec|python|node`, `transfer/`, Pinning-Kette (`holdsWorkspace`, `requireNoWorkspace`), `vance.workspace.*`. Git-Credential-Klassen ziehen nach `shared/git/`; `PodForwarder`/`InternalAccessFilter`/`ProjectPodKey` nach `brain/cluster/`.
6. Deployment & Doku: docker-compose/Dockerfile, Specs (`workspace-management`, `workspace-access`, `work-target`, `homes`, …), `agent/subsystems.md`, `readme/runner.md`.

## Status

- [x] Phase 1 — Runner Shared-Modus (`VANCE_RUNNER_TENANT=*`)
- [x] Phase 2 — `RunnerProperties`, `Source.CONFIG`, Signer-Tenant im Token, `runner keys --system`
- [x] Phase 3 — Funktionen gesichtet und bestätigt
- [x] Phase 4/5 — umgestellt und gelöscht (Brain, Addons, Anus, Foot, API, EE-Tests); Damogran auf dem Runner (`RunnerComposeRunner`, `DamogranMirror` für `r`/`tex-task`); `env` am Runner-`exec.start` für `secrets:`
- [x] Phase 6 — Deployment (`docker-compose.yaml` mit Runner im Shared-Modus, `brain/Dockerfile` strict statt `workspace.mode=off`, `application-prod.yaml`), Specs (`workspace-management|access`, `file-transfer` gelöscht; `work-target`, `damogran-system`, `project-*`, `homes`, `trigger-actions`, `workflows`, … angepasst), `agent/subsystems.md`, `readme/runner.md`

## Bekannte Grenzen / Folgearbeit

- Cortex-Python auf dem Runner hat kein `vance.py` (keine SCRIPT_RUN-Callbacks). Die Token-Infrastruktur (`JwtService.createScriptRunToken`, `ScriptRunAuthService`, Filter-Acceptance, `ScriptSecretController`) hat dadurch keinen Mint-Aufrufer mehr: bereinigen oder einen Runner-Rückkanal bauen.
- Das Archivieren eines Projekts fasst die RootDirs auf dem Runner nicht an (nur Löschen tut es).
- Fertige Kurzbefehle (`runner_exec_run` innerhalb `waitMs`) stehen nicht im `ExecutionRegistry`; `exec_stat` findet nur noch laufende bzw. länger laufende Jobs.
- Client (TS): Block-Editor-Fences `vance-compose-js` / `-python` und der Settings-Name `workspace.*` im Web-UI prüfen; Texte nur in `en.ts`.
- k8s-Manifeste in `../infrastructure` (`VANCE_WORKSPACE_*` raus, Runner im Shared-Modus + `VANCE_RUNNER_FALLBACK_*`) sind nicht Teil dieser Story.
- Foot-basierte E2E-Tests (`ExecutionRegistryE2ETest` u. a.) laufen lokal nur, wenn Port 18080 frei ist (hält sonst Kill Bill).
