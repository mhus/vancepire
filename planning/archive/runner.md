# Runner — Workspace und Mechanik außerhalb des Brains

Teil 3 von `planning/multi-tenant-isolation.md` (§5, E8, E9, O12). Stand
2026-10-28: Planung, kein Code.

## 1. Ziel

Ein **Runner** ist ein eigener Prozess mit eigenem Volume, ohne Mongo, ohne
Brain-Secrets, der für ein Projekt bzw. einen Tenant Arbeit ausführt:

1. **Ausführungsziel:** Dateien, Exec-Jobs, git, npm/pip in RootDirs.
2. **Mechanik-Jobs:** whisper, yt-dlp, ffmpeg auf Bytes aus Dokumenten (E9,
   O12) — zustandslos, Bytes hin, Ergebnis zurück.

**Workspace und Runner sind getrennte Konzepte** (R9). Der Workspace (WORK)
ist die Ablage auf dem Brain selbst und hängt an `vance.workspace.mode`. Der
Runner ist ein weiteres Ziel neben WORK, CLIENT und DAEMON und hängt nur daran,
ob für Projekt bzw. Tenant einer eingetragen ist. Beide sind unabhängig
voneinander und können gleichzeitig verfügbar sein:

| Brain | Runner eingetragen | verfügbare Server-Ziele |
|---|---|---|
| `local` (Solo) | nein | WORK |
| `local` (Solo) | ja | WORK **und** RUNNER |
| `off` (geteilt, z.B. der Test-Server) | nein | keins (nur CLIENT/DAEMON) |
| `off` (geteilt) | ja | RUNNER |

Der geteilte Brain mit `off` (E10) ist damit der wichtigste, aber nicht der
einzige Anwendungsfall.

Nicht Ziel: den Foot-Daemon (`WorkTargetKind.DAEMON`) nachbauen. Der Daemon
ist ein Foot mit stehender WebSocket, Spring und JLine; der Runner ist schlank,
REST, native-image-fähig.

## 2. Entscheidungen (User, 2026-10-28)

| ID | Frage | Entscheidung |
|---|---|---|
| R1 | Weiche in den `work_*`-Tools oder eigenes Tool-Set? | **Eigenes Ziel `RUNNER`** mit Backend-Tools `runner_file_*` / `runner_exec_*`, wie CLIENT, WORK und DAEMON. Die generischen `file_*` / `exec_*` verteilen über den `WorkTargetDispatcher` dorthin. `work_*` bleibt der lokale Workspace im Solo-Brain. |
| R2 | Transport | **REST**, keine stehende WebSocket. Der Brain ruft, der Runner antwortet. Der Runner ruft den Brain **nie** zurück. |
| R3 | Technik | Java **ohne Spring**, JDK-`HttpServer`, native-image-fähig (E8). JVM zuerst, Native Image als zweites Build-Target. |
| R4 | Wo steht, welcher Runner zuständig ist? | **Im Datensatz** — Tenant und Projekt, das Projekt überschreibt den Tenant. Kein Setting: einziger Schreibweg ist anus bzw. SYSTEM. Damit gibt es keinen Weg über Settings-UI, Agent, Kit oder Setting-Form, den Runner umzulenken. |
| R5 | Wer setzt ihn? | **anus-Kommando** (§6). Kein Runner ohne Eintrag — „darf Runner haben“ heißt: ein Eintrag existiert. |
| R6 | TLS? | **Nein, nicht im Runner und nicht als Pflicht davor.** Authentifizieren muss sich der Java-Prozess, nicht der Pod. Und ein Runner hinter einem fremden Load Balancer mit eigenem TLS darf nicht an doppelter TLS-Kapselung scheitern. Stattdessen: **verschlüsselte Payload** (§4), unabhängig vom Transport. |
| R7 | Brain gegenüber Runner | **JWT** aus dem vorhandenen Framework (`JwtService`, EC-Schlüssel pro Tenant, asymmetrisch). Der Runner hat nur den öffentlichen Schlüssel und kann nichts ausstellen. |
| R8 | Runner gegenüber Brain („ist das unser Runner?“) | Über die Verschlüsselung: Nur der Prozess mit dem registrierten privaten Schlüssel kann die Anfrage lesen und eine passende Antwort bilden (§4.3). Keine eigene Signatur nötig. |
| R9 | Verhältnis zum Workspace | **Getrennte, unabhängige Konzepte.** RUNNER ersetzt WORK nicht und hängt nicht an `vance.workspace.mode`; beide können gleichzeitig verfügbar sein (§1). |

## 3. Architektur

