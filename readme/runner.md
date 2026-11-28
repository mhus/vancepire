# Runner — was gebaut ist

Der Runner ist ein kleiner Prozess pro Mandant, in dem dessen Kommandos, Dateien und Mechanik
(ffmpeg, Whisper, yt-dlp) laufen — getrennt vom gemeinsamen Brain. Konzept und Entscheidungen:
`planning/archive/runner.md`. Diese Seite beschreibt den Stand der Umsetzung (Phasen R-1 bis R-6, R-7
Native Image fehlt bewusst).

## Bausteine

| Modul / Ort | Rolle |
|---|---|
| `vance-runner-protocol` | Brain↔Runner-Wire: age-Umschlag mit Einmal-Antwortschlüssel, ES256-Token-Prüfung ohne JWT-Bibliothek, Replay-Cache |
| `vance-runner` | der Prozess: JDK-`HttpServer`, `POST /v1/call`, `GET /v1/health`, Operationen (unten); Shade-Jar `-exec` |
| `vance-exec` | die geteilte Logik: `RootDirStore`, `ExecJobs`, `RootDirSearch`, `FfmpegEngine`, `WhisperEngine`, `YtDlpEngine` — Brain und Runner laufen denselben Code |
| `vance-shared/runner` | `RunnerClient` (Brain-Seite des Aufrufs), `RunnerBindingService` (Registrierung), `RunnerProjectDataHandler` |
| `vance-brain/tools/runner` | `runner_*`-Tools, `RunnerWork`, `RunnerJobs` (Job-Watch + `EXEC_FINISHED`), `GitCredentialResolver` |
| `deployment/docker/runner` | Image `vancetope-runner` |
| `../infrastructure/deployment/apps/vance-runner` | k8s-Manifeste, AppArmor-Profil, Deploy-Schritte (vorbereitet, nicht ausgerollt) |

## Sicherheit in einem Absatz

Kein TLS am Runner: der Aufrufer authentifiziert sich über den Umschlag (verschlüsselt an den
registrierten Schlüssel) und ein kurzlebiges, runner-gebundenes Token (Mandant, Projekt, optional
RootDir; Replay-Cache). Die Adresse und der Schlüssel stehen am Mandanten-/Projekt-Datensatz und sind
nur über die Admin-Shell schreibbar. Der Pod hat keine Secrets und keinen ServiceAccount-Token; Kommandos
laufen mit versiegelter Umgebung und eigenem `HOME` pro Projekt.

## Operationen des Runners

`ping`, `info` · `root.list|create|delete` (temp, ephemeral, git, node, python) ·
`file.read|write|edit|list|find|grep|count|head_tail|delete` (Inhalte als Body, nicht im Kopf) ·
`exec.start|status|stat|list|tail|kill` · `project.info|delete|rename` ·
`audio.probe|trim|mix|concat|convert` · `video.transcript`.

## Für Agenten

`work_target_set(kind="RUNNER")` richtet `file_*`/`exec_*` auf den Runner; die expliziten `runner_*`-Tools
und das Manual `runner` beschreiben die Fähigkeiten. Die Tools gibt es nur in Projekten mit Runner;
dasselbe gilt für die `audio_*`-Tools, wenn der Pod kein ffmpeg hat und der Runner es bringt
(`ProjectCapabilities`).

## Zentraler Fallback-Runner (Ein-Pod-Installation)

Das Brain hat keinen eigenen Workspace mehr; Datei- und Exec-Arbeit läuft immer auf einem Runner. Damit eine
Ein-Pod-Installation (Solo/Community) nicht pro Mandant und Projekt einen Runner eintragen muss, gibt es eine
zentrale Konfiguration (Spring-Boot-Properties bzw. Env):

```
vance.runner.fallback.id         # VANCE_RUNNER_FALLBACK_ID         z. B. runner-main
vance.runner.fallback.url        # VANCE_RUNNER_FALLBACK_URL
vance.runner.fallback.recipient  # VANCE_RUNNER_FALLBACK_RECIPIENT  age1…
```

Auflösung: Projekt → Mandant → Konfiguration (`RunnerBindingService.Source.CONFIG`). Der Fallback-Runner läuft im
**Shared-Modus** (`VANCE_RUNNER_TENANT=*`): er prüft Signatur, Audience, Ablauf und Replay, aber nicht den
Mandanten des Tokens, und vertraut nur dem **Systemschlüssel** (JWT_SIGNING des Tenants `_vance`, aus
`runner keys --system`). Die Daten bleiben pro `tenant/project` getrennt. Das hebt die Ein-Mandant-Regel für
diesen Modus auf; bei mehreren, gegeneinander nicht vertrauenden Mandanten bleibt ein Runner pro Mandant. Mit
Fallback hängen `delete`/`rename` jedes Projekts an der Erreichbarkeit des Runners. `secrets:`/Env-Variablen
reicht das Brain im Argument `env` von `exec.start` mit (Namen geprüft; `HOME`, `PATH`, `LD_*` bleiben versiegelt).

## Betrieb (Admin-Shell)