```
Brain (geteilt, mode=off)                         Runner (pro Tenant, §9 O-R1)
┌──────────────────────────────┐                  ┌──────────────────────────────┐
│ file_* / exec_*              │                  │ POST /v1/call                │
│   └ WorkTargetDispatcher     │   HTTP, Body =   │   └ Umschlag öffnen (age)    │
│       └ RUNNER → runner_*    │ ─ age-Umschlag ─▶│   └ JWT prüfen (aud, scope)  │
│ audio_* / video_transcript   │                  │   └ Operation ausführen      │
│   └ Mechanik → RunnerClient  │ ◀─ age-Antwort ─ │       Dateien │ Exec │ git   │
│ RunnerClient                 │                  │       whisper │ ffmpeg │ yt  │
│   ├ Datensatz: URL + age1…   │                  │   └ ProcessLauncher (2f)     │
│   └ JwtService (aud=runner)  │                  │     bwrap + prlimit (2c)     │
└──────────────────────────────┘                  │ Volume: RootDirs, Identität  │
                                                  └──────────────────────────────┘
```

- Gemeinsame Logik in einem reinen Java-Modul (Phase 2f): Pfadprüfung
  (`WorkspaceRootService`), Dateioperationen, Exec-Jobs, `ProcessLauncher`,
  `ProcessIsolation`, Env-Versiegelung, `ScratchArea`. Brain (`local`) und
  Runner nutzen dieselbe Implementierung.
- Neues Modul `vance-runner`: hängt an `vance-api`, `vance-age` und dem
  2f-Modul. **Nie** an `vance-shared` oder `vance-brain` (kein Spring, kein
  Mongo).
- Das Protokoll (Umschlag, Operationen, DTOs) liegt in `vance-api` bzw. einem
  kleinen Protokollteil, den Brain und Runner teilen.

## 4. Protokoll

### 4.1 Identität des Runners

- Beim ersten Start erzeugt der Runner eine **age-Identität** (X25519,
  `AgeKeys.generateKeyPair()`) und legt sie auf seinem Volume ab (Datei nur für
  den Runner-Benutzer lesbar). Der öffentliche Teil (`age1…`) steht im Log und
  unter `GET /v1/identity`.
- Registriert wird **nicht** per Abruf von `/v1/identity` (das wäre
  Trust-on-first-use über genau den Weg, den wir absichern wollen), sondern per
  anus mit dem Wert, den der Betreiber aus dem Runner-Log bzw. Secret kennt.
- **Wechsel:** neue Identität erzeugen, per anus neu registrieren. Der alte
  Schlüssel ist ab dann wertlos, weil der Brain nur an den registrierten
  verschlüsselt.
- Alternative für k8s: Identität als Secret vorgeben statt beim Start
  erzeugen. Dann kennt der Betreiber den Schlüssel vor dem ersten Start.

### 4.2 Anfrage

`POST /v1/call`, Body = age-Umschlag (binär), **an den registrierten
Runner-Schlüssel** verschlüsselt. Inhalt:

| Feld | Inhalt |
|---|---|
| `token` | JWT, signiert mit dem EC-Schlüssel des Tenants: `typ=runner`, `aud=runner:<runner-id>`, `tid`, `pid`, `root` (optional), `jti`, `exp` (kurz, z.B. 60 s) |
| `replyKey` | öffentlicher Teil eines **Einmal-Schlüsselpaars** (X25519), das der Brain pro Anfrage erzeugt |
| `op` | Operation, z.B. `file.read`, `exec.start`, `mech.transcribe` |
| `args` | Parameter der Operation (DTO) |
| `payload` | Bytes, falls nötig (Datei-Inhalt, Audio) — im selben Strom |

Sichtbar bleiben nur Größe, Zeitpunkt und der eine Endpunkt. Die Operation
steht im Umschlag.

### 4.3 Antwort

Der Runner verschlüsselt die Antwort **an `replyKey`**. Inhalt: `jti` der
Anfrage, Status, Ergebnis-DTO, Bytes.

- **Echtheit:** `replyKey` kennt nur, wer die Anfrage entschlüsseln konnte —
  also der Prozess mit dem registrierten privaten Schlüssel. Eine Antwort, die
  sich mit dem Einmal-Schlüssel öffnen lässt und die richtige `jti` trägt, kommt
  nachweislich vom echten Runner. Die AEAD-Authentifizierung von age sichert
  die Unversehrtheit.
- **Kein Wiederverwenden:** Der Einmal-Schlüssel gilt nur für diese Anfrage.
- **Ein falscher Runner** (umgelenkte Adresse, DNS, falscher Eintrag) sieht nur
  Chiffretext und kann keine Antwort bilden, die der Brain annimmt. Es fließen
  weder Dateien noch Befehle ab.
- Fehler auf Protokollebene (Umschlag nicht lesbar, Token ungültig) beantwortet
  der Runner **unverschlüsselt und inhaltsleer** mit HTTP-Status — er kann ja
  nicht an einen Schlüssel antworten, den er nicht lesen konnte.

### 4.4 Prüfungen im Runner

- `typ=runner` und `aud=runner:<eigene-id>` — ein normales Login-Token wird
  **nie** angenommen, sonst könnte jeder Nutzer den Runner am Brain vorbei
  aufrufen.
- Signatur gegen den öffentlichen Schlüssel des Tenants; der Runner kennt nur
  die Tenants, für die er registriert ist (§9 O-R1).
- `exp` kurz, `jti` einmalig (kleiner Cache bis `exp`).
- `tid`/`pid`/`root` begrenzen den Zugriff: Ein Token für Projekt A erreicht
  keine RootDir von Projekt B.
- Umgekehrt lehnt der Brain Tokens mit `typ=runner` als Login ab.

### 4.4a Rahmenformat (R-1, umgesetzt)

Der entschlüsselte Strom ist ein Rahmen: **4 Byte Länge (big-endian), Kopf als
UTF-8-JSON, danach der Rumpf bis zum Stromende.** Ein Längenpräfix statt eines
Trenners hält den Kopf eindeutig, egal was im Rumpf steht, und der Rumpf muss
nicht vorab vermessen werden. Der Kopf ist auf 1 MiB begrenzt und wird *vor*
jeder Allokation geprüft.

| Richtung | Kopf (`v` = Protokollversion, aktuell 1) |
|---|---|
| Anfrage | `RunnerRequest(v, token, replyKey, op, args)` |
| Antwort | `RunnerResponse(v, jti, status OK\|ERROR, result, error{code,message})` |

Fehlerarten (`RunnerProtocolException.Kind`), nach denen die Transportschicht
antwortet: `NOT_FOR_US` (kein age-Strom für diesen Schlüssel), `MALFORMED`,
`UNSUPPORTED_VERSION`, `WRONG_REPLY` (Antwort nicht an dieses Einmal-Paar bzw.
andere `jti`), `TOKEN`.

**Token-Prüfung (`RunnerTokens`)**: ES256 von Hand mit dem JDK
(`SHA256withECDSAinP1363Format`) gegen eine *Liste* öffentlicher Tenant-Schlüssel
(Rotation), geprüft gegen echte, wie im Brain mit jjwt geprägte Tokens. Akzeptiert
wird nur `alg=ES256`, `tt=runner`, die Audience `runner:<eigene-id>` (String oder
Array), ein noch nicht abgelaufener Token (5 s Toleranz) mit höchstens **5 Minuten**
Restlaufzeit — ein abgeflossener langlebiger Token ist wertlos. Erst *nach* gültiger
Signatur belegt die `jti` einen Platz im `JtiCache`, damit Fälschungen den Cache
nicht füllen; ein voller Cache lehnt ab (fail-closed). Claim-Namen und -Werte stehen
als Konstanten in `RunnerTokenClaims`, damit Brain (Prägung, R-2) und Runner nicht
auseinanderlaufen. Bewusst ohne JWT-Bibliothek im Runner: klein und
Native-Image-fähig, die Regeln sind wenige und fest.

### 4.5 Streams

age verschlüsselt in Blöcken (64 KiB, STREAM-Konstruktion mit Endmarkierung).
Exec-Ausgaben und Long-Poll lassen sich damit laufend entschlüsseln; ein
abgeschnittener Strom fällt auf. Der Brain verwendet Teilergebnisse erst nach
dem Endblock als endgültig.

**Umgesetzt in R-1:** `AgeStreams` in `vance-age` (binäres age als
`OutputStream`/`InputStream`, geprüft gegen die binäre Form der Referenzdatei des
Go-CLI, Abbruch und Manipulation fallen beim Lesen auf); der Umschlag
(`RunnerEnvelope`) streamt Rumpf und Antwort.

### 4.6 Was das nicht abdeckt

- **Verfügbarkeit:** Wer im Netz sitzt, kann Anfragen verwerfen. Das ergibt
  einen klaren Fehler, keinen Datenabfluss.
- **Kompromittierter Runner:** Wer den privaten Schlüssel vom Volume liest, ist
  der Runner. Schutz: Volume nur für den Runner-Benutzer, Isolation der Jobs
  (bwrap, eigene UID, P1), Schlüsselwechsel per anus.
- **Netzzugang zum Runner:** zusätzlich per NetworkPolicy auf Brain-Pods
  begrenzen. Das ist Verteidigung in der Tiefe, nicht die Sicherung.

## 5. Brain-Integration

- **`WorkTargetKind.RUNNER`**, Backend-Tools `runner_file_*` / `runner_exec_*`
  mit den **Parametern von `work_*`** (RootDir-basiert, `targetName` wählt das
  RootDir), nicht von `client_*`. Fehlerform und Rückgaben wie `work_*`.