```
runner keys --tenant <t>                       # öffentliche JWT-Schlüssel des Mandanten (Datei für den Runner)
runner keys --system                           # Systemschlüssel (`_vance`) für den zentralen Fallback-Runner
runner set --tenant <t> [--project <p>] --id runner-<slug> --url http://runner-<slug>.vance-runner.svc:9840 --recipient age1…
runner check --tenant <t> [--project <p>]      # ping + info über den echten Weg
runner show / clear
```

Umgebung des Runners: `VANCE_RUNNER_ID`, `_TENANT` (`*` = Shared-Modus), `_TENANT_KEYS` (Pflicht); `_PORT`, `_DATA_DIR`,
`_IDENTITY_FILE`, `_MAX_REQUEST_BYTES`, `_EXEC_WRAPPER`, `_PROCESS_WRAPPER`, `_NPM_REGISTRY`,
`_DISK_HARD_PERCENT`.

Fail-closed Voreinstellungen (Review 2026-10-28): Ohne `VANCE_RUNNER_EXEC_WRAPPER` verweigert der Runner
`exec.start` (`exec-unsandboxed`) — alle Projekte teilten sonst uid, Datenverzeichnis und age-Identität.
`VANCE_RUNNER_ALLOW_UNSANDBOXED_EXEC=true` erklärt den Pod selbst zur Grenze — das Image setzt es, damit solo/lokale Instanzen laufen; ein Deployment mit Wrapper braucht es nicht.
`VANCE_RUNNER_ALLOW_LOCAL_REPOS=true` erlaubt lokale Pfade/`file://` als Clone-Quelle (Entwicklung); sonst
nur http(s). `git` läuft mit festen `-c`-Werten (kein Hook, kein fsmonitor, kein Credential-Helper,
Protokolle nur http/https); `file.write|edit|delete` lassen `.git/` in Ruhe. `pythonPath` muss ein
Systeminterpreter sein (`python3.12` oder `/usr/bin/…`). Ein auf eine RootDir gepinntes Token sieht über
`exec.*` nur die Jobs dieser RootDir.

Brain-Seite: `runner_root_create` prüft `repoUrl` (nur http(s), `SsrfGuard`; `vance.runner.allow-local-repos`
für Entwicklung) und gibt ein Credential nur über https heraus. Das Modell nennt kein Credential: der Host der URL (bei mehreren Konten der User in der URL) wählt den
Store-Eintrag `credential.git.<user>@<host>` (`GitCredentialKey`, Speichern und Laden); ohne Eintrag ist das Repository
öffentlich, `public: true` erzwingt das. `GitAuthProvider.provide(tenant, project, host, user)` ist der Vertrag
für den Store; mehrere Konten ohne Auswahl sind ein Fehler (`GitCredentialException`), kein Raten. Gilt auch für
`git_checkout` und Damogran. Bestehende Aliase sind umzustellen (keine Migration im Code).

Einrichten: Das Token liegt als verschlüsseltes Setting (PASSWORD oder HIDDEN) unter
`credential.git.<user>@<host>` im Projekt oder im `_tenant` (Projekt gewinnt) — per Settings-Panel/anus, oder
das Modell speichert es mit `vault_secret_set key=credential.git.<user>@<host>`. `git_login host user` prüft, dass der
Schlüssel da und lesbar ist (fehlt er, sagt die Fehlermeldung, wie er gesetzt wird); den Token sieht das Modell nie.
Ein neuer Wert unter demselben Schlüssel gilt beim nächsten Git-Aufruf (Re-Authentifizierung), `git_logout host user`
widerruft das Projekt-Credential. Der Namensraum `credential.*` ist für `{{secret:…}}`-Referenzen gesperrt;
gelesen wird nur von Servercode (`GitCredentialStore`, `SettingsGitAuthProvider`).

## Tests

- Unit-Tests pro Modul (`vance-runner`, `vance-exec`, `vance-shared`, `vance-brain`).
- `qa/ai-test/…/RunnerE2ETest` (`@Tag("it")`, kein LLM): das echte Image per Testcontainers gegen einen
  Brain auf Mongo — alle Operationen mit Grenzfällen, Mandantentrennung, Token-Angriffe, typisierte
  RootDirs, Job-Ereignisse, Audio über den Runner, Inventar pro Projekt. Braucht das Image
  (`./wb image build --ee runner` — das Runner-Image gehört zum EE-Set), sonst wird er mit Hinweis übersprungen. Aufruf: `scripts/qa.sh it -Dtest=RunnerE2ETest`
  (die IT-Lane streift die LLM-Zugänge; ohne sie ruft Agrajag bei jedem absichtlichen Tool-Fehler ein Modell).
- Nicht abgedeckt (braucht den Cluster): AppArmor-Profil, bwrap im Pod, NetworkPolicy, Volume-Rechte.
  Ebenfalls nicht im E2E: der Download/die Transkription selbst (YouTube und Modell-Download).

## Offen

Wowbagger über den Runner (O11), Native Image (R-7), AI-Audio-Provider `local` über den Runner (die
Provider-SPI kennt kein Projekt).