- **Verfügbarkeit:** `work_target_get` meldet `available.work` (wie heute,
  aus `vance.workspace.mode`) und **daneben** `available.runner` (Runner für
  Projekt oder Tenant eingetragen). Beide unabhängig.
- **Default-Ziel:** bleibt wie heute — WORK bei `local`, sonst CLIENT bzw.
  NONE. RUNNER wird nur Default, wenn **kein** anderes Server-Ziel da ist (also
  bei `off` ohne gebundenen Client); im Solo-Brain mit Runner wählt der Agent
  RUNNER ausdrücklich per `work_target_set(kind="RUNNER")`.
- **Capabilities:** eigene Capability `runner` (`ToolCapabilities.RUNNER`) für
  die `runner_*`-Tools, unabhängig von `workspace` für die `work_*`-Tools. Ob ein
  Runner da ist, ist pro Projekt verschieden, also **kein** Pod-weiter Wert:
  `PodCapabilities` braucht dafür eine Projekt-Sicht (Pod-Capabilities ∪
  Projekt-Capabilities). Auch das Inventar und das Manual-Gate müssen pro
  Projekt fragen.
- **Mechanik-Weiche:** `FfmpegAudioEditor`, `WhisperTranscriber`,
  `YtDlpAudioDownloader` bleiben die Schnittstelle. Lokal vorhanden → lokal;
  sonst Runner eingetragen → Runner; sonst die heutigen klaren Meldungen.
  `audio-tools` ist damit verfügbar, wenn ffmpeg lokal läuft **oder** ein
  Runner eingetragen ist.
- **Prompts/Manuals:** zwei getrennte Signale statt einem — `workspaceMode`
  (wie heute, 2d) und neu `runnerAvailable` (Pebble-Variable pro Projekt). Der
  Absatz „No server workspace“ bleibt am Workspace; ein eigener kurzer Absatz
  erklärt den Runner, wenn er da ist. Manuals zu RootDirs/Exec beschreiben
  beide Ziele, wo sie gleich funktionieren.
- **Wowbagger und weitere direkte Nutzer** des `WorkspaceService` (O11) lesen
  über die `file_*`-Schicht und erreichen den Runner damit von selbst (§5.2 im
  Isolationsplan).

## 6. Registrierung (anus)

Neue Felder im Datensatz (Tenant und Projekt):

| Feld | Inhalt |
|---|---|
| `runnerId` | Name des Runners (fachlicher Schlüssel, steht in `aud`) |
| `runnerUrl` | Basis-URL, z.B. `http://runner-acme.vance.svc:9840` |
| `runnerRecipient` | age-Empfänger `age1…` des Runners |

Kommandos:

```
runner set   <tenant>[/<project>] --id <runner-id> --url <url> --recipient age1…
runner clear <tenant>[/<project>]
runner show  <tenant>[/<project>]      # wirksamer Eintrag inkl. Herkunft (Projekt/Tenant)
runner check <tenant>[/<project>]      # verschlüsselter Ping: Runner antwortet richtig?
```

- Schreiben nur über `TenantService` / `ProjectService` — keine Ausnahme von
  der Datenhoheit. Die Felder gehen in **keine** DTO nach außen und in kein
  Agenten-Tool.
- `runner check` baut einen echten Umschlag mit `op=ping` — damit prüft der
  Betreiber genau den Weg, den der Brain nimmt.
- `project inspect|delete|rename` und `user`-Wartung: ein `ProjectDataHandler`
  für die Runner-Seite (RootDirs löschen bzw. umbenennen über `op=root.*`).

## 7. REST-Vertrag (Operationen im Umschlag)

| Gruppe | Operationen | Anmerkung |
|---|---|---|
| Diagnose | `ping`, `info` (Version, Capabilities, freie Platte) | `GET /v1/health` zusätzlich unverschlüsselt, ohne Inhalt |
| RootDirs | `root.list`, `root.create` (Typ temp/git/node/python), `root.delete`, `root.rename` | wie `WorkspaceService`; Namensraum `tenant/project/root` |
| Dateien | `file.read` (mit Zeilenbereich), `file.write`, `file.edit`, `file.list`, `file.find`, `file.grep`, `file.delete` | Pfadprüfung aus 2f |
| Exec | `exec.start` → Job-Id, `exec.status`, `exec.tail` (Long-Poll), `exec.kill` | bwrap + `prlimit` (2c), Job-Modell wie `ExecManager` |
| git | `git.clone`, `git.checkout`, `git.push` | über das `git`-Programm im Runner (einfacher für Native Image als JGit) |
| Pakete | `npm.install`, `pip.install` | wie `NodeHandler` / `PythonHandler` |
| Mechanik | `mech.probe`, `mech.transcribe`, `mech.download` (yt-dlp), `mech.audio` (trim/mix/concat/convert/info) | zustandslos, Scratch pro Job (`ScratchArea`) |

- **Exec-Fertigmeldung:** Der Brain fragt **nur laufende Jobs** ab, solange sie
  laufen (`exec.status`/`exec.tail`), und erzeugt daraus `EXEC_FINISHED`. Kein
  Takt pro Projekt.
- **Erreichbarkeit:** wird beim Gebrauch geprüft; der Status wird kurz pro
  Runner (nicht pro Projekt) gecacht. Ist der Runner weg, gibt es einen klaren
  Tool-Fehler.

## 8. Persistenz und Lebensdauer

- RootDirs liegen auf dem Volume des Runners und leben so lange wie der Runner
  (§4.6 im Isolationsplan, E7). Sicherung ist `git push` — keine
  Mongo-Snapshots.
- Quota: Platte des Runner-Volumes (löst P10); `info` meldet den Füllstand, der
  Runner lehnt Schreiben über einer Grenze ab.
- Aufräumen inaktiver Runner (z.B. nach 7 Tagen ohne Anfrage) ist
  Betreiber-Sache und kommt in Phase R-6.

## 9. Offene Fragen

**Entschieden** (User, 2026-10-28): alle Vorschläge dieser Tabelle gelten.

| ID | Frage | Entscheidung |
|---|---|---|
| O-R1 | Runner **pro Tenant**, oder darf einer mehrere Tenants bedienen? | Pro Tenant (Plan §5): sonst wandert das Trennungsproblem in den Runner. Der Runner kennt dann genau einen Tenant-Schlüssel. |
| O-R2 | Mechanik-Jobs auf dem Tenant-Runner oder auf einem geteilten Mechanik-Runner? | Zuerst auf dem Tenant-Runner (ein Weg, ein Eintrag). Ein geteilter Mechanik-Runner wäre billiger, sähe bei einem Ausbruch aber Jobs anderer Tenants. |
| O-R3 | Genau ein Runner pro Projekt bzw. Tenant, oder mehrere? | Genau einer. Mehrere (Lastverteilung, Spezialisierung) später als Liste im Datensatz. |
| O-R4 | Identität beim Start erzeugen oder als Secret vorgeben? | Beides zulassen: Secret, falls gesetzt, sonst erzeugen und ins Log schreiben. |
| O-R5 | Wie kommt der öffentliche Tenant-Schlüssel zum Runner? | Per Konfiguration des Runners (Datei/Env), gesetzt beim Deploy; `runner check` prüft, dass er passt. Kein Abruf vom Brain (R2). |
| O-R6 | Ausführung im Runner unter eigener UID pro Projekt? | **Gestrichen** (User, 2026-10-28): nicht nötig. Der Runner gehört einem Mandanten; die Trennung zwischen dessen Projekten ist Token-Scope und Containment, keine OS-Grenze. |

## 10a. Stand R-3

**Umgesetzt:**

- **Runner:** `root.list|create|delete`, `file.read|write|edit|list|delete`,
  `exec.start|status|list|tail|kill` auf `vance-exec` (`RootDirStore`,
  `RootDirFiles`, `ExecJobs`) — dieselbe Containment- und Job-Logik wie im Brain.
  RootDir-Typen `temp` und `ephemeral`. Ergebnisformen wie die `work_*`-Tools.
  Ein Token mit `root`-Claim bindet den Aufruf an genau eine RootDir (Argument
  mit anderer RootDir wird abgelehnt, nicht überschrieben); Jobs sind pro
  `tenant/project` getrennt; Kind-Env versiegelt (`ExecEnvPolicy`) mit `HOME`
  pro Projekt unter `homes/`, keine `VANCE_RUNNER_*`-Variablen im Kind.
  Optionaler Exec-Wrapper `VANCE_RUNNER_EXEC_WRAPPER` (`{workdir}`/`{cmd}`,
  wie `ExecIsolation`); ohne ihn ist der Runner-Prozess die Grenze.
- **Brain:** `WorkTargetKind.RUNNER`, `runner_file_*`/`runner_exec_*`
  (`RunnerWork`, `RunnerBackendTool`), Dispatcher-Zweig, `work_target_get`
  (`available.runner`), `work_target_set(RUNNER)`, Default `RUNNER` nur ohne
  Workspace und Client. Ende-zu-Ende-Test gegen einen echten Runner
  (`RunnerToolsEndToEndTest`); Schema-Parität zu den Wrappern per Test.
- `RunnerClient`: ein unbrauchbar gespeicherter Schlüssel meldet
  `BAD_REGISTRATION` statt einer rohen Protokoll-Exception.

**Abweichung vom Plan (§5), inzwischen behoben:** Die Capability `runner` pro Projekt wurde in R-3 zunächst
nicht umgesetzt (die `runner_*`-Tools waren immer gelistet). Mit R-4 gibt es das Per-Projekt-Inventar
(`ProjectCapabilities`, §10c); die Tools stehen nur Projekten mit Runner zur Verfügung.

**Nachtrag (2026-10-28):** `file.list|find|grep|count|head_tail` und die Tools
`runner_file_find|grep|count|head_tail` sind da. Die Logik wurde aus den
`Workspace*Tool`-Klassen nach `vance-exec` gehoben (`RootDirSearch`, `SubPaths`;
`FileWalkDefaults`, `GlobMatchers`, `RegexGuard` zogen aus `vance-api`/`vance-brain`
mit um), Brain-Tools und Runner rufen denselben Code. Eigene UID pro Projekt
(O-R6) ist **gestrichen** — nicht nötig.

**R-3c (2026-10-28) — RootDir-Typen:** `git`, `node`, `python` auf dem Runner. `ProgramGitOperations`
(`GitOperations` auf dem `git`-Programm, Token pro Aufruf über `GIT_CONFIG_*` im Env des Kindes, auf den
Host begrenzt, nie in argv oder `.git/config`), `RunnerProcessLauncher` (versiegeltes Env, `HOME` pro
Projekt, optionaler Wrapper `VANCE_RUNNER_PROCESS_WRAPPER`), die Handler aus `vance-exec`. Brain:
`runner_root_list|create|delete`; `credentialAlias` wird im Brain aufgelöst (`GitCredentialResolver`) und
reist mit dem einen Aufruf. Kein `python_run`/`execute_python` auf dem Runner — Skripte laufen über
`exec_run` in der venv.

**EXEC_FINISHED / Registry (2026-10-28):** Ein Runner-Job, der länger läuft als `waitMs`, wird in die
`ExecutionRegistry` eingetragen (Owner `Runner`) und vom Brain abgefragt, solange er läuft (`exec.stat`,
Pause 2 s → 15 s, ein virtueller Thread pro laufendem Job, Obergrenze 1000 Watches / 12 h). Ende → Registry
und Event an den Owner (`ExecCompletionEvent`, gemeinsam mit den Brain-Jobs; `EXEC_TIMEOUT` bei Deadline;
`ORPHANED` nach 20 verlorenen Abfragen). `exec_list`/`exec_status`/`exec_tail`/`exec_kill` finden Runner-Jobs
über den `ExecutionRouter`. Der Watch lebt im Speicher des Pods wie die Registry: nach einem Brain-Neustart
läuft der Job weiter, es kommt aber kein Event mehr.

**Offen (R-3c Rest):** `root.rename` und `ProjectDataHandler` für die Runner-Seite
(Projekt löschen/umbenennen); Platten-Quota und `info`-Füllstand als Schreibgrenze.

**Bekannte Eigenheit:** `ExecJobs.kill` liefert `false`, solange der Worker-Thread
den Prozess noch nicht angehängt hat (direkt nach dem Start) — gilt im Brain wie im
Runner.

## 10b. Stand R-5 und R-6

**R-5 (Prompts/Manuals) — umgesetzt, bis auf Wowbagger:**

- Signal `runnerAvailable` neben `workspaceMode`: `PromptContextBuilder.withRunner(boolean)`,
  gesetzt an den sieben Stellen, die schon `withRootDirTypes` setzen; die Antwort liefert
  `WorkspaceService.runnerAvailable(tenant, project)` (delegiert an `RunnerBindingService`;
  Projekt vor Mandant). Pro Projekt, nicht pro Pod.
- Prompts (Arthur, Eddie, Ford, Nutrimat): der „No server workspace“-Absatz nennt den Runner als
  Ziel von `file_*`/`exec_*`, wenn einer da ist; ein kurzer Runner-Absatz mit Hook
  `manual_read('runner')`. Das Detail steht im neuen Manual `manuals/runner.md`
  (Auswahl, was er kann, was nicht, Fehlermeldungen); `frankie-work-target.md` kennt die
  vierte Zeile `RUNNER`. Test: `RunnerPromptTest` rendert die echten Prompts mit/ohne Runner,
  mit/ohne Workspace.
- **Nicht umgesetzt:** Per-Projekt-Inventar (Capability `runner`, siehe §10a) und
  **Wowbagger über `file_*` (O11)**. Wowbagger und Benjys eigene Arbeitsverzeichnis-Auflösung
  bleiben WORK-only und degradieren bei einem anderen Ziel wie bisher (kein WORK-Verzeichnis).
  Wowbagger liest seine Quelle direkt vom Dateisystem des Brains; sie über den Runner zu
  führen heißt, Chunk-Leser und Script-Worker auf `file.*` umzustellen — eigener Schritt.

**R-6 (Image, Manifeste) — vorbereitet, nicht ausgerollt:**

- Image `vancetope-runner` (`deployment/docker/runner/`): gleiche Basis und gleicher GraalVM-JDK
  wie der Brain, dazu git, python3.12, node/npm, bubblewrap, tar/zip; eigener User (uid 1600);
  `wb image build --ee runner` (Teil von `VANCE_EE_IMAGES`, geht mit `wb image push --ee` in die private Registry, nie nach Docker Hub).
  ffmpeg/whisper/yt-dlp kommen mit R-4.
- Exec-Wrapper-Vorlage kennt `{home}` (neben `{workdir}`, `{cmd}`): ohne Bind des
  projektbezogenen `HOME` scheitern gekapselte `pip`/`npm`/`git`-Aufrufe.
- Infra (`infrastructure/deployment/apps/vance-runner/`): Namespace `vance-runner`,
  `runner.template.yaml` (PVC, Deployment `Recreate`, Service, NetworkPolicy), AppArmor-Profil
  `vance-runner` (Kopie des Brain-Profils), `README.md` mit den Schritten; `vance_deploy.sh
  runner <slug> <tenant> <keys.pem>` (nicht Teil von `all`). Kein `vance-secrets`, kein
  ServiceAccount-Token im Pod; Ingress nur von Brain-Pods, Egress nur Internet + DNS.
- **Nicht getestet auf dem Cluster:** AppArmor-Profil, bwrap im Runner-Pod, NetworkPolicy-Wirkung
  (k3s/kube-router), PVC-Rechte für uid 1600. Das ist der erste Teil des E2E-Tests.

## 10c. Stand R-4 und die Capability pro Projekt

**Capability pro Projekt (schließt die Abweichung aus §10a):** `ProjectCapabilities` ergänzt die
Pod-Fähigkeiten (`PodCapabilities`) um das, was der Runner des Projekts bietet: `runner` (ein Runner ist
eingetragen) und, was er in `info.capabilities` meldet und ein Runner liefern darf (`audio-tools`).
`BuiltInToolSource` führt Tools, die der Pod nicht, wohl aber ein Runner erfüllen kann, nur für die Projekte,
deren Runner sie erfüllt (`list(tenant, project)` / `find(name, tenant, project)` am `BuiltInProvider`;
`ServerToolService` reicht den Scope durch). Die `runner_*`-Tools verlangen `runner` — sie erscheinen nur
für Projekte mit Runner. Was der Runner meldet, wird höchstens einmal pro Minute erfragt (Timeout 3 s;
unerreichbar → nur `runner`, nach 15 s neuer Versuch). Der `ManualCapabilityGate` kennt dieselbe Sicht:
ein Manual mit `requires-capabilities: audio-tools` erscheint dort, wo der Runner die Tools bringt.

**R-4 Mechanik:**

- **Reine Engines in `vance-exec`** (die Brain-Klassen wurden dünne Hüllen): `FfmpegEngine`
  (probe/trim/mix/concat/convert), `WhisperEngine` (samt `transcribe.py`), `YtDlpEngine`;
  gemeinsame Fehlerart `MechException`. Brain und Runner laufen denselben Code.
- **Audio:** `AudioEngine` (Brain) mit zwei Wegen — `FfmpegAudioEditor` (lokal) und `RunnerAudioEngine`
  (Runner); `AudioEngines` wählt pro Projekt: Pod mit ffmpeg → lokal, sonst Runner mit `audio-tools`, sonst
  `DISABLED` mit Grund. Runner-Operationen `audio.probe|trim|mix|concat|convert`: Eingaben als
  Request-Body (Größen in `inputSizes`), Ergebnis als Antwort-Body; Fehlercode = Grund des Tools in
  Kleinbuchstaben.
- **Video:** Runner-Operation `video.transcript` (yt-dlp + Whisper in einem Aufruf, das Audio bleibt im
  Scratch des Runners, nur das Transkript kommt zurück). `VideoTranscriptTool` nimmt den lokalen Weg, wenn der
  Pod beides hat, sonst den Runner, wenn dessen `info` `yt-dlp` und `whisper` meldet. Kein Live-Fortschritt auf
  dem Runner-Weg (ein Request).
- **Nicht über den Runner:** der AI-Audio-Provider `local` (`LocalWhisperProvider`, Modelle
  `faster-whisper-*`) — die Provider-SPI kennt kein Projekt; dort bleibt es beim Pod.
- **Image:** Schichten ffmpeg-free, faster-whisper + yt-dlp (`HF_HOME` auf dem Datenvolume); ~3,2 GB.
  Manifest: Speicherlimit 4 Gi.

**Offen:** Wowbagger über den Runner (O11); `ffmpeg`-Fortschritt/Streaming; Native Image (R-7).

## 10d. Härtung (Review 2026-10-28)

Aus dem Code-Review über `013648a78..HEAD`, alles umgesetzt und getestet (Unit, `RunnerHardeningTest`, `RunnerE2ETest`):

- **Timeouts**: `ProcessOutput` (`vance-exec`) liest die Ausgabe in einem eigenen Thread; git, yt-dlp, whisper und
  npm/pip/venv hingen vorher am Lesen bis EOF, ihre Wall-Clock-Grenze war totes Holz.
- **Exec fail-closed**: ohne `VANCE_RUNNER_EXEC_WRAPPER` kein `exec.start` (`exec-unsandboxed`), außer
  `VANCE_RUNNER_ALLOW_UNSANDBOXED_EXEC=true` (Image-Default). `VANCE_RUNNER_ALLOW_LOCAL_REPOS` (Default aus) für lokale Clones.
- **Git**: http(s)-Quellen (Brain: `RunnerRepoUrl` mit `SsrfGuard`, `vance.runner.allow-local-repos`), feste `-c`-Härtung und
  `GIT_ALLOW_PROTOCOL`, `.git/` für die Datei-Operationen gesperrt. Credentials: der Host wählt, nicht das Modell
  (`GitCredentialKey`, `credential.git.<user>@<host>`, vault-access §7.1); nur über https.
- **Eingaben**: `pythonPath` nur Systeminterpreter, Whisper-Skript in privatem Temp-Verzeichnis und Modellname geprüft,
  ffmpeg/ffprobe nur mit `file`-Protokoll, Projekt-/Tenant-ID im `RootDirStore` ein Pfadsegment.
- **Pin**: `exec.status|stat|list|tail|kill` beachten die RootDir-Bindung des Tokens (Job-Label `rootDir`).
- **`project.rename`**: HOME zuerst, bei Fehler zurück; Name wird vor dem Pfad validiert.

## 10. Phasen

| Phase | Inhalt | Abhängig von |
|---|---|---|
| **2f** | Gemeinsame Workspace-/Exec-Logik in ein reines Java-Modul (Isolationsplan) | — |
| **R-1** | **umgesetzt** (2026-10-28): `AgeStreams` in `vance-age`; neues Modul `vance-runner-protocol` mit `RunnerEnvelope` (Brain: `sealRequest` → `ReplyHandle`; Runner: `openRequest`/`sealResponse`), `RunnerRequest`/`RunnerResponse`, `RunnerTokens` + `JtiCache` + `RunnerTokenClaims`; 31 + 8 Tests, ohne Netz | — |
| **R-2** | **umgesetzt** (2026-10-28; Runner-Adresse+Schlüssel als `runner` am Tenant-/Projekt-Datensatz, nur per anus schreibbar; `TokenType.RUNNER` ist nie ein Login-Credential; Env `VANCE_RUNNER_ID/_TENANT/_TENANT_KEYS/_PORT/_DATA_DIR/_IDENTITY_FILE/_MAX_REQUEST_BYTES`; anus `runner set/clear/show/check/keys`). Ursprünglich: `vance-runner` Grundgerüst: JDK-`HttpServer`, `/v1/call`, `/v1/health`, Identität, JWT-Prüfung, `ping`/`info`; anus `runner set/clear/show/check`; Datensatz-Felder | R-1 |
| **R-3** | **Kern umgesetzt** (2026-10-28; Rest siehe unten). Ursprünglich: RootDirs + Dateien + Exec-Jobs (über 2f), bwrap + `prlimit`; Brain: `WorkTargetKind.RUNNER`, `runner_*`-Tools, Capability `runner` pro Projekt, Dispatcher, `work_target_get` (`available.runner` neben `available.work`) | 2f, R-2 |
| **R-4** | **umgesetzt** (§10c; ohne den AI-Audio-Provider `local`). Mechanik-Jobs (whisper, yt-dlp, ffmpeg); Brain: Weiche in den drei Klassen, `audio-tools` pro Projekt | R-2 |
| **R-5** | **umgesetzt** (außer Wowbagger, §10b). Prompts/Manuals: Signal `runnerAvailable` neben `workspaceMode`, Runner-Absatz; Wowbagger über `file_*` (O11); weitere direkte `WorkspaceService`-Nutzer | R-3 |
| **R-6** | **vorbereitet** (§10b, nicht ausgerollt). Image `vancetope-runner`, k8s-Manifest (Volume, NetworkPolicy, AppArmor-Profil, kein SA-Token), Deploy auf der Test-Server, Aufräumregeln | R-3 |
| **R-7** | Native Image als zweites Build-Target | R-6 |
